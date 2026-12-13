package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

/** Source-side maintenance for one PostgreSQL Outbox writer. Authorize callers before using this API. */
class OutboxMigrationGate(private val db: DbContext, private val writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }

    private val binding = mapOf("resource" to writer.resourceId, "generation" to writer.generation)
    private val matchingWriter = "singleton AND resource_id=:resource AND generation=:generation"
    private val bridge = DurableTransactionBridge(db, writer)

    /** V071/V072. Provision a new, immutable source identity without changing the frozen writer.
     * Continuations require the matching outbound offer. The original activation alone cannot close a group.
     */
    suspend fun prepareSuccessor(previous: MigrationActivationReceipt, completion: MigrationGroupCompletion,
        plan: MigrationCutoverPlan, controller: String, leaseMillis: Long) {
        require(leaseMillis in 1..120_000 && controller.length in 1..128)
        val prior = previous.plan
        val group = previous.activationGroup ?: throw MigrationBatchConflict()
        if (!completion.contains(previous) || !prior.outboxManaged || !plan.outboxManaged ||
            writer.resourceId != prior.targetResource || writer.generation != prior.targetEpoch ||
            plan.sourceResource != "outbox-next:" + previous.receiptId || plan.sourceEpoch != writer.generation ||
            plan.targetEpoch <= plan.sourceEpoch || plan.targetResource == writer.resourceId ||
            plan.migration == prior.migration || plan.targetIncarnation == prior.targetIncarnation ||
            !inboxHash(plan.planDigest) || plan.migration.length !in 1..128 ||
            MigrationBatches(db, writer.resourceId).activation(prior, previous.manifestVersion,
                previous.manifestDigest, group) != previous) throw MigrationBatchConflict()
        bridge.maintenance(read = false) { row ->
            requireFrozen(row.longOrNull("deadline"), row.boolean("writable"))
            if (OutboxContinuationTransfer.hasProfile(this) &&
                (!OutboxContinuationTransfer.installed(this) ||
                    OutboxContinuationTransfer.offer(this, "SOURCE")?.move?.matches(plan) != true))
                throw MigrationBatchConflict()
            if (OutboxCopy.manifest(this) != plan.sourceSnapshotDigest ||
                fetchAll("SELECT 1 WHERE $migrationRestoreOpen").isEmpty()) throw MigrationBatchConflict()
            val args = mapOf("resource" to plan.sourceResource, "migration" to plan.migration,
                "digest" to plan.planDigest, "target" to plan.targetResource, "incarnation" to plan.targetIncarnation,
                "epoch" to plan.targetEpoch, "snapshot" to plan.sourceSnapshotDigest, "generation" to plan.sourceEpoch,
                "prior" to writer.resourceId, "activation" to previous.receiptId, "pin" to group,
                "roster" to completion.roster, "receipts" to completion.evidence)
            if (fetchAll("SELECT 1 FROM nd_outbox_successor WHERE predecessor=:prior",
                    mapOf("prior" to writer.resourceId)).isEmpty()) {
                check(execute("""
                    INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                    VALUES (:resource,:migration,:digest,:token,clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond','FROZEN')
                """.trimIndent(), mapOf("resource" to plan.sourceResource, "migration" to plan.migration,
                    "digest" to plan.planDigest, "token" to controller, "lease" to leaseMillis)) == 1L)
                check(execute("""
                    INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                        target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                    VALUES (:resource,:migration,:resource,:generation,:target,CAST(:incarnation AS uuid),:epoch,:snapshot,true)
                """.trimIndent(), args.filterKeys { it in setOf("resource","migration","generation","target","incarnation","epoch","snapshot") }) == 1L)
                check(execute("""
                    INSERT INTO nd_outbox_successor(resource_id,predecessor,activation_id,group_digest,group_roster,group_receipts)
                    VALUES (:resource,:prior,CAST(:activation AS uuid),:pin,:roster,CAST(:receipts AS jsonb))
                """.trimIndent(), args.filterKeys { it in setOf("resource","prior","activation","pin","roster","receipts") }) == 1L)
            }
            if (fetchAll("""
                SELECT 1 FROM nd_outbox_successor s JOIN nd_migration_cutover p USING(resource_id)
                JOIN nd_migration_control c USING(resource_id,migration_id)
                WHERE s.resource_id=:resource AND s.predecessor=:prior AND s.activation_id=CAST(:activation AS uuid)
                  AND s.group_digest=:pin AND s.group_roster=:roster AND s.group_receipts=CAST(:receipts AS jsonb)
                  AND p.migration_id=:migration AND c.plan_digest=:digest AND p.target_resource=:target
                  AND p.target_incarnation=CAST(:incarnation AS uuid) AND p.target_epoch=:epoch
                  AND p.source_epoch=:generation AND p.source_snapshot_digest=:snapshot
            """.trimIndent(), args).isEmpty()) throw MigrationBatchConflict()
        }
    }

    /** Start a bounded drain; a repeat returns the original database deadline, including after a lost response. */
    suspend fun beginDrain(graceMillis: Long): Long {
        require(graceMillis in 1..120_000)
        return bridge.maintenance(read = false) { row ->
            if (OutboxContinuationTransfer.hasProfile(this)) throw OutboxWriterUnavailable()
            startDrain(row, graceMillis)
        }
    }

    /** Reserve a pristine V056 standby before the source enters its irreversible drain. */
    suspend fun reserveContinuationTarget(move: OutboxContinuationMove): OutboxContinuationOffer =
        bridge.maintenance(read = false) { row ->
            if (binding != mapOf("resource" to move.targetResource, "generation" to move.targetEpoch) ||
                row.boolean("writable") || row.longOrNull("deadline") != null || !OutboxContinuationTransfer.installed(this))
                throw MigrationBatchConflict()
            OutboxContinuationTransfer.offer(this, "TARGET")?.let {
                if (it.move != move) throw MigrationBatchConflict()
                return@maintenance it
            }
            if (OutboxContinuationTransfer.offer(this, "SOURCE") != null || !OutboxContinuationTransfer.pristine(this, move))
                throw MigrationBatchConflict()
            OutboxContinuationTransfer.pin(this, move, "TARGET", null)
        }

    /** The trusted callback must address the pinned target deployment, never a request-supplied peer. */
    suspend fun beginContinuationDrain(move: OutboxContinuationMove, graceMillis: Long,
        readTrustedTarget: suspend (OutboxContinuationMove) -> OutboxContinuationOffer?): Long {
        require(graceMillis in 1..120_000)
        if (move.sourceEpoch != writer.generation) throw MigrationBatchConflict()
        val replay = bridge.maintenance(read = true) { row ->
            if (!OutboxContinuationTransfer.installed(this) || !OutboxContinuationTransfer.hasProfile(this))
                throw MigrationBatchConflict()
            requireMoveSource(move)
            row.longOrNull("deadline")?.also {
                if (OutboxContinuationTransfer.offer(this, "SOURCE")?.move != move) throw MigrationBatchConflict()
            }
        }
        if (replay != null) return replay
        val proof = withTimeoutOrNull(5_000) { readTrustedTarget(move) } ?: throw MigrationBatchConflict()
        if (proof.move != move) throw MigrationBatchConflict()
        return bridge.maintenance(read = false) { row ->
            if (!OutboxContinuationTransfer.installed(this) || !OutboxContinuationTransfer.hasProfile(this))
                throw MigrationBatchConflict()
            requireMoveSource(move)
            val pinned = OutboxContinuationTransfer.offer(this, "SOURCE")
            if (pinned != null && pinned != proof) throw MigrationBatchConflict()
            if (pinned == null) {
                if (row.longOrNull("deadline") != null || !row.boolean("writable")) throw MigrationBatchConflict()
                if (OutboxContinuationTransfer.pin(this, move, "SOURCE", proof.offerId) != proof)
                    throw MigrationBatchConflict()
            }
            startDrain(row, graceMillis)
        }
    }

    private suspend fun DbContext.requireMoveSource(move: OutboxContinuationMove) {
        if (OutboxContinuationTransfer.offer(this, "TARGET") == null) {
            if (move.sourceResource != writer.resourceId) throw MigrationBatchConflict()
            return
        }
        if (fetchAll("SELECT 1 WHERE to_regclass('public.nd_outbox_continuation_origin') IS NOT NULL").isEmpty() ||
            fetchAll("""
                SELECT 1 FROM nd_outbox_continuation_origin
                WHERE resource_id=:resource AND generation=:generation AND successor=:source
                  AND migration_id<>:migration AND resource_id<>:target AND target_incarnation<>CAST(:incarnation AS uuid)
            """.trimIndent(), binding + mapOf("source" to move.sourceResource, "migration" to move.migration,
                "target" to move.targetResource, "incarnation" to move.targetIncarnation)).isEmpty())
            throw MigrationBatchConflict()
    }

    private suspend fun DbContext.startDrain(row: Row, graceMillis: Long): Long {
        row.longOrNull("deadline")?.let { return it }
        if (!row.boolean("writable")) throw OutboxWriterUnavailable()
        return fetchAll("""
            UPDATE nd_outbox_writer SET drain_deadline=date_trunc('milliseconds',clock_timestamp())
                + CAST(:grace AS bigint)*interval '1 millisecond'
            WHERE $matchingWriter RETURNING (extract(epoch FROM drain_deadline)*1000)::bigint AS deadline
        """.trimIndent(), binding + ("grace" to graceMillis)).single().long("deadline")
    }

    /** False while prior work can still finish. Freeze revokes unresolved leases without erasing their identity. */
    suspend fun freeze(): Boolean = bridge.maintenance(read = false) { row ->
        if (row.longOrNull("deadline") == null) throw OutboxWriterUnavailable()
        if (!row.boolean("writable")) return@maintenance true
        val waiting = fetchAll("""
            SELECT EXISTS(SELECT 1 FROM nd_outbox o CROSS JOIN nd_outbox_writer w
                WHERE w.singleton AND o.delivery_state='LEASED'
                  AND LEAST(o.lease_until,w.drain_deadline,to_timestamp(o.accept_until))>clock_timestamp()) AS waiting
        """.trimIndent()).single().boolean("waiting")
        if (waiting) return@maintenance false
        val queryDispatch = fetchAll("""
            SELECT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_result_target')
                AND attname='query_dispatch' AND NOT attisdropped) AS installed
        """.trimIndent()).single().boolean("installed")
        if (queryDispatch) {
            val queryWaiting = fetchAll("""
                SELECT 1 FROM nd_result_target t JOIN nd_submission s USING (operation_id)
                CROSS JOIN nd_outbox_writer w
                WHERE w.singleton AND t.query_dispatch->>'token' IS NOT NULL AND LEAST(
                    (t.query_dispatch->>'leaseUntil')::bigint,
                    CASE WHEN t.query_dispatch->>'state'='HANDED_OFF' THEN s.retention_until ELSE t.accept_until END * 1000,
                    floor(extract(epoch FROM w.drain_deadline)*1000)::bigint
                )>floor(extract(epoch FROM clock_timestamp())*1000)::bigint LIMIT 1
            """.trimIndent()).isNotEmpty()
            if (queryWaiting) return@maintenance false
            execute("""
                UPDATE nd_result_target SET query_dispatch=jsonb_build_object('state','RETRY',
                    'attempts',(query_dispatch->>'attempts')::integer,'lastFailure','UNCONFIRMED')
                WHERE query_dispatch->>'state'='LEASED'
            """.trimIndent())
            execute("""
                UPDATE nd_result_target SET query_dispatch=query_dispatch-'token'-'leaseUntil'-'nextPollAt'
                WHERE query_dispatch->>'state'='HANDED_OFF' AND query_dispatch->>'token' IS NOT NULL
            """.trimIndent())
        }
        // Any network side effect is still unknown, including one with a late receipt.
        execute("""
            UPDATE nd_outbox SET delivery_state='RETRY_WAIT',lease_token=NULL,lease_until=NULL,
                last_outcome='UNCONFIRMED',next_attempt_at=clock_timestamp()
            WHERE delivery_state='LEASED'
        """.trimIndent())
        check(execute("UPDATE nd_outbox_writer SET writable=false WHERE $matchingWriter", binding) == 1L)
        true
    }

    /** Hash all frozen submission and delivery facts; this digest is part of the trusted cutover plan. */
    suspend fun manifestDigest(): String = bridge.maintenance(read = true) { row ->
        requireFrozen(row.longOrNull("deadline"), row.boolean("writable"))
        OutboxCopy.manifest(this)
    }

    suspend fun exportPage(after: String?, limit: Int): OutboxCopyPage? = bridge.maintenance(read = true) { row ->
        requireFrozen(row.longOrNull("deadline"), row.boolean("writable"))
        OutboxCopy.export(this, after, limit)
    }

    private fun requireFrozen(deadline: Long?, writable: Boolean) {
        if (deadline == null || writable) throw OutboxWriterUnavailable()
    }
}

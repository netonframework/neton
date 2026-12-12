package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

/** Source-side maintenance for one PostgreSQL Outbox writer. Authorize callers before using this API. */
class OutboxMigrationGate(db: DbContext, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }

    private val binding = mapOf("resource" to writer.resourceId, "generation" to writer.generation)
    private val matchingWriter = "singleton AND resource_id=:resource AND generation=:generation"
    private val bridge = DurableTransactionBridge(db, writer)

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
        if (binding != mapOf("resource" to move.sourceResource, "generation" to move.sourceEpoch))
            throw MigrationBatchConflict()
        val replay = bridge.maintenance(read = true) { row ->
            if (!OutboxContinuationTransfer.installed(this) || !OutboxContinuationTransfer.hasProfile(this))
                throw MigrationBatchConflict()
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
            val pinned = OutboxContinuationTransfer.offer(this, "SOURCE")
            if (pinned != null && pinned != proof) throw MigrationBatchConflict()
            if (pinned == null) {
                if (row.longOrNull("deadline") != null || !row.boolean("writable")) throw MigrationBatchConflict()
                OutboxContinuationTransfer.pin(this, move, "SOURCE", proof.offerId)
            }
            startDrain(row, graceMillis)
        }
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

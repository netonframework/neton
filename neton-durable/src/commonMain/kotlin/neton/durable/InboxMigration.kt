package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

@Serializable
enum class InboxProfile { ASYNC, COMMITTED }

/** Closed or contended Inbox. This is not an authoritative missing receipt. */
class InboxUnavailable : IllegalStateException("Inbox is unavailable on this writer")

internal const val inboxWhere = "namespace=:ns AND tenant=:tenant AND source_id=:src AND target_id=:dst"

internal suspend fun DbContext.inboxLock(scope: InboxScope, exclusive: Boolean = false,
    authorityRead: Boolean = false): Boolean {
    check(inTransaction())
    if (authorityRead) {
        limitDurableWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt(), requireReadCommitted = true)
    } else limitDurableWaits(requireReadCommitted = true)
    val lock = if (exclusive) "pg_try_advisory_xact_lock" else "pg_try_advisory_xact_lock_shared"
    val row = fetchAll("""
        SELECT CASE WHEN to_regclass('public.nd_inbox_restore_quarantine') IS NULL THEN
          $lock(hashtextextended(jsonb_build_array('neton-inbox-v1',CAST(:ns AS text),
            CAST(:tenant AS text),CAST(:src AS text),CAST(:dst AS text))::text,0)) ELSE false END AS held,
          to_regclass('public.nd_result_pool_move_scope') IS NOT NULL AS pooled_moves
    """.trimIndent(), scope.params()).single()
    if (!row.boolean("held")) throw InboxUnavailable()
    return row.boolean("pooled_moves")
}

internal suspend fun DbContext.inboxAdmission(scope: InboxScope, profile: InboxProfile) {
    val pooledMoves = inboxLock(scope)
    val fence = inboxFence(scope)
    if (fence == null) {
        if (pooledMoves && fetchAll("SELECT 1 FROM nd_result_pool_move_scope WHERE $inboxWhere",
                scope.params()).isNotEmpty()) throw InboxUnavailable()
        return
    }
    if (!fence.boolean("authoritative") || fence.string("profile") != profile.name) throw InboxUnavailable()
    requirePoolEvidence(scope, fence)
}

/** A routed read is stricter than ordinary admission: an unprovisioned database is not the target. */
internal suspend fun DbContext.inboxAuthorityAdmission(scope: InboxScope, profile: InboxProfile,
    proof: MigrationActivationReceipt) {
    inboxLock(scope, authorityRead = true)
    val fence = inboxFence(scope) ?: throw InboxUnavailable()
    if (!fence.boolean("authoritative") || fence.string("profile") != profile.name ||
        !fence.matchesPlan(proof.plan) || fence.stringOrNull("activation_group") != proof.activationGroup ||
        fence.string("activation_id") != proof.receiptId || fence.string("retirement_id") != proof.retirementId ||
        fence.long("manifest_version") != proof.manifestVersion || fence.string("source_snapshot_digest") != proof.manifestDigest)
        throw InboxUnavailable()
    requirePoolEvidence(scope, fence)
}

// A pool activation covers several scopes. Bind this key to the immutable copy evidence,
// not to the live Inbox rows or charges which may legitimately change after opening.
private suspend fun DbContext.requirePoolEvidence(scope: InboxScope, fence: Row) {
    if (!fence.boolean("pooled")) return
    val raw = fetchAll("""
        SELECT m.snapshot::text AS snapshot FROM nd_result_pool_move_scope s
        JOIN nd_result_pool_move m USING (resource_id)
        WHERE $inboxWhere AND m.resource_id=:resource AND m.standby AND m.snapshot->'offer'=m.offer
          AND m.pool_id=m.offer->'move'->>'poolId' AND m.offer_id::text=m.offer->'move'->>'offerId'
          AND m.outstanding_limit=(m.offer->'move'->>'outstandingLimit')::integer
    """.trimIndent(), scope.params() + ("resource" to fence.string("resource_id")))
        .singleOrNull()?.string("snapshot") ?: throw InboxUnavailable()
    val snapshot = try {
        Json.decodeFromString<ResultPoolSnapshot>(raw)
    } catch (_: IllegalArgumentException) {
        throw InboxUnavailable()
    }
    val move = snapshot.offer.move
    if (fence.string("profile") != "ASYNC" || scope !in move.scopes ||
        snapshot.scopes.map { it.scope } != move.scopes ||
        snapshot.scopes.sumOf { it.rows } != fence.long("cursor_pos")) throw InboxUnavailable()
    // Use the same canonical serialization as ResultPoolMigration.digestPlan, not jsonb::text.
    val digest = fence.string("source_snapshot_digest")
    val plan = fence.string("plan_digest")
    if (!fence.matchesPlan(MigrationCutoverPlan(move.migration, plan, move.sourceResource, move.sourceEpoch,
            move.targetResource, move.targetIncarnation, move.targetEpoch, digest)) ||
        fetchAll("SELECT 1 WHERE encode(sha256(convert_to(:snapshot,'UTF8')),'hex')=:digest",
            mapOf("snapshot" to ("neton-result-pool-snapshot-v1:" +
                Json.encodeToString(ResultPoolSnapshot.serializer(), snapshot)), "digest" to digest)).isEmpty())
        throw InboxUnavailable()
}

internal suspend fun DbContext.isInboxSource(resource: String): Boolean =
    fetchAll("SELECT to_regclass('public.nd_inbox_cutover') IS NOT NULL AS present").single().boolean("present") &&
        fetchAll("SELECT 1 FROM public.nd_inbox_cutover WHERE resource_id=:resource LIMIT 1",
            mapOf("resource" to resource)).isNotEmpty()

// A damaged control chain must not make a fenced scope look like a never-migrated writer.
private suspend fun DbContext.inboxFence(scope: InboxScope): Row? = fetchAll("""
    SELECT f.profile,f.standby,f.opened,f.resource_id,p.source_snapshot_digest,p.activation_group,c.plan_digest,c.cursor_pos,
           kind.pooled,history.complete,
           p.migration_id,p.source_resource,p.source_epoch,p.target_resource,p.target_epoch,p.target_incarnation::text AS incarnation,
           a.receipt_id::text AS activation_id,a.retirement_id::text AS retirement_id,a.manifest_version,
           (f.standby AND f.opened AND history.complete AND f.resource_id=p.target_resource AND NOT p.outbox_managed
            AND c.phase='ACTIVATED' AND c.verified_version=c.manifest_version AND c.verified_digest=p.source_snapshot_digest
            AND c.plan_digest=encode(sha256(convert_to(CASE WHEN kind.pooled THEN
                'neton-result-pool-plan-v1:' || p.source_snapshot_digest
              ELSE jsonb_build_array('neton-inbox-plan-v1',f.namespace,f.tenant,f.source_id,f.target_id,f.profile,
                p.migration_id,p.source_resource,p.source_epoch,p.target_resource,p.target_epoch,
                p.target_incarnation::text,p.source_snapshot_digest)::text END,'UTF8')),'hex')
            AND a.manifest_version=c.manifest_version AND a.manifest_digest=p.source_snapshot_digest) IS TRUE AS authoritative
    FROM nd_inbox_cutover f LEFT JOIN nd_migration_cutover p USING (resource_id)
    LEFT JOIN nd_migration_control c USING (resource_id,migration_id)
    LEFT JOIN nd_migration_activation a USING (resource_id,migration_id)
    CROSS JOIN LATERAL (SELECT coalesce((to_jsonb(f)->>'result_pool_managed')::boolean,false) AS pooled) kind
    -- Live receipts can advance after activation. Validate the immutable page chain instead.
    CROSS JOIN LATERAL (
        SELECT (count(*)=c.manifest_version AND coalesce(max(page.cursor_after),0)=c.cursor_pos
            AND coalesce(bool_and(page.manifest_version=page.ordinal AND page.cursor_before=page.previous
                AND page.cursor_after-page.cursor_before BETWEEN 1 AND 4),true)) IS TRUE AS complete
        FROM (
            SELECT b.manifest_version,b.cursor_before,b.cursor_after,
                row_number() OVER pages AS ordinal,lag(b.cursor_after,1,0::bigint) OVER pages AS previous
            FROM nd_migration_batch b
            WHERE (b.resource_id,b.migration_id)=(c.resource_id,c.migration_id)
            WINDOW pages AS (ORDER BY b.manifest_version)
        ) page
    ) history
    WHERE $inboxWhere
""".trimIndent(), scope.params()).singleOrNull()

private fun Row.matchesPlan(plan: MigrationCutoverPlan) =
    stringOrNull("plan_digest") == plan.planDigest && string("migration_id") == plan.migration &&
        string("source_resource") == plan.sourceResource && long("source_epoch") == plan.sourceEpoch &&
        string("target_resource") == plan.targetResource && long("target_epoch") == plan.targetEpoch &&
        string("incarnation") == plan.targetIncarnation && string("source_snapshot_digest") == plan.sourceSnapshotDigest

@Serializable
data class InboxMove(
    val scope: InboxScope, val profile: InboxProfile, val migration: String, val sourceResource: String,
    val sourceEpoch: Long, val targetResource: String, val targetEpoch: Long, val targetIncarnation: String,
)

@Serializable
data class InboxMigrationPlan(val move: InboxMove, val cutover: MigrationCutoverPlan)

@Serializable
data class InboxCopyPage(val cursor: Long, val rowCount: Int, val rows: String, val digest: String)

/** One bounded, inline Inbox scope; callers authenticate control traffic and provision standby before serving it. */
class InboxMigration(private val db: DbContext, private val resource: String, private val epoch: Long,
    private val incarnation: String? = null) {
    init { require(db.dialect is PostgresDialect && epoch >= 0) }

    private val batches = MigrationBatches(db, resource)

    /** Local effects are transactional: exclusive admission proves none are running. Unused claims stay fenced. */
    suspend fun freeze(move: InboxMove, controller: String, leaseMillis: Long): InboxMigrationPlan = maintenance {
        validate(move, standby = false)
        inboxLock(move.scope, exclusive = true)
        val existing = inboxFence(move.scope)
        val digest = existing?.string("source_snapshot_digest") ?: InboxSnapshot.manifest(this, move)
        val plan = plan(move, digest)
        if (existing == null) register(plan, controller, leaseMillis, standby = false)
        else requireFence(plan, existing, standby = false)
        plan
    }

    /** Reserve one empty scope on this exact target incarnation. Never expose an unprovisioned standby. */
    suspend fun reserve(plan: InboxMigrationPlan, controller: String, leaseMillis: Long, activationGroup: String? = null) = maintenance {
        require(activationGroup == null || inboxHash(activationGroup))
        validatePlan(plan, standby = true)
        inboxLock(plan.move.scope, exclusive = true)
        val existing = inboxFence(plan.move.scope)
        if (existing != null) {
            requireFence(plan, existing, standby = true)
            if (existing.stringOrNull("activation_group") != activationGroup) throw MigrationBatchConflict()
        }
        else {
            InboxSnapshot.requireEmpty(this, plan.move)
            register(plan, controller, leaseMillis, standby = true, activationGroup = activationGroup)
        }
    }

    suspend fun exportPage(plan: InboxMigrationPlan, cursor: Long, limit: Int): InboxCopyPage? = maintenance {
        validatePlan(plan, standby = false)
        inboxLock(plan.move.scope)
        requireFence(plan, inboxFence(plan.move.scope), standby = false)
        InboxSnapshot.export(this, plan.move, cursor, limit)
    }

    suspend fun copy(authority: MigrationAuthority, plan: InboxMigrationPlan, batch: MigrationBatch,
        page: InboxCopyPage): MigrationBatchReceipt {
        check(!db.inTransaction())
        db.validatePlan(plan, standby = true)
        requireAuthority(authority, plan)
        InboxSnapshot.validate(db, plan.move, batch, page)
        requireFence(plan, db.inboxFence(plan.move.scope), standby = true)
        return batches.commit(authority, batch) {
            inboxLock(plan.move.scope)
            requireFence(plan, inboxFence(plan.move.scope), standby = true)
            InboxSnapshot.applyPage(this, plan.move, page)
        }
    }

    suspend fun verify(authority: MigrationAuthority, plan: InboxMigrationPlan, version: Long): Boolean {
        val digest = plan.cutover.sourceSnapshotDigest
        var originalCutover: String? = null
        return batches.recordVerifiedChecked(authority, version, digest, lockMillis = 2_000) {
            currentCoroutineContext().ensureActive()
            validatePlan(plan, standby = true)
            requireAuthority(authority, plan)
            if (originalCutover == null) {
                inboxLock(plan.move.scope, exclusive = true)
            }
            val cutover = fetchAll("""
                SELECT to_jsonb(p)::text AS binding FROM nd_migration_cutover p
                WHERE resource_id=:resource AND migration_id=:migration AND NOT outbox_managed
            """.trimIndent(), mapOf("resource" to resource, "migration" to authority.migration))
                .singleOrNull()?.string("binding") ?: throw MigrationBatchConflict()
            if (originalCutover != null && originalCutover != cutover) throw MigrationBatchConflict()
            originalCutover = cutover
            if (standbyManifest(plan) != digest) throw MigrationBatchConflict()
        }
    }

    private suspend fun DbContext.standbyManifest(plan: InboxMigrationPlan): String {
        val fence = inboxFence(plan.move.scope) ?: throw MigrationBatchConflict()
        requireFence(plan, fence, standby = true)
        if (!fence.boolean("complete")) throw MigrationBatchConflict()
        return InboxSnapshot.manifest(this, plan.move, fence.long("cursor_pos"))
    }

    suspend fun reservation(plan: InboxMigrationPlan): InboxMigrationPlan? = reservationWithGroup(plan, null)

    suspend fun reservation(plan: InboxMigrationPlan, expectedActivationGroup: String): InboxMigrationPlan? {
        require(inboxHash(expectedActivationGroup))
        return reservationWithGroup(plan, expectedActivationGroup)
    }

    private suspend fun reservationWithGroup(plan: InboxMigrationPlan, group: String?): InboxMigrationPlan? {
        val verified = batches.verifiedInboxReservation(plan.cutover) {
            validatePlan(plan, standby = true)
            inboxLock(plan.move.scope, exclusive = true)
            if (inboxFence(plan.move.scope)?.stringOrNull("activation_group") != group ||
                standbyManifest(plan) != plan.cutover.sourceSnapshotDigest) throw MigrationBatchConflict()
        }
        return plan.takeIf { verified }
    }

    suspend fun retirement(plan: InboxMigrationPlan): MigrationRetirementReceipt? {
        db.requireStandaloneInbox()
        db.transaction {
            limitDurableWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
            validatePlan(plan, standby = false)
            requireFence(plan, inboxFence(plan.move.scope), standby = false)
        }
        return batches.retirement(plan.cutover)?.takeIf { it.outboxManifest == null }
    }

    suspend fun retire(authority: MigrationAuthority, plan: InboxMigrationPlan,
        trustedReservation: suspend (InboxMigrationPlan) -> InboxMigrationPlan?): MigrationRetirementReceipt {
        requireAuthority(authority, plan)
        retirement(plan)?.let { return it }
        return batches.retireInbox(authority, plan, this, trustedReservation)
    }

    internal suspend fun checkFrozenInbox(tx: DbContext, plan: InboxMigrationPlan) = with(tx) {
        check(this === db)
        inboxLock(plan.move.scope, exclusive = true)
        requireFence(plan, inboxFence(plan.move.scope), standby = false)
        if (InboxSnapshot.manifest(this, plan.move) != plan.cutover.sourceSnapshotDigest) throw MigrationBatchConflict()
    }

    suspend fun activate(authority: MigrationAuthority, plan: InboxMigrationPlan, version: Long,
        trustedRetirement: suspend (InboxMigrationPlan) -> MigrationRetirementReceipt?): MigrationActivationReceipt =
        activate(authority, plan, version, trustedRetirement, null)

    suspend fun activateGrouped(authority: MigrationAuthority, plan: InboxMigrationPlan, version: Long,
        barrier: MigrationActivationBarrier): MigrationActivationReceipt = activate(authority, plan, version, { null }, barrier)

    private suspend fun activate(authority: MigrationAuthority, plan: InboxMigrationPlan, version: Long,
        trustedRetirement: suspend (InboxMigrationPlan) -> MigrationRetirementReceipt?,
        barrier: MigrationActivationBarrier?): MigrationActivationReceipt {
        check(!db.inTransaction())
        db.validatePlan(plan, standby = true)
        requireAuthority(authority, plan)
        val initial = db.inboxFence(plan.move.scope) ?: throw MigrationBatchConflict()
        requireFence(plan, initial, standby = true, allowOpened = true)
        // Generic activation returns a historical receipt on retry without invoking admit or the
        // retirement reader. Bind that fast path to the same group and exact source retirement.
        val group = initial.stringOrNull("activation_group")
        if ((group == null) != (barrier == null)) throw MigrationBatchConflict()
        val member = MigrationGroupMember(plan.cutover, version, plan.cutover.sourceSnapshotDigest)
        val groupedProof = barrier?.let {
            val proof = it.retirement(member) ?: throw MigrationBatchConflict()
            if (group == null || proof.outboxManifest != null || !it.matches(group, member, proof))
                throw MigrationBatchConflict()
            proof
        }
        val admit: suspend DbContext.() -> Unit = {
            inboxLock(plan.move.scope, exclusive = true)
            if (standbyManifest(plan) != plan.cutover.sourceSnapshotDigest) throw MigrationBatchConflict()
            check(execute("UPDATE nd_inbox_cutover SET opened=true WHERE $inboxWhere", plan.move.scope.params()) == 1L)
        }
        val receipt = batches.activateInbox(authority, plan, version, this, barrier,
            { trustedRetirement(it)?.takeIf { proof -> proof.outboxManifest == null } }, admit)
        // Generic activation replay does not invoke our admission callback.
        val opened = db.inboxFence(plan.move.scope)
        requireFence(plan, opened, standby = true, allowOpened = true)
        if (opened?.boolean("opened") != true || opened.stringOrNull("activation_group") != group ||
            opened.string("activation_id") != receipt.receiptId || opened.string("retirement_id") != receipt.retirementId ||
            opened.long("manifest_version") != version ||
            (groupedProof != null && groupedProof.receiptId != receipt.retirementId)) throw MigrationBatchConflict()
        return receipt
    }

    internal suspend fun checkInstalledInbox(tx: DbContext, plan: InboxMigrationPlan) = with(tx) {
        check(this === db)
        val fence = inboxFence(plan.move.scope) ?: throw MigrationBatchConflict()
        requireFence(plan, fence, standby = true, allowOpened = true)
        if (!fence.boolean("opened") ||
            InboxSnapshot.manifest(this, plan.move, fence.long("cursor_pos")) != plan.cutover.sourceSnapshotDigest)
            throw MigrationBatchConflict()
    }

    private suspend fun <T> maintenance(work: suspend DbContext.() -> T): T {
        check(!db.inTransaction())
        return db.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(lockMillis = 2_000, statementMillis = 8_000)
            work()
        }
    }

    private fun validate(move: InboxMove, standby: Boolean) {
        require(listOf(move.migration, move.sourceResource, move.targetResource).all { it.length in 1..128 && '\u0000' !in it })
        require(move.sourceResource != move.targetResource && move.sourceEpoch >= 0 && move.targetEpoch >= 0 &&
            uuid.matches(move.targetIncarnation))
        require(if (standby) resource == move.targetResource && epoch == move.targetEpoch && incarnation == move.targetIncarnation
            else resource == move.sourceResource && epoch == move.sourceEpoch)
    }

    private suspend fun DbContext.validatePlan(value: InboxMigrationPlan, standby: Boolean) {
        validate(value.move, standby)
        if (value != plan(value.move, value.cutover.sourceSnapshotDigest)) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.plan(move: InboxMove, snapshot: String): InboxMigrationPlan {
        require(inboxHash(snapshot))
        val digest = fetchAll("""
            SELECT encode(sha256(convert_to(jsonb_build_array('neton-inbox-plan-v1',CAST(:ns AS text),
                CAST(:tenant AS text),CAST(:src AS text),CAST(:dst AS text),CAST(:profile AS text),
                CAST(:migration AS text),CAST(:source AS text),CAST(:source_epoch AS bigint),CAST(:target AS text),
                CAST(:target_epoch AS bigint),CAST(:incarnation AS text),CAST(:snapshot AS text))::text,'UTF8')),'hex') AS digest
        """.trimIndent(), move.scope.params() + move.params() + ("snapshot" to snapshot)).single().string("digest")
        return InboxMigrationPlan(move, MigrationCutoverPlan(move.migration, digest, move.sourceResource,
            move.sourceEpoch, move.targetResource, move.targetIncarnation, move.targetEpoch, snapshot))
    }

    private suspend fun DbContext.register(plan: InboxMigrationPlan, controller: String, leaseMillis: Long, standby: Boolean,
        activationGroup: String? = null) {
        require(controller.length in 1..128 && '\u0000' !in controller && leaseMillis in 1..120_000)
        val args = plan.move.params() + mapOf("resource" to resource, "plan" to plan.cutover.planDigest,
            "snapshot" to plan.cutover.sourceSnapshotDigest, "token" to controller, "lease" to leaseMillis, "standby" to standby)
        if (execute("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase,
                verified_version,verified_digest)
            VALUES (:resource,:migration,:plan,:token,clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond',
                'FROZEN',CASE WHEN :standby THEN NULL ELSE 0 END,CASE WHEN :standby THEN NULL ELSE :snapshot END)
            ON CONFLICT DO NOTHING
        """.trimIndent(), args.filterKeys { it in setOf("resource", "migration", "plan", "token", "lease", "standby", "snapshot") }) != 1L)
            throw MigrationBatchConflict()
        check(execute("""
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES (:resource,:migration,:source,:source_epoch,:target,CAST(CAST(:incarnation AS text) AS uuid),:target_epoch,:snapshot,:group)
        """.trimIndent(), (args - setOf("profile", "plan", "token", "lease", "standby")) + ("group" to activationGroup)) == 1L)
        check(execute("""
            INSERT INTO nd_inbox_cutover(namespace,tenant,source_id,target_id,profile,resource_id,standby)
            VALUES (:ns,:tenant,:src,:dst,:profile,:resource,:standby)
        """.trimIndent(), plan.move.scope.params() + mapOf("profile" to plan.move.profile.name,
            "resource" to resource, "standby" to standby)) == 1L)
    }

    private fun requireFence(plan: InboxMigrationPlan, row: Row?, standby: Boolean, allowOpened: Boolean = false) {
        if (row == null || row.boolean("standby") != standby || (!allowOpened && row.boolean("opened")) ||
            row.string("profile") != plan.move.profile.name || row.string("resource_id") != resource ||
            !row.matchesPlan(plan.cutover) || (row.boolean("opened") && !row.boolean("authoritative")))
            throw MigrationBatchConflict()
    }

    private fun requireAuthority(authority: MigrationAuthority, plan: InboxMigrationPlan) {
        if (authority.migration != plan.move.migration || authority.planDigest != plan.cutover.planDigest)
            throw MigrationBatchConflict()
    }

    private fun InboxMove.params() = mapOf("profile" to profile.name, "migration" to migration,
        "source" to sourceResource, "source_epoch" to sourceEpoch, "target" to targetResource,
        "target_epoch" to targetEpoch, "incarnation" to targetIncarnation)

    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}

internal fun inboxHash(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

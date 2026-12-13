package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

/** One pinned offer on a distinct, empty writer. The roster includes inactive/empty scopes. */
@Serializable
data class ResultPoolMove(
    val poolId: String, val outstandingLimit: Int, val scopes: List<InboxScope>, val offerId: String,
    val migration: String, val sourceResource: String, val sourceEpoch: Long,
    val targetResource: String, val targetEpoch: Long, val targetIncarnation: String,
)

@Serializable
data class ResultPoolOffer(val move: ResultPoolMove)

@Serializable
data class ResultPoolScopeSnapshot(
    val scope: InboxScope, val rows: Long, val digest: String,
    val auditDigests: Map<String, String> = emptyMap(),
)

@Serializable
data class ResultPoolSnapshot(
    val offer: ResultPoolOffer, val scopes: List<ResultPoolScopeSnapshot>, val chargeIds: List<String>,
)

@Serializable
data class ResultPoolMigrationPlan(val snapshot: ResultPoolSnapshot, val cutover: MigrationCutoverPlan) {
    /** Use with InboxAuthorityRead for the original key on any enrolled scope. */
    fun inbox(scope: InboxScope): InboxMigrationPlan {
        val move = snapshot.offer.move
        require(scope in move.scopes)
        return InboxMigrationPlan(move.inbox(scope), cutover)
    }
}

@Serializable
data class ResultPoolCopyPage(val cursor: Long, val scope: InboxScope, val page: InboxCopyPage, val digest: String)

/**
 * PostgreSQL-only whole-pool transfer. The caller owns trusted control channels and must not expose
 * the target as a writer until it has committed activation. Migration work requires a maintenance role.
 */
class ResultPoolMigration private constructor(
    private val db: DbContext, private val resource: String, private val epoch: Long,
    private val incarnation: String?, private val previous: MigrationActivationReceipt?,
    private val completion: MigrationGroupCompletion? = null,
) {
    constructor(db: DbContext, resource: String, epoch: Long, incarnation: String? = null) :
        this(db, resource, epoch, incarnation, null)

    init { require(db.dialect is PostgresDialect && epoch >= 0) }

    private val batches = MigrationBatches(db, resource)
    private val key = mapOf("resource" to resource)
    private val rosterKey = previous?.let { mapOf("resource" to it.plan.targetResource) } ?: key

    /** Use this identity in the next offer, including after a controller restart. */
    val sourceResource: String get() = resource

    /** V069: a single member's activation cannot prove that its entire group finished opening. */
    suspend fun successor(receipt: MigrationActivationReceipt): ResultPoolMigration = next(receipt, null)

    /** V070: a grouped predecessor also requires every original member's linked activation. */
    suspend fun successor(receipt: MigrationActivationReceipt, completion: MigrationGroupCompletion): ResultPoolMigration =
        next(receipt, completion)

    private suspend fun next(receipt: MigrationActivationReceipt, proof: MigrationGroupCompletion?): ResultPoolMigration {
        check(!db.inTransaction())
        val plan = receipt.plan
        if (previous != null || (receipt.activationGroup == null) != (proof == null) ||
            (proof != null && !proof.contains(receipt)) || resource != plan.targetResource || epoch != plan.targetEpoch ||
            incarnation != plan.targetIncarnation || receipt.manifestDigest != plan.sourceSnapshotDigest ||
            db.fetchAll("SELECT 1 WHERE to_regclass('public.nd_result_pool_successor') IS NOT NULL AND $migrationRestoreOpen").isEmpty())
            throw MigrationBatchConflict()
        val activation = batches.authorityReader(receipt.activationGroup)(plan, receipt.manifestVersion, receipt.manifestDigest)
        if (activation != receipt) throw MigrationBatchConflict()
        return ResultPoolMigration(db, "pool-next:" + receipt.receiptId, epoch, null, receipt, proof)
    }

    suspend fun reserveTarget(move: ResultPoolMove): ResultPoolOffer {
        val offer = ResultPoolOffer(canonical(move, standby = true))
        return maintenance {
            lockRoster(offer.move, ddlFence = true)
            val existing = moveRow()
            if (existing != null) {
                requireOffer(existing, offer, standby = true)
                requireRoster(offer.move)
            } else {
                requirePoolGuards()
                if (fetchAll("SELECT 1 FROM nd_async_result_pool WHERE pool_id=:pool", pool(offer.move)).isNotEmpty())
                    throw MigrationBatchConflict()
                for (scope in offer.move.scopes) {
                    noExistingFence(scope)
                    if (fetchAll("SELECT 1 FROM nd_async_result_pool_member WHERE $inboxWhere", scope.params()).isNotEmpty())
                        throw MigrationBatchConflict()
                    InboxSnapshot.requireEmpty(this, offer.move.inbox(scope))
                }
                insertMove(offer, standby = true)
                requireRoster(offer.move)
            }
            offer
        }
    }

    /** Use only on the authenticated, pinned target control channel. */
    suspend fun offer(move: ResultPoolMove): ResultPoolOffer? = maintenance {
        val expected = ResultPoolOffer(canonical(move, standby = true))
        val row = moveRow() ?: return@maintenance null
        requireOffer(row, expected, standby = true)
        requireRoster(expected.move)
        expected
    }

    suspend fun freeze(move: ResultPoolMove, controller: String, leaseMillis: Long,
        readTrustedOffer: suspend (ResultPoolMove) -> ResultPoolOffer?): ResultPoolMigrationPlan {
        check(!db.inTransaction())
        val expected = ResultPoolOffer(canonical(move, standby = false))
        // A lost source response can be recovered even if the target is temporarily unreachable.
        db.moveRow()?.let { return db.existingSource(it, expected) }
        if (readTrustedOffer(expected.move) != expected) throw MigrationBatchConflict()
        return maintenance {
            lockRoster(expected.move, ddlFence = true)
            val existing = moveRow()
            if (existing != null) return@maintenance existingSource(existing, expected)
            if (fetchAll("SELECT outstanding_limit FROM nd_async_result_pool WHERE pool_id=:pool", pool(expected.move))
                    .singleOrNull()?.int("outstanding_limit") != expected.move.outstandingLimit ||
                enrolled(expected.move) != expected.move.scopes) throw MigrationBatchConflict()
            if (previous == null) {
                expected.move.scopes.forEach { noExistingFence(it) }
                insertMove(expected, standby = false)
                requireRoster(expected.move)
            } else {
                requireRoster(expected.move)
                if (expected.move.targetEpoch <= epoch || expected.move.targetResource == previous.plan.targetResource ||
                    expected.move.targetIncarnation == previous.plan.targetIncarnation ||
                    fetchAll("SELECT 1 FROM nd_result_pool_successor WHERE predecessor=:resource", rosterKey).isNotEmpty())
                    throw MigrationBatchConflict()
            }
            val scopes = scopeSnapshots(expected)
            val charges = requiredCharges()
            if (charges != storedCharges(expected.move) || charges.size > expected.move.outstandingLimit)
                throw MigrationBatchConflict()
            val snapshot = ResultPoolSnapshot(expected, scopes, charges)
            val plan = digestPlan(snapshot)
            register(plan, controller, leaseMillis, standby = false)
            requireBound(plan, standby = false)
            plan
        }
    }

    /** Read the committed aggregate source freeze without starting or changing it. */
    suspend fun frozen(move: ResultPoolMove): ResultPoolMigrationPlan? {
        check(!db.inTransaction())
        val offer = ResultPoolOffer(canonical(move, standby = false))
        return db.moveRow()?.let { db.existingSource(it, offer) }
    }

    suspend fun bindTarget(plan: ResultPoolMigrationPlan, controller: String, leaseMillis: Long,
        readTrustedFrozen: suspend (ResultPoolMove) -> ResultPoolMigrationPlan?) =
        bindTargetWithGroup(plan, controller, leaseMillis, null, readTrustedFrozen)

    /** The group digest must come from verified deployment configuration, not a control request. */
    suspend fun bindGroupedTarget(plan: ResultPoolMigrationPlan, controller: String, leaseMillis: Long,
        expectedActivationGroup: String, readTrustedFrozen: suspend (ResultPoolMove) -> ResultPoolMigrationPlan?) =
        bindTargetWithGroup(plan, controller, leaseMillis, requireGroup(expectedActivationGroup), readTrustedFrozen)

    private suspend fun bindTargetWithGroup(plan: ResultPoolMigrationPlan, controller: String, leaseMillis: Long,
        activationGroup: String?,
        readTrustedFrozen: suspend (ResultPoolMove) -> ResultPoolMigrationPlan?) {
        check(!db.inTransaction())
        db.validate(plan, standby = true)
        val offer = plan.snapshot.offer
        val initial = db.moveRow() ?: throw MigrationBatchConflict()
        requireOffer(initial, offer, standby = true)
        if (initial.stringOrNull("snapshot") != null) {
            db.requireBound(plan, standby = true, opened = null, activationGroup = activationGroup)
            return
        }
        if (readTrustedFrozen(offer.move) != plan) throw MigrationBatchConflict()
        maintenance {
            lockRoster(offer.move)
            val row = moveRow() ?: throw MigrationBatchConflict()
            requireOffer(row, offer, standby = true)
            requireRoster(offer.move)
            if (row.stringOrNull("snapshot") != null) {
                requireBound(plan, standby = true, opened = null, activationGroup = activationGroup)
            } else {
                // Provisional fences have blocked new writes since reserveTarget.
                offer.move.scopes.forEach { InboxSnapshot.requireEmpty(this, offer.move.inbox(it)) }
                register(plan, controller, leaseMillis, standby = true, activationGroup = activationGroup)
            }
        }
    }

    suspend fun exportPage(plan: ResultPoolMigrationPlan, cursor: Long, limit: Int): ResultPoolCopyPage? = maintenance {
        validate(plan, standby = false)
        requireBound(plan, standby = false)
        require(limit in 1..4 && cursor in 0..plan.totalRows())
        if (cursor == plan.totalRows()) return@maintenance null
        val (scope, offset) = segment(plan, cursor)
        inboxLock(scope.scope)
        val page = InboxSnapshot.export(this, plan.snapshot.offer.move.inbox(scope.scope), cursor - offset, limit)
            ?: throw MigrationBatchConflict()
        ResultPoolCopyPage(cursor, scope.scope, page, pageDigest(plan, cursor, scope.scope, page.digest))
    }

    suspend fun copy(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, batch: MigrationBatch,
        page: ResultPoolCopyPage): MigrationBatchReceipt = copyWithGroup(authority, plan, batch, page, null)

    suspend fun copy(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, batch: MigrationBatch,
        page: ResultPoolCopyPage, expectedActivationGroup: String): MigrationBatchReceipt =
        copyWithGroup(authority, plan, batch, page, requireGroup(expectedActivationGroup))

    private suspend fun copyWithGroup(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, batch: MigrationBatch,
        page: ResultPoolCopyPage, activationGroup: String?): MigrationBatchReceipt {
        check(!db.inTransaction())
        db.validate(plan, standby = true)
        requireAuthority(authority, plan)
        val (scope, offset) = segment(plan, page.cursor)
        if (page.scope != scope.scope || page.page.cursor != page.cursor - offset ||
            page.page.cursor + page.page.rowCount > scope.rows ||
            batch.cursor != page.cursor || batch.nextCursor != page.cursor + page.page.rowCount ||
            batch.requestDigest != page.digest ||
            page.digest != db.pageDigest(plan, page.cursor, page.scope, page.page.digest)) throw MigrationBatchConflict()
        val move = plan.snapshot.offer.move.inbox(page.scope)
        InboxSnapshot.validate(db, move, batch.copy(requestDigest = page.page.digest, cursor = page.page.cursor,
            nextCursor = page.page.cursor + page.page.rowCount), page.page)
        // A committed batch replay skips the callback; validate the immutable group before calling it.
        db.requireBound(plan, standby = true, activationGroup = activationGroup)
        return batches.commitPage(authority, batch, verifyPage = {
            requireBound(plan, standby = true, activationGroup = activationGroup)
            InboxSnapshot.verifyPage(this, move, page.page)
        }) {
            inboxLock(page.scope)
            requireBound(plan, standby = true, activationGroup = activationGroup)
            work("COPY")
            InboxSnapshot.applyPage(this, move, page.page)
            check(execute("DELETE FROM nd_result_pool_move_work WHERE resource_id=:resource", key) == 1L)
        }
    }

    suspend fun verify(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, version: Long): Boolean =
        verifyWithGroup(authority, plan, version, null)

    suspend fun verify(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, version: Long,
        expectedActivationGroup: String): Boolean = verifyWithGroup(authority, plan, version, requireGroup(expectedActivationGroup))

    private suspend fun verifyWithGroup(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, version: Long,
        activationGroup: String?): Boolean {
        requireAuthority(authority, plan)
        var locked = false
        return batches.recordVerifiedChecked(authority, version, plan.cutover.sourceSnapshotDigest, lockMillis = 2_000) {
            validate(plan, standby = true)
            if (!locked) {
                lockRoster(plan.snapshot.offer.move)
                locked = true
            }
            ready(plan, version, activationGroup)
        }
    }

    suspend fun reservation(plan: ResultPoolMigrationPlan): ResultPoolMigrationPlan? = reservationWithGroup(plan, null)

    suspend fun reservation(plan: ResultPoolMigrationPlan, expectedActivationGroup: String): ResultPoolMigrationPlan? =
        reservationWithGroup(plan, requireGroup(expectedActivationGroup))

    private suspend fun reservationWithGroup(plan: ResultPoolMigrationPlan, activationGroup: String?): ResultPoolMigrationPlan? {
        val verified = batches.verifiedInboxReservation(plan.cutover) { version ->
            validate(plan, standby = true)
            lockRoster(plan.snapshot.offer.move)
            ready(plan, version, activationGroup)
        }
        return plan.takeIf { verified }
    }

    suspend fun retirement(plan: ResultPoolMigrationPlan): MigrationRetirementReceipt? {
        check(!db.inTransaction())
        db.validate(plan, standby = false)
        db.requireBound(plan, standby = false)
        return batches.retirement(plan.cutover)
    }

    suspend fun retire(authority: MigrationAuthority, plan: ResultPoolMigrationPlan,
        readTrustedReservation: suspend (ResultPoolMigrationPlan) -> ResultPoolMigrationPlan?): MigrationRetirementReceipt {
        requireAuthority(authority, plan)
        retirement(plan)?.let { return it }
        return batches.retirePool(authority, plan, this, readTrustedReservation)
    }

    internal suspend fun checkFrozenPool(tx: DbContext, plan: ResultPoolMigrationPlan) = with(tx) {
        check(this === db)
        val move = plan.snapshot.offer.move
        lockRoster(move)
        requireBound(plan, standby = false)
        if (fetchAll("SELECT outstanding_limit FROM nd_async_result_pool WHERE pool_id=:pool", pool(move))
                .singleOrNull()?.int("outstanding_limit") != move.outstandingLimit ||
            enrolled(move) != move.scopes || scopeSnapshots(plan.snapshot.offer) != plan.snapshot.scopes ||
            requiredCharges() != plan.snapshot.chargeIds || storedCharges(move) != plan.snapshot.chargeIds)
            throw MigrationBatchConflict()
    }

    suspend fun activation(plan: ResultPoolMigrationPlan, version: Long): MigrationActivationReceipt? =
        activationWithGroup(plan, version, null)

    suspend fun activation(plan: ResultPoolMigrationPlan, version: Long,
        expectedActivationGroup: String): MigrationActivationReceipt? =
        activationWithGroup(plan, version, requireGroup(expectedActivationGroup))

    private suspend fun activationWithGroup(plan: ResultPoolMigrationPlan, version: Long,
        activationGroup: String?): MigrationActivationReceipt? {
        check(!db.inTransaction())
        db.validate(plan, standby = true)
        db.requireBound(plan, standby = true, opened = null, activationGroup = activationGroup)
        val cutover = plan.cutover
        val receipt = (if (activationGroup == null) batches.activation(cutover, version, cutover.sourceSnapshotDigest)
            else batches.activation(cutover, version, cutover.sourceSnapshotDigest, activationGroup)) ?: return null
        db.requireBound(plan, standby = true, opened = true, activationGroup = activationGroup)
        db.requireLivePool(plan.snapshot.offer.move)
        return receipt
    }

    suspend fun activate(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, version: Long,
        readTrustedRetirement: suspend (ResultPoolMigrationPlan) -> MigrationRetirementReceipt?): MigrationActivationReceipt {
        requireAuthority(authority, plan)
        activation(plan, version)?.let { return it }
        val receipt = batches.activatePool(authority, plan, version, this, null, null, readTrustedRetirement) {
            installPool(plan, version, null)
        }
        db.requireBound(plan, standby = true, opened = true)
        return receipt
    }

    /** A committed replay is found locally before acquiring retirement evidence from peers. */
    suspend fun activateGrouped(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, version: Long,
        expectedActivationGroup: String, acquireBarrier: suspend () -> MigrationActivationBarrier?): MigrationActivationReceipt {
        requireAuthority(authority, plan)
        val group = requireGroup(expectedActivationGroup)
        activationWithGroup(plan, version, group)?.let { return it }
        val cutover = plan.cutover
        val member = MigrationGroupMember(cutover, version, cutover.sourceSnapshotDigest)
        val barrier = withTimeoutOrNull(10_000) { acquireBarrier() }
        if (barrier == null) return activationWithGroup(plan, version, group) ?: throw MigrationBatchConflict()
        val proof = barrier.retirement(member) ?: throw MigrationBatchConflict()
        if (proof.outboxManifest != null || !barrier.matches(group, member, proof)) throw MigrationBatchConflict()
        val committed = batches.activatePool(authority, plan, version, this, group, barrier, { proof }) {
            installPool(plan, version, group)
        }
        // Generic activation does not attach the group for this profile. Re-read the committed
        // group evidence and check that replay didn't return a different retirement.
        val observed = activationWithGroup(plan, version, group) ?: throw MigrationBatchConflict()
        if (observed != committed.copy(activationGroup = group) || observed.retirementId != proof.receiptId)
            throw MigrationBatchConflict()
        return observed
    }

    private suspend fun DbContext.installPool(plan: ResultPoolMigrationPlan, version: Long, activationGroup: String?) {
        val move = plan.snapshot.offer.move
        lockRoster(move)
        ready(plan, version, activationGroup)
        work("ACTIVATE")
        check(execute("INSERT INTO nd_async_result_pool(pool_id,outstanding_limit) VALUES (:pool,:bound)",
            pool(move) + ("bound" to move.outstandingLimit)) == 1L)
        check(execute("""
            INSERT INTO nd_async_result_pool_member(namespace,tenant,source_id,target_id,pool_id)
            SELECT namespace,tenant,source_id,target_id,:pool FROM nd_result_pool_move_scope WHERE resource_id=:resource
        """.trimIndent(), key + pool(move)) == move.scopes.size.toLong())
        check(execute("""
            INSERT INTO nd_async_result_pool_charge(receipt_id,pool_id)
            SELECT receipt_id,:pool FROM nd_result_pool_move_required_charge WHERE resource_id=:resource
        """.trimIndent(), key + pool(move)) == plan.snapshot.chargeIds.size.toLong())
        check(execute("UPDATE nd_inbox_cutover SET opened=true WHERE resource_id=:resource AND result_pool_managed",
            key) == move.scopes.size.toLong())
        // The DB phase guard checks every fence and charge, then removes the transaction marker.
    }

    suspend fun takeover(previous: MigrationAuthority, leaseMillis: Long): MigrationAuthority =
        batches.takeover(previous, leaseMillis)

    suspend fun renewController(authority: MigrationAuthority, leaseMillis: Long) =
        batches.renewController(authority, leaseMillis)

    internal suspend fun checkInstalledPool(tx: DbContext, plan: ResultPoolMigrationPlan, version: Long,
        activationGroup: String?) = with(tx) {
        check(this === db)
        ready(plan, version, activationGroup, opened = true)
        val move = plan.snapshot.offer.move
        if (enrolled(move) != move.scopes || storedCharges(move) != plan.snapshot.chargeIds ||
            fetchAll("SELECT outstanding_limit FROM nd_async_result_pool WHERE pool_id=:pool", pool(move))
                .singleOrNull()?.int("outstanding_limit") != move.outstandingLimit) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.ready(plan: ResultPoolMigrationPlan, version: Long, activationGroup: String?,
        opened: Boolean = false) {
        requireBound(plan, standby = true, opened = opened, activationGroup = activationGroup)
        if (!opened) requireVacantPool(plan.snapshot.offer.move)
        val checkpoint = fetchAll("""
            SELECT cursor_pos,manifest_version FROM nd_migration_control WHERE resource_id=:resource
        """.trimIndent(), key).single()
        if (checkpoint.long("cursor_pos") != plan.totalRows() || checkpoint.long("manifest_version") != version ||
            scopeSnapshots(plan.snapshot.offer) != plan.snapshot.scopes ||
            requiredCharges() != plan.snapshot.chargeIds) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.scopeSnapshots(offer: ResultPoolOffer) = offer.move.scopes.map { scope ->
        val digest = InboxSnapshot.manifest(this, offer.move.inbox(scope))
        val capacity = fetchAll("""
            SELECT capacity.*, (SELECT count(*) FROM nd_async_inbox WHERE $inboxWhere) AS n
            FROM (${resultScopeCapacity(pooled = true)}) capacity
        """.trimIndent(), scope.params()).single()
        if (!capacity.boolean("fits") || !capacity.boolean("all_bound")) throw MigrationBatchConflict()
        val audits = PostgresResultOutbox(this, scope).snapshotAudits()
        ResultPoolScopeSnapshot(scope, capacity.long("n"), digest, audits)
    }

    // After opening, receipts may settle or be replaced. Compare live obligations and
    // charges at one MVCC snapshot, not against the historical list in the offer.
    private suspend fun DbContext.requireLivePool(move: ResultPoolMove) {
        if (enrolled(move) != move.scopes || fetchAll("""
            WITH required AS (
                SELECT receipt_id FROM nd_result_pool_move_required_charge WHERE resource_id=:resource
            ), charged AS (
                SELECT receipt_id FROM nd_async_result_pool_charge WHERE pool_id=:pool
            )
            SELECT 1 FROM nd_async_result_pool
            WHERE pool_id=:pool AND outstanding_limit=:bound
              AND (SELECT count(*) FROM charged)<=:bound
              AND NOT EXISTS (SELECT FROM required r FULL JOIN charged c USING (receipt_id)
                              WHERE r.receipt_id IS NULL OR c.receipt_id IS NULL)
        """.trimIndent(), key + pool(move) + ("bound" to move.outstandingLimit)).isEmpty())
            throw MigrationBatchConflict()
    }

    private suspend fun DbContext.requiredCharges(): List<String> = fetchAll("""
        SELECT receipt_id::text AS receipt FROM nd_result_pool_move_required_charge
        WHERE resource_id=:resource ORDER BY receipt_id LIMIT 65537
    """.trimIndent(), rosterKey).map { it.string("receipt") }

    private suspend fun DbContext.storedCharges(move: ResultPoolMove): List<String> = fetchAll("""
        SELECT receipt_id::text AS receipt FROM nd_async_result_pool_charge WHERE pool_id=:pool ORDER BY receipt_id LIMIT 65537
    """.trimIndent(), pool(move)).map { it.string("receipt") }

    private suspend fun DbContext.enrolled(move: ResultPoolMove): List<InboxScope> = fetchAll("""
        SELECT namespace,tenant,source_id,target_id FROM nd_async_result_pool_member WHERE pool_id=:pool LIMIT 17
    """.trimIndent(), pool(move)).map(::scope).sortedWith(scopeOrder)

    private suspend fun DbContext.lockRoster(move: ResultPoolMove, ddlFence: Boolean = false) {
        move.scopes.forEach { inboxLock(it, exclusive = true) }
        if (ddlFence) execute("""
            LOCK TABLE nd_inbox_cutover,nd_async_inbox,nd_async_result_outbox,nd_dc03_inbox
                IN SHARE ROW EXCLUSIVE MODE NOWAIT
        """.trimIndent())
        if (!fetchAll("""
            SELECT pg_try_advisory_xact_lock(hashtextextended(jsonb_build_array('neton-result-pool-v1',
                CAST(:pool AS text))::text,0)) AS held
        """.trimIndent(), pool(move)).single().boolean("held")) throw InboxUnavailable()
    }

    private suspend fun DbContext.noExistingFence(scope: InboxScope) {
        if (fetchAll("SELECT 1 FROM nd_inbox_cutover WHERE $inboxWhere", scope.params()).isNotEmpty())
            throw MigrationBatchConflict()
    }

    private suspend fun DbContext.work(mode: String) {
        check(execute("INSERT INTO nd_result_pool_move_work(resource_id,mode) VALUES (:resource,:mode)",
            key + ("mode" to mode)) == 1L)
    }

    private suspend fun DbContext.moveRow() = if (previous != null) fetchAll("""
        SELECT false AS standby,(snapshot->'offer')::text AS offer,snapshot::text AS snapshot
        FROM nd_result_pool_successor WHERE resource_id=:resource AND predecessor=:prior
          AND activation_id=CAST(:activation AS uuid) AND $migrationRestoreOpen
          ${if (completion == null) "" else "AND group_roster=:roster AND group_receipts=CAST(:receipts AS jsonb)"}
    """.trimIndent(), key + mapOf("prior" to previous.plan.targetResource, "activation" to previous.receiptId) +
        groupEvidence()).singleOrNull()
    else fetchAll("""
        SELECT standby,offer::text AS offer,snapshot::text AS snapshot FROM nd_result_pool_move
        WHERE resource_id=:resource AND $migrationRestoreOpen
    """.trimIndent(), key).singleOrNull()

    private fun requireOffer(row: Row, offer: ResultPoolOffer, standby: Boolean) {
        if (row.boolean("standby") != standby || Json.decodeFromString<ResultPoolOffer>(row.string("offer")) != offer)
            throw MigrationBatchConflict()
    }

    // A copied manifest alone cannot prove the target can enforce or release permits.
    private suspend fun DbContext.requireVacantPool(move: ResultPoolMove) {
        if (fetchAll("""
            SELECT 1 WHERE EXISTS (SELECT FROM nd_async_result_pool WHERE pool_id=:pool)
              OR EXISTS (SELECT FROM nd_async_result_pool_member WHERE pool_id=:pool)
              OR EXISTS (SELECT FROM nd_async_result_pool_charge WHERE pool_id=:pool)
              OR EXISTS (SELECT FROM nd_result_pool_move_scope s
                  JOIN nd_async_result_pool_member m USING (namespace,tenant,source_id,target_id)
                  WHERE s.resource_id=:resource)
        """.trimIndent(), key + pool(move)).isNotEmpty()) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.requirePoolGuards() {
        // pg_trigger.tgtype encodes timing, row/statement level and the event mask.
        if (fetchAll("""
            SELECT 1 FROM (VALUES
                ('nd_async_result_pool','nd_async_result_pool_config_insert','nd_async_result_pool_configuration',7),
                ('nd_async_result_pool_member','nd_async_result_pool_member_insert','nd_async_result_pool_configuration',7),
                ('nd_async_result_pool','nd_keep_async_result_pool','nd_async_result_pool_configuration',58),
                ('nd_async_result_pool_member','nd_keep_async_result_pool_member','nd_async_result_pool_configuration',58),
                ('nd_async_result_pool_charge','nd_guard_async_result_pool_charge','nd_async_result_pool_charge_guard',15),
                ('nd_async_result_pool_charge','nd_keep_async_result_pool_charge','nd_async_result_pool_charge_guard',50),
                ('nd_async_inbox','nd_async_inbox_pool_accept','nd_async_inbox_pool_accept',5),
                ('nd_async_inbox','nd_keep_async_inbox_pool_binding','nd_keep_async_inbox_pool_binding',19),
                ('nd_async_result_outbox','nd_guard_async_result_pool_materialization','nd_guard_async_result_pool_materialization',23),
                ('nd_async_result_outbox','nd_release_confirmed_async_result_pool_charge','nd_release_confirmed_async_result_pool_charge',17),
                ('nd_inbox_cutover','nd_guard_async_result_pool_scope_move','nd_guard_async_result_pool_scope_move',7),
                ('nd_async_result_outbox','nd_keep_async_result_pool_history','nd_guard_async_result_pool_history',11),
                ('nd_async_inbox','nd_keep_async_result_pool_inbox_bulk','nd_guard_async_result_pool_history',34),
                ('nd_async_result_outbox','nd_keep_async_result_pool_outbox_bulk','nd_guard_async_result_pool_history',34),
                ('nd_result_pool_move_work','nd_result_pool_no_committed_work','nd_result_pool_no_committed_work',5),
                ('nd_result_pool_move','nd_keep_result_pool_move','nd_keep_result_pool_move_fact',27),
                ('nd_result_pool_move_scope','nd_keep_result_pool_move_scope','nd_keep_result_pool_move_fact',27),
                ('nd_result_pool_move','nd_keep_result_pool_move_bulk','nd_keep_result_pool_move_fact',34),
                ('nd_result_pool_move_scope','nd_keep_result_pool_move_scope_bulk','nd_keep_result_pool_move_fact',34),
                ('nd_result_pool_move','nd_result_pool_move_insert','nd_result_pool_move_insert',7),
                ('nd_result_pool_move_scope','nd_result_pool_move_scope_insert','nd_result_pool_move_insert',7),
                ('nd_result_pool_move_work','nd_result_pool_move_work_insert','nd_result_pool_move_insert',7),
                ('nd_inbox_cutover','nd_keep_result_pool_fence','nd_keep_result_pool_fence',19),
                ('nd_inbox_cutover','nd_require_result_pool_activation','nd_require_result_pool_activation',17),
                ('nd_async_inbox','nd_guard_result_pool_move_async','nd_guard_result_pool_moving_inbox',31),
                ('nd_dc03_inbox','nd_guard_result_pool_move_committed','nd_guard_result_pool_moving_inbox',31),
                ('nd_async_result_outbox','nd_guard_result_pool_move_result','nd_guard_result_pool_moving_inbox',31),
                ('nd_async_inbox','nd_guard_result_pool_move_async_bulk','nd_guard_result_pool_move_bulk',34),
                ('nd_async_result_outbox','nd_guard_result_pool_move_result_bulk','nd_guard_result_pool_move_bulk',34),
                ('nd_dc03_inbox','nd_guard_result_pool_move_committed_bulk','nd_guard_result_pool_move_bulk',34),
                ('nd_inbox_cutover','nd_guard_result_pool_move_fence_bulk','nd_guard_result_pool_move_bulk',34),
                ('nd_migration_control','nd_guard_result_pool_move_phase','nd_guard_result_pool_move_phase',19)
            ) AS required(rel,guard,fn,mask)
            WHERE current_setting('session_replication_role')='replica' OR NOT ($resultReservationFence) OR NOT EXISTS (
                SELECT FROM pg_catalog.pg_trigger t
                WHERE t.tgrelid=to_regclass('public.' || required.rel)
                  AND t.tgname=required.guard AND t.tgtype=required.mask
                  AND t.tgfoid=to_regprocedure('public.' || required.fn || '()')
                  AND t.tgenabled IN ('O','A') AND NOT t.tgisinternal
                  AND (t.tgqual IS NOT NULL) = (required.guard IN
                      ('nd_release_confirmed_async_result_pool_charge','nd_require_result_pool_activation'))
                  AND (required.guard<>'nd_release_confirmed_async_result_pool_charge' OR ($resultReleaseColumn))
                  AND (required.guard NOT IN ('nd_result_pool_no_committed_work','nd_require_result_pool_activation')
                       OR (t.tgdeferrable AND t.tginitdeferred))
            ) LIMIT 1
        """.trimIndent()).isNotEmpty()) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.requireRoster(move: ResultPoolMove) {
        requirePoolGuards()
        if (fetchAll("""
            SELECT 1 FROM nd_result_pool_move WHERE resource_id=:resource AND pool_id=:pool
              AND outstanding_limit=:bound AND offer_id::text=offer->'move'->>'offerId'
        """.trimIndent(), rosterKey + pool(move) + ("bound" to move.outstandingLimit)).isEmpty())
            throw MigrationBatchConflict()
        val actual = fetchAll("""
            SELECT namespace,tenant,source_id,target_id FROM nd_result_pool_move_scope WHERE resource_id=:resource LIMIT 17
        """.trimIndent(), rosterKey).map(::scope).sortedWith(scopeOrder)
        if (actual != move.scopes) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.existingSource(row: Row, offer: ResultPoolOffer): ResultPoolMigrationPlan {
        requireOffer(row, offer, standby = false)
        val snapshot = Json.decodeFromString<ResultPoolSnapshot>(row.stringOrNull("snapshot") ?: throw MigrationBatchConflict())
        if (snapshot.offer != offer) throw MigrationBatchConflict()
        val value = digestPlan(snapshot)
        requireBound(value, standby = false)
        return value
    }

    private suspend fun DbContext.requireBound(plan: ResultPoolMigrationPlan, standby: Boolean, opened: Boolean? = false,
        activationGroup: String? = null) {
        val row = moveRow() ?: throw MigrationBatchConflict()
        requireOffer(row, plan.snapshot.offer, standby)
        if (Json.decodeFromString<ResultPoolSnapshot>(row.stringOrNull("snapshot") ?: throw MigrationBatchConflict()) != plan.snapshot)
            throw MigrationBatchConflict()
        requireRoster(plan.snapshot.offer.move)
        val fences = fetchAll("""
            SELECT f.namespace,f.tenant,f.source_id,f.target_id,f.opened FROM nd_inbox_cutover f
            JOIN nd_migration_cutover p ON p.resource_id=:resource
            JOIN nd_migration_control c ON c.resource_id=p.resource_id AND c.migration_id=p.migration_id
            WHERE f.resource_id=:roster AND f.result_pool_managed AND f.standby=:standby
              AND f.profile='ASYNC' AND c.migration_id=:migration AND c.plan_digest=:plan
              AND p.source_snapshot_digest=:snapshot AND p.activation_group IS NOT DISTINCT FROM NULLIF(:group_digest,'')
              AND NOT p.outbox_managed
            LIMIT 17
        """.trimIndent(), key + mapOf("standby" to (standby || previous != null), "roster" to rosterKey.getValue("resource"),
            "migration" to plan.cutover.migration,
            "plan" to plan.cutover.planDigest, "snapshot" to plan.cutover.sourceSnapshotDigest,
            "group_digest" to activationGroup.orEmpty()))
        if (fences.map(::scope).sortedWith(scopeOrder) != plan.snapshot.offer.move.scopes ||
            fences.map { it.boolean("opened") }.distinct().size != 1 ||
            (opened != null && fences.any { it.boolean("opened") != opened })) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.insertMove(offer: ResultPoolOffer, standby: Boolean) {
        val move = offer.move
        check(execute("""
            INSERT INTO nd_result_pool_move(resource_id,pool_id,offer_id,outstanding_limit,standby,offer)
            VALUES (:resource,:pool,CAST(:offer_id AS uuid),:bound,:standby,CAST(:offer AS jsonb))
        """.trimIndent(), key + pool(move) + mapOf("offer_id" to move.offerId, "bound" to move.outstandingLimit,
            "standby" to standby, "offer" to Json.encodeToString(ResultPoolOffer.serializer(), offer))) == 1L)
        for (scope in move.scopes) check(execute("""
            INSERT INTO nd_result_pool_move_scope(namespace,tenant,source_id,target_id,resource_id)
            VALUES (:ns,:tenant,:src,:dst,:resource)
        """.trimIndent(), key + scope.params()) == 1L)
    }

    private suspend fun DbContext.register(plan: ResultPoolMigrationPlan, controller: String, leaseMillis: Long,
        standby: Boolean, activationGroup: String? = null) {
        require(controller.length in 1..128 && '\u0000' !in controller && leaseMillis in 1..120_000)
        val p = plan.cutover
        val args = key + mapOf("migration" to p.migration, "plan" to p.planDigest, "snapshot" to p.sourceSnapshotDigest)
        if (execute("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase,
                verified_version,verified_digest)
            VALUES (:resource,:migration,:plan,:controller,clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond',
                'FROZEN',CASE WHEN :standby THEN NULL ELSE 0 END,CASE WHEN :standby THEN NULL ELSE :snapshot END)
            ON CONFLICT DO NOTHING
        """.trimIndent(), args + mapOf("controller" to controller, "lease" to leaseMillis, "standby" to standby)) != 1L)
            throw MigrationBatchConflict()
        check(execute("""
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES (:resource,:migration,:src,:src_epoch,:dst,CAST(:incarnation AS uuid),:dst_epoch,:snapshot,NULLIF(:group_digest,''))
        """.trimIndent(), args - "plan" + mapOf("src" to p.sourceResource, "src_epoch" to p.sourceEpoch,
            "dst" to p.targetResource, "dst_epoch" to p.targetEpoch, "incarnation" to p.targetIncarnation,
            "group_digest" to activationGroup.orEmpty())) == 1L)
        if (previous != null) {
            check(!standby)
            check(execute("""
                INSERT INTO nd_result_pool_successor(resource_id,predecessor,activation_id,snapshot
                    ${if (completion == null) "" else ",group_roster,group_receipts"})
                VALUES (:resource,:prior,CAST(:activation AS uuid),CAST(:snapshot AS jsonb)
                    ${if (completion == null) "" else ",:roster,CAST(:receipts AS jsonb)"})
            """.trimIndent(), key + mapOf("prior" to previous.plan.targetResource, "activation" to previous.receiptId,
                "snapshot" to Json.encodeToString(ResultPoolSnapshot.serializer(), plan.snapshot)) + groupEvidence()) == 1L)
            return
        }
        check(execute("""
            UPDATE nd_result_pool_move SET snapshot=CAST(:snapshot AS jsonb)
            WHERE resource_id=:resource AND snapshot IS NULL
        """.trimIndent(), key + ("snapshot" to Json.encodeToString(ResultPoolSnapshot.serializer(), plan.snapshot))) == 1L)
        check(execute("""
            INSERT INTO nd_inbox_cutover(namespace,tenant,source_id,target_id,profile,resource_id,standby,result_pool_managed)
            SELECT namespace,tenant,source_id,target_id,'ASYNC',s.resource_id,m.standby,true
            FROM nd_result_pool_move_scope s JOIN nd_result_pool_move m USING (resource_id)
            WHERE s.resource_id=:resource
        """.trimIndent(), key) == plan.snapshot.scopes.size.toLong())
    }

    private suspend fun DbContext.validate(plan: ResultPoolMigrationPlan, standby: Boolean) {
        val value = plan.snapshot
        val move = canonical(value.offer.move, standby)
        if (move != value.offer.move || value.scopes.map { it.scope } != move.scopes ||
            value.scopes.any { scope ->
                scope.rows !in 0..512 || !inboxHash(scope.digest) || scope.auditDigests.size > scope.rows ||
                    scope.auditDigests.any { (id, digest) -> !outboxUuid.matches(id) || !inboxHash(digest) } ||
                    scope.auditDigests.keys.zipWithNext().any { (a, b) -> a >= b }
            } ||
            value.chargeIds.size > move.outstandingLimit || value.chargeIds.size.toLong() > plan.totalRows() ||
            value.chargeIds.any { !outboxUuid.matches(it) } ||
            value.chargeIds.zipWithNext().any { (a, b) -> a >= b } || digestPlan(value) != plan) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.digestPlan(value: ResultPoolSnapshot): ResultPoolMigrationPlan {
        val move = value.offer.move
        val snapshot = hash("neton-result-pool-snapshot-v1:" + Json.encodeToString(ResultPoolSnapshot.serializer(), value))
        return ResultPoolMigrationPlan(value, MigrationCutoverPlan(move.migration, hash("neton-result-pool-plan-v1:$snapshot"),
            move.sourceResource, move.sourceEpoch, move.targetResource, move.targetIncarnation, move.targetEpoch, snapshot))
    }

    private suspend fun DbContext.pageDigest(plan: ResultPoolMigrationPlan, cursor: Long, scope: InboxScope, digest: String) =
        hash("neton-result-pool-page-v1:${plan.cutover.planDigest}:$cursor:" +
            Json.encodeToString(InboxScope.serializer(), scope) + ":$digest")

    private suspend fun DbContext.hash(input: String) = fetchAll(
        "SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest", mapOf("input" to input)).single().string("digest")

    private suspend fun <T> maintenance(work: suspend DbContext.() -> T): T {
        check(!db.inTransaction())
        return durableStorageBoundary {
            db.transaction {
                execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                limitDurableWaits(lockMillis = 2_000, statementMillis = 8_000)
                finishMigrationWork(work)
            }
        }
    }

    private fun canonical(move: ResultPoolMove, standby: Boolean): ResultPoolMove {
        require(move.scopes.size in 1..16 && move.scopes.distinct().size == move.scopes.size &&
            move.outstandingLimit in 1..65536 && outboxUuid.matches(move.offerId) && outboxUuid.matches(move.targetIncarnation))
        require(move.poolId.isNotBlank() && '\u0000' !in move.poolId &&
            move.poolId.encodeToByteArray(throwOnInvalidSequence = true).size <= 128)
        require(listOf(move.migration, move.sourceResource, move.targetResource).all { it.length in 1..128 && '\u0000' !in it })
        require(move.sourceResource != move.targetResource && move.sourceEpoch >= 0 && move.targetEpoch >= 0 &&
            (if (standby) resource == move.targetResource && epoch == move.targetEpoch && incarnation == move.targetIncarnation
            else resource == move.sourceResource && epoch == move.sourceEpoch))
        return move.copy(scopes = move.scopes.sortedWith(scopeOrder))
    }

    private fun requireAuthority(authority: MigrationAuthority, plan: ResultPoolMigrationPlan) {
        if (authority.migration != plan.cutover.migration || authority.planDigest != plan.cutover.planDigest)
            throw MigrationBatchConflict()
    }

    private fun groupEvidence() = completion?.let { mapOf("roster" to it.roster, "receipts" to it.evidence) } ?: emptyMap()

    private fun requireGroup(group: String): String {
        if (!inboxHash(group)) throw MigrationBatchConflict()
        return group
    }

    private fun segment(plan: ResultPoolMigrationPlan, cursor: Long): Pair<ResultPoolScopeSnapshot, Long> {
        if (cursor < 0) throw MigrationBatchConflict()
        var offset = 0L
        for (scope in plan.snapshot.scopes) {
            if (cursor < offset + scope.rows) return scope to offset
            offset += scope.rows
        }
        throw MigrationBatchConflict()
    }

    private fun pool(move: ResultPoolMove) = mapOf("pool" to move.poolId)
    private fun scope(row: Row) = InboxScope(row.string("namespace"), row.string("tenant"), row.string("source_id"), row.string("target_id"))
}

private val scopeOrder = compareBy<InboxScope>({ it.namespace }, { it.tenant }, { it.source }, { it.target })
private fun ResultPoolMove.inbox(scope: InboxScope) =
    InboxMove(scope, InboxProfile.ASYNC, migration, sourceResource, sourceEpoch, targetResource, targetEpoch, targetIncarnation)
internal suspend fun DbContext.isResultPoolSource(resource: String): Boolean {
    val schema = fetchAll("""
        SELECT to_regclass('public.nd_result_pool_move') IS NOT NULL AS initial,
               to_regclass('public.nd_result_pool_successor') IS NOT NULL AS successor
    """.trimIndent()).single()
    val key = mapOf("resource" to resource)
    return (schema.boolean("initial") &&
        fetchAll("SELECT 1 FROM public.nd_result_pool_move WHERE resource_id=:resource", key).isNotEmpty()) ||
        (schema.boolean("successor") &&
            fetchAll("SELECT 1 FROM public.nd_result_pool_successor WHERE resource_id=:resource", key).isNotEmpty())
}

private fun ResultPoolMigrationPlan.totalRows() = snapshot.scopes.sumOf { it.rows }

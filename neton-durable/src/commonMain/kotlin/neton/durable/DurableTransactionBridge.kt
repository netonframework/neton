package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.Row
import neton.database.api.markTransactionRollbackOnly
import neton.database.api.requireDurableOwnerExit
import neton.database.api.requireTransactionCommittable
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// The writer lock may have waited across a cutover. Check the exact receipt even for negative reads.
internal suspend fun DbContext.verifyReadActivation(activation: MigrationActivationReceipt?) {
    currentCoroutineContext().ensureActive()
    if (activation == null) return
    MigrationBatches(this, activation.plan.targetResource).requireCurrentActivation(activation)
    currentCoroutineContext().ensureActive()
}

internal fun outboxOperationKey(scope: OutboxScope, operationId: String) =
    mapOf("namespace" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller, "id" to operationId)

// A row lock can outlive an eligibility decision. Read deadlines in a fresh statement after this lock.
internal suspend fun DbContext.lockOutboxOperation(scope: OutboxScope, operationId: String): Boolean = fetchAll("""
    SELECT 1 FROM nd_outbox WHERE namespace=:namespace AND tenant=:tenant AND caller_scope=:caller
      AND operation_id=CAST(CAST(:id AS text) AS uuid) FOR UPDATE
""".trimIndent(), outboxOperationKey(scope, operationId)).isNotEmpty()

@OptIn(DbTransactionBridgeApi::class)
internal suspend fun DbContext.requireDurableCommit() = requireTransactionCommittable()

// Check before the owner Job can wait for a child blocked by this transaction's locks.
@OptIn(DbTransactionBridgeApi::class)
internal suspend fun DbContext.requireCallbackExit() = requireDurableOwnerExit()

/** Only wrap admitted mutations, never a read-only conflict or pre-admission rejection. */
@OptIn(DbTransactionBridgeApi::class)
internal suspend fun <R> DbContext.joinedMutation(block: suspend DbContext.() -> R): R = try {
    val result = block()
    currentCoroutineContext().ensureActive()
    result
} catch (failure: Throwable) {
    markTransactionRollbackOnly(failure)
    throw failure
}

// The writer row stays locked until commit. Its tuple location is meaningful only
// inside that transaction: even our own deferred triggers must not replace it.
internal suspend fun DbContext.verifyLockedOutboxWriter(tuple: String) {
    if (fetchAll("SELECT 1 FROM nd_outbox_writer WHERE singleton AND ctid::text=:tuple",
            mapOf("tuple" to tuple)).size != 1) throw OutboxWriterUnavailable()
}

/** A local PostgreSQL writer gate. DbContext alone owns commit and rollback. */
@OptIn(DbTransactionBridgeApi::class)
internal class DurableTransactionBridge(private val db: DbContext, private val writer: OutboxWriter,
    private val eventOnly: Boolean = false) {
    suspend fun <R> transaction(context: DbContext, block: suspend DbContext.() -> R): R {
        check(context === db) { "Outbox requires its exact bound DbContext" }
        if (db.transactionIdentity() != null) {
            requireEnlisted()
            return db.joinedMutation(block)
        }
        return open(write = true, block)
    }

    suspend fun <R> standalone(write: Boolean, block: suspend DbContext.() -> R): R {
        check(db.transactionIdentity() == null) { "Durable operation requires its own transaction boundary" }
        return open(write, block)
    }

    suspend fun <R> routed(context: DbContext, authority: OutboxAuthorityRead, scope: OutboxScope,
        resolve: suspend () -> MigrationActivationReceipt?,
        prepare: suspend DbContext.() -> EnlistedRoutedOutbox,
        block: suspend DbContext.(EnlistedRoutedOutbox) -> R): R {
        check(context === db) { "Routed Outbox requires the bound target" }
        if (db.transactionIdentity() != null) {
            requireEnlisted()
            val proof = checkNotNull(currentCoroutineContext()[Enlistment])
            val route = proof.route
            if (route == null || route.authority !== authority || route.scope != scope)
                rejectBinding(proof, "Only the original routed Outbox and scope may join")
            return db.joinedMutation { block(route.handle) }
        }
        check(currentCoroutineContext()[Enlistment] == null)
        val activation = resolve() ?: throw OutboxWriterUnavailable()
        val target = MigrationBatches(db, writer.resourceId)
        return open(write = true, block = {
            target.requireCurrentActivation(activation)
            val handle = prepare()
            val proof = checkNotNull(currentCoroutineContext()[Enlistment])
            proof.route = Route(authority, scope, handle)
            // The routing fence is admission, not a staged message.
            proof.checks.add {
                db.lockWriter(write = true)
                target.requireCurrentActivation(activation)
            }
            block(handle)
        })
    }

    /** Retention takes its own row locks and must not authorize submissions or continue during drain. */
    suspend fun <R> retain(block: suspend DbContext.() -> R): R {
        check(db.transactionIdentity() == null) { "Durable retention requires its own transaction boundary" }
        return open(write = false, block = block, rejectDrain = true)
    }

    /** Evidence may settle an existing delivery under the shared writer fence, including during drain. */
    suspend fun <R> settleEvidence(activation: MigrationActivationReceipt? = null, block: suspend DbContext.() -> R): R {
        check(db.transactionIdentity() == null) { "Evidence requires its own transaction boundary" }
        return open(write = false, verifyWriter = true, block = {
            if (activation != null) {
                val target = MigrationBatches(db, writer.resourceId)
                target.requireCurrentActivation(activation)
                // Evidence takes a shared gate, never grant enqueue rights to install the exit check.
                checkNotNull(currentCoroutineContext()[Enlistment]).checks.add {
                    target.requireCurrentActivation(activation)
                }
            }
            block()
        })
    }

    /** Only cutover maintenance may lock the exact binding even after writes have been disabled. */
    suspend fun <R> maintenance(read: Boolean, block: suspend DbContext.(Row) -> R): R {
        check(db.transactionIdentity() == null) { "Outbox maintenance requires its own transaction boundary" }
        return enlisted(write = false) {
            transactionLimits(lockMillis = 2_000)
            val binding = fetchAll("""
                SELECT writable,(extract(epoch FROM drain_deadline)*1000)::bigint AS deadline
                FROM nd_outbox_writer WHERE singleton AND resource_id=:resource AND generation=:generation
                FOR ${if (read) "SHARE" else "UPDATE"}
            """.trimIndent(), mapOf("resource" to writer.resourceId, "generation" to writer.generation))
                .singleOrNull() ?: throw OutboxWriterUnavailable()
            if (read) block(binding) else finishMigrationWork { block(binding) }
        }
    }

    /** Discover optional tables under the writer lock, before taking a single data snapshot. */
    suspend fun <R> readSnapshot(activation: MigrationActivationReceipt?, block: suspend DbContext.(Row) -> R): R {
        currentCoroutineContext().ensureActive()
        check(db.transactionIdentity() == null) { "Outbox observation requires its own transaction boundary" }
        return enlisted(write = false) {
            limitOutboxReadStatements()
            val profile = fetchAll("""
                SELECT EXISTS (SELECT FROM pg_catalog.pg_attribute WHERE attrelid='nd_outbox'::regclass
                    AND attname='fanout_invocation_id' AND NOT attisdropped) AS groups_enabled,
                    to_regclass('nd_result_plan') IS NOT NULL AS plans_enabled
                FROM nd_outbox_writer WHERE singleton AND writable
                  AND resource_id=:resource AND generation=:generation FOR SHARE
            """.trimIndent(), mapOf("resource" to writer.resourceId, "generation" to writer.generation))
                .singleOrNull() ?: throw OutboxWriterUnavailable()
            currentCoroutineContext().ensureActive()
            block(profile).also { verifyReadActivation(activation) }
        }
    }

    /** Bound native SQL waits before attempting to acquire the shared writer fence. */
    suspend fun <R> readAudit(activation: MigrationActivationReceipt? = null, block: suspend DbContext.() -> R): R {
        currentCoroutineContext().ensureActive()
        check(db.transactionIdentity() == null) { "Outbox audit requires its own transaction boundary" }
        return enlisted(write = false) {
            limitOutboxReadStatements()
            fetchWriterBinding(write = false, rejectDrain = false)
            currentCoroutineContext().ensureActive()
            block().also { verifyReadActivation(activation) }
        }
    }

    /** A sealed restore may record evidence, but cannot claim, submit or change its writer gate. */
    suspend fun <R> restoredEvidence(block: suspend DbContext.() -> R): R {
        check(db.transactionIdentity() == null) { "Restored evidence requires its own transaction boundary" }
        return db.transaction {
            transactionLimits()
            execute("SET LOCAL search_path = pg_catalog, public")
            // A row lock cannot fence trigger DDL. Keep the seal stable until this local transaction commits.
            execute("LOCK TABLE ONLY public.nd_outbox_writer IN SHARE MODE")
            // pg_trigger.tgtype: BEFORE (2) plus INSERT/DELETE/UPDATE/TRUNCATE (4/8/16/32), statement-level.
            val sealed = fetchAll("""
                SELECT 1 FROM public.nd_outbox_writer WHERE singleton AND NOT writable
                  AND resource_id=:resource AND generation=:generation
                  AND EXISTS (SELECT 1 FROM pg_catalog.pg_trigger
                    WHERE tgrelid='public.nd_outbox_writer'::regclass AND NOT tgisinternal
                      AND tgname='nd_restored_outbox_quarantine' AND tgenabled='A'
                      AND tgtype=62 AND tgattr=''::int2vector AND tgqual IS NULL AND tgnargs=0
                      AND tgfoid=to_regprocedure('public.nd_reject_restored_outbox_writer_change()'))
            """.trimIndent(), mapOf("resource" to writer.resourceId, "generation" to writer.generation)).isNotEmpty()
            if (!sealed) throw OutboxWriterUnavailable()
            block(this)
        }
    }

    /** Used only at the top of an existing management command transaction, before taking its row locks. */
    suspend fun fenceManagementWrite(): String {
        check(db.transactionIdentity() != null) { "Outbox management requires an active transaction" }
        return db.lockWriter(write = true).string("writer_tuple")
    }

    // A failed second write must not publish a partial batch, even if the owner
    // catches the error. A rejected probe before the first intent stays read-only.
    private suspend fun rejectBinding(proof: Enlistment, message: String): Nothing {
        val failure = IllegalStateException(message)
        if (proof.hasIntent) db.markTransactionRollbackOnly(failure)
        throw failure
    }

    suspend fun outboxLifetime(): suspend () -> Unit {
        val identity = checkNotNull(db.transactionIdentity())
        return {
            val current = db.transactionIdentity()
            if (current !== identity) {
                val context = currentCoroutineContext()
                val proof = context[Enlistment]
                if (proof != null && proof.db === db && proof.identity === current &&
                    proof.owner != null && proof.owner === context[Job]) {
                    rejectBinding(proof, "Outbox enlistment has expired")
                }
                error("Outbox enlistment has expired")
            }
        }
    }

    suspend fun requireEnlisted() {
        val context = currentCoroutineContext()
        context.ensureActive()
        val proof = context[Enlistment]
        check(proof != null && proof.write && proof.db === db &&
            proof.owner != null && proof.owner === context[Job] && proof.identity === db.transactionIdentity()) {
            "Outbox enqueue requires an active, prepared transaction in the owning coroutine"
        }
        if (proof.writer != writer)
            rejectBinding(proof, "Outbox enqueue requires an active, prepared transaction in the owning coroutine")
        if (proof.shared && !eventOnly)
            rejectBinding(proof, "Cannot upgrade shared event admission to a composite writer")
        db.requireDurableCommit()
    }

    suspend fun plansEnabled(): Boolean = currentCoroutineContext()[Enlistment]?.plans
        ?: db.hasSenderPlanTable()

    suspend fun reusableSlots(): Boolean = currentCoroutineContext()[Enlistment]?.reusable == true

    suspend fun occupiedSlots(): String = if (reusableSlots())
        "(SELECT count(operation_id) FROM nd_submission_slot)" else "(SELECT count(*) FROM nd_submission)"

    suspend fun hasSharedAdmission(): Boolean = currentCoroutineContext()[Enlistment]?.shared == true

    suspend fun needsEventSavepoint(): Boolean = currentCoroutineContext()[Enlistment]?.emptyInsertSafe != true

    // READ COMMITTED: after INSERT we hold both relation locks and can see any DDL
    // that committed between writer preparation and the attempted publication.
    suspend fun verifyEmptyEventInsert() {
        if (!db.fetchAll("SELECT $EMPTY_INSERT_SAFE AS safe").single().boolean("safe"))
            throw OutboxWriterUnavailable()
    }

    // Nested JOINs must wait for the outer business block, including any subsequent SQL.
    suspend fun verifyAtOwnerExit(acceptUntil: Long? = null, multipleTargets: Boolean = false, check: suspend () -> Unit) {
        requireEnlisted()
        val proof = checkNotNull(currentCoroutineContext()[Enlistment])
        proof.checks.add(check)
        proof.hasIntent = true
        if (acceptUntil != null) {
            proof.earliest = minOf(proof.earliest ?: acceptUntil, acceptUntil)
        }
        // A single final row check already compares the database clock. A later
        // check, or a scan across multiple targets, can outlive that comparison.
        proof.lastDeadline = if (multipleTargets) null else acceptUntil
    }

    suspend fun recordCallbackAttachment(operation: String) {
        requireEnlisted()
        checkNotNull(currentCoroutineContext()[Enlistment]).attachments.add(operation)
    }

    suspend fun callbackAttached(operation: String) =
        currentCoroutineContext()[Enlistment]?.attachments?.contains(operation) == true

    /** A multi-statement enlistment must not leave partial writes when its caller catches a failure. */
    suspend fun <R> enlistedMutation(block: suspend DbContext.() -> R): R {
        requireEnlisted()
        return db.joinedMutation { outboxContinuationAdmission { block(db) } }
    }

    private suspend fun <R> open(write: Boolean, block: suspend DbContext.() -> R, rejectDrain: Boolean = write,
        verifyWriter: Boolean = write || rejectDrain): R =
        enlisted(write) {
            val binding = lockWriter(write, rejectDrain)
            val proof = checkNotNull(currentCoroutineContext()[Enlistment])
            proof.reusable = binding.boolean("reusable")
            if (proof.reusable && write) {
                if (binding.boolean("continuations") || !db.submissionSlotsIntact()) throw OutboxWriterUnavailable()
                db.fetchAll("SELECT set_config('neton.event_writer','84',true) AS version")
            }
            proof.plans = binding.boolean("plans_enabled")
            proof.shared = write && eventOnly && binding.boolean("shared_gate")
            proof.emptyInsertSafe = write && eventOnly && binding.boolean("empty_insert_safe")
            if (write && binding.boolean("continuations")) {
                proof.checks.add {
                    if (proof.earliest != null) db.verifyContinuationBudget()
                }
            }
            if (verifyWriter) {
                val tuple = binding.string("writer_tuple")
                val relation = if (write && eventOnly) binding.string("writer_relation") else null
                proof.checks.add {
                    if (relation == null || !db.writerLockUnchanged(relation)) db.verifyLockedOutboxWriter(tuple)
                }
            }
            if (write) outboxContinuationAdmission { block() } else block()
        }

    private suspend fun <R> enlisted(write: Boolean, block: suspend DbContext.() -> R): R {
        check(currentCoroutineContext()[Enlistment] == null) { "Unexpected Outbox transaction scope" }
        return durableStorageBoundary {
            db.transaction {
                check(this === db) { "Outbox requires its exact bound DbContext" }
                val identity = checkNotNull(db.transactionIdentity()) { "Database did not provide an active transaction" }
                val proof = Enlistment(db, writer, identity, write)
                val value = withContext(proof) {
                    proof.owner = checkNotNull(currentCoroutineContext()[Job])
                    try {
                        block(db).also { if (write) db.requireDurableOwnerExit() }
                    } finally {
                        proof.owner = null
                    }
                }
                if (write) db.requireDurableCommit()
                // All children have joined. Keep attachment evidence visible, but never revive enqueue rights.
                if (proof.checks.isNotEmpty()) withContext(proof) {
                    db.flushDurableWrites { throw OutboxWriterUnavailable() }
                    for (verify in proof.checks) {
                        currentCoroutineContext().ensureActive()
                        verify()
                    }
                    proof.earliest?.let { cutoff ->
                        if (cutoff != proof.lastDeadline && !db.withinOriginalLease(cutoff.toString()))
                            throw OutboxAdmissionRejected()
                    }
                }
                currentCoroutineContext().ensureActive()
                value
            }
        }
    }

    // A nested INSERT can consume the same last slot as its enclosing INSERT.
    // Check both lanes once per fresh writer, after deferred effects and before expiry checks.
    private suspend fun DbContext.verifyContinuationBudget() {
        if (!submissionSlotsIntact()) throw OutboxAdmissionRejected()
        if (fetchAll("""
            WITH usage AS (
                SELECT count(*) AS reserved, count(s.operation_id) AS spent
                FROM nd_outbox_continuation r LEFT JOIN nd_submission s ON
                    (s.namespace,s.tenant,s.caller_scope,s.submission_key,s.request_digest,s.operation_id)=
                    (r.namespace,r.tenant,r.caller_scope,r.child_key,r.child_digest,r.child_operation_id)
            )
            SELECT 1 FROM usage LEFT JOIN nd_outbox_continuation_profile p ON p.singleton
            WHERE (p.singleton IS NULL AND reserved=0)
               OR (p.resource_id=:resource AND p.generation=:generation
                   AND reserved<=p.continuation_reserve
                   AND (SELECT count(*) FROM nd_submission)-spent<=p.physical_limit-p.continuation_reserve)
        """.trimIndent(), mapOf("resource" to writer.resourceId, "generation" to writer.generation)).isEmpty())
            throw OutboxAdmissionRejected()
    }

    // EVENT already holds the singleton row lock. Any local DML (including
    // deferred triggers) also holds RowExclusiveLock until transaction end.
    // Only skip the second row read when we can prove the original read lock
    // is still held and this backend acquired no stronger relation lock.
    private suspend fun DbContext.writerLockUnchanged(relation: String): Boolean =
        fetchAll("""
            SELECT 1 FROM pg_catalog.pg_locks
            WHERE pid=pg_backend_pid() AND locktype='relation' AND granted
              AND relation=CAST(CAST(:relation AS text) AS oid)
            HAVING bool_or(mode='RowShareLock') AND bool_and(mode IN ('AccessShareLock','RowShareLock'))
        """.trimIndent(), mapOf("relation" to relation)).isNotEmpty()

    private suspend fun DbContext.transactionLimits(lockMillis: Int = 5_000) =
        limitDurableWaits(lockMillis = lockMillis, requireReadCommitted = true)

    private suspend fun DbContext.lockWriter(write: Boolean, rejectDrain: Boolean = write): Row {
        transactionLimits()
        return fetchWriterBinding(write, rejectDrain)
    }

    private suspend fun DbContext.fetchWriterBinding(write: Boolean, rejectDrain: Boolean): Row {
        val binding = if (write && eventOnly) fetchAll(EVENT_GATE).singleOrNull() else fetchAll("""
            SELECT resource_id, generation, writable, drain_deadline IS NOT NULL AS draining, ctid::text AS writer_tuple,
                to_regclass('nd_event_capacity') IS NOT NULL AS reusable,
                to_regclass('nd_result_plan') IS NOT NULL AS plans_enabled,
                to_regclass('nd_outbox_continuation_profile') IS NOT NULL AS continuations
            FROM nd_outbox_writer
            WHERE singleton FOR ${if (write) "UPDATE" else "SHARE"}
        """.trimIndent()).singleOrNull()
        if (binding == null || !binding.boolean("writable") || (rejectDrain && binding.boolean("draining")) ||
            binding.string("resource_id") != writer.resourceId || binding.long("generation") != writer.generation) {
            throw OutboxWriterUnavailable()
        }
        return binding
    }

    private class Route(val authority: OutboxAuthorityRead, val scope: OutboxScope, val handle: EnlistedRoutedOutbox)

    private class Enlistment(val db: DbContext, val writer: OutboxWriter, val identity: Any, val write: Boolean) :
        AbstractCoroutineContextElement(Enlistment) {
        var owner: Job? = null
        var plans: Boolean? = null
        var shared = false
        var reusable = false
        var hasIntent = false
        var emptyInsertSafe = false
        var route: Route? = null
        var earliest: Long? = null
        var lastDeadline: Long? = null
        val checks = mutableListOf<suspend () -> Unit>()
        val attachments = mutableSetOf<String>()
        companion object Key : CoroutineContext.Key<Enlistment>
    }
}

// AFTER ROW (including V079 slot charging) cannot run on an empty INSERT.
// BEFORE ROW can run before ON CONFLICT; statement triggers run even without candidates.
private const val EMPTY_INSERT_SAFE = """
    (SELECT count(*)=2 FROM pg_catalog.pg_class c
     WHERE c.oid IN ('nd_submission'::regclass, 'nd_outbox'::regclass)
       AND c.relkind='r' AND NOT c.relispartition AND NOT c.relrowsecurity AND NOT c.relhasrules
       AND NOT EXISTS (
           SELECT FROM pg_catalog.pg_trigger t WHERE t.tgrelid=c.oid
             AND (t.tgtype & 4)<>0 AND ((t.tgtype & 1)=0 OR (t.tgtype & 2)<>0)
       ))
    -- Domain checks can run even for omitted columns and belong to the type, not the table.
    AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a WHERE a.attrelid='nd_submission'::regclass
          AND a.attnum>0 AND NOT a.attisdropped
          AND a.atttypid NOT IN ('pg_catalog.text'::regtype, 'pg_catalog.uuid'::regtype,
                                 'pg_catalog.int8'::regtype, 'pg_catalog.bool'::regtype)
    )
    -- A speculative key can evaluate custom expressions before losing ON CONFLICT.
    -- Pinned built-ins have no pg_depend entry. References to the key's own
    -- columns are expected; other expression dependencies require isolation.
    AND NOT EXISTS (
        SELECT FROM (
            SELECT 'pg_catalog.pg_constraint'::regclass AS kind, oid AS object_id
            FROM pg_catalog.pg_constraint WHERE conrelid='nd_submission'::regclass AND contype='c'
            UNION ALL
            SELECT 'pg_catalog.pg_attrdef'::regclass, oid
            FROM pg_catalog.pg_attrdef WHERE adrelid='nd_submission'::regclass
            UNION ALL
            SELECT 'pg_catalog.pg_class'::regclass, indexrelid
            FROM pg_catalog.pg_index WHERE indrelid='nd_submission'::regclass
        ) expr JOIN pg_catalog.pg_depend d ON d.classid=expr.kind AND d.objid=expr.object_id
        WHERE d.deptype='n' AND NOT (
            d.refclassid='pg_catalog.pg_class'::regclass AND d.refobjid='nd_submission'::regclass
        )
    )
"""

private const val SUBMISSION_PROFILE = """
    WITH tables AS (
        SELECT 'nd_submission'::regclass AS keys_table, to_regclass('nd_submission_slot') AS slots,
            to_regclass('nd_event_capacity') IS NOT NULL AS reusable
    ), profile AS MATERIALIZED (
        -- A partial installation must not silently switch to a different capacity model.
        SELECT slots, reusable, NOT reusable AND slots IS NOT NULL AND to_regclass('nd_outbox_continuation_profile') IS NULL AS enabled
        FROM tables
        WHERE (NOT reusable AND slots IS NULL AND to_regprocedure('nd_charge_submission_slot()') IS NULL)
           OR EXISTS (
            SELECT FROM pg_catalog.pg_attribute k
            JOIN pg_catalog.pg_attribute s ON s.attrelid=slots AND s.attname='operation_id' AND NOT s.attisdropped
            JOIN pg_catalog.pg_constraint forward_fk ON forward_fk.conrelid=keys_table
              AND forward_fk.confrelid=slots AND forward_fk.conname=CASE WHEN reusable THEN 'nd_hot_has_slot' ELSE 'nd_submission_has_slot' END
              AND forward_fk.contype='f' AND forward_fk.convalidated
              AND forward_fk.condeferrable AND forward_fk.condeferred
              AND forward_fk.conkey=ARRAY[k.attnum] AND forward_fk.confkey=ARRAY[s.attnum]
            JOIN pg_catalog.pg_constraint reverse_fk ON reverse_fk.conrelid=slots
              AND reverse_fk.confrelid=keys_table AND reverse_fk.contype='f' AND reverse_fk.convalidated
              AND reverse_fk.confdeltype='r'
              AND reverse_fk.conkey=ARRAY[s.attnum] AND reverse_fk.confkey=ARRAY[k.attnum]
            WHERE k.attrelid=keys_table AND k.attname=CASE WHEN reusable THEN 'hot_id' ELSE 'operation_id' END AND NOT k.attisdropped
        )
    )
"""

// Both foreign keys protect occupied slots, but neither protects the free reserve.
// Slot numbers are local and must never enter the portable manifest.
internal suspend fun DbContext.submissionSlotsIntact(): Boolean {
    val profile = fetchAll("""
        $SUBMISSION_PROFILE
        SELECT reusable, slots IS NOT NULL AS charged, EXISTS (
            SELECT 1 FROM pg_catalog.pg_trigger
            WHERE tgrelid='nd_submission'::regclass AND tgname='nd_charge_submission_slot'
              AND tgfoid=to_regprocedure('nd_charge_submission_slot()') AND tgenabled IN ('O','A')
              AND tgtype=5
        ) AS charging FROM profile
    """.trimIndent()).singleOrNull() ?: return false
    if (!profile.boolean("charged")) return true
    val hot = if (profile.boolean("reusable")) " WHERE NOT retired" else ""
    return profile.boolean("charging") && fetchAll("""
        SELECT count(*)=$MAX_OUTBOX_SUBMISSIONS AND min(slot)=1 AND max(slot)=$MAX_OUTBOX_SUBMISSIONS
          AND count(operation_id)=(SELECT count(*) FROM nd_submission$hot) AS intact
        FROM nd_submission_slot
    """.trimIndent()).single().boolean("intact")
}

// Only one branch can lock a row. Unprovisioned and continuation writers still
// serialize their count-based budgets; legacy writers conflict with both modes.
private const val EVENT_GATE = """
    $SUBMISSION_PROFILE, parallel_writer AS MATERIALIZED (
        SELECT resource_id,generation,writable,drain_deadline IS NOT NULL AS draining,true AS shared_gate,
            ctid::text AS writer_tuple,tableoid::text AS writer_relation
        FROM nd_outbox_writer WHERE singleton AND (SELECT enabled FROM profile) FOR SHARE
    ), serial_writer AS MATERIALIZED (
        SELECT resource_id,generation,writable,drain_deadline IS NOT NULL AS draining,false AS shared_gate,
            ctid::text AS writer_tuple,tableoid::text AS writer_relation
        FROM nd_outbox_writer WHERE singleton AND NOT (SELECT enabled FROM profile) FOR UPDATE
    )
    SELECT w.*, (SELECT reusable FROM profile) AS reusable, $EMPTY_INSERT_SAFE AS empty_insert_safe,
        to_regclass('nd_result_plan') IS NOT NULL AS plans_enabled FROM (
        SELECT *,false AS continuations FROM parallel_writer
        UNION ALL SELECT *,to_regclass('nd_outbox_continuation_profile') IS NOT NULL AS continuations FROM serial_writer
    ) w
"""

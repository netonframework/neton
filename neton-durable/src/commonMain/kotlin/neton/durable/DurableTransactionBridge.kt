package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.Row
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal fun outboxOperationKey(scope: OutboxScope, operationId: String) =
    mapOf("namespace" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller, "id" to operationId)

// A row lock can outlive an eligibility decision. Read deadlines in a fresh statement after this lock.
internal suspend fun DbContext.lockOutboxOperation(scope: OutboxScope, operationId: String): Boolean = fetchAll("""
    SELECT 1 FROM nd_outbox WHERE namespace=:namespace AND tenant=:tenant AND caller_scope=:caller
      AND operation_id=CAST(CAST(:id AS text) AS uuid) FOR UPDATE
""".trimIndent(), outboxOperationKey(scope, operationId)).isNotEmpty()

/** A local PostgreSQL writer gate. DbContext alone owns commit and rollback. */
@OptIn(DbTransactionBridgeApi::class)
internal class DurableTransactionBridge(private val db: DbContext, private val writer: OutboxWriter) {
    suspend fun <R> transaction(context: DbContext, block: suspend DbContext.() -> R): R {
        check(context === db) { "Outbox requires its exact bound DbContext" }
        if (db.transactionIdentity() != null) {
            requireEnlisted()
            return block(db)
        }
        return open(write = true, block)
    }

    suspend fun <R> standalone(write: Boolean, block: suspend DbContext.() -> R): R {
        check(db.transactionIdentity() == null) { "Durable operation requires its own transaction boundary" }
        return open(write, block)
    }

    /** Retention takes its own row locks and must not authorize submissions or continue during drain. */
    suspend fun <R> retain(block: suspend DbContext.() -> R): R {
        check(db.transactionIdentity() == null) { "Durable retention requires its own transaction boundary" }
        return open(write = false, block = block, rejectDrain = true)
    }

    /** Evidence may settle an existing delivery under the shared writer fence, including during drain. */
    suspend fun <R> settleEvidence(block: suspend DbContext.() -> R): R = standalone(write = false, block)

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
            block(binding)
        }
    }

    /** Bound native SQL waits before attempting to acquire the shared writer fence. */
    suspend fun <R> readAudit(block: suspend DbContext.() -> R): R {
        check(db.transactionIdentity() == null) { "Outbox audit requires its own transaction boundary" }
        return enlisted(write = false) {
            limitOutboxReadStatements()
            lockWriter(write = false)
            block()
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
    suspend fun fenceManagementWrite() {
        check(db.transactionIdentity() != null) { "Outbox management requires an active transaction" }
        db.lockWriter(write = true)
    }

    suspend fun requireEnlisted() {
        val context = currentCoroutineContext()
        context.ensureActive()
        val proof = context[Enlistment]
        check(proof != null && proof.write && proof.db === db && proof.writer == writer &&
            proof.owner != null && proof.owner === context[Job] && proof.identity === db.transactionIdentity()) {
            "Outbox enqueue requires an active, prepared transaction in the owning coroutine"
        }
    }

    /** A multi-statement enlistment must not leave partial writes when its caller catches a failure. */
    suspend fun <R> enlistedMutation(block: suspend DbContext.() -> R): R {
        requireEnlisted()
        val proof = checkNotNull(currentCoroutineContext()[Enlistment])
        check(proof.failure == null) { "Durable transaction must roll back" }
        return try {
            outboxContinuationAdmission { block(db) }
        } catch (failure: Throwable) {
            proof.failure = failure
            throw failure
        }
    }

    private suspend fun <R> open(write: Boolean, block: suspend DbContext.() -> R, rejectDrain: Boolean = write): R =
        enlisted(write) {
            lockWriter(write, rejectDrain)
            if (write) outboxContinuationAdmission { block() } else block()
        }

    private suspend fun <R> enlisted(write: Boolean, block: suspend DbContext.() -> R): R {
        check(currentCoroutineContext()[Enlistment] == null) { "Unexpected Outbox transaction scope" }
        return durableStorageBoundary {
            db.transaction {
                check(this === db) { "Outbox requires its exact bound DbContext" }
                val identity = checkNotNull(db.transactionIdentity()) { "Database did not provide an active transaction" }
                val proof = Enlistment(db, writer, identity, write)
                withContext(proof) {
                    proof.owner = checkNotNull(currentCoroutineContext()[Job])
                    try {
                        val value = block(db)
                        proof.failure?.let { throw it }
                        value
                    } finally {
                        proof.owner = null
                    }
                }
            }
        }
    }

    private suspend fun DbContext.transactionLimits(lockMillis: Int = 5_000) {
        // Apply local caps before taking the gate, without lengthening a deployment's tighter limits.
        val settings = fetchAll("""
            SELECT current_setting('transaction_isolation') AS isolation,
                CASE WHEN setting::integer NOT BETWEEN 1 AND limits.millis
                    THEN set_config(name, limits.millis::text, true) END AS applied
            FROM pg_settings JOIN (VALUES ('lock_timeout', CAST(:lock_ms AS integer)), ('statement_timeout', 8000),
                ('idle_in_transaction_session_timeout', 15000)) AS limits(name, millis) USING (name)
        """.trimIndent(), mapOf("lock_ms" to lockMillis))
        // A fresh snapshot after acquiring the writer row is required for admission and lookup.
        check(settings.size == 3) { "Outbox requires transaction-local timeout settings" }
        check(settings.all { it.string("isolation") == "read committed" }) { "Outbox requires READ COMMITTED" }
    }

    private suspend fun DbContext.lockWriter(write: Boolean, rejectDrain: Boolean = write) {
        transactionLimits()
        val binding = fetchAll("""
            SELECT resource_id, generation, writable, drain_deadline IS NOT NULL AS draining FROM nd_outbox_writer
            WHERE singleton FOR ${if (write) "UPDATE" else "SHARE"}
        """.trimIndent()).singleOrNull()
        if (binding == null || !binding.boolean("writable") || (rejectDrain && binding.boolean("draining")) ||
            binding.string("resource_id") != writer.resourceId || binding.long("generation") != writer.generation) {
            throw OutboxWriterUnavailable()
        }
    }

    private class Enlistment(val db: DbContext, val writer: OutboxWriter, val identity: Any, val write: Boolean) :
        AbstractCoroutineContextElement(Enlistment) {
        var owner: Job? = null
        var failure: Throwable? = null
        companion object Key : CoroutineContext.Key<Enlistment>
    }
}

package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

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

    /** Evidence may settle an existing delivery under the shared writer fence, including during drain. */
    suspend fun <R> settleEvidence(block: suspend DbContext.() -> R): R = standalone(write = false, block)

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

    private suspend fun <R> open(write: Boolean, block: suspend DbContext.() -> R): R {
        check(currentCoroutineContext()[Enlistment] == null) { "Unexpected Outbox transaction scope" }
        return db.transaction {
            val identity = checkNotNull(db.transactionIdentity()) { "Database did not provide an active transaction" }
            lockWriter(write)
            val proof = Enlistment(db, writer, identity, write)
            withContext(proof) {
                proof.owner = checkNotNull(currentCoroutineContext()[Job])
                try {
                    block(db)
                } finally {
                    proof.owner = null
                }
            }
        }
    }

    private suspend fun DbContext.lockWriter(write: Boolean) {
        // Apply local caps before taking the gate, without lengthening a deployment's tighter limits.
        val settings = fetchAll("""
            SELECT current_setting('transaction_isolation') AS isolation,
                CASE WHEN setting::integer NOT BETWEEN 1 AND limits.millis
                    THEN set_config(name, limits.millis::text, true) END AS applied
            FROM pg_settings JOIN (VALUES ('lock_timeout', 5000), ('statement_timeout', 8000),
                ('idle_in_transaction_session_timeout', 15000)) AS limits(name, millis) USING (name)
        """.trimIndent())
        // A fresh snapshot after acquiring the writer row is required for admission and lookup.
        check(settings.size == 3) { "Outbox requires transaction-local timeout settings" }
        check(settings.all { it.string("isolation") == "read committed" }) { "Outbox requires READ COMMITTED" }
        val binding = fetchAll("""
            SELECT resource_id, generation, writable, drain_deadline IS NOT NULL AS draining FROM nd_outbox_writer
            WHERE singleton FOR ${if (write) "UPDATE" else "SHARE"}
        """.trimIndent()).singleOrNull()
        if (binding == null || !binding.boolean("writable") || (write && binding.boolean("draining")) ||
            binding.string("resource_id") != writer.resourceId || binding.long("generation") != writer.generation) {
            throw OutboxWriterUnavailable()
        }
    }

    private class Enlistment(val db: DbContext, val writer: OutboxWriter, val identity: Any, val write: Boolean) :
        AbstractCoroutineContextElement(Enlistment) {
        var owner: Job? = null
        companion object Key : CoroutineContext.Key<Enlistment>
    }
}

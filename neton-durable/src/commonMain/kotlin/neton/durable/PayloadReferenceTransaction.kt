package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.markTransactionRollbackOnly
import neton.database.api.requireDurableOwnerExit
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class PayloadReferencePaused : IllegalStateException("Payload reference operations are paused")

/** Enlist the exact payload catalog before taking any application locks, including for non-draining tenants. */
suspend fun <R> DbContext.transaction(catalog: PayloadCatalog, block: suspend DbContext.() -> R): R =
    catalog.referenceTransaction(this, block)

/** Enlist this exact multipart broker before locking its application owner. */
suspend fun <R> DbContext.transaction(broker: ExternalMultipartPayloads, block: suspend DbContext.() -> R): R =
    broker.referenceTransaction(this, block)

@OptIn(DbTransactionBridgeApi::class)
internal class PayloadReferenceTransaction(private val db: DbContext, private val admit: suspend (DbContext) -> Boolean) {
    suspend fun <R> transaction(context: DbContext, block: suspend DbContext.() -> R,
        verifyExit: (suspend DbContext.() -> Unit)? = null): R {
        check(context === db) { "Payload references require their exact bound DbContext" }
        if (db.transactionIdentity() != null) {
            check(verifyExit == null) { "A routed payload operation requires its own transaction" }
            requireEnlisted()
            return db.joinedMutation(block)
        }
        check(currentCoroutineContext()[Proof] == null) { "Unexpected payload reference transaction scope" }
        return durableStorageBoundary {
            db.transaction {
                check(this === db) { "Payload references require their exact bound DbContext" }
                val id = checkNotNull(db.transactionIdentity())
                limitDurableWaits()
                if (!admit(db)) throw PayloadReferencePaused()
                val proof = Proof(this@PayloadReferenceTransaction, id)
                withContext(proof) {
                    proof.owner = checkNotNull(currentCoroutineContext()[Job])
                    val result = try {
                        block(db)
                    } finally {
                        proof.owner = null
                    }
                    currentCoroutineContext().ensureActive()
                    // A caught JOIN failure must win before any deferred reference writes run.
                    db.requireDurableOwnerExit()
                    if (proof.checks.isNotEmpty() || verifyExit != null) {
                        db.flushDurableWrites()
                        proof.checks.values.forEach { it() }
                        // Shared admission excludes other drainers, not deferred effects in this transaction.
                        if (!admit(db)) throw PayloadReferencePaused()
                        verifyExit?.invoke(db)
                    }
                    currentCoroutineContext().ensureActive()
                    result
                }
            }
        }
    }

    suspend fun requireEnlisted() {
        val context = currentCoroutineContext()
        context.ensureActive()
        val proof = context[Proof]
        check(proof != null && proof.bridge.db === db && proof.owner != null && proof.owner === context[Job] &&
            proof.identity === db.transactionIdentity()) { "Payload references require their prepared owner transaction" }
        if (proof.bridge !== this) {
            val failure = IllegalStateException("Payload references require their prepared owner transaction")
            if (proof.checks.isNotEmpty()) db.markTransactionRollbackOnly(failure)
            throw failure
        }
    }

    // A JOIN may detach and reattach. Keep the first object identity and the last intent per owner.
    suspend fun onExit(key: String, owner: String, binding: String, verify: suspend (String) -> Unit) {
        requireEnlisted()
        val proof = checkNotNull(currentCoroutineContext()[Proof])
        val original = proof.bindings.getOrPut(key) { binding }
        proof.checks[key to owner] = { verify(original) }
    }

    private class Proof(val bridge: PayloadReferenceTransaction, val identity: Any) : AbstractCoroutineContextElement(Key) {
        val bindings = mutableMapOf<String, String>()
        val checks = mutableMapOf<Pair<String, String>, suspend () -> Unit>()
        var owner: Job? = null
        companion object Key : CoroutineContext.Key<Proof>
    }
}

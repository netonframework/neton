@file:OptIn(neton.database.api.DbTransactionBridgeApi::class)

package neton.saga

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.database.api.DbContext
import neton.database.api.markTransactionRollbackOnly
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Local only. Apply dependent writes only when created; commit belongs to the caller. */
class EnlistedSaga internal constructor(val sagaId: String, val flowVersion: Int, val created: Boolean)

suspend fun <T> DbContext.transaction(runtime: SerialSagaRuntime, block: suspend DbContext.() -> T): T =
    runtime.prepareStart(this, block)

private class StartScope(val runtime: SerialSagaRuntime) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<StartScope>
    var owner: Job? = null
    var identity: Any? = null
    var writer: DbContext? = null
    var rollbackCause: Throwable? = null
    val checks = mutableListOf<suspend DbContext.() -> Unit>()
}

internal suspend fun verifySagaStartBeforeCommit(verify: suspend DbContext.() -> Unit) {
    val context = currentCoroutineContext()
    context.ensureActive()
    val proof = checkNotNull(context[StartScope])
    check(proof.owner != null && proof.owner === context[Job])
    proof.checks.add(verify)
}

internal suspend fun DbContext.requireStandaloneSaga() {
    val context = currentCoroutineContext()
    context.ensureActive()
    // A different DbContext may not see the transaction that holds the start gate.
    check(context[StartScope] == null && !inTransaction()) { "Saga API requires its own transaction boundary" }
}

internal suspend fun <T> prepareSagaStart(runtime: SerialSagaRuntime, db: DbContext, writer: DbContext,
    verifyWriter: suspend DbContext.() -> Unit,
    block: suspend DbContext.() -> T): T {
    currentCoroutineContext().ensureActive()
    if (db.transactionIdentity() != null) return enlistedSagaStart(runtime, db) { block(db) }
    check(currentCoroutineContext()[StartScope] == null) { "Expired Saga start transaction" }
    val proof = StartScope(runtime)
    // Install before the capacity gate: changing Job afterwards would invalidate its ownership.
    return withContext(proof) {
        writer.transaction {
            proof.identity = checkNotNull(db.transactionIdentity())
            proof.owner = checkNotNull(currentCoroutineContext()[Job])
            proof.writer = this
            try {
                currentCoroutineContext().ensureActive()
                val result = block(db)
                currentCoroutineContext().ensureActive()
                // Revoke JOIN rights before running any exit checks.
                proof.owner = null
                // The DB runner checks rollback-only after this block. Never flush a failed JOIN.
                proof.rollbackCause?.let { throw it }
                // Admission itself can bind the scope even when no start was enqueued.
                execute("SET CONSTRAINTS ALL IMMEDIATE")
                currentCoroutineContext().ensureActive()
                verifyWriter()
                for (verify in proof.checks) {
                    currentCoroutineContext().ensureActive()
                    verify(this)
                }
                currentCoroutineContext().ensureActive()
                result
            } finally {
                proof.checks.clear()
                proof.rollbackCause = null
                proof.owner = null
                proof.writer = null
                proof.identity = null
            }
        }
    }
}

internal suspend fun <T> enlistedSagaStart(runtime: SerialSagaRuntime, db: DbContext,
    block: suspend DbContext.() -> T): T {
    val context = currentCoroutineContext()
    context.ensureActive()
    val proof = context[StartScope]
    check(proof != null && proof.runtime === runtime && proof.owner != null && proof.owner === context[Job] &&
        proof.identity === db.transactionIdentity()) { "Saga enqueue requires its owning prepared transaction" }
    proof.rollbackCause?.let { throw it }
    return try {
        block(checkNotNull(proof.writer)).also {
            context.ensureActive()
            proof.rollbackCause?.let { throw it }
        }
    } catch (failure: Throwable) {
        if (proof.rollbackCause == null) proof.rollbackCause = failure
        db.markTransactionRollbackOnly(failure)
        throw failure
    }
}

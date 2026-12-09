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

@OptIn(DbTransactionBridgeApi::class)
internal suspend fun DbContext.requireStandaloneInbox(message: String = "Inbox operation requires its own transaction boundary") {
    currentCoroutineContext().ensureActive()
    check(transactionIdentity() == null && currentCoroutineContext()[InboxTransaction] == null) {
        message
    }
}

/** Receipt-producing operations, reads and worker phases never JOIN an ambient transaction. */
@OptIn(DbTransactionBridgeApi::class)
internal suspend fun <R> DbContext.inboxTransaction(
    scope: InboxScope, profile: InboxProfile, proof: MigrationActivationReceipt? = null,
    boundaryError: String = "Inbox operation requires its own transaction boundary",
    block: suspend DbContext.() -> R,
): R {
    requireStandaloneInbox(boundaryError)
    val bound = this
    return transaction {
        check(this === bound) { "Inbox requires its exact bound DbContext" }
        val identity = checkNotNull(transactionIdentity()) { "Inbox requires an active database transaction" }
        inInboxTransaction(identity) {
            if (proof == null) inboxAdmission(scope, profile) else inboxAuthorityAdmission(scope, profile, proof)
            block()
        }
    }
}

/** The existing receipt-free synchronous entry may join; the caller still owns commit and rollback. */
@OptIn(DbTransactionBridgeApi::class)
internal suspend fun DbContext.joinCommittedInbox(scope: InboxScope, block: suspend DbContext.() -> Unit) {
    val context = currentCoroutineContext()
    context.ensureActive()
    val identity = checkNotNull(transactionIdentity()) { "applyInTransaction requires a caller transaction" }
    context[InboxTransaction]?.let {
        check(it.db === this && it.identity === identity && it.owner != null && it.owner === context[Job]) {
            "Inbox transaction requires its owning coroutine and exact database session"
        }
    }
    // Do not replace the caller's Job: other prepared participants can be bound to it.
    inboxAdmission(scope, InboxProfile.COMMITTED)
    block()
}

private suspend fun <R> DbContext.inInboxTransaction(identity: Any, block: suspend DbContext.() -> R): R {
    val boundary = InboxTransaction(this, identity)
    return withContext(boundary) {
        boundary.owner = checkNotNull(currentCoroutineContext()[Job])
        try {
            block()
        } finally {
            boundary.owner = null
        }
    }
}

private class InboxTransaction(val db: DbContext, val identity: Any) : AbstractCoroutineContextElement(Key) {
    var owner: Job? = null
    companion object Key : CoroutineContext.Key<InboxTransaction>
}

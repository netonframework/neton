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

/** Prepare admission before business locks. Only an identical nested enlistment may JOIN. */
suspend fun <R> DbContext.transaction(inbox: AsyncInbox, block: suspend DbContext.(EnlistedAsyncInbox) -> R): R =
    inbox.transaction(this, block)

/** A staged write is not a receipt. Use AsyncInbox.lookup after the outer commit. */
class EnlistedAsyncInbox internal constructor(internal val inbox: AsyncInbox) {
    suspend fun enqueue(id: DeliveryIdentity, acceptUntil: Long, canonicalPayload: String) {
        inbox.enqueue(this, id, acceptUntil, canonicalPayload)
    }
}

@OptIn(DbTransactionBridgeApi::class)
internal suspend fun <R> DbContext.prepareAsyncInbox(inbox: AsyncInbox, scope: InboxScope,
    block: suspend DbContext.(EnlistedAsyncInbox) -> R): R {
    if (transactionIdentity() != null) {
        val enlisted = asyncInboxOwner(scope).enlisted
        check(enlisted != null && enlisted.inbox === inbox) { "Async Inbox was not prepared" }
        return joinedMutation { block(enlisted) }
    }
    return inboxTransaction(scope, InboxProfile.ASYNC) {
        val enlisted = EnlistedAsyncInbox(inbox)
        asyncInboxOwner(scope).enlisted = enlisted
        block(enlisted)
    }
}

internal suspend fun DbContext.requireAsyncEnlistment(scope: InboxScope, enlisted: EnlistedAsyncInbox) {
    check(asyncInboxOwner(scope).enlisted === enlisted) { "Expired Async Inbox enlistment" }
}

internal suspend fun DbContext.atAsyncInboxExit(scope: InboxScope, verify: suspend () -> Unit) {
    asyncInboxOwner(scope).checks.add(verify)
}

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
    return durableStorageBoundary {
        transaction {
            check(this === bound) { "Inbox requires its exact bound DbContext" }
            val identity = checkNotNull(transactionIdentity()) { "Inbox requires an active database transaction" }
            inInboxTransaction(identity, scope, profile) {
                if (proof == null) inboxAdmission(scope, profile) else inboxAuthorityAdmission(scope, profile, proof)
                currentCoroutineContext().ensureActive()
                val result = block()
                // A handler or sink may consume cancellation and return normally.
                currentCoroutineContext().ensureActive()
                result
            }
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
        check(it.db === this && it.identity === identity && it.owner != null && it.owner === context[Job] &&
            it.scope == scope && it.profile == InboxProfile.COMMITTED) {
            "Inbox transaction requires its owning coroutine and exact database session"
        }
        return block()
    }
    // Do not replace the caller's Job: other prepared participants can be bound to it.
    inboxAdmission(scope, InboxProfile.COMMITTED)
    block()
}

/** Bind an enqueue to the exact terminal sink, not merely any active transaction from this database. */
internal suspend fun DbContext.publishInboxTerminal(scope: InboxScope, receipt: AsyncInboxReceipt, sink: AsyncInboxTerminalSink) {
    val boundary = asyncInboxOwner(scope)
    check(boundary.terminal == null) { "Nested Inbox terminal sink" }
    boundary.terminal = receipt
    try {
        sink.enqueue(this, receipt)
        currentCoroutineContext().ensureActive()
    } finally {
        boundary.terminal = null
    }
}

internal suspend fun DbContext.requireInboxTerminal(scope: InboxScope, receipt: AsyncInboxReceipt) {
    check(asyncInboxOwner(scope).terminal == receipt) { "RESULT requires the current Inbox terminal receipt" }
}

internal suspend fun DbContext.verifyResultAtInboxExit(scope: InboxScope, receipt: AsyncInboxReceipt,
    verify: suspend () -> Unit) {
    val boundary = asyncInboxOwner(scope)
    check(boundary.terminal == receipt && boundary.verifyResult == null)
    boundary.verifyResult = verify
}

/** Run after the terminal UPDATE (including triggers), but before the final lease fence. */
internal suspend fun DbContext.takeInboxResultCheck(scope: InboxScope): (suspend () -> Unit)? {
    val boundary = asyncInboxOwner(scope)
    check(boundary.terminal == null)
    val verify = boundary.verifyResult
    boundary.verifyResult = null
    return verify
}

@OptIn(DbTransactionBridgeApi::class)
private suspend fun DbContext.asyncInboxOwner(scope: InboxScope): InboxTransaction {
    val context = currentCoroutineContext()
    context.ensureActive()
    val boundary = context[InboxTransaction]
    check(boundary != null && boundary.db === this && boundary.scope == scope && boundary.profile == InboxProfile.ASYNC &&
        boundary.owner != null && boundary.owner === context[Job] && boundary.identity === transactionIdentity()) {
        "Inbox terminal sink requires its exact owner transaction and coroutine"
    }
    return boundary
}

/** withContext creates a new Job. Rebind only the checked local effect, never the terminal sink. */
internal suspend fun <R> DbContext.tracedInboxEffect(scope: InboxScope, correlation: CoroutineContext,
    block: suspend DbContext.() -> R): R {
    val parent = asyncInboxOwner(scope)
    check(parent.terminal == null)
    return inInboxTransaction(parent.identity, scope, InboxProfile.ASYNC, correlation, block)
}

private suspend fun <R> DbContext.inInboxTransaction(identity: Any, scope: InboxScope, profile: InboxProfile,
    correlation: CoroutineContext? = null,
    block: suspend DbContext.() -> R): R {
    val boundary = InboxTransaction(this, identity, scope, profile)
    val completed = withContext(if (correlation == null) boundary else boundary + correlation) {
        boundary.owner = checkNotNull(currentCoroutineContext()[Job])
        try {
            val result = block()
            check(boundary.verifyResult == null) { "Inbox RESULT verification was skipped" }
            currentCoroutineContext().ensureActive()
            result
        } finally {
            boundary.verifyResult = null
            boundary.owner = null
            boundary.enlisted = null
        }
    }
    // withContext has joined structured children. No user work may follow these checks.
    currentCoroutineContext().ensureActive()
    if (boundary.checks.isNotEmpty()) execute("SET CONSTRAINTS ALL IMMEDIATE")
    for (verify in boundary.checks) verify()
    currentCoroutineContext().ensureActive()
    return completed
}

private class InboxTransaction(val db: DbContext, val identity: Any, val scope: InboxScope, val profile: InboxProfile) :
    AbstractCoroutineContextElement(Key) {
    var owner: Job? = null
    var enlisted: EnlistedAsyncInbox? = null
    val checks = mutableListOf<suspend () -> Unit>()
    var terminal: AsyncInboxReceipt? = null
    var verifyResult: (suspend () -> Unit)? = null
    companion object Key : CoroutineContext.Key<InboxTransaction>
}

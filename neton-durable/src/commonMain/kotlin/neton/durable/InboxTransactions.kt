package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Prepare the synchronous scope before business locks. A JOIN cannot add a new participant. */
@OptIn(DbTransactionBridgeApi::class)
suspend fun <R> DbContext.transaction(delivery: CommittedDelivery, scope: InboxScope,
    block: suspend DbContext.(EnlistedCommittedDelivery) -> R): R {
    check(this === delivery.db) { "Committed delivery requires its bound DbContext" }
    if (transactionIdentity() != null) {
        val enlisted = inboxOwner(scope, InboxProfile.COMMITTED).committed
        check(enlisted != null && enlisted.delivery === delivery) { "Committed delivery was not prepared" }
        return joinedMutation { block(enlisted) }
    }
    return inboxTransaction(scope, InboxProfile.COMMITTED) {
        val enlisted = EnlistedCommittedDelivery(delivery)
        inboxOwner(scope, InboxProfile.COMMITTED).committed = enlisted
        block(enlisted)
    }
}

/** No ACK until the caller commits and reads the receipt through CommittedDelivery.lookup. */
class EnlistedCommittedDelivery internal constructor(internal val delivery: CommittedDelivery) {
    suspend fun apply(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit) {
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        check(delivery.db.inboxOwner(scope, InboxProfile.COMMITTED).committed === this) {
            "Expired committed delivery enlistment"
        }
        delivery.applyInTransaction(id, expiresAt, effect)
    }
}

internal suspend fun DbContext.atCommittedInboxExit(scope: InboxScope, verify: suspend () -> Unit) {
    // The legacy caller-owned transaction has no Inbox exit hook.
    if (currentCoroutineContext()[InboxTransaction] != null) {
        inboxOwner(scope, InboxProfile.COMMITTED).checks.add(verify)
    }
}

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

internal suspend fun DbContext.atAsyncInboxExit(scope: InboxScope, freshDeadline: Long? = null,
    verify: suspend () -> Unit) {
    val owner = asyncInboxOwner(scope)
    if (freshDeadline != null) owner.acceptUntil = minOf(owner.acceptUntil ?: freshDeadline, freshDeadline)
    owner.checks.add(verify)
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
            currentCoroutineContext().ensureActive()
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
internal suspend fun DbContext.joinCommittedInbox(scope: InboxScope, delivery: CommittedDelivery,
    block: suspend DbContext.() -> Unit) {
    val context = currentCoroutineContext()
    context.ensureActive()
    if (context[InboxTransaction] != null) {
        val prepared = inboxOwner(scope, InboxProfile.COMMITTED).committed
        check(prepared == null || prepared.delivery === delivery) { "Different committed delivery writer" }
        return joinedMutation(block)
    }
    checkNotNull(transactionIdentity()) { "applyInTransaction requires a caller transaction" }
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

private suspend fun DbContext.asyncInboxOwner(scope: InboxScope) = inboxOwner(scope, InboxProfile.ASYNC)

@OptIn(DbTransactionBridgeApi::class)
private suspend fun DbContext.inboxOwner(scope: InboxScope, profile: InboxProfile): InboxTransaction {
    val context = currentCoroutineContext()
    context.ensureActive()
    val boundary = context[InboxTransaction]
    check(boundary != null && boundary.db === this && boundary.scope == scope && boundary.profile == profile &&
        boundary.owner != null && boundary.owner === context[Job] && boundary.identity === transactionIdentity()) {
        "Inbox requires its exact owner transaction, scope and coroutine"
    }
    return boundary
}

/** Rebind the checked effect to the trace/timeout Job, never the terminal sink. */
internal suspend fun DbContext.localInboxEffect(scope: InboxScope, correlation: CoroutineContext?,
    budgetMillis: Long?, block: suspend DbContext.() -> String): String? {
    val parent = asyncInboxOwner(scope)
    check(parent.terminal == null)
    if (budgetMillis == null) return if (correlation == null) block()
        else inInboxTransaction(parent.identity, scope, InboxProfile.ASYNC, correlation, block)
    return withTimeoutOrNull(budgetMillis) {
        inInboxTransaction(parent.identity, scope, InboxProfile.ASYNC, correlation) {
            try {
                block()
            } finally {
                // A handler can translate cancellation into a return value or a domain rejection.
                currentCoroutineContext().ensureActive()
            }
        }
    }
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
            boundary.committed = null
        }
    }
    // withContext has joined structured children. No user work may follow these checks.
    currentCoroutineContext().ensureActive()
    if (boundary.checks.isNotEmpty()) execute("SET CONSTRAINTS ALL IMMEDIATE")
    for (verify in boundary.checks) {
        currentCoroutineContext().ensureActive()
        verify()
    }
    // A later JOIN's reservation checks may outlive an earlier fresh enqueue. Replays do not expire.
    boundary.acceptUntil?.let {
        currentCoroutineContext().ensureActive()
        if (!withinOriginalLease(it.toString())) throw DeliveryExpired()
    }
    currentCoroutineContext().ensureActive()
    return completed
}

private class InboxTransaction(val db: DbContext, val identity: Any, val scope: InboxScope, val profile: InboxProfile) :
    AbstractCoroutineContextElement(Key) {
    var owner: Job? = null
    var enlisted: EnlistedAsyncInbox? = null
    var committed: EnlistedCommittedDelivery? = null
    val checks = mutableListOf<suspend () -> Unit>()
    var acceptUntil: Long? = null
    var terminal: AsyncInboxReceipt? = null
    var verifyResult: (suspend () -> Unit)? = null
    companion object Key : CoroutineContext.Key<InboxTransaction>
}

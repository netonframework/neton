package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.markTransactionRollbackOnly
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Prepare the synchronous scope before business locks. A JOIN cannot add a new participant. */
suspend fun <R> DbContext.transaction(delivery: CommittedDelivery, scope: InboxScope,
    block: suspend DbContext.(EnlistedCommittedDelivery) -> R): R =
    prepareCommittedInbox(delivery, scope, null, block)

/** Resolve the pinned writer before local locks. Read the receipt through [route] after commit. */
suspend fun <R> DbContext.transaction(route: InboxAuthorityRead, delivery: CommittedDelivery,
    block: suspend DbContext.(EnlistedCommittedDelivery) -> R): R =
    prepareCommittedInbox(delivery, route.writeScope(this, InboxProfile.COMMITTED), route, block)

@OptIn(DbTransactionBridgeApi::class)
private suspend fun <R> DbContext.prepareCommittedInbox(delivery: CommittedDelivery, scope: InboxScope,
    route: InboxAuthorityRead?,
    block: suspend DbContext.(EnlistedCommittedDelivery) -> R): R {
    check(this === delivery.db) { "Committed delivery requires its bound DbContext" }
    if (transactionIdentity() != null) {
        val owner = inboxOwner(scope, InboxProfile.COMMITTED)
        val enlisted = owner.committed
        if (enlisted == null || enlisted.delivery !== delivery || owner.route !== route)
            owner.reject("Committed delivery was not prepared")
        return joinedMutation { block(enlisted) }
    }
    return inboxTransaction(scope, InboxProfile.COMMITTED, route = route) {
        val enlisted = EnlistedCommittedDelivery(delivery)
        inboxOwner(scope, InboxProfile.COMMITTED).committed = enlisted
        block(enlisted)
    }
}

/** No ACK until the caller commits and reads the receipt through CommittedDelivery.lookup. */
class EnlistedCommittedDelivery internal constructor(internal val delivery: CommittedDelivery) {
    suspend fun apply(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit) {
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        val owner = delivery.db.inboxOwner(scope, InboxProfile.COMMITTED)
        if (owner.committed !== this) owner.reject("Expired committed delivery enlistment")
        delivery.applyInTransaction(id, expiresAt, effect)
    }
}

internal suspend fun DbContext.atCommittedInboxExit(scope: InboxScope, verify: suspend () -> Unit) {
    inboxOwner(scope, InboxProfile.COMMITTED).checks.add(verify)
}

/** Prepare admission before business locks. Only an identical nested enlistment may JOIN. */
suspend fun <R> DbContext.transaction(inbox: AsyncInbox, block: suspend DbContext.(EnlistedAsyncInbox) -> R): R =
    inbox.transaction(this, null, block)

/** Preserve the configured terminal sink and capacity reservations on the proven target. */
suspend fun <R> DbContext.transaction(route: InboxAuthorityRead, inbox: AsyncInbox,
    block: suspend DbContext.(EnlistedAsyncInbox) -> R): R =
    inbox.transaction(this, route, block)

/** A staged write is not a receipt. Use AsyncInbox.lookup after the outer commit. */
class EnlistedAsyncInbox internal constructor(internal val inbox: AsyncInbox) {
    suspend fun enqueue(id: DeliveryIdentity, acceptUntil: Long, canonicalPayload: String) {
        inbox.enqueue(this, id, acceptUntil, canonicalPayload)
    }
}

@OptIn(DbTransactionBridgeApi::class)
internal suspend fun <R> DbContext.prepareAsyncInbox(inbox: AsyncInbox, scope: InboxScope, route: InboxAuthorityRead?,
    block: suspend DbContext.(EnlistedAsyncInbox) -> R): R {
    if (transactionIdentity() != null) {
        val owner = asyncInboxOwner(scope)
        val enlisted = owner.enlisted
        if (enlisted == null || enlisted.inbox !== inbox || owner.route !== route)
            owner.reject("Async Inbox was not prepared")
        return joinedMutation { block(enlisted) }
    }
    check(route == null || route.writeScope(this, InboxProfile.ASYNC) == scope) { "Async Inbox route scope mismatch" }
    return inboxTransaction(scope, InboxProfile.ASYNC, route = route) {
        val enlisted = EnlistedAsyncInbox(inbox)
        asyncInboxOwner(scope).enlisted = enlisted
        block(enlisted)
    }
}

internal suspend fun DbContext.requireAsyncEnlistment(scope: InboxScope, enlisted: EnlistedAsyncInbox) {
    val owner = asyncInboxOwner(scope)
    if (owner.enlisted !== enlisted) owner.reject("Expired Async Inbox enlistment")
}

internal suspend fun DbContext.atAsyncInboxExit(scope: InboxScope, freshDeadline: Long? = null,
    existingReservation: String? = null, verify: suspend () -> Unit) {
    val owner = asyncInboxOwner(scope)
    if (freshDeadline != null) owner.acceptUntil = minOf(owner.acceptUntil ?: freshDeadline, freshDeadline)
    if (existingReservation != null) owner.reservations.add(existingReservation)
    owner.checks.add(verify)
}

internal suspend fun DbContext.pinResultPool(scope: InboxScope, pool: String, limit: Int) {
    val owner = asyncInboxOwner(scope)
    val quota = pool to limit
    if (owner.poolQuota != null && owner.poolQuota != quota) throw ResultOutboxUnavailable()
    owner.poolQuota = quota
}

// Only a fresh pooled acceptance holds the pool gate. Reconcile once per owner,
// after deferred writes, using one snapshot even if another scope confirms concurrently.
private suspend fun DbContext.verifyPoolQuota(pool: String, limit: Int) {
    if (fetchAll("""
        WITH required AS (
            SELECT i.receipt_id, i.result_operation_id IS NOT NULL AND
                ((i.result IS NULL AND i.rejection IS NULL) = (q.receipt_id IS NULL)) AS valid
            FROM public.nd_async_result_pool_member m
            JOIN public.nd_async_inbox i USING (namespace,tenant,source_id,target_id)
            LEFT JOIN public.nd_async_result_outbox q ON q.receipt_id=i.receipt_id
            WHERE m.pool_id=:pool AND i.canonical_message_id IS NULL
              AND ((i.result IS NULL AND i.rejection IS NULL)
                   OR (i.result_operation_id IS NOT NULL AND q.state IS DISTINCT FROM 'CONFIRMED'))
            LIMIT (CAST(:bound AS integer)+1)
        ), charged AS (
            SELECT receipt_id FROM public.nd_async_result_pool_charge WHERE pool_id=:pool
            LIMIT (CAST(:bound AS integer)+1)
        )
        SELECT 1 FROM public.nd_async_result_pool WHERE pool_id=:pool AND outstanding_limit=:bound
          AND (SELECT count(*) FROM charged)<=:bound
          AND NOT EXISTS (SELECT FROM required r FULL JOIN charged c USING (receipt_id)
                          WHERE r.valid IS NOT TRUE OR c.receipt_id IS NULL)
    """.trimIndent(), mapOf("pool" to pool, "bound" to limit)).isEmpty()) throw ResultOutboxUnavailable()
}

// Replays and aliases do not acquire capacity. Observe the canonical reservation, delivery and
// charge together, so a concurrent worker or confirmation cannot split the evidence across reads.
private suspend fun DbContext.verifyInboxReservations(scope: InboxScope, receipts: Set<String>) {
    val schema = fetchAll("""
        SELECT to_regclass('public.nd_async_result_pool_member') IS NOT NULL AS members,
               to_regclass('public.nd_async_result_pool_charge') IS NOT NULL AS charges,
               to_regclass('public.nd_async_result_pool') IS NOT NULL AS pools,
               to_regclass('public.nd_async_result_outbox') IS NOT NULL AS queue
    """.trimIndent()).single()
    val pooled = schema.boolean("members")
    if (!schema.boolean("queue") || schema.boolean("charges") != pooled || schema.boolean("pools") != pooled)
        throw ResultOutboxUnavailable()
    val charge = if (!pooled) "" else """
        AND (SELECT pool_id FROM public.nd_async_result_pool_charge WHERE receipt_id=i.receipt_id)
            IS NOT DISTINCT FROM CASE WHEN q.state IS DISTINCT FROM 'CONFIRMED' THEN
                (SELECT pool_id FROM public.nd_async_result_pool_member WHERE $inboxWhere) END
    """.trimIndent()
    if (fetchAll("""
        SELECT 1 FROM (${resultScopeCapacity(pooled = false)}) capacity
        WHERE capacity.fits AND NOT EXISTS (
            SELECT FROM unnest(string_to_array(:ids,',')::uuid[]) r(id)
            LEFT JOIN nd_async_inbox i ON i.receipt_id=r.id
            LEFT JOIN nd_async_result_outbox q ON q.receipt_id=r.id
            WHERE ((i.namespace,i.tenant,i.source_id,i.target_id)=(:ns,:tenant,:src,:dst)
                AND i.canonical_message_id IS NULL AND i.result_operation_id IS NOT NULL
                AND CASE WHEN i.result IS NULL AND i.rejection IS NULL THEN q.receipt_id IS NULL
                    ELSE q.receipt_id IS NOT NULL AND q.send_until=i.result_send_until
                        AND q.wire::jsonb->>'operationId'=i.result_operation_id::text
                        AND (q.namespace,q.tenant,q.source_id,q.target_id)=(:ns,:tenant,:src,:dst) END
                $charge) IS NOT TRUE
        )
    """.trimIndent(), scope.params() + ("ids" to receipts.joinToString(","))).isEmpty())
        throw ResultOutboxUnavailable()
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
    route: InboxAuthorityRead? = null,
    block: suspend DbContext.() -> R,
): R {
    requireStandaloneInbox(boundaryError)
    check(route == null || proof == null)
    val activation = route?.resolveWrite() ?: proof
    val bound = this
    return durableStorageBoundary {
        transaction {
            currentCoroutineContext().ensureActive()
            check(this === bound) { "Inbox requires its exact bound DbContext" }
            val identity = checkNotNull(transactionIdentity()) { "Inbox requires an active database transaction" }
            inInboxTransaction(identity, scope, profile, route = route, activation = activation) {
                if (activation == null) inboxAdmission(scope, profile) else inboxAuthorityAdmission(scope, profile, activation)
                currentCoroutineContext().ensureActive()
                val result = block()
                // A handler or sink may consume cancellation and return normally.
                currentCoroutineContext().ensureActive()
                result
            }
        }
    }
}

// ON CONFLICT and suppressed inserts can leave trigger writes even with no RETURNING row.
internal suspend fun DbContext.insertInboxRow(sql: String, params: Map<String, Any?>,
    beforeDiscard: (suspend () -> Unit)? = null): Row? {
    execute("SAVEPOINT nd_inbox_attempt")
    val row = fetchAll(sql, params).singleOrNull()
    if (row == null) {
        beforeDiscard?.invoke()
        execute("ROLLBACK TO SAVEPOINT nd_inbox_attempt")
    }
    execute("RELEASE SAVEPOINT nd_inbox_attempt")
    return row
}

/** Never acquire a migration gate after the caller has taken business locks. */
internal suspend fun DbContext.joinCommittedInbox(scope: InboxScope, delivery: CommittedDelivery,
    block: suspend DbContext.() -> Unit) {
    val owner = inboxOwner(scope, InboxProfile.COMMITTED)
    if (owner.committed?.delivery !== delivery) owner.reject("Different committed delivery writer")
    val expired = joinedMutation {
        // A caller may handle expiry and commit other work. Undo the entire attempted
        // insert, including trigger writes, not just the receipt row.
        execute("SAVEPOINT nd_inbox_admission")
        try {
            block()
            execute("RELEASE SAVEPOINT nd_inbox_admission")
            null
        } catch (failure: DeliveryExpired) {
            requireDurableCommit()
            execute("ROLLBACK TO SAVEPOINT nd_inbox_admission")
            execute("RELEASE SAVEPOINT nd_inbox_admission")
            failure
        }
    }
    if (expired != null) throw expired
}

/** Bind an enqueue to the exact terminal sink, not merely any active transaction from this database. */
internal suspend fun DbContext.publishInboxTerminal(scope: InboxScope, receipt: AsyncInboxReceipt, sink: AsyncInboxTerminalSink) {
    val boundary = asyncInboxOwner(scope)
    check(boundary.terminal == null) { "Nested Inbox terminal sink" }
    boundary.terminal = receipt
    try {
        sink.enqueue(this, receipt)
        requireCallbackExit()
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
    check(boundary != null && boundary.db === this &&
        boundary.owner != null && boundary.owner === context[Job] && boundary.identity === transactionIdentity()) {
        "Inbox requires its exact owner transaction, scope and coroutine"
    }
    if (boundary.scope != scope || boundary.profile != profile)
        boundary.reject("Inbox requires its exact owner transaction, scope and coroutine")
    return boundary
}

/** Rebind the checked effect to the trace/timeout Job, never the terminal sink. */
internal suspend fun DbContext.localInboxEffect(scope: InboxScope, correlation: CoroutineContext?,
    budgetMillis: Long?, block: suspend DbContext.() -> String): String? {
    val parent = asyncInboxOwner(scope)
    check(parent.terminal == null)
    if (budgetMillis == null) return if (correlation == null) block()
        else inInboxTransaction(parent.identity, scope, InboxProfile.ASYNC, correlation, block = block)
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
    route: InboxAuthorityRead? = null, activation: MigrationActivationReceipt? = null,
    block: suspend DbContext.() -> R): R {
    val boundary = InboxTransaction(this, identity, scope, profile, route)
    val completed = withContext(if (correlation == null) boundary else boundary + correlation) {
        boundary.owner = checkNotNull(currentCoroutineContext()[Job])
        try {
            val result = block()
            check(boundary.verifyResult == null) { "Inbox RESULT verification was skipped" }
            requireCallbackExit()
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
    // A caught JOIN can leave valid staged rows in a rollback-only transaction.
    // Check the owning session before firing deferred triggers or reading exit evidence.
    requireDurableCommit()
    if (route != null || boundary.checks.isNotEmpty()) flushDurableWrites { throw InboxUnavailable() }
    boundary.poolQuota?.let { (pool, limit) -> verifyPoolQuota(pool, limit) }
    for (verify in boundary.checks) {
        currentCoroutineContext().ensureActive()
        verify()
    }
    if (boundary.reservations.isNotEmpty()) verifyInboxReservations(scope, boundary.reservations)
    // Deferred business SQL can invalidate a cutover even while we hold the shared gate.
    if (route != null) inboxAuthorityAdmission(scope, profile, checkNotNull(activation))
    // A later JOIN's reservation checks may outlive an earlier fresh enqueue. Replays do not expire.
    boundary.acceptUntil?.let {
        currentCoroutineContext().ensureActive()
        if (!withinOriginalLease(it.toString())) throw DeliveryExpired()
    }
    currentCoroutineContext().ensureActive()
    return completed
}

private class InboxTransaction(val db: DbContext, val identity: Any, val scope: InboxScope, val profile: InboxProfile,
    val route: InboxAuthorityRead?) :
    AbstractCoroutineContextElement(Key) {
    var owner: Job? = null
    var enlisted: EnlistedAsyncInbox? = null
    var committed: EnlistedCommittedDelivery? = null
    val checks = mutableListOf<suspend () -> Unit>()
    val reservations = mutableSetOf<String>()
    var poolQuota: Pair<String, Int>? = null
    var acceptUntil: Long? = null
    var terminal: AsyncInboxReceipt? = null
    var verifyResult: (suspend () -> Unit)? = null

    // Only an authenticated owner can abort its staged batch. Before the first
    // observation a rejected probe has no durable effects to roll back.
    @OptIn(DbTransactionBridgeApi::class)
    suspend fun reject(message: String): Nothing {
        val failure = IllegalStateException(message)
        if (checks.isNotEmpty()) db.markTransactionRollbackOnly(failure)
        throw failure
    }

    companion object Key : CoroutineContext.Key<InboxTransaction>
}

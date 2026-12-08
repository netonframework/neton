import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import neton.database.api.DbContext
import neton.durable.AsyncInbox
import neton.durable.AsyncInboxRejected
import neton.durable.AsyncInboxState
import neton.durable.AsyncInboxTerminalSink
import neton.durable.CommittedDelivery
import neton.durable.DeliveryIdentity
import neton.durable.InboxMigration
import neton.durable.InboxMove
import neton.durable.InboxProfile
import neton.durable.InboxScope
import neton.durable.InboxUnavailable
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.PostgresResultOutbox
import neton.durable.SenderResultPush

/** Run against two fresh PostgreSQL databases with both Inbox schemas and V018 installed. */
internal suspend fun inboxMigrationHarness(source: DbContext, target: DbContext) {
    val incarnation = "bba77e48-701b-46b4-a039-923a06594785"
    val deadline = 4_000_000_000L
    if (source.fetchAll("SELECT to_regclass('nd_async_result_outbox') IS NOT NULL AS installed").single().boolean("installed")) {
        val scope = InboxScope("fixture-result-freeze", "tenant", "sender", "receiver")
        val queue = PostgresResultOutbox(source, scope)
        val inbox = AsyncInbox(source, scope, AsyncInboxTerminalSink { tx, receipt ->
            queue.enqueue(tx, SenderResultPush("bba77e48-701b-46b4-a039-923a06594786", receipt), deadline)
        })
        val identity = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source, scope.target,
            "message", "invocation", "a".repeat(64))
        inbox.accept(identity, deadline, "original")
        check(inbox.processNext { _, _ -> "result" })
        val move = InboxMove(scope, InboxProfile.ASYNC, "with-return-queue", "source-with-result", 1,
            "target-with-result", 2, incarnation)
        expectInboxFailure<MigrationBatchConflict> {
            InboxMigration(source, move.sourceResource, move.sourceEpoch).freeze(move, "source-token", 120_000)
        }
        check(inbox.lookup(identity, deadline)?.state == AsyncInboxState.SUCCEEDED)
        check(source.fetchAll("SELECT state FROM nd_async_result_outbox").single().string("state") == "PENDING")
        println("RESULT queue migration PASS: unsupported copy refused without freezing the source or losing the intent")
    }
    for (profile in InboxProfile.entries) {
        val scope = InboxScope("fixture-inbox-${profile.name}", "tenant", "sender", "receiver")
        val move = InboxMove(scope, profile, "fixture-inbox", "source-${profile.name}", 1,
            "target-${profile.name}", 2, incarnation)
        val from = InboxMigration(source, move.sourceResource, move.sourceEpoch)
        val to = InboxMigration(target, move.targetResource, move.targetEpoch, incarnation)
        fun id(message: String, invocation: String) = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source,
            scope.target, message, invocation, "a".repeat(64))
        val canonical = id("z-canonical", "invocation")
        val alias = id("a-alias", "invocation")
        val pending = id("b-pending", "pending")
        val failed = id("c-failed", "failed")
        val asyncFrom = AsyncInbox(source, scope)
        val asyncTo = AsyncInbox(target, scope)
        val syncFrom = CommittedDelivery(source)
        val syncTo = CommittedDelivery(target)
        var effects = 0
        if (profile == InboxProfile.ASYNC) {
            asyncFrom.accept(canonical, deadline, "original")
            asyncFrom.accept(alias, deadline, "original")
            check(asyncFrom.processNext { _, payload -> effects++; "$payload-result" })
            asyncFrom.accept(failed, deadline, "reject")
            check(asyncFrom.processNextDeciding(60_000) { _, _ -> throw AsyncInboxRejected("DECLINED") })
            asyncFrom.accept(pending, deadline, "resume")
        } else {
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val effect = async {
                    syncFrom.receive(canonical, deadline) { entered.complete(Unit); release.await(); effects++ }
                }
                entered.await()
                try {
                    expectInboxFailure<InboxUnavailable> { from.freeze(move, "source-token", 120_000) }
                } finally {
                    release.complete(Unit)
                }
                effect.await()
            }
            syncFrom.receive(alias, deadline) { error("alias repeated the effect") }
        }
        val identities = if (profile == InboxProfile.ASYNC) listOf(canonical, alias, failed, pending) else listOf(canonical, alias)
        val asyncReceipts = if (profile == InboxProfile.ASYNC) identities.map { asyncFrom.lookup(it, deadline) } else emptyList()
        val syncReceipts = if (profile == InboxProfile.COMMITTED) identities.map { syncFrom.lookup(it, deadline) } else emptyList()
        val plan = from.freeze(move, "source-token", 120_000)
        check(from.freeze(move, "source-token", 120_000) == plan)
        to.reserve(plan, "target-token", 120_000)
        suspend fun unavailable() {
            if (profile == InboxProfile.ASYNC) {
                expectInboxFailure<InboxUnavailable> { asyncFrom.accept(pending, deadline, "resume") }
                expectInboxFailure<InboxUnavailable> { asyncTo.lookup(pending, deadline) }
                expectInboxFailure<InboxUnavailable> { asyncTo.processNextDeciding(100) { _, _ -> error("standby claimed") } }
            } else {
                expectInboxFailure<InboxUnavailable> { syncFrom.receive(canonical, deadline) { error("source wrote") } }
                expectInboxFailure<InboxUnavailable> { syncTo.lookup(canonical, deadline) }
            }
        }
        unavailable()
        val sourceAuthority = MigrationAuthority(move.migration, plan.cutover.planDigest, "source-token")
        val targetAuthority = sourceAuthority.copy(controllerToken = "target-token")
        expectInboxFailure<MigrationBatchConflict> { to.verify(targetAuthority, plan, 0) }
        var cursor = 0L
        var version = 0L
        while (true) {
            val page = from.exportPage(plan, cursor, 1) ?: break
            val batch = MigrationBatch("page-$cursor", page.digest, version, cursor, cursor + page.rowCount)
            val receipt = to.copy(targetAuthority, plan, batch, page)
            check(to.copy(targetAuthority, plan, batch, page) == receipt)
            cursor = receipt.cursor
            version = receipt.manifestVersion
        }
        check(cursor == identities.size.toLong() && to.verify(targetAuthority, plan, version))
        expectInboxFailure<MigrationBatchConflict> { to.activate(targetAuthority, plan, version, from::retirement) }
        check(from.retire(sourceAuthority, plan, to::reservation) == from.retirement(plan))
        val activation = to.activate(targetAuthority, plan, version, from::retirement)
        check(to.activate(targetAuthority, plan, version, from::retirement) == activation)
        if (profile == InboxProfile.ASYNC) {
            check(identities.map { asyncTo.lookup(it, deadline) } == asyncReceipts)
            check(asyncReceipts.map { it?.state } == listOf(AsyncInboxState.SUCCEEDED, AsyncInboxState.SUCCEEDED,
                AsyncInboxState.FAILED, AsyncInboxState.RECEIVED))
            check(asyncTo.processNext { resumed, payload -> check(resumed == pending && payload == "resume"); "done" })
            check(!asyncTo.processNext { _, _ -> error("terminal row became claimable") })
            expectInboxFailure<InboxUnavailable> { asyncFrom.lookup(alias, deadline) }
        } else {
            check(identities.map { syncTo.lookup(it, deadline) } == syncReceipts)
            check(syncTo.receive(alias, deadline) { error("migrated alias repeated effect") } == syncReceipts[1])
            expectInboxFailure<InboxUnavailable> { syncFrom.lookup(alias, deadline) }
        }
        check(effects == 1)
    }
}

private suspend inline fun <reified T : Throwable> expectInboxFailure(crossinline block: suspend () -> Unit) {
    try {
        block()
    } catch (failure: Throwable) {
        if (failure is T) return
        throw failure
    }
    error("Expected ${T::class.simpleName}")
}

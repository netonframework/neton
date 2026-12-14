package neton.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@OptIn(InternalNetonApi::class)
class InboxTransactionPostgresTest {
    @Test
    fun committedReceiptAndJoinedRollback() = postgres { db, observer, deadline ->
        val inbox = CommittedDelivery(db)
        val read = CommittedDelivery(observer)
        val id = identity("committed")
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        db.transaction {
            assertFailsWith<IllegalStateException> { inbox.applyInTransaction(id, deadline) { fail("unprepared") } }
        }
        val before = observer.applies()
        var escaped: CoroutineContext? = null
        assertFailsWith<IllegalStateException> { inbox.applyInTransaction(id, deadline) { fail("not enlisted") } }
        observer.transaction {
            assertFailsWith<IllegalStateException> { inbox.applyInTransaction(id, deadline) { fail("foreign context") } }
            assertFailsWith<IllegalStateException> { inbox.receive(id, deadline) { fail("foreign context") } }
        }
        coroutineScope {
            val joined = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val outer = async {
                assertFailsWith<Rollback> {
                    db.transaction(inbox, scope) {
                        assertFailsWith<IllegalStateException> { inbox.receive(id, deadline) { fail("nested ACK") } }
                        transaction {
                            val owner = currentCoroutineContext()[Job]
                            inbox.applyInTransaction(id, deadline) {
                                assertSame(db, this)
                                assertSame(owner, currentCoroutineContext()[Job])
                                execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                            }
                        }
                        assertFailsWith<IllegalStateException> { inbox.lookup(id, deadline) }
                        joined.complete(Unit)
                        release.await()
                        throw Rollback()
                    }
                }
            }
            try {
                withTimeout(5_000) { joined.await() }
                assertNull(read.lookup(id, deadline))
                assertEquals(before, observer.applies())
            } finally {
                release.complete(Unit)
            }
            outer.await()
        }
        assertNull(read.lookup(id, deadline))
        assertEquals(before, observer.applies())
        val receipt = inbox.receive(id, deadline) {
            assertSame(db, this)
            escaped = currentCoroutineContext().minusKey(Job)
            coroutineScope {
                async {
                    assertFailsWith<IllegalStateException> {
                        inbox.applyInTransaction(identity("child"), deadline) { fail("child JOIN") }
                    }
                }.await()
            }
            execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
        }
        assertNull(read.lookup(identity("child"), deadline))
        withContext(checkNotNull(escaped)) {
            assertFailsWith<IllegalStateException> { inbox.receive(id, deadline) { fail("escaped session") } }
        }
        assertEquals(receipt, read.lookup(id, deadline))
        assertEquals(receipt, inbox.receive(id, deadline) { error("replayed effect") })
        assertEquals(before + 1, observer.applies())
        println("NETON_INBOX_POSTGRES_COMMITTED_EXECUTED")
        preparedCommitted(db, observer, deadline)
    }

    private suspend fun preparedCommitted(db: DbContext, observer: DbContext, deadline: Long) {
        val delivery = CommittedDelivery(db)
        val read = CommittedDelivery(observer)
        val id = identity("original").copy(namespace = "prepared-sync")
        val alias = id.copy(messageId = "alias")
        val deferred = id.copy(messageId = "defer-sync")
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        val before = observer.applies()
        val credit: suspend DbContext.() -> Unit = { execute("UPDATE ledger SET applies=applies+1 WHERE id=1") }
        db.transaction {
            assertFailsWith<IllegalStateException> { transaction(delivery, scope) { fail("late preparation") } }
        }
        assertFailsWith<IllegalStateException> { observer.transaction(delivery, scope) { fail("foreign db") } }
        var escaped: EnlistedCommittedDelivery? = null
        assertFailsWith<Rollback> {
            db.transaction(delivery, scope) { staged ->
                escaped = staged
                val owner = currentCoroutineContext()[Job]
                transaction(delivery, scope) { nested ->
                    assertSame(staged, nested)
                    assertSame(owner, currentCoroutineContext()[Job])
                    nested.apply(id, deadline, credit)
                }
                assertFailsWith<IllegalStateException> { delivery.receive(id, deadline, credit) }
                assertFailsWith<IllegalStateException> { delivery.lookup(id, deadline) }
                assertFailsWith<IllegalStateException> { transaction(CommittedDelivery(db), scope) { fail("writer") } }
                assertFailsWith<IllegalStateException> { transaction(delivery, scope.copy(target = "other")) { fail("scope") } }
                assertFailsWith<IllegalStateException> { transaction(AsyncInbox(db, scope)) { fail("profile") } }
                assertFailsWith<IllegalStateException> { staged.apply(id.copy(target = "other"), deadline, credit) }
                coroutineScope {
                    async { assertFailsWith<IllegalStateException> { staged.apply(alias, deadline, credit) } }.await()
                }
                throw Rollback()
            }
        }
        assertNull(read.lookup(id, deadline))
        assertEquals(before, observer.applies())
        val stale = checkNotNull(escaped)
        assertFailsWith<IllegalStateException> { stale.apply(id, deadline, credit) }
        suspend fun rejectedJoin(reject: suspend DbContext.(EnlistedCommittedDelivery) -> Unit) {
            var caught: IllegalStateException? = null
            val failure = assertFailsWith<IllegalStateException> {
                db.transaction(delivery, scope) { staged ->
                    staged.apply(id, deadline, credit)
                    assertEquals(before + 1, applies())
                    caught = assertFailsWith<IllegalStateException> { reject(staged) }
                    // Return normally. The existing deferred probe must never flush.
                    assertEquals(1L, execute("INSERT INTO inbox_exit_probe VALUES ('sync-join')"))
                }
            }
            assertSame(checkNotNull(caught), failure)
            assertNull(read.lookup(id, deadline))
            assertNull(read.lookup(alias, deadline))
            assertEquals(before, observer.applies())
        }
        rejectedJoin { transaction(CommittedDelivery(db), scope) { fail("foreign committed writer") } }
        rejectedJoin { transaction(delivery, scope.copy(target = "other")) { fail("foreign committed scope") } }
        rejectedJoin { CommittedDelivery(db).applyInTransaction(alias, deadline) { fail("foreign direct writer") } }
        rejectedJoin { it.apply(alias.copy(target = "other"), deadline) { fail("foreign capability scope") } }
        rejectedJoin { stale.apply(alias, deadline) { fail("expired committed capability") } }
        assertFailsWith<Rollback> {
            db.transaction(delivery, scope) {
                assertFailsWith<Rollback> {
                    transaction(delivery, scope) { nested ->
                        nested.apply(id, deadline, credit)
                        throw Rollback()
                    }
                }
                credit()
            }
        }
        assertFailsWith<DeliveryConflict> {
            db.transaction(delivery, scope) { staged ->
                staged.apply(id, deadline, credit)
                assertFailsWith<DeliveryConflict> {
                    staged.apply(id.copy(requestDigest = "b".repeat(64)), deadline, credit)
                }
            }
        }
        assertNull(read.lookup(id, deadline))
        assertEquals(before, observer.applies())
        assertFailsWith<InboxUnavailable> { delivery.receive(deferred, deadline, credit) }
        assertFailsWith<InboxUnavailable> {
            db.transaction(delivery, scope) { staged ->
                staged.apply(id, deadline, credit)
                transaction(delivery, scope) {
                    delivery.applyInTransaction(deferred, deadline) { fail("alias replayed") }
                }
                credit()
            }
        }
        assertNull(read.lookup(deferred, deadline))
        assertNull(read.lookup(id, deadline))
        assertEquals(before, observer.applies())
        assertFailsWith<InboxUnavailable> {
            db.transaction(delivery, scope) {
                transaction(delivery, scope) { nested -> nested.apply(id, deadline, credit) }
                assertEquals(1L, execute("DELETE FROM nd_dc03_inbox WHERE $inboxWhere AND message_id=:msg",
                    scope.params() + ("msg" to id.messageId)))
            }
        }
        assertNull(read.lookup(id, deadline))
        assertEquals(before, observer.applies())
        db.transaction(delivery, scope) { staged ->
            assertFailsWith<IllegalStateException> { stale.apply(id, deadline, credit) }
            staged.apply(id, deadline, credit)
            staged.apply(alias, deadline) { fail("alias replayed") }
        }
        val original = checkNotNull(read.lookup(id, deadline))
        val replay = checkNotNull(read.lookup(alias, deadline))
        assertTrue(original.receiptId != replay.receiptId)
        assertFailsWith<InboxUnavailable> {
            db.transaction(delivery, scope) { staged ->
                staged.apply(alias, deadline) { fail("duplicate replayed") }
                credit()
                assertEquals(1L, execute("UPDATE nd_dc03_inbox SET receipt_id=gen_random_uuid() " +
                    "WHERE $inboxWhere AND message_id=:msg", scope.params() + ("msg" to id.messageId)))
            }
        }
        assertEquals(original, read.lookup(id, deadline))
        assertEquals(replay, read.lookup(alias, deadline))
        assertEquals(before + 1, observer.applies())
        println("NETON_INBOX_POSTGRES_PREPARED_COMMITTED_EXECUTED")
    }

    @Test
    fun asyncAcceptanceAndTerminalCommit() = postgres { db, observer, deadline ->
        val id = identity("async")
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        val read = AsyncInbox(observer, scope)
        val resultQueue = PostgresResultOutbox(db, scope)
        val operation = "bba77e48-701b-46b4-a039-923a06594786"
        val inSink = CompletableDeferred<Unit>()
        val releaseSink = CompletableDeferred<Unit>()
        val inbox = AsyncInbox(db, scope) { owner, receipt ->
            assertSame(db, owner)
            assertEquals(AsyncInboxState.SUCCEEDED, receipt.state)
            val push = SenderResultPush(operation, receipt)
            assertFailsWith<IllegalStateException> {
                resultQueue.enqueue(owner, push.copy(receipt = receipt.copy(result = "forged")), deadline)
            }
            coroutineScope {
                async { assertFailsWith<IllegalStateException> { resultQueue.enqueue(owner, push, deadline) } }.await()
            }
            resultQueue.enqueue(owner, push, deadline)
            owner.execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
            inSink.complete(Unit)
            releaseSink.await()
        }
        db.transaction {
            assertFailsWith<IllegalStateException> { inbox.accept(id, deadline, "payload") }
            assertFailsWith<IllegalStateException> { inbox.lookup(id, deadline) }
            assertFailsWith<IllegalStateException> { inbox.processNext { _, _ -> "unexpected" } }
            assertFailsWith<IllegalStateException> { inbox.processNextDeciding(5_000) { _, _ -> "unexpected" } }
        }
        observer.transaction {
            assertFailsWith<IllegalStateException> { inbox.accept(id, deadline, "payload") }
        }
        assertNull(read.lookup(id, deadline))
        val accepted = inbox.accept(id, deadline, "payload")
        assertEquals(AsyncInboxState.RECEIVED, accepted.state)
        val forged = SenderResultPush(operation, accepted.copy(state = AsyncInboxState.SUCCEEDED, result = "forged"))
        assertFailsWith<IllegalStateException> { resultQueue.enqueue(db, forged, deadline) }
        db.transaction { assertFailsWith<IllegalStateException> { resultQueue.enqueue(db, forged, deadline) } }
        assertEquals(accepted, read.lookup(id, deadline))
        val before = observer.applies()
        val balance = observer.balance()
        val caught = AsyncInbox(db, scope) { owner, receipt ->
            val push = SenderResultPush(operation, receipt)
            assertFailsWith<IllegalArgumentException> { resultQueue.enqueue(owner, push, 0) }
            resultQueue.enqueue(owner, push, deadline)
            owner.execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
        }
        assertFailsWith<IllegalArgumentException> {
            caught.processNext { _, _ ->
                execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                "result"
            }
        }
        assertEquals(accepted, read.lookup(id, deadline))
        assertNull(resultQueue.status(accepted.receiptId))
        assertEquals(before, observer.applies())
        assertEquals(balance, observer.balance())
        coroutineScope {
            val started = CompletableDeferred<Unit>()
            val cancelled = async {
                inbox.processNext { _, _ ->
                    assertSame(db, this)
                    execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            try {
                withTimeout(5_000) { started.await() }
                assertEquals(accepted, read.lookup(id, deadline))
                assertEquals(before, observer.applies())
            } finally {
                cancelled.cancelAndJoin()
            }
        }
        assertEquals(accepted, read.lookup(id, deadline))
        assertEquals(before, observer.applies())
        coroutineScope {
            val staged = CompletableDeferred<Unit>()
            val interrupted = AsyncInbox(db, scope) { owner, receipt ->
                resultQueue.enqueue(owner, SenderResultPush(operation, receipt), deadline)
                owner.execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
                staged.complete(Unit)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    // A sink that returns normally after shutdown cannot authorize commit.
                }
            }
            val worker = async {
                interrupted.processNext { _, _ ->
                    execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                    "result"
                }
            }
            try {
                withTimeout(5_000) { staged.await() }
                assertEquals(accepted, read.lookup(id, deadline))
            } finally {
                withTimeout(5_000) { worker.cancelAndJoin() }
            }
        }
        assertNull(resultQueue.status(accepted.receiptId))
        assertEquals(accepted, read.lookup(id, deadline))
        assertEquals(before, observer.applies())
        assertEquals(balance, observer.balance())
        coroutineScope {
            val processed = async {
                inbox.processNext { identity, payload ->
                    assertEquals(id, identity)
                    assertEquals("payload", payload)
                    execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                    "result"
                }
            }
            try {
                withTimeout(5_000) { inSink.await() }
                assertFalse(processed.isCompleted)
                assertEquals(accepted, read.lookup(id, deadline))
                assertEquals(before, observer.applies())
                assertEquals(balance, observer.balance())
            } finally {
                releaseSink.complete(Unit)
            }
            assertTrue(processed.await())
        }
        assertEquals(accepted.copy(state = AsyncInboxState.SUCCEEDED, result = "result"), read.lookup(id, deadline))
        assertEquals(ResultDeliveryState.PENDING, resultQueue.status(accepted.receiptId)?.state)
        assertEquals(before + 1, observer.applies())
        assertEquals(balance + 1, observer.balance())

        val rejected = identity("rejected")
        val deciding = AsyncInbox(db, scope) { owner, receipt ->
            assertSame(db, owner)
            assertEquals(AsyncInboxState.FAILED, receipt.state)
            assertEquals(before + 1, owner.applies())
        }
        val pending = deciding.accept(rejected, deadline, "payload")
        assertTrue(deciding.processNextDeciding(30_000) { _, _ ->
            execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
            throw AsyncInboxRejected("DECLINED")
        })
        assertEquals(pending.copy(state = AsyncInboxState.FAILED, rejection = "DECLINED"), read.lookup(rejected, deadline))
        assertEquals(before + 1, observer.applies())
        println("NETON_INBOX_POSTGRES_ASYNC_EXECUTED")
        preparedAcceptanceAndRecovery(db, observer, deadline)
    }

    private suspend fun preparedAcceptanceAndRecovery(db: DbContext, observer: DbContext, deadline: Long) {
        val id = identity("prepared").copy(namespace = "prepared-boundary")
        val alias = id.copy(messageId = "prepared-alias")
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        val inbox = AsyncInbox(db, scope)
        val replacement = AsyncInbox(observer, scope)
        val before = observer.applies()
        val balance = observer.balance()
        assertFailsWith<InboxUnavailable> { inbox.accept(id, deadline, "defer-accept") }
        assertNull(replacement.lookup(id, deadline))
        assertFailsWith<InboxUnavailable> {
            db.transaction(inbox) { staged ->
                staged.enqueue(id, deadline, "defer-accept")
                assertEquals("defer-accept", fetchAll("SELECT payload FROM nd_async_inbox WHERE $inboxWhere",
                    scope.params()).single().string("payload"))
                execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
            }
        }
        assertNull(replacement.lookup(id, deadline))
        assertEquals(balance, observer.balance())
        db.transaction {
            assertFailsWith<IllegalStateException> { db.transaction(inbox) { fail("late enlistment") } }
        }
        assertFailsWith<IllegalStateException> { observer.transaction(inbox) { fail("foreign db") } }
        var escaped: EnlistedAsyncInbox? = null
        assertFailsWith<Rollback> {
            db.transaction(inbox) { staged ->
                escaped = staged
                val owner = currentCoroutineContext()[Job]
                execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
                transaction(inbox) { nested ->
                    assertSame(staged, nested)
                    assertSame(owner, currentCoroutineContext()[Job])
                    nested.enqueue(id, deadline, "payload")
                }
                assertFailsWith<IllegalStateException> { inbox.accept(id, deadline, "payload") }
                assertFailsWith<IllegalStateException> { inbox.lookup(id, deadline) }
                assertFailsWith<IllegalStateException> { transaction(AsyncInbox(db, scope)) { fail("changed writer") } }
                assertFailsWith<IllegalStateException> {
                    CommittedDelivery(db).applyInTransaction(id, deadline) { fail("profile upgrade") }
                }
                coroutineScope {
                    async { assertFailsWith<IllegalStateException> { staged.enqueue(alias, deadline, "payload") } }.await()
                }
                throw Rollback()
            }
        }
        assertNull(replacement.lookup(id, deadline))
        assertEquals(balance, observer.balance())
        assertFailsWith<IllegalStateException> { checkNotNull(escaped).enqueue(id, deadline, "payload") }
        val stale = checkNotNull(escaped)
        suspend fun rejectedJoin(reject: suspend DbContext.() -> Unit) {
            var caught: IllegalStateException? = null
            val failure = assertFailsWith<IllegalStateException> {
                db.transaction(inbox) { staged ->
                    assertEquals(1L, execute("UPDATE ledger SET balance=balance+1 WHERE id=1"))
                    staged.enqueue(id, deadline, "payload")
                    assertEquals("payload", fetchAll("SELECT payload FROM nd_async_inbox WHERE $inboxWhere",
                        scope.params()).single().string("payload"))
                    caught = assertFailsWith<IllegalStateException> { reject() }
                    assertEquals(1L, execute("INSERT INTO inbox_exit_probe VALUES ('async-join')"))
                }
            }
            assertSame(checkNotNull(caught), failure)
            assertNull(replacement.lookup(id, deadline))
            assertNull(replacement.lookup(alias, deadline))
            assertEquals(balance, observer.balance())
        }
        rejectedJoin { transaction(AsyncInbox(db, scope)) { fail("foreign async writer") } }
        rejectedJoin { transaction(AsyncInbox(db, scope.copy(target = "other"))) { fail("foreign async scope") } }
        rejectedJoin { stale.enqueue(alias, deadline, "payload") }
        assertFailsWith<DeliveryConflict> {
            db.transaction(inbox) { staged ->
                staged.enqueue(id, deadline, "payload")
                assertFailsWith<DeliveryConflict> { staged.enqueue(id, deadline, "changed") }
            }
        }
        assertNull(replacement.lookup(id, deadline))
        assertFailsWith<InboxUnavailable> {
            db.transaction(inbox) { staged ->
                staged.enqueue(id, deadline, "payload")
                staged.enqueue(alias, deadline, "payload")
                execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
                assertEquals(1L, execute("DELETE FROM nd_async_inbox WHERE $inboxWhere AND message_id=:msg",
                    scope.params() + ("msg" to alias.messageId)))
            }
        }
        assertNull(replacement.lookup(id, deadline))
        assertEquals(balance, observer.balance())
        coroutineScope {
            val ready = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val writer = async {
                db.transaction(inbox) { staged ->
                    assertFailsWith<IllegalStateException> { checkNotNull(escaped).enqueue(id, deadline, "payload") }
                    execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
                    staged.enqueue(id, deadline, "payload")
                    staged.enqueue(alias, deadline, "payload")
                    ready.complete(Unit)
                    release.await()
                }
            }
            try {
                withTimeout(5_000) { ready.await() }
                assertNull(replacement.lookup(id, deadline))
                assertNull(replacement.lookup(alias, deadline))
                assertEquals(balance, observer.balance())
            } finally {
                release.complete(Unit)
            }
            writer.await()
        }
        val pending = checkNotNull(replacement.lookup(id, deadline))
        assertEquals(AsyncInboxState.RECEIVED, pending.state)
        assertEquals(balance + 1, observer.balance())
        val lostClaim = assertFailsWith<IllegalStateException> {
            inbox.processNextDeciding(30_000) { _, _ -> fail("corrupt claim reached effect") }
        }
        assertEquals("Inbox claim changed", lostClaim.message)
        assertEquals("payload", observer.fetchAll("""
            SELECT payload FROM nd_async_inbox WHERE $inboxWhere AND canonical_message_id IS NULL
                AND owner_token IS NULL AND owner_until IS NULL
        """.trimIndent(), scope.params()).single().string("payload"))
        val lostTerminal = assertFailsWith<IllegalStateException> {
            inbox.processNext { _, _ ->
                execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                "defer-terminal"
            }
        }
        assertEquals("Inbox terminal decision changed", lostTerminal.message)
        assertEquals(pending, replacement.lookup(id, deadline))
        assertEquals(before, observer.applies())
        val queue = PostgresResultOutbox(db, scope)
        val operation = "28faa874-a935-4e37-90a5-6858c4b44a86"
        val publishing = AsyncInbox(db, scope) { owner, receipt ->
            queue.enqueue(owner, SenderResultPush(operation, receipt), deadline)
        }
        assertFailsWith<ResultOutboxUnavailable> {
            publishing.processNext { _, _ ->
                execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                "defer-result"
            }
        }
        assertNull(queue.status(pending.receiptId))
        assertEquals(pending, replacement.lookup(id, deadline))
        assertEquals(before, observer.applies())
        val recoveredQueue = PostgresResultOutbox(observer, scope)
        val recovered = AsyncInbox(observer, scope) { owner, receipt ->
            recoveredQueue.enqueue(owner, SenderResultPush(operation, receipt), deadline)
        }
        assertTrue(recovered.processNext { original, payload ->
            assertEquals(id, original)
            assertEquals("payload", payload)
            execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
            "ok"
        })
        assertFalse(inbox.processNext { _, _ -> fail("duplicate effect") })
        assertEquals(pending.copy(state = AsyncInboxState.SUCCEEDED, result = "ok"), inbox.lookup(id, deadline))
        assertEquals("ok", inbox.lookup(alias, deadline)?.result)
        assertEquals(ResultDeliveryState.PENDING, queue.status(pending.receiptId)?.state)
        assertEquals(before + 1, observer.applies())
        println("NETON_INBOX_POSTGRES_PREPARED_RECOVERY_EXECUTED")
    }

    @Test
    fun replacementWorkerCannotDiscardReservation() = postgres { db, observer, deadline ->
        val id = identity("reserved").copy(namespace = "reserved-boundary")
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        val queue = PostgresResultOutbox(db, scope)
        val sink = queue.pooledTerminalSink("bba77e48-701b-46b4-a039-923a06594786", deadline, "single")
        val inbox = AsyncInbox(db, scope, sink)
        val read = AsyncInbox(observer, scope)
        val pending = inbox.accept(id, deadline, "payload")
        val before = observer.applies()
        // Simulate a missing V045 fence without weakening normal fixture coverage.
        observer.execute("ALTER TABLE nd_async_inbox DISABLE TRIGGER nd_async_inbox_result_terminal_fence")
        try {
            assertFailsWith<ResultOutboxUnavailable> {
                AsyncInbox(db, scope).processNext { _, _ ->
                    execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
                    "lost"
                }
            }
        } finally {
            observer.execute("ALTER TABLE nd_async_inbox ENABLE TRIGGER nd_async_inbox_result_terminal_fence")
        }
        assertEquals(before, observer.applies())
        assertEquals(pending, read.lookup(id, deadline))
        assertNull(queue.status(pending.receiptId))
        val next = id.copy(messageId = "next", invocationId = "next")
        assertFailsWith<ResultOutboxUnavailable> { inbox.accept(next, deadline, "payload") }
        assertNull(read.lookup(next, deadline))
        assertEquals(pending, inbox.accept(id, deadline, "payload"))
        assertTrue(inbox.processNext { _, _ ->
            execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
            "ok"
        })
        assertEquals(before + 1, observer.applies())
        assertEquals(ResultDeliveryState.PENDING, queue.status(pending.receiptId)?.state)
        assertEquals(pending.receiptId, observer.fetchAll(
            "SELECT receipt_id::text AS rid FROM nd_async_result_pool_charge WHERE pool_id='single'"
        ).single().string("rid"))
        println("NETON_INBOX_POSTGRES_RESERVATION_EXECUTED")
    }

    @Test
    fun decisionLeaseIncludesExitVerification() = postgres { db, observer, deadline ->
        val id = identity("verify-wait").copy(namespace = "lease-boundary")
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        val before = observer.applies()
        var verified = false
        val inbox = AsyncInbox(db, scope) { owner, receipt ->
            owner.verifyResultAtInboxExit(scope, receipt) {
                // Delay only the final verification, not the effect or terminal UPDATE.
                owner.fetchAll("SELECT 1 AS waited FROM pg_sleep(1.1)")
                verified = true
            }
        }
        val pending = inbox.accept(id, deadline, "payload")
        assertFalse(inbox.processNextDeciding(1_000) { _, _ ->
            execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
            "late"
        })
        assertTrue(verified)
        assertEquals(before, observer.applies())
        assertEquals(pending, AsyncInbox(observer, scope).lookup(id, deadline))
        assertTrue(AsyncInbox(db, scope).processNextDeciding(10_000) { _, _ ->
            execute("UPDATE ledger SET applies=applies+1 WHERE id=1")
            "retried"
        })
        assertEquals(before + 1, observer.applies())
        println("NETON_INBOX_POSTGRES_EXIT_LEASE_EXECUTED")
    }

    private fun postgres(block: suspend (DbContext, DbContext, Long) -> Unit) = runBlocking {
        val uri = getEnv("NETON_INBOX_TEST_URI") ?: return@runBlocking
        require(Regex("postgresql://[^:@/]+:[^@/]+@127\\.0\\.0\\.1:[0-9]+/dc03_receiver_[a-f0-9]{32}").matches(uri))
        val config = DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
        SqlxDatabase.withIsolatedContext(config) { db ->
            SqlxDatabase.withIsolatedContext(config) { observer ->
                val deadline = observer.fetchAll("SELECT extract(epoch FROM now())::bigint+3600 AS deadline").single().long("deadline")
                block(db, observer, deadline)
            }
        }
    }

    private fun identity(message: String) = DeliveryIdentity(1, "inbox-boundary", "local", "sender", "receiver",
        message, message, "a".repeat(64))

    private suspend fun DbContext.applies() = fetchAll("SELECT applies FROM ledger WHERE id=1").single().long("applies")
    private suspend fun DbContext.balance() = fetchAll("SELECT balance FROM ledger WHERE id=1").single().long("balance")
    private class Rollback : Exception()
}

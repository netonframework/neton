package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class AsyncInboxReservationPostgresTest {
    private fun fixture(): DatabaseConfig? {
        val uri = getEnv("NETON_INBOX_TEST_URI") ?: return null
        require(Regex("postgresql://[^:@/]+:[^@/]+@127\\.0\\.0\\.1:[0-9]+/dc03_receiver_[a-f0-9]{32}").matches(uri))
        return DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
    }

    @Test
    fun timeoutThenShutdownAfterResultInsert() = runBlocking {
        val config = fixture() ?: return@runBlocking
        SqlxDatabase.withIsolatedContext(config) { db ->
            SqlxDatabase.withIsolatedContext(config) { observer ->
                val scope = InboxScope("bridge-stop", "local", "sender", "receiver")
                val id = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source, scope.target,
                    "original", "credit", "b".repeat(64))
                val alias = id.copy(messageId = "alias")
                val deadline = db.fetchAll("SELECT extract(epoch FROM now())::bigint+3600 AS deadline").single().long("deadline")
                val operation = "28faa874-a935-4e37-90a5-6858c4b44a86"
                val sink = PostgresResultOutbox(db, scope).pooledTerminalSink(operation, deadline, "stop")
                val inbox = AsyncInbox(db, scope, sink)
                db.transaction(inbox) { outer ->
                    outer.enqueue(id, deadline, "credit")
                    transaction(inbox) { it.enqueue(alias, deadline, "credit") }
                }
                val read = AsyncInbox(observer, scope)
                val pending = checkNotNull(read.lookup(id, deadline))
                val aliasPending = checkNotNull(read.lookup(alias, deadline))
                assertNotEquals(pending.receiptId, aliasPending.receiptId)
                val observedQueue = PostgresResultOutbox(observer, scope)
                suspend fun balance() = observer.fetchAll("SELECT balance FROM ledger WHERE id=1").single().long("balance")
                val before = balance()
                suspend fun rolledBack(): String {
                    assertEquals(before, balance())
                    assertEquals(pending, read.lookup(id, deadline))
                    assertEquals(aliasPending, read.lookup(alias, deadline))
                    assertNull(observedQueue.status(pending.receiptId))
                    assertEquals(pending.receiptId, observer.fetchAll("""
                        SELECT receipt_id::text AS rid FROM nd_async_result_pool_charge WHERE pool_id='stop'
                    """.trimIndent()).single().string("rid"))
                    return observer.fetchAll("""
                        SELECT owner_token::text AS token FROM nd_async_inbox
                        WHERE namespace='bridge-stop' AND owner_until>clock_timestamp() FOR UPDATE NOWAIT
                    """.trimIndent()).single().string("token")
                }
                suspend fun expire(token: String) {
                    assertEquals(1L, observer.execute("""
                        UPDATE nd_async_inbox SET owner_until=clock_timestamp()-interval '1 second'
                        WHERE namespace='bridge-stop' AND owner_token=CAST(:token AS uuid)
                    """.trimIndent(), mapOf("token" to token)))
                }
                val failed = CompletableDeferred<Unit>()
                val inserted = CompletableDeferred<Unit>()
                var attempts = 0
                var failures = 0
                val workerInbox = AsyncInbox(db, scope) { owner, receipt ->
                    sink.enqueue(owner, receipt)
                    assertEquals(pending.receiptId, owner.fetchAll("""
                        SELECT receipt_id::text AS rid FROM nd_async_result_outbox WHERE namespace='bridge-stop'
                    """.trimIndent()).single().string("rid"))
                    if (++attempts == 1) withTimeout(50) { awaitCancellation() }
                    inserted.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (_: CancellationException) {
                        // A returning sink must not turn worker shutdown into a commit.
                    }
                }
                coroutineScope {
                    val worker = launch {
                        workerInbox.runWorker(rejectionLeaseMillis = 30_000, onWorkerFailure = {
                            failures++
                            failed.complete(Unit)
                        }) { key, _ ->
                            assertEquals(id, key)
                            execute("UPDATE ledger SET balance=balance+7 WHERE id=1")
                            "credited"
                        }
                    }
                    val first = try {
                        withTimeout(5_000) { failed.await() }
                        assertTrue(worker.isActive)
                        val token = rolledBack()
                        expire(token)
                        withTimeout(5_000) { inserted.await() }
                        assertEquals(before, balance())
                        assertNull(observedQueue.status(pending.receiptId))
                        token
                    } finally {
                        worker.cancelAndJoin()
                    }
                    assertTrue(worker.isCancelled)
                    assertEquals(2, attempts)
                    assertEquals(1, failures)
                    val second = rolledBack()
                    assertNotEquals(first, second)
                    expire(second)
                }
                val successor = AsyncInbox(observer, scope, observedQueue.pooledTerminalSink(
                    "18faa874-a935-4e37-90a5-6858c4b44a86", deadline + 1, "stop"))
                assertTrue(successor.processNextDeciding(30_000) { key, _ ->
                    assertEquals(id, key)
                    execute("UPDATE ledger SET balance=balance+7 WHERE id=1")
                    "credited"
                })
                assertEquals(before + 7, balance())
                assertEquals(pending.copy(state = AsyncInboxState.SUCCEEDED, result = "credited"), inbox.accept(id, deadline, "credit"))
                assertEquals(aliasPending.copy(state = AsyncInboxState.SUCCEEDED, result = "credited"), read.lookup(alias, deadline))
                val saved = observer.fetchAll("""
                    SELECT q.receipt_id::text AS rid,q.wire::jsonb->>'operationId' AS operation,q.send_until
                    FROM nd_async_result_outbox q JOIN nd_async_result_pool_charge c USING (receipt_id)
                    WHERE c.pool_id='stop' AND q.state='PENDING' AND q.attempts=0
                """.trimIndent()).single()
                assertEquals(pending.receiptId, saved.string("rid"))
                assertEquals(operation, saved.string("operation"))
                assertEquals(deadline, saved.long("send_until"))
                println("NETON_INBOX_RESULT_STOP_RECOVERY_EXECUTED")
            }
        }
    }

    @Test
    fun reservationSurvivesJoinedWrites() = runBlocking {
        val config = fixture() ?: return@runBlocking
        SqlxDatabase.withIsolatedContext(config) { db ->
            SqlxDatabase.withIsolatedContext(config) { observer ->
                val scope = InboxScope("bridge-reserve", "local", "sender", "receiver")
                val id = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source, scope.target,
                    "original", "invocation", "a".repeat(64))
                val alias = id.copy(messageId = "alias")
                val deadline = db.fetchAll("SELECT extract(epoch FROM now())::bigint+3600 AS deadline").single().long("deadline")
                val queue = PostgresResultOutbox(db, scope)
                val sink = queue.pooledTerminalSink("28faa874-a935-4e37-90a5-6858c4b44a86", deadline, "bridge")
                val inbox = AsyncInbox(db, scope, sink)
                val read = AsyncInbox(observer, scope)
                suspend fun balance() = observer.fetchAll("SELECT balance FROM ledger WHERE id=1").single().long("balance")
                suspend fun charges() = observer.fetchAll(
                    "SELECT count(*) AS n FROM nd_async_result_pool_charge WHERE pool_id='bridge'").single().long("n")
                val initial = balance()
                suspend fun stage(mode: String) = db.transaction(inbox) { outer ->
                    transaction(inbox) { nested ->
                        assertSame(outer, nested)
                        nested.enqueue(id, deadline, "payload")
                        nested.enqueue(alias, deadline, "payload")
                    }
                    execute("UPDATE ledger SET balance=balance+1 WHERE id=1")
                    fetchAll("SELECT set_config('fixture.reservation',:mode,true)", mapOf("mode" to mode))
                    assertEquals(1L, fetchAll("SELECT count(*) AS n FROM nd_async_result_pool_charge WHERE pool_id='bridge'")
                        .single().long("n"))
                }
                for ((index, fault) in listOf("premature", "overflow").withIndex()) {
                    assertFailsWith<ResultOutboxUnavailable> { stage(fault) }
                    assertEquals(index + 1L, observer.fetchAll(
                        "SELECT last_value FROM bridge_witness WHERE is_called").single().long("last_value"))
                    assertNull(read.lookup(id, deadline))
                    assertNull(read.lookup(alias, deadline))
                    assertEquals(initial, balance())
                    assertEquals(0L, charges())
                    assertEquals(ResultDeliverySummary(0, 0, 0, 0), queue.summary())
                }
                stage("exact")
                val pending = checkNotNull(read.lookup(id, deadline))
                assertEquals(AsyncInboxState.RECEIVED, pending.state)
                assertEquals(initial + 1, balance())
                assertEquals(256L, charges())
                assertEquals(256L, queue.summary().awaitingResult)
                val aliasPending = checkNotNull(read.lookup(alias, deadline))
                val freshAlias = id.copy(messageId = "fresh-alias")
                suspend fun replayFault(key: DeliveryIdentity, mode: String) {
                    db.transaction(inbox) { outer ->
                        transaction(inbox) { joined ->
                            assertSame(outer, joined)
                            joined.enqueue(key, deadline, "payload")
                        }
                        execute("UPDATE ledger SET balance=balance+100 WHERE id=1")
                        execute("INSERT INTO bridge_replay_fault(mode) VALUES (:mode)", mapOf("mode" to mode))
                    }
                }
                for ((index, mode) in listOf("overflow", "released", "trace").withIndex()) {
                    when (mode) {
                        "overflow" -> assertFailsWith<ResultOutboxUnavailable> { replayFault(id, mode) }
                        "released" -> assertFailsWith<ResultOutboxUnavailable> { replayFault(freshAlias, mode) }
                        else -> assertFailsWith<InboxUnavailable> { replayFault(alias, mode) }
                    }
                    assertEquals(index + 1L, observer.fetchAll(
                        "SELECT last_value FROM bridge_replay_witness WHERE is_called").single().long("last_value"))
                    assertEquals(initial + 1, balance())
                    assertEquals(pending, read.lookup(id, deadline))
                    assertEquals(aliasPending, read.lookup(alias, deadline))
                    assertNull(read.lookup(freshAlias, deadline))
                    assertNull(queue.status(pending.receiptId))
                    assertEquals(256L, charges())
                    assertEquals(256L, queue.summary().awaitingResult)
                }
                // Alias replay must neither lease nor lock its canonical worker out.
                val joined = CompletableDeferred<Unit>()
                val settled = CompletableDeferred<Unit>()
                withTimeout(10_000) {
                    coroutineScope {
                        launch {
                            observer.transaction(read) {
                                transaction(read) { it.enqueue(alias, deadline, "payload") }
                                joined.complete(Unit)
                                settled.await()
                            }
                        }
                        joined.await()
                        assertTrue(inbox.processNext { key, _ ->
                            assertEquals(id, key)
                            execute("UPDATE ledger SET balance=balance+7 WHERE id=1")
                            "credited"
                        })
                        settled.complete(Unit)
                    }
                }
                assertFailsWith<InboxUnavailable> { replayFault(alias, "terminal") }
                assertEquals(initial + 8, balance())
                assertEquals("credited", read.lookup(alias, deadline)?.result)
                assertEquals(256L, charges())
                assertEquals(ResultDeliveryState.PENDING, queue.status(pending.receiptId)?.state)
                val summary = queue.summary()
                assertEquals(255L, summary.awaitingResult)
                assertEquals(1L, summary.pending)
                println("NETON_INBOX_REPLAY_EXIT_EXECUTED")
                println("NETON_INBOX_RESERVATION_EXIT_EXECUTED")
            }
        }
    }
}

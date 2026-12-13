package neton.durable

import kotlinx.coroutines.runBlocking
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class AsyncInboxReservationPostgresTest {
    @Test
    fun reservationSurvivesJoinedWrites() = runBlocking {
        val uri = getEnv("NETON_INBOX_TEST_URI") ?: return@runBlocking
        require(Regex("postgresql://[^:@/]+:[^@/]+@127\\.0\\.0\\.1:[0-9]+/dc03_receiver_[a-f0-9]{32}").matches(uri))
        val config = DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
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
                assertTrue(inbox.processNext { key, _ ->
                    assertEquals(id, key)
                    execute("UPDATE ledger SET balance=balance+7 WHERE id=1")
                    "credited"
                })
                assertEquals(initial + 8, balance())
                assertEquals("credited", read.lookup(alias, deadline)?.result)
                assertEquals(256L, charges())
                assertEquals(ResultDeliveryState.PENDING, queue.status(pending.receiptId)?.state)
                val summary = queue.summary()
                assertEquals(255L, summary.awaitingResult)
                assertEquals(1L, summary.pending)
                println("NETON_INBOX_RESERVATION_EXIT_EXECUTED")
            }
        }
    }
}

package neton.saga

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class SerialSagaTerminalWaitTest {
    private val pending = SerialSagaAuthorityStatus.Found(
        SerialSagaAuthorityView("a".repeat(32), "checkout", 1, 2, SerialSagaState.COMPENSATING, "refund", 1))
    private val completed = SerialSagaAuthorityStatus.Found(
        pending.view.copy(revision = 3, state = SerialSagaState.COMPENSATED, currentInvocationId = null))

    @Test
    fun shortWaitRereadsWithoutNotificationAndHonorsRevocation() = runTest {
        for (latest in listOf(completed, SerialSagaAuthorityStatus.Forbidden, SerialSagaAuthorityStatus.Unknown)) {
            var reads = 0
            val observed = awaitSerialSagaTerminal(75, testScheduler.timeSource) {
                if (++reads == 1) pending else latest
            }
            assertEquals(latest, observed)
            assertEquals(2, reads)
        }
    }

    @Test
    fun pendingOrSlowFinalReadRespectsOriginalDeadline() = runTest {
        for (budget in listOf(1L, 75L, 100L)) {
            val started = testScheduler.currentTime
            var reads = 0
            val observed = awaitSerialSagaTerminal(budget, testScheduler.timeSource) {
                reads++
                pending
            }
            assertEquals(SerialSagaAuthorityStatus.Unknown, observed)
            assertEquals(2, reads)
            assertEquals(budget, testScheduler.currentTime - started)
        }
        val started = testScheduler.currentTime
        var reads = 0
        val observed = awaitSerialSagaTerminal(175, testScheduler.timeSource) {
            if (++reads < 3) pending else {
                delay(100)
                completed
            }
        }
        assertEquals(SerialSagaAuthorityStatus.Unknown, observed)
        assertEquals(3, reads)
        assertEquals(175L, testScheduler.currentTime - started)
    }

    @Test
    fun zeroReadsOnceAndCallerCancellationStopsPolling() = runTest {
        var reads = 0
        suspend fun observe(): SerialSagaAuthorityStatus {
            reads++
            return pending
        }
        assertEquals(pending, awaitSerialSagaTerminal(0, testScheduler.timeSource) { observe() })
        assertEquals(1, reads)
        val waiter = async { awaitSerialSagaTerminal(500, testScheduler.timeSource) { observe() } }
        runCurrent()
        waiter.cancel()
        assertFailsWith<CancellationException> { waiter.await() }
        assertEquals(2, reads)
    }
}

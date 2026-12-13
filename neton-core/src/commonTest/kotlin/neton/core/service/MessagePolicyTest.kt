@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package neton.core.service

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import neton.core.messaging.*
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class MessagePolicyTest {
    @Test
    fun queueAndExecutionHaveSeparateDeadlines() = runTest {
        val results = mutableListOf<MessageOutcome>()
        val counters = MessageCounters()
        val calls = mutableListOf<Int>()
        val pipeline = MessagePipeline(
            MessageDispatcher<Unit, Int, String?> { _, id ->
                calls += id
                if (id == 1) delay(500)
                null
            }, StandardTestDispatcher(testScheduler), 1, 1,
            policy = MessagePolicy(
                queueTimeout = 10.milliseconds, executionTimeout = 50.milliseconds,
                mapFailure = { failure ->
                    when (failure) {
                        is MessageTimeoutException -> failure.phase.name
                        is MessageOverloadedException -> "BUSY"
                        else -> throw failure
                    }
                },
                observe = { results += it.outcome; counters(it) },
            ),
        )
        val active = async { pipeline.dispatch(Unit, 1) }
        val queued = async { pipeline.dispatch(Unit, 2) }
        runCurrent()
        assertEquals(1, pipeline.inFlight)
        assertEquals(1, pipeline.queued)
        assertEquals("BUSY", pipeline.dispatch(Unit, 3))
        assertEquals("QUEUE", queued.await())
        assertEquals(10L, currentTime)
        assertEquals(0, pipeline.queued)
        assertEquals("EXECUTION", active.await())
        assertEquals(50L, currentTime)
        assertNull(pipeline.dispatch(Unit, 4))
        assertEquals(listOf(1, 4), calls)
        assertEquals(0.25, counters.rejectionRate)
        assertEquals(1L, counters[MessageOutcome.EXECUTION_TIMEOUT])
        assertEquals(0, pipeline.inFlight)
        assertEquals(0, pipeline.queued)
        assertEquals(listOf(MessageOutcome.OVERLOADED, MessageOutcome.QUEUE_TIMEOUT,
            MessageOutcome.EXECUTION_TIMEOUT, MessageOutcome.SUCCESS), results)
    }

    @Test
    fun preservesCallerAndNestedCancellationAndIsolatesObserver() = runTest {
        val results = mutableListOf<MessageOutcome>()
        val pipeline = MessagePipeline(
            MessageDispatcher<Unit, Int, String> { _, id ->
                when (id) {
                    1 -> awaitCancellation()
                    2 -> withTimeout(5) { delay(20); "late" }
                    3 -> error("business failure")
                    else -> "ok"
                }
            }, StandardTestDispatcher(testScheduler), 1, execution = MessageExecution.DIRECT,
            policy = MessagePolicy(
                executionTimeout = 100.milliseconds,
                mapFailure = { "mapped" },
                observe = { results += it.outcome; error("broken observer") },
            ),
        )
        assertFailsWith<TimeoutCancellationException> { withTimeout(10) { pipeline.dispatch(Unit, 1) } }
        assertFailsWith<TimeoutCancellationException> { pipeline.dispatch(Unit, 2) }
        assertEquals("mapped", pipeline.dispatch(Unit, 3))
        assertEquals("ok", pipeline.dispatch(Unit, 4))
        assertEquals(listOf(MessageOutcome.CANCELLED, MessageOutcome.CANCELLED,
            MessageOutcome.FAILED, MessageOutcome.SUCCESS), results)
        assertEquals(0, pipeline.inFlight)
    }

    @Test
    fun cancelledWaiterAndThrowingMapperNeverLeakCapacity() = runTest {
        val hold = CompletableDeferred<Unit>()
        val pipeline = MessagePipeline(
            MessageDispatcher<Unit, Int, Int> { _, id ->
                if (id == 1) hold.await()
                if (id == 2) error("failed")
                id
            }, StandardTestDispatcher(testScheduler), 1, 1,
            policy = MessagePolicy(queueTimeout = 20.milliseconds, mapFailure = { error("mapping") }),
        )
        val first = async { pipeline.dispatch(Unit, 1) }
        val waiter = launch { pipeline.dispatch(Unit, 2) }
        runCurrent()
        waiter.cancelAndJoin()
        hold.complete(Unit)
        first.await()
        assertEquals("mapping", assertFailsWith<IllegalStateException> { pipeline.dispatch(Unit, 2) }.message)
        assertEquals(3, pipeline.dispatch(Unit, 3))
    }

    @Test
    fun validatesLimitsAndKeepsDefaultCpuOnSharedWorker() {
        assertFailsWith<IllegalArgumentException> { MessagePolicy<Unit>(queueTimeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { MessagePolicy<Unit>(executionTimeout = Duration.INFINITE) }
        val execution = NetonExecution()
        assertSame(execution.worker, execution.cpu)
        val cpu = Dispatchers.Default.limitedParallelism(1)
        assertSame(cpu, NetonExecution(cpu = cpu).cpu)
    }
}

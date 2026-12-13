@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package neton.core.service

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import neton.core.messaging.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

class TotalBudgetTest {
    @Test fun queueAndExecutionShareTimeAndBytes() = runTest {
        val budget = MessageBudget<Int>(4) { it.toLong() }
        val pipeline = MessagePipeline(
            MessageDispatcher<Unit, Int, String?> { _, cost ->
                assertTrue(checkNotNull(WorkDeadline.remainingOrNull()) <= 100.milliseconds)
                delay(if (cost == 1) 70L else 60L)
                null
            }, StandardTestDispatcher(testScheduler), 1, 2,
            policy = MessagePolicy(totalTimeout = 100.milliseconds), budget = budget,
        )
        val first = async { pipeline.dispatch(Unit, 1) }
        val second = async { assertFailsWith<MessageTimeoutException> { pipeline.dispatch(Unit, 3) } }
        runCurrent()
        assertEquals(4L, budget.inUse)
        assertFailsWith<MessageOverloadedException> { pipeline.dispatch(Unit, 1) }
        assertNull(first.await())
        assertEquals(MessagePhase.EXECUTION, second.await().phase)
        assertEquals(100L, currentTime)
        assertEquals(0L, budget.inUse)
        assertEquals(0, pipeline.inFlight)
        val cancelled = launch { pipeline.dispatch(Unit, 1) }
        runCurrent()
        cancelled.cancelAndJoin()
        assertEquals(0L, budget.inUse)
    }
}

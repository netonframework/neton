package neton.core.service

import kotlinx.coroutines.*
import neton.core.messaging.*
import kotlin.test.*

class MessagePipelineTest {
    @Test
    fun orderedInterceptorsAndShortCircuit() = runBlocking {
        val trace = mutableListOf<String>()
        val outer = MessageInterceptor<String, String, String> { session, message, next ->
            trace += "before"
            next(session, message.uppercase()).also { trace += "after" }
        }
        val auth = MessageInterceptor<String, String, String> { session, message, next ->
            if (session.isEmpty()) "denied" else next(session, message)
        }
        val pipeline = MessagePipeline(
            MessageDispatcher<String, String, String> { _, message -> trace += message; message },
            Dispatchers.Default, 1, interceptors = listOf(outer, auth), execution = MessageExecution.DIRECT,
        )
        assertEquals("denied", pipeline.dispatch("", "hello"))
        assertEquals("HELLO", pipeline.dispatch("user", "hello"))
        assertEquals(listOf("before", "after", "before", "HELLO", "after"), trace)
    }

    @Test
    fun boundedQueueAndCancellationReleaseBothPermits() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val worker = Dispatchers.Default.limitedParallelism(1)
        val pipeline = MessagePipeline(
            MessageDispatcher<Unit, Int, Int> { _, value ->
                assertSame(worker, currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor])
                when (value) {
                    0 -> { entered.complete(Unit); awaitCancellation() }
                    -1 -> error("failure")
                    else -> value
                }
            }, worker, maxInFlight = 1, queueCapacity = 1,
        )
        withTimeout(5000) {
            val active = launch { pipeline.dispatch(Unit, 0) }
            entered.await()
            val queued = launch(start = CoroutineStart.UNDISPATCHED) { pipeline.dispatch(Unit, 1) }
            assertFailsWith<MessageOverloadedException> { pipeline.dispatch(Unit, 2) }
            queued.cancelAndJoin()
            val next = async(start = CoroutineStart.UNDISPATCHED) { pipeline.dispatch(Unit, 3) }
            active.cancelAndJoin()
            assertEquals(3, next.await())
            assertEquals("failure", assertFailsWith<IllegalStateException> { pipeline.dispatch(Unit, -1) }.message)
            assertEquals(4, pipeline.dispatch(Unit, 4))
        }
    }
}

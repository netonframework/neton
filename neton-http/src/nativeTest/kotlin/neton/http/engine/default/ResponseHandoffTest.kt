package neton.http.engine.default

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ResponseHandoffTest {
    private val first = EngineResponse(200, emptyMap(), byteArrayOf())
    private val duplicate = EngineResponse(503, emptyMap(), byteArrayOf())

    @Test
    fun inlineCompletionWins() = runBlocking {
        val handoff = ResponseHandoff()
        handoff.complete(first)
        handoff.complete(duplicate)
        assertSame(first, handoff.await())
    }

    @Test
    fun suspendedReaderGetsFirstResponse() = runBlocking {
        val handoff = ResponseHandoff()
        val reader = async(start = CoroutineStart.UNDISPATCHED) { handoff.await() }
        handoff.complete(first)
        handoff.complete(duplicate)
        assertSame(first, reader.await())
    }

    @Test
    fun cancellationBeforeLateCompletion() = runBlocking {
        val handoff = ResponseHandoff()
        val reader = async(start = CoroutineStart.UNDISPATCHED) { handoff.await() }
        reader.cancelAndJoin()
        handoff.complete(first)
        assertTrue(reader.isCancelled)
    }

    @Test
    fun workerPublicationCannotLoseWakeup() = runBlocking {
        withTimeout(10_000) {
            repeat(1000) {
                val handoff = ResponseHandoff()
                launch(Dispatchers.Default) { handoff.complete(first) }
                assertSame(first, handoff.await())
            }
        }
    }
}

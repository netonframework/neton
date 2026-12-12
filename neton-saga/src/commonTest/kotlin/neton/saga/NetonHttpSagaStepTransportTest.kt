package neton.saga

import kotlinx.serialization.json.JsonNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import neton.http.client.HttpClient
import neton.http.client.HttpClientCapability
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk
import neton.logging.LogContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NetonHttpSagaStepTransportTest {
    @Test
    fun optOutKeepsLocalSpansWithoutAnAttemptLogger() = runBlocking {
        val parent = SagaDeliveryTrace("1".repeat(32), "2".repeat(16))
        val ambient = LogContext("worker", requestId = "request", userId = "user")
        val spans = mutableListOf<String>()
        var untraced = 0
        val client = object : HttpClient {
            override val capabilities = setOf(HttpClientCapability.STREAMING_BODY)
            override suspend fun request(request: HttpClientRequest): Nothing = error("expected stream")
            override suspend fun close() = Unit
            override fun stream(request: HttpClientRequest) = flow<HttpClientStreamChunk> {
                assertNull(request.headers.get("traceparent"))
                val log = currentCoroutineContext()[LogContext]
                if (currentSagaDeliveryTrace() == null) {
                    assertEquals("", log?.traceId.orEmpty())
                    assertNull(log?.requestId)
                    assertNull(log?.userId)
                    assertNull(log?.spanId)
                    untraced++
                    return@flow
                }
                assertNotNull(log)
                val span = assertNotNull(log.spanId)
                assertEquals(LogContext(parent.traceId, span), log)
                spans.add(span)
            }
        }
        val peer = SagaHttpPeer("http://peer/send", "http://peer/query", "fixture")
        val transport = NetonHttpSagaStepTransport(client, mapOf("ledger" to peer))
        val ref = SagaInvocationRef("saga", 1, "step", SagaStepDirection.FORWARD, "invocation")
        val intent = SagaStepIntent(ref, "ledger", "credit", 1, 1, JsonNull, 100)
        withContext(parent + ambient) {
            transport.dispatch(intent)
            transport.query(intent)
            assertEquals(ambient, currentCoroutineContext()[LogContext])
        }
        assertEquals(3, (spans + parent.startSpanId).distinct().size)
        withContext(ambient) {
            transport.dispatch(intent)
            transport.query(intent)
            assertEquals(ambient, currentCoroutineContext()[LogContext])
        }
        assertEquals(2, untraced)
    }
}

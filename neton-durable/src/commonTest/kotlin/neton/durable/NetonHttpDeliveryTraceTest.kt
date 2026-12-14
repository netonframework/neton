package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import neton.http.client.HttpClient
import neton.http.client.HttpClientCapability
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk
import neton.http.diagnostics.currentHttpTrace
import neton.http.diagnostics.durableHttpTrace
import neton.logging.LogContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NetonHttpDeliveryTraceTest {
    @OptIn(neton.core.annotations.InternalNetonApi::class)
    @Test
    fun untracedClaimMasksWorkerAndRestoresItAfterCancellation() = runBlocking {
        val ambient = durableHttpTrace("a".repeat(32), "b".repeat(16), "c".repeat(16))
        val parent = OutboxDeliveryTrace("1".repeat(32), "2".repeat(16))
        withContext(ambient + parent) {
            val original = assertNotNull(currentHttpTrace())
            assertFailsWith<CancellationException> {
                withDeliveryParent(null, null) {
                    assertNull(currentDeliveryTrace())
                    assertNull(currentHttpTrace())
                    assertNull(currentCoroutineContext()[LogContext]?.spanId)
                    withOutboxHttpAttempt(null) {
                        assertNull(currentHttpTrace())
                        assertNull(currentOutboxHttpAttempt())
                        throw CancellationException("cancelled attempt")
                    }
                }
            }
            assertEquals(original, currentHttpTrace())
            assertEquals(parent, currentDeliveryTrace())
            assertNull(currentCoroutineContext()[LogContext])
        }
    }

    @Test
    fun nestedCallsDoNotBorrowTheEnclosingAttempt() = runBlocking {
        val id = DeliveryIdentity(1, "orders", "local", "sender", "ledger", "message", "invocation", "a".repeat(64))
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        val event = OutboxEvent(id, "events", 1, "order", 1, "7", 100, 100)
        val command = DurableCommand(id, "order", 1, 100, "7", "COMMAND", "QUERY")
        val uuid = "12345678-1234-1234-1234-123456789abc"
        val peer = OutboxHttpPeer("http://peer/send", "fixture", "http://peer/query", true)
        val parent = OutboxDeliveryTrace("1".repeat(32), "2".repeat(16))
        val ambient = LogContext("worker", requestId = "request", userId = "user")
        var calls = 0
        lateinit var nested: suspend () -> Unit
        val client = object : HttpClient {
            override val capabilities = setOf(HttpClientCapability.STREAMING_BODY)
            override suspend fun request(request: HttpClientRequest): Nothing = error("expected stream")
            override suspend fun close() = Unit
            override fun stream(request: HttpClientRequest) = flow<HttpClientStreamChunk> {
                calls++
                val log = currentCoroutineContext()[LogContext]
                assertNull(log?.requestId)
                assertNull(log?.userId)
                if (calls == 1) {
                    val outer = assertNotNull(currentOutboxHttpAttempt())
                    val http = assertNotNull(currentHttpTrace())
                    assertEquals(outer.traceId, http.traceId)
                    assertEquals(outer.spanId, http.spanId)
                    assertEquals(outer.parentSpanId, http.parentSpanId)
                    assertEquals(parent.traceId, outer.traceId)
                    assertEquals(parent.parentSpanId, outer.parentSpanId)
                    assertEquals("00-${outer.traceId}-${outer.spanId}-00", request.headers.get("traceparent"))
                    nested()
                    assertEquals(http, currentHttpTrace())
                    assertEquals(outer, currentOutboxHttpAttempt())
                    assertEquals(log, currentCoroutineContext()[LogContext])
                } else {
                    assertNull(currentHttpTrace())
                    assertNull(currentOutboxHttpAttempt())
                    assertNull(request.headers.get("traceparent"))
                    assertNull(log?.spanId)
                    assertEquals("", log?.traceId.orEmpty())
                }
            }
        }
        val events = NetonHttpOutboxTransport(client, mapOf(OutboxHttpRoute("events", "ledger") to peer))
        val commands = NetonHttpCommandTransport(client, mapOf(scope to peer))
        val results = NetonHttpResultTransport(client, mapOf(scope to peer))
        nested = {
            events.query(event)
            events.deliver(event)
            commands.query(command)
            results.lookupProof(SenderResultProofRequest(uuid, id, uuid))
        }
        withContext(parent + ambient) {
            events.deliver(event)
            assertEquals(parent, currentDeliveryTrace())
            assertEquals(ambient, currentCoroutineContext()[LogContext])
            assertNull(currentOutboxHttpAttempt())
            events.query(event)
            results.lookupProof(SenderResultProofRequest(uuid, id, uuid))
        }
        assertEquals(7, calls)
    }
}

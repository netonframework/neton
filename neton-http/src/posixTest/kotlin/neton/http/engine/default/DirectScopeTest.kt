package neton.http.engine.default

import kotlinx.coroutines.*
import neton.core.http.adapter.HttpServerConfig
import neton.core.messaging.MessageExecution
import neton.core.service.ConcurrencyPolicy
import neton.logging.LogContext
import kotlin.test.*

class DirectScopeTest {
    @Test
    fun disconnectCancelsSuspendedRequestAndReturnsPermit() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val server = startServer(listOf(get("/wait") {
            entered.complete(Unit)
            try { awaitCancellation() } finally { ended.complete(Unit) }
        }, get("/ok") {
            yield()
            it.response.text("ok")
            null
        }), setup = { bind(ConcurrencyPolicy(MessageExecution.DIRECT)) }) {
            HttpServerConfig(port = it, timeout = 0, maxConnections = 1)
        }
        val first = RawClient(server.port)
        try {
            first.send(getRequest("/wait"))
            withTimeout(5000) { entered.await() }
            first.close()
            withTimeout(5000) {
                ended.await()
                while (server.adapter.inFlightRequests != 0) delay(1)
            }
            val second = RawClient(server.port)
            try {
                second.send(getRequest("/ok"))
                assertEquals(200, second.readResponse().status)
            } finally { second.close() }
        } finally { first.close(); server.stop() }
    }

    @Test
    fun streamPublishesBeforeReturnAndRetainsItsScopeAfterDisconnect() = runBlocking {
        val resume = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Boolean>()
        val server = startServer(listOf(get("/events") { ctx ->
            val before = currentCoroutineContext()
            ctx.response.stream { writeChunk("hello") }
            try {
                resume.await()
                val after = currentCoroutineContext()
                done.complete(before[Job] === after[Job] && after[LogContext] != null &&
                    before[LogContext] == after[LogContext])
            } finally { done.complete(false) }
            null
        }), setup = { bind(ConcurrencyPolicy(MessageExecution.DIRECT)) }) {
            HttpServerConfig(port = it, timeout = 0)
        }
        val client = RawClient(server.port)
        try {
            client.send(getRequest("/events"))
            assertEquals(200, client.readHead().first)
            assertEquals("hello", client.nextChunk()?.decodeToString())
            assertNull(client.nextChunk())
            client.close()
            delay(50)
            resume.complete(Unit)
            assertTrue(withTimeout(5000) { done.await() })
        } finally { resume.complete(Unit); client.close(); server.stop() }
    }

    @Test
    fun cancelledTraceSetupReturnsPermitAndDoesNotCancelConnection() = runBlocking {
        val server = startServer(listOf(get("/ok") { ctx ->
            ctx.response.text("ok")
            null
        }), setup = {
            bind(ConcurrencyPolicy(MessageExecution.DIRECT))
            var first = true
            bind(neton.http.diagnostics.HttpTraceIngress::class, neton.http.diagnostics.HttpTraceIngress {
                if (first) {
                    first = false
                    throw CancellationException("cancelled ingress")
                }
                false
            })
        }) { HttpServerConfig(port = it, timeout = 0, maxConnections = 1) }
        val client = RawClient(server.port)
        try {
            client.send(getRequest("/ok"))
            assertEquals(503, client.readResponse().status)
            assertEquals(0, server.adapter.inFlightRequests)
            client.send(getRequest("/ok"))
            assertEquals(200, client.readResponse().status)
        } finally { client.close(); server.stop() }
    }

    @Test
    fun directResponseWaitsForChildFailureAndReleasesPermit() = runBlocking {
        val resume = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val server = startServer(listOf(get("/child") { ctx ->
            CoroutineScope(currentCoroutineContext()).launch {
                entered.complete(Unit)
                resume.await()
                error("child failed")
            }
            ctx.response.text("premature")
            null
        }), setup = { bind(ConcurrencyPolicy(MessageExecution.DIRECT)) }) {
            HttpServerConfig(port = it, timeout = 0, maxConnections = 1)
        }
        val client = RawClient(server.port)
        try {
            client.send(getRequest("/child"))
            withTimeout(5000) { entered.await() }
            assertEquals(1, server.adapter.inFlightRequests)
            resume.complete(Unit)
            assertEquals(500, client.readResponse().status)
            assertEquals(0, server.adapter.inFlightRequests)
        } finally { resume.complete(Unit); client.close(); server.stop() }
    }
}

package neton.http.engine.default

import kotlinx.coroutines.*
import neton.core.http.adapter.HttpServerConfig
import neton.core.messaging.MessageExecution
import neton.core.service.ConcurrencyPolicy
import neton.logging.LogContext
import kotlin.test.*

class DirectScopeTest {
    @Test fun typedResponsesAlternateWithFallbackOnOneConnection() = runBlocking {
        val route = neton.core.interfaces.RouteDefinition("/typed", neton.core.http.HttpMethod.POST,
            neton.http.adapter.SyncRoute("text/plain; charset=utf-8") { _, body ->
                "z".repeat(body.decodeToString().toInt()).encodeToByteArray()
            })
        val server = startServer(listOf(route), setup = { bind(ConcurrencyPolicy(MessageExecution.DIRECT)) }) {
            HttpServerConfig(port = it, timeout = 0, maxConnections = 1, enableCompression = false)
        }
        val client = RawClient(server.port)
        try {
            val sizes = listOf(1, 1024, 1025, 0, 9, 10, 3)
            for ((i, n) in sizes.withIndex()) {
                val close = if (i == sizes.lastIndex) "Connection: close\r\n" else ""
                client.send("POST /typed HTTP/1.1\r\nHost: test\r\n" + close +
                    "Content-Length: " + n.toString().length + "\r\n\r\n" + n)
                assertEquals("z".repeat(n), client.readResponse().text)
            }
        } finally { client.close(); server.stop() }
    }

    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    @Test fun syncPostHandlesSplitAndChunkedBodiesOnce() = runBlocking {
        val count = kotlin.concurrent.atomics.AtomicInt(0)
        val route = neton.core.interfaces.RouteDefinition("/echo", neton.core.http.HttpMethod.POST,
            neton.http.adapter.SyncRoute("text/plain") { _, body -> count.addAndFetch(1); body })
        val server = startServer(listOf(route), setup = { bind(ConcurrencyPolicy(MessageExecution.DIRECT)) }) {
            HttpServerConfig(port = it, timeout = 0, maxConnections = 1)
        }
        val client = RawClient(server.port)
        try {
            val head = "POST /echo HTTP/1.1\r\nHost: test\r\n"
            client.send(head + "Content-Length: 5\r\n\r\nab")
            withTimeout(5000) { while (server.adapter.reservedRequestBytes == 0L) delay(1) }
            client.send("cde")
            assertEquals("abcde", client.readResponse().text)
            client.send(head + "Transfer-Encoding: chunked\r\n\r\n2\r\nxy\r\n1\r\nz\r\n0\r\n\r\n")
            assertEquals("xyz", client.readResponse().text)
            client.send(head + "Content-Length: 4\r\n\r\nnext")
            assertEquals("next", client.readResponse().text)
            val chunked = head + "Transfer-Encoding: chunked\r\n\r\n"
            client.send(chunked + "3\r\none\r\n0\r\n\r\n" + chunked + "3\r\ntwo\r\n0\r\n\r\n")
            assertEquals("one", client.readResponse().text)
            assertEquals("two", client.readResponse().text)
            client.send(chunked + "4\r\nsp")
            withTimeout(5000) { while (server.adapter.reservedRequestBytes == 0L) delay(1) }
            client.send("an\r\n0\r\n\r\n")
            assertEquals("span", client.readResponse().text)
            assertEquals(6, count.load())
            assertEquals(0, server.adapter.inFlightRequests)
            assertEquals(0L, server.adapter.reservedRequestBytes)
        } finally { client.close(); server.stop() }
    }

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

    @Test fun syncRouteReleasesPermitOnFailureAndAllowsNextRequest() = runBlocking {
        val route = neton.core.interfaces.RouteDefinition("/answer", neton.core.http.HttpMethod.GET,
            neton.http.adapter.SyncRoute("text/plain") { req, _ ->
                if (req.queryIntOrNull("fail") == 1) error("test")
                "answer".encodeToByteArray()
            })
        val server = startServer(listOf(route), setup = { bind(ConcurrencyPolicy(MessageExecution.DIRECT)) }) {
            HttpServerConfig(port = it, timeout = 0, maxConnections = 1)
        }
        try {
            for (fail in listOf(true, false)) {
                val client = RawClient(server.port)
                try {
                    client.send(getRequest(if (fail) "/answer?fail=1" else "/answer"))
                    val response = client.readResponse()
                    assertEquals(if (fail) 500 else 200, response.status)
                    if (!fail) assertEquals("answer", response.text)
                } finally { client.close() }
            }
            assertEquals(0, server.adapter.inFlightRequests)
        } finally { server.stop() }
    }
}

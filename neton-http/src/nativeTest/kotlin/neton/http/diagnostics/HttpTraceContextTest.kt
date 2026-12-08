package neton.http.diagnostics

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import neton.core.component.NetonContext
import neton.core.http.HandlerArgs
import neton.core.http.HttpContext
import neton.core.http.HttpHeaders
import neton.core.http.HttpMethod
import neton.core.http.HttpStatus
import neton.core.http.adapter.HttpServerConfig
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteHandler
import neton.http.client.HttpClient
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientResponse
import neton.http.client.ReliableHttpCalls
import neton.http.client.create
import neton.http.engine.default.DefaultHttpAdapter
import neton.http.engine.default.DefaultHttpOptions
import neton.io.net.listen
import neton.io.net.runReactor
import neton.logging.LogContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class HttpTraceContextTest {
    private val foreign = "4bf92f3577b34da6a3ce929d0e0e4736"
    private val wire = "00-$foreign-00f067aa0ba902b7-01"

    @Test fun strictParsingRejectsDuplicateAndInvalidIdentifiers() {
        assertEquals(foreign, inboundTrace(mapOf("Traceparent" to listOf(wire))).traceId)
        assertEquals("00f067aa0ba902b7", inboundTrace(mapOf("traceparent" to listOf(wire))).parentSpanId)
        for (value in listOf(wire + "-extra", wire.uppercase(), wire.replace(foreign, "0".repeat(32)),
            wire.replace("00f067aa0ba902b7", "0".repeat(16)), wire.replaceRange(0, 2, "ff"), "x".repeat(4096))) {
            assertNull(inboundTrace(mapOf("traceparent" to listOf(value))).parentSpanId)
        }
        assertNull(inboundTrace(mapOf("Traceparent" to listOf(wire), "traceparent" to listOf(wire))).parentSpanId)
        assertNull(inboundTrace(mapOf("traceparent" to listOf(wire, wire))).parentSpanId)
    }

    @Test fun trustedHopCorrelatesTwoRealHttpListenersWithoutForwardingUntrustedHeaders() = runBlocking {
        withTimeout(15_000) {
            val front = adapter()
            val back = adapter()
            val client = HttpClient.create { }
            val frontReady = CompletableDeferred<Unit>()
            val backReady = CompletableDeferred<Unit>()
            val frontEvents = Channel<Pair<HttpRouteDiagnostic, LogContext>>(2)
            val backEvents = Channel<Pair<HttpRouteDiagnostic, LogContext>>(2)
            fun exporter(events: Channel<Pair<HttpRouteDiagnostic, LogContext>>) = HttpRouteDiagnosticsComponent({ event ->
                check(events.trySend(event to checkNotNull(currentCoroutineContext()[LogContext])).isSuccess)
            }, capacity = 2, shutdownMillis = 1_000, sampleEvery = 1)
            val frontDiagnostics = exporter(frontEvents)
            val backDiagnostics = exporter(backEvents)
            val backContext = context(true, backDiagnostics) { http ->
                val trace = checkNotNull(currentHttpTrace())
                assertEquals(trace.traceId, currentCoroutineContext()[LogContext]?.traceId)
                assertNull(http.request.headers["tracestate"])
                assertNull(http.request.headers["baggage"])
                check(http.request.headers["traceparent"]?.endsWith("-00") == true)
                "${trace.traceId}|${trace.spanId}|${trace.parentSpanId}"
            }
            val frontContext = context(false, frontDiagnostics) {
                val own = checkNotNull(currentHttpTrace())
                assertNull(own.parentSpanId)
                var outboundSpan: String? = null
                val instrumented = object : HttpClient by client {
                    override suspend fun request(request: HttpClientRequest): HttpClientResponse {
                        val attempt = checkNotNull(currentHttpTrace())
                        assertEquals(own.spanId, attempt.parentSpanId)
                        assertNotEquals(own.spanId, attempt.spanId)
                        outboundSpan = attempt.spanId
                        return client.request(request)
                    }
                }
                val response = withContext(Dispatchers.Default) {
                    assertEquals(own.spanId, currentHttpTrace()?.spanId)
                    instrumented.requestWithTraceToTrustedPeer(HttpClientRequest(HttpClientMethod.Get, url(back.first),
                        HttpHeaders.of("traceparent" to wire, "tracestate" to "private", "baggage" to "private")))
                }
                assertEquals(200, response.statusCode)
                val fields = response.body.trim('"').split('|')
                assertEquals(own.traceId, fields[0])
                assertNotEquals(own.spanId, fields[1])
                assertEquals(outboundSpan, fields[2])
                assertEquals(own.spanId, currentHttpTrace()?.spanId)
                own.traceId
            }
            val upstream = launch(Dispatchers.Default) { back.second.start(backContext) { backReady.complete(Unit) } }
            val proxy = launch(Dispatchers.Default) { front.second.start(frontContext) { frontReady.complete(Unit) } }
            try {
                frontDiagnostics.start(frontContext)
                backDiagnostics.start(backContext)
                frontReady.await()
                backReady.await()
                suspend fun hit() = client.request(HttpClientRequest(HttpClientMethod.Get, url(front.first),
                    HttpHeaders.of("traceparent" to wire, "X-Forwarded-For" to "127.0.0.1"))).let {
                    assertEquals(200, it.statusCode)
                    it.body.trim('"')
                }
                val left = async { hit() }
                val right = async { hit() }
                assertNotEquals(foreign, left.await())
                assertNotEquals(left.await(), right.await())
                val traceIds = setOf(left.await(), right.await())
                suspend fun exported(events: Channel<Pair<HttpRouteDiagnostic, LogContext>>) = List(2) {
                    val (event, log) = events.receive()
                    assertEquals(200, event.httpStatus)
                    assertEquals("/trace", event.routePattern)
                    assertEquals(event.traceId, log.traceId)
                    event.traceId to log.requestId
                }.toMap().also { assertEquals(traceIds, it.keys) }
                val frontIds = exported(frontEvents)
                val backIds = exported(backEvents)
                for (id in traceIds) assertNotEquals(frontIds[id], backIds[id])
                assertNull(currentHttpTrace())
            } finally {
                client.close()
                front.second.stop()
                back.second.stop()
                proxy.join()
                upstream.join()
                frontDiagnostics.stop(frontContext)
                backDiagnostics.stop(backContext)
            }
        }
    }

    @Test fun automaticRetryUsesTheSameOperationAndDistinctTrustedHttpAttempts() = runBlocking {
        withTimeout(15_000) {
            val front = adapter()
            val back = adapter()
            val client = HttpClient.create { }
            val backReady = CompletableDeferred<Unit>()
            val frontReady = CompletableDeferred<Unit>()
            val guard = Mutex()
            val received = mutableListOf<HttpTraceContext>()
            val backContext = context(true) { http ->
                val trace = checkNotNull(currentHttpTrace())
                assertNull(http.request.headers["baggage"])
                assertNull(http.request.headers["tracestate"])
                guard.withLock {
                    received += trace
                    if (received.size == 1) http.response.status = HttpStatus.SERVICE_UNAVAILABLE
                }
                "received"
            }
            val frontContext = context(false) {
                val parent = checkNotNull(currentHttpTrace())
                val attempts = mutableListOf<HttpTraceContext>()
                val observed = object : HttpClient by client {
                    override suspend fun request(request: HttpClientRequest): HttpClientResponse {
                        attempts += checkNotNull(currentHttpTrace())
                        return client.request(request)
                    }
                }
                val trusted = object : HttpClient by observed {
                    override suspend fun request(request: HttpClientRequest): HttpClientResponse =
                        observed.requestWithTraceToTrustedPeer(request)
                }
                val calls = ReliableHttpCalls(trusted, totalMillis = 4_000, attemptMillis = 2_000,
                    maxInFlight = 1, maxAttempts = 2, backoffMillis = 0)
                val response = withContext(Dispatchers.Default) {
                    calls.request(HttpClientRequest(HttpClientMethod.Get, url(back.first),
                        HttpHeaders.of("baggage" to "private", "tracestate" to "private")))
                }
                assertEquals(200, response.statusCode)
                assertEquals(listOf(parent.spanId, parent.spanId), attempts.map { it.parentSpanId })
                assertEquals(2, attempts.map { it.spanId }.distinct().size)
                val peer = guard.withLock { received.toList() }
                assertEquals(attempts.map { it.spanId }, peer.map { it.parentSpanId })
                assertEquals(listOf(parent.traceId, parent.traceId), peer.map { it.traceId })
                assertEquals(parent.spanId, currentHttpTrace()?.spanId)
                "ok"
            }
            val upstream = launch(Dispatchers.Default) { back.second.start(backContext) { backReady.complete(Unit) } }
            val proxy = launch(Dispatchers.Default) { front.second.start(frontContext) { frontReady.complete(Unit) } }
            try {
                backReady.await()
                frontReady.await()
                assertEquals(200, client.request(HttpClientRequest(HttpClientMethod.Get, url(front.first))).statusCode)
                assertNull(currentHttpTrace())
            } finally {
                client.close()
                front.second.stop()
                back.second.stop()
                proxy.join()
                upstream.join()
            }
        }
    }

    private suspend fun context(
        trustLoopback: Boolean,
        diagnostics: HttpRouteDiagnosticsComponent? = null,
        handle: suspend (HttpContext) -> String,
    ) = NetonContext(emptyArray()).apply {
        bind(HttpTraceIngress::class, HttpTraceIngress { trustLoopback && it == "127.0.0.1" })
        bind(RequestEngine::class, object : RequestEngine {
            override fun registerRoute(route: RouteDefinition) = error("Frozen fixture")
            override fun getRoutes() = listOf(RouteDefinition("/trace", HttpMethod.GET, handler = object : RouteHandler {
                override suspend fun invoke(context: HttpContext, args: HandlerArgs) { context.response.text(handle(context)) }
            }))
        })
        diagnostics?.init(this, Unit)
        freeze()
    }

    private suspend fun adapter(): Pair<Int, DefaultHttpAdapter> {
        var port = 0
        runReactor {
            val listener = listen("127.0.0.1", 0)
            try { port = listener.localAddress.port } finally { listener.close() }
        }
        return port to DefaultHttpAdapter(HttpServerConfig(port = port, host = "127.0.0.1"), DefaultHttpOptions(reactors = 1))
    }

    private fun url(port: Int) = "http://127.0.0.1:$port/trace"
}

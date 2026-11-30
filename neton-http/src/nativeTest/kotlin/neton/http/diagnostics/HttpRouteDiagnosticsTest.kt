@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package neton.http.diagnostics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import neton.core.component.NetonContext
import neton.core.http.HandlerArgs
import neton.core.http.HttpContext
import neton.core.http.HttpHeaders
import neton.core.http.HttpMethod
import neton.core.http.RouteCompletion
import neton.core.http.RouteEndpoint
import neton.core.http.RouteLifecycleAttributes
import neton.core.http.RoutePhase
import neton.core.http.RouteResult
import neton.core.http.adapter.HttpServerConfig
import neton.core.http.routeLifecycle
import neton.core.interfaces.Authenticator
import neton.core.interfaces.Identity
import neton.core.interfaces.RequestContext
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteHandler
import neton.core.interfaces.SecurityConfiguration
import neton.core.security.DisabledAuthenticationContext
import neton.http.adapter.BufferedHttpDispatcher
import neton.http.adapter.BufferedHttpRequest
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.http.engine.default.DefaultHttpAdapter
import neton.http.engine.default.DefaultHttpOptions
import neton.io.net.listen
import neton.io.net.runReactor
import neton.logging.LogContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class HttpRouteDiagnosticsTest {
    @Test fun realHttpDoesNotWaitForAnExporterAndOnlyExportsAllowedFields() = runBlocking {
        withTimeout(15_000) {
            val observedIds = Channel<String>(8)
            val entered = CompletableDeferred<Pair<HttpRouteDiagnostic, LogContext?>>()
            val release = CompletableDeferred<Unit>()
            val concurrent = AtomicInt(0)
            val bothArrived = CompletableDeferred<Unit>()
            val ctx = NetonContext(emptyArray())
            val component = HttpRouteDiagnosticsComponent({ event ->
                entered.complete(event to currentCoroutineContext()[LogContext])
                withContext(NonCancellable) { release.await() }
            }, capacity = 1, shutdownMillis = 50, sampleEvery = 1)
            val route = RouteDefinition("/probe/{id}", HttpMethod.POST, requireAuth = true, handler = object : RouteHandler {
                override suspend fun invoke(context: HttpContext, args: HandlerArgs): String {
                    val ownTrace = checkNotNull(currentCoroutineContext()[LogContext]).traceId
                    withContext(Dispatchers.Default) {
                        if (context.request.path.endsWith("-3") || context.request.path.endsWith("-4")) {
                            if (concurrent.incrementAndFetch() == 2) bothArrived.complete(Unit)
                            bothArrived.await()
                        }
                        check(ownTrace == currentCoroutineContext()[LogContext]?.traceId)
                        check(ownTrace == context.getAttribute(RouteLifecycleAttributes.INVOCATION_ID))
                        check(observedIds.trySend(ownTrace).isSuccess)
                    }
                    return "ok"
                }
            })
            ctx.bind(RequestEngine::class, object : RequestEngine {
                override fun registerRoute(route: RouteDefinition) = error("Fixture routes are frozen")
                override fun getRoutes() = listOf(route)
            })
            val auth = object : Authenticator {
                override val name = "diagnostics-test"
                override suspend fun authenticate(context: RequestContext) = object : Identity {
                    override val id = "private-actor-id"
                    override val roles = emptySet<String>()
                    override val permissions = emptySet<String>()
                }
            }
            ctx.bind(SecurityConfiguration::class, SecurityConfiguration(true, 1, 0, DisabledAuthenticationContext(), auth))
            component.init(ctx, Unit)
            ctx.freeze()
            component.start(ctx)
            val counts = ctx.get<HttpRouteDiagnostics>()
            var port = 0
            runReactor {
                val listener = listen("127.0.0.1", 0)
                try { port = listener.localAddress.port } finally { listener.close() }
            }
            val adapter = DefaultHttpAdapter(HttpServerConfig(port = port, host = "127.0.0.1"),
                DefaultHttpOptions(reactors = 1))
            val ready = CompletableDeferred<Unit>()
            val server = launch(Dispatchers.Default) { adapter.start(ctx) { ready.complete(Unit) } }
            val client = HttpClient.create {}
            try {
                ready.await()
                suspend fun request(index: Int) = client.request(HttpClientRequest(
                    HttpClientMethod.Post, "http://127.0.0.1:$port/probe/private-path-$index?token=private-query",
                    headers = HttpHeaders.of("Authorization" to "Bearer private-auth", "Cookie" to "session=private-cookie",
                        "X-Request-Id" to "private-request-id", "traceparent" to "private-trace-parent"),
                    body = HttpClientBody.Text("private-body", "text/plain"),
                ))
                assertEquals(200, request(1).statusCode)
                val (event, log) = entered.await()
                val firstTrace = observedIds.receive()
                assertEquals(firstTrace, event.traceId)
                val exportLog = assertNotNull(log)
                assertEquals(firstTrace, exportLog.traceId)
                assertNull(exportLog.userId)
                assertEquals("/probe/{id}", event.routePattern)
                assertEquals(HttpMethod.POST, event.method)
                assertEquals(RouteResult.RESPONDED, event.result)
                assertEquals(200, event.httpStatus)
                assertFalse(event.toString().contains("private-"))
                assertFalse(event.toString().contains("127.0.0.1"))

                assertEquals(200, request(2).statusCode)
                val left = async { request(3) }
                val right = async { request(4) }
                assertEquals(200, left.await().statusCode)
                assertEquals(200, right.await().statusCode)
                val traces = List(3) { observedIds.receive() } + firstTrace
                assertEquals(4, traces.toSet().size)
                assertEquals(HttpRouteDiagnosticCounts(0, 2, 0), counts.counts())

                val start = TimeSource.Monotonic.markNow()
                withTimeout(2_000) { component.stop(ctx) }
                assertTrue(start.elapsedNow().inWholeMilliseconds < 2_000)
                assertEquals(3, counts.counts().dropped)
                assertFalse(release.isCompleted)
            } finally {
                release.complete(Unit)
                client.close()
                adapter.stop()
                server.join()
                component.stop(ctx)
            }
        }
    }

    @Test fun failureIsCountedAndTheNextEventDrainsDuringStop() = runBlocking {
        val ctx = NetonContext(emptyArray())
        assertNull(ctx.getOrNull(HttpRouteDiagnostics::class))
        val handled = CompletableDeferred<String>()
        val component = HttpRouteDiagnosticsComponent({ event ->
            if (event.traceId == "one") error("private-export-failure")
            handled.complete(event.traceId)
        }, capacity = 2, shutdownMillis = 1_000, sampleEvery = 1)
        component.init(ctx, Unit)
        val endpoint = RouteEndpoint(HttpMethod.GET, "/ready", null, "/ready")
        val observer = ctx.routeLifecycle().observers(endpoint).single()
        component.start(ctx)
        for (id in listOf("one", "two")) {
            observer.observe(RouteCompletion(endpoint, id, "private-actor", "private-peer", 1,
                RoutePhase.RESPONSE, RouteResult.RESPONDED, 200, null, true))
        }
        component.stop(ctx)
        assertEquals("two", handled.await())
        assertEquals(HttpRouteDiagnosticCounts(1, 0, 1), ctx.get<HttpRouteDiagnostics>().counts())
    }

    @Test fun cancelledHandlerEmitsOneTerminalEventAndStillPropagatesCancellation() = runBlocking {
        val exported = Channel<HttpRouteDiagnostic>(2)
        val ctx = NetonContext(emptyArray())
        val component = HttpRouteDiagnosticsComponent({ exported.send(it) }, 2, 1_000, 1)
        ctx.bind(RequestEngine::class, object : RequestEngine {
            override fun registerRoute(route: RouteDefinition) = Unit
            override fun getRoutes() = listOf(RouteDefinition("/cancel", HttpMethod.GET, handler = object : RouteHandler {
                override suspend fun invoke(context: HttpContext, args: HandlerArgs): Nothing =
                    throw CancellationException("private exception")
            }))
        })
        component.init(ctx, Unit)
        ctx.freeze()
        component.start(ctx)
        try {
            val dispatcher = BufferedHttpDispatcher(HttpServerConfig(port = 0))
            dispatcher.bind(ctx)
            assertFailsWith<CancellationException> {
                dispatcher.dispatch(BufferedHttpRequest("GET", "/cancel", "", emptyMap(), ByteArray(0)))
            }
        } finally {
            component.stop(ctx)
        }
        val terminal = exported.tryReceive().getOrThrow()
        assertEquals(RouteResult.CANCELLED, terminal.result)
        assertTrue(exported.tryReceive().isFailure)
        assertFalse(terminal.toString().contains("private exception"))
    }
}

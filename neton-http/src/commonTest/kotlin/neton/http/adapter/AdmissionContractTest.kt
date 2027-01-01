package neton.http.adapter

import kotlinx.coroutines.runBlocking
import neton.core.component.NetonContext
import neton.core.http.*
import neton.core.http.adapter.HttpServerConfig
import neton.core.interfaces.*
import kotlin.test.*

class AdmissionContractTest {
    @Test fun synchronousIndexFollowsMethodAndRebinding() {
        val get = SyncRoute("text/plain") { _, _ -> byteArrayOf(1) }
        val post = SyncRoute("text/plain") { _, _ -> byteArrayOf(2) }
        val a = RouteDefinition("/first", HttpMethod.GET, get)
        val b = RouteDefinition("/other", HttpMethod.GET, post)
        val dispatcher = BufferedHttpDispatcher(HttpServerConfig(port = 0))
        fun install(vararg defs: RouteDefinition) {
            dispatcher.bind(NetonContext(emptyArray()).apply {
                bind(RequestEngine::class, object : RequestEngine {
                    override fun registerRoute(route: RouteDefinition) = Unit
                    override fun getRoutes() = defs.toList()
                })
            })
        }
        install(a, b, a.copy(method = HttpMethod.POST, handler = post))
        assertSame(get, dispatcher.synchronous("GET", "/first"))
        assertSame(post, dispatcher.synchronous("GET", "/other"))
        assertSame(post, dispatcher.synchronous("POST", "/first"))
        assertNull(dispatcher.synchronous("POST", "/other"))
        assertNull(dispatcher.synchronous("HEAD", "/first"))
        install(a.copy(requireAuth = true), b)
        assertNull(dispatcher.synchronous("GET", "/first"))
        assertNull(dispatcher.synchronous("POST", "/first"))
        assertSame(post, dispatcher.synchronous("GET", "/other"))
        assertNull(dispatcher.synchronous("GET", "/other/"))
    }

    @Test fun rejectsBeforeAuthenticationAndHandlerEvenWithToken() = runBlocking {
        var invoked = false
        val route = RouteDefinition("/protected", HttpMethod.GET, requireAuth = true,
            handler = object : RouteHandler {
                override suspend fun invoke(context: HttpContext, args: HandlerArgs): Any {
                    invoked = true
                    return Unit
                }
            })
        val ctx = NetonContext(emptyArray()).apply {
            bind(RequestEngine::class, object : RequestEngine {
                override fun registerRoute(route: RouteDefinition) = Unit
                override fun getRoutes() = listOf(route)
            })
            bind(RequestAdmissionGate::class, RequestAdmissionGate { context, _ ->
                context.response.status = HttpStatus.FORBIDDEN
                context.response.json(mapOf("code" to 403))
                false
            })
        }
        val dispatcher = BufferedHttpDispatcher(HttpServerConfig(port = 0)).also { it.bind(ctx) }
        val response = dispatcher.dispatch(BufferedHttpRequest("GET", "/protected", "",
            mapOf("Authorization" to listOf("Bearer invalid")), ByteArray(0)))
        assertEquals(403, response.status) // Authentication without an authenticator would fail differently.
        assertFalse(invoked)
    }

    @Test fun addressIsResolvedOnceForAdmissionAndHandler() = runBlocking {
        var resolved = 0
        val route = RouteDefinition("/public", HttpMethod.GET, allowAnonymous = true,
            handler = object : RouteHandler {
                override suspend fun invoke(context: HttpContext, args: HandlerArgs): Any {
                    assertEquals("192.0.2.1", context.request.clientAddress)
                    return Unit
                }
            })
        val ctx = NetonContext(emptyArray()).apply {
            bind(RequestEngine::class, object : RequestEngine {
                override fun registerRoute(route: RouteDefinition) = Unit
                override fun getRoutes() = listOf(route)
            })
            bind(ClientAddressResolver::class, ClientAddressResolver { resolved++; "192.0.2.1" })
            bind(RequestAdmissionGate::class, RequestAdmissionGate { context, _ ->
                assertEquals("192.0.2.1", context.request.clientAddress)
                true
            })
        }
        val dispatcher = BufferedHttpDispatcher(HttpServerConfig(port = 0)).also { it.bind(ctx) }
        assertEquals(200, dispatcher.dispatch(BufferedHttpRequest("GET", "/public", "", emptyMap(), ByteArray(0))).status)
        assertEquals(1, resolved)
    }

    @Test fun syncRouteHonorsGateAndProtectedRoutes() = runBlocking {
        var called = 0
        val handler = SyncRoute("text/plain") { _, _ -> called++; byteArrayOf(65) }
        val route = RouteDefinition("/sync", HttpMethod.GET, handler)
        fun make(def: RouteDefinition, deny: Boolean = false): BufferedHttpDispatcher {
            val ctx = NetonContext(emptyArray()).apply {
                bind(RequestEngine::class, object : RequestEngine {
                    override fun registerRoute(route: RouteDefinition) = Unit
                    override fun getRoutes() = listOf(def)
                })
                if (deny) bind(RequestAdmissionGate::class, RequestAdmissionGate { context, _ ->
                    context.response.status = HttpStatus.FORBIDDEN
                    false
                })
            }
            return BufferedHttpDispatcher(HttpServerConfig(port = 0)).also { it.bind(ctx) }
        }
        val r = BufferedHttpRequest("GET", "/sync", "", emptyMap(), ByteArray(0))
        assertSame(handler, make(route).synchronous(r.method, r.path))
        assertNull(make(route.copy(requireAuth = true)).synchronous(r.method, r.path))
        assertNull(make(route.copy(freshAuth = true)).synchronous(r.method, r.path))
        assertNull(make(route.copy(permission = "admin")).synchronous(r.method, r.path))
        val denied = make(route, true)
        assertNull(denied.synchronous(r.method, r.path))
        assertEquals(403, denied.dispatch(r).status)
        assertEquals(0, called)
        assertEquals("A", make(route).dispatch(r).body.decodeToString())
        assertEquals(1, called)
    }
}

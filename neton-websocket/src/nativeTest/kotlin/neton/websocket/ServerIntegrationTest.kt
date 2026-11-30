@file:OptIn(neton.websocket.spi.ExperimentalWebSocketEngineApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)
package neton.websocket

import neton.websocket.config.WebSocketConfig

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import neton.core.component.NetonContext
import neton.core.http.adapter.*
import neton.core.interfaces.*
import neton.core.security.DisabledAuthenticationContext
import neton.http.HttpComponent
import neton.http.engine.default.*
import neton.io.bytes.Buffer
import neton.io.core.IoStream
import neton.io.net.*
import neton.websocket.Message
import neton.websocket.client
import neton.openssl.TlsContext
import neton.openssl.PeerIdentity
import neton.tls.tlsConnect
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class ServerIntegrationTest {
    private class Routes : RequestEngine {
        val routes = mutableListOf<RouteDefinition>()
        override fun registerRoute(route: RouteDefinition) { routes += route }
        override fun getRoutes() = routes.toList()
    }
    private suspend fun start(scope: CoroutineScope, config: WebSocketConfig, tls: TlsSettings? = null, inboundPolicy: InboundPolicy = InboundPolicy.BACKPRESSURE, authorization: WebSocketAuthorization? = null, handler: suspend (WebSocketSession) -> Unit): Server {
        val temporary = listen("127.0.0.1", 0)
        val port = temporary.localAddress.port
        temporary.close()
        val adapter = DefaultHttpAdapter(HttpServerConfig(port, host = "127.0.0.1", timeout = 1000, maxConnections = 1, tls = tls),
            DefaultHttpOptions(reactors = 1))
        val ctx = NetonContext(emptyArray())
        val routes = Routes().apply {
            webSocket("/echo/{room}", inboundPolicy = inboundPolicy, continuousAuthentication = authorization != null, handler = handler)
            if (authorization != null) routes[0] = routes[0].copy(requireAuth = true)
        }
        ctx.bind(HttpAdapter::class, adapter)
        ctx.bind(RequestEngine::class, routes)
        ctx.bind(ConfiguredRouteGroups(emptySet()))
        if (authorization != null) {
            val authenticator = object : Authenticator {
                override val name = "socket-test"
                override suspend fun authenticate(context: RequestContext): Identity = object : Identity {
                    override val id = "authenticated-user"
                    override val roles = emptySet<String>()
                    override val permissions = emptySet<String>()
                }
            }
            ctx.bind(WebSocketAuthorization::class, authorization)
            ctx.bind(SecurityConfiguration::class, SecurityConfiguration(true, 1, 0, DisabledAuthenticationContext(), authenticator))
        }
        val component = WebSocketComponent()
        component.init(ctx, config)
        component.prepare(ctx)
        HttpComponent().prepare(ctx)
        val ready = CompletableDeferred<Unit>()
        val job = scope.launch(Dispatchers.Default) { adapter.start(ctx) { ready.complete(Unit) } }
        job.invokeOnCompletion { if (it != null) ready.completeExceptionally(it) }
        withTimeout(10000) { ready.await() }
        return Server(port, adapter, component, ctx, job)
    }
    private class Server(val port: Int, val adapter: DefaultHttpAdapter, val component: WebSocketComponent, val ctx: NetonContext, val job: Job) {
        suspend fun stop() { component.stop(ctx); adapter.stop(); job.join() }
    }
    private fun config() = WebSocketConfig().apply {
        pingIntervalMillis = 0; closeTimeoutMillis = 200; handlerShutdownMillis = 200
    }

    @Test fun lambdaAndHandlerObjectOverloadsRegisterRoutes() {
        val routes = Routes()
        routes.webSocket("/lambda") { it.close() }
        routes.webSocket("/object", WebSocketHandler { it.close() })
        routes.webSocket("/protocol", listOf("chat")) { it.close() }
        assertEquals(3, routes.getRoutes().size)
    }

    @Test fun initialAuthorityMustConfirmBeforeBusinessReceivesPrefetchedData() = runReactor {
        withTimeout(10000) {
            val started = CompletableDeferred<Unit>()
            val authority = CompletableDeferred<Boolean>()
            val handled = CompletableDeferred<Unit>()
            val login = testLogin {
                started.complete(Unit)
                authority.await()
            }
            val server = start(this, config(), authorization = WebSocketAuthorization {
                assertEquals("authenticated-user", it.id)
                login
            }) { session ->
                handled.complete(Unit)
                session.incoming.collect { session.send(it) }
            }
            try {
                val (socket, response) = client("ws://127.0.0.1:${server.port}/echo/auth", connect("127.0.0.1", server.port))
                try {
                    assertEquals(101, response.status.asU16())
                    started.await()
                    socket.send(Message.Text("protected"))
                    assertFalse(handled.isCompleted)
                    authority.complete(true)
                    assertEquals("protected", assertIs<Message.Text>(socket.receive()).text.asString())
                } finally { socket.abort() }
            } finally { server.stop() }
        }
    }

    @Test fun revocationBeforeInitialAuthorityResultNeverOpensDataGate() = runReactor {
        withTimeout(10000) {
            val started = CompletableDeferred<Unit>()
            val revoked = CompletableDeferred<Unit>()
            val handled = CompletableDeferred<Unit>()
            val login = testLogin {
                started.complete(Unit)
                revoked.await()
                false
            }
            val server = start(this, config(), authorization = WebSocketAuthorization { login }) {
                handled.complete(Unit)
            }
            try {
                val (socket, response) = client("ws://127.0.0.1:${server.port}/echo/revoked", connect("127.0.0.1", server.port))
                try {
                    assertEquals(101, response.status.asU16())
                    started.await()
                    socket.send(Message.Text("must not deliver"))
                    revoked.complete(Unit)
                    assertEquals(1008, assertIs<Message.Close>(socket.receive()).frame?.code?.code)
                    assertFalse(handled.isCompleted)
                } finally { socket.abort() }
            } finally { server.stop() }
        }
    }

    @Test fun lateSuccessfulAuthorityCannotOverwriteLocalRevocation() = runReactor {
        withTimeout(10000) {
            val registered = CompletableDeferred<() -> Unit>()
            val checked = CompletableDeferred<Unit>()
            val returnOldResult = CompletableDeferred<Unit>()
            val unregistered = CompletableDeferred<Unit>()
            val handled = CompletableDeferred<Unit>()
            val delegate = testLogin {
                checked.complete(Unit)
                returnOldResult.await()
                true
            }
            val login = object : WebSocketLogin by delegate {
                override suspend fun watchInvalidation(invalidate: () -> Unit): suspend () -> Unit {
                    registered.complete(invalidate)
                    return { unregistered.complete(Unit) }
                }
            }
            val server = start(this, config(), authorization = WebSocketAuthorization { login }) {
                handled.complete(Unit)
            }
            try {
                val (socket, _) = client("ws://127.0.0.1:${server.port}/echo/late", connect("127.0.0.1", server.port))
                try {
                    checked.await()
                    registered.await().invoke()
                    returnOldResult.complete(Unit)
                    socket.send(Message.Text("must not deliver"))
                    assertEquals(1008, assertIs<Message.Close>(socket.receive()).frame?.code?.code)
                    assertFalse(handled.isCompleted)
                } finally { socket.abort() }
                unregistered.await()
            } finally { server.stop() }
        }
    }

    @Test fun fixedCredentialEndsWithPolicyCloseWithoutAShortBudgetAuthorityRead() = runReactor {
        withTimeout(10000) {
            val login = object : WebSocketLogin {
                override val credentialExpiresAt = Clock.System.now() + 2.seconds
                override val absoluteExpiresAt = credentialExpiresAt + 60.seconds
                override suspend fun check(initial: Boolean): WebSocketLoginStatus {
                    check(initial) { "A fresh session already covers the fixed credential deadline" }
                    return WebSocketLoginStatus(60.seconds, Duration.ZERO, absoluteExpiresAt)
                }
            }
            val handling = CompletableDeferred<Unit>()
            val server = start(this, config(), authorization = WebSocketAuthorization { login }) {
                handling.complete(Unit)
                awaitCancellation()
            }
            try {
                val (socket, _) = client("ws://127.0.0.1:${server.port}/echo/fixed", connect("127.0.0.1", server.port))
                try {
                    handling.await()
                    assertEquals(1008, assertIs<Message.Close>(socket.receive()).frame?.code?.code)
                } finally { socket.abort() }
            } finally { server.stop() }
        }
    }

    @Test fun authorityFailureBeforeTheFixedDeadlineDoesNotAuthorizeTheHandler() = runReactor {
        withTimeout(10000) {
            val login = testLogin { error("authority unavailable") }
            val handled = CompletableDeferred<Unit>()
            val server = start(this, config(), authorization = WebSocketAuthorization { login }) {
                handled.complete(Unit)
            }
            try {
                val (socket, _) = client("ws://127.0.0.1:${server.port}/echo/unavailable", connect("127.0.0.1", server.port))
                try {
                    assertEquals(1013, assertIs<Message.Close>(socket.receive()).frame?.code?.code)
                    assertFalse(handled.isCompleted)
                } finally { socket.abort() }
            } finally { server.stop() }
        }
    }

    private fun testLogin(valid: suspend () -> Boolean): WebSocketLogin = object : WebSocketLogin {
        override val credentialExpiresAt = Clock.System.now() + 60.seconds
        override val absoluteExpiresAt = credentialExpiresAt
        override suspend fun check(initial: Boolean): WebSocketLoginStatus? =
            if (valid()) WebSocketLoginStatus(60.seconds, Duration.ZERO, absoluteExpiresAt) else null
    }

    @Test fun verifiedTlsUpgradeEcho() = runReactor {
        withTimeout(15000) {
            val identity = websocketTestIdentity()
            val cert = websocketTempFile("cert", identity.first)
            val key = websocketTempFile("key", identity.second)
            try {
                val server = start(this, config(), TlsSettings(cert, key)) { session ->
                    session.incoming.collect { session.send(it) }
                }
                val trust = TlsContext(false, identity.first, alpnProtocols = listOf("http/1.1"))
                try {
                    val stream = tlsConnect(connect("127.0.0.1", server.port), trust, PeerIdentity.Ip("127.0.0.1"))
                    val (socket, response) = client("wss://127.0.0.1:${server.port}/echo/tls", stream)
                    try {
                        assertEquals(101, response.status.asU16())
                        socket.send(Message.Text("secure"))
                        assertEquals("secure", assertIs<Message.Text>(socket.receive()).text.asString())
                    } finally { socket.abort() }
                } finally { trust.close(); server.stop() }
            } finally { platform.posix.unlink(cert); platform.posix.unlink(key) }
        }
    }

    @Test fun pushOnlyRejectsDataWithPolicyClose() = runReactor {
        withTimeout(10000) {
            val server = start(this, config(), inboundPolicy = InboundPolicy.REJECT_DATA) { awaitCancellation() }
            try {
                val (socket, _) = client("ws://127.0.0.1:${server.port}/echo/push", connect("127.0.0.1", server.port))
                try {
                    socket.send(Message.Text("not allowed"))
                    assertEquals(1008, assertIs<Message.Close>(socket.receive()).frame?.code?.code)
                } finally { socket.abort() }
            } finally { server.stop() }
        }
    }

    @Test fun discardPolicyStillAnswersControlFrames() = runReactor {
        withTimeout(10000) {
            val server = start(this, config(), inboundPolicy = InboundPolicy.DISCARD_DATA) { awaitCancellation() }
            try {
                val (socket, _) = client("ws://127.0.0.1:${server.port}/echo/push", connect("127.0.0.1", server.port))
                try {
                    repeat(100) { socket.send(Message.Text("discard me")) }
                    socket.send(Message.Ping(neton.io.bytes.Bytes.wrap(byteArrayOf(3))))
                    assertContentEquals(byteArrayOf(3), assertIs<Message.Pong>(socket.receive()).data.toByteArray())
                    socket.close()
                    assertIs<Message.Close>(socket.receive())
                } finally { socket.abort() }
            } finally { server.stop() }
        }
    }

    @Test fun realUpgradeEchoAndHttpQuotaReleased() = runReactor {
        withTimeout(15000) {
            val server = start(this, config()) { session ->
                session.incoming.collect { message ->
                    when (message) {
                        is WebSocketMessage.Text -> session.send(session.handshake.pathParam("room") + ":" + message.value)
                        is WebSocketMessage.Binary -> session.send(message)
                    }
                }
            }
            try {
                val (one, response) = client("ws://127.0.0.1:${server.port}/echo/a", connect("127.0.0.1", server.port))
                assertEquals(101, response.status.asU16())
                // HTTP maxConnections is one, but upgraded sessions must no longer hold that request slot.
                val (two, _) = client("ws://127.0.0.1:${server.port}/echo/b", connect("127.0.0.1", server.port))
                try {
                    one.send(Message.Text("hello"))
                    assertEquals("a:hello", assertIs<Message.Text>(one.receive()).text.asString())
                    two.send(Message.Binary(neton.io.bytes.Bytes.wrap(byteArrayOf(1, 2))))
                    assertContentEquals(byteArrayOf(1, 2), assertIs<Message.Binary>(two.receive()).data.toByteArray())
                    val stopping = async { server.component.stop(server.ctx) }
                    assertEquals(1001, assertIs<Message.Close>(one.receive()).frame?.code?.code)
                    assertEquals(1001, assertIs<Message.Close>(two.receive()).frame?.code?.code)
                    stopping.await()
                } finally { one.abort(); two.abort() }
            } finally { server.stop() }
        }
    }

    @Test fun originRejectedAndMissingUpgradeReturns426() = runReactor {
        withTimeout(15000) {
            val server = start(this, config()) { error("must not run") }
            try {
                val rejected = request(server.port, "Origin: https://evil.example\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
                assertTrue(rejected.startsWith("HTTP/1.1 403"), rejected)
                assertTrue(request(server.port, "Connection: close\r\n").startsWith("HTTP/1.1 426"))
            } finally { server.stop() }
        }
    }

    @Test fun prefetchedFirstFrameAndHandlerReturnClose() = runReactor {
        withTimeout(15000) {
            val received = CompletableDeferred<String>()
            val server = start(this, config()) { session ->
                session.incoming.collect { msg ->
                    received.complete(assertIs<WebSocketMessage.Text>(msg).value)
                    session.close()
                }
            }
            val stream = connect("127.0.0.1", server.port)
            try {
                val data = Buffer()
                data.writeBytes(("GET /echo/x HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n").encodeToByteArray())
                data.writeBytes(byteArrayOf(0x81.toByte(), 0x81.toByte(), 0, 0, 0, 0, 120))
                while (!data.isEmpty) stream.write(data)
                stream.flush()
                assertEquals("x", received.await())
            } finally { stream.close(); server.stop() }
        }
    }

    private suspend fun request(port: Int, headers: String): String {
        val stream = connect("127.0.0.1", port)
        try {
            val out = Buffer()
            out.writeBytes("GET /echo/a HTTP/1.1\r\nHost: localhost\r\n${headers}\r\n".encodeToByteArray())
            while (!out.isEmpty) stream.write(out)
            stream.flush()
            val input = Buffer()
            while (!input.peekAll().decodeToString().contains("\r\n\r\n")) {
                if (stream.read(input) < 0) break
            }
            return input.readAll().decodeToString()
        } finally { stream.close() }
    }
}

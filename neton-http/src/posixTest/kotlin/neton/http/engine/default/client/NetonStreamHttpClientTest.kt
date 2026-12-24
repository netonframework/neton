package neton.http.engine.default.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpAttemptOverloaded
import neton.http.client.DiscoveredHttpClient
import neton.http.client.ServiceDiscoveryDenied
import neton.http.client.ServiceAddressesUnavailable
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientConfig
import neton.http.client.HttpClientError
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientProvider
import neton.http.client.IpAddress
import neton.http.client.IpNetwork
import neton.http.client.HttpClientStreamChunk
import neton.http.client.OutboundAddressPolicy
import neton.http.client.ReliableHttpCalls
import neton.http.client.ServiceAddressDirectory
import neton.http.client.TargetRejection
import neton.http.client.dnsServiceAddresses
import neton.http.client.staticServiceAddresses
import neton.http.engine.default.TestIdentity
import neton.http.engine.default.clientTls
import neton.http.engine.default.testIdentity
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** The built-in client beyond the shared suite: TLS + ALPN, the CONNECT proxy, Host rules, the per-host limit. */
class NetonStreamHttpClientTest {

    private val identity: TestIdentity by lazy { testIdentity() }

    private fun client(alpn: List<String> = listOf("h2", "http/1.1"), block: HttpClientConfig.() -> Unit = {}): HttpClient =
        HttpClient.createWith({ NetonStreamHttpClient(it, clientTls(identity, alpn)) }, block)

    private fun get(url: String, headers: HttpHeaders = HttpHeaders.EMPTY) =
        HttpClientRequest(method = HttpClientMethod.Get, url = url, headers = headers)

    @Test
    fun attemptRejectionDoesNotSendAnHttpRequest() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val origin = TestOrigin.start(identity, alpn = listOf("http/1.1")) {
            release.await()
            200 to ByteArray(0)
        }
        val client = client(alpn = listOf("http/1.1"))
        try {
            withTimeout(20_000) {
                val calls = ReliableHttpCalls(client, 10_000, 8_000, 2, maxAttempts = 3, maxInFlightAttempts = 1)
                val base = "https://localhost:${origin.port}"
                val first = async { calls.request(get("$base/held")) }
                try {
                    assertEquals("/held", origin.seen.receive().path)
                    assertFailsWith<HttpAttemptOverloaded> { calls.request(get("$base/rejected")) }
                } finally {
                    release.complete(Unit)
                }
                assertEquals(200, first.await().statusCode)
                assertEquals(200, calls.request(get("$base/after")).statusCode)
                assertEquals("/after", origin.seen.receive().path)
                assertTrue(origin.seen.tryReceive().isFailure)
            }
        } finally {
            release.complete(Unit)
            client.close()
            origin.stop()
        }
    }

    @Test
    fun reliableGetReturnsRedirectWithoutContactingItsLocation() = runBlocking {
        val protocols = listOf("http/1.1")
        val target = TestOrigin.start(identity, protocols)
        try {
            val location = "https://localhost:${target.port}/destination"
            val origin = TestOrigin.start(identity, protocols, responseHeaders = listOf("location" to location)) {
                307 to ByteArray(0)
            }
            try {
                val http = client(protocols)
                try {
                    val calls = ReliableHttpCalls(http, 10_000, 4_000, 1, maxAttempts = 3, backoffMillis = 0)
                    val response = calls.request(get("https://localhost:${origin.port}/redirect"))
                    assertEquals(307, response.statusCode)
                    assertEquals(location, response.headers["location"])
                    assertEquals("/redirect", origin.seen.tryReceive().getOrThrow().path)
                    assertTrue(origin.seen.tryReceive().isFailure)
                    assertTrue(target.seen.tryReceive().isFailure)
                } finally { http.close() }
            } finally { origin.stop() }
        } finally { target.stop() }
    }

    @Test
    fun processedPostWithLostResponseIsNotReplayedAndReleasesAdmission() = runBlocking {
        val protocols = listOf("http/1.1")
        val applied = CompletableDeferred<String>()
        val origin = TestOrigin.start(identity, protocols) { request ->
            if (request.path == "/write") {
                applied.complete(request.body.decodeToString())
                error("Close the origin connection after applying the write and before replying")
            }
            200 to ByteArray(0)
        }
        try {
            val http = client(protocols)
            try {
                val base = "https://localhost:${origin.port}"
                val calls = ReliableHttpCalls(http, 10_000, 4_000, 1,
                    maxAttempts = 3, backoffMillis = 0, maxInFlightAttempts = 1)
                val failure = assertFailsWith<HttpClientException> {
                    calls.request(HttpClientRequest(HttpClientMethod.Post, "$base/write",
                        body = HttpClientBody.Text("value", "text/plain")))
                }
                assertIs<HttpClientError.Network>(failure.error)
                assertEquals("value", withTimeout(5_000) { applied.await() })
                assertEquals(200, calls.request(get("$base/probe")).statusCode)
                assertEquals("/write", origin.seen.tryReceive().getOrThrow().path)
                assertEquals("/probe", origin.seen.tryReceive().getOrThrow().path)
                assertTrue(origin.seen.tryReceive().isFailure)
            } finally { http.close() }
        } finally { origin.stop() }
    }

    @Test
    fun discoveredServiceRetriesOverRealTlsWithoutChangingItsAuthority() = runBlocking {
        val origin = TestOrigin.start(identity, alpn = listOf("http/1.1")) { 503 to ByteArray(0) }
        val directory = ServiceAddressDirectory(dnsServiceAddresses("localhost"), freshness = 30.seconds)
        val client = client {
            addressPolicy = OutboundAddressPolicy(allowedHosts = setOf("localhost"))
            hostResolver = directory.resolverFor("localhost")
        }
        try {
            withTimeout(20_000) {
                val calls = ReliableHttpCalls(client, 10_000, 4_000, 1, maxAttempts = 2, backoffMillis = 0)
                assertEquals(503, calls.request(get("https://localhost:${origin.port}/service")).statusCode)
                repeat(2) { assertEquals(listOf("localhost:${origin.port}"), origin.seen.receive().all("host")) }
                assertEquals(1L, directory.snapshot().generation)
            }
        } finally {
            client.close()
            origin.stop()
        }
    }

    @Test
    fun switchingDiscoveredNodesRechecksTheAddressPolicyAndStopsOnRejection() = runBlocking {
        val protocols = listOf("http/1.1")
        val allowed = TestOrigin.start(identity, protocols) { request ->
            (if (request.path == "/retry") 503 else 200) to ByteArray(0)
        }
        try {
            val denied = TestOrigin.startBound("::1", allowed.port, identity, protocols) { 200 to ByteArray(0) }
            try {
                val base = "https://localhost:${allowed.port}"
                val directory = ServiceAddressDirectory(staticServiceAddresses(
                    IpAddress.parse("127.0.0.1")!!, IpAddress.parse("::1")!!), 30.seconds)
                val policy = OutboundAddressPolicy(allowedPorts = setOf(allowed.port),
                    allowedNetworks = listOf(IpNetwork.parse("127.0.0.1/32")))
                val upstream = DiscoveredHttpClient(base, directory, HttpClientProvider { client(protocols, it) }, policy)
                try {
                    val calls = ReliableHttpCalls(upstream, 10_000, 4_000, 1,
                        maxAttempts = 3, backoffMillis = 0, maxInFlightAttempts = 1)
                    val failure = assertFailsWith<HttpClientException> { calls.request(get("$base/retry")) }
                    assertEquals(TargetRejection.ADDRESS, assertIs<HttpClientError.TargetRejected>(failure.error).reason)
                    assertEquals("/retry", allowed.seen.tryReceive().getOrThrow().path)
                    assertTrue(allowed.seen.tryReceive().isFailure)
                    assertTrue(denied.seen.tryReceive().isFailure)

                    assertEquals(200, calls.request(get("$base/probe")).statusCode)
                    assertEquals("/probe", allowed.seen.tryReceive().getOrThrow().path)
                    assertTrue(denied.seen.tryReceive().isFailure)
                } finally { upstream.close() }
            } finally { denied.stop() }
        } finally { allowed.stop() }
    }

    @Test
    fun slowDiscoveredNodeTimesOutBeforeRetryingTheSecondTlsNode() = runBlocking {
        val protocols = listOf("http/1.1")
        val slow = TestOrigin.start(identity, protocols) { awaitCancellation() }
        try {
            val healthy = TestOrigin.startBound("::1", slow.port, identity, protocols) {
                200 to "healthy".encodeToByteArray()
            }
            try {
                val base = "https://localhost:${slow.port}"
                val directory = ServiceAddressDirectory(staticServiceAddresses(
                    IpAddress.parse("127.0.0.1")!!, IpAddress.parse("::1")!!), 30.seconds)
                val upstream = DiscoveredHttpClient(base, directory,
                    HttpClientProvider { client(protocols, it) }, OutboundAddressPolicy(allowedHosts = setOf("localhost")))
                try {
                    val path = "/slow-failover"
                    val calls = ReliableHttpCalls(upstream, 8_000, 2_000, 1,
                        maxAttempts = 2, backoffMillis = 0, maxInFlightAttempts = 1)
                    val response = calls.request(get("$base$path"))
                    assertEquals(200, response.statusCode)
                    assertEquals("healthy", response.body)
                    assertEquals(path, slow.seen.tryReceive().getOrThrow().path)
                    val retried = healthy.seen.tryReceive().getOrThrow()
                    assertEquals(path, retried.path)
                    assertEquals(listOf("localhost:${slow.port}"), retried.all("host"))
                    assertTrue(slow.seen.tryReceive().isFailure)
                    assertTrue(healthy.seen.tryReceive().isFailure)
                } finally { upstream.close() }
            } finally { healthy.stop() }
        } finally { slow.stop() }
    }

    @Test
    fun switchingDiscoveredNodesDoesNotInheritTheFirstNodesTlsIdentity() = runBlocking {
        val protocols = listOf("http/1.1")
        val trusted = TestOrigin.start(identity, protocols) { 503 to ByteArray(0) }
        try {
            val otherIdentity = testIdentity()
            val untrusted = TestOrigin.startBound("::1", trusted.port, otherIdentity, protocols) {
                200 to "reachable".encodeToByteArray()
            }
            try {
                val base = "https://localhost:${trusted.port}"
                val alternate = IpAddress.parse("::1")!!
                val directory = ServiceAddressDirectory(staticServiceAddresses(IpAddress.parse("127.0.0.1")!!, alternate), 30.seconds)
                val upstream = DiscoveredHttpClient(base, directory, HttpClientProvider { client(protocols, it) },
                    OutboundAddressPolicy(allowedHosts = setOf("localhost")))
                try {
                    val calls = ReliableHttpCalls(upstream, 10_000, 4_000, 1,
                        maxAttempts = 3, backoffMillis = 0, maxInFlightAttempts = 1)
                    val failure = assertFailsWith<HttpClientException> { calls.request(get("$base/retry")) }
                    val network = assertIs<HttpClientError.Network>(failure.error)
                    assertTrue(network.message.contains("certif", ignoreCase = true), network.message)
                    assertEquals("/retry", trusted.seen.tryReceive().getOrThrow().path)
                    assertTrue(trusted.seen.tryReceive().isFailure)
                    assertTrue(untrusted.seen.tryReceive().isFailure)
                } finally { upstream.close() }

                // Both certificates have the correct hostname; explicit trust is what changes the outcome.
                val probe = HttpClient.createWith({ NetonStreamHttpClient(it, clientTls(otherIdentity, protocols)) }) {
                    addressPolicy = OutboundAddressPolicy(allowedHosts = setOf("localhost"))
                    hostResolver = ServiceAddressDirectory(staticServiceAddresses(alternate), 30.seconds).resolverFor("localhost")
                }
                try {
                    assertEquals("reachable", probe.request(get("$base/probe")).body)
                    assertEquals("/probe", untrusted.seen.tryReceive().getOrThrow().path)
                } finally { probe.close() }
            } finally { untrusted.stop() }
        } finally { trusted.stop() }
    }

    @Test
    fun oneRetryOwnerBoundsUpstreamRequestsAcrossTwoTlsHops() = runBlocking {
        val protocols = listOf("http/1.1")
        val first = TestOrigin.start(identity, protocols) { 503 to ByteArray(0) }
        try {
            val second = TestOrigin.startBound("::1", first.port, identity, protocols) { 503 to ByteArray(0) }
            try {
                val upstreamOrigin = "https://localhost:${first.port}"
                val policy = OutboundAddressPolicy(allowedHosts = setOf("localhost"))
                val downstream = client(protocols)
                try {
                    withTimeout(25_000) {
                        for ((clientAttempts, gatewayAttempts) in listOf(3 to 1, 1 to 3, 1 to 1)) {
                            val directory = ServiceAddressDirectory(staticServiceAddresses(
                                IpAddress.parse("127.0.0.1")!!, IpAddress.parse("::1")!!), 30.seconds)
                            val upstream = DiscoveredHttpClient(upstreamOrigin, directory,
                                HttpClientProvider { client(protocols, it) }, policy)
                            try {
                                val gatewayCalls = ReliableHttpCalls(upstream, 8_000, 2_000, 2,
                                    maxAttempts = gatewayAttempts, backoffMillis = 0, maxInFlightAttempts = 1)
                                val gateway = TestOrigin.start(identity, protocols) { req ->
                                    val response = gatewayCalls.request(get("$upstreamOrigin${req.path}"))
                                    response.statusCode to ByteArray(0)
                                }
                                try {
                                    val calls = ReliableHttpCalls(downstream, 10_000, 6_000, 2,
                                        maxAttempts = clientAttempts, backoffMillis = 0, maxInFlightAttempts = 1)
                                    val path = "/owner-$clientAttempts-$gatewayAttempts"
                                    assertEquals(503, calls.request(get("https://localhost:${gateway.port}$path")).statusCode)
                                    repeat(clientAttempts) { assertEquals(path, gateway.seen.receive().path) }
                                    val expected = maxOf(clientAttempts, gatewayAttempts)
                                    repeat((expected + 1) / 2) {
                                        val req = first.seen.receive()
                                        assertEquals(path, req.path)
                                        assertEquals(listOf("localhost:${first.port}"), req.all("host"))
                                    }
                                    repeat(expected / 2) {
                                        val req = second.seen.receive()
                                        assertEquals(path, req.path)
                                        assertEquals(listOf("localhost:${first.port}"), req.all("host"))
                                    }
                                    assertTrue(gateway.seen.tryReceive().isFailure)
                                    assertTrue(first.seen.tryReceive().isFailure)
                                    assertTrue(second.seen.tryReceive().isFailure)
                                } finally { gateway.stop() }
                            } finally { upstream.close() }
                        }
                    }
                } finally { downstream.close() }
            } finally { second.stop() }
        } finally { first.stop() }
    }

    @Test
    fun nodePoolDialsOnlyTheAssignedAddressAndKeepsTheTlsIdentity() = runBlocking {
        val origin = TestOrigin.start(identity, alpn = listOf("http/1.1"))
        val directory = ServiceAddressDirectory(staticServiceAddresses(IpAddress.parse("127.0.0.1")!!), 30.seconds)
        val base = "https://localhost:${origin.port}"
        val client = DiscoveredHttpClient(base, directory, HttpClientProvider { client(block = it) },
            OutboundAddressPolicy(allowedHosts = setOf("localhost")))
        try {
            withTimeout(20_000) {
                repeat(2) {
                    assertEquals(200, client.request(get("$base/service")).statusCode)
                    assertEquals(listOf("localhost:${origin.port}"), origin.seen.receive().all("host"))
                }
            }
        } finally {
            client.close()
            origin.stop()
        }
    }

    @Test
    fun warmTlsPoolCannotBypassDenialEmptyOrStaleExpiry() = runBlocking {
        val origin = TestOrigin.start(identity, alpn = listOf("http/1.1"))
        val clock = TestTimeSource()
        val available = listOf(IpAddress.parse("127.0.0.1")!!)
        var resolve: () -> List<IpAddress> = { available }
        val directory = ServiceAddressDirectory({ resolve() }, 1.seconds, 2.seconds, 1.seconds, 1.seconds, clock)
        val base = "https://localhost:${origin.port}"
        val service = DiscoveredHttpClient(base, directory, HttpClientProvider { client(block = it) },
            OutboundAddressPolicy(allowedHosts = setOf("localhost")))
        try {
            withTimeout(20_000) {
                suspend fun accepted(path: String) {
                    assertEquals(200, service.request(get("$base$path")).statusCode)
                    assertEquals(path, origin.seen.receive().path)
                }
                accepted("/prime")
                resolve = { error("partition") }
                clock += 1.seconds
                accepted("/within-grace")
                assertTrue(directory.status().stale)
                clock += 2.seconds
                assertFailsWith<ServiceAddressesUnavailable> { service.request(get("$base/expired")) }
                assertTrue(directory.status().expired)
                resolve = { available }
                clock += 1.seconds
                accepted("/recovered")
                resolve = { throw ServiceDiscoveryDenied() }
                clock += 1.seconds
                assertFailsWith<ServiceDiscoveryDenied> { service.request(get("$base/denied")) }
                resolve = { error("partition") }
                clock += 1.seconds
                assertFailsWith<ServiceDiscoveryDenied> { service.request(get("$base/still-denied")) }
                resolve = { emptyList() }
                clock += 1.seconds
                assertFailsWith<ServiceAddressesUnavailable> { service.request(get("$base/empty")) }
                assertFalse(directory.status().denied)
                resolve = { available }
                clock += 1.seconds
                accepted("/restored")
                assertTrue(origin.seen.tryReceive().isFailure)
            }
        } finally {
            service.close()
            origin.stop()
        }
    }

    @Test
    fun liveAddressWithdrawalPreservesOnlyTheAlreadyAdmittedRequest() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val old = TestOrigin.startBound("127.0.0.1", 0, identity, listOf("http/1.1")) {
            release.await()
            200 to "old".encodeToByteArray()
        }
        try {
            val replacement = TestOrigin.startBound("::1", old.port, identity, listOf("http/1.1")) {
                200 to "new".encodeToByteArray()
            }
            val clock = TestTimeSource()
            var published = listOf(IpAddress.parse("127.0.0.1")!!)
            val directory = ServiceAddressDirectory({ published }, 1.seconds, 0.seconds, 1.seconds, 1.seconds, clock)
            val base = "https://localhost:${old.port}"
            val service = DiscoveredHttpClient(base, directory, HttpClientProvider { client(block = it) },
                OutboundAddressPolicy(allowedHosts = setOf("localhost")))
            try {
                withTimeout(20_000) {
                    val pending = async { service.request(get("$base/held")) }
                    try {
                        assertEquals("/held", old.seen.receive().path)
                        published = listOf(IpAddress.parse("::1")!!)
                        clock += 1.seconds
                        service.refresh()
                        assertEquals("new", service.request(get("$base/next")).body)
                        assertEquals("/next", replacement.seen.receive().path)
                        assertTrue(!pending.isCompleted)
                    } finally {
                        release.complete(Unit)
                    }
                    assertEquals("old", pending.await().body)
                    assertTrue(old.seen.tryReceive().isFailure)
                }
            } finally {
                release.complete(Unit)
                service.close()
                replacement.stop()
            }
        } finally { old.stop() }
    }

    @Test
    fun http1OverTlsSendsTheUrlAuthorityAsHost() = runBlocking {
        val origin = TestOrigin.start(identity, alpn = listOf("http/1.1"))
        val client = client()
        try {
            val response = withTimeout(20_000) {
                client.request(get("https://127.0.0.1:${origin.port}/a?b=1", HttpHeaders.of("Host" to "spoofed.example")))
            }
            assertEquals(200, response.statusCode)
            val seen = origin.seen.receive()
            assertEquals("HTTP/1.1", seen.version)
            assertEquals(listOf("127.0.0.1:${origin.port}"), seen.all("host"))
            assertEquals("/a?b=1", seen.path)
        } finally {
            client.close()
            origin.stop()
        }
    }

    @Test
    fun streamOverHttp2EmitsStartBytesEnd() = runBlocking {
        val origin = TestOrigin.start(identity) { 200 to "data: hello\n\n".encodeToByteArray() }
        val client = client()
        try {
            val chunks = withTimeout(20_000) {
                client.stream(HttpClientRequest(HttpClientMethod.Post, "https://127.0.0.1:${origin.port}/sse")).toList()
            }
            assertEquals(200, (chunks.first() as HttpClientStreamChunk.Start).statusCode)
            assertTrue(chunks.last() is HttpClientStreamChunk.End)
            val body = chunks.filterIsInstance<HttpClientStreamChunk.Bytes>().fold(ByteArray(0)) { a, c -> a + c.bytes }
            assertEquals("data: hello\n\n", body.decodeToString())
            assertEquals("HTTP/2.0", origin.seen.receive().version)
        } finally {
            client.close()
            origin.stop()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun httpsThroughProxyUsesAConnectTunnel() = runBlocking {
        val origin = TestOrigin.start(identity) { 200 to "tunnelled".encodeToByteArray() }
        val proxy = ConnectProxy.start()
        val client = client { proxyUrl = "http://user:p%40ss@127.0.0.1:${proxy.port}" }
        try {
            val response = withTimeout(20_000) { client.request(get("https://127.0.0.1:${origin.port}/through")) }
            assertEquals("tunnelled", response.body)
            val head = proxy.heads.receive()
            assertTrue(head.startsWith("CONNECT 127.0.0.1:${origin.port} HTTP/1.1\r\n"), "proxy saw: $head")
            val expected = "Basic " + Base64.encode("user:p@ss".encodeToByteArray())
            assertTrue("Proxy-Authorization: $expected\r\n" in head, "proxy credentials missing: $head")
            // TLS end to end through the tunnel: ALPN still reaches the origin.
            val seen = origin.seen.receive()
            assertEquals("HTTP/2.0", seen.version)
            assertTrue(seen.all("host").isEmpty())
            assertTrue(seen.all("proxy-authorization").isEmpty(), "proxy credentials leaked to the origin")
        } finally {
            client.close()
            proxy.stop()
            origin.stop()
        }
    }

    @Test
    fun proxyRefusingConnectIsANetworkError() = runBlocking {
        // A plain origin that answers CONNECT with 405 plays a proxy that refuses.
        val notAProxy = TestOrigin.start(null) { 405 to ByteArray(0) }
        val client = client { proxyUrl = "http://127.0.0.1:${notAProxy.port}" }
        try {
            val error = expectFailure { client.request(get("https://example.invalid/")) }
            assertTrue(error is HttpClientError.Network && "CONNECT" in error.message, "got $error")
        } finally {
            client.close()
            notAProxy.stop()
        }
    }

    @Test
    fun untrustedCertificateIsANetworkError() = runBlocking {
        val origin = TestOrigin.start(identity)
        // The system trust store, which does not know the test CA.
        val client = HttpClient.createWith({ NetonStreamHttpClient(it) })
        try {
            val error = expectFailure { client.request(get("https://127.0.0.1:${origin.port}/")) }
            assertTrue(error is HttpClientError.Network, "got $error")
        } finally {
            client.close()
            origin.stop()
        }
    }

    @Test
    fun maxConnectionsPerHostRejectsInsteadOfQueueing() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val origin = TestOrigin.start(null) { seen ->
            if (seen.path == "/slow") release.await()
            200 to seen.path.encodeToByteArray()
        }
        val client = HttpClient.createWith({ NetonStreamHttpClient(it) }) { maxConnectionsPerHost = 1 }
        try {
            val base = "http://127.0.0.1:${origin.port}"
            val slow = async { client.request(get("$base/slow")) }
            origin.seen.receive() // the slow request holds the only connection
            val error = expectFailure { client.request(get("$base/second")) }
            assertTrue(error is HttpClientError.Network && "maxConnectionsPerHost" in error.message, "got $error")
            release.complete(Unit)
            assertEquals("/slow", slow.await().body)
            // The connection went back to the pool: the next request reuses it.
            assertEquals("/third", client.request(get("$base/third")).body)
        } finally {
            client.close()
            origin.stop()
        }
    }

    @Test
    fun concurrentCallersOnManyThreadsShareOneHttp2Connection() = runBlocking {
        val origin = TestOrigin.start(identity) { seen -> 200 to seen.path.encodeToByteArray() }
        val client = client()
        try {
            val bodies = withContext(Dispatchers.Default) {
                (1..64).map { i -> async { client.request(get("https://127.0.0.1:${origin.port}/$i")).body } }.awaitAll()
            }
            assertEquals((1..64).map { "/$it" }, bodies)
        } finally {
            client.close()
            origin.stop()
        }
    }

    @Test
    fun closeDuringAStreamFailsTheCollectorInsteadOfHangingIt() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val origin = TestOrigin.start(null) { gate.await(); 200 to ByteArray(0) }
        val client = HttpClient.createWith({ NetonStreamHttpClient(it) })
        try {
            val collecting = async { runCatching { client.stream(get("http://127.0.0.1:${origin.port}/hang")).toList() } }
            origin.seen.receive()
            client.close()
            val result = withTimeout(10_000) { collecting.await() }
            val e = result.exceptionOrNull() as? HttpClientException ?: fail("expected HttpClientException, got $result")
            assertTrue("closed" in e.error.message, "got ${e.error}")
        } finally {
            gate.complete(Unit)
            origin.stop()
        }
    }

    private suspend fun expectFailure(block: suspend () -> Unit): HttpClientError {
        try {
            withTimeout(20_000) { block() }
        } catch (e: HttpClientException) {
            return e.error
        }
        fail("expected HttpClientException")
    }
}

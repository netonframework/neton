package neton.http.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import neton.core.http.HttpHeaders
import neton.http.testkit.ScriptedHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class ServiceCallsTest {
    @Test fun ordinaryClientsShareBudgetAndLifecycle() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val engine = ScriptedHttpClient().on(HttpClientMethod.Get, URL) {
            entered.complete(Unit)
            resume.await()
            HttpClientResponse(200, HttpHeaders.EMPTY, "1")
        }
        val clients = ServiceClients()
        val endpoint = clients.service("orders", URL, staticServiceAddresses(IpAddress.parse("192.0.2.1")!!),
            maxInFlight = 1, provider = HttpClientProvider { engine })
        assertFailsWith<IllegalStateException> { clients.service("orders", URL) }
        assertFailsWith<IllegalStateException> { clients.endpoint("missing") }
        try {
            val request = async { endpoint.get<Int>("/orders") }
            entered.await()
            assertFailsWith<HttpCallOverloaded> {
                clients.endpoint("orders").get<Int>("/other")
            }
            resume.complete(Unit)
            assertEquals(1, request.await())
        } finally {
            resume.complete(Unit)
            clients.close()
        }
        assertTrue(engine.isClosed)
        assertEquals(1, engine.recorded.size)
    }

    @Test fun encodeEachServiceParameterOnce() {
        assertEquals("A%20B%3F%23", ServiceEndpoint.segment("A B?#"))
        for (value in listOf("", "..", "a/b", "%2f", "a\\b")) {
            assertFailsWith<IllegalArgumentException> { ServiceEndpoint.segment(value) }
        }
    }

    @Test fun serviceEndpointRejectsBadPathsAndResponses() = runBlocking<Unit> {
        val directory = ServiceAddressDirectory(staticServiceAddresses(IpAddress.parse("192.0.2.1")!!), 5.seconds)
        val client = DiscoveredHttpClient(URL, directory, HttpClientProvider {
            ScriptedHttpClient()
                .on(HttpClientMethod.Get, "$URL/missing") { response(404) }
                .on(HttpClientMethod.Get, "$URL/bad") { response(200) }
        }, OutboundAddressPolicy())
        try {
            val endpoint = ServiceEndpoint("orders", client, 1000, 500, 2)
            assertFailsWith<IllegalArgumentException> { endpoint.get<Int>("//other") }
            assertIs<HttpClientError.Http>(assertFailsWith<HttpClientException> { endpoint.get<Int>("/missing") }.error)
            assertFailsWith<IllegalArgumentException> { endpoint.get<Int>("/bad") }
        } finally { client.close() }
    }

    @Test fun removalStopsNewAdmissionBeforeTheOldPoolDrains() = runBlocking<Unit> {
        val a = IpAddress.parse("192.0.2.1")!!
        val b = IpAddress.parse("192.0.2.2")!!
        val clock = TestTimeSource()
        var published = listOf(a)
        val directory = ServiceAddressDirectory({ published }, 1.seconds, 0.seconds, 1.seconds, 5.seconds, clock)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val client = DiscoveredHttpClient(URL, directory, HttpClientProvider { configure ->
            val resolver = HttpClientConfig().apply(configure).hostResolver!!
            val base = ScriptedHttpClient().on(HttpClientMethod.Get, URL) {
                val address = resolver.resolve("service.test").single()
                if (address == a) {
                    entered.complete(Unit)
                    release.await()
                }
                response(if (address == a) 201 else 202)
            }
            object : HttpClient by base {
                override suspend fun close() {
                    base.close()
                    if (resolver.resolve("service.test").single() == a) closed.complete(Unit)
                }
            }
        }, OutboundAddressPolicy(), drainMillis = 10_000)
        try {
            val request = HttpClientRequest(HttpClientMethod.Get, "$URL/orders")
            val old = async { client.request(request) }
            entered.await()
            published = listOf(b)
            clock += 1.seconds
            assertEquals(202, client.request(request).statusCode)
            assertFalse(closed.isCompleted)
            release.complete(Unit)
            assertEquals(201, old.await().statusCode)
            withTimeout(5_000) { closed.await() }
            published = emptyList()
            clock += 1.seconds
            client.refresh()
            assertFailsWith<ServiceAddressesUnavailable> { client.request(request) }
        } finally {
            release.complete(Unit)
            client.close()
        }
    }

    @Test fun anOverdueRetiredPoolIsClosedEvenWithAnOutstandingLease() = runBlocking<Unit> {
        val ip = IpAddress.parse("192.0.2.1")!!
        val clock = TestTimeSource()
        var published = listOf(ip)
        val directory = ServiceAddressDirectory({ published }, 1.seconds, 0.seconds, 1.seconds, 5.seconds, clock)
        val entered = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        val client = DiscoveredHttpClient(URL, directory, HttpClientProvider {
            val base = ScriptedHttpClient().on(HttpClientMethod.Get, URL) {
                entered.complete(Unit)
                disconnected.await()
                response(502)
            }
            object : HttpClient by base {
                override suspend fun close() {
                    base.close()
                    disconnected.complete(Unit)
                }
            }
        }, OutboundAddressPolicy(), drainMillis = 50)
        try {
            val request = HttpClientRequest(HttpClientMethod.Get, "$URL/orders")
            val old = async { client.request(request) }
            entered.await()
            published = emptyList()
            clock += 1.seconds
            assertFailsWith<ServiceAddressesUnavailable> { client.request(request) }
            assertEquals(502, withTimeout(3_000) { old.await() }.statusCode)
        } finally {
            disconnected.complete(Unit)
            client.close()
        }
    }

    @Test fun refreshesOnceAndAnEmptyAnswerSupersedesTheOldAddresses() = runTest {
        val ip = IpAddress.parse("192.0.2.1")!!
        val clock = TestTimeSource()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val directory = ServiceAddressDirectory({
            if (++reads == 1) {
                entered.complete(Unit)
                release.await()
                listOf(ip, ip)
            } else {
                emptyList()
            }
        }, 10.seconds, 5.seconds, 1.seconds, 5.seconds, clock)
        val first = async { directory.snapshot() }
        entered.await()
        val second = async { directory.snapshot() }
        release.complete(Unit)
        assertEquals(listOf(ip), first.await().addresses)
        assertEquals(1L, second.await().generation)
        assertEquals(1, reads)
        clock += 10.seconds
        assertEquals(emptyList(), directory.snapshot().addresses)
        assertEquals(2, reads)
        assertFailsWith<HttpClientException> { directory.resolverFor("service.test").resolve("other.test") }
    }

    @Test fun denialRevokesStaleEligibilityUntilSuccessfulRefresh() = runTest {
        val clock = TestTimeSource()
        var reads = 0
        val directory = ServiceAddressDirectory({
            when (++reads) {
                2 -> throw ServiceDiscoveryDenied()
                3 -> error("offline")
                else -> listOf(IpAddress.parse("192.0.2.1")!!)
            }
        }, 1.seconds, 60.seconds, 1.seconds, 5.seconds, clock)
        directory.snapshot()
        clock += 1.seconds
        assertFailsWith<ServiceDiscoveryDenied> { directory.snapshot() }
        assertTrue(directory.status().denied)
        assertEquals(0, directory.status().usableCount)
        assertFailsWith<ServiceDiscoveryDenied> { directory.snapshot() }
        clock += 1.seconds
        assertFailsWith<ServiceDiscoveryDenied> { directory.snapshot() }
        clock += 1.seconds
        assertFalse(directory.snapshot().stale)
    }

    @Test fun failureBackoffDoesNotExtendTheLastGoodSnapshot() = runTest {
        val clock = TestTimeSource()
        var reads = 0
        val directory = ServiceAddressDirectory({
            if (++reads > 1) error("source unavailable")
            listOf(IpAddress.parse("192.0.2.1")!!)
        }, 5.seconds, 2.seconds, 3.seconds, 5.seconds, clock)
        assertFalse(directory.snapshot().stale)
        clock += 5.seconds
        assertTrue(directory.snapshot().stale)
        assertTrue(directory.snapshot().stale)
        assertEquals(2, reads)
        clock += 2.seconds
        assertFailsWith<ServiceAddressesUnavailable> { directory.snapshot() }
        assertEquals(2, reads)
    }

    @Test fun anUnavailableFirstReadHasItsOwnDeadlineAndFailureBackoff() = runTest {
        val clock = TestTimeSource()
        var reads = 0
        val directory = ServiceAddressDirectory({
            reads++
            awaitCancellation()
        }, 10.seconds, 2.seconds, 3.seconds, 1.seconds, clock)
        assertFailsWith<ServiceAddressesUnavailable> { directory.snapshot() }
        assertFailsWith<ServiceAddressesUnavailable> { directory.snapshot() }
        assertEquals(1, reads)
    }

    @Test fun retriesSafeCallsWithoutRepeatingWrites() = runTest {
        val client = ScriptedHttpClient()
            .on(HttpClientMethod.Get, URL) { response(503) }
            .on(HttpClientMethod.Post, URL) { response(503) }
        val calls = ReliableHttpCalls(client, 1_000, 50, 1, maxAttempts = 3, backoffMillis = 0)
        assertEquals(503, calls.request(HttpClientRequest(HttpClientMethod.Get, URL)).statusCode)
        assertEquals(3, client.recorded.size)
        assertEquals(503, calls.request(HttpClientRequest(HttpClientMethod.Post, URL)).statusCode)
        assertEquals(4, client.recorded.size)
        assertFalse(client.isClosed)
    }

    @Test fun outerBudgetStopsBackoffAndCancellationReleasesAdmission() = runTest {
        val busy = CompletableDeferred<Unit>()
        val client = ScriptedHttpClient()
            .on(HttpClientMethod.Get, URL + "/busy") {
                busy.complete(Unit)
                awaitCancellation()
            }
            .on(HttpClientMethod.Get, URL) { response(503) }
        val calls = ReliableHttpCalls(client, 50, 500, 1, maxAttempts = 3, backoffMillis = 120)
        val running = launch { calls.request(HttpClientRequest(HttpClientMethod.Get, URL + "/busy")) }
        busy.await()
        assertFailsWith<HttpCallOverloaded> { calls.request(HttpClientRequest(HttpClientMethod.Get, URL)) }
        running.cancelAndJoin()
        val failure = assertFailsWith<HttpClientException> {
            calls.request(HttpClientRequest(HttpClientMethod.Get, URL))
        }
        assertIs<HttpClientError.Timeout>(failure.error)
        assertEquals(2, client.recorded.size)
    }

    @Test fun attemptCapacityRemainsHeldUntilTransportCancellationFinishes() = runTest {
        val entered = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = ScriptedHttpClient()
            .on(HttpClientMethod.Get, "$URL/held") {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleaning.complete(Unit)
                        release.await()
                    }
                }
            }
            .on(HttpClientMethod.Get, URL) { response(200) }
        val calls = ReliableHttpCalls(client, 10_000, 8_000, 2, maxAttempts = 3, maxInFlightAttempts = 1)
        val job = launch { calls.request(HttpClientRequest(HttpClientMethod.Get, "$URL/held")) }
        val request = HttpClientRequest(HttpClientMethod.Get, URL)
        try {
            entered.await()
            assertFailsWith<HttpAttemptOverloaded> { calls.request(request) }
            job.cancel()
            cleaning.await()
            assertFailsWith<HttpAttemptOverloaded> { calls.request(request) }
            assertEquals(1, client.recorded.size)
        } finally {
            release.complete(Unit)
            job.cancelAndJoin()
        }
        assertEquals(200, calls.request(request).statusCode)
        assertEquals(2, client.recorded.size)
    }

    @Test fun backoffHoldsTheLogicalSlotButNotTheNetworkSlot() = runTest {
        val firstAttempt = CompletableDeferred<Unit>()
        val normal = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = ScriptedHttpClient()
            .on(HttpClientMethod.Get, "$URL/retry") {
                firstAttempt.complete(Unit)
                response(503)
            }
            .on(HttpClientMethod.Get, URL) {
                normal.complete(Unit)
                release.await()
                response(200)
            }
        val calls = ReliableHttpCalls(client, 10_000, 5_000, 2, maxAttempts = 3, backoffMillis = 1_000, maxInFlightAttempts = 1)
        val retry = launch { calls.request(HttpClientRequest(HttpClientMethod.Get, "$URL/retry")) }
        firstAttempt.await()
        val request = HttpClientRequest(HttpClientMethod.Get, URL)
        val second = async { calls.request(request) }
        try {
            normal.await()
            assertFailsWith<HttpCallOverloaded> { calls.request(request) }
            retry.cancelAndJoin()
        } finally {
            release.complete(Unit)
            retry.cancelAndJoin()
        }
        assertEquals(200, second.await().statusCode)
        assertEquals(2, client.recorded.size)
    }

    @Test fun expiryAfterAttemptAdmissionDoesNotSendOrRetryAndReleasesBothSlots() = runTest {
        val client = ScriptedHttpClient().on(HttpClientMethod.Get, URL) { response(200) }
        val clock = atFirstHandoff { 50.milliseconds }
        val calls = ReliableHttpCalls(client, 1_000, 50, 1, 3, 0, 1, clock)
        val request = HttpClientRequest(HttpClientMethod.Get, URL)
        assertIs<HttpClientError.Timeout>(assertFailsWith<HttpClientException> { calls.request(request) }.error)
        assertTrue(client.recorded.isEmpty())
        assertEquals(200, calls.request(request).statusCode)
        assertEquals(1, client.recorded.size)
    }

    @Test fun cancellationAfterAttemptAdmissionDoesNotSendAndReleasesBothSlots() = runTest {
        val client = ScriptedHttpClient().on(HttpClientMethod.Get, URL) { response(200) }
        lateinit var caller: Job
        val clock = atFirstHandoff {
            caller.cancel()
            Duration.ZERO
        }
        val calls = ReliableHttpCalls(client, 1_000, 50, 1, 3, 0, 1, clock)
        val request = HttpClientRequest(HttpClientMethod.Get, URL)
        val canceled = launch {
            caller = currentCoroutineContext()[Job]!!
            calls.request(request)
        }
        canceled.join()
        assertTrue(canceled.isCancelled)
        assertTrue(client.recorded.isEmpty())
        assertEquals(200, calls.request(request).statusCode)
        assertEquals(1, client.recorded.size)
    }

    @Test fun callerDeadlineClampsSubsequentAttemptsAgainstTheOriginalBudget() = runTest {
        val clock = testScheduler.timeSource
        val start = clock.markNow()
        val timeline = mutableListOf<Pair<String, Duration>>()
        val client = ScriptedHttpClient()
            .on(HttpClientMethod.Get, "$URL/blocked") {
                timeline.add("start" to start.elapsedNow())
                try {
                    awaitCancellation()
                } finally {
                    timeline.add("cleanup" to start.elapsedNow())
                }
            }
            .on(HttpClientMethod.Get, URL) { response(200) }
        val calls = ReliableHttpCalls(client, 1_000, 100, 1, 3, 0, 1, clock)
        val blocked = HttpClientRequest(HttpClientMethod.Get, "$URL/blocked", timeout = HttpClientTimeouts(requestMillis = 125))
        assertIs<HttpClientError.Timeout>(assertFailsWith<HttpClientException> { calls.request(blocked) }.error)
        assertEquals(listOf(
            "start" to Duration.ZERO, "cleanup" to 100.milliseconds,
            "start" to 100.milliseconds, "cleanup" to 125.milliseconds,
        ), timeline)
        assertEquals(200, calls.request(HttpClientRequest(HttpClientMethod.Get, URL)).statusCode)
        assertEquals(3, client.recorded.size)
    }

    private fun atFirstHandoff(elapsed: () -> Duration): TimeSource = object : TimeSource {
        private var marks = 0
        override fun markNow(): TimeMark {
            // The second mark is the first attempt; its second read is after attempt admission.
            val firstAttempt = ++marks == 2
            return object : TimeMark {
                private var reads = 0
                override fun elapsedNow() = if (firstAttempt && ++reads == 2) elapsed() else Duration.ZERO
            }
        }
    }

    private fun response(status: Int) = HttpClientResponse(status, HttpHeaders.EMPTY, "")

    private companion object {
        const val URL = "http://service.test"
    }
}

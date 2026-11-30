package neton.http.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import neton.core.http.HttpHeaders
import neton.http.testkit.ScriptedHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class ServiceCallsTest {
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

    private fun response(status: Int) = HttpClientResponse(status, HttpHeaders.EMPTY, "")

    private companion object {
        const val URL = "http://service.test"
    }
}

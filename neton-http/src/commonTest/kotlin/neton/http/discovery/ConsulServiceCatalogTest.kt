package neton.http.discovery

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import neton.http.client.HttpClientResponse
import neton.http.client.IpAddress
import neton.core.http.HttpHeaders
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientStreamChunk
import neton.http.testkit.ScriptedHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConsulServiceCatalogTest {
    private fun client(body: String, headers: HttpHeaders = HttpHeaders.EMPTY) = ScriptedHttpClient()
        .onStream(HttpClientMethod.Get, "$ORIGIN/v1/health/service/orders?passing=true&consistent", listOf(
            HttpClientStreamChunk.Start(200, headers),
            HttpClientStreamChunk.Bytes(body.encodeToByteArray()),
            HttpClientStreamChunk.End(HttpHeaders.EMPTY),
        ))

    @Test fun scopeAndPortAreExplicitAndCatalogReadDoesNotOwnTheTransport() = runTest {
        val transport = client("""
            [{"Node":{"Node":"node1","Address":"127.0.0.1"},"Service":{"Service":"orders","ID":"a","Address":"","Port":8080}},
             {"Node":{"Node":"node2","Address":"127.0.0.2"},"Service":{"Service":"orders","ID":"b","Address":"127.0.0.3","Port":8081}}]
        """.trimIndent())
        val catalog = ConsulServiceCatalog(ORIGIN, "orders", transport, "fixture-only")
        assertEquals(listOf("127.0.0.1"), catalog.addressesForPort(8080).resolve().map { it.toString() })
        assertEquals("fixture-only", transport.recorded.single().headers["X-Consul-Token"])
        assertEquals(false, transport.isClosed)
    }

    @Test fun authorizationFilteredEmptyIsNotATrueEmptyAnswer() = runTest {
        val transport = client("[]", HttpHeaders.of("X-Consul-Results-Filtered-By-ACLs" to "true"))
        assertFailsWith<IllegalStateException> { ConsulServiceCatalog(ORIGIN, "orders", transport).passingInstances() }
        assertEquals(emptyList(), ConsulServiceCatalog(ORIGIN, "orders", client("[]")).passingInstances())
    }

    @Test fun refusedRegistrationJoinsWorkerAndLeavesBorrowedClientUsable() = runTest {
        withContext(Dispatchers.Default) {
            val transport = client("[]")
                .on(HttpClientMethod.Put, "$ORIGIN/v1/agent/service/register") {
                    HttpClientResponse(403, HttpHeaders.EMPTY, "")
                }
                .on(HttpClientMethod.Put, "$ORIGIN/v1/agent/service/deregister/") {
                    HttpClientResponse(200, HttpHeaders.EMPTY, "")
                }
            val lease = ConsulServiceRegistration(ORIGIN, "orders", "node", IpAddress.parse("127.0.0.1")!!,
                8080, transport, ttlSeconds = 30)
            try {
                lease.start()
                assertEquals(0, transport.recorded.size)
                lease.onServing()
                withTimeout(5_000) { lease.status.first { it == ConsulRegistrationStatus.UNAVAILABLE } }
            } finally {
                lease.stop()
            }
            lease.onServing()
            assertEquals(ConsulRegistrationStatus.STOPPED, lease.status.value)
            assertEquals(false, transport.isClosed)
            assertEquals(emptyList(), ConsulServiceCatalog(ORIGIN, "orders", transport).passingInstances())
            assertEquals(listOf("register", "deregister", "orders"), transport.recorded.map {
                it.url.substringBefore('?').removeSuffix("/${lease.instanceId}").substringAfterLast('/')
            })
            transport.close()
        }
    }

    private companion object { const val ORIGIN = "http://127.0.0.1:8500" }
}

package neton.http.discovery

import kotlinx.coroutines.test.runTest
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

    private companion object { const val ORIGIN = "http://127.0.0.1:8500" }
}

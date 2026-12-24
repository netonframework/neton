package neton.http.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk
import neton.http.client.HttpClientTimeouts
import neton.http.client.IpAddress
import neton.http.client.ServiceAddressSource
import neton.http.client.ServiceDiscoveryDenied
import neton.http.client.HttpClientException
import neton.http.client.HttpClientError

data class ConsulPassingInstance(val node: String, val instanceId: String, val address: IpAddress, val port: Int)

/** Consistent reads of passing instances only. An ACL-filtered result is not an empty snapshot. */
class ConsulServiceCatalog(
    endpoint: String,
    private val service: String,
    private val client: HttpClient,
    token: String? = null,
) {
    private val origin = validatedConsulOrigin(endpoint, token)
    private val headers = consulHeaders(token)
    init { require(CONSUL_NAME.matches(service)) }

    suspend fun passingInstances(): List<ConsulPassingInstance> {
        try {
            var size = 0
            var finished = false
            val chunks = mutableListOf<ByteArray>()
            client.stream(HttpClientRequest(
                HttpClientMethod.Get, "$origin/v1/health/service/$service?passing=true&consistent", headers,
                timeout = HttpClientTimeouts(2_000, 5_000, 5_000),
            )).collect { chunk ->
                when (chunk) {
                    is HttpClientStreamChunk.Start -> {
                        if (chunk.statusCode == 401 || chunk.statusCode == 403 ||
                            chunk.headers["X-Consul-Results-Filtered-By-ACLs"].equals("true", ignoreCase = true))
                            throw ServiceDiscoveryDenied()
                        check(chunk.statusCode == 200)
                    }
                    is HttpClientStreamChunk.Bytes -> {
                        require(chunk.bytes.size <= MAX_BYTES - size)
                        size += chunk.bytes.size
                        chunks += chunk.bytes
                    }
                    is HttpClientStreamChunk.Text -> error("Expected catalog bytes")
                    is HttpClientStreamChunk.End -> finished = true
                }
            }
            check(finished)
            val response = ByteArray(size)
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(response, offset)
                offset += chunk.size
            }
            val rows = Json.parseToJsonElement(response.decodeToString(throwOnInvalidSequence = true)).jsonArray
            require(rows.size <= 1_024)
            return rows.map { row ->
                val node = row.jsonObject.getValue("Node").jsonObject
                val entry = row.jsonObject.getValue("Service").jsonObject
                check(entry.getValue("Service").jsonPrimitive.content == service)
                val address = entry.getValue("Address").jsonPrimitive.content.ifEmpty {
                    node.getValue("Address").jsonPrimitive.content
                }
                val port = entry.getValue("Port").jsonPrimitive.int
                require(port in 1..65_535)
                ConsulPassingInstance(
                    node.getValue("Node").jsonPrimitive.content,
                    entry.getValue("ID").jsonPrimitive.content,
                    requireNotNull(IpAddress.parse(address)),
                    port,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val error = (failure as? HttpClientException)?.error
            if (failure is ServiceDiscoveryDenied || error is HttpClientError.TargetRejected ||
                (error is HttpClientError.Http && error.statusCode in listOf(401, 403)) ||
                (error is HttpClientError.Network && origin.startsWith("https://"))) throw ServiceDiscoveryDenied()
            // Neither the token nor an authority-supplied response is part of the diagnostic.
            throw IllegalStateException("Consul passing instances could not be read")
        }
    }

    /** Adapt a deployment's fixed port without sending a request to a mismatched instance. */
    fun addressesForPort(port: Int): ServiceAddressSource {
        require(port in 1..65_535)
        return ServiceAddressSource {
            passingInstances().filter { it.port == port }.map { it.address }.distinct()
        }
    }

    private companion object { const val MAX_BYTES = 1_048_576 }
}

internal val CONSUL_NAME = Regex("[A-Za-z0-9_-]{1,64}")

internal fun consulHeaders(token: String?): HttpHeaders =
    if (token == null) HttpHeaders.EMPTY else HttpHeaders.of("X-Consul-Token" to token)

private val ORIGIN = Regex("https?://(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:]+])(?::[0-9]{1,5})?")
private val LOOPBACK = Regex("http://(?:127\\.0\\.0\\.1|\\[::1])(?::[0-9]{1,5})?")

internal fun validatedConsulOrigin(endpoint: String, token: String?): String {
    val origin = endpoint.trimEnd('/')
    require(ORIGIN.matches(origin)) { "Consul must be a configured HTTP(S) origin" }
    require(token == null || origin.startsWith("https://") || LOOPBACK.matches(origin)) {
        "Consul credentials require HTTPS or a loopback agent"
    }
    return origin
}

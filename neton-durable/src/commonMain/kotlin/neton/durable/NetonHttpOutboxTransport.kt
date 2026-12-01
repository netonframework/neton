package neton.durable

import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk

data class OutboxHttpRoute(val destination: String, val targetId: String)

/** Trusted deployment settings. Keep cleartext HTTP confined to isolated transport or local testing. */
class OutboxHttpPeer(val url: String, internal val authorization: String, val lookupUrl: String? = null) {
    init { require(http(url) && authorization.isNotBlank() && (lookupUrl == null || http(lookupUrl))) }

    private fun http(value: String): Boolean = value.startsWith("https://") || value.startsWith("http://")
}

/** Borrows the application-owned client. No route, credential, or redirect can be supplied by a message. */
class NetonHttpOutboxTransport(private val client: HttpClient, peers: Map<OutboxHttpRoute, OutboxHttpPeer>) : OutboxTransport {
    private val peers = peers.toMap()

    override suspend fun deliver(event: OutboxEvent): DeliveryReceipt? = exchange(event, lookup = false)

    /** A missing or unverifiable response is unknown. This uses a lookup-only peer endpoint. */
    suspend fun query(event: OutboxEvent): DeliveryReceipt? = exchange(event, lookup = true)

    private suspend fun exchange(event: OutboxEvent, lookup: Boolean): DeliveryReceipt? {
        val peer = peers[OutboxHttpRoute(event.destination, event.identity.target)] ?: return null
        val url = if (lookup) peer.lookupUrl ?: return null else peer.url
        val request = HttpClientRequest(HttpClientMethod.Post, url,
            HttpHeaders.of("Authorization" to peer.authorization), HttpClientBody.Json(Json.encodeToString(event)))
        val body = ByteArray(8192)
        var size = 0
        var status = 0
        var ended = false
        fun append(bytes: ByteArray) {
            if (bytes.size > body.size - size) throw BadReceipt()
            bytes.copyInto(body, size)
            size += bytes.size
        }
        return try {
            client.stream(request).collect { chunk ->
                when (chunk) {
                    is HttpClientStreamChunk.Start -> {
                        status = chunk.statusCode
                        if (status != 200 && status != 202) throw BadReceipt()
                    }
                    is HttpClientStreamChunk.Bytes -> append(chunk.bytes)
                    is HttpClientStreamChunk.Text -> {
                        if (chunk.text.length > body.size - size) throw BadReceipt()
                        append(chunk.text.encodeToByteArray())
                    }
                    is HttpClientStreamChunk.End -> ended = true
                }
            }
            if (!ended || status == 0) return null
            val receipt = Json.decodeFromString<DeliveryReceipt>(body.decodeToString(endIndex = size, throwOnInvalidSequence = true))
            receipt.takeIf { (status == 202) == (it.state == "RECEIVED") }
        } catch (_: HttpClientException) {
            null
        } catch (_: BadReceipt) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private class BadReceipt : Exception()
}

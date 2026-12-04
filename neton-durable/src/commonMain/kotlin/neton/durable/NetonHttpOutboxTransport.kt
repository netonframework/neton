package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

data class OutboxHttpRoute(val destination: String, val targetId: String)

/** Trusted deployment settings. Opt into trace propagation only for a client that cannot forward it to another origin. */
class OutboxHttpPeer(val url: String, internal val authorization: String, val lookupUrl: String? = null,
    val propagateDeliveryTrace: Boolean = false) {
    init { require(http(url) && authorization.isNotBlank() && (lookupUrl == null || http(lookupUrl))) }

    private fun http(value: String): Boolean = value.startsWith("https://") || value.startsWith("http://")
}

/** Scope the committed trace to one delivery, not to the worker or reconciliation queries. */
internal class OutboxDeliveryTrace(val traceId: String, val parentSpanId: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OutboxDeliveryTrace>
}

/** Local correlation for one streamed delivery attempt; never used as authorization or message identity. */
class OutboxHttpAttempt internal constructor(val traceId: String, val spanId: String, val parentSpanId: String)

private class OutboxAttemptContext(val attempt: OutboxHttpAttempt) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OutboxAttemptContext>
}

/** Available to client instrumentation during the attempt, regardless of peer propagation opt-in. */
suspend fun currentOutboxHttpAttempt(): OutboxHttpAttempt? = currentCoroutineContext()[OutboxAttemptContext]?.attempt

/** Borrows the application-owned client. No route, credential, or redirect can be supplied by a message. */
class NetonHttpOutboxTransport(private val client: HttpClient, peers: Map<OutboxHttpRoute, OutboxHttpPeer>) : OutboxTransport {
    private val peers = peers.toMap()

    override suspend fun deliver(event: OutboxEvent): DeliveryReceipt? = exchange(event, lookup = false)

    /** A missing or unverifiable response is unknown. This uses a lookup-only peer endpoint. */
    suspend fun query(event: OutboxEvent): DeliveryReceipt? = exchange(event, lookup = true)

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun exchange(event: OutboxEvent, lookup: Boolean): DeliveryReceipt? {
        val peer = peers[OutboxHttpRoute(event.destination, event.identity.target)] ?: return null
        val url = if (lookup) peer.lookupUrl ?: return null else peer.url
        val trace = if (lookup) null else currentCoroutineContext()[OutboxDeliveryTrace]
        val attempt = trace?.let { OutboxHttpAttempt(it.traceId, Uuid.random().toHexString().take(16), it.parentSpanId) }
        var headers = HttpHeaders.of("Authorization" to peer.authorization)
        if (attempt != null && peer.propagateDeliveryTrace) {
            headers = headers.set("traceparent", "00-${attempt.traceId}-${attempt.spanId}-00")
        }
        val request = HttpClientRequest(HttpClientMethod.Post, url, headers, HttpClientBody.Json(Json.encodeToString(event)))
        return if (attempt == null) readReceipt(request)
        else withContext(OutboxAttemptContext(attempt)) { readReceipt(request) }
    }

    private suspend fun readReceipt(request: HttpClientRequest): DeliveryReceipt? {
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

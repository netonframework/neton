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
import neton.logging.LogContext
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

internal class OutboxAttemptContext(val attempt: OutboxHttpAttempt) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OutboxAttemptContext>
}

/** Available to client instrumentation during the attempt, regardless of peer propagation opt-in. */
suspend fun currentOutboxHttpAttempt(): OutboxHttpAttempt? = currentCoroutineContext()[OutboxAttemptContext]?.attempt

internal suspend inline fun <T> withOutboxHttpAttempt(attempt: OutboxHttpAttempt?, crossinline exchange: suspend () -> T): T =
    if (attempt == null) exchange() else withContext(
        OutboxAttemptContext(attempt) + LogContext(traceId = attempt.traceId, spanId = attempt.spanId),
    ) { exchange() }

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
        return withOutboxHttpAttempt(attempt) { readReceipt(request) }
    }

    private suspend fun readReceipt(request: HttpClientRequest): DeliveryReceipt? {
        val response = client.readDurableHttpBody(request, 8192) { it == 200 || it == 202 } ?: return null
        return try {
            Json.decodeFromString<DeliveryReceipt>(response.text).takeIf { (response.status == 202) == (it.state == "RECEIVED") }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

internal data class DurableHttpBody(val status: Int, val text: String)
private class BadReceipt : Exception()

/** Accept one complete bounded response; cancellation continues to belong to the caller. */
internal suspend fun HttpClient.readDurableHttpBody(request: HttpClientRequest, limit: Int,
    accepts: (Int) -> Boolean): DurableHttpBody? {
    val body = ByteArray(limit)
    var size = 0
    var status: Int? = null
    var ended = false
    fun append(bytes: ByteArray) {
        if (status == null || ended || bytes.size > body.size - size) throw BadReceipt()
        bytes.copyInto(body, size)
        size += bytes.size
    }
    return try {
        stream(request).collect { chunk ->
            when (chunk) {
                is HttpClientStreamChunk.Start -> {
                    if (status != null || !accepts(chunk.statusCode)) throw BadReceipt()
                    status = chunk.statusCode
                }
                is HttpClientStreamChunk.Bytes -> append(chunk.bytes)
                is HttpClientStreamChunk.Text -> {
                    if (chunk.text.length > body.size - size) throw BadReceipt()
                    append(chunk.text.encodeToByteArray(throwOnInvalidSequence = true))
                }
                is HttpClientStreamChunk.End -> {
                    if (status == null || ended) throw BadReceipt()
                    ended = true
                }
            }
        }
        val code = status ?: return null
        if (!ended) return null
        DurableHttpBody(code, body.decodeToString(endIndex = size, throwOnInvalidSequence = true))
    } catch (_: HttpClientException) {
        null
    } catch (_: BadReceipt) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

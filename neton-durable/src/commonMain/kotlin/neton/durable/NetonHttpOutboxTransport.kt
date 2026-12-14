package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import neton.core.annotations.InternalNetonApi
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientError
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk
import neton.http.diagnostics.currentHttpTrace
import neton.http.diagnostics.durableHttpTrace
import neton.logging.LogContext
import neton.logging.LogLevel
import neton.logging.Logger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource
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
    companion object Key : CoroutineContext.Key<OutboxDeliveryTrace> {
        val absent = OutboxDeliveryTrace("", "")
    }
}

internal suspend fun currentDeliveryTrace(): OutboxDeliveryTrace? =
    currentCoroutineContext()[OutboxDeliveryTrace]?.takeUnless { it === OutboxDeliveryTrace.absent }

/** Local correlation for one streamed delivery attempt; never used as authorization or message identity. */
class OutboxHttpAttempt internal constructor(val traceId: String, val spanId: String, val parentSpanId: String)

internal class OutboxAttemptContext(val attempt: OutboxHttpAttempt?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OutboxAttemptContext>
}

/** Available to client instrumentation during the attempt, regardless of peer propagation opt-in. */
suspend fun currentOutboxHttpAttempt(): OutboxHttpAttempt? = currentCoroutineContext()[OutboxAttemptContext]?.attempt

/** A transport may make zero or several network attempts. Never reuse its span for a wire attempt. */
@InternalNetonApi
@OptIn(ExperimentalUuidApi::class)
suspend fun durableDeliveryContext(traceId: String?, parentSpanId: String?): CoroutineContext? =
    durableCorrelation(traceId, traceId?.let { Uuid.random().toHexString().take(16) }, parentSpanId)

/** Other durable transports must not inherit a worker's request or an enclosing Outbox attempt. */
@InternalNetonApi
suspend fun durableAttemptContext(traceId: String?, spanId: String?, parentSpanId: String?): CoroutineContext? =
    durableCorrelation(traceId, spanId, parentSpanId)

@OptIn(InternalNetonApi::class)
internal suspend fun durableCorrelation(traceId: String?, spanId: String?, parentSpanId: String?,
    attempt: OutboxHttpAttempt? = null): CoroutineContext? {
    val ambient = currentCoroutineContext()
    if (traceId == null && ambient[LogContext] == null && currentHttpTrace() == null &&
        currentOutboxHttpAttempt() == null && currentDeliveryTrace() == null) return null
    return OutboxDeliveryTrace.absent + OutboxAttemptContext(attempt) +
        LogContext(traceId.orEmpty(), spanId) + durableHttpTrace(traceId, spanId, parentSpanId)
}

internal suspend inline fun <T> withOutboxHttpAttempt(attempt: OutboxHttpAttempt?, crossinline exchange: suspend () -> T): T {
    val context = durableCorrelation(attempt?.traceId, attempt?.spanId, attempt?.parentSpanId, attempt)
        ?: return exchange()
    return withContext(context) { exchange() }
}

@OptIn(InternalNetonApi::class)
internal suspend inline fun <T> withDeliveryParent(traceId: String?, parentSpanId: String?, crossinline work: suspend () -> T): T {
    val context = durableDeliveryContext(traceId, parentSpanId) ?: return work()
    val parent = if (traceId == null) OutboxDeliveryTrace.absent else OutboxDeliveryTrace(traceId, checkNotNull(parentSpanId))
    return withContext(context + parent) { work() }
}

/** Borrows the client and optional nonblocking logger. The logger observes HTTP delivery, not durable settlement. */
class NetonHttpOutboxTransport(private val client: HttpClient, peers: Map<OutboxHttpRoute, OutboxHttpPeer>,
    private val attemptLogger: Logger?) : OutboxTransport {
    constructor(client: HttpClient, peers: Map<OutboxHttpRoute, OutboxHttpPeer>) : this(client, peers, null)

    private val peers = peers.toMap()

    override suspend fun deliver(event: OutboxEvent): DeliveryReceipt? = exchange(event, lookup = false)

    /** A missing or unverifiable response is unknown. This uses a lookup-only peer endpoint. */
    suspend fun query(event: OutboxEvent): DeliveryReceipt? = exchange(event, lookup = true)

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun exchange(event: OutboxEvent, lookup: Boolean): DeliveryReceipt? {
        val peer = peers[OutboxHttpRoute(event.destination, event.identity.target)] ?: return null
        val url = if (lookup) peer.lookupUrl ?: return null else peer.url
        val trace = if (lookup) null else currentDeliveryTrace()
        val attempt = trace?.let { OutboxHttpAttempt(it.traceId, Uuid.random().toHexString().take(16), it.parentSpanId) }
        var headers = HttpHeaders.of("Authorization" to peer.authorization)
        if (attempt != null && peer.propagateDeliveryTrace) {
            headers = headers.set("traceparent", "00-${attempt.traceId}-${attempt.spanId}-00")
        }
        val request = HttpClientRequest(HttpClientMethod.Post, url, headers, HttpClientBody.Json(Json.encodeToString(event)))
        return withOutboxHttpAttempt(attempt) {
            val logger = attemptLogger?.takeIf {
                runCatching { it.isEnabled(LogLevel.DEBUG) }.getOrDefault(false)
            }
            if (logger == null) readReceipt(request) else observedExchange(logger, attempt, request, event.identity, lookup)
        }
    }

    private enum class Outcome { MATCHED, MISMATCHED, NO_VALID_RESPONSE, TIMEOUT, CANCELLED, ERROR }

    private suspend fun observedExchange(logger: Logger, attempt: OutboxHttpAttempt?, request: HttpClientRequest,
        expected: DeliveryIdentity, lookup: Boolean): DeliveryReceipt? {
        val started = TimeSource.Monotonic.markNow()
        var outcome = Outcome.ERROR
        try {
            var missingReceipt = Outcome.NO_VALID_RESPONSE
            val receipt = readReceipt(request) { missingReceipt = Outcome.TIMEOUT }
            outcome = when {
                receipt == null -> missingReceipt
                receipt.confirmsHandoff(expected) -> Outcome.MATCHED
                else -> Outcome.MISMATCHED
            }
            return receipt
        } catch (failure: TimeoutCancellationException) {
            outcome = Outcome.TIMEOUT
            throw failure
        } catch (failure: CancellationException) {
            outcome = Outcome.CANCELLED
            throw failure
        } finally {
            runCatching {
                val fields = mutableMapOf<String, Any?>("outcome" to outcome.name,
                    "durationMillis" to started.elapsedNow().inWholeMilliseconds)
                if (attempt != null) {
                    fields["traceId"] = attempt.traceId
                    fields["spanId"] = attempt.spanId
                }
                logger.debug(if (lookup) "durable.outbox.http.lookup" else "durable.outbox.http.attempt", fields)
            }
        }
    }

    private suspend fun readReceipt(request: HttpClientRequest, onTimeout: (() -> Unit)? = null): DeliveryReceipt? {
        val response = client.readDurableHttpBody(request, 8192, onTimeout) { it == 200 || it == 202 } ?: return null
        return try {
            Json.decodeFromString<DeliveryReceipt>(response.text).takeIf { (response.status == 202) == (it.state == "RECEIVED") }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

internal data class DurableHttpBody(val status: Int, val text: String)
private class BadReceipt : Exception()

/** Shared bounded reader for Neton protocols that only accept a complete HTTP 200 receipt. */
@InternalNetonApi
suspend fun HttpClient.readDurableReceiptText(request: HttpClientRequest, limit: Int,
    onTimeout: (() -> Unit)? = null): String? =
    readDurableHttpBody(request, limit, onTimeout) { it == 200 }?.text

/** Accept one complete bounded response; cancellation continues to belong to the caller. */
internal suspend fun HttpClient.readDurableHttpBody(request: HttpClientRequest, limit: Int,
    onTimeout: (() -> Unit)? = null, accepts: (Int) -> Boolean): DurableHttpBody? {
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
    } catch (failure: HttpClientException) {
        if (failure.error is HttpClientError.Timeout) onTimeout?.invoke()
        null
    } catch (_: BadReceipt) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

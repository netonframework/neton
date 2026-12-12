package neton.saga

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.annotations.InternalNetonApi
import neton.core.http.HttpHeaders
import neton.durable.readDurableReceiptText
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.logging.LogContext
import neton.logging.LogLevel
import neton.logging.Logger
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Trusted deployment routes. The borrowed client must not follow redirects or retry mutations. */
class SagaHttpPeer(
    val dispatchUrl: String,
    val queryUrl: String,
    internal val authorization: String,
    val propagateDeliveryTrace: Boolean = false,
) {
    init {
        require(dispatchUrl != queryUrl && http(dispatchUrl) && http(queryUrl) && authorization.isNotBlank())
    }

    private fun http(url: String) = url.startsWith("https://") || url.startsWith("http://")
}

/** The participant returns this only for an authoritative result of the exact persisted invocation. */
@Serializable
data class SagaHttpReceipt(
    val protocolVersion: Int,
    val ref: SagaInvocationRef,
    val participant: String,
    val operation: String,
    val result: SagaStepResult,
)

/** One bounded exchange. The optional non-blocking logger observes transport, never durable settlement. */
class NetonHttpSagaStepTransport(private val client: HttpClient, participants: Map<String, SagaHttpPeer>,
    private val attemptLogger: Logger?) : SagaStepTransport {
    constructor(client: HttpClient, participants: Map<String, SagaHttpPeer>) : this(client, participants, null)

    private val participants = participants.toMap()

    override suspend fun dispatch(intent: SagaStepIntent): SagaStepResult? = exchange(intent, query = false)

    override suspend fun query(intent: SagaStepIntent): SagaStepResult? = exchange(intent, query = true)

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun exchange(intent: SagaStepIntent, query: Boolean): SagaStepResult? {
        val peer = participants[intent.participant] ?: return null
        val request = HttpClientRequest(HttpClientMethod.Post, if (query) peer.queryUrl else peer.dispatchUrl,
            HttpHeaders.of("Authorization" to peer.authorization), HttpClientBody.Json(Json.encodeToString(intent)))
        val trace = currentSagaDeliveryTrace()
        val logger = attemptLogger?.takeIf { runCatching { it.isEnabled(LogLevel.DEBUG) }.getOrDefault(false) }
        if (trace != null) {
            val span = Uuid.random().toHexString().take(16)
            val traced = if (peer.propagateDeliveryTrace)
                request.copy(headers = request.headers.set("traceparent", "00-${trace.traceId}-$span-00")) else request
            return withContext(LogContext(traceId = trace.traceId, spanId = span)) {
                if (logger == null) readReceipt(traced, intent)
                else observedExchange(logger, traced, intent, query, trace.traceId, span)
            }
        }
        suspend fun untraced() = if (logger == null) readReceipt(request, intent)
            else observedExchange(logger, request, intent, query, null, null)
        return if (currentCoroutineContext()[LogContext] == null) untraced()
            else withContext(LogContext("")) { untraced() }
    }

    private enum class Outcome { MATCHED, MISMATCHED, NO_VALID_RESPONSE, MALFORMED, TIMEOUT, CANCELLED, ERROR }

    private suspend fun observedExchange(logger: Logger, request: HttpClientRequest, intent: SagaStepIntent,
        query: Boolean, traceId: String?, spanId: String?): SagaStepResult? {
        val started = TimeSource.Monotonic.markNow()
        var outcome = Outcome.ERROR
        try {
            return readReceipt(request, intent) { outcome = it }
        } catch (timeout: TimeoutCancellationException) {
            outcome = Outcome.TIMEOUT
            throw timeout
        } catch (cancelled: CancellationException) {
            outcome = Outcome.CANCELLED
            throw cancelled
        } finally {
            runCatching {
                val fields = mutableMapOf<String, Any?>("outcome" to outcome.name,
                    "durationMillis" to started.elapsedNow().inWholeMilliseconds)
                if (traceId != null) {
                    fields["traceId"] = traceId
                    fields["spanId"] = spanId
                }
                logger.debug(if (query) "saga.http.query" else "saga.http.dispatch", fields)
            }
        }
    }

    @OptIn(InternalNetonApi::class)
    private suspend fun readReceipt(request: HttpClientRequest, intent: SagaStepIntent,
        observe: ((Outcome) -> Unit)? = null): SagaStepResult? {
        var failure = Outcome.NO_VALID_RESPONSE
        val body = client.readDurableReceiptText(request, 64 * 1024, if (observe == null) null else {
            { failure = Outcome.TIMEOUT }
        })
        if (body == null) {
            observe?.invoke(failure)
            return null
        }
        val receipt = try {
            Json.decodeFromString<SagaHttpReceipt>(body)
        } catch (_: IllegalArgumentException) {
            observe?.invoke(Outcome.MALFORMED)
            return null
        }
        val matches = receipt.protocolVersion == 1 && receipt.ref == intent.ref && receipt.participant == intent.participant &&
            receipt.operation == intent.operation && receipt.result.schemaVersion == intent.resultSchemaVersion
        observe?.invoke(if (matches) Outcome.MATCHED else Outcome.MISMATCHED)
        return receipt.result.takeIf { matches }
    }
}

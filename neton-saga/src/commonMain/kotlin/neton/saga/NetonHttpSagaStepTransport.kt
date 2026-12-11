package neton.saga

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

/** One bounded exchange. Unknown or mismatched evidence does not authorize a second dispatch. */
class NetonHttpSagaStepTransport(private val client: HttpClient, participants: Map<String, SagaHttpPeer>) : SagaStepTransport {
    private val participants = participants.toMap()

    override suspend fun dispatch(intent: SagaStepIntent): SagaStepResult? = exchange(intent, query = false)

    override suspend fun query(intent: SagaStepIntent): SagaStepResult? = exchange(intent, query = true)

    @OptIn(InternalNetonApi::class, ExperimentalUuidApi::class)
    private suspend fun exchange(intent: SagaStepIntent, query: Boolean): SagaStepResult? {
        val peer = participants[intent.participant] ?: return null
        val request = HttpClientRequest(HttpClientMethod.Post, if (query) peer.queryUrl else peer.dispatchUrl,
            HttpHeaders.of("Authorization" to peer.authorization), HttpClientBody.Json(Json.encodeToString(intent)))
        val trace = currentSagaDeliveryTrace()
        val body = if (trace != null && peer.propagateDeliveryTrace) {
            val span = Uuid.random().toHexString().take(16)
            val headers = request.headers.set("traceparent", "00-${trace.traceId}-$span-00")
            withContext(LogContext(traceId = trace.traceId, spanId = span)) {
                client.readDurableReceiptText(request.copy(headers = headers), 64 * 1024)
            }
        } else client.readDurableReceiptText(request, 64 * 1024)
        val receipt = try {
            Json.decodeFromString<SagaHttpReceipt>(body ?: return null)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return receipt.result.takeIf {
            receipt.protocolVersion == 1 && receipt.ref == intent.ref && receipt.participant == intent.participant &&
                receipt.operation == intent.operation && it.schemaVersion == intent.resultSchemaVersion
        }
    }
}

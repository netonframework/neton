package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.annotations.InternalNetonApi
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.logging.LogLevel
import neton.logging.Logger
import neton.logging.withCurrentContext
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** A RESULT carries evidence for an existing operation; it never requests another result. */
@Serializable
data class SenderResultPush(val operationId: String, val receipt: AsyncInboxReceipt)

/** Echo the exact scoped, immutable result only after its settlement has committed. */
@Serializable
data class SenderResultPushAck(val protocolVersion: Int, val result: SenderResultPush)

/** Names the original RESULT without submitting business content or asking the sender to settle it. */
@Serializable
data class SenderResultProofRequest(val operationId: String, val identity: DeliveryIdentity, val receiptId: String)

/** One attempt to a pinned route. An optional nonblocking logger reports the exchange, never durable settlement. */
class NetonHttpResultTransport(private val client: HttpClient, routes: Map<InboxScope, OutboxHttpPeer>,
    private val attemptLogger: Logger?) {
    constructor(client: HttpClient, routes: Map<InboxScope, OutboxHttpPeer>) : this(client, routes, null)

    private val routes = routes.toMap()

    /** A missing or mismatched response is unknown; it cannot authorize re-delivery or local settlement. */
    @OptIn(InternalNetonApi::class)
    suspend fun lookupProof(proof: SenderResultProofRequest): SenderResultPushAck? {
        val id = proof.identity
        if (!outboxUuid.matches(proof.operationId) || !outboxUuid.matches(proof.receiptId) || id.protocolVersion != 1)
            return null
        val peer = routes[InboxScope(id.namespace, id.tenant, id.source, id.target)] ?: return null
        val url = peer.lookupUrl ?: return null
        val request = HttpClientRequest(HttpClientMethod.Post, url, HttpHeaders.of("Authorization" to peer.authorization),
            HttpClientBody.Json(Json.encodeToString(proof)))
        val body = client.readDurableReceiptText(request, 64 * 1024) ?: return null
        val evidence = try { Json.decodeFromString<SenderResultPushAck>(body) }
        catch (_: IllegalArgumentException) { return null }
        val receipt = evidence.result.receipt
        return evidence.takeIf { it.protocolVersion == 1 && it.result.operationId == proof.operationId &&
            receipt.receiptId == proof.receiptId && receipt.state != AsyncInboxState.RECEIVED &&
            receipt.matchesAsyncInboxResult(id) }
    }

    @OptIn(ExperimentalUuidApi::class)
    suspend fun deliver(result: SenderResultPush): Boolean {
        val id = result.receipt.identity
        val peer = routes[InboxScope(id.namespace, id.tenant, id.source, id.target)] ?: return false
        if (!outboxUuid.matches(result.operationId) || result.receipt.state == AsyncInboxState.RECEIVED ||
            !result.receipt.matchesAsyncInboxResult(id) ||
            id.messageId.length !in 1..128 || id.invocationId.length !in 1..128 ||
            !inboxHash(id.requestDigest)) return false
        val trace = currentCoroutineContext()[OutboxDeliveryTrace]
        val attempt = trace?.let { OutboxHttpAttempt(it.traceId, Uuid.random().toHexString().take(16), it.parentSpanId) }
        var headers = HttpHeaders.of("Authorization" to peer.authorization)
        if (attempt != null && peer.propagateDeliveryTrace) {
            headers = headers.set("traceparent", "00-${attempt.traceId}-${attempt.spanId}-00")
        }
        val request = HttpClientRequest(HttpClientMethod.Post, peer.url, headers,
            HttpClientBody.Json(Json.encodeToString(result)))
        return withOutboxHttpAttempt(attempt) {
            val logger = attemptLogger?.takeIf { runCatching { it.isEnabled(LogLevel.DEBUG) }.getOrDefault(false) }
            if (logger == null) readAck(request, result) == Ack.MATCHED else observedAck(logger, request, result)
        }
    }

    private enum class Ack { MATCHED, MISMATCHED, MALFORMED, NO_VALID_RESPONSE, TIMEOUT, CANCELLED, ERROR }

    private suspend fun observedAck(logger: Logger, request: HttpClientRequest, result: SenderResultPush): Boolean {
        val started = TimeSource.Monotonic.markNow()
        var outcome = Ack.ERROR
        try {
            outcome = readAck(request, result, observeTimeout = true)
            return outcome == Ack.MATCHED
        } catch (failure: TimeoutCancellationException) {
            outcome = Ack.TIMEOUT
            throw failure
        } catch (failure: CancellationException) {
            outcome = Ack.CANCELLED
            throw failure
        } finally {
            runCatching {
                logger.withCurrentContext().debug("durable.result.http.attempt", mapOf(
                    "outcome" to outcome.name, "durationMillis" to started.elapsedNow().inWholeMilliseconds,
                ))
            }
        }
    }

    private suspend fun readAck(request: HttpClientRequest, result: SenderResultPush, observeTimeout: Boolean = false): Ack {
        var missingAck = Ack.NO_VALID_RESPONSE
        val onTimeout: (() -> Unit)? = if (observeTimeout) ({ missingAck = Ack.TIMEOUT }) else null
        val response = client.readDurableHttpBody(request, 64 * 1024, onTimeout) { it == 200 } ?: return missingAck
        return try {
            if (Json.decodeFromString<SenderResultPushAck>(response.text) == SenderResultPushAck(1, result)) Ack.MATCHED
            else Ack.MISMATCHED
        } catch (_: IllegalArgumentException) {
            Ack.MALFORMED
        }
    }
}

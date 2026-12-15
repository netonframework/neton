package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.logging.LogLevel
import neton.logging.Logger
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
    // Keep the codec on the transport across suspension. Native Release can lose
    // the Json.Default receiver when resuming after the HTTP exchange.
    private val wireJson = Json {}

    /** A missing or mismatched response is unknown; it cannot authorize re-delivery or local settlement. */
    suspend fun lookupProof(proof: SenderResultProofRequest): SenderResultPushAck? {
        val id = proof.identity
        if (!outboxUuid.matches(proof.operationId) || !outboxUuid.matches(proof.receiptId) || id.protocolVersion != 1)
            return null
        val peer = routes[InboxScope(id.namespace, id.tenant, id.source, id.target)] ?: return null
        val url = peer.lookupUrl ?: return null
        val request = HttpClientRequest(HttpClientMethod.Post, url, HttpHeaders.of("Authorization" to peer.authorization),
            HttpClientBody.Json(wireJson.encodeToString(proof)))
        return withOutboxHttpAttempt(null) {
            exchange(request, "durable.result.http.lookup", null) {
                val receipt = it.result.receipt
                it.protocolVersion == 1 && it.result.operationId == proof.operationId &&
                    receipt.receiptId == proof.receiptId && receipt.state != AsyncInboxState.RECEIVED &&
                    receipt.matchesAsyncInboxResult(id)
            }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    suspend fun deliver(result: SenderResultPush): Boolean {
        val id = result.receipt.identity
        val peer = routes[InboxScope(id.namespace, id.tenant, id.source, id.target)] ?: return false
        if (!outboxUuid.matches(result.operationId) || result.receipt.state == AsyncInboxState.RECEIVED ||
            !result.receipt.matchesAsyncInboxResult(id) ||
            id.messageId.length !in 1..128 || id.invocationId.length !in 1..128 ||
            !inboxHash(id.requestDigest)) return false
        val trace = currentDeliveryTrace()
        val attempt = trace?.let { OutboxHttpAttempt(it.traceId, Uuid.random().toHexString().take(16), it.parentSpanId) }
        var headers = HttpHeaders.of("Authorization" to peer.authorization)
        if (attempt != null && peer.propagateDeliveryTrace) {
            headers = headers.set("traceparent", "00-${attempt.traceId}-${attempt.spanId}-00")
        }
        val request = HttpClientRequest(HttpClientMethod.Post, peer.url, headers,
            HttpClientBody.Json(wireJson.encodeToString(result)))
        return withOutboxHttpAttempt(attempt) {
            exchange(request, "durable.result.http.attempt", attempt) { it == SenderResultPushAck(1, result) } != null
        }
    }

    private enum class Ack { MATCHED, MISMATCHED, MALFORMED, NO_VALID_RESPONSE, TIMEOUT, CANCELLED, ERROR }

    private suspend inline fun exchange(request: HttpClientRequest, event: String, attempt: OutboxHttpAttempt?,
        matches: (SenderResultPushAck) -> Boolean): SenderResultPushAck? {
        val logger = attemptLogger?.takeIf { runCatching { it.isEnabled(LogLevel.DEBUG) }.getOrDefault(false) }
        val started = logger?.let { TimeSource.Monotonic.markNow() }
        var outcome = Ack.NO_VALID_RESPONSE
        try {
            val onTimeout: (() -> Unit)? = if (logger == null) null else ({ outcome = Ack.TIMEOUT })
            val response = client.readDurableHttpBody(request, 64 * 1024, onTimeout) { it == 200 } ?: return null
            val ack = try {
                wireJson.decodeFromString<SenderResultPushAck>(response.text)
            } catch (_: IllegalArgumentException) {
                outcome = Ack.MALFORMED
                return null
            }
            outcome = if (matches(ack)) Ack.MATCHED else Ack.MISMATCHED
            return ack.takeIf { outcome == Ack.MATCHED }
        } catch (failure: TimeoutCancellationException) {
            outcome = Ack.TIMEOUT
            throw failure
        } catch (failure: CancellationException) {
            outcome = Ack.CANCELLED
            throw failure
        } catch (failure: Throwable) {
            outcome = Ack.ERROR
            throw failure
        } finally {
            // Never bind a worker's ambient request or the operator's reconciliation context.
            if (logger != null && started != null) runCatching {
                val fields = mutableMapOf<String, Any?>("outcome" to outcome.name,
                    "durationMillis" to started.elapsedNow().inWholeMilliseconds)
                if (attempt != null) {
                    fields["traceId"] = attempt.traceId
                    fields["spanId"] = attempt.spanId
                }
                logger.debug(event, fields)
            }
        }
    }
}

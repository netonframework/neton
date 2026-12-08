package neton.durable

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest

/** A RESULT carries evidence for an existing operation; it never requests another result. */
@Serializable
data class SenderResultPush(val operationId: String, val receipt: AsyncInboxReceipt)

/** Echo the exact scoped, immutable result only after its settlement has committed. */
@Serializable
data class SenderResultPushAck(val protocolVersion: Int, val result: SenderResultPush)

/** One attempt, using only an application-pinned route; the owner retains the original intent on an unknown response. */
class NetonHttpResultTransport(private val client: HttpClient, routes: Map<InboxScope, OutboxHttpPeer>) {
    private val routes = routes.toMap()

    suspend fun deliver(result: SenderResultPush): Boolean {
        val id = result.receipt.identity
        val peer = routes[InboxScope(id.namespace, id.tenant, id.source, id.target)] ?: return false
        if (!outboxUuid.matches(result.operationId) || result.receipt.state == AsyncInboxState.RECEIVED ||
            !result.receipt.matchesAsyncInboxResult(id) ||
            id.messageId.length !in 1..128 || id.invocationId.length !in 1..128 ||
            !inboxHash(id.requestDigest)) return false
        val request = HttpClientRequest(HttpClientMethod.Post, peer.url, HttpHeaders.of("Authorization" to peer.authorization),
            HttpClientBody.Json(Json.encodeToString(result)))
        val response = client.readDurableHttpBody(request, 64 * 1024) { it == 200 } ?: return false
        return try {
            Json.decodeFromString<SenderResultPushAck>(response.text) == SenderResultPushAck(1, result)
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}

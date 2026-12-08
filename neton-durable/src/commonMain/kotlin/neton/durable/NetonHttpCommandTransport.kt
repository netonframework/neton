package neton.durable

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.database.api.DbContext
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest

/** First request/result profile. QUERY never schedules a callback. */
@Serializable
data class DurableQueryCommand(val identity: DeliveryIdentity, val operationType: String,
    val schemaVersion: Int, val acceptUntil: Long, val payload: String,
    val kind: String, val replyMode: String) {
    init {
        require(kind == "COMMAND" && replyMode == "QUERY")
        require(identity.protocolVersion == 1 && inboxHash(identity.requestDigest))
        require(listOf(identity.messageId, identity.invocationId).all { it.length in 1..128 && '\u0000' !in it })
        require(operationType.matches(Regex("[a-zA-Z0-9_.-]{1,128}")) && schemaVersion > 0)
        require(acceptUntil in 1..253_402_300_799L && payload.length <= 8_192 && '\u0000' !in payload &&
            payload.encodeToByteArray(throwOnInvalidSequence = true).size <= 8_192)
    }

    internal fun scope(): InboxScope = InboxScope(identity.namespace, identity.tenant, identity.source, identity.target)
}

/** A dedicated authenticated scope, with no terminal callback sink for this query-only profile. */
class PostgresQueryCommandInbox(private val db: DbContext, private val scope: InboxScope,
    private val operationType: String, private val schemaVersion: Int, private val validatePayload: (String) -> Boolean) {
    private val inbox = AsyncInbox(db, scope)

    suspend fun accept(command: DurableQueryCommand): AsyncInboxReceipt {
        verify(command)
        require(validatePayload(command.payload))
        return inbox.accept(command.identity, command.acceptUntil, command.payload)
    }

    suspend fun query(command: DurableQueryCommand): AsyncInboxReceipt? {
        verify(command)
        return inbox.lookup(command.identity, command.acceptUntil)
    }

    suspend fun run(effect: suspend DbContext.(DeliveryIdentity, String) -> String) = inbox.runWorker(effect = effect)

    private suspend fun verify(command: DurableQueryCommand) {
        require(command.scope() == scope && command.operationType == operationType && command.schemaVersion == schemaVersion)
        check(!db.inTransaction()) { "Command ingress requires its own transactions" }
        require(command.identity.requestDigest == db.queryCommandDigest(command))
    }
}

internal suspend fun DbContext.queryCommandDigest(command: DurableQueryCommand): String =
    fetchAll("""
            SELECT encode(sha256(convert_to(jsonb_build_array('neton-command-query-v1',
                CAST(:operation AS text),CAST(:schema AS integer),CAST(:payload AS text))::text,'UTF8')),'hex') AS digest
    """.trimIndent(), mapOf("operation" to command.operationType, "schema" to command.schemaVersion, "payload" to command.payload))
        .single().string("digest")

/** A single transport attempt to a pinned peer. Null is unknown, never permission to use a new message ID. */
class NetonHttpQueryCommandTransport(private val client: HttpClient, peers: Map<InboxScope, OutboxHttpPeer>) {
    private val peers = peers.toMap()

    suspend fun deliver(command: DurableQueryCommand): AsyncInboxReceipt? = exchange(command, query = false)

    suspend fun query(command: DurableQueryCommand): AsyncInboxReceipt? = exchange(command, query = true)

    private suspend fun exchange(command: DurableQueryCommand, query: Boolean): AsyncInboxReceipt? {
        val peer = peers[command.scope()] ?: return null
        val url = if (query) peer.lookupUrl ?: return null else peer.url
        val request = HttpClientRequest(HttpClientMethod.Post, url, HttpHeaders.of("Authorization" to peer.authorization),
            HttpClientBody.Json(Json.encodeToString(command)))
        val response = client.readDurableHttpBody(request, 64 * 1024) { it == 200 || it == 202 } ?: return null
        return try {
            Json.decodeFromString<AsyncInboxReceipt>(response.text).takeIf {
                it.matchesAsyncInboxResult(command.identity) && (response.status == 202) == (it.state == AsyncInboxState.RECEIVED)
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

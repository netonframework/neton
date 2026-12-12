package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.database.api.DbContext
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.diagnostics.currentHttpTrace
import neton.logging.LogLevel
import neton.logging.Logger
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** QUERY never schedules a callback; CALLBACK names a pre-registered sender operation, not a URL. */
@Serializable
data class DurableCommand(val identity: DeliveryIdentity, val operationType: String,
    val schemaVersion: Int, val acceptUntil: Long, val payload: String,
    val kind: String, val replyMode: String, val callbackOperationId: String? = null) {
    init {
        require(kind == "COMMAND" && when (replyMode) {
            "QUERY" -> callbackOperationId == null
            "CALLBACK" -> callbackOperationId?.let(outboxUuid::matches) == true
            else -> false
        })
        require(identity.protocolVersion == 1 && inboxHash(identity.requestDigest))
        require(listOf(identity.messageId, identity.invocationId).all { it.length in 1..128 && '\u0000' !in it })
        require(operationType.matches(Regex("[a-zA-Z0-9_.-]{1,128}")) && schemaVersion > 0)
        require(acceptUntil in 1..253_402_300_799L && payload.length <= 8_192 && '\u0000' !in payload &&
            payload.encodeToByteArray(throwOnInvalidSequence = true).size <= 8_192)
    }

    internal fun scope(): InboxScope = InboxScope(identity.namespace, identity.tenant, identity.source, identity.target)
}

typealias DurableQueryCommand = DurableCommand

/** A dedicated authenticated scope, with no terminal callback sink for this query-only profile. */
class PostgresQueryCommandInbox private constructor(private val db: DbContext, private val scope: InboxScope,
    private val operationType: String, private val schemaVersion: Int, private val validatePayload: (String) -> Boolean,
    private val inbox: AsyncInbox) {
    constructor(db: DbContext, scope: InboxScope, operationType: String, schemaVersion: Int,
        validatePayload: (String) -> Boolean) :
        this(db, scope, operationType, schemaVersion, validatePayload, AsyncInbox(db, scope))

    /** Use the returned instance for both admission and processing. Requires V037. */
    fun withEffectTracing() = PostgresQueryCommandInbox(db, scope, operationType, schemaVersion,
        validatePayload, inbox.withEffectTracing())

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
        require(command.replyMode == "QUERY")
        require(command.scope() == scope && command.operationType == operationType && command.schemaVersion == schemaVersion)
        check(!db.inTransaction()) { "Command ingress requires its own transactions" }
        require(command.identity.requestDigest == db.queryCommandDigest(command))
    }
}

/** Scope and invocation must be dedicated to this trusted, pre-registered callback operation. */
class PostgresCallbackCommandInbox(private val db: DbContext, private val scope: InboxScope,
    private val operationType: String, private val schemaVersion: Int, private val invocationId: String,
    private val senderOperationId: String, private val sendUntil: Long, private val validatePayload: (String) -> Boolean) {
    init {
        require(outboxUuid.matches(senderOperationId) && sendUntil in 1..253_402_300_799L)
        require(invocationId.length in 1..128 && '\u0000' !in invocationId)
    }
    private val queue = PostgresResultOutbox(db, scope)
    private val payloadPrefix = "$senderOperationId:"
    private val inbox = AsyncInbox(db, scope, AsyncInboxTerminalSink { tx, receipt ->
        check(receipt.identity.invocationId == invocationId)
        queue.enqueue(tx, SenderResultPush(senderOperationId, receipt), sendUntil)
    })

    suspend fun accept(command: DurableCommand): AsyncInboxReceipt {
        verify(command)
        require(validatePayload(command.payload))
        val trace = currentHttpTrace()?.let { OutboxDeliveryTrace(it.traceId, it.spanId) }
        return inbox.acceptAt(command.identity, command.acceptUntil, payloadPrefix + command.payload, trace, queue)
    }

    suspend fun query(command: DurableCommand): AsyncInboxReceipt? {
        verify(command)
        return inbox.lookup(command.identity, command.acceptUntil)
    }

    suspend fun run(rejectionLeaseMillis: Long? = null, effect: suspend DbContext.(DeliveryIdentity, String) -> String) =
        runEffects(inbox, rejectionLeaseMillis, effect)

    /** Requires V037, including on a replacement worker after cutover. */
    suspend fun runWithEffectTracing(rejectionLeaseMillis: Long? = null,
        effect: suspend DbContext.(DeliveryIdentity, String) -> String) =
        runEffects(inbox.withEffectTracing(), rejectionLeaseMillis, effect)

    private suspend fun runEffects(worker: AsyncInbox, rejectionLeaseMillis: Long?,
        effect: suspend DbContext.(DeliveryIdentity, String) -> String) =
        worker.runWorker(rejectionLeaseMillis = rejectionLeaseMillis) { identity, payload ->
            check(payload.startsWith(payloadPrefix)) { "Callback operation no longer matches the accepted command" }
            effect(identity, payload.removePrefix(payloadPrefix))
        }

    suspend fun dispatchResults(transport: NetonHttpResultTransport, onWorkerFailure: () -> Unit = {}) =
        queue.run(transport, onWorkerFailure)

    private suspend fun verify(command: DurableCommand) {
        check(!db.inTransaction()) { "Command ingress requires its own transactions" }
        require(command.scope() == scope && command.operationType == operationType && command.schemaVersion == schemaVersion &&
            command.replyMode == "CALLBACK" && command.identity.invocationId == invocationId &&
            command.callbackOperationId == senderOperationId && command.acceptUntil <= sendUntil)
        require(command.identity.requestDigest == db.callbackCommandDigest(command))
    }
}

internal suspend fun DbContext.callbackCommandDigest(command: DurableCommand): String =
    fetchAll("""
        SELECT encode(sha256(convert_to(jsonb_build_array('neton-command-callback-v1',CAST(:operation AS text),
            CAST(:schema AS integer),CAST(:payload AS text))::text,'UTF8')),'hex') AS digest
    """.trimIndent(), mapOf("operation" to command.operationType, "schema" to command.schemaVersion,
        "payload" to command.payload)).single().string("digest")

internal suspend fun DbContext.queryCommandDigest(command: DurableQueryCommand): String =
    fetchAll("""
            SELECT encode(sha256(convert_to(jsonb_build_array('neton-command-query-v1',
                CAST(:operation AS text),CAST(:schema AS integer),CAST(:payload AS text))::text,'UTF8')),'hex') AS digest
    """.trimIndent(), mapOf("operation" to command.operationType, "schema" to command.schemaVersion, "payload" to command.payload))
        .single().string("digest")

/**
 * A single transport attempt to a pinned peer. Null is unknown, never permission to use a new message ID.
 * The optional nonblocking logger observes responses, not durable settlement or pinned receipt checks.
 */
class NetonHttpCommandTransport(private val client: HttpClient, peers: Map<InboxScope, OutboxHttpPeer>,
    private val attemptLogger: Logger?) {
    constructor(client: HttpClient, peers: Map<InboxScope, OutboxHttpPeer>) : this(client, peers, null)

    private val peers = peers.toMap()
    internal fun lookupTargets(scope: OutboxScope): List<String> = peers.entries.mapNotNull { (id, peer) ->
        id.target.takeIf { id.namespace == scope.namespace && id.tenant == scope.tenant &&
            id.source == scope.caller && peer.lookupUrl != null }
    }

    suspend fun deliver(command: DurableQueryCommand): AsyncInboxReceipt? = exchange(command, query = false)

    suspend fun query(command: DurableQueryCommand): AsyncInboxReceipt? = exchange(command, query = true)

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun exchange(command: DurableQueryCommand, query: Boolean): AsyncInboxReceipt? {
        val peer = peers[command.scope()] ?: return null
        val url = if (query) peer.lookupUrl ?: return null else peer.url
        val trace = currentCoroutineContext()[OutboxDeliveryTrace]
        val attempt = trace?.let { OutboxHttpAttempt(it.traceId, Uuid.random().toHexString().take(16), it.parentSpanId) }
        var headers = HttpHeaders.of("Authorization" to peer.authorization)
        if (attempt != null && peer.propagateDeliveryTrace) {
            headers = headers.set("traceparent", "00-${attempt.traceId}-${attempt.spanId}-00")
        }
        val request = HttpClientRequest(HttpClientMethod.Post, url, headers,
            HttpClientBody.Json(Json.encodeToString(command)))
        return withOutboxHttpAttempt(attempt) {
            val logger = attemptLogger?.takeIf { runCatching { it.isEnabled(LogLevel.DEBUG) }.getOrDefault(false) }
            if (logger == null) readReceipt(request, command) else observedReceipt(logger, request, command, query, attempt)
        }
    }

    private enum class Outcome { RECEIVED_RESPONSE, TERMINAL_RESPONSE, MISMATCHED, MALFORMED, NO_VALID_RESPONSE, TIMEOUT, CANCELLED, ERROR }

    private suspend fun observedReceipt(logger: Logger, request: HttpClientRequest,
        command: DurableCommand, query: Boolean, attempt: OutboxHttpAttempt?): AsyncInboxReceipt? {
        val started = TimeSource.Monotonic.markNow()
        var outcome = Outcome.ERROR
        try {
            return readReceipt(request, command) { outcome = it }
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
                logger.debug(if (query) "durable.command.http.lookup" else "durable.command.http.attempt", fields)
            }
        }
    }

    private suspend fun readReceipt(request: HttpClientRequest, command: DurableCommand,
        observe: ((Outcome) -> Unit)? = null): AsyncInboxReceipt? {
        var missingReceipt = Outcome.NO_VALID_RESPONSE
        val onTimeout: (() -> Unit)? = if (observe == null) null else ({ missingReceipt = Outcome.TIMEOUT })
        val response = client.readDurableHttpBody(request, 64 * 1024, onTimeout) { it == 200 || it == 202 }
        if (response == null) {
            observe?.invoke(missingReceipt)
            return null
        }
        val receipt = try {
            Json.decodeFromString<AsyncInboxReceipt>(response.text)
        } catch (_: IllegalArgumentException) {
            observe?.invoke(Outcome.MALFORMED)
            return null
        }
        if (!receipt.matchesAsyncInboxResult(command.identity) || (response.status == 202) != (receipt.state == AsyncInboxState.RECEIVED)) {
            observe?.invoke(Outcome.MISMATCHED)
            return null
        }
        observe?.invoke(if (receipt.state == AsyncInboxState.RECEIVED) Outcome.RECEIVED_RESPONSE else Outcome.TERMINAL_RESPONSE)
        return receipt
    }
}

typealias NetonHttpQueryCommandTransport = NetonHttpCommandTransport

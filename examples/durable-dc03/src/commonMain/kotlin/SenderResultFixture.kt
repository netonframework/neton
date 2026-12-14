import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.durable.AsyncInboxReceipt
import neton.durable.CommandHandoffObservation
import neton.durable.DeliveryIdentity
import neton.durable.DurableStoragePaused
import neton.durable.InboxResultTarget
import neton.durable.InboxScope
import neton.durable.InboxTargetResult
import neton.durable.NetonHttpResultTransport
import neton.durable.OutboxHttpPeer
import neton.durable.OutboxScope
import neton.durable.OutboxWriterUnavailable
import neton.durable.SenderResultPlanStatus
import neton.durable.SenderResultPush
import neton.durable.SenderResultPushAck
import neton.durable.SenderResultProofRequest
import neton.durable.SenderResultReconciliation
import neton.durable.SenderTargetResults
import neton.durable.SubmissionConflict
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.routing.post

@Serializable
internal data class FixtureResultRegistration(val key: String, val targets: List<InboxResultTarget>, val retentionUntil: Long)
@Serializable
private data class FixtureResultQuery(val operationId: String, val target: String = "",
    val waitMillis: Long = 0)
@Serializable
private data class FixtureResultEnvelope(val identity: DeliveryIdentity, val amount: Int, val expiresAt: Long)

/** Observe existing Async Inbox receipts through trusted query routes or receiver-bound push credentials. */
internal fun RequestEngine.senderResultFixture(store: SenderTargetResults, client: HttpClient, auth: String,
    peers: Map<String, String>, pushAuth: Map<String, String>, pushUrls: Map<String, String>) {
    require(peers.keys == setOf("ledger", "audit"))
    require(pushAuth.values.toSet().size == pushAuth.size && auth !in pushAuth.values)
    val resultEvidenceAllowed = MutableStateFlow(true)
    if (neton.core.config.getEnv("DC03_SENDER_EVIDENCE_POLICY") == "1") post("/fixture/sender-evidence-policy") { ctx ->
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
        } else {
            resultEvidenceAllowed.value = ctx.request.text() == "allow"
            ctx.response.text("updated")
        }
    }
    if (pushAuth.isNotEmpty()) post("/outbox/results/proof") { ctx ->
        val authorization = ctx.request.headers["Authorization"]
        if (authorization !in pushAuth.values) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        try {
            val proof = Json.decodeFromString<SenderResultProofRequest>(ctx.request.text())
            val result = store.proveObservedResult(proof) { scope, _, identity ->
                identity.namespace == scope.namespace && identity.tenant == scope.tenant &&
                    identity.source == scope.caller && pushAuth[identity.target] == authorization
            }
            if (result == null) {
                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                ctx.response.text("UNKNOWN")
            } else ctx.response.text(Json.encodeToString(result), "application/json")
        } catch (_: IllegalArgumentException) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("INVALID")
        }
    }
    val pushRoutes = if (pushAuth.isEmpty()) emptyList() else listOf("observe", "handoff")
    for (op in pushRoutes) post("/outbox/results/$op") { ctx ->
        val authorization = ctx.request.headers["Authorization"]
        if (authorization !in pushAuth.values) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        try {
            val cmd = Json.decodeFromString<SenderResultPush>(ctx.request.text())
            fun allowed(scope: OutboxScope, identity: DeliveryIdentity) =
                resultEvidenceAllowed.value && identity.namespace == scope.namespace && identity.tenant == scope.tenant &&
                    identity.source == scope.caller && pushAuth[identity.target] == authorization
            if (op == "handoff") {
                val result = store.observeCommandHandoff(cmd.operationId, cmd.receipt, { resultEvidenceAllowed.value }) {
                    scope, _, identity -> allowed(scope, identity)
                }
                ctx.response.status = when (result) {
                    CommandHandoffObservation.APPLIED, CommandHandoffObservation.ALREADY_APPLIED -> HttpStatus.OK
                    CommandHandoffObservation.CONFLICT -> HttpStatus.CONFLICT
                    CommandHandoffObservation.UNKNOWN -> HttpStatus.SERVICE_UNAVAILABLE
                    CommandHandoffObservation.FORBIDDEN -> HttpStatus.FORBIDDEN
                    CommandHandoffObservation.EXPIRED -> HttpStatus.GONE
                }
                return@post ctx.response.text(result.name)
            }
            val result = store.observePushedResult(cmd.operationId, cmd.receipt, { resultEvidenceAllowed.value }) {
                scope, _, identity -> allowed(scope, identity)
            }
            ctx.response.status = when (result) {
                SenderResultReconciliation.APPLIED, SenderResultReconciliation.ALREADY_APPLIED -> HttpStatus.OK
                SenderResultReconciliation.FORBIDDEN -> HttpStatus.FORBIDDEN
                SenderResultReconciliation.UNKNOWN -> HttpStatus.SERVICE_UNAVAILABLE
                SenderResultReconciliation.EXPIRED -> HttpStatus.GONE
                else -> HttpStatus.CONFLICT
            }
            if (result == SenderResultReconciliation.APPLIED || result == SenderResultReconciliation.ALREADY_APPLIED)
                ctx.response.text(Json.encodeToString(SenderResultPushAck(1, cmd)), "application/json")
            else ctx.response.text(result.name)
        } catch (_: DurableStoragePaused) {
            println("RESULT_SETTLEMENT_PAUSED reason=DISK_FULL")
            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
            ctx.response.text("STORAGE_PAUSED:DISK_FULL")
        } catch (_: IllegalArgumentException) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("INVALID")
        }
    }
    if (pushUrls.isNotEmpty()) {
        val transport = NetonHttpResultTransport(client, pushUrls.map { (target, url) ->
            InboxScope("dc03", "local", "orders", target) to OutboxHttpPeer(url, checkNotNull(pushAuth[target]))
        }.toMap())
        post("/outbox/results/transmit") { ctx ->
            if (ctx.request.headers["Authorization"] != auth) {
                ctx.response.status = HttpStatus.UNAUTHORIZED
                return@post ctx.response.text("unauthorized")
            }
            val result = Json.decodeFromString<SenderResultPush>(ctx.request.text())
            if (transport.deliver(result)) ctx.response.text("CONFIRMED")
            else {
                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                ctx.response.text("UNKNOWN")
            }
        }
    }
    val firstSnapshot = kotlinx.coroutines.CompletableDeferred<String>()
    post("/outbox/results/snapshot") { ctx ->
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        ctx.response.text(kotlinx.coroutines.withTimeout(3000) { firstSnapshot.await() })
    }
    for (op in listOf("register", "status", "reconcile")) post("/outbox/results/$op") { ctx ->
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
        } else try {
            val wire = ctx.request.text()
            if (op == "register") {
                val cmd = Json.decodeFromString<FixtureResultRegistration>(wire)
                require(cmd.targets.all { it.identity.target in peers })
                ctx.response.text(store.register(cmd.key, cmd.targets, cmd.retentionUntil).operationId)
            } else {
                val cmd = Json.decodeFromString<FixtureResultQuery>(wire)
                var checks = 0
                val response = if (op == "status") {
                    val access = neton.durable.OutboxReadAccess { _, id ->
                        checks++
                        if (cmd.waitMillis > 0 && checks == 3) firstSnapshot.complete(id)
                        true
                    }
                    val observation = if (cmd.target.isEmpty()) store.awaitResults(cmd.operationId, cmd.waitMillis, access)
                        else store.awaitResult(cmd.operationId, cmd.target, cmd.waitMillis, access)
                    Json.encodeToString<SenderResultPlanStatus>(observation)
                } else store.reconcile(cmd.operationId, cmd.target, { _, _ -> true }) { target ->
                    val name = target.identity.target
                    val body = FixtureResultEnvelope(target.identity, if (name == "ledger") 7 else 13, target.acceptUntil)
                    val result = client.request(HttpClientRequest(HttpClientMethod.Post,
                        checkNotNull(peers[name]) + "/async/result", HttpHeaders.of("Authorization" to auth),
                        HttpClientBody.Json(Json.encodeToString(body))))
                    when (result.statusCode) {
                        200, 202 -> InboxTargetResult.Observed(Json.decodeFromString<AsyncInboxReceipt>(result.body))
                        409 -> InboxTargetResult.Conflict
                        else -> InboxTargetResult.Unknown
                    }
                }.name
                ctx.response.text(response)
            }
        } catch (_: SubmissionConflict) {
            ctx.response.status = HttpStatus.CONFLICT
            ctx.response.text("CONFLICT")
        } catch (_: OutboxWriterUnavailable) {
            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
            ctx.response.text("UNKNOWN")
        } catch (_: DurableStoragePaused) {
            println("RESULT_OPERATION_PAUSED reason=DISK_FULL")
            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
            ctx.response.text("STORAGE_PAUSED:DISK_FULL")
        } catch (_: IllegalArgumentException) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("INVALID")
        }
    }
}

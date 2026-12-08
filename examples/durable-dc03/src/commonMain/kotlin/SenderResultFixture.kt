import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.durable.AsyncInboxReceipt
import neton.durable.DeliveryIdentity
import neton.durable.InboxResultTarget
import neton.durable.InboxTargetResult
import neton.durable.OutboxWriterUnavailable
import neton.durable.SenderResultPlanStatus
import neton.durable.SenderTargetResults
import neton.durable.SubmissionConflict
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.routing.post

@Serializable
private data class FixtureResultRegistration(val key: String, val targets: List<InboxResultTarget>, val retentionUntil: Long)
@Serializable
private data class FixtureResultQuery(val operationId: String, val target: String = "")
@Serializable
private data class FixtureResultEnvelope(val identity: DeliveryIdentity, val amount: Int, val expiresAt: Long)

/** Observe only the existing remote Async Inbox endpoint, using trusted fixture routes. */
internal fun RequestEngine.senderResultFixture(store: SenderTargetResults, client: HttpClient, auth: String,
    peers: Map<String, String>) {
    require(peers.keys == setOf("ledger", "audit"))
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
                val response = if (op == "status") Json.encodeToString<SenderResultPlanStatus>(
                    store.status(cmd.operationId) { _, _ -> true })
                else store.reconcile(cmd.operationId, cmd.target, { _, _ -> true }) { target ->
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
        } catch (_: IllegalArgumentException) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("INVALID")
        }
    }
}

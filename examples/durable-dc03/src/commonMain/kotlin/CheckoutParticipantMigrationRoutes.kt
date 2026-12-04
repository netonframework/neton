import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.database.api.DbContext
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.routing.post
import kotlin.coroutines.cancellation.CancellationException

private const val participantRoute = "/saga/participant-migration"
private val participantResource = Regex("[A-Za-z0-9_-]{1,96}")
private val participantKey = Regex("[0-9a-f]{32}")
private val participantOrigin = Regex("https://(?:[A-Za-z0-9.-]+|\\[[0-9a-fA-F:]+\\])(?::[0-9]{1,5})?|http://(?:127\\.0\\.0\\.1|\\[::1\\])(?::[0-9]{1,5})?")

internal data class CheckoutParticipantPeer(val incarnation: String, val origin: String, val authorization: String) {
    init { require(participantResource.matches(incarnation) && participantOrigin.matches(origin) && authorization.isNotBlank()) }
}

/** Install on a stock/payment server only. The client must not follow redirects. */
internal fun RequestEngine.checkoutParticipantMigrationRoutes(
    db: DbContext, client: HttpClient, role: String, incarnation: String,
    peer: CheckoutParticipantPeer, operatorAuthorization: String, groupedStandby: Boolean? = null,
) {
    require(role in setOf("stock", "payment") && participantResource.matches(incarnation) && incarnation != peer.incarnation)
    require(operatorAuthorization.isNotBlank())
    val move = CheckoutParticipantMigration(db, incarnation, role)
    val json = Json { encodeDefaults = true }

    suspend fun peerRead(operation: String, plan: CheckoutParticipantPlan): String? = try {
        withTimeoutOrNull(8_000) {
            val response = client.request(HttpClientRequest(HttpClientMethod.Post, "${peer.origin}$participantRoute/$operation",
                HttpHeaders.of("Authorization" to peer.authorization),
                HttpClientBody.Json(json.encodeToString(CheckoutParticipantPlan.serializer(), plan))))
            response.body.takeIf { response.statusCode == 200 }
        }
    } catch (_: HttpClientException) { null }

    for (operation in listOf("reserve", "reserved", "retire", "retirement", "activate")) post("$participantRoute/$operation") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != operatorAuthorization) {
            ctx.response.status = HttpStatus.FORBIDDEN
            ctx.response.text("FORBIDDEN")
            return@post null
        }
        val plan = try {
            json.decodeFromString(CheckoutParticipantPlan.serializer(), ctx.request.text())
        } catch (_: IllegalArgumentException) { null }
        val isSource = operation == "retire" || operation == "retirement"
        val source = if (isSource) incarnation else peer.incarnation
        val target = if (isSource) peer.incarnation else incarnation
        if (plan == null || (groupedStandby != null && groupedStandby == isSource) ||
            plan.role != role || plan.source != source || plan.target != target || plan.version != 1 ||
            !participantKey.matches(plan.saga) || !participantKey.matches(plan.id)) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("INVALID_PLAN")
            return@post null
        }
        val (status, body) = try {
            when (operation) {
                "reserve" -> {
                    move.reserve(plan)
                    HttpStatus.OK to "RESERVED"
                }
                "reserved" -> if (move.reserved(plan)) HttpStatus.OK to "RESERVED" else HttpStatus.NOT_FOUND to "NOT_RESERVED"
                "retirement" -> move.retirement(plan)?.let { HttpStatus.OK to it } ?: (HttpStatus.NOT_FOUND to "NOT_RETIRED")
                "retire" -> {
                    val prior = move.retirement(plan)
                    when {
                        prior != null -> HttpStatus.OK to prior
                        peerRead("reserved", plan) == "RESERVED" -> HttpStatus.OK to move.retire(plan)
                        else -> HttpStatus.SERVICE_UNAVAILABLE to "RESERVATION_NOT_CONFIRMED"
                    }
                }
                else -> move.activate(plan) { peerRead("retirement", plan) }?.let { HttpStatus.OK to it }
                    ?: (HttpStatus.SERVICE_UNAVAILABLE to "RETIREMENT_NOT_CONFIRMED")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Do not disclose SQL details or equate a response failure with rollback.
            HttpStatus.SERVICE_UNAVAILABLE to "NOT_CONFIRMED"
        }
        ctx.response.status = status
        if (status == HttpStatus.OK && isSource) ctx.response.text(body, "application/json; charset=utf-8")
        else ctx.response.text(body)
    }
}

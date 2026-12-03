import kotlinx.serialization.json.Json
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.durable.OutboxAuthorityRead
import neton.durable.OutboxOperationStatus
import neton.durable.OutboxReadAccess
import neton.durable.OutboxScope
import neton.routing.post

private val authorityOperationUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/** Fixture registration only; applications provide their own current scope and permission policy. */
internal fun RequestEngine.outboxAuthorityStatusRoute(read: OutboxAuthorityRead, scope: OutboxScope, auth: String) {
    require(auth.isNotBlank())
    post("/outbox/authority-status/{operationId}") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
            return@post null
        }
        val id = ctx.request.pathParam("operationId")
        if (id == null || !authorityOperationUuid.matches(id)) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("invalid operation id")
            return@post null
        }
        val observation = read.status(scope, id, OutboxReadAccess { observedScope, observedId ->
            observedScope == scope && observedId == id && ctx.request.headers["Authorization"] == auth
        })
        if (observation == OutboxOperationStatus.Unknown) ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
        if (observation == OutboxOperationStatus.Forbidden) ctx.response.status = HttpStatus.FORBIDDEN
        ctx.response.text(Json.encodeToString<OutboxOperationStatus>(observation), "application/json; charset=utf-8")
    }
}

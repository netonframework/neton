import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.AuthorityLookup
import neton.durable.InboxAuthorityRead
import neton.durable.InboxScope
import neton.durable.InboxUnavailable
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.ResultPoolMigration
import neton.durable.ResultPoolMigrationPlan
import neton.durable.ResultPoolMove
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
private data class PoolFixtureRequest(val plan: ResultPoolMigrationPlan, val version: Long = 0,
    val scope: InboxScope? = null, val receipt: String? = null)

internal fun resultPoolFixture(args: Array<String>, port: Int, auth: String, source: DbContext, target: DbContext) {
    val from = ResultPoolMigration(source, "result-pool-source", 1)
    val to = ResultPoolMigration(target, "result-pool-target", 2, "8ccaab66-2096-4d8b-9e70-e4116257b588")
    Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text("control") }
            for (op in listOf("reserve", "freeze", "copy", "retire", "open", "activation", "lookup")) {
                post("/pool/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    try {
                        val body = ctx.request.text()
                        val result = when (op) {
                            "reserve" -> Json.encodeToString(to.reserveTarget(Json.decodeFromString<ResultPoolMove>(body)))
                            "freeze" -> Json.encodeToString(from.freeze(Json.decodeFromString<ResultPoolMove>(body),
                                "source-controller", 120_000, to::offer))
                            else -> {
                                val input = Json.decodeFromString<PoolFixtureRequest>(body)
                                val plan = input.plan
                                val sourceOwner = MigrationAuthority(plan.cutover.migration, plan.cutover.planDigest, "source-controller")
                                val targetOwner = sourceOwner.copy(controllerToken = "target-controller")
                                when (op) {
                                    "copy" -> {
                                        to.bindTarget(plan, "target-controller", 120_000, from::frozen)
                                        var cursor = 0L
                                        var version = 0L
                                        while (true) {
                                            val page = from.exportPage(plan, cursor, 1) ?: break
                                            val batch = MigrationBatch("pool-page-$cursor", page.digest, version, cursor,
                                                cursor + page.page.rowCount)
                                            val accepted = to.copy(targetOwner, plan, batch, page)
                                            check(accepted.cursor == batch.nextCursor && accepted.manifestVersion == version + 1)
                                            cursor = accepted.cursor
                                            version = accepted.manifestVersion
                                        }
                                        check(to.verify(targetOwner, plan, version))
                                        version.toString()
                                    }
                                    "retire" -> Json.encodeToString(from.retire(sourceOwner, plan, to::reservation))
                                    "open" -> Json.encodeToString(to.activate(targetOwner, plan, input.version, from::retirement))
                                    "activation" -> to.activation(plan, input.version)?.let { Json.encodeToString(it) } ?: "UNKNOWN"
                                    else -> {
                                        val scope = checkNotNull(input.scope)
                                        val lookup = InboxAuthorityRead(target, plan.inbox(scope), input.version) { from.retirement(plan) }
                                        when (val row = lookup.lookupResultDelivery(checkNotNull(input.receipt))) {
                                            is AuthorityLookup.Found -> row.value.state.name
                                            AuthorityLookup.NotFound -> "NOT_FOUND"
                                            AuthorityLookup.Unknown -> "UNKNOWN"
                                        }
                                    }
                                }
                            }
                        }
                        ctx.response.text(result)
                    } catch (_: MigrationBatchConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("REFUSED")
                    } catch (_: InboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("BUSY")
                    }
                }
            }
        }
    }
}

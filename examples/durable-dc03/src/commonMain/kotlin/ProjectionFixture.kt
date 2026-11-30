import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.CommittedDelivery
import neton.durable.DeliveryConflict
import neton.durable.DeliveryExpired
import neton.durable.DeliveryIdentity
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
private data class ProjectionEvent(
    val schema: Int, val generation: Long, val version: Long, val delta: Int,
    val identity: DeliveryIdentity, val expiresAt: Long,
)

private class ProjectionConflict : Exception()

/** Deliberately one ordered stream; the application owns the authoritative snapshot. */
internal fun projectionFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val inbox = CommittedDelivery(db)
    Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { ctx -> ctx.response.text("projection") }
            get("/projection") { ctx ->
                val min = ctx.request.queryParams["minVersion"]?.toLongOrNull() ?: 0
                val row = db.fetchAll("""
                    SELECT g.generation,g.version,g.balance FROM projection_head h
                    JOIN projection_generation g ON g.generation=h.generation WHERE h.id=1
                """.trimIndent()).single()
                if (row.long("version") < min) ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text(listOf(row.long("generation"), row.long("version"), row.long("balance")).joinToString("|"))
            }
            for (action in listOf("event", "rebuild", "activate")) post("/projection/$action") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    ctx.response.text("FORBIDDEN")
                } else try {
                    if (action == "event") {
                        val message = Json.decodeFromString<ProjectionEvent>(ctx.request.text())
                        require(message.schema == 1 && message.generation > 0 && message.version > 0 && message.delta in -1_000..1_000)
                        val id = message.identity
                        require(id.namespace == "projection" && id.tenant == "local" && id.source == "ledger" &&
                            id.target == "generation-${message.generation}")
                        val canonical = "projection:v1:${message.generation}:${message.version}:${message.delta}"
                        val expected = db.fetchAll("SELECT encode(sha256(convert_to(:wire,'UTF8')),'hex') AS digest",
                            mapOf("wire" to canonical)).single().string("digest")
                        require(id.requestDigest == expected)
                        val generation = mapOf("gen" to message.generation)
                        val receipt = inbox.receiveGuarded(id, message.expiresAt, before = {
                            // The same head lock orders event application and atomic cutover.
                            fetchAll("SELECT generation FROM projection_head WHERE id=1 FOR UPDATE")
                        }) {
                            val applied = execute("""
                                UPDATE projection_generation SET version=:version,balance=balance+:delta
                                WHERE generation=:gen AND NOT retired AND version=:previous
                            """.trimIndent(), generation + mapOf("version" to message.version,
                                "previous" to message.version - 1, "delta" to message.delta))
                            if (applied != 1L) throw ProjectionConflict()
                        }
                        ctx.response.text(Json.encodeToString(receipt))
                    } else {
                        val target = ctx.request.text().toLong()
                        require(target > 0)
                        db.transaction {
                            val current = fetchAll("SELECT generation FROM projection_head WHERE id=1 FOR UPDATE")
                                .single().long("generation")
                            if (target <= current) throw ProjectionConflict()
                            val generation = mapOf("gen" to target)
                            if (action == "rebuild") {
                                if (execute("""
                                    INSERT INTO projection_generation(generation,version,balance)
                                    SELECT :gen,version,balance FROM projection_authority WHERE id=1
                                    ON CONFLICT DO NOTHING
                                """.trimIndent(), generation) != 1L) throw ProjectionConflict()
                            } else {
                                val authority = fetchAll("SELECT version,balance FROM projection_authority WHERE id=1 FOR SHARE").single()
                                val next = fetchAll("SELECT version,balance FROM projection_generation WHERE generation=:gen AND NOT retired",
                                    generation).singleOrNull() ?: throw ProjectionConflict()
                                val previous = fetchAll("SELECT version FROM projection_generation WHERE generation=:gen",
                                    mapOf("gen" to current)).single()
                                if (next.long("version") != authority.long("version") ||
                                    next.long("balance") != authority.long("balance") ||
                                    next.long("version") < previous.long("version")) throw ProjectionConflict()
                                execute("UPDATE projection_head SET generation=:gen WHERE id=1", generation)
                                execute("UPDATE projection_generation SET retired=true WHERE generation=:gen", mapOf("gen" to current))
                            }
                        }
                        ctx.response.text("OK")
                    }
                } catch (_: ProjectionConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("PROJECTION_CONFLICT")
                } catch (_: DeliveryConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("DELIVERY_CONFLICT")
                } catch (_: DeliveryExpired) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("DELIVERY_EXPIRED")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
        }
    }
}

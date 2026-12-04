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
    val identity: DeliveryIdentity, val expiresAt: Long, val partition: String = "main",
) {
    val canonical: String get() = if (partition == "main" && schema == 1) {
        "projection:v1:$generation:$version:$delta"
    } else "projection:event:$partition:$schema:$generation:$version:$delta"
    val target: String get() = if (partition == "main") "generation-$generation"
        else "partition-$partition:generation-$generation"
}

private class ProjectionConflict : Exception()

private val partitionName = Regex("[a-z][a-z0-9-]{0,31}")

private suspend fun DbContext.lockProjectionHead(partition: String): Long = fetchAll(
    "SELECT generation FROM projection_head WHERE partition_key=:part FOR UPDATE", mapOf("part" to partition),
).singleOrNull()?.long("generation") ?: throw IllegalArgumentException("unknown partition")

private suspend fun DbContext.quarantine(message: ProjectionEvent, reason: String) = transaction {
    lockProjectionHead(message.partition)
    val id = message.identity
    val scope = mapOf("part" to message.partition, "gen" to message.generation)
    val identity = mapOf("msg" to id.messageId, "op" to id.invocationId)
    val existing = fetchAll("""
        SELECT message_id,invocation_id,digest,expires_at FROM projection_quarantine
        WHERE partition_key=:part AND generation=:gen
    """.trimIndent(), scope).singleOrNull()
    if (existing != null) {
        if (existing.string("message_id") != id.messageId || existing.string("invocation_id") != id.invocationId ||
            existing.string("digest") != id.requestDigest || existing.long("expires_at") != message.expiresAt) {
            throw ProjectionConflict()
        }
        return@transaction
    }
    if (fetchAll("""
        SELECT 1 FROM nd_dc03_inbox WHERE namespace='projection' AND tenant='local' AND source_id='ledger'
          AND target_id=:target AND (message_id=:msg OR invocation_id=:op) LIMIT 1
    """.trimIndent(), identity + ("target" to id.target)).isNotEmpty()) throw DeliveryConflict()
    if (execute("""
        INSERT INTO projection_quarantine(partition_key,generation,version,message_id,invocation_id,digest,expires_at,reason)
        SELECT :part,:gen,:version,:msg,:op,:digest,:expiry,:reason FROM projection_generation
        WHERE partition_key=:part AND generation=:gen AND NOT retired AND version=:version-1
          AND :expiry > extract(epoch from clock_timestamp())
    """.trimIndent(), scope + identity + mapOf("version" to message.version, "digest" to id.requestDigest,
        "expiry" to message.expiresAt, "reason" to reason)) != 1L) throw ProjectionConflict()
}

/** One ordered stream per partition; the application owns its authoritative snapshot. */
internal fun projectionFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val inbox = CommittedDelivery(db)
    Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { ctx -> ctx.response.text("projection") }
            get("/projection") { ctx ->
                val min = ctx.request.queryParams["minVersion"]?.toLongOrNull() ?: 0
                val partition = ctx.request.queryParams["partition"] ?: "main"
                val row = db.fetchAll("""
                    SELECT g.generation,g.version,g.balance FROM projection_head h
                    JOIN projection_generation g USING (partition_key,generation) WHERE h.partition_key=:part
                """.trimIndent(), mapOf("part" to partition)).singleOrNull()
                if (row == null) {
                    ctx.response.status = HttpStatus.NOT_FOUND
                    ctx.response.text("NOT_FOUND")
                } else {
                    if (row.long("version") < min) ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text(listOf(row.long("generation"), row.long("version"), row.long("balance")).joinToString("|"))
                }
            }
            get("/projection/quarantine") { ctx ->
                val partition = ctx.request.queryParams["partition"] ?: "main"
                val generation = ctx.request.queryParams["generation"]?.toLongOrNull()
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    ctx.response.text("FORBIDDEN")
                } else if (generation == null || generation <= 0 || !partitionName.matches(partition)) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                } else {
                    val row = db.fetchAll("""
                        SELECT version,message_id,reason FROM projection_quarantine WHERE partition_key=:part AND generation=:gen
                    """.trimIndent(), mapOf("part" to partition, "gen" to generation)).singleOrNull()
                    if (row == null) {
                        ctx.response.status = HttpStatus.NOT_FOUND
                        ctx.response.text("NOT_FOUND")
                    } else ctx.response.text(Json.encodeToString(mapOf("messageId" to row.string("message_id"),
                        "version" to row.long("version").toString(), "reason" to row.string("reason"))))
                }
            }
            for (action in listOf("event", "rebuild", "activate")) post("/projection/$action") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    ctx.response.text("FORBIDDEN")
                } else try {
                    if (action == "event") {
                        val message = Json.decodeFromString<ProjectionEvent>(ctx.request.text())
                        require(partitionName.matches(message.partition) && message.generation > 0 && message.version > 0)
                        val id = message.identity
                        require(id.protocolVersion == 1 && id.namespace == "projection" && id.tenant == "local" &&
                            id.source == "ledger" && id.target == message.target && id.messageId.length in 1..128 &&
                            id.invocationId.length in 1..128)
                        val expected = db.fetchAll("SELECT encode(sha256(convert_to(:wire,'UTF8')),'hex') AS digest",
                            mapOf("wire" to message.canonical)).single().string("digest")
                        require(id.requestDigest == expected)
                        val reason = when {
                            message.schema != 1 -> "UNSUPPORTED_SCHEMA"
                            message.delta !in -1_000..1_000 -> "INVALID_DELTA"
                            else -> null
                        }
                        if (reason != null) {
                            db.quarantine(message, reason)
                            ctx.response.status = HttpStatus.UNPROCESSABLE_ENTITY
                            ctx.response.text("QUARANTINED")
                            return@post null
                        }
                        val generation = mapOf("gen" to message.generation, "part" to message.partition)
                        val receipt = inbox.receiveGuarded(id, message.expiresAt, before = {
                            // Application, quarantine and cutover are ordered only within one partition.
                            lockProjectionHead(message.partition)
                            if (fetchAll("""
                                SELECT 1 FROM projection_quarantine WHERE partition_key=:part AND generation=:gen
                                  AND (message_id=:msg OR invocation_id=:op)
                            """.trimIndent(), generation + mapOf("msg" to id.messageId, "op" to id.invocationId))
                                    .isNotEmpty()) throw DeliveryConflict()
                        }) {
                            val applied = execute("""
                                UPDATE projection_generation SET version=:version,balance=balance+:delta
                                WHERE partition_key=:part AND generation=:gen AND NOT retired AND version=:previous
                                  AND NOT EXISTS (SELECT 1 FROM projection_quarantine WHERE partition_key=:part AND generation=:gen)
                            """.trimIndent(), generation + mapOf("version" to message.version,
                                "previous" to message.version - 1, "delta" to message.delta))
                            if (applied != 1L) throw ProjectionConflict()
                        }
                        ctx.response.text(Json.encodeToString(receipt))
                    } else {
                        val target = ctx.request.text().toLong()
                        val partition = ctx.request.queryParams["partition"] ?: "main"
                        require(target > 0 && partitionName.matches(partition))
                        db.transaction {
                            val current = lockProjectionHead(partition)
                            if (target <= current) throw ProjectionConflict()
                            val generation = mapOf("gen" to target, "part" to partition)
                            val previousGeneration = generation + ("gen" to current)
                            if (action == "rebuild") {
                                if (execute("""
                                    INSERT INTO projection_generation(partition_key,generation,version,balance)
                                    SELECT :part,:gen,version,balance FROM projection_authority WHERE partition_key=:part
                                    ON CONFLICT DO NOTHING
                                """.trimIndent(), generation) != 1L) throw ProjectionConflict()
                            } else {
                                val authority = fetchAll("SELECT version,balance FROM projection_authority WHERE partition_key=:part FOR SHARE",
                                    mapOf("part" to partition)).single()
                                val next = fetchAll("""
                                    SELECT version,balance FROM projection_generation WHERE partition_key=:part AND generation=:gen AND NOT retired
                                      AND NOT EXISTS (SELECT 1 FROM projection_quarantine WHERE partition_key=:part AND generation=:gen)
                                """.trimIndent(), generation).singleOrNull() ?: throw ProjectionConflict()
                                val previous = fetchAll("""
                                    SELECT greatest(g.version, coalesce(q.version, g.version)) AS required_version
                                    FROM projection_generation g LEFT JOIN projection_quarantine q USING (partition_key,generation)
                                    WHERE g.partition_key=:part AND g.generation=:gen
                                """.trimIndent(), previousGeneration).single()
                                if (next.long("version") != authority.long("version") ||
                                    next.long("balance") != authority.long("balance") ||
                                    next.long("version") < previous.long("required_version")) throw ProjectionConflict()
                                execute("UPDATE projection_head SET generation=:gen WHERE partition_key=:part", generation)
                                execute("UPDATE projection_generation SET retired=true WHERE partition_key=:part AND generation=:gen", previousGeneration)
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

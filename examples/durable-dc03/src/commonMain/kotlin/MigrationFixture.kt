import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

internal fun migrationFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val batches = MigrationBatches(db, "target")
    Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text("migration") }
            for (operation in listOf("batch", "verify", "activate", "takeover", "renew", "misuse")) post("/migration/$operation") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val fields = ctx.request.text().split('|')
                    val authority = MigrationAuthority("plan", "a".repeat(64), fields[0])
                    val result = when (operation) {
                        "takeover" -> batches.takeover(authority, 60_000).controllerToken
                        "renew" -> { batches.renewController(authority, 60_000); "RENEWED" }
                        "misuse" -> db.transaction {
                            check(fetchAll("SELECT pg_try_advisory_xact_lock_shared(hashtextextended('neton-durable:target',0)) AS held")
                                .single().boolean("held"))
                            try {
                                batches.renewController(authority, 60_000)
                                error("Unexpectedly allowed a nested management operation")
                            } catch (error: IllegalStateException) {
                                if (error.message == "Migration writes own their transaction boundary") throw MigrationBatchConflict()
                                throw error
                            }
                        }
                        "batch" -> {
                            require(fields.size == 6 && fields[5].matches(Regex("[a-z]{1,32}")))
                            val cursor = fields[3].toLong()
                            val next = fields[4].toLong()
                            val digest = db.fetchAll("SELECT encode(sha256(convert_to(:payload,'UTF8')),'hex') AS digest",
                                mapOf("payload" to "plan:v1|$cursor|$next|${fields[5]}")).single().string("digest")
                            val batch = MigrationBatch(fields[1], digest, fields[2].toLong(), cursor, next)
                            Json.encodeToString(batches.commit(authority, batch) {
                                execute("INSERT INTO fixture_import(source_id,value) VALUES (:id,:value)",
                                    mapOf("id" to next, "value" to fields[5]))
                            })
                        }
                        "verify" -> {
                            require(fields.size == 3)
                            if (!batches.recordVerified(authority, fields[1].toLong(), fields[2])) throw MigrationBatchConflict()
                            "VERIFIED"
                        }
                        else -> {
                            require(fields.size == 3)
                            if (!batches.withVerifiedManifest(authority, fields[1].toLong(), fields[2]) {
                                    // Fixture target only: no deployment or source retirement proof is implied.
                                    check(execute("UPDATE nd_migration_control SET phase='ACTIVATED' WHERE resource_id='target'") == 1L)
                                }) throw MigrationBatchConflict()
                            "ACTIVATED"
                        }
                    }
                    ctx.response.text(result)
                } catch (_: MigrationBatchConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("CONFLICT")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
        }
    }
}

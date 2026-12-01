import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationPayloadBinding
import neton.durable.MigrationSourceIdentity
import neton.durable.MigrationSourceRecord
import neton.durable.PayloadCatalog
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

internal fun migrationFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val batches = MigrationBatches(db, "target")
    val catalog = PayloadCatalog(db, "migration-target")
    Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text("migration") }
            for (operation in listOf("batch", "verify", "activate", "takeover", "renew", "misuse", "copy", "collect")) post("/migration/$operation") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val fields = ctx.request.text().split('|')
                    val authority = MigrationAuthority("plan", "a".repeat(64), fields[0])
                    val result = when (operation) {
                        "copy" -> {
                            require(fields.size == 2 && fields[1].matches(Regex("[a-z]{1,32}")))
                            val upload = catalog.begin(60_000, 60_000, managed = true)
                            // The fixture's object backend commits independently of the target batch.
                            check(catalog.uploadOnce(upload) { key ->
                                check(db.execute("INSERT INTO fixture_copy(object_key,value) VALUES (CAST(:key AS uuid),:value)",
                                    mapOf("key" to key, "value" to fields[1])) == 1L)
                            })
                            val stored = db.fetchAll("SELECT value FROM fixture_copy WHERE object_key=CAST(:key AS uuid)",
                                mapOf("key" to upload.key)).single().string("value")
                            check(stored == fields[1] && catalog.stage(upload, db.migrationDigest(stored)))
                            upload.key
                        }
                        "collect" -> catalog.cleanupBatch(10, 500) { key ->
                            db.execute("DELETE FROM fixture_copy WHERE object_key=CAST(:key AS uuid)", mapOf("key" to key))
                        }.toString()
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
                            require(fields.size in setOf(6, 9) && fields[5].matches(Regex("[a-z]{1,32}")))
                            val cursor = fields[3].toLong()
                            val next = fields[4].toLong()
                            val value = fields[5]
                            val physicalKey = fields.getOrNull(6).orEmpty()
                            val sourceResource = fields.getOrNull(7).orEmpty()
                            val externalKey = fields.getOrNull(8).orEmpty()
                            require(sourceResource.isEmpty() == externalKey.isEmpty())
                            val records = if (sourceResource.isEmpty()) emptyList() else listOf(MigrationSourceRecord(
                                MigrationSourceIdentity(sourceResource, "legacy_messages", "42", "ledger"),
                                db.migrationDigest(value), externalKey))
                            val payloads = if (physicalKey.isEmpty()) emptyList() else listOf(MigrationPayloadBinding(
                                "body", "migration-target", physicalKey, db.migrationDigest(value), value.encodeToByteArray().size.toLong()))
                            val logical = "plan:v1|$cursor|$next|$value" + if (fields.size == 6) "" else
                                "|${payloads.isNotEmpty()}|$sourceResource|$externalKey"
                            val digest = db.migrationDigest(logical)
                            val batch = MigrationBatch(fields[1], digest, fields[2].toLong(), cursor, next)
                            Json.encodeToString(batches.commit(authority, batch, payloads, records) { mappings ->
                                val mapping = mappings.singleOrNull()
                                if (mapping == null) {
                                    execute("INSERT INTO fixture_import(source_id,value) VALUES (:id,:value)",
                                        mapOf("id" to next, "value" to value))
                                } else if (mapping.created) {
                                    execute("INSERT INTO fixture_import(source_id,value,target_id,external_key) VALUES (:id,:value,CAST(:target AS uuid),:external)",
                                        mapOf("id" to next, "value" to value, "target" to mapping.targetId,
                                            "external" to mapping.source.externalIdempotencyKey))
                                }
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

private suspend fun DbContext.migrationDigest(value: String): String = fetchAll(
    "SELECT encode(sha256(convert_to(:payload,'UTF8')),'hex') AS digest", mapOf("payload" to value)).single().string("digest")

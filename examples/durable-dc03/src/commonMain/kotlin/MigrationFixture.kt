import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.markTransactionRollbackOnly
import neton.durable.MigrationActivationReceipt
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationGroupMember
import neton.durable.MigrationPayloadBinding
import neton.durable.MigrationRetirementReceipt
import neton.durable.MigrationSourceIdentity
import neton.durable.MigrationSourceRecord
import neton.durable.MigrationStandbyReservation
import neton.durable.MultiResourceMigration
import neton.durable.OutboxCopyPage
import neton.durable.OutboxMigrationGate
import neton.durable.OutboxWriter
import neton.durable.OutboxAuthorityRead
import neton.durable.OutboxScope
import neton.durable.PayloadCatalog
import neton.durable.PayloadUploadUnavailable
import neton.http.http
import neton.http.diagnostics.httpTraceContext
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
internal data class CutoverRequest(
    val plan: MigrationCutoverPlan, val token: String = "",
    val version: Long = 0, val digest: String = "", val expectedGroup: String? = null,
)

@Serializable
private data class GroupedOutboxActivationRequest(
    val token: String, val member: MigrationGroupMember, val members: List<MigrationGroupMember>, val expectedGroup: String,
)

@Serializable
private data class OutboxCopyRequest(
    val plan: MigrationCutoverPlan, val token: String, val id: String,
    val expectedVersion: Long, val cursor: Long, val nextCursor: Long, val page: OutboxCopyPage,
)

internal class CutoverPeerUnavailable : IllegalStateException()

@OptIn(DbTransactionBridgeApi::class)
internal fun migrationFixture(args: Array<String>, port: Int, auth: String, db: DbContext,
    resource: String = "target", cutoverPeer: String? = null,
) {
    val batches = MigrationBatches(db, resource)
    val predecessor = getEnv("DC03_PREVIOUS_OUTBOX")?.let { Json.decodeFromString<MigrationActivationReceipt>(it) }
    val completion = getEnv("DC03_OUTBOX_COMPLETION")?.let { Json.decodeFromString<CompletedPoolGroup>(it) }
    val catalog = PayloadCatalog(db, "migration-target")
    val business = getEnv("DC03_MIGRATION_BUSINESS")?.let { side ->
        BusinessMigrationFixture(db, resource, side).also { runBlocking { it.initialize() } }
    }
    check(business != null || !runBlocking { BusinessMigrationFixture.isPinned(db) }) {
        "Pinned business migration requires DC03_MIGRATION_BUSINESS"
    }
    val retirementPeers = getEnv("DC03_MIGRATION_GROUP_RETIREMENT_PEERS")?.let {
        val origin = Regex("https?://[^/?#@\\s]+")
        Json.decodeFromString<Map<String, String>>(it).mapValues { (resource, url) ->
            require(resource.length in 1..128)
            url.trimEnd('/').also { value -> require(origin.matches(value)) }
        }.also { peers -> require(peers.size in 1..16) }
    }.orEmpty()
    val client = if (cutoverPeer != null || retirementPeers.isNotEmpty()) HttpClient.create { } else null
    suspend fun lookup(operation: String, plan: MigrationCutoverPlan, peer: String? = cutoverPeer): String? {
        if (peer == null || client == null) throw CutoverPeerUnavailable()
        val response = try {
            withTimeoutOrNull(3_000) {
                client.request(HttpClientRequest(HttpClientMethod.Post, "$peer/migration/cutover/$operation",
                    HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(Json.encodeToString(CutoverRequest(plan)))))
            } ?: throw CutoverPeerUnavailable()
        } catch (_: HttpClientException) { throw CutoverPeerUnavailable() }
        return when (response.statusCode) {
            200 -> response.body
            404 -> null
            409 -> throw MigrationBatchConflict()
            else -> throw CutoverPeerUnavailable()
        }
    }
    suspend fun trustedReservation(plan: MigrationCutoverPlan): MigrationCutoverPlan? =
        lookup("reservation", plan)?.let { Json.decodeFromString<MigrationCutoverPlan>(it) }
    suspend fun trustedRetirement(plan: MigrationCutoverPlan, peer: String?): MigrationRetirementReceipt? =
        lookup("retirement", plan, peer)?.let { Json.decodeFromString<MigrationRetirementReceipt>(it) }
    suspend fun trustedRetirement(plan: MigrationCutoverPlan): MigrationRetirementReceipt? =
        trustedRetirement(plan, retirementPeers[plan.sourceResource] ?: cutoverPeer)

    suspend fun activateGroupedOutbox(req: GroupedOutboxActivationRequest): MigrationActivationReceipt {
        val member = req.member
        val (plan, version, digest) = member
        require(req.token.length in 1..128)
        if (!plan.outboxManaged || member !in req.members) throw MigrationBatchConflict()
        val group = MultiResourceMigration(db, req.members)
        if (group.groupDigest() != req.expectedGroup) throw MigrationBatchConflict()
        batches.activation(plan, version, digest, req.expectedGroup)?.let { return it }
        if (req.members.any { it.plan.sourceResource !in retirementPeers }) throw MigrationBatchConflict()
        val barrier = group.authorize { sourcePlan ->
            trustedRetirement(sourcePlan, retirementPeers.getValue(sourcePlan.sourceResource))
        } ?: throw MigrationBatchConflict()
        val authority = MigrationAuthority(plan.migration, plan.planDigest, req.token)
        batches.activateGroupedOutbox(authority, member, barrier)
        return batches.activation(plan, version, digest, req.expectedGroup) ?: throw MigrationBatchConflict()
    }
    val authorityRead = getEnv("DC03_MIGRATION_AUTHORITY_PLAN")?.let {
        OutboxAuthorityRead(db, Json.decodeFromString<MigrationCutoverPlan>(it),
            checkNotNull(getEnv("DC03_MIGRATION_AUTHORITY_VERSION")).toLong(),
            getEnv("DC03_MIGRATION_AUTHORITY_GROUP"), ::trustedRetirement)
    }
    try { Neton.run(args) {
        http { this.port = port }
        if (getEnv("DC03_MIGRATION_CONTINUATIONS") == "1") httpTraceContext { it == "127.0.0.1" }
        routing {
            get("/ready") { it.response.text("migration") }
            business?.routes(this, auth, ::trustedRetirement)
            if (authorityRead != null) outboxAuthorityStatusRoute(db, authorityRead, OutboxScope("dc03", "local", "orders"), auth)
            if (authorityRead != null && getEnv("DC03_MIGRATION_CONTINUATIONS") == "1")
                routedContinuationFixture(db, authorityRead, auth)
            post("/migration/cutover/copy-outbox") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    if (business != null) throw MigrationBatchConflict()
                    val req = Json.decodeFromString<OutboxCopyRequest>(ctx.request.text())
                    val authority = MigrationAuthority(req.plan.migration, req.plan.planDigest, req.token)
                    val batch = MigrationBatch(req.id, req.page.digest, req.expectedVersion, req.cursor, req.nextCursor)
                    ctx.response.text(Json.encodeToString(batches.copyOutbox(authority, req.plan, batch, req.page)))
                } catch (_: MigrationBatchConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("CONFLICT")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
            for (operation in listOf("reservation", "standby", "verify", "retire", "retire-outbox", "retirement",
                "retire-outbox-plan-only", "prepare-outbox-successor",
                "activate-child",
                "activate", "activate-outbox", "activation", "activate-grouped-outbox", "grouped-activation"))
                post("/migration/cutover/$operation") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        if (business != null && !business.allowsCutover(operation)) throw MigrationBatchConflict()
                        if (operation == "activate-grouped-outbox") {
                            val req = Json.decodeFromString<GroupedOutboxActivationRequest>(ctx.request.text())
                            return@post ctx.response.text(Json.encodeToString(activateGroupedOutbox(req)))
                        }
                        val req = Json.decodeFromString<CutoverRequest>(ctx.request.text())
                        val (plan, token, version, digest) = req
                        val authority = MigrationAuthority(plan.migration, plan.planDigest, token)
                        if (operation == "verify" || operation == "retire") {
                            business?.requireFrozenSource(plan, digest.takeIf { operation == "verify" })
                        }
                        val result = when (operation) {
                            "prepare-outbox-successor" -> {
                                val prior = predecessor ?: throw MigrationBatchConflict()
                                val pin = prior.activationGroup ?: throw MigrationBatchConflict()
                                if (plan.sourceResource != resource) throw MigrationBatchConflict()
                                val proof = completion?.verify(db, pin) ?: throw MigrationBatchConflict()
                                OutboxMigrationGate(db, OutboxWriter(prior.plan.targetResource, prior.plan.targetEpoch))
                                    .prepareSuccessor(prior, proof, plan, token, 120_000)
                                "PREPARED"
                            }
                            "reservation" -> batches.reservation(plan)?.let { Json.encodeToString(it) }
                            "standby" -> batches.standbyReservation(plan)?.let { Json.encodeToString(it) }
                            "verify" -> {
                                if (!batches.recordVerified(authority, version, digest)) throw MigrationBatchConflict()
                                "VERIFIED"
                            }
                            "retire" -> Json.encodeToString(batches.retire(authority, plan, ::trustedReservation))
                            "retire-outbox-plan-only" -> Json.encodeToString(batches.retireOutbox(authority, plan, ::trustedReservation))
                            "retire-outbox" -> Json.encodeToString(batches.retireReservedOutbox(authority, plan) { key ->
                                lookup("standby", key)?.let { Json.decodeFromString<MigrationStandbyReservation>(it) }
                            })
                            "retirement" -> batches.retirement(plan)?.let { Json.encodeToString(it) }
                            "activate-outbox" -> Json.encodeToString(
                                batches.activateOutbox(authority, plan, version, digest, ::trustedRetirement))
                            "activate", "activate-child" -> Json.encodeToString(batches.activate(authority, plan, version, digest, ::trustedRetirement) {
                                // Representative activation-local work; it must never replay.
                                check(execute("INSERT INTO fixture_import(source_id,value) VALUES (0,'opened')") == 1L)
                                if (operation == "activate-child") leavePendingBridgeChild()
                            })
                            else -> {
                                val group = req.expectedGroup
                                if (operation == "grouped-activation") requireNotNull(group)
                                val receipt = if (group == null) batches.activation(plan, version, digest)
                                    else batches.activation(plan, version, digest, group)
                                receipt?.let { Json.encodeToString(it) }
                            }
                        }
                        if (result == null) ctx.response.status = HttpStatus.NOT_FOUND
                        ctx.response.text(result ?: "NOT_FOUND")
                    } catch (_: CutoverPeerUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    } catch (_: MigrationBatchConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("CONFLICT")
                    } catch (failure: IllegalStateException) {
                        if (operation != "activate-child" || failure.message != "Durable transaction has unfinished child jobs")
                            throw failure
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("UNFINISHED_CHILD")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    }
                }
            for (operation in listOf("batch", "verify", "activate", "takeover", "renew", "misuse", "copy", "collect",
                "batch-child", "activate-child", "abort-batch", "abort-activate")) post("/migration/$operation") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    if (business != null) throw MigrationBatchConflict()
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
                            check(fetchAll("SELECT pg_try_advisory_xact_lock_shared(hashtextextended(:key,0)) AS held",
                                mapOf("key" to "neton-durable:$resource"))
                                .single().boolean("held"))
                            try {
                                batches.renewController(authority, 60_000)
                                error("Unexpectedly allowed a nested management operation")
                            } catch (error: IllegalStateException) {
                                if (error.message == "Migration writes own their transaction boundary") throw MigrationBatchConflict()
                                throw error
                            }
                        }
                        "batch", "batch-child", "abort-batch" -> {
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
                                if (operation == "abort-batch") markTransactionRollbackOnly(MigrationBatchConflict())
                                if (operation == "batch-child") leavePendingBridgeChild()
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
                                    check(execute("UPDATE nd_migration_control SET phase='ACTIVATED' WHERE resource_id=:resource",
                                        mapOf("resource" to resource)) == 1L)
                                    if (operation == "abort-activate") markTransactionRollbackOnly(MigrationBatchConflict())
                                    if (operation == "activate-child") leavePendingBridgeChild()
                                }) throw MigrationBatchConflict()
                            "ACTIVATED"
                        }
                    }
                    ctx.response.text(result)
                } catch (_: MigrationBatchConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("CONFLICT")
                } catch (_: PayloadUploadUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("PAYLOAD_UPLOAD_PAUSED")
                } catch (failure: IllegalStateException) {
                    if (operation !in setOf("batch-child", "activate-child") ||
                        failure.message != "Durable transaction has unfinished child jobs")
                        throw failure
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("UNFINISHED_CHILD")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
        }
    } } finally { runBlocking { client?.close() } }
}

private suspend fun DbContext.migrationDigest(value: String): String = fetchAll(
    "SELECT encode(sha256(convert_to(:payload,'UTF8')),'hex') AS digest", mapOf("payload" to value)).single().string("digest")

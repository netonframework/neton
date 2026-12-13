import kotlinx.serialization.Serializable
import neton.core.config.getEnv
import neton.durable.MigrationActivationReceipt
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.collect
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.database.api.DbContext
import neton.durable.AuthorityLookup
import neton.durable.ExternalPayloadAuthorityRead
import neton.durable.FrozenVersionInventory
import neton.durable.FrozenVersionIsolation
import neton.durable.FrozenVersionIsolationVerifier
import neton.durable.FrozenVersionScope
import neton.durable.FrozenVersionRetiredProof
import neton.durable.FrozenVersionTarget
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationGroupMember
import neton.durable.MigrationOwnedPayload
import neton.durable.MigrationPayloadCopyRejected
import neton.durable.MigrationRetirementReceipt
import neton.durable.MultiResourceMigration
import neton.durable.PayloadCatalog
import neton.durable.transaction
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk
import neton.routing.post
import neton.security.digest.Sha256
import neton.storage.StorageException
import neton.storage.StorageOperator
import neton.storage.WriteOptions
import neton.storage.s3.S3VersionedMultipartStorage
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class FrozenFixtureAuthority(val migration: String, val planDigest: String, val controllerToken: String) {
    fun authority() = MigrationAuthority(migration, planDigest, controllerToken)
}

@Serializable
private data class FrozenFxBatch(val id: String, val requestDigest: String, val expectedVersion: Long,
    val cursor: Long, val nextCursor: Long) {
    fun batch() = MigrationBatch(id, requestDigest, expectedVersion, cursor, nextCursor)
}

@Serializable
private data class FrozenFxCopy(val authority: FrozenFixtureAuthority, val batch: FrozenFxBatch,
    val inventoryDigest: String, val sourceKey: String, val slot: String, val sizeBytes: Long, val targetOwner: String)

@Serializable
private data class FrozenFxLookup(val batch: String, val slot: String, val token: String, val owner: String,
    val expectedGroup: String? = null)

@Serializable
private data class FrozenFxGroup(val authority: FrozenFixtureAuthority, val member: MigrationGroupMember,
    val members: List<MigrationGroupMember>, val expectedGroup: String)

@Serializable
private data class FrozenFxRetire(val authority: FrozenFixtureAuthority, val expectedGroup: String)

@Serializable
private data class FrozenFxRetirementLookup(val plan: MigrationCutoverPlan)

internal class FrozenVersionFixture(private val source: DbContext, private val targetDb: DbContext, private val scope: FrozenVersionScope,
    sourceStore: S3VersionedMultipartStorage, private val targetStore: StorageOperator,
    private val client: HttpClient, private val auth: String, isolationUrl: String,
    private val peers: Map<MigrationGroupMember, String>) {

    private val inventory = FrozenVersionInventory(source, scope, FrozenVersionIsolationVerifier { proposal ->
        try {
            val response = client.request(HttpClientRequest(HttpClientMethod.Post, isolationUrl,
                HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(Json.encodeToString(proposal))))
            if (response.statusCode == 200) Json.decodeFromString<FrozenVersionIsolation>(response.body) else null
        } catch (_: HttpClientException) {
            null
        }
    })
    private val sourceBatches = MigrationBatches(source, scope.plan.sourceResource)
    private val targetBatches = MigrationBatches(targetDb, scope.plan.targetResource)
    private val targetCatalog = PayloadCatalog(targetDb, scope.targetTenant)
    private val keys = mapOf("source" to scope.plan.sourceResource, "migration" to scope.plan.migration)
    private val managedReader: (suspend (String, Int) -> ByteArray)? = scope.managedStore?.let { store ->
        require(store == sourceStore.multipartNamespace)
        val reader: suspend (String, Int) -> ByteArray = { key, size -> readBounded(sourceStore, key, size) }
        reader
    }
    private val target = FrozenVersionTarget(targetDb, scope, buildMap {
        scope.directStore?.let { put(it, sourceStore) }
        put(sourceStore.multipartNamespace, sourceStore)
    }, readTrustedProof = { expected ->
        check(expected == scope)
        val current = source.fetchAll("""
            SELECT controller_token FROM nd_migration_control WHERE resource_id=:source AND migration_id=:migration AND phase='FROZEN'
        """.trimIndent(), keys).singleOrNull()?.string("controller_token")
        current?.let { inventory.proof(MigrationAuthority(scope.plan.migration, scope.plan.planDigest, it)) }
    }, putTargetOnce = { key, bytes -> targetStore.write(key, bytes, WriteOptions(overwrite = false)) },
        readTarget = ::readTarget, sha256 = Sha256::hex,
        readManagedSource = managedReader)

    private suspend fun readTarget(key: String, maxBytes: Int): ByteArray = readBounded(targetStore, key, maxBytes)

    private suspend fun readBounded(store: StorageOperator, key: String, maxBytes: Int): ByteArray {
        require(maxBytes in 0..1_048_576)
        val bytes = ByteArray(maxBytes)
        var size = 0
        var ended = false
        client.stream(HttpClientRequest(HttpClientMethod.Get, store.presignRead(key, 15.seconds))).collect { chunk ->
            when (chunk) {
                is HttpClientStreamChunk.Start -> require(chunk.statusCode == 200)
                is HttpClientStreamChunk.Bytes -> {
                    require(chunk.bytes.size <= maxBytes - size)
                    chunk.bytes.copyInto(bytes, size)
                    size += chunk.bytes.size
                }
                is HttpClientStreamChunk.End -> ended = true
                else -> throw MigrationBatchConflict()
            }
        }
        if (!ended) throw MigrationBatchConflict()
        return bytes.copyOf(size)
    }

    private suspend fun readRetiredProof(expected: FrozenVersionScope): FrozenVersionRetiredProof? {
        check(expected == scope)
        val receipt = sourceBatches.retirement(scope.plan) ?: return null
        val proof = inventory.retiredProof(receipt) ?: return null
        val ready = inventory.retirementReadiness(receipt) ?: return null
        return FrozenVersionRetiredProof(receipt, proof, ready)
    }

    private suspend fun readGroupRetirement(plan: MigrationCutoverPlan): MigrationRetirementReceipt? {
        if (plan == scope.plan) return sourceBatches.retirement(plan)
        val peerOrigin = peers.entries.singleOrNull { it.key.plan == plan }?.value ?: return null
        val response = client.request(HttpClientRequest(HttpClientMethod.Post, "$peerOrigin/migration/cutover/retirement",
            HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(Json.encodeToString(FrozenFxRetirementLookup(plan)))))
        return if (response.statusCode == 200) Json.decodeFromString<MigrationRetirementReceipt>(response.body) else null
    }

    private suspend fun install(db: DbContext, owners: List<MigrationOwnedPayload>) {
        for (owner in owners) check(db.execute("INSERT INTO fixture_installed_payload_owner VALUES (:owner,CAST(:key AS uuid))",
            mapOf("owner" to owner.owner, "key" to owner.binding.objectKey)) == 1L)
    }

    private suspend fun maintainOwner(req: FrozenFxLookup, collect: Boolean): String {
        val group = req.expectedGroup
        val ready = (if (group == null) target.ready() else target.groupedReady(group))
            ?: throw MigrationBatchConflict()
        val activation = (if (group == null)
            targetBatches.activation(scope.plan, ready.manifestVersion, ready.manifestDigest)
        else targetBatches.activation(scope.plan, ready.manifestVersion, ready.manifestDigest, group))
            ?: throw MigrationBatchConflict()
        // Resolve only a committed target binding. Never accept a physical key from the caller.
        val key = targetDb.fetchAll("""
            SELECT p.object_key::text AS key FROM nd_migration_batch_payload p
            JOIN nd_migration_activation a USING(resource_id,migration_id)
            JOIN nd_migration_control c USING(resource_id,migration_id)
            WHERE p.resource_id=:resource AND p.migration_id=:migration AND p.tenant=:tenant
              AND p.batch_id=:batch AND p.slot=:slot AND p.target_owner=:owner
              AND c.phase='ACTIVATED' AND a.receipt_id=CAST(:receipt AS uuid)
        """.trimIndent(), mapOf("resource" to scope.plan.targetResource, "migration" to scope.plan.migration,
            "tenant" to scope.targetTenant, "batch" to req.batch, "slot" to req.slot, "owner" to req.owner,
            "receipt" to activation.receiptId)).singleOrNull()?.string("key") ?: throw MigrationBatchConflict()
        if (collect) {
            if (!targetCatalog.collect(key) { targetStore.delete(it) }) throw MigrationBatchConflict()
            return "COLLECTED"
        }
        return targetDb.transaction(targetCatalog) {
            if (execute("""
                DELETE FROM fixture_installed_payload_owner WHERE owner=:owner AND object_key=CAST(:key AS uuid)
            """.trimIndent(), mapOf("owner" to req.owner, "key" to key)) != 1L ||
                !targetCatalog.detach(key, req.owner)) throw MigrationBatchConflict()
            "DETACHED"
        }
    }

    fun routes(router: RequestEngine, auth: String) = with(router) {
        for (op in listOf("profile", "pin-source", "publish", "proof", "source-takeover", "target-takeover",
            "target-pin", "copy", "seal", "retire", "plain-retire", "activate", "plain-activate", "lookup", "roster",
            "seal-grouped", "group-digest", "pin-grouped", "retire-grouped", "activate-grouped", "activation-grouped",
            "prepare-successor", "cleanup", "detach", "collect", "plain-activate-grouped")) post("/frozen-versions/$op") { ctx ->
            if (ctx.request.headers["Authorization"] != auth) {
                ctx.response.status = HttpStatus.UNAUTHORIZED
                return@post ctx.response.text("unauthorized")
            }
            try {
                val body = ctx.request.text()
                fun authority() = Json.decodeFromString<FrozenFixtureAuthority>(body).authority()
                val result = when (op) {
                    "detach", "collect" -> maintainOwner(Json.decodeFromString<FrozenFxLookup>(body), op == "collect")
                    "profile" -> target.profileDigest()
                    "cleanup" -> targetCatalog.cleanupBatch(16, 1_000) { targetStore.delete(it) }.toString()
                    "prepare-successor" -> {
                        val previous = getEnv("DC03_PAYLOAD_PREVIOUS_ACTIVATION")?.let {
                            Json.decodeFromString<MigrationActivationReceipt>(it)
                        } ?: throw MigrationBatchConflict()
                        val proof = getEnv("DC03_PAYLOAD_COMPLETION")?.let {
                            Json.decodeFromString<CompletedPoolGroup>(it)
                        } ?: throw MigrationBatchConflict()
                        val group = previous.activationGroup ?: throw MigrationBatchConflict()
                        inventory.prepareSuccessor(authority(), previous,
                            proof.verify(source, group) ?: throw MigrationBatchConflict(), 120_000)
                        "PREPARED"
                    }
                    "pin-source" -> "PINNED".also { inventory.pinSource(authority()) }
                    "publish" -> Json.encodeToString(inventory.publish(authority()))
                    "proof" -> inventory.proof(authority())?.let { Json.encodeToString(it) } ?: "UNKNOWN"
                    "source-takeover", "target-takeover" -> (if (op == "source-takeover") sourceBatches else targetBatches)
                        .takeover(authority(), 120_000).let {
                        Json.encodeToString(FrozenFixtureAuthority(it.migration, it.planDigest, it.controllerToken))
                    }
                    "target-pin" -> Json.encodeToString(target.pin(authority()))
                    "copy" -> {
                        val req = Json.decodeFromString<FrozenFxCopy>(body)
                        Json.encodeToString(target.copyOrRecover(req.authority.authority(), req.batch.batch(), req.inventoryDigest,
                            req.sourceKey, req.slot, req.sizeBytes, req.targetOwner) { binding, _ ->
                            check(execute("INSERT INTO fixture_frozen_copy VALUES (:batch,CAST(:key AS uuid))",
                                mapOf("batch" to req.batch.id, "key" to binding.objectKey)) == 1L)
                        })
                    }
                    "seal" -> Json.encodeToString(target.verifyAndSeal(authority()))
                    "roster" -> MultiResourceMigration.rosterDigest(targetDb, listOf(scope.plan) + peers.keys.map { it.plan })
                    "seal-grouped" -> Json.encodeToString(target.sealGrouped(authority()))
                    "group-digest" -> MultiResourceMigration(targetDb, Json.decodeFromString<List<MigrationGroupMember>>(body)).groupDigest()
                    "pin-grouped", "activate-grouped", "activation-grouped" -> {
                        val req = Json.decodeFromString<FrozenFxGroup>(body)
                        val group = MultiResourceMigration(targetDb, req.members)
                        if (group.groupDigest() != req.expectedGroup) throw MigrationBatchConflict()
                        if (req.member.plan != scope.plan) throw MigrationBatchConflict()
                        if (op == "pin-grouped") {
                            Json.encodeToString(target.pinGrouped(req.authority.authority(), req.member, group))
                        } else if (op == "activation-grouped") {
                            val receipt = targetBatches.activation(scope.plan, req.member.manifestVersion, req.member.manifestDigest, req.expectedGroup)
                            if (receipt != null) Json.encodeToString(receipt)
                            else {
                                ctx.response.status = HttpStatus.NOT_FOUND
                                "UNKNOWN"
                            }
                        } else {
                            Json.encodeToString(target.activateGrouped(req.authority.authority(), req.member, req.expectedGroup,
                                { group.authorize(::readGroupRetirement) }, ::readRetiredProof) { owners -> install(this, owners) })
                        }
                    }
                    "retire" -> Json.encodeToString(inventory.retire(authority()) { plan ->
                        target.ready()?.takeIf { it.plan == plan }
                    })
                    "retire-grouped" -> {
                        val req = Json.decodeFromString<FrozenFxRetire>(body)
                        Json.encodeToString(inventory.retire(req.authority.authority()) { plan ->
                            target.groupedReady(req.expectedGroup)?.takeIf { it.plan == plan }
                        })
                    }
                    "plain-retire" -> Json.encodeToString(sourceBatches.retire(authority(), scope.plan) { it })
                    "plain-activate" -> {
                        val ready = target.ready() ?: throw MigrationBatchConflict()
                        Json.encodeToString(targetBatches.activate(authority(), scope.plan, ready.manifestVersion,
                            ready.manifestDigest, sourceBatches::retirement) {})
                    }
                    "plain-activate-grouped" -> {
                        val req = Json.decodeFromString<FrozenFxGroup>(body)
                        val ready = target.groupedReady(req.expectedGroup) ?: throw MigrationBatchConflict()
                        Json.encodeToString(targetBatches.activate(req.authority.authority(), scope.plan, ready.manifestVersion,
                            ready.manifestDigest, sourceBatches::retirement) {})
                    }
                    "activate" -> Json.encodeToString(target.activate(authority(), ::readRetiredProof) { owners -> install(this, owners) })
                    else -> {
                        val req = Json.decodeFromString<FrozenFxLookup>(body)
                        val ready = (if (req.expectedGroup == null) target.ready() else target.groupedReady(req.expectedGroup))
                            ?: throw MigrationBatchConflict()
                        val reader = ExternalPayloadAuthorityRead(targetDb, scope.plan, ready.manifestVersion, ready.manifestDigest,
                            scope.targetTenant, req.expectedGroup, sourceBatches::retirement, { key, bytes, lease ->
                                lease.checkLive()
                                readTarget(key, bytes).also { lease.checkLive() }
                            }, { Sha256.hex(it) })
                        when (val lookup = reader.lookupOwned(req.batch, req.slot, req.token, req.owner) { true }) {
                            is AuthorityLookup.Found -> lookup.value.decodeToString(throwOnInvalidSequence = true)
                            AuthorityLookup.NotFound -> "NOT_FOUND"
                            AuthorityLookup.Unknown -> "UNKNOWN"
                        }
                    }
                }
                ctx.response.text(result)
            } catch (_: neton.durable.DurableCommitUnavailable) {
                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                ctx.response.text("WAL_UNAVAILABLE")
            } catch (_: neton.durable.PayloadReferencePaused) {
                ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text("REFUSED")
            } catch (_: MigrationBatchConflict) {
                ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text("REFUSED")
            } catch (_: MigrationPayloadCopyRejected) {
                ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text("REFUSED")
            } catch (_: StorageException) {
                ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text("REFUSED")
            }
        }
    }
}

import neton.database.adapter.sqlx.isPostgresLockUnavailable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.AuthorityLookup
import neton.durable.CommandDenied
import neton.durable.DurableStoragePaused
import neton.durable.FrozenVersionScope
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationGroupMember
import neton.durable.MigrationRetirementReceipt
import neton.durable.MigrationPayloadCopyRejected
import neton.durable.PayloadCatalog
import neton.durable.PayloadIntegrityFailure
import neton.durable.PayloadIntegrityProblem
import neton.durable.PayloadLeaseExpired
import neton.durable.PayloadMultipartMutation
import neton.durable.PayloadMultipartPartQuiescenceVerifier
import neton.durable.PayloadMultipartQuiescenceVerifier
import neton.durable.PayloadReferencePaused
import neton.durable.PayloadUpload
import neton.durable.PayloadUploadClosureVerifier
import neton.durable.PayloadUploadUnavailable
import neton.durable.transaction
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing
import neton.storage.SourceConfig
import neton.storage.StorageOperatorFactory
import neton.storage.StorageNotFoundException
import neton.storage.StorageObjectVersion
import neton.storage.StorageVersionAbsence
import neton.storage.VersionedStorageOperator
import neton.durable.PayloadDeleteQuiescenceVerifier
import neton.durable.PayloadVersionCollectionStorage
import neton.durable.PayloadVersionDeleteAttempt
import neton.storage.WriteOptions
import neton.storage.s3.S3CompletedPart
import neton.storage.s3.S3MultipartStorage
import neton.storage.s3.S3VersionedMultipartStorage

@Serializable
private data class PayloadGroupRetirementRequest(val plan: MigrationCutoverPlan)

@OptIn(neton.core.annotations.InternalNetonApi::class)
internal fun payloadFixture(args: Array<String>, port: Int, auth: String, db: DbContext, auto: Boolean,
    migrationDb: DbContext = db, env: (String) -> String) {
    val closedExternalDrain = getEnv("DC03_PAYLOAD_CLOSED_EXTERNAL_DRAIN") == "1"
    val versionedDirect = getEnv("DC03_PAYLOAD_VERSIONED_DIRECT") == "1"
    val versionedMultipart = getEnv("DC03_PAYLOAD_VERSIONED_MULTIPART") == "1"
    val probeRecovery = getEnv("DC03_PAYLOAD_MULTIPART_PROBE_RECOVERY") == "1"
    val directProbeRecovery = getEnv("DC03_PAYLOAD_DIRECT_PROBE_RECOVERY") == "1"
    require(!directProbeRecovery || versionedDirect)
    require(!probeRecovery || versionedMultipart)
    val deleteRecovery = getEnv("DC03_PAYLOAD_VERSION_DELETE_RECOVERY") == "1"
    val multipartLifecycle = getEnv("DC03_PAYLOAD_MULTIPART_LIFECYCLE_RECOVERY") == "1"
    val multipartPartRecovery = getEnv("DC03_PAYLOAD_MULTIPART_PART_RECOVERY") == "1"
    val closedActivation = getEnv("DC03_PAYLOAD_CLOSED_ACTIVATION") == "1"
    val frozenScope = getEnv("DC03_PAYLOAD_FROZEN_SCOPE")?.let { Json.decodeFromString<FrozenVersionScope>(it) }
    val targetEndpoint = getEnv("DC03_PAYLOAD_TARGET_ENDPOINT")
    require(!closedActivation || (closedExternalDrain && targetEndpoint != null && migrationDb !== db)) {
        "Joined closed external activation requires a closed external source and an independent target"
    }
    require(!closedExternalDrain || targetEndpoint == null || closedActivation || frozenScope != null) {
        "Closed external drain fixture does not expose migration activation"
    }
    runBlocking {
        for (catalogDb in if (migrationDb === db) listOf(db) else listOf(db, migrationDb)) {
            check(catalogDb.fetchAll("""
                SELECT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid=to_regclass('nd_payload') AND conname='nd_payload_integrity_problem' AND convalidated) AS ready
            """.trimIndent()).single().boolean("ready")) { "DURABLE_PAYLOAD_SCHEMA_REQUIRES_V023" }
        }
    }
    val client = HttpClient.create { }
    val storage = StorageOperatorFactory.create(SourceConfig(type = "s3", endpoint = env("ENDPOINT"),
        region = "us-east-1", bucket = env("BUCKET"), accessKey = env("ACCESS"), secretKey = env("SECRET"), pathStyle = true), client)
    val drainEnabled = closedExternalDrain || getEnv("DC03_PAYLOAD_IO_DRAIN") == "1"
    val directEnabled = getEnv("DC03_PAYLOAD_DIRECT") == "1"
    require(!versionedDirect || (closedExternalDrain && directEnabled && !closedActivation))
    val versionedStorage = if (versionedDirect) storage as VersionedStorageOperator else null
    val externalTenant = getEnv("DC03_PAYLOAD_DIRECT_TENANT") ?: "payload-external-proof"
    require(frozenScope == null || (closedExternalDrain && !closedActivation && frozenScope.sourceTenant == externalTenant))
    val closureVerifier = PayloadUploadClosureVerifier { tenant, upload ->
        db.fetchAll("""
            SELECT 1 FROM fixture_external_closure WHERE tenant=:tenant
              AND object_key=CAST(:key AS uuid) AND token=CAST(:token AS uuid)
        """.trimIndent(), mapOf("tenant" to tenant, "key" to upload.key, "token" to upload.token)).isNotEmpty()
    }
    val catalog = if (closedExternalDrain) PayloadCatalog.closedExternalDrain(db, externalTenant,
        verifier = closureVerifier.takeIf { directEnabled }) else PayloadCatalog(db, "local", drainEnabled)
    require(!deleteRecovery || (versionedDirect || versionedMultipart))
    require(!multipartLifecycle || versionedMultipart)
    require(!multipartPartRecovery || multipartLifecycle)
    val deleteQuiescence = PayloadDeleteQuiescenceVerifier { attempt ->
        db.fetchAll("""
            SELECT 1 FROM fixture_delete_quiescence WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
              AND attempt_id=CAST(:attempt AS uuid) AND storage_id=:store AND version_id=:version
        """.trimIndent(), mapOf("tenant" to attempt.tenant, "key" to attempt.objectKey, "attempt" to attempt.attemptId,
            "store" to attempt.storageId, "version" to attempt.versionId)).isNotEmpty()
    }
    fun collectionStorage(id: String) = object : PayloadVersionCollectionStorage {
        private val operator = storage as VersionedStorageOperator
        override val storageId = id
        override suspend fun deleteOnce(attempt: PayloadVersionDeleteAttempt) =
            operator.deleteVersion(attempt.objectKey, StorageObjectVersion(attempt.versionId))
        override suspend fun proveAbsent(attempt: PayloadVersionDeleteAttempt): Boolean =
            operator.probeVersionAbsence(attempt.objectKey, StorageObjectVersion(attempt.versionId)) == StorageVersionAbsence.CONFIRMED_ABSENT
    }
    val directCollection = if (deleteRecovery && versionedDirect)
        catalog.recoverableVersionCollection(collectionStorage(env("BUCKET") + "-direct"), deleteQuiescence) else null
    val multipartQuiescence = PayloadMultipartQuiescenceVerifier { attempt ->
        db.fetchAll("""
            SELECT evidence_id FROM fixture_multipart_quiescence WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
              AND nonce=CAST(:nonce AS uuid) AND storage_id=:store AND operation=:op
              AND upload_id IS NOT DISTINCT FROM NULLIF(:id,'')
        """.trimIndent(), mapOf("tenant" to attempt.tenant, "key" to attempt.objectKey, "nonce" to attempt.nonce,
            "store" to attempt.storageId, "op" to attempt.mutation.name, "id" to attempt.uploadId.orEmpty()))
            .singleOrNull()?.string("evidence_id")
    }
    val multipartPartQuiescence = PayloadMultipartPartQuiescenceVerifier { attempt ->
        db.fetchAll("""
            SELECT evidence_id FROM fixture_payload_part_quiescence
            WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) AND nonce=CAST(:nonce AS uuid) AND storage_id=:store
              AND upload_id=:id AND attempt_id=CAST(:attempt AS uuid) AND part_number=CAST(:part AS integer)
        """.trimIndent(), mapOf("tenant" to attempt.tenant, "key" to attempt.objectKey, "nonce" to attempt.nonce,
            "store" to attempt.storageId, "id" to attempt.uploadId, "attempt" to attempt.attemptId, "part" to attempt.partNumber))
            .singleOrNull()?.string("evidence_id")
    }
    val multipart = when {
        multipartPartRecovery && deleteRecovery -> (storage as S3VersionedMultipartStorage).let {
            catalog.recoverableMultipartParts(it, multipartQuiescence, multipartPartQuiescence,
                collectionStorage(it.multipartNamespace), deleteQuiescence)
        }
        multipartPartRecovery -> catalog.recoverableMultipartParts(storage as S3VersionedMultipartStorage,
            multipartQuiescence, multipartPartQuiescence)
        multipartLifecycle && deleteRecovery -> (storage as S3VersionedMultipartStorage).let {
            catalog.recoverableMultipartLifecycle(it, multipartQuiescence, collectionStorage(it.multipartNamespace), deleteQuiescence)
        }
        multipartLifecycle -> catalog.recoverableMultipartLifecycle(storage as S3VersionedMultipartStorage, multipartQuiescence)
        versionedMultipart && deleteRecovery -> (storage as S3VersionedMultipartStorage).let {
            catalog.versionedMultipart(it, collectionStorage(it.multipartNamespace), deleteQuiescence)
        }
        versionedMultipart -> catalog.versionedMultipart(storage as S3VersionedMultipartStorage)
        getEnv("DC03_PAYLOAD_MULTIPART") == "1" -> catalog.multipart(storage as S3MultipartStorage)
        else -> null
    }
    val direct = if (!directEnabled) null else if (closedExternalDrain) catalog
        else PayloadCatalog(db, externalTenant, closureVerifier)
    var worker: Job? = null

    suspend fun delete(key: String) {
        storage.delete(key)
        check(!storage.exists(key)) { "Object still present after delete" }
        db.fetchAll("SELECT id FROM payload_delete_gate WHERE id=1 FOR UPDATE")
    }

    suspend fun digest(payload: String) = db.fetchAll("SELECT encode(sha256(convert_to(:payload, 'UTF8')), 'hex') AS digest",
        mapOf("payload" to payload)).single().string("digest")

    suspend fun readVerified(key: String, expected: String): String {
        val bytes = try { storage.read(key) } catch (_: StorageNotFoundException) {
            throw PayloadIntegrityFailure(PayloadIntegrityProblem.MISSING)
        }
        val actual = db.fetchAll("SELECT encode(sha256(decode(:hex,'hex')), 'hex') AS digest",
            mapOf("hex" to bytes.toHexString())).single().string("digest")
        if (actual != expected) throw PayloadIntegrityFailure(PayloadIntegrityProblem.DIGEST_MISMATCH)
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    try {
        val migration = targetEndpoint?.takeIf { frozenScope == null }?.let { endpoint ->
            val bucket = env("TARGET_BUCKET")
            require(endpoint != env("ENDPOINT") || bucket != env("BUCKET"))
            val target = StorageOperatorFactory.create(SourceConfig(type = "s3", endpoint = endpoint,
                region = "us-east-1", bucket = bucket, accessKey = env("TARGET_ACCESS"),
                secretKey = env("TARGET_SECRET"), pathStyle = true), client)
            val verifier = getEnv("DC03_PAYLOAD_ISOLATION_VERIFIER")
            val peer = getEnv("DC03_PAYLOAD_GROUP_PEER_RETIREMENT")
            val peerMember = getEnv("DC03_PAYLOAD_GROUP_PEER_MEMBER")?.let { Json.decodeFromString<MigrationGroupMember>(it) }
            require((peer == null) == (peerMember == null))
            ExternalPayloadMigrationFixture(migrationDb, db, catalog, storage, target, client, drainEnabled,
                closedActivation = closedActivation, sourceTenant = if (closedExternalDrain) externalTenant else "local",
                manifestVersion = if (closedActivation) env("CLOSED_ACTIVATION_VERSION").toLong() else 1,
                groupPeerMember = peerMember, readGroupPeerRetirement = { plan ->
                    if (peer == null || plan != peerMember?.plan) null else try {
                        val response = client.request(HttpClientRequest(HttpClientMethod.Post, "$peer/migration/cutover/retirement",
                            HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(Json.encodeToString(PayloadGroupRetirementRequest(plan)))))
                        if (response.statusCode == 200) Json.decodeFromString<MigrationRetirementReceipt>(response.body) else null
                    } catch (_: HttpClientException) { null }
                }) { member, tenant ->
                if (verifier == null) false else try {
                    val response = client.request(HttpClientRequest(HttpClientMethod.Post, verifier,
                        HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(Json.encodeToString(tenant to member))))
                    response.statusCode == 200 && response.body == "ISOLATED"
                } catch (_: HttpClientException) { false }
            }
        }
        val frozen = frozenScope?.let {
            val endpoint = checkNotNull(targetEndpoint)
            require(migrationDb !== db && (endpoint != env("ENDPOINT") || env("TARGET_BUCKET") != env("BUCKET")))
            val target = StorageOperatorFactory.create(SourceConfig(type = "s3", endpoint = endpoint,
                region = "us-east-1", bucket = env("TARGET_BUCKET"), accessKey = env("TARGET_ACCESS"),
                secretKey = env("TARGET_SECRET"), pathStyle = true), client)
            FrozenVersionFixture(db, migrationDb, it, storage as S3VersionedMultipartStorage, target, client, auth,
                env("FROZEN_ISOLATION_VERIFIER"), listOf("FROZEN_PEER", "FROZEN_POOL").mapNotNull { key ->
                    val member = getEnv("DC03_PAYLOAD_${key}_MEMBER") ?: return@mapNotNull null
                    Json.decodeFromString<MigrationGroupMember>(member) to env("${key}_RETIREMENT")
                }.toMap())
        }
        Neton.run(args) {
            http { this.port = port }
            if (auto) onStart {
                worker = CoroutineScope(Dispatchers.Default).launch {
                    if (versionedMultipart) {
                        val broker = checkNotNull(multipart)
                        val failure = { println("PAYLOAD_VERSIONED_MULTIPART_RECOVERY_FAILED") }
                        if (probeRecovery) broker.runCleanupWithProbeRecovery(1, 100, 500, failure)
                        else broker.runCleanup(1, 100, 500, failure)
                        return@launch
                    }
                    while (isActive) {
                        try {
                            if (directProbeRecovery) catalog.releaseDrainedDirectProbes(1)
                            direct?.reconcileExpiredExternalUploads(1, 500) { println("PAYLOAD_EXTERNAL_PROOF_FAILED") }
                            directCollection?.reconcile(1, 500)
                            directCollection?.cleanupBatch(1, 500)
                            (direct ?: catalog).cleanupBatch(1, 500, ::delete)
                        }
                        catch (error: CancellationException) { throw error }
                        catch (_: DurableStoragePaused) { println("PAYLOAD_COLLECTION_STORAGE_PAUSED reason=DISK_FULL") }
                        catch (error: Exception) { println("Payload sweep failed: ${error::class.simpleName}") }
                        delay(100)
                    }
                }
            }
            routing {
                get("/ready") { it.response.text("payload") }
                frozen?.routes(this, auth)
                if (closedExternalDrain) post("/payload/io-drain/seal") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    val plan = MigrationCutoverPlan("closed-external", "a".repeat(64), "external-origin", 1,
                        "external-target", "8ccaab66-2096-4d8b-9e70-e4116257b588", 2, "c".repeat(64))
                    val sealed = try {
                        if (closedActivation) requireNotNull(migration).sealClosedSource()
                        else catalog.sealClosedExternalDrain(plan)
                    }
                    catch (_: MigrationBatchConflict) { false }
                    if (!sealed) ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text(if (sealed) "SEALED" else "REFUSED")
                }
                if (drainEnabled) for (op in listOf("start", "status")) post("/payload/io-drain/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        val parts = ctx.request.text().split('|', limit = 2)
                        val id = parts.first()
                        val status = try {
                            if (id.length !in 1..128) null
                            else if (op == "status") catalog.ioDrainStatus(id)
                            else parts.getOrNull(1)?.toLongOrNull()?.takeIf { it in 1..120_000 }
                                ?.let { catalog.startIoDrain(id, it) }
                        } catch (_: DurableStoragePaused) {
                            println("PAYLOAD_DRAIN_STORAGE_PAUSED reason=DISK_FULL")
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                            return@post null
                        }
                        if (status == null) ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text(status?.name ?: "REFUSED")
                    }
                }
                val jointOps = if (drainEnabled) listOf("joint-profile", "joint-retire", "joint-activate",
                    "joint-activate-rollback", "joint-activate-child", "joint-generic", "joint-activation", "joint-roster",
                    "joint-pin", "joint-pin-wrong", "joint-retire-peer", "joint-group-activate",
                    "joint-group-generic", "joint-group-activation", "joint-peer-member", "joint-peer-activate",
                    "joint-peer-activation") else emptyList()
                if (migration != null && drainEnabled) post("/external-payload/joint-lookup") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    val fields = ctx.request.text().split('|')
                    val result = try {
                        require(fields.size == 3)
                        migration.lookup(fields[0], fields[1], fields[2])
                    } catch (_: CommandDenied) {
                        ctx.response.status = HttpStatus.FORBIDDEN
                        return@post ctx.response.text("FORBIDDEN")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        return@post ctx.response.text("INVALID")
                    }
                    when (result) {
                        is AuthorityLookup.Found -> ctx.response.text(result.value.decodeToString())
                        AuthorityLookup.NotFound -> {
                            ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text("NOT_FOUND")
                        }
                        AuthorityLookup.Unknown -> {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("UNKNOWN")
                        }
                    }
                }
                if (migration != null) for (op in listOf("prepare", "copy", "rollback", "takeover", "collect", "collect-key") + jointOps)
                    post("/external-payload/$op") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else {
                            val result = try { migration.call(op, ctx.request.text()) }
                            catch (_: DurableStoragePaused) {
                                println("PAYLOAD_MIGRATION_STORAGE_PAUSED reason=DISK_FULL")
                                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                                ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                                return@post null
                            }
                            catch (_: PayloadUploadUnavailable) {
                                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                                ctx.response.text("PAYLOAD_UPLOAD_PAUSED")
                                return@post null
                            }
                            catch (_: MigrationBatchConflict) { null }
                            catch (_: MigrationPayloadCopyRejected) { null }
                            catch (_: MigrationPayloadCopyRejectedForFixture) { null }
                            catch (_: PayloadReferencePaused) { null }
                            catch (_: PayloadIntegrityFailure) { null }
                            catch (_: PayloadLeaseExpired) { null }
                            catch (failure: IllegalStateException) {
                                if (op != "joint-activate-child" || failure.message != "Durable transaction has unfinished child jobs")
                                    throw failure
                                ctx.response.status = HttpStatus.CONFLICT
                                return@post ctx.response.text("UNFINISHED_CHILD")
                            }
                            catch (_: IllegalArgumentException) { null }
                            if (result == null) ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text(result ?: "REFUSED")
                        }
                    }
                val closedOps = if (closedExternalDrain) listOf("direct-stage-legacy", "direct-detach", "multipart-stage",
                    "multipart-attach", "multipart-detach", "multipart-sweep") else emptyList()
                val versionedOps = if (versionedDirect) listOf("direct-put-version", "direct-stage-version", "direct-read-version",
                    "direct-collect-version", "direct-release-probes") else emptyList()
                val multipartVersionOps = if (versionedMultipart) listOf("multipart-recover-version", "multipart-read-version") else emptyList()
                val recoveryOps = buildList {
                    if (deleteRecovery && versionedDirect) add("direct-recover-delete")
                    if (deleteRecovery && versionedMultipart) add("multipart-recover-delete")
                    if (probeRecovery) add("multipart-release-probes")
                }
                val lifecycleOps = if (multipartLifecycle) listOf("multipart-recover-init", "multipart-recover-abort") else emptyList()
                val partRecoveryOps = if (multipartPartRecovery) listOf("multipart-abort-expired-part") else emptyList()
                for (op in listOf("begin", "put", "managed-put", "stage", "attach", "detach", "read", "renew-read",
                    "reference-bridge-check", "read-in-transaction", "prepare-read", "prepare-read-short", "read-prepared", "collect", "sweep",
                    "multipart-begin", "multipart-part", "multipart-complete", "multipart-abort",
                    "multipart-abort-expired", "multipart-collect",
                    "direct-begin", "direct-claim", "direct-close", "direct-stage", "direct-attach", "direct-collect",
                    "direct-reconcile") + closedOps + versionedOps + multipartVersionOps + recoveryOps + lifecycleOps + partRecoveryOps) post("/payload/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        val fields = ctx.request.text().split('|', limit = 3)
                        val key = fields.first()
                        val response = try { when (op) {
                            "multipart-begin" -> multipart?.begin("owner", 60_000, 60_000)?.let { "${it.key}|${it.token}" }
                            "multipart-part" -> multipart?.putPart("owner", PayloadUpload(key, fields[1]), 1,
                                fields[2].encodeToByteArray())?.etag
                            "multipart-complete" -> if (multipart?.complete("owner", PayloadUpload(key, fields[1]),
                                    listOf(S3CompletedPart(1, fields[2]))) == true) "COMPLETED" else null
                            "multipart-recover-version" -> if (multipart?.recoverCompletion("owner", PayloadUpload(key, fields[1])) == true)
                                "RECOVERED" else null
                            "multipart-recover-init", "multipart-recover-abort" -> if (checkNotNull(multipart).recoverLifecycle(
                                    "owner", PayloadUpload(key, fields[1]),
                                    if (op == "multipart-recover-init") PayloadMultipartMutation.INITIATE else PayloadMultipartMutation.ABORT))
                                "RECOVERED" else null
                            "multipart-read-version" -> checkNotNull(multipart).verifiedVersion("owner", PayloadUpload(key, fields[1]))?.let { version ->
                                catalog.readVersion(key, "owner", version.id, fields[2], 8_000, 8_000) { objectKey, exact, expected, lease ->
                                    lease.checkLive()
                                    val value = (storage as S3VersionedMultipartStorage).readVersion(objectKey, StorageObjectVersion(exact), 1024)
                                        .decodeToString(throwOnInvalidSequence = true)
                                    lease.checkLive()
                                    check(digest(value) == expected)
                                    value
                                }
                            }
                            "multipart-abort" -> if (multipart?.abort("owner", PayloadUpload(key, fields[1])) == true) "ABORTED" else null
                            "multipart-abort-expired" -> multipart?.abortExpiredBatch(10)?.toString()
                            "direct-release-probes" -> catalog.releaseDrainedDirectProbes(1).toString()
                            "multipart-release-probes" -> checkNotNull(multipart).releaseDrainedProbes(1).toString()
                            "multipart-abort-expired-part" -> if (multipart?.abortExpiredPart("owner", PayloadUpload(key, fields[1])) == true)
                                "ABORTED" else null
                            "multipart-collect" -> if (multipart?.collect(key) == true) "COLLECTED" else null
                            "multipart-recover-delete" -> if (checkNotNull(multipart).recoverCollection(key)) "COLLECTED" else null
                            "direct-recover-delete" -> if (checkNotNull(directCollection).recover(key)) "COLLECTED" else null
                            "multipart-sweep" -> multipart?.cleanupBatch(10, 500)?.toString()
                            "multipart-stage" -> if (multipart?.stage("owner", PayloadUpload(key, fields[1]), fields[2]) == true)
                                "STAGED" else null
                            "multipart-attach", "multipart-detach" -> multipart?.let { broker ->
                                db.transaction(broker) {
                                    val upload = PayloadUpload(key, fields[1])
                                    if (fetchAll("SELECT id FROM fixture_payload_owner WHERE id='owner' FOR UPDATE").isEmpty()) null
                                    else if (op == "multipart-attach") "ATTACHED".takeIf { broker.attach("owner", upload) }
                                    else "DETACHED".takeIf { broker.detach("owner", upload) }
                                }
                            }
                            "direct-begin" -> direct?.beginExternal("owner", 60_000, 60_000)?.let { "${it.key}|${it.token}" }
                            "direct-claim" -> if (direct?.claimExternalUpload("owner", PayloadUpload(key, fields[1])) == true) "CLAIMED" else null
                            "direct-close" -> if (direct?.closeExternalUpload("owner", PayloadUpload(key, fields[1])) == true) "CLOSED" else null
                            "direct-put-version" -> checkNotNull(versionedStorage)
                                .writeVersioned(key, fields[1].encodeToByteArray()).id
                            "direct-stage-version" -> {
                                val upload = PayloadUpload(key, fields[1])
                                val version = db.fetchAll("""
                                    SELECT version FROM fixture_external_version WHERE object_key=CAST(:key AS uuid)
                                      AND token=CAST(:token AS uuid)
                                """.trimIndent(), mapOf("key" to key, "token" to upload.token)).singleOrNull()?.string("version")
                                if (version != null && checkNotNull(direct).stageExternalVersion("owner", upload, version) { objectKey, exact ->
                                    digest(checkNotNull(versionedStorage).readVersion(objectKey, StorageObjectVersion(exact), 1024)
                                        .decodeToString(throwOnInvalidSequence = true))
                                }) "STAGED" else null
                            }
                            "direct-read-version" -> checkNotNull(direct).readVersion(key, "owner", fields[1], fields[2], 8_000, 8_000) {
                                objectKey, exact, expected, lease ->
                                lease.checkLive()
                                val bytes = checkNotNull(versionedStorage).readVersion(objectKey, StorageObjectVersion(exact), 1024)
                                lease.checkLive()
                                val value = bytes.decodeToString(throwOnInvalidSequence = true)
                                check(digest(value) == expected)
                                value
                            }
                            "direct-collect-version" -> if (directCollection?.collect(key) ?: checkNotNull(direct).collectVersion(key) { objectKey, exact ->
                                val version = StorageObjectVersion(exact)
                                val operator = checkNotNull(versionedStorage)
                                operator.deleteVersion(objectKey, version)
                                try {
                                    operator.readVersion(objectKey, version, 1024)
                                    error("Pinned object version still present after deletion")
                                } catch (_: StorageNotFoundException) {
                                    // An absent exact version is the collection proof.
                                }
                            }) "COLLECTED" else null
                            "direct-stage" -> direct?.takeUnless { versionedDirect }?.let { external ->
                                val upload = PayloadUpload(key, fields[1])
                                val staged = if (closedExternalDrain) external.stageExternal("owner", upload) { admittedKey ->
                                    digest(storage.read(admittedKey).decodeToString(throwOnInvalidSequence = true))
                                } else external.stageExternal("owner", upload,
                                    digest(storage.read(key).decodeToString(throwOnInvalidSequence = true)))
                                "STAGED".takeIf { staged }
                            }
                            "direct-stage-legacy" -> try {
                                if (direct?.stageExternal("owner", PayloadUpload(key, fields[1]), fields[2]) == true) "STAGED" else null
                            } catch (error: IllegalStateException) {
                                if (error.message != "Closed external drain requires witnessed storage verification") throw error
                                null
                            }
                            "direct-attach", "direct-detach" -> direct?.let { external ->
                                db.transaction(external) {
                                    val upload = PayloadUpload(key, fields[1])
                                    if (fetchAll("SELECT id FROM fixture_payload_owner WHERE id='owner' FOR UPDATE").isEmpty()) null
                                    else if (op == "direct-attach") "ATTACHED".takeIf { external.attachExternal("owner", upload) }
                                    else "DETACHED".takeIf { external.detachExternal("owner", upload) }
                                }
                            }
                            "direct-collect" -> if (direct?.collect(key, ::delete) == true) "COLLECTED" else null
                            "direct-reconcile" -> direct?.reconcileExpiredExternalUploads(10, 500)?.toString()
                            "begin" -> if (drainEnabled && key != "managed") null
                            else catalog.begin(60_000, 60_000, managed = key == "managed").let { "${it.key}|${it.token}" }
                            "put" -> if (!drainEnabled && db.fetchAll("SELECT 1 FROM nd_payload WHERE tenant='local' AND upload_phase='LEGACY' AND object_key=CAST(:key AS uuid)",
                                    mapOf("key" to key)).isNotEmpty()) {
                                // Fault barrier after the fixture accepted the upload request, before writing to S3.
                                db.fetchAll("SELECT id FROM payload_put_gate WHERE id=1 FOR UPDATE")
                                storage.write(key, fields[1].encodeToByteArray(), WriteOptions(overwrite = false))
                                "STORED"
                            } else null
                            "managed-put" -> if (catalog.uploadOnce(PayloadUpload(key, fields[1])) { objectKey ->
                                    db.fetchAll("SELECT id FROM payload_put_gate WHERE id=1 FOR UPDATE")
                                    storage.write(objectKey, fields[2].encodeToByteArray(), WriteOptions(overwrite = false))
                                }) "STORED" else null
                            "stage" -> if (catalog.stage(PayloadUpload(key, fields[1]), digest(storage.read(key).decodeToString(throwOnInvalidSequence = true)))) "STAGED" else null
                            "attach", "detach" -> {
                                val mutate: suspend DbContext.() -> String? = {
                                    val owner = fields[1]
                                    if (fetchAll("SELECT 1 FROM fixture_payload_owner WHERE id=:id FOR UPDATE", mapOf("id" to owner)).isEmpty()) null
                                    else if (op == "attach" && catalog.attach(key, owner)) {
                                        fetchAll("SELECT id FROM payload_attach_gate WHERE id=1 FOR UPDATE")
                                        "ATTACHED"
                                    } else if (op == "detach" && catalog.detach(key, owner)) "DETACHED"
                                    else null
                                }
                                db.transaction(catalog, mutate)
                            }
                            "reference-bridge-check" -> {
                                val owner = fields[1]
                                check(runCatching { db.transaction { catalog.attach(key, owner) } }.exceptionOrNull() is IllegalStateException)
                                check(runCatching { db.transaction { catalog.detach(key, owner) } }.exceptionOrNull() is IllegalStateException)
                                check(runCatching { db.transaction { db.transaction(catalog) { false } } }.exceptionOrNull() is IllegalStateException)
                                val rollback = IllegalStateException("fixture rollback")
                                check(runCatching {
                                    db.transaction<Unit>(catalog) {
                                        val other = PayloadCatalog(db, "local")
                                        var entered = false
                                        check(runCatching { transaction(other) { entered = true } }
                                            .exceptionOrNull() is IllegalStateException && !entered)
                                        coroutineScope {
                                            async {
                                                check(runCatching { catalog.attach(key, owner) }.exceptionOrNull() is IllegalStateException)
                                            }.await()
                                        }
                                        transaction(catalog) {
                                            check(fetchAll("SELECT 1 FROM fixture_payload_owner WHERE id=:id FOR UPDATE",
                                                mapOf("id" to owner)).isNotEmpty())
                                            check(catalog.attach(key, owner))
                                        }
                                        throw rollback
                                    }
                                }.exceptionOrNull() === rollback)
                                check(runCatching {
                                    db.transaction<Unit>(catalog) {
                                        val failure = runCatching {
                                            transaction<Unit>(catalog) {
                                                check(fetchAll("SELECT 1 FROM fixture_payload_owner WHERE id=:id FOR UPDATE",
                                                    mapOf("id" to owner)).isNotEmpty())
                                                check(catalog.attach(key, owner))
                                                throw rollback
                                            }
                                        }.exceptionOrNull()
                                        check(failure === rollback)
                                        check(execute("UPDATE fixture_payload_owner SET id=id WHERE id=:id",
                                            mapOf("id" to owner)) == 1L)
                                    }
                                }.exceptionOrNull() === rollback)
                                for (nested in listOf(false, true)) {
                                    var rejected: Throwable? = null
                                    val aborted = runCatching {
                                        db.transaction(catalog) {
                                            check(fetchAll("SELECT 1 FROM fixture_payload_owner WHERE id=:id FOR UPDATE",
                                                mapOf("id" to owner)).isNotEmpty())
                                            check(catalog.attach(key, owner))
                                            val other = PayloadCatalog(db, "local")
                                            rejected = runCatching {
                                                if (nested) transaction(other) { throw AssertionError("Foreign catalog admitted") }
                                                else other.detach(key, owner)
                                            }.exceptionOrNull()
                                            check(rejected is IllegalStateException)
                                            check(execute("UPDATE fixture_payload_owner SET id=id WHERE id=:id",
                                                mapOf("id" to owner)) == 1L)
                                        }
                                    }.exceptionOrNull()
                                    check(rejected != null && aborted === rejected)
                                }
                                val unfinished = runCatching {
                                    db.transaction<Unit>(catalog) {
                                        check(fetchAll("SELECT 1 FROM fixture_payload_owner WHERE id=:id FOR UPDATE",
                                            mapOf("id" to owner)).isNotEmpty())
                                        check(catalog.attach(key, owner))
                                        leavePendingBridgeChild()
                                    }
                                }.exceptionOrNull()
                                check(unfinished is IllegalStateException &&
                                    unfinished.message == "Durable transaction has unfinished child jobs") {
                                    "Unexpected payload bridge exit: $unfinished"
                                }
                                "VERIFIED"
                            }
                            "read-in-transaction" -> db.transaction {
                                check(fetchAll("SELECT 1 FROM fixture_payload_owner WHERE id=:id FOR UPDATE",
                                    mapOf("id" to fields[1])).isNotEmpty())
                                try {
                                    catalog.readRenewing(key, fields[1], fields[2], 8_000, 30_000) { _, _, _ ->
                                        error("Storage callback entered inside the locked transaction")
                                    }
                                    error("Payload read did not reject the caller's transaction")
                                } catch (error: IllegalStateException) {
                                    if (error.message != "Payload I/O requires its own transaction boundary") throw error
                                    null
                                }
                            }
                            "read", "renew-read" -> catalog.readRenewing(key, fields[1], fields[2], 8_000, 30_000) { objectKey, expected, renew ->
                                if (op == "renew-read") {
                                    db.fetchAll("SELECT id FROM payload_renew_gate WHERE id=1 FOR UPDATE")
                                    renew()
                                    db.execute("INSERT INTO fixture_verified_get(object_key) VALUES (CAST(:key AS uuid))",
                                        mapOf("key" to objectKey))
                                }
                                db.fetchAll("SELECT id FROM payload_read_gate WHERE id=1 FOR UPDATE")
                                readVerified(objectKey, expected)
                            }
                            "prepare-read", "prepare-read-short" -> if (catalog.prepareRead(key, fields[1], fields[2],
                                    if (op == "prepare-read-short") 2_000 else 8_000, 30_000)) {
                                db.fetchAll("SELECT id FROM payload_prepare_gate WHERE id=1 FOR UPDATE")
                                "PREPARED"
                            } else null
                            "read-prepared" -> catalog.readPrepared(key, fields[1], fields[2], 8_000) { objectKey, expected, lease ->
                                db.fetchAll("SELECT id FROM payload_read_gate WHERE id=1 FOR UPDATE")
                                lease.checkLive()
                                db.execute("INSERT INTO fixture_verified_get(object_key) VALUES (CAST(:key AS uuid))", mapOf("key" to objectKey))
                                lease.checkLive()
                                readVerified(objectKey, expected)
                            }
                            "sweep" -> catalog.cleanupBatch(10, 500, ::delete).toString()
                            else -> if (catalog.collect(key, ::delete)) "DELETED" else null
                        } } catch (_: PayloadLeaseExpired) { null }
                        catch (_: PayloadReferencePaused) { null }
                        catch (_: DurableStoragePaused) {
                            val phase = when (op) {
                                "collect", "sweep", "multipart-collect", "direct-collect", "direct-reconcile" -> "COLLECTION"
                                "read", "renew-read", "prepare-read", "prepare-read-short", "read-prepared" -> "READER"
                                "begin", "managed-put", "stage", "multipart-begin", "multipart-part", "multipart-complete",
                                "multipart-abort", "multipart-abort-expired", "direct-begin", "direct-claim", "direct-close", "direct-stage" -> "UPLOAD"
                                else -> "REFERENCE"
                            }
                            println("PAYLOAD_${phase}_STORAGE_PAUSED reason=DISK_FULL")
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                            return@post null
                        }
                        catch (_: PayloadUploadUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("PAYLOAD_UPLOAD_PAUSED")
                            return@post null
                        }
                        catch (failure: PayloadIntegrityFailure) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("PAYLOAD_UNAVAILABLE:${failure.problem.name}")
                            return@post null
                        }
                        catch (failure: Exception) {
                            if (failure is CancellationException || !failure.isPostgresLockUnavailable()) throw failure
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("PAYLOAD_LOCK_TIMEOUT")
                            return@post null
                        }
                        if (response == null) ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text(response ?: "REFUSED")
                    }
                }
            }
        }
    } finally { runBlocking { try { worker?.cancelAndJoin() } finally { client.close() } } }
}

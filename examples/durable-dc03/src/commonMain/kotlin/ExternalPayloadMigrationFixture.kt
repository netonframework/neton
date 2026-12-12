import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.durable.AuthorityLookup
import neton.durable.ExternalPayloadMigration
import neton.durable.ExternalPayloadAuthorityRead
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationExternalProfile
import neton.durable.MigrationExternalSource
import neton.durable.MigrationGroupMember
import neton.durable.MigrationPayloadCopyRejected
import neton.durable.MigrationPayloadSource
import neton.durable.PayloadCatalog
import neton.durable.PayloadMigrationCutover
import neton.durable.PayloadUpload
import neton.durable.transaction
import neton.http.client.HttpClient
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientStreamChunk
import neton.storage.StorageOperator
import neton.storage.WriteOptions
import neton.storage.s3.S3MultipartStorage
import kotlin.time.Duration.Companion.seconds

internal class ExternalPayloadMigrationFixture(private val db: DbContext, private val sourceDb: DbContext,
    private val source: PayloadCatalog, private val sourceStore: StorageOperator, private val targetStore: StorageOperator,
    client: HttpClient, jointDrain: Boolean,
    verifyExternalIsolation: suspend (MigrationGroupMember, String) -> Boolean) {
    private val target = PayloadCatalog(db, "migration-target")
    private val batches = MigrationBatches(db, "target")
    private val origin = MigrationBatches(sourceDb, "origin")
    private val member = MigrationGroupMember(MigrationCutoverPlan("plan", "a".repeat(64), "origin", 1,
        "target", "8ccaab66-2096-4d8b-9e70-e4116257b588", 2, "c".repeat(64)), 1, "d".repeat(64))
    private val cutover = if (jointDrain) PayloadMigrationCutover(sourceDb, db, member, "local", verifyExternalIsolation) else null
    private val reader = if (jointDrain) ExternalPayloadAuthorityRead(db, member.plan, member.manifestVersion,
        member.manifestDigest, "migration-target", origin::retirement,
        readTarget = { key, limit, lease ->
            val url = targetStore.presignRead(key, 5.seconds)
            val bytes = ByteArray(limit)
            var size = 0
            lease.checkLive()
            client.stream(HttpClientRequest(HttpClientMethod.Get, url)).collect { chunk ->
                lease.checkLive()
                val part = when (chunk) {
                    is HttpClientStreamChunk.Bytes -> chunk.bytes
                    is HttpClientStreamChunk.Text -> chunk.text.encodeToByteArray()
                    else -> null
                }
                if (part != null) {
                    require(part.size <= limit - size)
                    part.copyInto(bytes, size)
                    size += part.size
                }
            }
            require(size == limit)
            db.execute("INSERT INTO fixture_verified_get(object_key) VALUES (CAST(:key AS uuid))", mapOf("key" to key))
            db.fetchAll("SELECT id FROM payload_renew_gate WHERE id=1 FOR UPDATE")
            bytes
        }, sha256 = ::digest) else null
    private val migration = ExternalPayloadMigration(source, "origin", db, "target", "migration-target",
        readSource = { key, limit, lease ->
            sourceDb.fetchAll("SELECT id FROM payload_read_gate WHERE id=1 FOR UPDATE")
            lease.checkLive()
            require(sourceStore.stat(key).size == limit.toLong())
            lease.checkLive()
            sourceStore.read(key)
        }, putTargetOnce = { key, bytes ->
            targetStore.write(key, bytes, WriteOptions(overwrite = false))
        }, readTarget = { key, limit ->
            db.fetchAll("SELECT id FROM payload_renew_gate WHERE id=1 FOR UPDATE")
            require(targetStore.stat(key).size == limit.toLong())
            targetStore.read(key)
        }, sha256 = ::digest)

    private suspend fun digest(bytes: ByteArray) =
        db.fetchAll("SELECT encode(sha256(decode(:hex,'hex')),'hex') AS digest",
            mapOf("hex" to bytes.toHexString())).single().string("digest")

    suspend fun lookup(batchId: String, slot: String, token: String): AuthorityLookup<ByteArray> =
        requireNotNull(reader).lookup(batchId, slot, token) {
            db.fetchAll("SELECT allowed FROM fixture_payload_lookup_policy").single().boolean("allowed")
        }

    suspend fun call(operation: String, input: String): String {
        if (operation == "collect") return target.cleanupBatch(10, 500) { key -> targetStore.delete(key) }.toString()
        if (operation == "collect-key") {
            if (!target.collect(input) { key -> targetStore.delete(key) }) throw MigrationPayloadCopyRejectedForFixture()
            return "COLLECTED"
        }
        if (operation.startsWith("joint-")) {
            val joint = requireNotNull(cutover)
            val authority = MigrationAuthority("plan", "a".repeat(64), input)
            return when (operation) {
                "joint-profile" -> joint.profileDigest()
                "joint-activation" -> {
                    if (Json.decodeFromString<MigrationGroupMember>(input) != member)
                        throw MigrationPayloadCopyRejectedForFixture()
                    Json.encodeToString(batches.activation(member.plan, member.manifestVersion, member.manifestDigest)
                        ?: throw MigrationPayloadCopyRejectedForFixture())
                }
                "joint-retire" -> origin.retire(authority, member.plan, batches::reservation).receiptId
                "joint-activate", "joint-activate-rollback" -> joint.activate(authority) {
                    check(execute("INSERT INTO fixture_import(source_id,value) VALUES (0,'activated')") == 1L)
                    if (operation == "joint-activate-rollback") throw MigrationPayloadCopyRejectedForFixture()
                }.receiptId
                "joint-generic" -> batches.activate(authority, member.plan, member.manifestVersion, member.manifestDigest,
                    origin::retirement) { error("Generic activation bypassed the payload profile") }.receiptId
                else -> error("Unknown joint drain operation")
            }
        }
        val fields = input.split('|')
        if (operation == "prepare" && fields.first() == "multipart-source-attach") {
            require(fields.size == 4)
            val upload = PayloadUpload(fields[1], fields[2])
            val broker = source.multipart(requireNotNull(sourceStore as? S3MultipartStorage))
            if (!broker.stage("owner", upload, fields[3])) throw MigrationPayloadCopyRejectedForFixture()
            val attached = sourceDb.transaction(broker) {
                fetchAll("SELECT id FROM fixture_payload_owner WHERE id='owner' FOR UPDATE").isNotEmpty() &&
                    broker.attach("owner", upload)
            }
            if (!attached) throw MigrationPayloadCopyRejectedForFixture()
            return "ATTACHED"
        }
        val authority = MigrationAuthority("plan", "a".repeat(64), fields[0])
        if (operation == "takeover") return batches.takeover(authority, 60_000).controllerToken
        // Copy without a reader token is an explicit receipt query, never a transfer attempt.
        val external = fields.size in 12..13
        val base = if (external) fields.size - 3 else fields.size
        val recover = operation == "copy" && base == 9
        require(recover || base == 10)
        val batch = MigrationBatch(fields[1], "b".repeat(64), fields[2].toLong(), fields[3].toLong(), fields[4].toLong())
        val evidence = if (external) MigrationExternalSource(MigrationExternalProfile.valueOf(fields[base]),
            fields[base + 1].toLong(), fields[base + 2].ifEmpty { null }) else null
        val payload = MigrationPayloadSource("body", fields[5], fields[6], fields[7], fields[8].toLong(), external = evidence)
        if (recover) return Json.encodeToString(migration.recover(authority, batch, payload))
        if (operation == "copy") return Json.encodeToString(migration.copyOrRecover(authority, batch, payload, fields[9]) { binding, _ ->
            importPayload(batch, binding.objectKey)
        })
        val prepared = migration.prepare(payload, fields[9])
        if (operation == "prepare") return Json.encodeToString(prepared.binding)
        db.fetchAll("SELECT id FROM payload_prepare_gate WHERE id=1 FOR UPDATE")
        return Json.encodeToString(migration.commit(authority, batch, prepared) { binding, _ ->
            importPayload(batch, binding.objectKey)
            if (operation == "rollback") throw MigrationPayloadCopyRejectedForFixture()
        })
    }

    private suspend fun DbContext.importPayload(batch: MigrationBatch, objectKey: String) {
        check(execute("INSERT INTO fixture_import(source_id,value) VALUES (:id,:key)",
            mapOf("id" to batch.nextCursor, "key" to objectKey)) == 1L)
    }
}

internal class MigrationPayloadCopyRejectedForFixture : IllegalStateException()

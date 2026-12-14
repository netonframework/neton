import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.durable.AuthorityLookup
import neton.durable.ExternalPayloadMigration
import neton.durable.ExternalPayloadAuthorityRead
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationExternalProfile
import neton.durable.MigrationExternalSource
import neton.durable.MigrationGroupMember
import neton.durable.MigrationPayloadCopyRejected
import neton.durable.MigrationPayloadSource
import neton.durable.MigrationOwnedPayload
import neton.durable.MigrationRetirementReceipt
import neton.durable.MultiResourceMigration
import neton.durable.PayloadCatalog
import neton.durable.PayloadMigrationCutover
import neton.durable.PayloadReferencePaused
import neton.durable.PayloadUpload
import neton.durable.detachOwned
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
    private val client: HttpClient, private val jointDrain: Boolean,
    private val closedActivation: Boolean, private val sourceTenant: String, manifestVersion: Long,
    private val groupPeerMember: MigrationGroupMember? = null,
    private val readGroupPeerRetirement: (suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?)? = null,
    private val verifyExternalIsolation: suspend (MigrationGroupMember, String) -> Boolean) {
    private val target = PayloadCatalog(db, "migration-target")
    private val batches = MigrationBatches(db, "target")
    private val origin = MigrationBatches(sourceDb, "origin")
    private val peerPlan = groupPeerMember?.plan ?: MigrationCutoverPlan("plan", "1".repeat(64), "peer-origin", 1, "peer-target",
        "75aca00b-36bc-4628-9a35-e828d889bebf", 2, "2".repeat(64))
    private val peerOrigin = MigrationBatches(sourceDb, peerPlan.sourceResource)
    private val peerTarget = MigrationBatches(db, peerPlan.targetResource)
    private val member = MigrationGroupMember(MigrationCutoverPlan("plan", "a".repeat(64), "origin", 1,
        "target", "8ccaab66-2096-4d8b-9e70-e4116257b588", 2, "c".repeat(64)), manifestVersion, "d".repeat(64))
    private fun cutover(member: MigrationGroupMember) =
        PayloadMigrationCutover(sourceDb, db, member, sourceTenant, verifyExternalIsolation)

    suspend fun sealClosedSource(): Boolean {
        check(closedActivation)
        return source.sealClosedExternalDrain(member.plan)
    }

    private val cutover = if (jointDrain) cutover(member) else null
    private val reader = if (jointDrain) reader(member) else null

    private fun reader(member: MigrationGroupMember) = ExternalPayloadAuthorityRead(db, member.plan, member.manifestVersion,
        member.manifestDigest, "migration-target", neton.core.config.getEnv("DC03_PAYLOAD_AUTHORITY_GROUP"), origin::retirement,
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
        }, sha256 = ::digest)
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

    private suspend fun allowLookup(): Boolean =
        db.fetchAll("SELECT allowed FROM fixture_payload_lookup_policy").single().boolean("allowed")

    suspend fun lookup(batchId: String, slot: String, token: String): AuthorityLookup<ByteArray> {
        if (jointDrain && (slot.startsWith("owned:") || slot.startsWith("plain:"))) {
            val fields = slot.split(':')
            require(fields.size == 4)
            val owned = member.copy(manifestDigest = fields[3])
            if (fields[0] == "plain") return reader(owned).lookup(batchId, fields[1], token, ::allowLookup)
            return reader(owned).lookupOwned(batchId, fields[1], token, fields[2], ::allowLookup)
        }
        return requireNotNull(reader).lookup(batchId, slot, token, ::allowLookup)
    }

    suspend fun call(operation: String, input: String): String {
        if (jointDrain && operation.startsWith("joint-") && input.startsWith("owned|"))
            return ownedCutover(operation, input.split('|'))
        if (jointDrain && operation == "prepare" && input.startsWith("owned-target|"))
            return ownedTargetProbe(input.split('|'))
        if (operation == "collect") return target.cleanupBatch(10, 500) { key -> targetStore.delete(key) }.toString()
        if (operation == "collect-key") {
            if (!target.collect(input) { key -> targetStore.delete(key) }) throw MigrationPayloadCopyRejectedForFixture()
            return "COLLECTED"
        }
        if (operation.startsWith("joint-")) {
            val joint = requireNotNull(cutover)
            val authority = MigrationAuthority("plan", "a".repeat(64), input)
            return when (operation) {
                "joint-profile" -> if (closedActivation) throw MigrationPayloadCopyRejectedForFixture() else joint.profileDigest()
                "joint-activation" -> {
                    if (Json.decodeFromString<MigrationGroupMember>(input) != member)
                        throw MigrationPayloadCopyRejectedForFixture()
                    Json.encodeToString(batches.activation(member.plan, member.manifestVersion, member.manifestDigest)
                        ?: throw MigrationPayloadCopyRejectedForFixture())
                }
                "joint-retire" -> origin.retire(authority, member.plan, batches::reservation).receiptId
                "joint-activate", "joint-activate-rollback" -> {
                    if (closedActivation) throw MigrationPayloadCopyRejectedForFixture()
                    joint.activate(authority) {
                        check(execute("INSERT INTO fixture_import(source_id,value) VALUES (0,'activated')") == 1L)
                        if (operation == "joint-activate-rollback") throw MigrationPayloadCopyRejectedForFixture()
                    }.receiptId
                }
                "joint-generic" -> batches.activate(authority, member.plan, member.manifestVersion, member.manifestDigest,
                    origin::retirement) { error("Generic activation bypassed the payload profile") }.receiptId
                else -> error("Unknown joint drain operation")
            }
        }
        val ownerCopy = if (jointDrain && input.startsWith("owned-copy|")) input.split('|', limit = 3) else null
        require(ownerCopy == null || ownerCopy.size == 3)
        val fields = (ownerCopy?.get(2) ?: input).split('|')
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
        val payload = MigrationPayloadSource("body", fields[5], fields[6], fields[7], fields[8].toLong(),
            external = evidence, targetOwner = ownerCopy?.get(1))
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

    private suspend fun ownedCutover(operation: String, fields: List<String>): String {
        require(fields.size == 3)
        val authority = MigrationAuthority("plan", member.plan.planDigest, fields[1])
        val actual = member.copy(manifestDigest = fields[2])
        val owned = cutover(actual)
        fun peer(other: MigrationCutoverPlan = peerPlan) =
            groupPeerMember?.copy(plan = other) ?: MigrationGroupMember(other, 0, other.sourceSnapshotDigest)
        fun group(other: MigrationCutoverPlan = peerPlan) = MultiResourceMigration(db, listOf(actual, peer(other)))
        suspend fun groupBarrier() = group().authorize {
            if (it == peerPlan) {
                if (groupPeerMember == null) peerOrigin.retirement(it)
                else checkNotNull(readGroupPeerRetirement)(it)
            } else origin.retirement(it)
        } ?: throw MigrationPayloadCopyRejectedForFixture()
        return when (operation) {
            "joint-roster" -> MultiResourceMigration.rosterDigest(db, listOf(peerPlan, actual.plan))
            "joint-pin", "joint-pin-wrong" -> {
                val other = if (operation == "joint-pin-wrong") peerPlan.copy(planDigest = "3".repeat(64)) else peerPlan
                val actualGroup = group(other)
                owned.pinGroupedClosedExternal(authority, "migration-target", actualGroup)
                actualGroup.groupDigest()
            }
            "joint-retire-peer" -> peerOrigin.retire(
                MigrationAuthority(peerPlan.migration, peerPlan.planDigest, fields[1]), peerPlan, peerTarget::reservation).receiptId
            "joint-peer-member" -> Json.encodeToString(peer())
            "joint-peer-activation" -> Json.encodeToString(
                peerTarget.activation(peerPlan, 0, peerPlan.sourceSnapshotDigest, group().groupDigest())
                    ?: throw MigrationPayloadCopyRejectedForFixture())
            "joint-peer-activate" -> peerTarget.activateGrouped(
                MigrationAuthority(peerPlan.migration, peerPlan.planDigest, "peer-controller"), peer(), groupBarrier()) {}.receiptId
            "joint-profile" -> when {
                fields[1] == "profile" && closedActivation -> owned.closedExternalOwnerProfileDigest("migration-target")
                fields[1] == "profile" -> owned.ownerProfileDigest("migration-target")
                closedActivation -> owned.closedExternalOwnerManifest(authority, "migration-target")
                else -> owned.ownerManifest(authority, "migration-target")
            }
            "joint-activation" -> Json.encodeToString(batches.activation(actual.plan, actual.manifestVersion, actual.manifestDigest)
                ?: throw MigrationPayloadCopyRejectedForFixture())
            "joint-group-activation" -> Json.encodeToString(batches.activation(actual.plan, actual.manifestVersion,
                actual.manifestDigest, group().groupDigest()) ?: throw MigrationPayloadCopyRejectedForFixture())
            "joint-generic" -> batches.activate(authority, actual.plan, actual.manifestVersion, actual.manifestDigest,
                origin::retirement) { error("Generic activation bypassed the owned payload profile") }.receiptId
            "joint-group-generic" -> batches.activateGrouped(authority, actual, groupBarrier()) {
                error("Generic grouped activation bypassed the closed payload profile")
            }.receiptId
            "joint-activate", "joint-activate-rollback", "joint-activate-child", "joint-group-activate" -> {
                val install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit = { copies ->
                    check(copies.size.toLong() == actual.manifestVersion)
                    for ((binding, owner) in copies) {
                        check(execute("""
                            INSERT INTO fixture_installed_payload_owner(owner,object_key) VALUES (:owner,CAST(:key AS uuid))
                        """.trimIndent(), mapOf("owner" to owner, "key" to binding.objectKey)) == 1L)
                    }
                    fetchAll("SELECT nextval('fixture_owned_install_attempt') AS witness")
                    if (operation == "joint-activate-child") leavePendingBridgeChild()
                    if (operation == "joint-activate-rollback") throw MigrationPayloadCopyRejectedForFixture()
                }
                if (operation == "joint-group-activate")
                    owned.activateGroupedClosedExternalOwned(authority, "migration-target", groupBarrier(), install).receiptId
                else if (closedActivation) owned.activateClosedExternalOwned(authority, "migration-target", install).receiptId
                else owned.activateOwned(authority, "migration-target", install).receiptId
            }
            else -> error("Unknown owned payload operation")
        }
    }

    private suspend fun ownedTargetProbe(fields: List<String>): String {
        require(fields.size == 4)
        val (key, owner) = fields.drop(2)
        return when (fields[1]) {
            "read" -> target.read(key, owner, db.fetchAll("SELECT gen_random_uuid()::text AS id").single().string("id"),
                5_000) { physical, expected ->
                val bytes = targetStore.read(physical)
                check(digest(bytes) == expected)
                bytes.decodeToString()
            } ?: throw MigrationPayloadCopyRejectedForFixture()
            "attach" -> if (db.transaction(target) { target.attach(key, owner) }) "ATTACHED" else throw MigrationPayloadCopyRejectedForFixture()
            "route-detach", "route-corrupt" -> try {
                val address = fields[2].split(':')
                require(address.size == 3)
                val (batchId, slot, manifestDigest) = address
                val route = reader(member.copy(manifestDigest = manifestDigest))
                db.detachOwned(route, batchId, slot, owner) { objectKey ->
                    val params = mapOf("owner" to owner, "key" to objectKey)
                    val binding = "owner=:owner AND object_key=CAST(:key AS uuid)"
                    if (fetchAll("SELECT owner FROM fixture_installed_payload_owner WHERE $binding FOR UPDATE", params).isEmpty() ||
                        execute("DELETE FROM fixture_installed_payload_owner WHERE $binding", params) != 1L)
                        throw MigrationPayloadCopyRejectedForFixture()
                    if (fields[1] == "route-corrupt") {
                        check(execute("""
                            UPDATE nd_migration_control SET verified_digest=CASE
                                WHEN verified_digest=repeat('0',64) THEN repeat('1',64) ELSE repeat('0',64) END
                            WHERE resource_id=:resource AND migration_id=:migration AND phase='ACTIVATED'
                        """.trimIndent(), mapOf("resource" to member.plan.targetResource,
                            "migration" to member.plan.migration)) == 1L)
                    }
                    "DETACHED"
                }
            } catch (_: MigrationBatchConflict) {
                throw MigrationPayloadCopyRejectedForFixture()
            } catch (_: PayloadReferencePaused) {
                throw MigrationPayloadCopyRejectedForFixture()
            }
            "detach" -> db.transaction(target) {
                val params = mapOf("owner" to owner, "key" to key)
                if (fetchAll("""
                    SELECT owner FROM fixture_installed_payload_owner
                    WHERE owner=:owner AND object_key=CAST(:key AS uuid) FOR UPDATE
                """.trimIndent(), params).isEmpty() || !target.detach(key, owner)) throw MigrationPayloadCopyRejectedForFixture()
                check(execute("DELETE FROM fixture_installed_payload_owner WHERE owner=:owner", mapOf("owner" to owner)) == 1L)
                "DETACHED"
            }
            else -> error("Unknown owned payload catalog probe")
        }
    }

    private suspend fun DbContext.importPayload(batch: MigrationBatch, objectKey: String) {
        check(execute("INSERT INTO fixture_import(source_id,value) VALUES (:id,:key)",
            mapOf("id" to batch.nextCursor, "key" to objectKey)) == 1L)
    }
}

internal class MigrationPayloadCopyRejectedForFixture : IllegalStateException()

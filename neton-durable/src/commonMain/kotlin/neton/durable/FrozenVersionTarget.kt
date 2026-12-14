package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.storage.VersionedStorageOperator

@Serializable
data class FrozenVersionRetiredProof(val retirement: MigrationRetirementReceipt, val proof: FrozenVersionProof,
    val readiness: FrozenVersionTargetReady)

/** V063 target for the V062 frozen source proof. The source and all storage callbacks are deployment-pinned. */
class FrozenVersionTarget(
    private val targetDb: DbContext,
    private val scope: FrozenVersionScope,
    sourceStores: Map<String, VersionedStorageOperator>,
    private val readTrustedProof: suspend (FrozenVersionScope) -> FrozenVersionProof?,
    putTargetOnce: suspend (key: String, bytes: ByteArray) -> Unit,
    readTarget: suspend (key: String, maxBytes: Int) -> ByteArray,
    private val sha256: (ByteArray) -> String,
    // A deployment-pinned bounded reader for the exclusive immutable namespace in scope.managedStore.
    readManagedSource: (suspend (key: String, maxBytes: Int) -> ByteArray)? = null,
) {
    init { require((scope.managedStore == null) == (readManagedSource == null)) }
    private val plan = scope.plan
    private val batches = MigrationBatches(targetDb, plan.targetResource)
    private val keys = mapOf("resource" to plan.targetResource, "migration" to plan.migration)
    private val wire = Json { encodeDefaults = true }
    private val profile = scope.managedStore?.let { managed ->
        digest("neton-frozen-version-target-mixed-v1:", buildString {
            for (value in listOf(plan.migration, plan.planDigest, plan.sourceResource, plan.sourceEpoch.toString(),
                plan.targetResource, plan.targetIncarnation, plan.targetEpoch.toString(), plan.sourceSnapshotDigest,
                scope.sourceTenant, scope.targetTenant, scope.directStore.orEmpty(), managed)) {
                append(value.encodeToByteArray().size).append(':').append(value)
            }
        })
    } ?: digest("neton-frozen-version-target-v1:", wire.encodeToString(scope))

    /** Provision `frozen_version_profile_digest` with this digest before source proof discovery or copy. */
    fun profileDigest(): String = profile

    private val copy = FrozenVersionCopy(targetDb, scope, object : FrozenVersionCopyBatches {
        override suspend fun recoverOrAdmit(authority: MigrationAuthority, scope: FrozenVersionScope,
            batch: MigrationBatch, input: FrozenVersionCopyInput): MigrationBatchReceipt? =
            batches.withFrozenVersionTarget(authority, plan, profile, allowActivated = true) { control ->
                check(scope == this@FrozenVersionTarget.scope)
                val pinned = readPin() ?: throw MigrationBatchConflict()
                if (pinned.inventory.inventoryDigest != input.inventoryDigest) throw MigrationBatchConflict()
                val source = pinned.inventory.document.entries.singleOrNull { it.objectKey == input.sourceKey }
                    ?: throw MigrationBatchConflict()
                fetchAll("""
                    SELECT b.request_digest,b.cursor_before,b.cursor_after,b.manifest_version,b.receipt_id::text AS receipt,
                        p.slot,p.tenant,p.object_key::text AS target_key,p.size_bytes,p.target_owner,p.digest,
                        p.source_object_key::text AS source_key,p.source_owner,p.source_profile,p.source_retain_until_ms,
                        p.frozen_source_version,p.frozen_source_store,p.frozen_inventory_digest
                    FROM nd_migration_batch b LEFT JOIN nd_migration_batch_payload p USING (resource_id,migration_id,batch_id)
                    WHERE b.resource_id=:resource AND b.migration_id=:migration AND b.batch_id=:batch
                """.trimIndent(), keys + ("batch" to batch.id)).singleOrNull()?.let { row ->
                    if (row.string("request_digest") != batch.requestDigest || row.long("cursor_before") != batch.cursor ||
                        row.long("cursor_after") != batch.nextCursor || row.long("manifest_version") != batch.expectedVersion + 1 ||
                        !row.matchesSource(source) || row.string("frozen_inventory_digest") != input.inventoryDigest ||
                        row.string("slot") != input.slot || row.string("tenant") != scope.targetTenant ||
                        row.string("target_owner") != input.targetOwner || row.long("size_bytes") != input.sizeBytes)
                        throw MigrationBatchConflict()
                    return@withFrozenVersionTarget MigrationBatchReceipt(batch.id, row.string("receipt"), batch.nextCursor,
                        batch.expectedVersion + 1, listOf(MigrationPayloadBinding(input.slot, scope.targetTenant,
                            row.string("target_key"), source.digest, input.sizeBytes)))
                }
                if (control.string("phase") != "FROZEN" || control.long("manifest_version") != batch.expectedVersion ||
                    control.long("cursor_pos") != batch.cursor || readSeal() != null) throw MigrationBatchConflict()
                null
            }

        override suspend fun commit(authority: MigrationAuthority, scope: FrozenVersionScope, batch: MigrationBatch,
            binding: FrozenVersionCopyBinding, records: List<MigrationSourceRecord>,
            apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt {
            check(scope == this@FrozenVersionTarget.scope)
            val source = binding.source
            val external = FrozenExternalPayload(source.objectKey, source.owner, source.digest, source.profile,
                source.retainUntilEpochMillis, source.store.takeIf { source.profile == MigrationExternalProfile.BROKER_MULTIPART })
            val owner = PendingMigrationOwner(binding.input.targetOwner, plan.sourceResource, scope.sourceTenant, external)
            return batches.commitFrozenVersionCopy(authority, batch, binding, owner, records, admit = {
                val pinned = readPin() ?: throw MigrationBatchConflict()
                if (pinned.inventory.inventoryDigest != binding.input.inventoryDigest ||
                    source !in pinned.inventory.document.entries || readSeal() != null) throw MigrationBatchConflict()
            }) { mappings -> apply(binding.target, mappings) }
        }
    }, sourceStores, { targetDb.readPin() }, putTargetOnce, readTarget, sha256, readManagedSource)

    /** Pin the authenticated source proof once; a replay does not contact the source. */
    suspend fun pin(authority: MigrationAuthority): FrozenVersionProof {
        batches.withFrozenVersionTarget(authority, plan, profile, allowActivated = true) { readPin() }?.let { return it }
        val observed = withTimeoutOrNull(8_000) { readTrustedProof(scope) } ?: throw MigrationBatchConflict()
        val document = observed.inventory.document
        if (document.entries.size !in 1..100) throw MigrationBatchConflict()
        val proof = observed.copy(inventory = observed.inventory.copy(document = document.copy(entries = document.entries.toList())))
        validate(proof)
        if (!proof.inventory.matchesDigest(targetDb)) throw MigrationBatchConflict()
        return batches.withFrozenVersionTarget(authority, plan, profile) {
            readPin()?.let {
                if (it != proof) throw MigrationBatchConflict()
                return@withFrozenVersionTarget it
            }
            check(execute("""
                INSERT INTO nd_frozen_version_target_pin(resource_id,migration_id,inventory_digest,isolation_evidence_id,document)
                VALUES (:resource,:migration,:inventory,:evidence,CAST(:document AS jsonb))
            """.trimIndent(), keys + mapOf("inventory" to proof.inventory.inventoryDigest,
                "evidence" to proof.isolationEvidenceId, "document" to wire.encodeToString(proof.inventory.document))) == 1L)
            proof
        }
    }

    suspend fun copyOrRecover(authority: MigrationAuthority, batch: MigrationBatch, inventoryDigest: String,
        sourceKey: String, slot: String, sizeBytes: Long, targetOwner: String, records: List<MigrationSourceRecord> = emptyList(),
        apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt =
        copy.copyOrRecover(authority, batch, FrozenVersionCopyInput(inventoryDigest, sourceKey, slot, sizeBytes, targetOwner), records, apply)

    /** Verify and publish readiness for a standalone target. Grouped targets must use [sealGrouped]. */
    suspend fun verifyAndSeal(authority: MigrationAuthority): FrozenVersionTargetReady =
        seal(authority, grouped = false)

    /** Seal the local inventory, but do not authorize source retirement until [pinGrouped]. */
    suspend fun sealGrouped(authority: MigrationAuthority): MigrationGroupMember =
        seal(authority, grouped = true).member()

    private suspend fun seal(authority: MigrationAuthority, grouped: Boolean): FrozenVersionTargetReady =
        batches.withFrozenVersionTarget(authority, plan, profile, allowActivated = true, grouped = grouped) { control ->
            readCheckpoint(grouped, verified = !grouped)?.let { return@withFrozenVersionTarget it }
            if (control.string("phase") != "FROZEN" || readSeal() != null) throw MigrationBatchConflict()
            val pin = readPin() ?: throw MigrationBatchConflict()
            lockPayloads()
            val copied = readManifest(pin)
            val checkpoint = copied.maxBy { it.version }
            if (checkpoint.version != control.long("manifest_version") || checkpoint.cursorAfter != control.long("cursor_pos"))
                throw MigrationBatchConflict()
            val ready = FrozenVersionTargetReady(plan, pin.inventory.inventoryDigest, checkpoint.version, manifestDigest(pin, copied))
            val args = keys + mapOf("version" to ready.manifestVersion, "digest" to ready.manifestDigest,
                "cursor" to checkpoint.cursorAfter)
            check(execute("""
                INSERT INTO nd_frozen_version_target_seal(resource_id,migration_id,manifest_version,manifest_digest,cursor_pos)
                VALUES (:resource,:migration,:version,:digest,:cursor)
            """.trimIndent(), args) == 1L)
            if (!grouped) {
                check(execute("""
                    UPDATE nd_migration_control SET verified_version=:version,verified_digest=:digest
                    WHERE resource_id=:resource AND migration_id=:migration AND cursor_pos=:cursor AND manifest_version=:version
                """.trimIndent(), args) == 1L)
            }
            // AFTER triggers run after the candidate digest was computed. Seal only the installed snapshot.
            if (readCheckpoint(grouped, verified = !grouped) != ready) throw MigrationBatchConflict()
            ready
        }

    /** Pin the canonical roster and final group at the exact locally sealed member checkpoint. */
    suspend fun pinGrouped(authority: MigrationAuthority, member: MigrationGroupMember,
        group: MultiResourceMigration): FrozenVersionTargetReady {
        check(!targetDb.inTransaction())
        if (member.plan != plan) throw MigrationBatchConflict()
        val (roster, groupDigest) = try {
            group.digestsFor(member)
        } catch (_: IllegalArgumentException) {
            throw MigrationBatchConflict()
        }
        return batches.withFrozenVersionTarget(authority, plan, profile, allowActivated = true, grouped = true) { control ->
            val local = readCheckpoint(grouped = true, verified = false) ?: throw MigrationBatchConflict()
            if (local.member() != member) throw MigrationBatchConflict()
            with(batches) { pinFrozenVersionGroup(authority, member, profile, roster, groupDigest, local.inventoryDigest,
                activated = control.string("phase") == "ACTIVATED") }
            readReady(groupDigest) ?: throw MigrationBatchConflict()
        }
    }

    /** Committed standalone readiness. Grouped targets require an explicit expected digest. */
    suspend fun ready(): FrozenVersionTargetReady? {
        check(!targetDb.inTransaction())
        return targetDb.readReady()
    }

    /** Committed grouped readiness, including after activation. A local seal alone is not readiness. */
    suspend fun groupedReady(expectedGroup: String): FrozenVersionTargetReady? {
        check(!targetDb.inTransaction())
        require(inboxHash(expectedGroup))
        return targetDb.readReady(expectedGroup)
    }

    /** Open from the original retired proof; committed replay is target-only. */
    suspend fun activate(authority: MigrationAuthority,
        readTrustedRetiredProof: suspend (FrozenVersionScope) -> FrozenVersionRetiredProof?,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt =
        activate(authority, ready() ?: throw MigrationBatchConflict(), null, null, readTrustedRetiredProof, install)

    /** Both the existing multi-resource barrier and the original frozen-version retirement proof are mandatory. */
    suspend fun activateGrouped(authority: MigrationAuthority, member: MigrationGroupMember, expectedGroup: String,
        barrier: MigrationActivationBarrier,
        readTrustedRetiredProof: suspend (FrozenVersionScope) -> FrozenVersionRetiredProof?,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt =
        activateGrouped(authority, member, expectedGroup, { barrier }, readTrustedRetiredProof, install)

    /** Acquire peer evidence only for a first activation. A committed replay uses the pinned target alone. */
    suspend fun activateGrouped(authority: MigrationAuthority, member: MigrationGroupMember, expectedGroup: String,
        acquireBarrier: suspend () -> MigrationActivationBarrier?,
        readTrustedRetiredProof: suspend (FrozenVersionScope) -> FrozenVersionRetiredProof?,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt {
        val checkpoint = groupedReady(expectedGroup) ?: throw MigrationBatchConflict()
        if (checkpoint.member() != member) throw MigrationBatchConflict()
        return activate(authority, checkpoint, expectedGroup, acquireBarrier, readTrustedRetiredProof, install)
    }

    private suspend fun activate(authority: MigrationAuthority, checkpoint: FrozenVersionTargetReady,
        expectedGroup: String?, acquireBarrier: (suspend () -> MigrationActivationBarrier?)?,
        readTrustedRetiredProof: suspend (FrozenVersionScope) -> FrozenVersionRetiredProof?,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt =
        batches.activateFrozenVersionTarget(authority, checkpoint.member(), profile, expectedGroup, acquireBarrier, {
            val pinned = targetDb.readPin() ?: throw MigrationBatchConflict()
            val retired = withTimeoutOrNull(8_000) { readTrustedRetiredProof(scope) }
            retired?.retirement?.takeIf { retired.proof == pinned && retired.readiness == checkpoint &&
                it.plan == plan && it.outboxManifest == null }
        }) {
            if (readReady(expectedGroup) != checkpoint) throw MigrationBatchConflict()
            val pin = readPin() ?: throw MigrationBatchConflict()
            val copied = readManifest(pin)
            if (manifestDigest(pin, copied) != checkpoint.manifestDigest) throw MigrationBatchConflict()
            install(copied.map { it.payload })
            requireCallbackExit()
            lockPayloads()
            if (readManifest(pin) != copied) throw MigrationBatchConflict()
            with(batches) { publishFrozenVersionOwners(scope.targetTenant, copied.map { it.payload to it.receipt }) }
        }

    private fun FrozenVersionTargetReady.member() = MigrationGroupMember(plan, manifestVersion, manifestDigest)

    private suspend fun DbContext.readPin(): FrozenVersionProof? = fetchAll("""
        SELECT i.document::text AS document,i.inventory_digest,i.isolation_evidence_id
        FROM nd_frozen_version_target_pin i JOIN nd_migration_cutover p USING (resource_id,migration_id)
        WHERE i.resource_id=:resource AND i.migration_id=:migration AND p.frozen_version_profile_digest=:profile
          AND $migrationRestoreOpen
    """.trimIndent(), keys + ("profile" to profile)).singleOrNull()?.let { row ->
        FrozenVersionProof(FrozenVersionProposal(wire.decodeFromString<FrozenVersionDocument>(row.string("document")),
            row.string("inventory_digest")), row.string("isolation_evidence_id")).also(::validate)
    }

    private fun validate(proof: FrozenVersionProof) {
        val document = proof.inventory.document
        if (document.scope != scope || !document.validProfile() || !inboxHash(proof.inventory.inventoryDigest) || document.entries.size !in 1..100 ||
            document.entries.zipWithNext().any { (a, b) -> a.objectKey >= b.objectKey } ||
            proof.isolationEvidenceId.length !in 1..128 || proof.isolationEvidenceId.any { it !in '!'..'~' })
            throw MigrationBatchConflict()
    }

    private suspend fun DbContext.readSeal(): Row? = fetchAll("""
        SELECT 1 FROM nd_frozen_version_target_seal WHERE resource_id=:resource AND migration_id=:migration
    """.trimIndent(), keys).singleOrNull()

    private suspend fun DbContext.readReady(expectedGroup: String? = null): FrozenVersionTargetReady? =
        readCheckpoint(grouped = expectedGroup != null, verified = true, expectedGroup = expectedGroup)

    private suspend fun DbContext.readCheckpoint(grouped: Boolean, verified: Boolean,
        expectedGroup: String? = null): FrozenVersionTargetReady? = fetchAll("""
        SELECT c.phase,s.manifest_version,s.manifest_digest,i.inventory_digest FROM nd_frozen_version_target_seal s
        JOIN nd_frozen_version_target_pin i USING (resource_id,migration_id)
        JOIN nd_migration_cutover p USING (resource_id,migration_id)
        JOIN nd_migration_control c USING (resource_id,migration_id)
        WHERE s.resource_id=:resource AND s.migration_id=:migration AND p.frozen_version_profile_digest=:profile
          AND c.phase IN ('FROZEN','ACTIVATED') AND c.cursor_pos=s.cursor_pos AND c.manifest_version=s.manifest_version
          AND (to_jsonb(p)->>'frozen_version_group_roster_digest' IS NOT NULL)=:grouped
          AND (NOT :verified OR (c.verified_version=s.manifest_version AND c.verified_digest=s.manifest_digest))
          AND (NOT :match_group OR (p.activation_group=:expected_group
            AND to_jsonb(p)->>'grouped_manifest_version'=s.manifest_version::text
            AND to_jsonb(p)->>'grouped_manifest_digest'=s.manifest_digest))
          AND $migrationRestoreOpen
    """.trimIndent(), keys + mapOf("profile" to profile, "grouped" to grouped, "verified" to verified,
        "match_group" to (expectedGroup != null), "expected_group" to (expectedGroup ?: ""))).singleOrNull()?.let {
        val ready = FrozenVersionTargetReady(plan, it.string("inventory_digest"), it.long("manifest_version"),
            it.string("manifest_digest"))
        // Readiness authorizes irreversible source retirement. After activation only the historical
        // receipt matters: live owners may already have detached and collected their objects.
        if (it.string("phase") == "FROZEN") {
            val pin = readPin() ?: throw MigrationBatchConflict()
            if (pin.inventory.inventoryDigest != ready.inventoryDigest ||
                manifestDigest(pin, readManifest(pin)) != ready.manifestDigest) throw MigrationBatchConflict()
        }
        ready
    }

    private suspend fun DbContext.lockPayloads() {
        fetchAll("""
            SELECT o.object_key FROM nd_migration_batch_payload p JOIN nd_payload o USING (tenant,object_key)
            WHERE p.resource_id=:resource AND p.migration_id=:migration ORDER BY o.object_key FOR UPDATE OF o
        """.trimIndent(), keys)
    }

    @Serializable
    private data class Copied(val source: FrozenVersionEntry, val payload: MigrationOwnedPayload, val batch: String,
        val receipt: String, val requestDigest: String, val version: Long, val cursorBefore: Long, val cursorAfter: Long,
        val targetRetention: String)

    private fun Row.matchesSource(entry: FrozenVersionEntry): Boolean = stringOrNull("source_key") == entry.objectKey &&
        stringOrNull("source_owner") == entry.owner && stringOrNull("source_profile") == entry.profile.name &&
        longOrNull("source_retain_until_ms") == entry.retainUntilEpochMillis && stringOrNull("digest") == entry.digest &&
        stringOrNull("frozen_source_version") == entry.providerVersion && stringOrNull("frozen_source_store") == entry.store

    private suspend fun DbContext.readManifest(pin: FrozenVersionProof): List<Copied> {
        val sources = pin.inventory.document.entries.associateBy { it.objectKey }
        val rows = fetchAll("""
            SELECT b.batch_id,b.receipt_id::text AS receipt,b.request_digest,b.manifest_version,b.cursor_before,b.cursor_after,
                p.slot,p.tenant,p.object_key::text AS target_key,p.size_bytes,p.target_owner,p.digest,
                p.source_object_key::text AS source_key,p.source_owner,p.source_profile,p.source_retain_until_ms,
                p.frozen_source_version,p.frozen_source_store,p.frozen_inventory_digest,
                extract(epoch FROM o.retain_until)::text AS retention,
                (o.state='STAGED' AND o.upload_phase='SETTLED' AND o.digest=p.digest AND o.integrity_problem IS NULL
                    AND o.migration_owner_pending AND o.migration_bound_owner=p.target_owner AND isfinite(o.retain_until)
                    AND extract(epoch FROM o.retain_until)*1000>=p.source_retain_until_ms
                    AND EXISTS (SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key)
                        AND r.owner='neton-migration:'||b.receipt_id::text)
                    AND NOT EXISTS (SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key)
                        AND r.owner<>'neton-migration:'||b.receipt_id::text)) IS TRUE AS valid
            FROM nd_migration_batch b LEFT JOIN nd_migration_batch_payload p USING (resource_id,migration_id,batch_id)
            LEFT JOIN nd_payload o ON (o.tenant,o.object_key)=(p.tenant,p.object_key)
            WHERE b.resource_id=:resource AND b.migration_id=:migration ORDER BY b.manifest_version LIMIT 101
        """.trimIndent(), keys)
        if (rows.size != sources.size) throw MigrationBatchConflict()
        var cursor = 0L
        val seen = mutableSetOf<String>()
        return rows.mapIndexed { index, row ->
            val source = sources[row.stringOrNull("source_key")] ?: throw MigrationBatchConflict()
            if (!seen.add(source.objectKey) || !row.matchesSource(source) || !row.boolean("valid") ||
                row.string("frozen_inventory_digest") != pin.inventory.inventoryDigest || row.string("tenant") != scope.targetTenant ||
                row.long("manifest_version") != index + 1L || row.long("cursor_before") != cursor) throw MigrationBatchConflict()
            val binding = MigrationPayloadBinding(row.string("slot"), scope.targetTenant, row.string("target_key"),
                source.digest, row.long("size_bytes"))
            val owner = MigrationOwnedPayload(binding, row.string("target_owner"))
            val result = Copied(source, owner, row.string("batch_id"), row.string("receipt"), row.string("request_digest"),
                row.long("manifest_version"), cursor, row.long("cursor_after"), row.string("retention"))
            cursor = result.cursorAfter
            result
        }
    }

    private fun manifestDigest(pin: FrozenVersionProof, copied: List<Copied>): String = digest("neton-frozen-version-target-manifest-v1:",
        "$profile:${pin.inventory.inventoryDigest}:${pin.isolationEvidenceId.length}:${pin.isolationEvidenceId}:${wire.encodeToString(copied)}")

    private fun digest(domain: String, value: String): String = sha256((domain + value).encodeToByteArray()).also { check(inboxHash(it)) }
}

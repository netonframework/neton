package neton.durable

import kotlinx.coroutines.CancellationException
import neton.database.api.DbContext
import neton.database.api.Row

/** Authorized source identity and immutable byte metadata from the migration manifest. */
data class MigrationPayloadSource(
    val slot: String, val objectKey: String, val owner: String, val digest: String, val sizeBytes: Long,
    val external: MigrationExternalSource? = null,
    val targetOwner: String? = null,
)

enum class MigrationExternalProfile { OWNER_DIRECT, BROKER_MULTIPART, MANAGED_IMMUTABLE }

/** Catalog facts pinned by the trusted manifest, not evidence supplied by the uploader. */
data class MigrationExternalSource(
    val profile: MigrationExternalProfile,
    val retainUntilEpochMillis: Long,
    val multipartStore: String? = null,
)

class MigrationPayloadCopyRejected internal constructor(reason: String) : IllegalStateException(reason)

/**
 * Copies one buffered payload per batch, using trusted, preconfigured source and target namespaces.
 * Readers must enforce the supplied byte limit while reading and use bounded I/O. The source reader must
 * check the lease after suspending and before starting further I/O. The target writer must issue one
 * synchronous create-only PUT (no implicit retries, multipart, or direct upload capability). The backing
 * stores must prevent mutation of verified objects; this helper cannot establish those guarantees itself.
 * Use a dedicated target catalog tenant and run its ordinary payload cleanup against only the target store.
 */
class ExternalPayloadMigration(
    private val source: PayloadCatalog,
    private val sourceResource: String,
    private val targetDb: DbContext,
    private val targetResource: String,
    private val targetTenant: String,
    private val readSource: suspend (key: String, maxBytes: Int, lease: PayloadReadLease) -> ByteArray,
    private val putTargetOnce: suspend (key: String, bytes: ByteArray) -> Unit,
    private val readTarget: suspend (key: String, maxBytes: Int) -> ByteArray,
    private val sha256: suspend (ByteArray) -> String,
) {
    private val target = PayloadCatalog(targetDb, targetTenant)
    private val batches = MigrationBatches(targetDb, targetResource)

    init { require(sourceResource.length in 1..128 && targetTenant.length in 1..128) }

    class Prepared internal constructor(
        internal val scope: ExternalPayloadMigration,
        internal val source: MigrationPayloadSource,
        val binding: MigrationPayloadBinding,
    )

    /** Stage outside any transaction. Failure leaves no target reference; never reissue a PUT to the attempt key. */
    suspend fun prepare(payload: MigrationPayloadSource, readerToken: String): Prepared {
        validate(payload)
        require(uuid.matches(readerToken))
        target.outsideTransaction()
        val size = payload.sizeBytes.toInt()
        val upload = target.begin(60_000, 60_000, managed = true)
        val bytes = try {
            if (upload.key == payload.objectKey) throw MigrationPayloadCopyRejected("Target key is not independent")
            source.readMigrationLeased(payload, readerToken) { key, digest, lease ->
                if (digest != payload.digest) throw MigrationPayloadCopyRejected("Source catalog digest mismatch")
                lease.checkLive()
                readSource(key, size, lease).also {
                    lease.checkLive()
                    if (it.size != size || sha256(it) != digest)
                        throw MigrationPayloadCopyRejected("Source byte verification failed")
                }
            } ?: throw MigrationPayloadCopyRejected("Source read lease unavailable")
        } catch (cancelled: CancellationException) {
            // The process may already be stopping. The bounded reservation is still reclaimable.
            throw cancelled
        } catch (failure: Exception) {
            try {
                target.discardUnclaimed(upload)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cleanupFailure: Exception) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }

        if (!target.uploadOnce(upload) { key -> putTargetOnce(key, bytes) })
            throw MigrationPayloadCopyRejected("Target upload unavailable")
        val stored = readTarget(upload.key, size)
        if (stored.size != size || sha256(stored) != payload.digest)
            throw MigrationPayloadCopyRejected("Target byte verification failed")
        if (!target.stage(upload, payload.digest)) throw MigrationPayloadCopyRejected("Target staging unavailable")
        return Prepared(this, payload, MigrationPayloadBinding(payload.slot, targetTenant, upload.key, payload.digest, payload.sizeBytes))
    }

    /**
     * The caller's request digest covers other logical work. The persisted digest also covers the source,
     * slot, byte metadata and mappings, not the attempt key. Retry at the same target with the original
     * logical batch and either the same preparation or a fresh one. [apply] runs only for the winning commit
     * and must use local DB operations only; the returned receipt is authoritative even with another key.
     * On an unknown commit outcome, call [recover] before staging a fresh attempt.
     */
    suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, prepared: Prepared,
        records: List<MigrationSourceRecord> = emptyList(),
        apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit,
    ): MigrationBatchReceipt {
        require(prepared.scope === this)
        target.outsideTransaction()
        val snapshot = records.toList()
        return commitPrepared(authority, resolvedBatch(batch, prepared.source, snapshot), prepared, snapshot, apply)
    }

    private suspend fun commitPrepared(authority: MigrationAuthority, batch: MigrationBatch, prepared: Prepared,
        records: List<MigrationSourceRecord>,
        apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit,
    ): MigrationBatchReceipt {
        val payload = prepared.source
        val owner = payload.targetOwner?.let { targetOwner ->
            val external = payload.external?.let {
                FrozenExternalPayload(payload.objectKey, payload.owner, payload.digest, it.profile,
                    it.retainUntilEpochMillis, it.multipartStore)
            }
            PendingMigrationOwner(targetOwner, sourceResource, source.tenant, external)
        }
        return batches.commitPayloadCopy(authority, batch, prepared.binding, records,
            payload.external?.retainUntilEpochMillis, owner) { mappings -> apply(prepared.binding, mappings) }
    }

    /** Check the original target before copying. A committed replay never reads either object store.
     * Concurrent misses can still stage separate attempts; only the winning batch binds its object.
     */
    suspend fun copyOrRecover(authority: MigrationAuthority, batch: MigrationBatch, payload: MigrationPayloadSource,
        readerToken: String, records: List<MigrationSourceRecord> = emptyList(),
        apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit,
    ): MigrationBatchReceipt {
        val snapshot = records.toList()
        target.outsideTransaction()
        require(uuid.matches(readerToken))
        validateLookup(authority, batch)
        val resolved = resolvedBatch(batch, payload, snapshot)
        return recoverResolved(authority, resolved, payload, requireCurrentCursor = true)
            ?: commitPrepared(authority, resolved, prepare(payload, readerToken), snapshot, apply)
    }

    /**
     * Recover a committed receipt by its original logical input before preparing another attempt.
     * Reads only the target database; neither store nor the source catalog is consulted. A successful
     * lookup proves the binding was committed, not that the object is still readable. A null result
     * means no receipt was visible in this snapshot; an in-flight commit may still win. The current
     * controller can recover while frozen (with a live lease) or after target activation.
     */
    suspend fun recover(authority: MigrationAuthority, batch: MigrationBatch, payload: MigrationPayloadSource,
        records: List<MigrationSourceRecord> = emptyList()): MigrationBatchReceipt? {
        target.outsideTransaction()
        validateLookup(authority, batch)
        return recoverResolved(authority, resolvedBatch(batch, payload, records.toList()), payload, requireCurrentCursor = false)
    }

    private fun validateLookup(authority: MigrationAuthority, batch: MigrationBatch) {
        require(authority.migration.length in 1..128 && hash(authority.planDigest) &&
            authority.controllerToken.length in 1..128 && batch.id.length in 1..128 &&
            batch.cursor >= 0 && batch.nextCursor > batch.cursor && batch.expectedVersion in 0..<Long.MAX_VALUE)
    }

    private suspend fun recoverResolved(authority: MigrationAuthority, batch: MigrationBatch, payload: MigrationPayloadSource,
        requireCurrentCursor: Boolean): MigrationBatchReceipt? {
        // One snapshot observes the control row, committed receipt and immutable binding together.
        val rows = targetDb.fetchAll("""
            SELECT audit.*,c.phase,c.cursor_pos,c.manifest_version AS current_version,
                CASE WHEN c.phase='FROZEN' AND c.verified_version=c.manifest_version THEN c.verified_digest
                    WHEN c.phase='ACTIVATED' AND c.verified_digest=a.manifest_digest AND c.verified_version=a.manifest_version
                    AND c.manifest_version=a.manifest_version THEN a.manifest_digest END AS owner_manifest_digest,
                b.request_digest,b.cursor_before,b.cursor_after,b.manifest_version,b.receipt_id::text AS receipt,
                p.slot,p.tenant,p.object_key::text AS object_key,p.digest,p.size_bytes,
                to_jsonb(p)->>'target_owner' AS target_owner,
                to_jsonb(p)->>'owner_source_resource' AS owner_resource,
                to_jsonb(p)->>'owner_source_tenant' AS owner_tenant,
                to_jsonb(p)->>'source_object_key' AS source_key,
                to_jsonb(p)->>'source_owner' AS source_owner,
                to_jsonb(p)->>'source_profile' AS source_profile,
                to_jsonb(p)->>'source_retain_until_ms' AS source_retention,
                to_jsonb(p)->>'source_multipart_store' AS source_store
            FROM nd_migration_control c
            LEFT JOIN nd_migration_cutover cut USING (resource_id,migration_id)
            LEFT JOIN nd_migration_activation a USING (resource_id,migration_id)
            LEFT JOIN nd_migration_batch b ON b.resource_id=c.resource_id AND b.migration_id=c.migration_id AND b.batch_id=:batch
            LEFT JOIN nd_migration_batch_payload p ON (p.resource_id,p.migration_id,p.batch_id)=(b.resource_id,b.migration_id,b.batch_id)
            $verifiedOwnerRows
            WHERE c.resource_id=:resource AND c.migration_id=:migration
                AND c.plan_digest=:plan AND c.controller_token=:controller
                AND (c.phase='ACTIVATED' OR (c.phase='FROZEN' AND c.controller_until>statement_timestamp()))
                AND cut.source_resource IS DISTINCT FROM c.resource_id
                AND to_jsonb(cut)->>'frozen_version_profile_digest' IS NULL
                AND $migrationRestoreOpen
            ORDER BY audit.audit_batch COLLATE "C",audit.audit_slot COLLATE "C" LIMIT 101
        """.trimIndent(), mapOf("resource" to targetResource, "migration" to authority.migration,
            "plan" to authority.planDigest, "controller" to authority.controllerToken, "batch" to batch.id))
        val row = targetDb.checkedOwnerBinding(rows, targetTenant)
        val receipt = row.stringOrNull("receipt")
        if (receipt == null) {
            if (requireCurrentCursor && (row.string("phase") != "FROZEN" || row.long("cursor_pos") != batch.cursor ||
                    row.long("current_version") != batch.expectedVersion)) throw MigrationBatchConflict()
            return null
        }
        // V051/V053 persist the original owner scope independently of the request digest.
        // Validate that audit record, not the current live reference (which can be detached).
        val owned = payload.targetOwner != null
        val external = payload.external.takeIf { owned }
        if (row.string("request_digest") != batch.requestDigest || row.long("cursor_before") != batch.cursor ||
            row.long("cursor_after") != batch.nextCursor || row.long("manifest_version") != batch.expectedVersion + 1 ||
            row.long("current_version") < row.long("manifest_version") || row.long("cursor_pos") < batch.nextCursor ||
            row.stringOrNull("slot") != payload.slot || row.stringOrNull("tenant") != targetTenant ||
            row.stringOrNull("digest") != payload.digest || row.long("size_bytes") != payload.sizeBytes ||
            row.stringOrNull("target_owner") != payload.targetOwner ||
            row.stringOrNull("owner_resource") != sourceResource.takeIf { owned } ||
            row.stringOrNull("owner_tenant") != source.tenant.takeIf { owned } ||
            row.stringOrNull("source_key") != payload.objectKey.takeIf { external != null } ||
            row.stringOrNull("source_owner") != payload.owner.takeIf { external != null } ||
            row.stringOrNull("source_profile") != external?.profile?.name ||
            row.stringOrNull("source_retention") != external?.retainUntilEpochMillis?.toString() ||
            row.stringOrNull("source_store") != external?.multipartStore)
            throw MigrationBatchConflict()
        return MigrationBatchReceipt(batch.id, receipt, row.long("cursor_after"), row.long("manifest_version"),
            listOf(MigrationPayloadBinding(payload.slot, targetTenant, row.string("object_key"), payload.digest, payload.sizeBytes)))
    }

    private suspend fun resolvedBatch(batch: MigrationBatch, source: MigrationPayloadSource,
        records: List<MigrationSourceRecord>): MigrationBatch =
        batch.copy(requestDigest = logicalDigest(batch, source, records))

    private suspend fun logicalDigest(batch: MigrationBatch, source: MigrationPayloadSource,
        records: List<MigrationSourceRecord>): String {
        validate(source)
        require(hash(batch.requestDigest) && records.size <= 1000)
        return sha256(buildString {
            fun field(value: String) { append(value.length).append(':').append(value) }
            field(if (source.targetOwner == null) "neton-external-payload-batch-v1" else "neton-owned-payload-batch-v1")
            field(batch.requestDigest)
            field(targetTenant)
            field(sourceResource)
            field(this@ExternalPayloadMigration.source.tenant)
            field(source.slot)
            field(source.objectKey)
            field(source.owner)
            field(source.digest)
            field(source.sizeBytes.toString())
            source.external?.let {
                field("neton-owner-bound-external-source-v1")
                field(it.profile.name)
                field(it.retainUntilEpochMillis.toString())
                field(it.multipartStore.orEmpty())
            }
            source.targetOwner?.let {
                field("neton-pending-target-owner-v1")
                field(it)
            }
            for (record in records) {
                val id = record.identity
                for (value in listOf(id.resource, id.table, id.key, id.consumer, record.externalIdempotencyKey)) {
                    require(value.length in 1..256)
                    field(value)
                }
                require(hash(record.digest))
                field(record.digest)
            }
        }.encodeToByteArray())
    }

    private fun validate(payload: MigrationPayloadSource) {
        require(payload.slot.length in 1..128 && payload.owner.length in 1..256 &&
            uuid.matches(payload.objectKey) && hash(payload.digest) && payload.sizeBytes in 0..1_048_576L)
        payload.targetOwner?.let { requireMigrationPayloadOwner(it) }
        payload.external?.let {
            require(it.retainUntilEpochMillis in 1..253_402_300_799_999L)
            when (it.profile) {
                MigrationExternalProfile.OWNER_DIRECT -> require(it.multipartStore == null)
                MigrationExternalProfile.BROKER_MULTIPART -> require(it.multipartStore != null &&
                    it.multipartStore.length in 1..128 && '\u0000' !in it.multipartStore)
                MigrationExternalProfile.MANAGED_IMMUTABLE -> error("Mixed immutable inventory requires a sealed source proof")
            }
        }
    }

    private fun hash(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}

// Read the signed inventory in the same statement snapshot as the requested key, even on a miss.
// Frozen versions have a different manifest. Older generic schemas have no owner columns.
internal const val verifiedOwnerRows = """
    LEFT JOIN LATERAL (
        SELECT y.batch_id AS audit_batch,x.slot AS audit_slot,x.tenant AS audit_tenant,
            x.object_key::text AS audit_key,x.digest AS audit_digest,x.size_bytes AS audit_size,
            y.receipt_id::text AS audit_receipt,y.manifest_version AS audit_version,y.request_digest AS audit_input,
            extract(epoch FROM z.retain_until)::text AS audit_retention,
            to_jsonb(x)->>'target_owner' AS audit_owner,to_jsonb(x)->>'owner_source_tenant' AS audit_origin,
            cut.source_resource AS audit_resource,to_jsonb(x)->>'owner_source_resource' AS audit_source,
            to_jsonb(x)->>'source_object_key' AS audit_external,to_jsonb(x)->>'source_owner' AS audit_source_owner,
            to_jsonb(x)->>'source_profile' AS audit_profile,to_jsonb(x)->>'source_retain_until_ms' AS audit_until,
            to_jsonb(x)->>'source_multipart_store' AS audit_store,y.cursor_before AS audit_before,y.cursor_after AS audit_after,
            (c.phase='ACTIVATED' OR (
                z.state='STAGED' AND z.upload_phase='SETTLED' AND NOT z.cleanup_final AND z.digest=x.digest
                AND to_jsonb(z)->>'integrity_problem' IS NULL AND to_jsonb(z)->>'migration_owner_pending'='true'
                AND to_jsonb(z)->>'migration_bound_owner'=to_jsonb(x)->>'target_owner'
                AND EXISTS (SELECT FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(z.tenant,z.object_key)
                    AND r.owner='neton-migration:'||y.receipt_id::text)
                AND NOT EXISTS (SELECT FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(z.tenant,z.object_key)
                    AND r.owner<>'neton-migration:'||y.receipt_id::text)
            )) IS TRUE AS audit_protected
        FROM nd_migration_batch_payload x JOIN nd_migration_batch y USING (resource_id,migration_id,batch_id)
        JOIN nd_payload z USING (tenant,object_key)
        WHERE (x.resource_id,x.migration_id)=(c.resource_id,c.migration_id)
          AND (c.phase='ACTIVATED' OR (c.phase='FROZEN' AND c.verified_version IS NOT NULL))
          AND to_jsonb(cut)->>'activation_group' IS NOT NULL
          AND to_jsonb(cut)->>'frozen_version_profile_digest' IS NULL
          AND (to_jsonb(x)->>'target_owner' IS NOT NULL OR to_jsonb(z)->>'migration_bound_owner' IS NOT NULL)
        ORDER BY y.batch_id COLLATE "C",x.slot COLLATE "C" LIMIT 101
    ) audit ON TRUE
"""

internal suspend fun DbContext.checkedOwnerBinding(rows: List<Row>, tenant: String): Row {
    val first = rows.firstOrNull() ?: throw MigrationBatchConflict()
    if (first.stringOrNull("audit_batch") == null) return rows.singleOrNull() ?: throw MigrationBatchConflict()
    val expected = first.stringOrNull("owner_manifest_digest") ?: throw MigrationBatchConflict()
    if (rows.size > 100 || rows.any { !it.boolean("audit_protected") || it.stringOrNull("audit_owner") == null })
        throw MigrationBatchConflict()
    val resource = first.string("audit_resource")
    val origin = first.string("audit_origin")
    val closed = first.stringOrNull("audit_external") != null
    val owners = rows.map { row ->
        if (row.string("audit_tenant") != tenant || row.string("audit_source") != resource ||
            row.string("audit_origin") != origin || (row.stringOrNull("audit_external") != null) != closed)
            throw MigrationBatchConflict()
        val binding = MigrationPayloadBinding(row.string("audit_slot"), tenant, row.string("audit_key"),
            row.string("audit_digest"), row.long("audit_size"))
        PendingOwner(MigrationOwnedPayload(binding, row.string("audit_owner")), row.string("audit_batch"),
            row.string("audit_receipt"), row.long("audit_version"), row.string("audit_input"), row.string("audit_retention"))
    }
    val digest = if (closed) {
        val entries = rows.zip(owners) { row, pending ->
            val source = FrozenExternalPayload(row.string("audit_external"), row.string("audit_source_owner"),
                pending.payload.binding.digest, MigrationExternalProfile.valueOf(row.string("audit_profile")),
                row.string("audit_until").toLong(), row.stringOrNull("audit_store"))
            ClosedExternalOwner(pending, source, row.long("audit_before"), row.long("audit_after"))
        }
        closedExternalDigest(ClosedExternalOwners(resource, origin, entries))
    } else ownerManifestDigest(owners)
    if (digest != expected) throw MigrationBatchConflict()
    return first
}

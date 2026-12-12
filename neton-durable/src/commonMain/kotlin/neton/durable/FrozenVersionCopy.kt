package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.storage.StorageObjectVersion
import neton.storage.VersionedStorageOperator

/** Copy identity selected by the original plan. The byte count is checked independently of the inventory. */
@Serializable
internal data class FrozenVersionCopyInput(
    val inventoryDigest: String,
    val sourceKey: String,
    val slot: String,
    val sizeBytes: Long,
    val targetOwner: String,
)

internal data class FrozenVersionCopyBinding(
    val input: FrozenVersionCopyInput,
    val source: FrozenVersionEntry,
    val target: MigrationPayloadBinding,
)

/**
 * Implement on the existing target batch authority, not a second checkpoint store. No remote I/O.
 * The generic V053 binding is not sufficient: it has no inventory digest or original provider version.
 */
internal interface FrozenVersionCopyBatches {
    /**
     * Match the pinned target plan/profile and the full original logical identity. Return a committed
     * receipt first (without requiring an open copy phase); a miss is legal only for the live target
     * controller at the expected FROZEN checkpoint, before activation-group pinning. A mismatch throws.
     */
    suspend fun recoverOrAdmit(authority: MigrationAuthority, scope: FrozenVersionScope,
        batch: MigrationBatch, input: FrozenVersionCopyInput): MigrationBatchReceipt?

    /**
     * Revalidate controller, phase, checkpoint and staged target under the ordinary batch gate. Commit
     * the frozen binding, pending target owner, mappings and receipt in the same transaction; equivalent
     * replay returns the original binding, never the supplied attempt. [apply] may only use local SQL.
     */
    suspend fun commit(authority: MigrationAuthority, scope: FrozenVersionScope, batch: MigrationBatch,
        binding: FrozenVersionCopyBinding, records: List<MigrationSourceRecord>,
        apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt
}

/**
 * Frozen maintenance copy through a deployment-pinned source proof and store map. No ordinary source
 * reader lease is reopened. The target must be a distinct, create-only namespace whose verified keys
 * cannot be overwritten. [readTarget] must enforce its byte limit while reading; [putTargetOnce]
 * must not retry an ambiguous write. The normal managed catalog owns target attempt cleanup. The
 * target database must have the V062 digest function; proof trust comes from [readTrustedProof].
 */
internal class FrozenVersionCopy(
    private val targetDb: DbContext,
    private val scope: FrozenVersionScope,
    private val batches: FrozenVersionCopyBatches,
    sourceStores: Map<String, VersionedStorageOperator>,
    private val readTrustedProof: suspend (FrozenVersionScope) -> FrozenVersionProof?,
    private val putTargetOnce: suspend (key: String, bytes: ByteArray) -> Unit,
    private val readTarget: suspend (key: String, maxBytes: Int) -> ByteArray,
    private val sha256: (ByteArray) -> String,
    private val readManagedSource: (suspend (key: String, maxBytes: Int) -> ByteArray)?,
) {
    private val sourceStores = sourceStores.toMap()
    private val target = PayloadCatalog(targetDb, scope.targetTenant)

    suspend fun copyOrRecover(authority: MigrationAuthority, batch: MigrationBatch, input: FrozenVersionCopyInput,
        records: List<MigrationSourceRecord> = emptyList(),
        apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt {
        target.outsideTransaction()
        require(authority.migration == scope.plan.migration && authority.planDigest == scope.plan.planDigest &&
            authority.controllerToken.length in 1..128 && '\u0000' !in authority.controllerToken)
        require(batch.id.length in 1..128 && '\u0000' !in batch.id && inboxHash(batch.requestDigest) &&
            batch.expectedVersion in 0..<Long.MAX_VALUE && batch.cursor >= 0 && batch.nextCursor > batch.cursor)
        require(inboxHash(input.inventoryDigest) && outboxUuid.matches(input.sourceKey) && input.slot.length in 1..128 &&
            '\u0000' !in input.slot && input.sizeBytes in 0..MAX_BYTES.toLong())
        requireMigrationPayloadOwner(input.targetOwner)
        require(records.size <= 1000)
        val snapshot = records.toList()
        require(snapshot.distinctBy { it.identity }.size == snapshot.size)
        val logicalBatch = batch.copy(requestDigest = inputDigest(batch, input, snapshot))
        suspend fun recoverOrAdmit() = batches.recoverOrAdmit(authority, scope, logicalBatch, input)
        recoverOrAdmit()?.let { return it }

        val proof = withTimeoutOrNull(IO_TIMEOUT_MS) { readTrustedProof(scope) } ?: throw MigrationBatchConflict()
        val document = proof.inventory.document
        if (document.entries.size !in 1..100) throw MigrationBatchConflict()
        val proposal = proof.inventory.copy(document = document.copy(entries = document.entries.toList()))
        if (proposal.document.scope != scope || proposal.inventoryDigest != input.inventoryDigest ||
            proof.isolationEvidenceId.length !in 1..128 || proof.isolationEvidenceId.any { it !in '!'..'~' } ||
            !proposal.matchesDigest(targetDb)) throw MigrationBatchConflict()
        val entries = proposal.document.entries
        if (entries.zipWithNext().any { (first, second) -> first.objectKey >= second.objectKey }) throw MigrationBatchConflict()
        val entry = entries.singleOrNull { it.objectKey == input.sourceKey } ?: throw MigrationBatchConflict()
        if (!inboxHash(entry.digest) || entry.retainUntilEpochMillis !in 1..253_402_300_799_999L ||
            (entry.profile == MigrationExternalProfile.OWNER_DIRECT && entry.store != scope.directStore))
            throw MigrationBatchConflict()
        val size = input.sizeBytes.toInt()

        recoverOrAdmit()?.let { return it }
        val bytes = withTimeoutOrNull(IO_TIMEOUT_MS) {
            if (entry.kind == FrozenVersionSourceKind.MANAGED_IMMUTABLE_KEY) {
                val reader = readManagedSource ?: throw MigrationBatchConflict()
                reader(entry.objectKey, size)
            } else {
                val source = sourceStores[entry.store] ?: throw MigrationBatchConflict()
                val version = StorageObjectVersion(entry.providerVersion ?: throw MigrationBatchConflict())
                source.readVersion(entry.objectKey, version, size)
            }
        } ?: throw MigrationPayloadCopyRejected("Frozen source read timed out")
        if (!verified(bytes, size, entry.digest)) throw MigrationPayloadCopyRejected("Frozen source bytes did not verify")

        recoverOrAdmit()?.let { return it }
        val upload = target.begin(60_000, 60_000, managed = true)
        val prior = try {
            if (upload.key == entry.objectKey) throw MigrationPayloadCopyRejected("Target key is not independent")
            recoverOrAdmit()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            discardUnclaimed(upload, failure)
            throw failure
        }
        if (prior != null) {
            discardUnclaimed(upload)
            return prior
        }
        if (!target.uploadOnce(upload) { key ->
                withTimeoutOrNull(IO_TIMEOUT_MS) { putTargetOnce(key, bytes) }
                    ?: throw MigrationPayloadCopyRejected("Frozen copy target PUT has an unknown outcome")
            }) throw MigrationPayloadCopyRejected("Frozen copy target upload unavailable")

        recoverOrAdmit()?.let { return it }
        val stored = withTimeoutOrNull(IO_TIMEOUT_MS) { readTarget(upload.key, size) }
            ?: throw MigrationPayloadCopyRejected("Frozen copy target verification timed out")
        if (!verified(stored, size, entry.digest)) throw MigrationPayloadCopyRejected("Frozen copy target bytes did not verify")
        if (!target.stage(upload, entry.digest)) throw MigrationPayloadCopyRejected("Frozen copy target staging unavailable")

        val binding = MigrationPayloadBinding(input.slot, scope.targetTenant, upload.key, entry.digest, input.sizeBytes)
        return batches.commit(authority, scope, logicalBatch, FrozenVersionCopyBinding(input, entry, binding), snapshot, apply)
    }

    private fun verified(bytes: ByteArray, size: Int, digest: String): Boolean = bytes.size == size && sha256(bytes) == digest

    private suspend fun discardUnclaimed(upload: PayloadUpload, failure: Exception? = null) {
        try {
            target.discardUnclaimed(upload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cleanupFailure: Exception) {
            // Only an unused reservation is eligible for this cleanup; ordinary expiry still covers it.
            failure?.addSuppressed(cleanupFailure)
        }
    }

    private fun inputDigest(batch: MigrationBatch, input: FrozenVersionCopyInput, records: List<MigrationSourceRecord>): String =
        sha256(buildString {
            fun field(value: String) { append(value.length).append(':').append(value) }
            field("neton-frozen-version-copy-v1")
            field(Json.encodeToString(scope))
            field(Json.encodeToString(input))
            field(batch.id)
            field(batch.requestDigest)
            field(batch.expectedVersion.toString())
            field(batch.cursor.toString())
            field(batch.nextCursor.toString())
            for (record in records) {
                val id = record.identity
                for (value in listOf(id.resource, id.table, id.key, id.consumer, record.externalIdempotencyKey)) {
                    require(value.length in 1..256 && '\u0000' !in value)
                    field(value)
                }
                require(inboxHash(record.digest))
                field(record.digest)
            }
        }.encodeToByteArray()).also { check(inboxHash(it)) }

    private companion object {
        const val MAX_BYTES = 1024 * 1024
        const val IO_TIMEOUT_MS = 8_000L
    }
}

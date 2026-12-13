package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import neton.database.api.DbContext
import neton.storage.StorageException
import neton.storage.StorageObjectVersion
import neton.storage.StorageVersionAbsence
import neton.storage.s3.S3CompletedPart
import neton.storage.s3.S3MultipartStorage
import neton.storage.s3.S3MultipartUploadAbsence
import neton.storage.s3.S3MultipartUploadLookup
import neton.storage.s3.S3MultipartVersionLookup
import neton.storage.s3.S3VersionedMultipartStorage
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal enum class MultipartOperation { PART, COMPLETING, ABORTING }
internal data class MultipartAdmission(val id: String, val partAttempt: String?)
internal data class ExpiredMultipartAbort(val owner: String, val upload: PayloadUpload, val id: String)
internal data class MultipartReservation(val upload: PayloadUpload, val nonce: String?)
internal data class MultipartRecovery(val owner: String, val upload: PayloadUpload, val step: String)

/**
 * Brokered external uploads for a dedicated catalog tenant backed by a private MinIO
 * bucket. The caller supplies the authenticated owner, never an owner asserted by an upload client.
 * The broker does not issue presigned URLs or expose MinIO's upload ID. Use the same immutable storage
 * namespace for all workers; no other writer may access this namespace. Stop older catalog workers
 * for the tenant before enabling this profile.
 *
 * Each mutation is admitted in PostgreSQL before I/O and publishes its settled result only after the
 * storage response. An in-flight or unknown mutation blocks all subsequent mutations and collection
 * across workers/restarts. Only a successful completion or abort of the recorded ID after drain is
 * closure proof. A versioned broker can also prove completion using its original provider nonce.
 */
class ExternalMultipartPayloads internal constructor(
    private val catalog: PayloadCatalog,
    private val storage: S3MultipartStorage,
    private val versionedStorage: S3VersionedMultipartStorage? = null,
    private val collection: PayloadVersionCollection? = null,
    private val lifecycleQuiescence: PayloadMultipartQuiescenceVerifier? = null,
    private val partQuiescence: PayloadMultipartPartQuiescenceVerifier? = null,
) {
    private val namespace = storage.multipartNamespace.also { require(it.length in 1..1024) }
    private val references = catalog.multipartReferenceBridge()

    suspend fun begin(owner: String, uploadMillis: Long, retainMillis: Long): PayloadUpload {
        require(owner.isPayloadOwner() && owner.length <= 512)
        val (upload, nonce) = catalog.reserveMultipart(owner, namespace, uploadMillis, retainMillis,
            versionedStorage != null, lifecycleQuiescence != null, partQuiescence != null)
        currentCoroutineContext().ensureActive()
        val id = if (versionedStorage == null) storage.createMultipart(upload.key)
            else versionedStorage.createMultipartVersioned(upload.key, checkNotNull(nonce))
        if (lifecycleQuiescence != null) currentCoroutineContext().ensureActive()
        catalog.recordMultipartCreated(scope(owner, upload), id, versionedStorage != null)
        return upload
    }

    suspend fun putPart(owner: String, upload: PayloadUpload, number: Int, bytes: ByteArray): S3CompletedPart? {
        require(number in 1..4 && bytes.size in 1..8 * 1024 * 1024)
        val params = scope(owner, upload)
        val operation = MultipartOperation.PART
        val attempt = catalog.admitMultipart(params, operation, versioned = versionedStorage != null,
            trackedPartNumber = number.takeIf { partQuiescence != null }) ?: return null
        currentCoroutineContext().ensureActive()
        val receipt = storage.putMultipartPart(upload.key, attempt.id, number, bytes)
        if (attempt.partAttempt != null) currentCoroutineContext().ensureActive()
        check(receipt.number == number) { "Multipart storage returned a receipt for a different part" }
        val recorded = catalog.recordMultipartReceipt(params, attempt.id, operation, receipt, bytes.size,
            versionedStorage != null, attempt.partAttempt)
        return receipt.takeIf { recorded }
    }

    /** Finalize storage only. Staging checks the SHA-256 separately, before owner binding. */
    suspend fun complete(owner: String, upload: PayloadUpload, parts: List<S3CompletedPart>): Boolean {
        val manifest = parts.toList()
        require(manifest.size in 1..4 && manifest.zipWithNext().all { (left, right) -> left.number < right.number })
        val params = scope(owner, upload)
        val operation = MultipartOperation.COMPLETING
        val id = catalog.admitMultipart(params, operation, manifest, versionedStorage != null)?.id ?: return false
        currentCoroutineContext().ensureActive()
        if (versionedStorage != null) {
            val receipt = versionedStorage.completeMultipartVersioned(upload.key, id, manifest)
            return catalog.recordMultipartVersion(params, id, receipt.id)
        }
        storage.completeMultipart(upload.key, id, manifest)
        catalog.recordMultipartReceipt(params, id, operation)
        return true
    }

    /** Recover only a positively identified original version; never repeat Complete or choose latest. */
    suspend fun recoverCompletion(owner: String, upload: PayloadUpload): Boolean {
        val exact = checkNotNull(versionedStorage) { "Completion lookup requires a versioned broker" }
        return catalog.recoverMultipartVersion(scope(owner, upload)) { nonce ->
            (exact.findMultipartVersion(upload.key, nonce) as? S3MultipartVersionLookup.Unique)?.version?.id
        }
    }

    /** Bounded restart recovery. A missing or ambiguous version is not closure evidence. */
    suspend fun reconcileCompletions(limit: Int, retryMillis: Long): Int {
        catalog.outsideTransaction()
        checkNotNull(versionedStorage)
        require(limit in 1..100 && retryMillis in 100..60_000)
        var settled = 0
        repeat(limit) {
            val candidate = catalog.claimMultipartVersionLookup(namespace, retryMillis) ?: return settled
            if (recoverCompletion(candidate.owner, candidate.upload)) settled++
        }
        return settled
    }

    /** Recover the original attempt only after independent executor quiescence. Never initiate or abort again here. */
    suspend fun recoverLifecycle(owner: String, upload: PayloadUpload, mutation: PayloadMultipartMutation): Boolean {
        val exact = checkNotNull(versionedStorage)
        return catalog.recoverMultipartLifecycle(scope(owner, upload), mutation, checkNotNull(lifecycleQuiescence)) { attempt ->
            when (mutation) {
                PayloadMultipartMutation.INITIATE -> when (val found = exact.findMultipartUpload(upload.key)) {
                    is S3MultipartUploadLookup.Unique -> MultipartMutationObservation.Open(found.uploadId)
                    S3MultipartUploadLookup.NoMatch -> MultipartMutationObservation.Absent
                    else -> null
                }
                PayloadMultipartMutation.ABORT -> if (exact.probeMultipartUploadAbsence(upload.key, checkNotNull(attempt.uploadId)) ==
                    S3MultipartUploadAbsence.CONFIRMED_ABSENT) MultipartMutationObservation.Absent else null
            }
        }
    }

    /** Bound recovery for original initiation/abort obligations; unproved operations remain pending. */
    suspend fun reconcileLifecycle(limit: Int, retryMillis: Long): Int {
        catalog.outsideTransaction()
        checkNotNull(lifecycleQuiescence)
        require(limit in 1..100 && retryMillis in 100..60_000)
        var settled = 0
        repeat(limit) {
            currentCoroutineContext().ensureActive()
            val candidate = catalog.claimMultipartLifecycleLookup(namespace, retryMillis) ?: return settled
            val mutation = if (candidate.step == "CREATING") PayloadMultipartMutation.INITIATE else PayloadMultipartMutation.ABORT
            if (recoverLifecycle(candidate.owner, candidate.upload, mutation)) settled++
        }
        return settled
    }

    /** Abort can proceed after expiry, but only when no earlier mutation is unresolved. */
    suspend fun abort(owner: String, upload: PayloadUpload): Boolean {
        val params = scope(owner, upload)
        val id = catalog.admitMultipart(params, MultipartOperation.ABORTING, versioned = versionedStorage != null)?.id ?: return false
        abortClaimed(upload.key, params, id)
        return true
    }

    /** Recover an expired unresolved PART by closing the entire session, never by inventing a part receipt. */
    suspend fun abortExpiredPart(owner: String, upload: PayloadUpload): Boolean {
        val params = scope(owner, upload)
        val id = catalog.beginExpiredMultipartPartAbort(params, checkNotNull(partQuiescence)) ?: return false
        abortClaimed(upload.key, params, id)
        return true
    }

    suspend fun reconcileExpiredParts(limit: Int, retryMillis: Long): Int {
        catalog.outsideTransaction()
        checkNotNull(partQuiescence)
        require(limit in 1..100 && retryMillis in 100..60_000)
        var closed = 0
        repeat(limit) {
            currentCoroutineContext().ensureActive()
            val candidate = catalog.claimExpiredMultipartPartLookup(namespace, retryMillis) ?: return closed
            if (abortExpiredPart(candidate.owner, candidate.upload)) closed++
        }
        return closed
    }

    /**
     * Trusted janitor: abort at most [limit] expired OPEN sessions in this tenant and namespace.
     * Expiry selects candidates; only a successful MinIO abort of the recorded ID closes a session.
     * An unresolved abort is not replayed. A failure stops this pass and leaves other rows claimable.
     */
    suspend fun abortExpiredBatch(limit: Int): Int {
        catalog.outsideTransaction()
        require(limit in 1..100)
        repeat(limit) { count ->
            currentCoroutineContext().ensureActive()
            val attempt = catalog.claimExpiredMultipartAbort(namespace, versionedStorage != null) ?: return count
            abortClaimed(attempt.upload.key, scope(attempt.owner, attempt.upload), attempt.id)
        }
        return limit
    }

    private suspend fun abortClaimed(key: String, params: Map<String, String>, id: String) {
        // A cancelled claimant leaves ABORTING for attested recovery, never a second Abort.
        currentCoroutineContext().ensureActive()
        storage.abortMultipart(key, id)
        if (lifecycleQuiescence != null) currentCoroutineContext().ensureActive()
        catalog.recordMultipartReceipt(params, id, MultipartOperation.ABORTING, versioned = versionedStorage != null)
    }

    /** The object is immutable after completion. Only an exact digest match allows staging. */
    suspend fun stage(owner: String, upload: PayloadUpload, sha256: String): Boolean {
        catalog.outsideTransaction()
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' })
        val params = scope(owner, upload)
        if (versionedStorage != null) return catalog.verifyAndStageMultipartVersion(params, sha256) {
            versionedStorage.multipartVersionSha256(upload.key, StorageObjectVersion(it)) == sha256
        }
        return catalog.verifyAndStageMultipart(params, sha256) { storage.multipartSha256(upload.key) == sha256 }
    }

    /** Only a live, verified reference for this owner exposes the version needed by [PayloadCatalog.readVersion]. */
    suspend fun verifiedVersion(owner: String, upload: PayloadUpload): StorageObjectVersion? {
        checkNotNull(versionedStorage)
        return catalog.verifiedMultipartVersion(scope(owner, upload))?.let(::StorageObjectVersion)
    }

    internal suspend fun <R> referenceTransaction(context: DbContext, block: suspend DbContext.() -> R): R =
        references.transaction(context, block)

    /** Enlist this broker with `db.transaction(broker)` and lock the authenticated owner before attaching. */
    suspend fun attach(owner: String, upload: PayloadUpload): Boolean {
        references.requireEnlisted()
        val params = scope(owner, upload)
        val binding = catalog.attachMultipart(params, versionedStorage != null) ?: return false
        references.onExit(upload.key, owner, binding) { expected ->
            catalog.verifyMultipartReference(params, versionedStorage != null, true, expected)
        }
        return true
    }

    /** As for [attach]; false leaves the reference and any required cleanup capacity unchanged. */
    suspend fun detach(owner: String, upload: PayloadUpload): Boolean {
        references.requireEnlisted()
        val params = scope(owner, upload)
        val binding = catalog.detachMultipart(params, versionedStorage != null) ?: return false
        references.onExit(upload.key, owner, binding) { expected ->
            catalog.verifyMultipartReference(params, versionedStorage != null, false, expected)
        }
        return true
    }

    /** Trusted janitor operations are scoped to this tenant and storage namespace, not exposed to clients. */
    suspend fun collect(objectKey: String): Boolean = collection?.collect(objectKey) ?: if (versionedStorage == null)
        catalog.collectScoped(objectKey, namespace, storage::deleteMultipartObject)
    else catalog.collectMultipartVersion(objectKey, namespace, ::deleteVersion)

    suspend fun cleanupBatch(limit: Int, retryMillis: Long): Int = collection?.cleanupBatch(limit, retryMillis) ?: if (versionedStorage == null)
        catalog.cleanupScoped(limit, retryMillis, namespace, storage::deleteMultipartObject)
    else catalog.cleanupMultipartVersions(limit, retryMillis, namespace, ::deleteVersion)

    /** V061; the replacement worker only verifies absence after positive executor quiescence. */
    suspend fun recoverCollection(objectKey: String): Boolean = checkNotNull(collection).recover(objectKey)

    private suspend fun deleteVersion(key: String, id: String) {
        val exact = checkNotNull(versionedStorage)
        val version = StorageObjectVersion(id)
        exact.deleteVersion(key, version)
        if (exact.probeVersionAbsence(key, version) != StorageVersionAbsence.CONFIRMED_ABSENT)
            throw StorageException("Multipart deletion did not prove exact version absence")
    }

    /**
     * V081, trusted janitor only. Consume independent operator attestations for abandoned read
     * probes in this namespace. Never grant this worker INSERT on nd_multipart_probe_drain.
     * A release neither settles the original mutation nor proves that a version is absent.
     */
    suspend fun releaseDrainedProbes(limit: Int): Int {
        checkNotNull(versionedStorage)
        return catalog.releaseDrainedMultipartProbes(namespace, limit)
    }

    /** Like [runCleanup], with an independent [releaseDrainedProbes] phase requiring V081. */
    suspend fun runCleanupWithProbeRecovery(limit: Int = 10, pollMillis: Long = 1_000, retryMillis: Long = 5_000,
        onWorkerFailure: () -> Unit = {}) {
        checkNotNull(versionedStorage)
        cleanupLoop(limit, pollMillis, retryMillis, true, onWorkerFailure)
    }

    /** Host-owned janitor. Cancel and join it before closing storage or the catalog's database.
     * Each pass is bounded, and failure of an abort does not stall unrelated object collection.
     * The observer must be non-blocking; it must not log upload contents or credentials.
     */
    suspend fun runCleanup(limit: Int = 10, pollMillis: Long = 1_000, retryMillis: Long = 5_000,
        onWorkerFailure: () -> Unit = {}) {
        cleanupLoop(limit, pollMillis, retryMillis, false, onWorkerFailure)
    }

    private suspend fun cleanupLoop(limit: Int, pollMillis: Long, retryMillis: Long, recoverProbes: Boolean,
        onWorkerFailure: () -> Unit) {
        catalog.outsideTransaction()
        require(limit in 1..100 && pollMillis in 10..60_000 && retryMillis in 100..60_000)
        // Back off only the failing phase. Keep claims and storage I/O sequential.
        val phases = buildList {
            if (recoverProbes) add(CleanupPhase { releaseDrainedProbes(limit) })
            if (versionedStorage != null) add(CleanupPhase { reconcileCompletions(limit, retryMillis) })
            if (lifecycleQuiescence != null) add(CleanupPhase { reconcileLifecycle(limit, retryMillis) })
            if (partQuiescence != null) add(CleanupPhase { reconcileExpiredParts(limit, retryMillis) })
            add(CleanupPhase { abortExpiredBatch(limit) })
            add(CleanupPhase { cleanupBatch(limit, retryMillis) })
            collection?.let { collector -> add(CleanupPhase { collector.reconcile(limit, retryMillis) }) }
        }
        while (true) {
            for (phase in phases) phase.runIfDue(pollMillis, onWorkerFailure)
            delay(pollMillis)
        }
    }

    private class CleanupPhase(private val work: suspend () -> Unit) {
        private var retryAt = TimeSource.Monotonic.markNow()
        private var pause = 0L

        suspend fun runIfDue(pollMillis: Long, onWorkerFailure: () -> Unit) {
            currentCoroutineContext().ensureActive()
            if (retryAt.hasNotPassedNow()) return
            try {
                work()
                pause = 0L
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                reportWorkerFailure(onWorkerFailure)
                pause = if (pause == 0L) pollMillis else (pause * 2).coerceAtMost(60_000L)
                retryAt = TimeSource.Monotonic.markNow() + pause.milliseconds
            }
        }
    }

    private fun scope(owner: String, upload: PayloadUpload): Map<String, String> {
        require(uuid.matches(upload.key) && uuid.matches(upload.token))
        return mapOf("tenant" to catalog.tenant, "owner" to owner, "store" to namespace,
            "key" to upload.key, "token" to upload.token)
    }

    private companion object {
        val uuid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}

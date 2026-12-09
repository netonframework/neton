package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import neton.database.api.DbContext
import neton.storage.s3.S3CompletedPart
import neton.storage.s3.S3MultipartStorage

internal enum class MultipartOperation { PART, COMPLETING, ABORTING }
internal data class ExpiredMultipartAbort(val owner: String, val upload: PayloadUpload, val id: String)

/**
 * Brokered external uploads for a dedicated catalog tenant backed by a private unversioned MinIO
 * bucket. The caller supplies the authenticated owner, never an owner asserted by an upload client.
 * The broker does not issue presigned URLs or expose MinIO's upload ID. Use the same immutable storage
 * namespace for all workers; no other writer may access this namespace. Stop older catalog workers
 * for the tenant before enabling this profile.
 *
 * Each mutation is admitted in PostgreSQL before I/O and publishes its settled result only after the
 * storage response. An in-flight or unknown mutation blocks all subsequent mutations and collection
 * across workers/restarts. Only a successful completion or abort of the recorded ID after drain is
 * closure proof. An unknown outcome requires out-of-band reconciliation, not expiry or a retry.
 */
class ExternalMultipartPayloads internal constructor(
    private val catalog: PayloadCatalog,
    private val storage: S3MultipartStorage,
) {
    private val namespace = storage.multipartNamespace.also { require(it.length in 1..1024) }
    private val references = catalog.multipartReferenceBridge()

    suspend fun begin(owner: String, uploadMillis: Long, retainMillis: Long): PayloadUpload {
        require(owner.isNotBlank() && owner.length <= 512)
        val upload = catalog.reserveMultipart(owner, namespace, uploadMillis, retainMillis)
        val id = storage.createMultipart(upload.key)
        catalog.recordMultipartCreated(scope(owner, upload), id)
        return upload
    }

    suspend fun putPart(owner: String, upload: PayloadUpload, number: Int, bytes: ByteArray): S3CompletedPart? {
        require(number in 1..4 && bytes.size in 1..8 * 1024 * 1024)
        val params = scope(owner, upload)
        val operation = MultipartOperation.PART
        val id = catalog.admitMultipart(params, operation) ?: return null
        val receipt = storage.putMultipartPart(upload.key, id, number, bytes)
        check(receipt.number == number) { "Multipart storage returned a receipt for a different part" }
        catalog.recordMultipartReceipt(params, id, operation, receipt, bytes.size)
        return receipt
    }

    /** Finalize storage only. Staging checks the SHA-256 separately, before owner binding. */
    suspend fun complete(owner: String, upload: PayloadUpload, parts: List<S3CompletedPart>): Boolean {
        val manifest = parts.toList()
        require(manifest.size in 1..4 && manifest.zipWithNext().all { (left, right) -> left.number < right.number })
        val params = scope(owner, upload)
        val operation = MultipartOperation.COMPLETING
        val id = catalog.admitMultipart(params, operation, manifest) ?: return false
        storage.completeMultipart(upload.key, id, manifest)
        catalog.recordMultipartReceipt(params, id, operation)
        return true
    }

    /** Abort can proceed after expiry, but only when no earlier mutation is unresolved. */
    suspend fun abort(owner: String, upload: PayloadUpload): Boolean {
        val params = scope(owner, upload)
        val id = catalog.admitMultipart(params, MultipartOperation.ABORTING) ?: return false
        abortClaimed(upload.key, params, id)
        return true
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
            val attempt = catalog.claimExpiredMultipartAbort(namespace) ?: return count
            abortClaimed(attempt.upload.key, scope(attempt.owner, attempt.upload), attempt.id)
        }
        return limit
    }

    private suspend fun abortClaimed(key: String, params: Map<String, String>, id: String) {
        storage.abortMultipart(key, id)
        catalog.recordMultipartReceipt(params, id, MultipartOperation.ABORTING)
    }

    /** The object is immutable after completion. Only an exact digest match allows staging. */
    suspend fun stage(owner: String, upload: PayloadUpload, sha256: String): Boolean {
        catalog.outsideTransaction()
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' })
        val params = scope(owner, upload)
        if (!catalog.canVerifyMultipart(params) || storage.multipartSha256(upload.key) != sha256) return false
        return catalog.stageMultipart(params, sha256)
    }

    internal suspend fun <R> referenceTransaction(context: DbContext, block: suspend DbContext.() -> R): R =
        references.transaction(context, block)

    /** Enlist this broker with `db.transaction(broker)` and lock the authenticated owner before attaching. */
    suspend fun attach(owner: String, upload: PayloadUpload): Boolean {
        references.requireEnlisted()
        return catalog.attachMultipart(scope(owner, upload))
    }

    /** As for [attach]; false leaves the reference and any required cleanup capacity unchanged. */
    suspend fun detach(owner: String, upload: PayloadUpload): Boolean {
        references.requireEnlisted()
        return catalog.detachMultipart(scope(owner, upload))
    }

    /** Trusted janitor operations are scoped to this tenant and storage namespace, not exposed to clients. */
    suspend fun collect(objectKey: String): Boolean = catalog.collectScoped(objectKey, namespace, storage::deleteMultipartObject)

    suspend fun cleanupBatch(limit: Int, retryMillis: Long): Int =
        catalog.cleanupScoped(limit, retryMillis, namespace, storage::deleteMultipartObject)

    /** Host-owned janitor. Cancel and join it before closing storage or the catalog's database.
     * Each pass is bounded, and failure of an abort does not stall unrelated object collection.
     * The observer must be non-blocking; it must not log upload contents or credentials.
     */
    suspend fun runCleanup(limit: Int = 10, pollMillis: Long = 1_000, retryMillis: Long = 5_000,
        onWorkerFailure: () -> Unit = {}) {
        catalog.outsideTransaction()
        require(limit in 1..100 && pollMillis in 10..60_000 && retryMillis in 100..60_000)
        var pause = pollMillis
        while (true) {
            val aborted = cleanupPhase(onWorkerFailure) { abortExpiredBatch(limit) }
            val deleted = cleanupPhase(onWorkerFailure) { cleanupBatch(limit, retryMillis) }
            if (aborted && deleted) pause = pollMillis
            delay(pause)
            if (!aborted || !deleted) pause = (pause * 2).coerceAtMost(60_000L)
        }
    }

    private suspend fun cleanupPhase(onWorkerFailure: () -> Unit, work: suspend () -> Unit): Boolean = try {
        work()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        reportWorkerFailure(onWorkerFailure)
        false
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

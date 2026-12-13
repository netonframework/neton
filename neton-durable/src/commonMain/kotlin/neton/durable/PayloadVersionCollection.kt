package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Trusted identity of an admitted exact DELETE, never supplied by an upload client. */
data class PayloadVersionDeleteAttempt(
    val tenant: String, val objectKey: String, val storageId: String, val versionId: String, val attemptId: String,
)

/** Bind this service to one immutable storage namespace for the lifetime of its records. */
interface PayloadVersionCollectionStorage {
    val storageId: String
    suspend fun deleteOnce(attempt: PayloadVersionDeleteAttempt)
    /** A positive, authenticated exact-version absence proof; false includes unknown. */
    suspend fun proveAbsent(attempt: PayloadVersionDeleteAttempt): Boolean
}

fun interface PayloadDeleteQuiescenceVerifier {
    /** Attest that the original executor and its admitted request can no longer issue or complete DELETE. */
    suspend fun verify(attempt: PayloadVersionDeleteAttempt): Boolean
}

/** Host-owned cleanup for versioned direct uploads. A replacement worker never repeats DELETE. */
class PayloadVersionCollection internal constructor(
    private val catalog: PayloadCatalog,
    private val multipartStore: String?,
    internal val storage: PayloadVersionCollectionStorage,
    internal val quiescence: PayloadDeleteQuiescenceVerifier,
) {
    internal val storageId = storage.storageId.also {
        require(it.isNotBlank() && it.length <= 1024 && '\u0000' !in it)
        require(multipartStore == null || multipartStore == it)
    }

    // A provider or verifier may return normally after cancellation. Do not start another
    // request or publish a late result; the next worker must recover the original attempt.
    internal suspend fun confirmAbsence(attempt: PayloadVersionDeleteAttempt): Boolean {
        currentCoroutineContext().ensureActive()
        val absent = storage.proveAbsent(attempt)
        currentCoroutineContext().ensureActive()
        return absent
    }

    // PostgreSQL accepts UUID aliases (including omitted hyphens), but storage addresses
    // objects by exact bytes. Reject aliases before reserving a DELETE or an absence probe.
    private val canonicalKey = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    suspend fun collect(objectKey: String): Boolean =
        canonicalKey.matches(objectKey) && catalog.collectRecoverableVersion(objectKey, multipartStore, this)

    suspend fun cleanupBatch(limit: Int, retryMillis: Long): Int =
        catalog.cleanupRecoverableVersions(limit, retryMillis, multipartStore, this)

    /** After independently proven quiescence, settle the original attempt by exact absence only. */
    suspend fun recover(objectKey: String): Boolean =
        canonicalKey.matches(objectKey) && catalog.recoverExactDelete(objectKey, multipartStore, this)

    /** Bounded recovery candidates are rescheduled durably even when proof is not yet available. */
    suspend fun reconcile(limit: Int, retryMillis: Long): Int =
        catalog.reconcileExactDeletes(limit, retryMillis, multipartStore, this)
}

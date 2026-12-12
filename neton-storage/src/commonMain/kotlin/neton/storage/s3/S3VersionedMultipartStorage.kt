package neton.storage.s3

import neton.storage.StorageObjectVersion
import neton.storage.VersionedStorageOperator

sealed interface S3MultipartVersionLookup {
    data object NoMatch : S3MultipartVersionLookup
    data class Unique(val version: StorageObjectVersion) : S3MultipartVersionLookup
    data object MultipleMatches : S3MultipartVersionLookup
    data object ScanIncomplete : S3MultipartVersionLookup
}

sealed interface S3MultipartUploadLookup {
    data object NoMatch : S3MultipartUploadLookup
    data class Unique(val uploadId: String) : S3MultipartUploadLookup
    data object Multiple : S3MultipartUploadLookup
    data object Incomplete : S3MultipartUploadLookup
}

enum class S3MultipartUploadAbsence { CONFIRMED_ABSENT, PRESENT, INCONCLUSIVE }

/**
 * Opt-in multipart capability for a private, versioned MinIO namespace. Use a one-shot client
 * with no internal retries or redirects. Only the broker may initiate, complete or copy objects
 * in this namespace. The caller owns durable admission, byte verification and I/O fencing.
 */
interface S3VersionedMultipartStorage : S3MultipartStorage, VersionedStorageOperator {
    /** Persist a unique broker-generated nonce before initiation. It is signed as object metadata. */
    suspend fun createMultipartVersioned(path: String, nonce: String): String

    /** Make one completion attempt. A missing or invalid receipt leaves the outcome unknown. */
    suspend fun completeMultipartVersioned(path: String, uploadId: String, parts: List<S3CompletedPart>): StorageObjectVersion

    /** SHA-256 of the exact completed version, bounded by the 32 MiB multipart object limit. */
    suspend fun multipartVersionSha256(path: String, version: StorageObjectVersion): String

    /**
     * Search one page (1..100 entries) and check individual versions by authenticated HEAD.
     * Use only after draining writers that could reuse the nonce. [S3MultipartVersionLookup.NoMatch]
     * is an observation, not proof that a late completion cannot still publish an object.
     */
    suspend fun findMultipartVersion(path: String, nonce: String, maxCandidates: Int = 32): S3MultipartVersionLookup

    /**
     * Scan one authenticated page (1..100 rows) for the exact catalog key, not other keys sharing its prefix.
     * A truncated or unrecognizable page is incomplete. No result proves that a writer has drained.
     */
    suspend fun findMultipartUpload(path: String, maxUploads: Int = 32): S3MultipartUploadLookup =
        S3MultipartUploadLookup.Incomplete

    /**
     * List parts of the exact upload. Only a matching MinIO NoSuchUpload proves the session absent;
     * it does not distinguish abort from completion or prove the original worker is quiescent.
     */
    suspend fun probeMultipartUploadAbsence(path: String, uploadId: String): S3MultipartUploadAbsence =
        S3MultipartUploadAbsence.INCONCLUSIVE
}

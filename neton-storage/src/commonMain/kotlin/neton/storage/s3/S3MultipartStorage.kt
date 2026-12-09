package neton.storage.s3

import neton.storage.StorageOperator

data class S3CompletedPart(val number: Int, val etag: String) {
    init {
        require(number in 1..4 && Regex("\"[0-9a-fA-F-]{1,128}\"").matches(etag))
    }
}

/**
 * Server-only MinIO multipart operations, available on the S3 operator from StorageOperatorFactory.
 * Use a private unversioned bucket and a one-shot HTTP client (no retries or redirects).
 * The caller owns admission, draining admitted operations, and durable recording of successful receipts.
 * Exceptions, including NoSuchUpload, do not prove closure. Never expose storage credentials or sign
 * alternate write requests for the broker's namespace.
 */
interface S3MultipartStorage : StorageOperator {
    val multipartNamespace: String
    suspend fun createMultipart(path: String): String
    suspend fun putMultipartPart(path: String, uploadId: String, number: Int, bytes: ByteArray): S3CompletedPart
    suspend fun completeMultipart(path: String, uploadId: String, parts: List<S3CompletedPart>)
    suspend fun abortMultipart(path: String, uploadId: String)
    suspend fun multipartSha256(path: String): String
    suspend fun deleteMultipartObject(path: String)
}

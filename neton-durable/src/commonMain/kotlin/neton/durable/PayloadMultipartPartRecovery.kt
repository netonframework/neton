package neton.durable

/** Identity of one admitted part request, not just the upload's reusable part number. */
data class PayloadMultipartPartAttempt(
    val tenant: String,
    val objectKey: String,
    val storageId: String,
    val nonce: String,
    val uploadId: String,
    val attemptId: String,
    val partNumber: Int,
)

fun interface PayloadMultipartPartQuiescenceVerifier {
    /** Prove the exact original executor can no longer issue or finish this part request. */
    suspend fun verify(attempt: PayloadMultipartPartAttempt): String?
}

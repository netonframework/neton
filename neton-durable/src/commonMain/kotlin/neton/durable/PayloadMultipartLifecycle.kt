package neton.durable

enum class PayloadMultipartMutation { INITIATE, ABORT }

/** Stable identity of the original one-shot storage call, resolved from the trusted catalog. */
data class PayloadMultipartMutationAttempt(
    val tenant: String, val objectKey: String, val storageId: String, val nonce: String,
    val mutation: PayloadMultipartMutation, val uploadId: String?,
)

fun interface PayloadMultipartQuiescenceVerifier {
    /** Return trusted evidence that the original executor can no longer issue or finish this call. */
    suspend fun verify(attempt: PayloadMultipartMutationAttempt): String?
}

internal sealed interface MultipartMutationObservation {
    data class Open(val uploadId: String) : MultipartMutationObservation
    data object Absent : MultipartMutationObservation
}

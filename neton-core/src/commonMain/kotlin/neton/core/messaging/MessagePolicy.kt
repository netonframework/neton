package neton.core.messaging

import kotlin.time.Duration

enum class MessageOutcome { SUCCESS, OVERLOADED, UNAVAILABLE, QUEUE_TIMEOUT, EXECUTION_TIMEOUT, FAILED, CANCELLED }

enum class MessagePhase { QUEUE, EXECUTION }

class MessageTimeoutException(val phase: MessagePhase) : IllegalStateException("Message timeout: $phase")

/** Original outcome before protocol mapping. Never includes a payload, identity or error text. */
data class MessageCompletion(val outcome: MessageOutcome, val elapsed: Duration)

/** Called on the caller's dispatcher. Both callbacks must be thread-safe and non-blocking. */
class MessagePolicy<R>(
    val queueTimeout: Duration? = null,
    val executionTimeout: Duration? = null,
    val mapFailure: ((Exception) -> R)? = null,
    val observe: ((MessageCompletion) -> Unit)? = null,
) {
    init {
        require(queueTimeout == null || queueTimeout.isFinite() && queueTimeout.isPositive())
        require(executionTimeout == null || executionTimeout.isFinite() && executionTimeout.isPositive())
    }
}

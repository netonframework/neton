package neton.core.messaging

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

enum class MessageOutcome { SUCCESS, OVERLOADED, UNAVAILABLE, QUEUE_TIMEOUT, EXECUTION_TIMEOUT, FAILED, CANCELLED }

enum class MessagePhase { QUEUE, EXECUTION }

class MessageTimeoutException(val phase: MessagePhase) : IllegalStateException("Message timeout: $phase")

/** Original outcome before protocol mapping. Never includes a payload, identity or error text. */
data class MessageCompletion(val outcome: MessageOutcome, val elapsed: Duration) {
    /** Null when the corresponding stage was never reached or did not finish. */
    var queueWait: Duration? = null
        internal set
    var dispatchWait: Duration? = null
        internal set
}

/** Optional bounded, payload-free counters. One observer may aggregate multiple pipelines. */
@OptIn(ExperimentalAtomicApi::class)
class MessageCounters : (MessageCompletion) -> Unit {
    private val counts = Array(MessageOutcome.entries.size) { AtomicLong(0) }

    override fun invoke(completion: MessageCompletion) {
        counts[completion.outcome.ordinal].addAndFetch(1)
    }

    operator fun get(outcome: MessageOutcome): Long = counts[outcome.ordinal].load()

    val rejectionRate: Double get() {
        val rejected = get(MessageOutcome.OVERLOADED)
        val total = rejected + MessageOutcome.entries.sumOf { if (it == MessageOutcome.OVERLOADED) 0L else get(it) }
        return if (total == 0L) 0.0 else rejected.toDouble() / total
    }
}

/** Called on the caller's dispatcher. Both callbacks must be thread-safe and non-blocking. */
class MessagePolicy<R>(
    val queueTimeout: Duration? = null,
    val executionTimeout: Duration? = null,
    val mapFailure: ((Exception) -> R)? = null,
    val totalTimeout: Duration?,
    val observe: ((MessageCompletion) -> Unit)? = null,
) {
    constructor(
        queueTimeout: Duration? = null,
        executionTimeout: Duration? = null,
        mapFailure: ((Exception) -> R)? = null,
        observe: ((MessageCompletion) -> Unit)? = null,
    ) : this(queueTimeout, executionTimeout, mapFailure, null, observe)

    init {
        require(totalTimeout == null || totalTimeout.isFinite() && totalTimeout.isPositive())
        require(queueTimeout == null || queueTimeout.isFinite() && queueTimeout.isPositive())
        require(executionTimeout == null || executionTimeout.isFinite() && executionTimeout.isPositive())
    }
}

/** Share across pipelines when their queued and running messages draw on the same memory. */
@OptIn(ExperimentalAtomicApi::class)
class MessageBudget<in M>(val maxBytes: Long, private val sizeOf: (M) -> Long) {
    init { require(maxBytes > 0) }
    private val bytes = AtomicLong(0)
    val inUse: Long get() = bytes.load()

    internal fun reserve(message: M): Long {
        val cost = sizeOf(message)
        require(cost > 0) { "Message cost must be positive" }
        while (true) {
            val current = bytes.load()
            if (cost > maxBytes - current) throw MessageOverloadedException()
            if (bytes.compareAndSet(current, current + cost)) return cost
        }
    }

    internal fun release(cost: Long) { bytes.addAndFetch(-cost) }
}

package neton.core.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import neton.core.messaging.MessageExecution
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Bind once per application. A null application budget preserves per-transport limits. */
class ConcurrencyPolicy(
    val http: MessageExecution = MessageExecution.WORKER,
    val application: WorkBudget? = null,
    val observeHttpDispatch: ((Duration) -> Unit)? = null,
)

class CapacityExceeded(val resource: String) : IllegalStateException("Capacity exhausted: $resource")

data class BudgetSnapshot(val limit: Int, val active: Int, val admitted: Long, val rejected: Long) {
    val rejectionRate: Double get() = if (admitted == 0L && rejected == 0L) 0.0
        else rejected.toDouble() / (admitted + rejected)
}

/** Fail fast rather than stacking a second queue in front of a bounded connection pool. */
@OptIn(ExperimentalAtomicApi::class)
class WorkBudget(val name: String, private val limit: Int) {
    init { require(name.isNotBlank() && limit > 0) }
    private val permits = Semaphore(limit)
    private val admitted = AtomicLong(0)
    private val rejected = AtomicLong(0)

    fun snapshot() = BudgetSnapshot(limit, limit - permits.availablePermits, admitted.load(), rejected.load())

    suspend fun <T> run(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        if (!permits.tryAcquire()) {
            rejected.addAndFetch(1)
            throw CapacityExceeded(name)
        }
        admitted.addAndFetch(1)
        try {
            return block()
        } finally {
            permits.release()
        }
    }
}

/** The active timeout still owns cancellation. This element also exposes a client-side time budget. */
class WorkDeadline private constructor(private val limit: Duration) : AbstractCoroutineContextElement(Key) {
    private val start = TimeSource.Monotonic.markNow()
    val remaining: Duration get() = (limit - start.elapsedNow()).coerceAtLeast(Duration.ZERO)

    companion object Key : CoroutineContext.Key<WorkDeadline> {
        suspend fun remainingOrNull(): Duration? = currentCoroutineContext()[Key]?.remaining

        suspend fun remainingOr(limit: Duration): Duration {
            require(limit.isFinite() && limit.isPositive())
            return minOf(limit, remainingOrNull() ?: limit)
        }

        suspend fun <T> within(timeout: Duration, block: suspend () -> T): T {
            require(timeout.isPositive() && timeout.isFinite())
            val parent = remainingOrNull()
            if (parent != null && parent <= timeout) {
                currentCoroutineContext().ensureActive()
                return block()
            }
            return withTimeout(timeout) { withContext(WorkDeadline(timeout)) { block() } }
        }

        internal suspend fun <T> propagate(timeout: Duration, block: suspend () -> T): T {
            val parent = remainingOrNull()
            if (parent != null && parent <= timeout) {
                currentCoroutineContext().ensureActive()
                return block()
            }
            return withContext(WorkDeadline(timeout)) { block() }
        }
    }
}

fun NetonExecution.dispatcher(mode: MessageExecution): CoroutineDispatcher? = when (mode) {
    MessageExecution.DIRECT -> null
    MessageExecution.WORKER -> worker
    MessageExecution.CPU -> cpu
    MessageExecution.BLOCKING -> blocking
}

suspend fun <T> NetonExecution.run(mode: MessageExecution, block: suspend () -> T): T {
    val target = dispatcher(mode) ?: return block()
    return withContext(target) { block() }
}

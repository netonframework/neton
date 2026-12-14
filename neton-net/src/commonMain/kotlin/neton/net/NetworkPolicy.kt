package neton.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import neton.core.service.WorkDeadline
import kotlin.time.Duration
import kotlin.time.TimeSource

enum class NetworkStage { READ, WRITE_QUEUE, WRITE }
enum class NetworkOutcome { SUCCESS, REJECTED, CANCELLED, FAILED }
class WriteRejectedException : IllegalStateException("Connection write capacity exhausted")

/** Includes the active writer. Reserve one full frame per pending send, before encoding. */
class NetworkPolicy(
    val maxPendingWrites: Int = 16,
    val maxPendingBytes: Long = Long.MAX_VALUE,
    val observe: ((NetworkStage, NetworkOutcome, Duration) -> Unit)? = null,
) {
    init { require(maxPendingWrites > 0 && maxPendingBytes > 0) }

    internal fun capacity(frame: Int): Int {
        require(maxPendingBytes >= frame) { "Write budget must fit one maximum frame" }
        return minOf(maxPendingWrites.toLong(), maxPendingBytes / frame).toInt()
    }

    internal fun report(stage: NetworkStage, outcome: NetworkOutcome, elapsed: Duration) {
        try { observe?.invoke(stage, outcome, elapsed) } catch (_: Exception) { /* telemetry only */ }
    }

    internal suspend inline fun <T> measure(stage: NetworkStage, crossinline action: suspend () -> T): T {
        val start = if (observe != null) TimeSource.Monotonic.markNow() else null
        var outcome = NetworkOutcome.SUCCESS
        try {
            currentCoroutineContext().ensureActive()
            val remaining = WorkDeadline.remainingOrNull()
            return if (remaining == null) action() else withTimeout(remaining) { action() }
        } catch (e: Throwable) {
            outcome = if (e is CancellationException) NetworkOutcome.CANCELLED else NetworkOutcome.FAILED
            throw e
        } finally {
            if (start != null) report(stage, outcome, start.elapsedNow())
        }
    }
}

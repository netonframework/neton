package neton.durable

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.TimeSource

// Scatter simultaneous storage failures without changing the persisted message schedule.
internal fun workerRecoveryDelay(baseMillis: Long): Long =
    Random.nextLong(baseMillis, minOf(5_000L, baseMillis + baseMillis / 2) + 1)

// Only the parent updates the grant. A response racing a renewal must wait for its
// commit, and loss of ownership must never look like a retryable missing receipt.
internal suspend fun <K : Any, R> withDispatchLease(
    initial: K, intervalMillis: Long, budgetMillis: Long, renew: suspend (K) -> K?, send: suspend () -> R,
): Pair<K, R?>? = coroutineScope {
    currentCoroutineContext().ensureActive()
    val started = TimeSource.Monotonic.markNow()
    val request = async {
        withTimeoutOrNull(budgetMillis - started.elapsedNow().inWholeMilliseconds) { send() }
    }
    var grant = initial
    while (withTimeoutOrNull(intervalMillis) { request.join() } == null) {
        currentCoroutineContext().ensureActive()
        if (request.isCompleted || started.elapsedNow().inWholeMilliseconds >= budgetMillis) break
        val refreshed = renew(grant)
        if (refreshed == null) {
            request.cancel()
            return@coroutineScope null
        }
        grant = refreshed
    }
    currentCoroutineContext().ensureActive()
    grant to request.await()
}

/** Diagnostics must not strand durable work. Preserve cancellation and fatal errors. */
internal fun reportWorkerFailure(observer: () -> Unit) {
    try {
        observer()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // The worker resumes from the durable state, independent of diagnostics.
    }
}

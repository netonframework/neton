@file:OptIn(kotlin.native.concurrent.ObsoleteWorkersApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package neton.logging.internal

import kotlin.concurrent.atomics.AtomicInt
import kotlin.native.concurrent.FutureState
import kotlin.native.concurrent.Worker
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal class AsyncLogShutdown(private val timeoutMillis: Long) {
    private val remaining = AtomicInt(-1)

    fun await(worker: Worker, pending: () -> Int, sleep: (Long) -> Unit) {
        val deadline = TimeSource.Monotonic.markNow() + timeoutMillis.coerceAtLeast(0).milliseconds
        val termination = worker.requestTermination()
        while (termination.state == FutureState.SCHEDULED) {
            val left = -deadline.elapsedNow()
            if (!left.isPositive()) {
                remaining.store(pending().coerceAtLeast(0))
                return
            }
            sleep(left.inWholeMilliseconds.coerceIn(1, 10))
        }
        termination.result
    }

    // A blocked sink cannot report its own timeout until it becomes writable again.
    fun timeoutLine(): String? {
        val count = remaining.load()
        return if (count < 0) null else
            """{"ts":"${Clock.System.now()}","level":"ERROR","msg":"log.flush_timeout","remaining":$count,"timeoutMs":$timeoutMillis}""" + "\n"
    }
}

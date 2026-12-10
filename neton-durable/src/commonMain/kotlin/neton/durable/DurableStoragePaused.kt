package neton.durable

import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresDiskFull

/**
 * A Durable-owned transaction encountered storage exhaustion. Report an operational pause without
 * logging the driver cause. Do not acknowledge success or infer rollback from a failed COMMIT;
 * reconcile or retry with the original key and content.
 */
class DurableStoragePaused internal constructor(cause: Throwable) :
    IllegalStateException("Durable storage paused: DISK_FULL", cause)

/** Framework modules call this around an owned storage boundary, never around network I/O. */
@InternalNetonApi
suspend fun <R> withDurableStorageBoundary(block: suspend () -> R): R = durableStorageBoundary(block)

@OptIn(InternalNetonApi::class)
internal suspend fun <R> durableStorageBoundary(block: suspend () -> R): R = try {
    block()
} catch (failure: Exception) {
    if (failure.isPostgresDiskFull()) throw DurableStoragePaused(failure)
    throw failure
}

package neton.durable

import kotlin.coroutines.cancellation.CancellationException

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

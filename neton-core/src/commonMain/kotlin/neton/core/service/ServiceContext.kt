package neton.core.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import neton.core.component.NetonContext
import neton.logging.Logger
import neton.logging.LoggerFactory

/** Application-wide dispatcher views. The provider retains ownership of the underlying threads. */
class NetonExecution(
    val worker: CoroutineDispatcher = Dispatchers.Default,
    val blocking: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(16),
    val cpu: CoroutineDispatcher,
) {
    constructor(
        worker: CoroutineDispatcher = Dispatchers.Default,
        blocking: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(16),
    ) : this(worker, blocking, worker)
}

/** Valid for one generation only. Children are cancelled and joined before stop(). */
class ServiceContext internal constructor(
    val application: NetonContext,
    val name: String,
    val generation: Int,
    val scope: CoroutineScope,
    private val readiness: ServiceReadiness,
) {
    /** True only while this generation and all prerequisites can accept new work. */
    val accepting: StateFlow<Boolean> = readiness.admission.asStateFlow()

    fun requireAccepting() {
        if (!accepting.value) throw ServiceUnavailableException(name)
    }

    // A connection owned by an external transport may outlive this generation. Cancel only
    // the individual invocation, never the caller's parent or another generation.
    internal suspend fun <T> inGeneration(block: suspend () -> T): T {
        enterMessage()
        var hook: DisposableHandle? = null
        try {
            return coroutineScope {
                val job = coroutineContext.job
                hook = readiness.retired.invokeOnCompletion { job.cancel() }
                coroutineContext.ensureActive()
                block()
            }
        } finally {
            hook?.dispose()
            leaveMessage()
        }
    }

    internal fun enterMessage() {
        // Register before checking admission, so shutdown either sees us or rejects us.
        readiness.active.update { it + 1 }
        if (!accepting.value) {
            leaveMessage()
            throw ServiceUnavailableException(name)
        }
    }

    internal fun leaveMessage() {
        readiness.active.update { it - 1 }
    }

    internal val applicationBudget = application.getOrNull<ConcurrencyPolicy>()?.application
    internal val serviceBudget = readiness.budget
    val execution: NetonExecution = readiness.execution ?: application.get()
    val worker: CoroutineDispatcher get() = execution.worker
    val logger: Logger = application.get<LoggerFactory>().get(name)
}

class ServiceUnavailableException(val service: String) : IllegalStateException("Service unavailable: $service")

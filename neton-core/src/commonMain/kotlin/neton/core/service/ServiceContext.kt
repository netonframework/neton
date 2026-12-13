package neton.core.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import neton.core.component.NetonContext
import neton.logging.Logger
import neton.logging.LoggerFactory

/** Application-wide dispatcher views. The provider retains ownership of the underlying threads. */
class NetonExecution(
    val worker: CoroutineDispatcher = Dispatchers.Default,
    val blocking: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(16),
)

/** Valid for one generation only. Children are cancelled and joined before stop(). */
class ServiceContext internal constructor(
    val application: NetonContext,
    val name: String,
    val generation: Int,
    val scope: CoroutineScope,
    admission: MutableStateFlow<Boolean>,
) {
    /** True only while this generation and all prerequisites can accept new work. */
    val accepting: StateFlow<Boolean> = admission.asStateFlow()

    fun requireAccepting() {
        if (!accepting.value) throw ServiceUnavailableException(name)
    }

    val execution: NetonExecution = application.get()
    val worker: CoroutineDispatcher get() = execution.worker
    val logger: Logger = application.get<LoggerFactory>().get(name)
}

class ServiceUnavailableException(val service: String) : IllegalStateException("Service unavailable: $service")

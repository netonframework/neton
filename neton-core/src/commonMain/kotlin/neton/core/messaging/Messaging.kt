package neton.core.messaging

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource
import neton.core.service.ServiceUnavailableException
import kotlinx.coroutines.withContext
import neton.core.service.ServiceContext

/** Optional application-owned session. Identity may be absent or revoked. */
interface SessionContext<out U : Any> {
    val service: ServiceContext
    val id: String
    val user: U?
}

/** Implementations must marshal writes back to the transport owner. */
fun interface MessageSender<in M> {
    suspend fun send(message: M)
}

fun interface MessageDispatcher<in C, in M, out R> {
    suspend fun dispatch(context: C, message: M): R
}

fun interface MessageHandler<in C, in M, out R> {
    suspend fun handle(context: C, message: M): R
}

fun interface MessageInterceptor<C, M, R> {
    /** Short circuit or invoke next once, inline with this call. */
    suspend fun intercept(context: C, message: M, next: suspend (C, M) -> R): R
}

enum class MessageExecution { DIRECT, WORKER }

class MessageOverloadedException : IllegalStateException("Message pipeline at capacity")

/**
 * Share one pipeline across connections for a common budget. Call sequentially per session.
 * Admission includes suspended work. Once the bounded waiting area fills, callers are rejected.
 * Only detached messages may cross dispatchers. The caller owns response encoding and writing.
 */
class MessagePipeline<C, M, R>(
    dispatcher: MessageDispatcher<C, M, R>,
    private val worker: CoroutineDispatcher,
    private val maxInFlight: Int,
    private val queueCapacity: Int = 0,
    interceptors: List<MessageInterceptor<C, M, R>> = emptyList(),
    private val execution: MessageExecution = MessageExecution.WORKER,
    private val policy: MessagePolicy<R>,
) : MessageDispatcher<C, M, R> {
    constructor(
        dispatcher: MessageDispatcher<C, M, R>,
        worker: CoroutineDispatcher,
        maxInFlight: Int,
        queueCapacity: Int = 0,
        interceptors: List<MessageInterceptor<C, M, R>> = emptyList(),
        execution: MessageExecution = MessageExecution.WORKER,
    ) : this(dispatcher, worker, maxInFlight, queueCapacity, interceptors, execution, MessagePolicy())

    init {
        require(maxInFlight > 0 && queueCapacity in 0..(Int.MAX_VALUE - maxInFlight))
    }

    private val admitted = Semaphore(maxInFlight + queueCapacity)
    private val running = Semaphore(maxInFlight)
    private val chain: suspend (C, M) -> R = interceptors.foldRight<MessageInterceptor<C, M, R>, suspend (C, M) -> R>(
        dispatcher::dispatch
    ) { interceptor, next ->
        { context, message -> interceptor.intercept(context, message, next) }
    }

    val inFlight: Int get() = maxInFlight - running.availablePermits

    /** Concurrent sampling can straddle a hand-off between permits. */
    val queued: Int get() = (maxInFlight + queueCapacity - admitted.availablePermits - inFlight)
        .coerceIn(0, queueCapacity)

    override suspend fun dispatch(context: C, message: M): R {
        val start = policy.observe?.let { TimeSource.Monotonic.markNow() }
        var outcome = MessageOutcome.FAILED
        try {
            currentCoroutineContext().ensureActive()
            val response = dispatchAdmitted(context, message)
            outcome = MessageOutcome.SUCCESS
            return response
        } catch (cancel: CancellationException) {
            outcome = MessageOutcome.CANCELLED
            throw cancel
        } catch (failure: Exception) {
            outcome = when (failure) {
                is MessageOverloadedException -> MessageOutcome.OVERLOADED
                is ServiceUnavailableException -> MessageOutcome.UNAVAILABLE
                is MessageTimeoutException -> when (failure.phase) {
                    MessagePhase.QUEUE -> MessageOutcome.QUEUE_TIMEOUT
                    MessagePhase.EXECUTION -> MessageOutcome.EXECUTION_TIMEOUT
                }
                else -> MessageOutcome.FAILED
            }
            currentCoroutineContext().ensureActive()
            val map = policy.mapFailure ?: throw failure
            return map(failure)
        } finally {
            if (start != null) {
                runCatching { policy.observe?.invoke(MessageCompletion(outcome, start.elapsedNow())) }
            }
        }
    }

    private suspend fun dispatchAdmitted(context: C, message: M): R {
        val service = when (context) {
            is ServiceContext -> context
            is SessionContext<*> -> context.service
            else -> null
        }
        service?.requireAccepting()
        if (!admitted.tryAcquire()) throw MessageOverloadedException()
        var acquired = false
        try {
            val wait = policy.queueTimeout
            if (running.tryAcquire()) {
                acquired = true
            } else if (wait == null) {
                running.acquire()
                acquired = true
            } else {
                // Record ownership inside the timeout scope: expiry can race its return.
                withTimeoutOrNull(wait) {
                    running.acquire()
                    acquired = true
                    true
                } ?: throw MessageTimeoutException(MessagePhase.QUEUE)
            }
            val limit = policy.executionTimeout
            if (limit == null) return execute(service, context, message)
            // Box a successful null. withTimeoutOrNull only absorbs its own timeout.
            val result = withTimeoutOrNull(limit) {
                Result.success(execute(service, context, message))
            } ?: throw MessageTimeoutException(MessagePhase.EXECUTION)
            return result.getOrThrow()
        } finally {
            if (acquired) running.release()
            admitted.release()
        }
    }

    private suspend fun execute(service: ServiceContext?, context: C, message: M): R =
        when (execution) {
            MessageExecution.DIRECT -> invokeChain(service, context, message)
            MessageExecution.WORKER -> withContext(worker) { invokeChain(service, context, message) }
        }

    private suspend fun invokeChain(service: ServiceContext?, context: C, message: M): R {
        currentCoroutineContext().ensureActive()
        service?.enterMessage()
        try {
            return chain(context, message)
        } finally {
            service?.leaveMessage()
        }
    }
}

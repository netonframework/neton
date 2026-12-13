package neton.core.messaging

import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic.ValueTimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import neton.core.service.CapacityExceeded
import neton.core.service.NetonExecution
import neton.core.service.ServiceContext
import neton.core.service.ServiceUnavailableException
import neton.core.service.WorkDeadline
import neton.core.service.dispatcher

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

@MustUseReturnValues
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

enum class MessageExecution { DIRECT, WORKER, CPU, BLOCKING }

private val fallback by lazy { NetonExecution() }
private class Timing(val start: ValueTimeMark) {
    var scheduled: ValueTimeMark? = null
    var started: ValueTimeMark? = null
    fun complete(outcome: MessageOutcome) = MessageCompletion(outcome, start.elapsedNow()).also {
        val acquired = scheduled
        val running = started
        if (acquired != null) {
            it.queueWait = acquired - start
            if (running != null) it.dispatchWait = running - acquired
        }
    }
}

class MessageOverloadedException : IllegalStateException("Message pipeline at capacity")

/**
 * Share one pipeline across connections for a common budget. Call sequentially per session.
 * Admission includes suspended work. Once the bounded waiting area fills, callers are rejected.
 * Only detached messages may cross dispatchers. The caller owns response encoding and writing.
 */
@MustUseReturnValues
class MessagePipeline<C, M, R>(
    dispatcher: MessageDispatcher<C, M, R>,
    private val worker: CoroutineDispatcher,
    private val maxInFlight: Int,
    private val queueCapacity: Int = 0,
    interceptors: List<MessageInterceptor<C, M, R>> = emptyList(),
    private val execution: MessageExecution = MessageExecution.WORKER,
    private val policy: MessagePolicy<R>,
    private val budget: MessageBudget<M>?,
) : MessageDispatcher<C, M, R> {
    constructor(
        dispatcher: MessageDispatcher<C, M, R>,
        worker: CoroutineDispatcher,
        maxInFlight: Int,
        queueCapacity: Int = 0,
        interceptors: List<MessageInterceptor<C, M, R>> = emptyList(),
        execution: MessageExecution = MessageExecution.WORKER,
        policy: MessagePolicy<R>,
    ) : this(dispatcher, worker, maxInFlight, queueCapacity, interceptors, execution, policy, null)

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
        val total = policy.totalTimeout
        val timing = if (policy.observe != null || total != null) Timing(TimeSource.Monotonic.markNow()) else null
        var outcome = MessageOutcome.FAILED
        try {
            currentCoroutineContext().ensureActive()
            val response = if (total == null) dispatchAdmitted(context, message, timing) else {
                val boxed = withTimeoutOrNull(total) {
                    WorkDeadline.propagate(total) { Result.success(dispatchAdmitted(context, message, timing)) }
                } ?: throw MessageTimeoutException(
                    if (timing?.scheduled == null) MessagePhase.QUEUE else MessagePhase.EXECUTION
                )
                boxed.getOrThrow()
            }
            outcome = MessageOutcome.SUCCESS
            return response
        } catch (cancel: CancellationException) {
            outcome = MessageOutcome.CANCELLED
            throw cancel
        } catch (failure: Exception) {
            outcome = when (failure) {
                is MessageOverloadedException, is CapacityExceeded -> MessageOutcome.OVERLOADED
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
            if (timing != null) {
                runCatching { policy.observe?.invoke(timing.complete(outcome)) }
            }
        }
    }

    private suspend fun dispatchAdmitted(context: C, message: M, timing: Timing?): R {
        val service = when (context) {
            is ServiceContext -> context
            is SessionContext<*> -> context.service
            else -> null
        }
        service?.requireAccepting()
        if (!admitted.tryAcquire()) throw MessageOverloadedException()
        var acquired = false
        var reserved = 0L
        try {
            reserved = budget?.reserve(message) ?: 0L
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
            timing?.scheduled = TimeSource.Monotonic.markNow()
            val limit = policy.executionTimeout
            if (limit == null) return bounded(service, context, message, timing)
            // Box a successful null. withTimeoutOrNull only absorbs its own timeout.
            val result = withTimeoutOrNull(limit) {
                WorkDeadline.propagate(limit) { Result.success(bounded(service, context, message, timing)) }
            } ?: throw MessageTimeoutException(MessagePhase.EXECUTION)
            return result.getOrThrow()
        } finally {
            if (acquired) running.release()
            if (reserved > 0) budget?.release(reserved)
            admitted.release()
        }
    }

    private suspend fun bounded(service: ServiceContext?, context: C, message: M, timing: Timing?): R {
        val local = service?.serviceBudget
        val app = service?.applicationBudget
        suspend fun runLocal(): R = if (local == null) execute(service, context, message, timing)
            else local.run { execute(service, context, message, timing) }
        return try {
            if (app == null) runLocal() else app.run { runLocal() }
        } catch (busy: CapacityExceeded) {
            throw MessageOverloadedException().also { it.addSuppressed(busy) }
        }
    }

    private suspend fun execute(service: ServiceContext?, context: C, message: M, timing: Timing?): R {
        val target = when (execution) {
            MessageExecution.DIRECT -> null
            MessageExecution.WORKER -> worker
            else -> (service?.execution ?: fallback).dispatcher(execution)
        }
        if (target == null) return invokeChain(service, context, message, timing)
        return withContext(target) { invokeChain(service, context, message, timing) }
    }

    private suspend fun invokeChain(service: ServiceContext?, context: C, message: M, timing: Timing?): R {
        currentCoroutineContext().ensureActive()
        if (WorkDeadline.remainingOrNull() == kotlin.time.Duration.ZERO)
            throw MessageTimeoutException(MessagePhase.EXECUTION)
        timing?.started = TimeSource.Monotonic.markNow()
        if (service == null) return chain(context, message)
        return service.inGeneration { chain(context, message) }
    }
}

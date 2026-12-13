package neton.core.messaging

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
    maxInFlight: Int,
    queueCapacity: Int = 0,
    interceptors: List<MessageInterceptor<C, M, R>> = emptyList(),
    private val execution: MessageExecution = MessageExecution.WORKER,
) : MessageDispatcher<C, M, R> {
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

    override suspend fun dispatch(context: C, message: M): R {
        val service = when (context) {
            is ServiceContext -> context
            is SessionContext<*> -> context.service
            else -> null
        }
        service?.requireAccepting()
        if (!admitted.tryAcquire()) throw MessageOverloadedException()
        try {
            return running.withPermit {
                // A dependency can disappear while queued. Do not start new work after withdrawal.
                when (execution) {
                    MessageExecution.DIRECT -> {
                        service?.requireAccepting()
                        chain(context, message)
                    }
                    MessageExecution.WORKER -> withContext(worker) {
                        service?.requireAccepting()
                        chain(context, message)
                    }
                }
            }
        } finally {
            admitted.release()
        }
    }
}

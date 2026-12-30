package neton.http.engine.default

import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** One connection reader, first response wins. Only a suspended reader needs a Job. */
@OptIn(ExperimentalAtomicApi::class)
internal class ResponseHandoff : (EngineResponse) -> Unit {
    override fun invoke(response: EngineResponse) = complete(response)

    // null -> response (inline), or null -> waiter (asynchronous). Neither state is replaced.
    private val slot = AtomicReference<Any?>(null)

    fun complete(response: EngineResponse) {
        if (slot.compareAndSet(null, response)) return
        @Suppress("UNCHECKED_CAST")
        (slot.load() as? CompletableDeferred<EngineResponse>)?.complete(response)
    }

    suspend fun await(): EngineResponse {
        (slot.load() as? EngineResponse)?.let { return it }
        val waiter = CompletableDeferred<EngineResponse>()
        if (slot.compareAndSet(null, waiter)) return waiter.await()
        // The producer published while this sole reader was constructing the waiter.
        return slot.load() as EngineResponse
    }
}

package neton.saga

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.core.annotations.InternalNetonApi
import neton.database.api.DbContext
import neton.durable.withDurableStorageBoundary
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// Keep the actual transaction receiver so Durable can check the owning session before flushing.
@OptIn(InternalNetonApi::class)
internal class SerialSagaCapacityDb(private val db: DbContext, private val capacity: SerialSagaCapacity?,
    val businessTables: List<String> = emptyList()) : DbContext by db {
    val poolKey get() = capacity?.poolKey

    suspend fun <R> evidenceTransaction(block: suspend DbContext.() -> R): R =
        withDurableStorageBoundary { db.transaction { block().also { currentCoroutineContext().ensureActive() } } }

    override suspend fun <R> transaction(block: suspend DbContext.() -> R): R = withDurableStorageBoundary {
        db.transaction {
            val owner = this
            val result = if (capacity == null) block(owner)
            else {
                val binding = CapacityBinding(owner)
                // Enter the scope before acquiring the gate: the gate itself pins its owning Job.
                withContext(binding) {
                    capacity.withGate(owner) {
                        binding.gate = this
                        try { block(owner) } finally { binding.gate = null }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            result
        }
    }
}

private class CapacityBinding(val owner: DbContext) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CapacityBinding>
    var gate: SerialSagaCapacity.Gate? = null
}

internal suspend fun DbContext.serialCapacityGate(): SerialSagaCapacity.Gate? =
    currentCoroutineContext()[CapacityBinding]?.takeIf { it.owner === this }?.gate

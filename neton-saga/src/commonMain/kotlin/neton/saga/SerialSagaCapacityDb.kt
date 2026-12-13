package neton.saga

import neton.core.annotations.InternalNetonApi
import neton.database.api.DbContext
import neton.durable.withDurableStorageBoundary

// Decorate the actual transaction receiver; never switch the coroutine or open another session.
@OptIn(InternalNetonApi::class)
internal class SerialSagaCapacityDb(private val db: DbContext, private val capacity: SerialSagaCapacity?,
    val businessTables: List<String> = emptyList()) : DbContext by db {
    val poolKey get() = capacity?.poolKey

    suspend fun <R> evidenceTransaction(block: suspend DbContext.() -> R): R =
        withDurableStorageBoundary { db.transaction(block) }

    override suspend fun <R> transaction(block: suspend DbContext.() -> R): R = withDurableStorageBoundary {
        db.transaction {
            val owner = this
            if (capacity == null) block(owner)
            else capacity.withGate(owner) { block(CapacityTransaction(owner, this)) }
        }
    }
}

private class CapacityTransaction(db: DbContext, val gate: SerialSagaCapacity.Gate) : DbContext by db

internal val DbContext.serialCapacityGate: SerialSagaCapacity.Gate?
    get() = (this as? CapacityTransaction)?.gate

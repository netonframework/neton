package neton.saga

import neton.database.api.DbContext

// Decorate the actual transaction receiver; never switch the coroutine or open another session.
internal class SerialSagaCapacityDb(private val db: DbContext, private val capacity: SerialSagaCapacity) : DbContext by db {
    override suspend fun <R> transaction(block: suspend DbContext.() -> R): R = db.transaction {
        val owner = this
        capacity.withGate(owner) { block(CapacityTransaction(owner, this)) }
    }
}

private class CapacityTransaction(db: DbContext, val gate: SerialSagaCapacity.Gate) : DbContext by db

internal val DbContext.serialCapacityGate: SerialSagaCapacity.Gate?
    get() = (this as? CapacityTransaction)?.gate

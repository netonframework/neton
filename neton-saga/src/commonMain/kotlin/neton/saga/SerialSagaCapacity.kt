package neton.saga

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.cancellation.CancellationException
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.markTransactionRollbackOnly
import neton.database.api.transactionIdentity
import neton.database.api.transactionVerificationState
import neton.database.sql.PostgresDialect

data class SerialSagaCapacityLimits(val physical: Int, val compensationReserve: Int, val resultReserve: Int) {
    internal val policy = RecoveryQueueProfile(physical, compensationReserve, resultReserve)
}

class SerialSagaCapacityProfileMismatch : IllegalStateException("Serial Saga capacity profile does not match")

class SerialSagaPendingCapacityPaused(val lane: RecoveryQueueLane, val reason: RecoveryQueuePause) :
    IllegalStateException("Serial Saga pending capacity paused: $lane/$reason")

class SerialSagaWorkerPermit internal constructor(
    val invocationId: String,
    val attempt: Int,
    val leaseUntilMillis: Long,
    internal val scope: String,
    internal val token: String,
    internal val lane: RecoveryQueueLane,
) {
    internal val binding get() = mapOf("pool" to scope, "inv" to invocationId, "attempt" to attempt,
        "token" to token, "lane" to lane.name, "grant" to leaseUntilMillis)
}

internal const val WORKER_BINDING = """
    scope=:pool AND invocation_id=:inv AND attempt=:attempt AND token=CAST(:token AS uuid)
    AND lane=:lane AND lease_until_ms=:grant
"""

/**
 * V015 capacity for all cooperating runtimes on one authoritative PostgreSQL writer. Use the same
 * trusted [scope] across replicas, caller scopes and workflows sharing a pool. Pending reservations
 * and active transport leases have separate physical bounds and recovery reserves.
 */
class SerialSagaCapacity(
    private val scope: String,
    private val pending: SerialSagaCapacityLimits,
    private val workers: SerialSagaCapacityLimits,
) {
    init { require(scope.length in 1..128 && '\u0000' !in scope) }

    private val key = mapOf("scope" to scope)
    private data class Pool(val scope: String)
    private data class ProfileCheck(val scope: String, val pending: SerialSagaCapacityLimits,
        val workers: SerialSagaCapacityLimits)

    private class Slots {
        private val lock = Mutex()
        private val reservations = mutableMapOf<String, String?>()
        private val leases = mutableMapOf<String, String?>()

        suspend fun pending(id: String, lane: RecoveryQueueLane?) = lock.withLock {
            reservations[id] = lane?.name
        }

        suspend fun worker(id: String, permit: SerialSagaWorkerPermit?) = lock.withLock {
            leases[id] = permit?.run { "${lane.name}:$attempt:$leaseUntilMillis:$token" }
        }

        suspend fun verify(tx: DbContext, scope: String) {
            suspend fun compare(expected: Map<String, String?>, table: String, value: String) {
                if (expected.isEmpty()) return
                val slots = JsonObject(expected.mapValues { JsonPrimitive(it.value) })
                check(tx.fetchAll("""
                    SELECT 1 FROM jsonb_each_text(CAST(:slots AS jsonb)) AS e(id,expected)
                    LEFT JOIN $table s ON s.scope=:scope AND s.invocation_id=e.id
                    WHERE ($value) IS DISTINCT FROM e.expected LIMIT 1
                """.trimIndent(), mapOf("slots" to slots.toString(), "scope" to scope)).isEmpty()) {
                    "Serial Saga capacity changed before commit"
                }
            }
            compare(reservations, PENDING, "s.lane")
            compare(leases, WORKER, "s.lane||':'||s.attempt||':'||s.lease_until_ms||':'||s.token")
        }
    }

    @OptIn(DbTransactionBridgeApi::class)
    private suspend fun slots(tx: DbContext) = tx.transactionVerificationState(Pool(scope), ::Slots) {
        tx.flushSagaWrites()
        it.verify(tx, scope)
    }
    internal val poolKey get() = scope
    private val limits = mapOf(
        "pl" to pending.physical, "pc" to pending.compensationReserve, "pr" to pending.resultReserve,
        "wl" to workers.physical, "wc" to workers.compensationReserve, "wr" to workers.resultReserve,
    )

    /**
     * Enter an existing READ COMMITTED write transaction before taking any Saga locks. The
     * database lock and local wait caps last through commit/rollback. Never perform external I/O under it.
     * Let gate failures and pending denials escape the transaction before retrying.
     */
    @OptIn(DbTransactionBridgeApi::class, InternalNetonApi::class)
    suspend fun <T> withGate(tx: DbContext, block: suspend Gate.() -> T): T {
        val context = currentCoroutineContext()
        context.ensureActive()
        val identity = checkNotNull(tx.transactionIdentity()) { "Serial Saga capacity requires an active transaction" }
        bind(tx)
        val gate = Gate(tx, identity, context[Job])
        return try {
            gate.block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            context.ensureActive()
            if (failure.isPostgresLockUnavailable()) throw RecoveryQueueGateBusy(failure)
            throw failure
        } finally {
            gate.close()
        }
    }

    inner class Gate internal constructor(private val tx: DbContext, private val identity: Any, private val owner: Job?) {
        private var open = true
        internal fun close() { open = false }

        @OptIn(DbTransactionBridgeApi::class)
        private suspend fun <T> mutate(block: suspend Slots.() -> T): T = try {
            slots(tx).block()
        } catch (failure: Throwable) {
            tx.markTransactionRollbackOnly(failure)
            throw failure
        }

        /** Persist with the new intent. The same identity/lane is idempotent for restore. */
        suspend fun reservePending(invocationId: String, lane: RecoveryQueueLane) {
            val args = invocationKey(invocationId)
            val existing = pendingLane(invocationId)
            if (existing != null) {
                check(existing == lane) { "Serial Saga pending reservation lane changed" }
                slots(tx).pending(invocationId, lane)
                return
            }
            pause(pending, usage(tx, PENDING), lane)?.let { throw SerialSagaPendingCapacityPaused(lane, it) }
            mutate {
                check(tx.execute("""
                    INSERT INTO ns_serial_saga_pending_capacity(scope,invocation_id,lane)
                    VALUES (:scope,:inv,:lane)
                """.trimIndent(), args + ("lane" to lane.name)) == 1L)
                check(pendingLane(invocationId) == lane) { "Serial Saga pending reservation changed" }
                pending(invocationId, lane)
            }
        }

        suspend fun pendingLane(invocationId: String): RecoveryQueueLane? =
            tx.fetchAll("SELECT lane FROM $PENDING WHERE scope=:scope AND invocation_id=:inv",
                invocationKey(invocationId)).singleOrNull()?.let { RecoveryQueueLane.valueOf(it.string("lane")) }

        /** Free on first claim or when an unclaimed intent ceases to be runnable. */
        suspend fun releasePending(invocationId: String): Boolean = releasePending(invocationId, null)

        internal suspend fun releasePending(invocationId: String, lane: RecoveryQueueLane?): Boolean {
            val args = invocationKey(invocationId)
            val held = tx.fetchAll("SELECT lane FROM $PENDING WHERE scope=:scope AND invocation_id=:inv FOR UPDATE",
                args).singleOrNull()?.string("lane") ?: return false
            if (lane != null && held != lane.name) return false
            mutate {
                check(tx.execute("DELETE FROM $PENDING WHERE scope=:scope AND invocation_id=:inv AND lane=:lane",
                    args + ("lane" to held)) == 1L) { "Serial Saga pending release suppressed" }
                pending(invocationId, null)
            }
            return true
        }

        /** Use before candidate selection so a full normal lane cannot hide recovery work. */
        suspend fun availableWorkerLanes(): Set<RecoveryQueueLane> {
            reapExpired()
            val current = usage(tx, WORKER)
            return RecoveryQueueLane.entries.filterTo(mutableSetOf()) { pause(workers, current, it) == null }
        }

        /**
         * Acquire with the claim, using the same DB-clock deadline and next attempt as the
         * invocation lease. Null means unavailable; do not increment attempt or dispatch.
         */
        suspend fun tryAcquireWorker(invocationId: String, attempt: Int, lane: RecoveryQueueLane,
            leaseUntilMillis: Long): SerialSagaWorkerPermit? {
            val args = invocationKey(invocationId)
            require(attempt > 0 && leaseUntilMillis > 0)
            reapExpired()
            if (pause(workers, usage(tx, WORKER), lane) != null) return null
            val token = tx.fetchAll("""
                SELECT gen_random_uuid()::text AS token WHERE :lease > $CLOCK
                  AND NOT EXISTS (SELECT 1 FROM $WORKER WHERE scope=:scope AND invocation_id=:inv)
            """.trimIndent(), args + ("lease" to leaseUntilMillis)).singleOrNull()?.string("token") ?: return null
            val permit = SerialSagaWorkerPermit(invocationId, attempt, leaseUntilMillis, scope, token, lane)
            mutate {
                check(tx.execute("""
                    INSERT INTO ns_serial_saga_worker_capacity(scope,invocation_id,lane,attempt,lease_until_ms,token)
                    SELECT :pool,:inv,:lane,:attempt,:grant,CAST(:token AS uuid) WHERE :grant > $CLOCK
                """.trimIndent(), permit.binding) == 1L) { "Serial Saga worker reservation suppressed or expired" }
                check(tx.fetchAll("SELECT 1 FROM $WORKER WHERE $WORKER_BINDING", permit.binding).size == 1) {
                    "Serial Saga worker reservation changed"
                }
                worker(invocationId, permit)
            }
            return permit
        }

        /** Called after transport returns, including a stale finish; never remove a newer lease. */
        suspend fun releaseWorker(permit: SerialSagaWorkerPermit): Boolean {
            requireOwner()
            require(permit.scope == scope)
            // Even a zero-row DELETE runs statement triggers. A stale owner must issue no DML.
            if (tx.fetchAll("SELECT 1 FROM $WORKER WHERE $WORKER_BINDING FOR UPDATE", permit.binding).isEmpty())
                return false
            mutate {
                check(tx.execute("DELETE FROM $WORKER WHERE $WORKER_BINDING", permit.binding) == 1L) {
                    "Serial Saga worker release suppressed"
                }
                worker(permit.invocationId, null)
            }
            return true
        }

        /** Migration must not copy a live transport permit to another writer. */
        suspend fun hasLiveWorker(invocationId: String): Boolean =
            tx.fetchAll("""
                SELECT 1 FROM ns_serial_saga_worker_capacity
                WHERE scope=:scope AND invocation_id=:inv AND lease_until_ms > $CLOCK
            """.trimIndent(), invocationKey(invocationId)).isNotEmpty()

        @OptIn(DbTransactionBridgeApi::class)
        private suspend fun requireOwner() {
            val context = currentCoroutineContext()
            context.ensureActive()
            check(open && context[Job] === owner && tx.transactionIdentity() === identity) {
                "Serial Saga capacity requires its owning coroutine and active transaction"
            }
        }

        private suspend fun invocationKey(id: String): Map<String, String> {
            requireOwner()
            require(id.length in 1..256 && '\u0000' !in id)
            return key + ("inv" to id)
        }

        private suspend fun reapExpired() {
            requireOwner()
            val expired = tx.fetchAll("""
                WITH cutoff AS MATERIALIZED (SELECT $CLOCK AS ms)
                SELECT invocation_id,ms FROM $WORKER,cutoff
                WHERE scope=:scope AND lease_until_ms <= ms FOR UPDATE OF $WORKER
            """.trimIndent(), key)
            if (expired.isEmpty()) return
            mutate {
                val count = tx.execute("DELETE FROM $WORKER WHERE scope=:scope AND lease_until_ms <= :cutoff",
                    key + ("cutoff" to expired.first().long("ms")))
                check(count == expired.size.toLong()) { "Serial Saga expired worker release suppressed" }
                for (row in expired) worker(row.string("invocation_id"), null)
            }
        }

    }

    private suspend fun usage(tx: DbContext, table: String): RecoveryQueueUsage {
        val row = tx.fetchAll("""
            SELECT (count(*) FILTER (WHERE lane='NORMAL'))::int AS normal,
                   (count(*) FILTER (WHERE lane='COMPENSATION'))::int AS compensation,
                   (count(*) FILTER (WHERE lane='RESULT'))::int AS result
            FROM $table WHERE scope=:scope
        """.trimIndent(), key).single()
        return RecoveryQueueUsage(row.int("normal"), row.int("compensation"), row.int("result"))
    }

    @OptIn(InternalNetonApi::class, DbTransactionBridgeApi::class)
    private suspend fun bind(tx: DbContext) {
        check(tx.dialect is PostgresDialect && tx.inTransaction())
        // Restoring an unlimited timeout after admission lets a blocked checkpoint starve the entire pool.
        tx.limitSerialSagaWaits(2000, 10000)
        check(tx.fetchAll("SELECT current_setting('transaction_isolation') AS level").single()
            .string("level") == "read committed") { "Serial Saga capacity requires READ COMMITTED" }
        try {
            tx.fetchAll("""
                SELECT pg_advisory_xact_lock(hashtextextended('neton-saga:serial-capacity:'||:scope,0))::text AS locked
            """.trimIndent(), key)
            val readProfile = """
                SELECT pending_limit,pending_compensation,pending_result,worker_limit,worker_compensation,worker_result
                FROM ns_serial_saga_capacity_profile WHERE scope=:scope FOR SHARE
            """.trimIndent()
            suspend fun matches() = tx.fetchAll(readProfile, key).singleOrNull()?.let { pinned ->
                pinned.int("pending_limit") == pending.physical &&
                    pinned.int("pending_compensation") == pending.compensationReserve &&
                    pinned.int("pending_result") == pending.resultReserve &&
                    pinned.int("worker_limit") == workers.physical &&
                    pinned.int("worker_compensation") == workers.compensationReserve &&
                    pinned.int("worker_result") == workers.resultReserve
            }
            val existing = matches()
            if (existing == false) throw SerialSagaCapacityProfileMismatch()
            if (existing == null) {
                val inserted = tx.execute("""
                    INSERT INTO ns_serial_saga_capacity_profile
                        (scope,pending_limit,pending_compensation,pending_result,worker_limit,worker_compensation,worker_result)
                    VALUES (:scope,:pl,:pc,:pr,:wl,:wc,:wr)
                """.trimIndent(), key + limits)
                if (inserted != 1L || matches() != true) {
                    val failure = SerialSagaCapacityProfileMismatch()
                    tx.markTransactionRollbackOnly(failure)
                    throw failure
                }
            }
            // Deferred writes may consume another invocation's reserve. Scan each pool once per transaction.
            tx.transactionVerificationState(ProfileCheck(scope, pending, workers), { Unit }) {
                tx.flushSagaWrites()
                if (matches() != true || !pending.policy.preservesReserves(usage(tx, PENDING)) ||
                    !workers.policy.preservesReserves(usage(tx, WORKER))) throw SerialSagaCapacityProfileMismatch()
            }
        } catch (failure: Exception) {
            if (failure.isPostgresLockUnavailable()) throw RecoveryQueueGateBusy(failure)
            throw failure
        }
    }

    private fun pause(limits: SerialSagaCapacityLimits, usage: RecoveryQueueUsage, lane: RecoveryQueueLane) =
        limits.policy.admit(lane, usage.normal, usage.compensation, usage.result)

    private companion object {
        const val PENDING = "ns_serial_saga_pending_capacity"
        const val WORKER = "ns_serial_saga_worker_capacity"
        const val CLOCK = "floor(extract(epoch FROM clock_timestamp())*1000)::bigint"
    }
}

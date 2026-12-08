package neton.saga

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

enum class RecoveryQueueLane { NORMAL, COMPENSATION, RESULT }

enum class RecoveryQueuePause { NORMAL_LIMIT, LANE_RESERVATION, PHYSICAL_BOUND, PROFILE_MISMATCH, GATE_BUSY }

/** PostgreSQL has aborted the transaction. Roll it back before retrying admission. */
class RecoveryQueueGateBusy(cause: Throwable) : IllegalStateException("Recovery queue gate is busy", cause)

/**
 * Pending durable rows, not bytes or available disk space. Each recovery lane can
 * borrow spare slots except for the other lane's minimum. Admission and insertion
 * must share a transaction serialized with every other producer for that queue.
 */
class RecoveryQueueProfile(
    private val physical: Int,
    private val compensationReserve: Int,
    private val resultReserve: Int,
) {
    init {
        require(compensationReserve > 0 && resultReserve > 0 &&
            physical.toLong() > compensationReserve.toLong() + resultReserve)
    }

    /** A null result authorizes exactly one pending row. */
    fun admit(lane: RecoveryQueueLane, normal: Int, compensation: Int, result: Int): RecoveryQueuePause? {
        require(normal >= 0 && compensation >= 0 && result >= 0)
        val free = physical.toLong() - normal - compensation - result
        if (free <= 0) return RecoveryQueuePause.PHYSICAL_BOUND
        val missingCompensation = (compensationReserve - compensation).coerceAtLeast(0)
        val missingResult = (resultReserve - result).coerceAtLeast(0)
        val reserved = when (lane) {
            RecoveryQueueLane.NORMAL -> missingCompensation.toLong() + missingResult
            RecoveryQueueLane.COMPENSATION -> missingResult.toLong()
            RecoveryQueueLane.RESULT -> missingCompensation.toLong()
        }
        return if (free > reserved) null else if (lane == RecoveryQueueLane.NORMAL)
            RecoveryQueuePause.NORMAL_LIMIT else RecoveryQueuePause.LANE_RESERVATION
    }
}

/**
 * PostgreSQL V010 admission gate for one application queue. Every producer must enter it in
 * its own write transaction before counting and inserting pending rows. Do not do I/O there.
 */
class PostgresRecoveryQueueGate(private val scope: String, private val physical: Int,
    private val compensationReserve: Int, private val resultReserve: Int) {
    init {
        require(scope.length in 1..128 && '\u0000' !in scope)
        require(compensationReserve > 0 && resultReserve > 0 && physical.toLong() > compensationReserve.toLong() + resultReserve)
    }

    /** Binds on first committed use. Propagate [RecoveryQueueGateBusy] out of the owner transaction. */
    @OptIn(InternalNetonApi::class)
    suspend fun enter(tx: DbContext): Boolean {
        check(tx.dialect is PostgresDialect && tx.inTransaction())
        val key = mapOf("scope" to scope)
        val timing = tx.fetchAll("""
            SELECT setting AS previous, current_setting('transaction_isolation') AS level,
                   CASE WHEN setting::integer NOT BETWEEN 1 AND 2000 THEN set_config('lock_timeout','2s',true) END AS capped
            FROM pg_settings WHERE name='lock_timeout'
        """.trimIndent()).single()
        check(timing.string("level") == "read committed") { "Queue admission requires a fresh snapshot after the capacity lock" }
        val matches = try {
            tx.fetchAll("SELECT pg_advisory_xact_lock(hashtextextended('neton-saga:recovery-queue:'||:scope,0))::text AS locked", key)
            val pinned = tx.fetchAll("""
                SELECT physical_limit,compensation_reserve,result_reserve FROM ns_recovery_queue_profile WHERE scope=:scope
            """.trimIndent(), key).singleOrNull()
            if (pinned != null) {
                pinned.int("physical_limit") == physical && pinned.int("compensation_reserve") == compensationReserve &&
                    pinned.int("result_reserve") == resultReserve
            } else {
                check(tx.execute("""
                    INSERT INTO ns_recovery_queue_profile(scope,physical_limit,compensation_reserve,result_reserve)
                    VALUES (:scope,:physical,:compensation,:result)
                """.trimIndent(), key + mapOf("physical" to physical, "compensation" to compensationReserve, "result" to resultReserve)) == 1L)
                true
            }
        } catch (failure: Exception) {
            if (failure.isPostgresLockUnavailable()) throw RecoveryQueueGateBusy(failure)
            throw failure
        }
        // Keep capacity-profile lock waits bounded, but do not change the subsequent business SQL's timeout.
        if (timing.stringOrNull("capped") != null) {
            tx.fetchAll("SELECT set_config('lock_timeout',:previous,true)", mapOf("previous" to timing.string("previous")))
        }
        return matches
    }
}

/**
 * Round robin across nonempty lanes, then keyset round robin within each lane.
 * The selector must wrap when there is no eligible key strictly after the cursor.
 * The lock covers selection only, never execution or external I/O.
 */
class RecoveryQueueTurn {
    private val mutex = Mutex()
    private val lanes = RecoveryQueueLane.entries
    private val cursors = arrayOfNulls<String>(lanes.size)
    private var next = 0

    suspend fun select(find: suspend (RecoveryQueueLane, String?) -> String?): String? = mutex.withLock {
        for (offset in lanes.indices) {
            val index = (next + offset) % lanes.size
            val key = find(lanes[index], cursors[index]) ?: continue
            cursors[index] = key
            next = (index + 1) % lanes.size
            return@withLock key
        }
        null
    }
}

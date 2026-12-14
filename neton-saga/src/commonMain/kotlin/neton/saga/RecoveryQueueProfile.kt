package neton.saga

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.markTransactionRollbackOnly
import neton.database.api.verifyTransactionBeforeCommit
import neton.database.sql.PostgresDialect

enum class RecoveryQueueLane { NORMAL, COMPENSATION, RESULT }

enum class RecoveryQueuePause { NORMAL_LIMIT, LANE_RESERVATION, PHYSICAL_BOUND, PROFILE_MISMATCH, GATE_BUSY }

data class RecoveryQueueUsage(val normal: Int, val compensation: Int, val result: Int) {
    init { require(normal >= 0 && compensation >= 0 && result >= 0) }
}

data class RecoveryQueueDenial(val lane: RecoveryQueueLane, val reason: RecoveryQueuePause)

/** PostgreSQL has aborted the transaction. Roll it back before retrying admission. */
class RecoveryQueueGateBusy(cause: Throwable) : IllegalStateException("Recovery queue gate is busy", cause)

/** The pinned limits or final queue occupancy no longer match the admitted profile. */
class RecoveryQueueProfileMismatch : IllegalStateException("Recovery queue profile mismatch before commit")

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

    internal fun preservesReserves(usage: RecoveryQueueUsage): Boolean =
        usage.normal.toLong() + maxOf(usage.compensation, compensationReserve) +
            maxOf(usage.result, resultReserve) <= physical

    internal fun checkBatch(lanes: List<RecoveryQueueLane>, usage: RecoveryQueueUsage): RecoveryQueueDenial? {
        val counts = intArrayOf(usage.normal, usage.compensation, usage.result)
        for (lane in lanes) {
            val pause = admit(lane, counts[0], counts[1], counts[2])
            if (pause != null) return RecoveryQueueDenial(lane, pause)
            counts[lane.ordinal]++
        }
        return null
    }
}

/**
 * PostgreSQL V010 admission gate for one application queue. Every producer must enter it in
 * its own write transaction before counting and inserting pending rows. Do not do I/O there.
 */
class PostgresRecoveryQueueGate(private val scope: String, private val physical: Int,
    private val compensationReserve: Int, private val resultReserve: Int) {
    private val profile = RecoveryQueueProfile(physical, compensationReserve, resultReserve)

    init { require(scope.length in 1..128 && '\u0000' !in scope) }

    /** Check even when resuming an existing queue entry that needs no new admission.
     * Restore targets must remain offline until quarantine is committed. */
    suspend fun requireLiveDispatch(db: DbContext) {
        check(!db.inTransaction())
        db.transaction { requireSerialSagaLiveRestoreBoundary() }
    }

    /**
     * Checks the whole batch under the transaction gate. [pending] counts pending rows in the
     * same queue/transaction, scanning up to the supplied limit (one extra row at commit).
     * It must be repeatable and read only. Null authorizes this
     * batch to be written once, in [tx] before it commits; it does not create a durable reservation.
     * A gate-lock error aborts the owner transaction and must propagate out of it.
     */
    suspend fun checkAdmission(tx: DbContext, lanes: List<RecoveryQueueLane>,
        pending: suspend DbContext.(limit: Int) -> RecoveryQueueUsage): RecoveryQueueDenial? {
        if (lanes.isEmpty()) return null
        return admitAndWrite(tx, lanes, pending) {}
    }

    /**
     * Count and insert a nonempty pending batch under the same bounded lock wait.
     * [write] runs once on admission, never on denial. Use only local queue SQL and
     * propagate failures out of the owner transaction; the gate lasts until commit.
     * The repeatable [pending] query runs again after deferred writes, before commit.
     */
    @OptIn(DbTransactionBridgeApi::class)
    suspend fun admitAndWrite(tx: DbContext, lanes: List<RecoveryQueueLane>,
        pending: suspend DbContext.(limit: Int) -> RecoveryQueueUsage,
        write: suspend DbContext.() -> Unit): RecoveryQueueDenial? {
        val first = lanes.first()
        return withBoundedLockWait(tx) {
            if (!bindProfile()) RecoveryQueueDenial(first, RecoveryQueuePause.PROFILE_MISMATCH)
            else {
                val denial = profile.checkBatch(lanes, pending(physical))
                if (denial == null) {
                    try {
                        write()
                        verifyTransactionBeforeCommit {
                            withBoundedLockWait(tx) {
                                flushSagaWrites()
                                // A saturated count at the physical limit cannot distinguish overflow.
                                val bound = if (physical == Int.MAX_VALUE) physical else physical + 1
                                val final = pending(bound)
                                if (!profile.preservesReserves(final) ||
                                    final.normal.toLong() + final.compensation + final.result >= bound)
                                    throw RecoveryQueueProfileMismatch()
                            }
                        }
                    } catch (failure: Throwable) {
                        markTransactionRollbackOnly(failure)
                        throw failure
                    }
                }
                denial
            }
        }
    }

    /** Binds on first committed use. Propagate [RecoveryQueueGateBusy] out of the owner transaction. */
    suspend fun enter(tx: DbContext): Boolean = withBoundedLockWait(tx) { bindProfile() }

    @OptIn(InternalNetonApi::class)
    private suspend fun <T> withBoundedLockWait(tx: DbContext, block: suspend DbContext.() -> T): T {
        check(tx.dialect is PostgresDialect && tx.inTransaction())
        tx.requireSerialSagaLiveRestoreBoundary()
        val timing = tx.fetchAll("""
            SELECT setting AS previous, current_setting('transaction_isolation') AS level,
                   CASE WHEN setting::integer NOT BETWEEN 1 AND 2000 THEN set_config('lock_timeout','2s',true) END AS capped
            FROM pg_settings WHERE name='lock_timeout'
        """.trimIndent()).single()
        check(timing.string("level") == "read committed") { "Queue admission requires a fresh snapshot after the capacity lock" }
        val result = try {
            tx.block()
        } catch (failure: Exception) {
            if (failure.isPostgresLockUnavailable()) throw RecoveryQueueGateBusy(failure)
            throw failure
        }
        // Admission is bounded, but subsequent business SQL retains its original timeout.
        if (timing.stringOrNull("capped") != null) {
            tx.fetchAll("SELECT set_config('lock_timeout',:previous,true)", mapOf("previous" to timing.string("previous")))
        }
        return result
    }

    @OptIn(DbTransactionBridgeApi::class)
    private suspend fun DbContext.bindProfile(): Boolean {
        val key = mapOf("scope" to scope)
        fetchAll("SELECT pg_advisory_xact_lock(hashtextextended('neton-saga:recovery-queue:'||:scope,0))::text AS locked", key)
        suspend fun matches() = fetchAll("""
            SELECT physical_limit,compensation_reserve,result_reserve FROM ns_recovery_queue_profile WHERE scope=:scope FOR SHARE
        """.trimIndent(), key).singleOrNull()?.let { pinned ->
            pinned.int("physical_limit") == physical && pinned.int("compensation_reserve") == compensationReserve &&
                pinned.int("result_reserve") == resultReserve
        }
        suspend fun pin(): Boolean {
            verifyTransactionBeforeCommit {
                flushSagaWrites()
                if (matches() != true) throw RecoveryQueueProfileMismatch()
            }
            return true
        }
        matches()?.let { return it && pin() }
        val inserted = execute("""
            INSERT INTO ns_recovery_queue_profile(scope,physical_limit,compensation_reserve,result_reserve)
            VALUES (:scope,:physical,:compensation,:result)
        """.trimIndent(), key + mapOf("physical" to physical, "compensation" to compensationReserve, "result" to resultReserve))
        if (inserted == 1L && matches() == true) return pin()
        // A caller can handle a denial locally. Never commit a failed first binding or its trigger effects.
        markTransactionRollbackOnly(IllegalStateException("Recovery queue profile was not persisted as requested"))
        return false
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

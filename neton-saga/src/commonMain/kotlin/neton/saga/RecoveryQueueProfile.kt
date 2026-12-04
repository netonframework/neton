package neton.saga

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class RecoveryQueueLane { NORMAL, COMPENSATION, RESULT }

enum class RecoveryQueuePause { NORMAL_LIMIT, LANE_RESERVATION, PHYSICAL_BOUND }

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

package neton.saga

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecoveryQueueProfileTest {
    @Test
    fun finalInventoryProtectsBothReservesAndAllowsBorrowingSpareCapacity() {
        val profile = RecoveryQueueProfile(6, 2, 1)
        assertTrue(profile.preservesReserves(RecoveryQueueUsage(3, 0, 0)))
        assertTrue(profile.preservesReserves(RecoveryQueueUsage(1, 4, 1)))
        assertTrue(profile.preservesReserves(RecoveryQueueUsage(1, 2, 3)))
        assertFalse(profile.preservesReserves(RecoveryQueueUsage(4, 0, 0)))
        assertFalse(profile.preservesReserves(RecoveryQueueUsage(1, 5, 0)))
        assertFalse(profile.preservesReserves(RecoveryQueueUsage(1, 1, 4)))
        assertFalse(profile.preservesReserves(RecoveryQueueUsage(Int.MAX_VALUE, 1, 1)))
    }

    @Test
    fun bothRecoveryLanesKeepSlotsWhenNormalAdmissionStops() {
        val profile = RecoveryQueueProfile(4, 1, 1)
        val (normal, compensation, result) = RecoveryQueueLane.entries
        assertEquals(RecoveryQueuePause.NORMAL_LIMIT, profile.admit(normal, 2, 0, 0))
        assertNull(profile.admit(compensation, 2, 0, 0))
        assertEquals(RecoveryQueuePause.LANE_RESERVATION, profile.admit(compensation, 2, 1, 0))
        assertNull(profile.admit(result, 2, 1, 0))
        assertEquals(RecoveryQueuePause.LANE_RESERVATION, profile.admit(result, 2, 0, 1))
        assertNull(profile.admit(compensation, 2, 0, 1))
        for (lane in RecoveryQueueLane.entries)
            assertEquals(RecoveryQueuePause.PHYSICAL_BOUND, profile.admit(lane, 2, 1, 1))
        assertNull(profile.admit(result, 1, 1, 1))
    }

    @Test
    fun batchChecksAllSlotsAndDoesNotMutateTheObservedUsage() {
        val profile = RecoveryQueueProfile(4, 1, 1)
        val (normal, compensation, result) = RecoveryQueueLane.entries
        val usage = RecoveryQueueUsage(2, 0, 0)
        assertEquals(RecoveryQueueDenial(compensation, RecoveryQueuePause.LANE_RESERVATION),
            profile.checkBatch(listOf(compensation, compensation), usage))
        assertEquals(RecoveryQueueDenial(normal, RecoveryQueuePause.PHYSICAL_BOUND),
            profile.checkBatch(listOf(compensation, result, normal), usage))
        assertNull(profile.checkBatch(listOf(compensation, result), usage))
        assertNull(profile.checkBatch(listOf(result, compensation), usage))
    }

    @Test
    fun failingLowKeyAndContinuouslyBusyLanesDoNotStarveOtherWork() = runBlocking {
        val selector = RecoveryQueueTurn()
        val eligible = mapOf(
            RecoveryQueueLane.NORMAL to listOf("n1", "n2"),
            RecoveryQueueLane.COMPENSATION to listOf("c1", "c2"),
            RecoveryQueueLane.RESULT to listOf("r1"),
        )
        suspend fun next() = selector.select { lane, after ->
            val keys = eligible.getValue(lane)
            keys.firstOrNull { after == null || it > after } ?: keys.firstOrNull()
        }
        // Every key stays in the queue, as it would after a lost ACK.
        assertEquals(listOf("n1", "c1", "r1", "n2", "c2", "r1", "n1"), List(7) { next() })
        assertEquals("n3", selector.select { lane, _ -> "n3".takeIf { lane == RecoveryQueueLane.NORMAL } })
        assertNull(selector.select { _, _ -> null })
    }
}

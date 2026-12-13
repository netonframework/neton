package neton.redis.lock

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class OwnedLockTest {
    @Test fun cleanupSurvivesCancellationAndPreservesPrimaryFailure() = runTest {
        var releases = 0
        val lock = object : DistributedLock {
            override val key = "k"
            override val token = "t"
            override suspend fun release(): Boolean {
                yield()
                releases++
                return false
            }
        }
        val entered = CompletableDeferred<Unit>()
        val job = launch {
            lock.useOwned { entered.complete(Unit); awaitCancellation() }
        }
        entered.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, releases)
        val primary = assertFailsWith<IllegalArgumentException> {
            lock.useOwned { throw IllegalArgumentException("business") }
        }
        assertIs<IllegalStateException>(primary.suppressedExceptions.single())
        assertFailsWith<IllegalStateException> { lock.useOwned { Unit } }
        assertEquals(3, releases)
    }
}

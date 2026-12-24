package neton.http.conformance

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.*

internal suspend fun assertReleasedAfterDisconnect(
    finalized: () -> Boolean,
    inFlight: () -> Int,
    reservedBytes: () -> Long,
    timeoutMs: Long = 5_000,
) {
    val released = withTimeoutOrNull(timeoutMs) {
        while (!finalized() || inFlight() != 0 || reservedBytes() != 0L) delay(1)
        true
    }
    if (released != true) fail("disconnect cleanup: finalized=${finalized()}, inFlight=${inFlight()}, bytes=${reservedBytes()}")
}

class CancellationConformanceTest {
    @Test fun rejectsLostCancellationAndLeakedResources() = runBlocking {
        suspend fun reject(done: Boolean, count: Int, bytes: Long, reason: String) {
            val failure = assertFailsWith<AssertionError> {
                assertReleasedAfterDisconnect({ done }, { count }, { bytes }, 20)
            }
            assertContains(failure.message.orEmpty(), reason)
        }
        reject(false, 0, 0, "finalized=false")
        reject(true, 1, 0, "inFlight=1")
        reject(true, 0, 512, "bytes=512")
    }
}

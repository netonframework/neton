package neton.websocket

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class AuthorizationFreshnessTest {
    @Test fun cacheHitsKeepOriginalDeadlineAndUseEachConnectionsStalenessWindow() {
        val observation = AuthorizationFreshness(10.seconds, 40.seconds, 25.seconds)
        assertEquals(45.seconds, observation.deadline(20.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
        assertEquals(45.seconds, observation.deadline(40.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
        assertEquals(25.seconds, observation.deadline(20.seconds, 40.seconds, 80.seconds, 90.seconds, 85.seconds))
        assertNull(observation.deadline(45.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
    }

    @Test fun slowAuthorityResponseCannotReopenAnExpiredWindow() {
        val observation = AuthorizationFreshness(10.seconds, 5.seconds, Duration.ZERO)
        assertEquals(15.seconds, observation.deadline(14.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
        assertNull(observation.deadline(15.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
        assertNull(observation.deadline(16.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
        assertNull(observation.deadline(9.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
    }

    @Test fun oneAuthorityReadCannotExtendIndividualCredentialOrSessionDeadlines() {
        val observation = AuthorizationFreshness(10.seconds, 60.seconds, Duration.ZERO)
        assertEquals(22.seconds, observation.deadline(20.seconds, 60.seconds, 22.seconds, 40.seconds, 30.seconds))
        assertEquals(30.seconds, observation.deadline(20.seconds, 60.seconds, 60.seconds, 40.seconds, 30.seconds))
        assertEquals(40.seconds, observation.deadline(20.seconds, 60.seconds, 60.seconds, 40.seconds, 50.seconds))
        assertNull(observation.deadline(22.seconds, 60.seconds, 22.seconds, 40.seconds, 50.seconds))
    }

    @Test fun invalidOrAlreadyStaleAuthorityEvidenceFailsClosed() {
        for ((remaining, age) in listOf(
            Duration.INFINITE to Duration.ZERO,
            (-1).seconds to Duration.ZERO,
            60.seconds to Duration.INFINITE,
            60.seconds to (-1).seconds,
            60.seconds to 60.seconds,
        )) {
            val observation = AuthorizationFreshness(10.seconds, remaining, age)
            assertNull(observation.deadline(10.seconds, 60.seconds, 80.seconds, 90.seconds, 85.seconds))
        }
    }
}

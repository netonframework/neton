package neton.websocket

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** All deadlines and timestamps use the same local monotonic origin, including across cache users. */
internal data class AuthorizationFreshness(
    val checkedFrom: Duration,
    val authorityRemaining: Duration,
    val authorityAgeUpperBound: Duration,
) {
    /** A cache hit must reuse this observation, not rebase it to the time of the hit. */
    fun deadline(
        now: Duration,
        maxStaleness: Duration,
        credentialDeadline: Duration,
        absoluteDeadline: Duration,
        confirmedIdleDeadline: Duration,
    ): Duration? {
        if (!checkedFrom.isFinite() || !now.isFinite() || now < checkedFrom ||
            !authorityRemaining.isFinite() || authorityRemaining < Duration.ZERO ||
            !authorityAgeUpperBound.isFinite() || authorityAgeUpperBound < Duration.ZERO ||
            !maxStaleness.isFinite() || maxStaleness <= Duration.ZERO
        ) return null

        val remaining = minOf(authorityRemaining, maxStaleness - authorityAgeUpperBound)
        if (remaining <= Duration.ZERO) return null
        val freshnessDeadline = checkedFrom + remaining
        if (!freshnessDeadline.isFinite()) return null
        val deadline = minOf(freshnessDeadline, credentialDeadline, absoluteDeadline, confirmedIdleDeadline)
        return deadline.takeIf { it > now }
    }
}

internal fun authorizationRecheckAt(now: Duration, deadline: Duration, hard: Duration): Duration =
    if (deadline == hard) minOf(deadline, now + 30.seconds)
    else minOf(deadline, now + minOf((deadline - now) / 2, 30.seconds).coerceAtLeast(1.milliseconds))

internal fun Duration.authorizationTimerMillis(): Long {
    if (this <= Duration.ZERO) return 0
    val floor = inWholeMilliseconds
    return if (this > floor.milliseconds) floor + 1 else floor
}

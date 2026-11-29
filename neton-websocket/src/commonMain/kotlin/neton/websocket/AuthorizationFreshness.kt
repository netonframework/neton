package neton.websocket

import kotlin.time.Duration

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

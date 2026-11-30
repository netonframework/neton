package neton.websocket

import neton.core.interfaces.Identity
import kotlin.time.Duration
import kotlin.time.Instant

/** Optional host bridge. Bind only from the trusted HTTP authentication result. */
fun interface WebSocketAuthorization {
    fun bind(identity: Identity): WebSocketLogin?
}

interface WebSocketLogin {
    val credentialExpiresAt: Instant
    val absoluteExpiresAt: Instant
    val sliding: Boolean get() = false

    /** Register before the first authority read. Notifications are optional and may arrive on any thread. */
    suspend fun watchInvalidation(invalidate: () -> Unit): (suspend () -> Unit)? = null

    /** First check must read authority after the call starts; later checks may report bounded cache age. */
    suspend fun check(initial: Boolean): WebSocketLoginStatus?

    /** Advance only an existing, currently valid login. Never extend the bound credential. */
    suspend fun touch(): WebSocketLoginStatus? = error("This login does not support sliding expiry")
}

/**
 * Null from the bridge means confirmed invalid; exceptions mean authority unavailable.
 * [remaining] bounds the authority's session observation; the runtime independently caps
 * it by the fixed credential and absolute login deadlines.
 */
class WebSocketLoginStatus(
    val remaining: Duration,
    val ageUpperBound: Duration,
    val idleExpiresAt: Instant,
)

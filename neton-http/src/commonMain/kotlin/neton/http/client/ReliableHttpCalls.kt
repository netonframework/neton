package neton.http.client

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class HttpCallOverloaded : IllegalStateException("Outbound operation limit reached")
class HttpAttemptOverloaded : IllegalStateException("Outbound network attempt limit reached")

/**
 * Opt-in budget for buffered calls. Admission is fail-fast, and retries hold the operation
 * slot during backoff. Only bodyless GET, HEAD and OPTIONS may be retried.
 * The caller retains ownership of [client]. Its request must issue at most one HTTP request,
 * without internal retries or redirects, and finish local cleanup before returning on cancel.
 * Streaming calls are intentionally not wrapped.
 */
class ReliableHttpCalls internal constructor(
    private val client: HttpClient,
    private val totalMillis: Long,
    private val attemptMillis: Long,
    maxInFlight: Int,
    private val maxAttempts: Int,
    private val backoffMillis: Long,
    maxInFlightAttempts: Int?,
    private val clock: TimeSource,
) {
    constructor(client: HttpClient, totalMillis: Long, attemptMillis: Long, maxInFlight: Int,
        maxAttempts: Int = 1, backoffMillis: Long = 50, maxInFlightAttempts: Int?) :
        this(client, totalMillis, attemptMillis, maxInFlight, maxAttempts, backoffMillis, maxInFlightAttempts, TimeSource.Monotonic)

    constructor(client: HttpClient, totalMillis: Long, attemptMillis: Long, maxInFlight: Int,
        maxAttempts: Int = 1, backoffMillis: Long = 50) :
        this(client, totalMillis, attemptMillis, maxInFlight, maxAttempts, backoffMillis, null)

    init {
        require(totalMillis > 0 && attemptMillis > 0)
        require(maxInFlight > 0 && maxAttempts in 1..8)
        require(backoffMillis in 0..60_000)
        require(maxInFlightAttempts == null || maxInFlightAttempts > 0)
    }

    private val operations = Semaphore(maxInFlight)
    private val networkAttempts = maxInFlightAttempts?.let { Semaphore(it) }

    suspend fun request(request: HttpClientRequest): HttpClientResponse {
        val started = clock.markNow()
        if (!operations.tryAcquire()) throw HttpCallOverloaded()
        try {
            val total = request.timeout?.requestMillis?.also { require(it > 0) }?.let { minOf(it, totalMillis) }
                ?: totalMillis
            val totalDeadline = started + total.milliseconds
            return withTimeoutOrNull(-totalDeadline.elapsedNow()) {
                val attempts = if (request.body == null && when (request.method) {
                        HttpClientMethod.Get, HttpClientMethod.Head, HttpClientMethod.Options -> true
                        else -> false
                    }) maxAttempts else 1
                for (index in 0 until attempts) {
                    val remaining = -totalDeadline.elapsedNow()
                    if (remaining <= Duration.ZERO) throw timeout("Outbound operation deadline exceeded")
                    val perAttempt = minOf(attemptMillis.milliseconds, remaining)
                    val attemptDeadline = clock.markNow() + perAttempt
                    var handedOff = false
                    val response = try {
                        withTimeoutOrNull(perAttempt) {
                            send(request, totalDeadline, attemptDeadline) { handedOff = true }
                        }
                    } catch (error: HttpClientException) {
                        if (!handedOff || error.error !is HttpClientError.Timeout || index == attempts - 1) throw error
                        null
                    }
                    if (!handedOff) throw timeout("Outbound deadline exceeded before transport handoff")
                    if (response != null) {
                        if (response.statusCode !in RETRYABLE || index == attempts - 1) return@withTimeoutOrNull response
                    } else if (index == attempts - 1) {
                        throw timeout("Outbound attempt deadline exceeded")
                    }
                    val ceiling = (backoffMillis shl index).coerceAtMost(60_000)
                    if (ceiling != 0L) delay(Random.nextLong(ceiling / 2, ceiling + 1))
                }
                error("No outbound attempts configured")
            } ?: throw timeout("Outbound operation deadline exceeded")
        } finally {
            operations.release()
        }
    }

    private suspend inline fun send(
        request: HttpClientRequest,
        totalDeadline: TimeMark,
        attemptDeadline: TimeMark,
        onHandoff: () -> Unit,
    ): HttpClientResponse {
        currentCoroutineContext().ensureActive()
        if (totalDeadline.hasPassedNow() || attemptDeadline.hasPassedNow()) {
            throw timeout("Outbound deadline exceeded before transport handoff")
        }
        val slots = networkAttempts
        if (slots != null && !slots.tryAcquire()) throw HttpAttemptOverloaded()
        try {
            if (totalDeadline.hasPassedNow() || attemptDeadline.hasPassedNow()) {
                throw timeout("Outbound deadline exceeded before transport handoff")
            }
            currentCoroutineContext().ensureActive()
            onHandoff()
            return client.request(request)
        } finally {
            slots?.release()
        }
    }

    private fun timeout(message: String) = HttpClientException(HttpClientError.Timeout(message, null))

    private companion object {
        val RETRYABLE = setOf(502, 503, 504)
    }
}

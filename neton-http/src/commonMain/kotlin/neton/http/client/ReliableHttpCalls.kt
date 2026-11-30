package neton.http.client

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

class HttpCallOverloaded : IllegalStateException("Outbound operation limit reached")

/**
 * Opt-in budget for buffered calls. Admission is fail-fast, and retries hold the operation
 * slot during backoff. Only bodyless GET, HEAD and OPTIONS may be retried.
 * The caller retains ownership of [client]. Streaming calls are intentionally not wrapped.
 */
class ReliableHttpCalls(
    private val client: HttpClient,
    private val totalMillis: Long,
    private val attemptMillis: Long,
    maxInFlight: Int,
    private val maxAttempts: Int = 1,
    private val backoffMillis: Long = 50,
) {
    init {
        require(totalMillis > 0 && attemptMillis > 0)
        require(maxInFlight > 0 && maxAttempts in 1..8)
        require(backoffMillis in 0..60_000)
    }

    private val operations = Semaphore(maxInFlight)

    suspend fun request(request: HttpClientRequest): HttpClientResponse {
        if (!operations.tryAcquire()) throw HttpCallOverloaded()
        try {
            val total = request.timeout?.requestMillis?.also { require(it > 0) }?.let { minOf(it, totalMillis) }
                ?: totalMillis
            return withTimeoutOrNull(total) {
                val attempts = if (request.body == null && when (request.method) {
                        HttpClientMethod.Get, HttpClientMethod.Head, HttpClientMethod.Options -> true
                        else -> false
                    }) maxAttempts else 1
                for (index in 0 until attempts) {
                    val response = try {
                        withTimeoutOrNull(attemptMillis) { client.request(request) }
                    } catch (error: HttpClientException) {
                        if (error.error !is HttpClientError.Timeout || index == attempts - 1) throw error
                        null
                    }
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

    private fun timeout(message: String) = HttpClientException(HttpClientError.Timeout(message, null))

    private companion object {
        val RETRYABLE = setOf(502, 503, 504)
    }
}

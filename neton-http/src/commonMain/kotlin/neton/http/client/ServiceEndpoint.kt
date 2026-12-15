package neton.http.client

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlinx.serialization.json.Json
import neton.core.http.HttpHeaders

class ServiceResponseInvalid(service: String) : IllegalArgumentException("Invalid response from $service")

/** One trusted service binding and concurrency budget per application. */
class ServiceEndpoint(
    val name: String,
    private val client: DiscoveredHttpClient,
    totalMillis: Long,
    attemptMillis: Long,
    maxInFlight: Int,
    maxAttempts: Int = 1,
    private val identity: (() -> String)? = null,
) {
    private val calls = ReliableHttpCalls(client, totalMillis, attemptMillis, maxInFlight, maxAttempts)

    suspend inline fun <reified T> get(path: String, query: List<Pair<String, String?>> = emptyList()): T =
        call(path, serializer<T>(), query)

    suspend inline fun <reified B : Any, reified T> post(path: String, body: B): T =
        call(path, serializer<T>(), jsonBody = Json.encodeToString(serializer<B>(), body))

    @PublishedApi
    internal suspend fun <T> call(
        path: String, serializer: KSerializer<T>,
        query: List<Pair<String, String?>> = emptyList(),
        jsonBody: String? = null,
    ): T {
        require(PATH.matches(path) && path.split('/').none { it == "." || it == ".." })
        val params = query.mapNotNull { (key, value) -> value?.let { encode(key) + "=" + encode(it) } }
        val url = client.origin + path + if (params.isEmpty()) "" else "?" + params.joinToString("&")
        val headers = identity?.invoke()?.let {
            require(it.isNotBlank() && it.all { c -> c in ' '..'~' })
            HttpHeaders.of("Authorization" to it)
        } ?: HttpHeaders.EMPTY
        val method = if (jsonBody == null) HttpClientMethod.Get else HttpClientMethod.Post
        val response = calls.request(HttpClientRequest(method, url, headers, jsonBody?.let { HttpClientBody.Json(it) }))
        val text = when {
            response.statusCode in 200..299 -> response.body
            response.statusCode == 404 && serializer.descriptor.isNullable -> "null"
            else -> throw HttpClientException(HttpClientError.Http(response.statusCode,
                "$name returned HTTP ${response.statusCode}", null))
        }
        return try {
            Json.decodeFromString(serializer, text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            throw ServiceResponseInvalid(name)
        }
    }

    companion object {
        private val PATH = Regex("(/([A-Za-z0-9._~-]|%[0-9A-F]{2})+)+")
        private const val HEX = "0123456789ABCDEF"

        fun segment(text: String): String {
            require(text.isNotEmpty() && text != "." && text != ".." &&
                text.none { it == '/' || it == '\\' || it == '%' || it.isISOControl() })
            return encode(text)
        }

        private fun encode(text: String) = buildString {
            for (b in text.encodeToByteArray(throwOnInvalidSequence = true)) {
                val n = b.toInt() and 255
                val c = n.toChar()
                if (c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c in "-._~") append(c)
                else append('%').append(HEX[n shr 4]).append(HEX[n and 15])
            }
        }
    }
}

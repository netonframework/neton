package neton.http.diagnostics

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import neton.core.Neton
import neton.core.annotations.InternalNetonApi
import neton.core.component.NetonComponent
import neton.core.component.NetonContext
import neton.http.client.HttpClient
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientResponse
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Correlation only. None of these identifiers confers authorization. */
class HttpTraceContext internal constructor(val traceId: String, val spanId: String, val parentSpanId: String?) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HttpTraceContext>
}

private val noHttpTrace = HttpTraceContext("", "", null)

suspend fun currentHttpTrace(): HttpTraceContext? =
    currentCoroutineContext()[HttpTraceContext]?.takeUnless { it === noHttpTrace }

/** Replace inherited correlation at a durable handoff, including records predating tracing. */
@InternalNetonApi
fun durableHttpTrace(traceId: String?, spanId: String?, parentSpanId: String?): CoroutineContext {
    if (traceId == null && spanId == null && parentSpanId == null) return noHttpTrace
    require(traceId != null && traceId.length == 32 && traceId.hex(0, 32, requireNonzero = true))
    require(spanId != null && spanId.length == 16 && spanId.hex(0, 16, requireNonzero = true))
    require(parentSpanId != null && parentSpanId.length == 16 && parentSpanId.hex(0, 16, requireNonzero = true))
    return HttpTraceContext(traceId, spanId, parentSpanId)
}

/** Use transport peer identity, not forwarded headers or application credentials, to decide ingress trust. */
fun Neton.LaunchBuilder.httpTraceContext(trustTransportPeer: (String) -> Boolean = { false }) =
    install(HttpTraceComponent(trustTransportPeer)) {}

/** Explicit opt-in for a trusted destination and a client that does not forward headers to other origins. */
suspend fun HttpClient.requestWithTraceToTrustedPeer(request: HttpClientRequest): HttpClientResponse {
    val trace = currentHttpTrace()
    var headers = request.headers
    for (name in propagationHeaders) {
        if (headers.contains(name)) headers = headers.remove(name)
    }
    if (trace == null) return this.request(if (headers === request.headers) request else request.copy(headers = headers))
    val attempt = HttpTraceContext(trace.traceId, newHex(16), trace.spanId)
    headers = headers.set("traceparent", "00-${attempt.traceId}-${attempt.spanId}-00")
    return withContext(attempt) { request(request.copy(headers = headers)) }
}

/** Resume correlation from trusted durable metadata, never from a business payload. */
suspend fun HttpClient.requestWithTraceToTrustedPeer(request: HttpClientRequest,
    traceId: String, parentSpanId: String): HttpClientResponse {
    require(traceId.length == 32 && traceId.hex(0, 32, requireNonzero = true))
    require(parentSpanId.length == 16 && parentSpanId.hex(0, 16, requireNonzero = true))
    return withContext(HttpTraceContext(traceId, parentSpanId, null)) { requestWithTraceToTrustedPeer(request) }
}

private val propagationHeaders = listOf("traceparent", "tracestate", "baggage")

internal class HttpTraceIngress(private val trust: (String) -> Boolean) {
    fun accepts(peer: String): Boolean = try { peer.isNotEmpty() && trust(peer) }
    catch (error: CancellationException) { throw error }
    catch (_: Exception) { false }
}

private class HttpTraceComponent(private val trust: (String) -> Boolean) : NetonComponent<Unit> {
    override fun defaultConfig() = Unit
    override suspend fun init(ctx: NetonContext, config: Unit) = ctx.bind(HttpTraceIngress::class, HttpTraceIngress(trust))
}

internal fun inboundTrace(headers: Map<String, List<String>>?): HttpTraceContext {
    var raw: String? = null
    if (headers != null) for ((name, values) in headers) {
        if (!name.equals("traceparent", ignoreCase = true)) continue
        if (raw != null || values.size != 1) return rootTrace()
        raw = values[0]
    }
    if (raw == null || raw.length != 55 || !raw.startsWith("00-") || raw[35] != '-' || raw[52] != '-' ||
        !raw.hex(3, 35, requireNonzero = true) || !raw.hex(36, 52, requireNonzero = true) || !raw.hex(53, 55)) return rootTrace()
    return HttpTraceContext(raw.substring(3, 35), newHex(16), raw.substring(36, 52))
}

private fun String.hex(start: Int, end: Int, requireNonzero: Boolean = false): Boolean {
    var nonzero = false
    for (i in start..<end) {
        val c = this[i]
        if (c !in '0'..'9' && c !in 'a'..'f') return false
        if (c != '0') nonzero = true
    }
    return !requireNonzero || nonzero
}

private fun rootTrace() = HttpTraceContext(newHex(32), newHex(16), null)

@OptIn(ExperimentalUuidApi::class)
private fun newHex(length: Int): String = Uuid.random().toHexString().take(length)

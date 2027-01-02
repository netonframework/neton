package neton.http.adapter

import neton.core.http.adapter.HttpServerConfig
import neton.http.diagnostics.HttpRouteDiagnostics
import neton.http.diagnostics.HttpTraceIngress
import neton.http.diagnostics.RouteDiagnosticBuffer
import neton.http.diagnostics.currentHttpTrace
import neton.http.diagnostics.inboundTrace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import neton.core.component.CorsConfig
import neton.core.component.NetonContext
import neton.core.http.ApiEnvelope
import neton.core.http.ArgsView
import neton.core.http.Cookie
import neton.core.http.HttpContext
import neton.core.http.HttpException
import neton.core.http.RawResponseException
import neton.core.http.HttpMethod
import neton.core.http.HttpRequest
import neton.core.http.HttpResponse
import neton.core.http.HttpSession
import neton.core.http.HttpStatus
import neton.core.http.JsonContent
import neton.core.http.MemoryHttpSession
import neton.core.http.MutableHeaders
import neton.core.http.NetonErrorCode
import neton.core.http.NetonErrorMessage
import neton.core.http.Parameters
import neton.core.http.SimpleCookie
import neton.core.http.UploadFiles
import neton.core.http.ValidationException
import neton.core.http.RouteCompletion
import neton.core.http.RouteCompletionObserver
import neton.core.http.RouteEndpoint
import neton.core.http.RouteInterceptor
import neton.core.http.RouteLifecycle
import neton.core.http.RouteLifecycleAttributes
import neton.core.http.RoutePhase
import neton.core.http.RouteResult
import kotlin.concurrent.atomics.AtomicInt
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import neton.core.http.httpStatusForErrorCode
import neton.core.interfaces.AccessLogEntry
import neton.core.interfaces.AccessLogWriter
import neton.core.interfaces.ConfiguredRouteGroups
import neton.core.interfaces.ErrorLogEntry
import neton.core.interfaces.ErrorLogWriter
import neton.core.interfaces.Identity
import neton.core.interfaces.RequestContext
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RateLimitGate
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteGroupMounts
import neton.core.interfaces.RouteGroupSecurityConfigs
import neton.core.interfaces.SecurityAttributes
import neton.core.interfaces.SecurityConfiguration
import neton.logging.LogContext
import neton.logging.LoggerFactory
import neton.logging.Logger
import neton.logging.LogLevel
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import neton.http.runRateLimitPreHandle
import neton.http.runSecurityPreHandle

/**
 * Immutable request snapshot owned by Kotlin. Adapters must copy borrowed engine buffers before
 * returning from their native callback.
 */
public class BufferedHttpRequest private constructor(
    public val method: String,
    public val path: String,
    public val query: String,
    private val headersProvider: () -> Map<String, List<String>>,
    /**
     * Reads one header without building the whole map, when the transport can.
     * Null falls back to scanning [headers].
     */
    private val singleHeader: ((String) -> String?)?,
    public val body: ByteArray,
    /** transport 层对端地址（无 X-Forwarded-For 时用于 remoteAddress / access log userIp）。 */
    public val remoteAddress: String = "",
    private val rawHeaders: ByteArray? = null,
    public val protocolVersion: String = "HTTP/1.1",
    public val secure: Boolean? = null,
    public val canUpgrade: Boolean = false,
) {
    public constructor(
        method: String,
        path: String,
        query: String,
        headers: Map<String, List<String>>,
        body: ByteArray,
        remoteAddress: String = "",
    ) : this(method, path, query, { headers }, null, body, remoteAddress)

    /**
     * Transport constructor for a borrowed header block. The common path only
     * scans one header; materialising the full map is deferred until a handler
     * or policy asks for [headers].
     */
    public constructor(
        method: String,
        path: String,
        query: String,
        rawHeaders: String,
        body: ByteArray,
        remoteAddress: String = "",
    ) : this(method, path, query, { emptyMap() }, null, body, remoteAddress, rawHeaders.encodeToByteArray())

    /**
     * Transport constructor that keeps borrowed header bytes in their copied form.
     * Decoding is deferred until a matching value or the complete map is requested.
     */
    public constructor(
        method: String,
        path: String,
        query: String,
        rawHeaders: ByteArray,
        body: ByteArray,
        remoteAddress: String = "",
    ) : this(method, path, query, { emptyMap() }, null, body, remoteAddress, rawHeaders)

    /**
     * The transport variant: the header block stays unparsed until something
     * actually asks for the whole map.
     *
     * Dispatch reads exactly one header on the way in (`X-Request-Id`), and the
     * full map is only needed by the access log, the security pipeline and a
     * handler that reads headers itself — none of which most requests hit.
     * Materialising it anyway cost a map, two strings and a list per header on
     * every request, which was the largest single group of allocations in the
     * profile.
     */
    public constructor(
        method: String,
        path: String,
        query: String,
        body: ByteArray,
        remoteAddress: String,
        singleHeader: (String) -> String?,
        headersProvider: () -> Map<String, List<String>>,
        protocolVersion: String = "HTTP/1.1",
        secure: Boolean? = null,
        canUpgrade: Boolean = false,
    ) : this(method, path, query, headersProvider, singleHeader, body, remoteAddress,
        protocolVersion = protocolVersion, secure = secure, canUpgrade = canUpgrade)

    private var headersOrNull: Map<String, List<String>>? = null
    public val headers: Map<String, List<String>>
        get() = headersOrNull ?: (rawHeaders?.let(::parseHeaderBlock) ?: headersProvider()).also {
            headersOrNull = it
        }

    public fun header(name: String): String? {
        rawHeaders?.let { return scanHeader(it, name) }
        // Not `?:` — a fast path that finds nothing still answers the question.
        // Treating its null as "no fast path" sent every absent-header lookup on
        // to build the whole map, which is the cost this exists to avoid, and the
        // header dispatch reads first is one most clients never send.
        val fast = singleHeader
        if (fast != null) return fast(name)
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    }

    private fun scanHeader(block: ByteArray, wanted: String): String? {
        var start = 0
        while (start <= block.size) {
            val end = block.indexOfByte('\n'.code.toByte(), start).let { if (it < 0) block.size else it }
            val separator = block.indexOfByte(':'.code.toByte(), start).takeIf { it in start until end }
            if (separator != null && block.regionMatchesAscii(start, wanted, separator - start)) {
                return block.decodeToString(separator + 1, end).trimStart()
            }
            if (end == block.size) break
            start = end + 1
        }
        return null
    }

    private fun parseHeaderBlock(block: ByteArray): Map<String, List<String>> {
        if (block.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, MutableList<String>>()
        var start = 0
        while (start <= block.size) {
            val end = block.indexOfByte('\n'.code.toByte(), start).let { if (it < 0) block.size else it }
            val separator = block.indexOfByte(':'.code.toByte(), start).takeIf { it in start until end }
            if (separator != null) {
                val name = block.decodeToString(start, separator)
                result.getOrPut(name) { ArrayList(1) }
                    .add(block.decodeToString(separator + 1, end).trimStart())
            }
            if (end == block.size) break
            start = end + 1
        }
        return result
    }

    private fun ByteArray.indexOfByte(value: Byte, from: Int): Int {
        for (index in from until size) if (this[index] == value) return index
        return -1
    }

    private fun ByteArray.regionMatchesAscii(start: Int, wanted: String, length: Int): Boolean {
        if (length != wanted.length) return false
        for (index in 0 until length) {
            val actual = this[start + index].toInt().and(0xff)
            val expected = wanted[index].code
            if (actual != expected && actual.or(0x20) != expected.or(0x20)) return false
        }
        return true
    }
}

/**
 * Complete buffered response returned to the transport adapter.
 *
 * [streamed] 为 true 表示响应体已由 live transport 直接写给客户端（如 Ktor 真流式），
 * [body] 不含响应体字节，适配器不得再次写出。
 */
public class BufferedHttpResponse(
    public val status: Int,
    public val headers: Map<String, List<String>> = emptyMap(),
    public val body: ByteArray = ByteArray(0),
    public val streamed: Boolean = false,
    public val upgrade: neton.core.http.upgrade.UpgradeDecision.Accept? = null,
)

public class SyncQuery internal constructor(private val raw: String?, private val fallback: HttpRequest? = null,
    private val short: neton.http.uri.ShortQuery = neton.http.uri.ShortQuery.NONE) {
    public fun queryIntOrDefault(name: String, defaultValue: Int): Int =
        if (short.present) short.firstIntOrDefault(name, defaultValue)
        else queryIntOrNull(name) ?: defaultValue

    public fun queryIntOrNull(name: String): Int? =
        if (short.present) short.firstIntOrNull(name)
        else if (raw != null) BufferedHttpDispatcher.queryInt(raw, name)
        else checkNotNull(fallback).queryIntOrNull(name)
}

/**
 * An opt-in, non-suspending, buffered 200 response. The callback must be short
 * and non-blocking. The ordinary route pipeline is used whenever policy requires it.
 * The callback owns its response bytes and must not subsequently mutate them.
 */
public class SyncRoute private constructor(
    public val mediaType: String,
    internal val render: (SyncQuery, ByteArray) -> ByteArray,
    internal val number: DecimalHandler?,
    internal val borrowBody: Boolean = false,
) : neton.core.interfaces.RouteHandler {
    public constructor(mediaType: String, render: (SyncQuery, ByteArray) -> ByteArray) :
        this(mediaType, render, null)

    public fun interface DecimalHandler {
        public fun compute(query: SyncQuery, body: ByteArray): Int
    }

    public companion object {
        /** The transport owns the decimal encoding. The application only returns a value. */
        public fun decimal(handler: DecimalHandler): SyncRoute =
            SyncRoute("text/plain; charset=utf-8", { q, b -> decimalBytes(handler.compute(q, b)) }, handler)

        /** The body is read-only and valid only during compute. Copy it before retaining it. */
        public fun decimalBorrowed(handler: DecimalHandler): SyncRoute =
            SyncRoute("text/plain; charset=utf-8", { q, b -> decimalBytes(handler.compute(q, b)) }, handler, true)
    }

    override suspend fun invoke(context: HttpContext, args: neton.core.http.HandlerArgs) {
        val request = context.request
        val payload = render(SyncQuery(null, request), request.body())
        context.response.contentType = mediaType
        context.response.write(payload)
    }
}

/** Decode a decimal text request body with the same rules as textIntOrNull. */
public fun ByteArray.textIntOrNull(): Int? = decimalBody(this)

/** Encode a decimal response without allocating an intermediate String. */
public fun Int.decimalTextBytes(): ByteArray = decimalBytes(this)

/**
 * Standard dispatcher for buffered HTTP transports.
 *
 * Engine adapters own sockets and byte transfer only. This class owns Neton's routing, security,
 * rate limiting, CORS, response envelope, and in-memory HttpContext contract so every buffered
 * adapter has identical application behavior.
 */
@OptIn(ExperimentalAtomicApi::class)
public class BufferedHttpDispatcher(
    private val serverConfig: HttpServerConfig,
) {
    public var hasUpgrades: Boolean = false
        private set
    private var requestEngine: RequestEngine? = null
    private var rateLimitGate: RateLimitGate? = null
    private var admissionGate: neton.core.interfaces.RequestAdmissionGate? = null
    private var appContext: NetonContext? = null
    private var securityInstalled: Boolean = false
    private var compiledRoutes: List<CompiledRoute> = emptyList()
    // 按 method 分层，键就是 path 本身：一层 Map 的话每个请求都要拼一个
    // "GET /path" 的字符串键，那是纯粹为查表而做的分配。
    private var exactRoutes: Map<HttpMethod, Map<String, MatchedRoute>> = emptyMap()
    private var tailRoutes: List<CompiledRoute> = emptyList()
    private var logScope: CoroutineScope? = null
    // bind() 时解析一次。这两个原本每请求都要走 NetonContext 查一遍（access log 一次、
    // CORS 一次），而 context 在 bind 之后就不再变了。
    private var cachedLogger: Logger? = null
    private var cachedCors: CorsConfig? = null
    private var accessLogEnabled: Boolean = false
    private var routeDiagnosticsOn: Boolean = false
    private var traceIngress: HttpTraceIngress? = null

    /**
     * Whether anything actually consumes the per-request timestamps and the
     * access-log record. When nothing does, the two `Clock.now()` calls and the
     * record are pure waste on every request — measured at ~15% of dispatch CPU
     * on the arithmetic path. The trace context is set regardless, so logging
     * a handler does emit still carries its id.
     */
    private var accessObservabilityOn: Boolean = false

    public fun bind(ctx: NetonContext) {
        syncGet = null
        syncPost = null
        appContext = ctx
        requestEngine = ctx.get<RequestEngine>()
        rateLimitGate = ctx.getOrNull(RateLimitGate::class)
        admissionGate = ctx.getOrNull(neton.core.interfaces.RequestAdmissionGate::class)
        routeDiagnosticsOn = ctx.getOrNull(HttpRouteDiagnostics::class) != null
        traceIngress = ctx.getOrNull(HttpTraceIngress::class)
        // An *empty* group-security map is not security being installed. `routing { }`
        // binds one whenever an application.conf exists, even with no `[[groups]]`
        // in it, so treating the binding itself as the signal put every request
        // through the security path — which reads `request.headers` and so built
        // the whole header map for applications that configured no auth at all.
        val groupSecurity = ctx.getOrNull(RouteGroupSecurityConfigs::class)
        // Neton always binds a SecurityConfiguration (a disabled one when nothing is
        // configured), so presence alone is always true. Gate on isEnabled: with no
        // security, public routes skip the pipeline — and its full request-header map
        // materialisation — entirely.
        securityInstalled = (ctx.getOrNull(SecurityConfiguration::class)?.isEnabled == true) ||
            (groupSecurity != null && groupSecurity.configs.isNotEmpty())
        compiledRoutes = buildCompiledRoutes(ctx)
        hasUpgrades = compiledRoutes.any { it.route.upgrade != null }
        tailRoutes = compiledRoutes
            .filter { it.tailParameter != null }
            .sortedByDescending { it.prefixSegmentCount }
        exactRoutes = compiledRoutes
            .filter { it.parameterSegments.isEmpty() && it.tailParameter == null && isCanonicalPath(it.fullPattern) }
            .groupBy { it.route.method }
            .mapValues { (_, routes) -> routes.associateBy({ it.fullPattern }, { MatchedRoute(it, emptyMap()) }) }
        logScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        cachedLogger = ctx.getOrNull(LoggerFactory::class)?.get("neton.http")
        cachedCors = ctx.getOrNull(CorsConfig::class)
        accessLogEnabled = cachedLogger?.isEnabled(LogLevel.INFO) ?: false
        accessObservabilityOn = accessLogEnabled ||
            ctx.getOrNull(AccessLogWriter::class) != null
        if (!accessObservabilityOn && !routeDiagnosticsOn && traceIngress == null &&
            cachedCors == null && !securityInstalled && admissionGate == null && requestEngine != null) {
            syncGet = syncIndex(HttpMethod.GET)
            syncPost = syncIndex(HttpMethod.POST)
        }
    }

    private var syncGet: SyncIndex? = null
    private var syncPost: SyncIndex? = null

    // Derive from resolved exact routes so duplicate and mounted routes keep their precedence.
    private fun syncIndex(method: HttpMethod): SyncIndex? {
        val routes = exactRoutes[method]?.filterValues { hit ->
            val route = hit.route
            route.handler is SyncRoute && !route.requireAuth && !route.freshAuth &&
                route.permission == null && route.rateLimit == null && route.upgrade == null
        } ?: return null
        if (routes.isEmpty()) return null
        return SyncIndex(routes)
    }

    private class SyncIndex(val routes: Map<String, MatchedRoute>) {
        private val single = routes.values.singleOrNull()
        val literal: String? get() = single?.compiled?.fullPattern

        fun resolve(path: String): SyncRoute? {
            val hit = if (single == null) routes[path] ?: return null
                else if (single.compiled.fullPattern == path) single else return null
            // Collections can be backed by mutable lists. Check them on every dispatch.
            if (hit.route.parameterBindings.isNotEmpty() || hit.compiled.observers.isNotEmpty() ||
                hit.compiled.interceptors.isNotEmpty()) return null
            return hit.route.handler as? SyncRoute
        }
    }

    internal val getLiteral: String? get() = syncGet?.literal
    internal val postLiteral: String? get() = syncPost?.literal

    internal fun synchronous(verb: String, path: String): SyncRoute? = when (verb.toHttpMethod()) {
        HttpMethod.GET -> syncGet?.resolve(path)
        HttpMethod.POST -> syncPost?.resolve(path)
        else -> null
    }

    private fun buildCompiledRoutes(ctx: NetonContext): List<CompiledRoute> {
        val engine = requestEngine ?: return emptyList()
        val configuredGroups = ctx.getOrNull(ConfiguredRouteGroups::class)?.names.orEmpty()
        val mounts = ctx.getOrNull(RouteGroupMounts::class)?.groupToMount.orEmpty()
        val lifecycle = ctx.getOrNull(RouteLifecycle::class)
        return mountRoutes(engine.getRoutes(), configuredGroups, mounts).map { mounted ->
            val endpoint = mounted.endpoint
            val segments = mounted.segments
            val isTail = mounted.tailParameter != null
            CompiledRoute(
                route = mounted.route,
                routeGroup = endpoint.group,
                fullPattern = endpoint.pattern,
                patternSegments = segments,
                // 尾段不算普通参数段（它走单独的匹配分支）。
                parameterSegments = if (isTail) {
                    segments.dropLast(1).filter { it.startsWith("{") && it.endsWith("}") }
                } else {
                    segments.filter { it.startsWith("{") && it.endsWith("}") }
                },
                tailParameter = mounted.tailParameter,
                prefixSegmentCount = if (isTail) segments.size - 1 else 0,
                endpoint = endpoint,
                interceptors = lifecycle?.interceptors(endpoint).orEmpty(),
                observers = lifecycle?.observers(endpoint).orEmpty(),
            )
        }
    }

    public suspend fun dispatch(request: BufferedHttpRequest): BufferedHttpResponse =
        dispatch(request, liveResponse = null)

    /**
     * 统一请求入口：路由 + 安全 + 限流 + envelope，外加 LogContext / access log /
     * error log 可观测性。所有引擎（Hyper4k / Ktor）共用这一份实现。
     *
     * [liveResponse] 非 null 时作为 handler 看到的 `context.response`（真流式 transport，
     * 如 Ktor）；handler 提交后返回的 [BufferedHttpResponse.streamed] 为 true，适配器不再写出。
     * null 时 handler 写入内存缓冲，返回完整 [BufferedHttpResponse] 由 transport 写出。
     */
    public suspend fun dispatch(request: BufferedHttpRequest, liveResponse: HttpResponse?): BufferedHttpResponse {
        val startMs = requestStart()
        val context = requestContext(request, startMs)
        return kotlinx.coroutines.withContext(context) {
            dispatchWithLogContext(request, liveResponse, startMs, checkNotNull(context[LogContext]?.requestId))
        }
    }

    internal fun requestStart(): Long =
        if (accessObservabilityOn) kotlin.time.Clock.System.now().toEpochMilliseconds() else 0L

    @OptIn(ExperimentalUuidApi::class)
    internal fun requestContext(request: BufferedHttpRequest, startMs: Long): kotlin.coroutines.CoroutineContext {
        val ingress = traceIngress
        if (ingress != null) {
            val trusted = ingress.accepts(request.remoteAddress)
            val trace = inboundTrace(if (trusted) request.headers else null)
            return trace + LogContext(traceId = trace.traceId, requestId = trace.spanId)
        }
        val traceId = if (routeDiagnosticsOn) Uuid.random().toString()
        else request.header("X-Request-Id")?.takeIf { it.isNotBlank() } ?: requestTraceId(startMs)
        return LogContext(traceId = traceId, requestId = traceId)
    }

    internal suspend fun dispatchWithLogContext(
        request: BufferedHttpRequest,
        liveResponse: HttpResponse?,
        startMs: Long,
        traceId: String,
    ): BufferedHttpResponse {
        if (accessObservabilityOn) return dispatchWithAccessLog(request, liveResponse, startMs, traceId)
        if (corsConfig() == null) return dispatchRequest(request, liveResponse, traceId, null)
        return dispatchWithCors(request, liveResponse, traceId)
    }

    private suspend fun dispatchWithCors(
        request: BufferedHttpRequest,
        liveResponse: HttpResponse?,
        traceId: String,
    ): BufferedHttpResponse = applyCors(request, dispatchRequest(request, liveResponse, traceId, null))

    private class AccessDetails {
        var routePattern: String? = null
        var context: BufferedHttpContext? = null
    }

    private suspend fun dispatchRequest(
        request: BufferedHttpRequest,
        liveResponse: HttpResponse?,
        traceId: String,
        access: AccessDetails?,
    ): BufferedHttpResponse {
        if (request.method.equals("OPTIONS", ignoreCase = true) &&
            request.header("Access-Control-Request-Method") != null
        ) return preflightResponse(request)
        return dispatchRoute(request, liveResponse, traceId, access)
    }

    private suspend fun dispatchWithAccessLog(
        request: BufferedHttpRequest,
        liveResponse: HttpResponse?,
        startMs: Long,
        traceId: String,
    ): BufferedHttpResponse {
        val access = AccessDetails()
        var completed: AccessDetails? = null
        var status = 200
        var bytesOut = 0L
        try {
            val response = dispatchRequest(request, liveResponse, traceId, access)
            completed = access
            status = response.status
            bytesOut = if (response.streamed) liveResponse?.bytesOut ?: 0L else response.body.size.toLong()
            return applyCors(request, response)
        } finally {
            val endMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
            recordDispatch(request, completed?.context, traceId, completed?.routePattern, status, startMs, endMs, bytesOut)
        }
    }

    private suspend fun dispatchRoute(
        request: BufferedHttpRequest,
        liveResponse: HttpResponse?,
        traceId: String,
        access: AccessDetails?,
    ): BufferedHttpResponse {
        if (requestEngine == null) return errorResponse(
            HttpStatus.SERVICE_UNAVAILABLE,
            NetonErrorCode.SERVICE_UNAVAILABLE,
            NetonErrorMessage.SERVICE_UNAVAILABLE,
        )
        val method = request.method.toHttpMethod() ?: return errorResponse(
            HttpStatus.METHOD_NOT_ALLOWED,
            NetonErrorCode.OPERATION_NOT_ALLOWED,
            NetonErrorMessage.METHOD_NOT_ALLOWED,
        )
        val matched = lookupRoute(method, request.path) ?: return errorResponse(
            HttpStatus.NOT_FOUND,
            NetonErrorCode.RESOURCE_NOT_FOUND,
            NetonErrorMessage.ROUTE_NOT_FOUND,
        )

        val context = BufferedHttpContext(request, method, matched.pathParameters, appContext, traceId, liveResponse)
        if (access != null) {
            access.context = context
            access.routePattern = matched.compiled.fullPattern
        }
        // Only observed routes need a continuation for completion notification.
        if (matched.compiled.observers.isEmpty()) return invokeRoute(matched, context, request, null)
        return invokeObservedRoute(matched, context, request)
    }

    private suspend fun invokeObservedRoute(
        matched: MatchedRoute,
        context: BufferedHttpContext,
        request: BufferedHttpRequest,
    ): BufferedHttpResponse {
        val call = ObservedCall(context.traceId.takeIf { routeDiagnosticsOn }).also {
            context.setAttribute(RouteLifecycleAttributes.INVOCATION_ID, it.id)
            context.setAttribute(RouteLifecycleAttributes.ENDPOINT, matched.compiled.endpoint)
        }
        var status: Int? = null
        try {
            return invokeRoute(matched, context, request, call).also { status = it.status }
        } catch (e: CancellationException) {
            call.result = RouteResult.CANCELLED
            throw e
        } catch (e: Throwable) {
            call.result = RouteResult.FAILED
            throw e
        } finally {
            notifyCompletion(matched.compiled, context, call, status)
        }
    }

    private suspend fun invokeRoute(
        matched: MatchedRoute,
        context: BufferedHttpContext,
        request: BufferedHttpRequest,
        call: ObservedCall?,
    ): BufferedHttpResponse {
        val traceId = context.traceId
        return try {
            if (admissionGate?.allow(context, matched.routeGroup) == false) {
                call?.result = RouteResult.REJECTED
                return snapshotResponse(context)
            }
            call?.phase = RoutePhase.SECURITY
            runSecurity(matched, context, request)
            if (call != null) call.actorId = (context.getAttribute(SecurityAttributes.IDENTITY) as? Identity)?.id
            call?.phase = RoutePhase.RATE_LIMIT
            val allowed = runRateLimitPreHandle(matched.route, context, rateLimitGate)
            if (!allowed) {
                call?.result = RouteResult.REJECTED
                // gate 已把 429（含 X-RateLimit-* / Retry-After）写入 response，直接快照返回。
                return snapshotResponse(context)
            }

            matched.route.upgrade?.let { endpoint ->
                call?.phase = RoutePhase.UPGRADE
                if (!request.canUpgrade || request.protocolVersion != "HTTP/1.1") {
                    call?.result = RouteResult.REJECTED
                    return BufferedHttpResponse(426)
                }
                val args = ArgsView(matched.pathParameters,
                    { name -> queryParamFirst(request.query, name) },
                    { name -> queryParamAll(request.query, name) }, Unit)
                val decision = endpoint.decide(context, args)
                val response = when (decision) {
                    is neton.core.http.upgrade.UpgradeDecision.Reject -> {
                        call?.result = RouteResult.REJECTED
                        BufferedHttpResponse(decision.status, decision.headers)
                    }
                    is neton.core.http.upgrade.UpgradeDecision.Accept -> {
                        // 安全预处理（cookie 滑动续期，见 PostAuthenticationHandler）把 Set-Cookie 写在
                        // context.response 上，而 101 只带 decision.headers——不合并进来，升级路径的续期
                        // 永远到不了浏览器（刷新页面才 401 的根因）。只透传 Set-Cookie，其余响应头
                        // （Content-Type 之类）不进升级响应，保持 101 语义干净。
                        val renewedCookies = context.response.headers.getAll("Set-Cookie")
                        BufferedHttpResponse(
                            101,
                            if (renewedCookies.isEmpty()) decision.headers
                            else decision.headers + mapOf("Set-Cookie" to renewedCookies),
                            upgrade = decision,
                        )
                    }
                }
                return response
            }

            val args = ArgsView(
                // Scanning query lookups: a handler that reads params by name never
                // forces the full parameter map to be built for this request.
                matched.pathParameters,
                { name -> queryParamFirst(request.query, name) },
                { name -> queryParamAll(request.query, name) },
                Unit,
            )
            val result = if (matched.compiled.interceptors.isEmpty()) {
                call?.phase = RoutePhase.HANDLER
                call?.handlerEntered = true
                matched.route.handler.invoke(context, args)
            } else {
                call?.phase = RoutePhase.AROUND
                invokeAround(matched.compiled, context, args, call, 0)
            }
            call?.phase = RoutePhase.RESPONSE
            val response = if (context.response.isCommitted) {
                snapshotResponse(context)
            } else {
                successResponse(result, context)
            }
            response
        } catch (e: ValidationException) {
            call?.errorCode = NetonErrorCode.INVALID_PARAMS
            call?.result = RouteResult.REJECTED
            // ValidationException 默认走 InvalidParams（spec ERROR_CODE_SPEC §3）；
            // 业务侧需要更细错误码请直接 throw HttpException(code, ...)
            envelopeResponse(HttpStatus.BAD_REQUEST, ApiEnvelope.error(NetonErrorCode.INVALID_PARAMS, e.message, e.errors))
        } catch (e: RawResponseException) {
            call?.result = if (e.status >= 500) RouteResult.FAILED else RouteResult.REJECTED
            // 认证器按对外协议给的原样响应（不套信封）；和 HttpException 一样属于预期内的客户端错误
            logger()?.warn(
                "http.error",
                fields = mapOf("method" to request.method, "path" to matched.compiled.fullPattern, "status" to e.status, "traceId" to traceId),
            )
            BufferedHttpResponse(
                status = e.status,
                headers = mapOf("Content-Type" to listOf(e.contentType)) + e.headers.mapValues { (_, value) -> listOf(value) },
                body = e.body.encodeToByteArray(),
            )
        } catch (e: HttpException) {
            // body.code 是权威，HTTP status 由 framework 内部 [httpStatusForErrorCode] 推导。
            val httpStatus = httpStatusForErrorCode(e.code)
            call?.errorCode = e.code
            call?.result = if (httpStatus.code >= 500) RouteResult.FAILED else RouteResult.REJECTED
            // 4xx 是**客户端错误**，不是故障：token 过期、参数不合法、没权限，都在预期之内，
            // 一行结构化日志（method/path/status/traceId）就够定位了。带上 cause 会打出完整
            // Kotlin 堆栈——生产上实测每条约 47 行，56624 次异常把 error.log 撑到 434MB，
            // 其中 219 万行是堆栈，真正的故障反而被埋了。5xx 仍然带堆栈。
            val isClientError = httpStatus.code in 400..499
            logger()?.warn(
                "http.error",
                fields = mapOf(
                    "method" to request.method,
                    "path" to matched.compiled.fullPattern,
                    "status" to httpStatus.code,
                    "traceId" to traceId,
                ),
                cause = if (isClientError) null else e,
            )
            envelopeResponse(
                httpStatus,
                ApiEnvelope.error(e.code, e.message, e.errors),
                e.headers.mapValues { (_, value) -> listOf(value) },
            )
        } catch (_: neton.core.service.CapacityExceeded) {
            call?.result = RouteResult.REJECTED
            call?.errorCode = NetonErrorCode.SERVICE_UNAVAILABLE
            val response = if (context.response.isCommitted) snapshotResponse(context) else errorResponse(
                HttpStatus.SERVICE_UNAVAILABLE, NetonErrorCode.SERVICE_UNAVAILABLE, NetonErrorMessage.SERVICE_UNAVAILABLE,
            )
            response
        } catch (e: CancellationException) {
            // 客户端断连/协程取消：不是业务错误，向上冒泡由引擎收尾（流式响应已提交时不可再写）
            throw e
        } catch (e: Exception) {
            call?.result = RouteResult.FAILED
            call?.errorCode = NetonErrorCode.INTERNAL_ERROR
            if (context.response.isCommitted) {
                // 响应已提交（典型：流式写出中客户端断连 Broken pipe）——无法再回 envelope，按 WARN 收尾
                logger()?.warn(
                    "http.stream.aborted",
                    fields = mapOf("method" to request.method, "path" to matched.compiled.fullPattern, "traceId" to traceId),
                    cause = e,
                )
                return snapshotResponse(context)
            }
            logger()?.error(
                "http.error",
                fields = mapOf(
                    "method" to request.method,
                    "path" to matched.compiled.fullPattern,
                    "status" to HttpStatus.INTERNAL_SERVER_ERROR.code,
                    "traceId" to traceId,
                    "route" to "${matched.route.method.name} ${matched.route.pattern} -> " +
                        "${matched.route.controllerClass}.${matched.route.methodName}",
                ),
                cause = e,
            )
            writeErrorLog(request, context, matched.compiled.fullPattern, e)
            // 兜底未捕获异常 → InternalError（spec ERROR_CODE_SPEC system 段），HTTP 仍 500
            errorResponse(HttpStatus.INTERNAL_SERVER_ERROR, NetonErrorCode.INTERNAL_ERROR, NetonErrorMessage.INTERNAL_ERROR)
        }
    }

    private suspend fun invokeAround(
        route: CompiledRoute,
        context: BufferedHttpContext,
        args: ArgsView,
        call: ObservedCall?,
        index: Int,
    ): Any? {
        if (index == route.interceptors.size) {
            call?.phase = RoutePhase.HANDLER
            call?.handlerEntered = true
            return route.route.handler.invoke(context, args)
        }
        // 0 = available, 1 = already invoked, 2 = wrapper returned.
        val state = AtomicInt(0)
        try {
            return route.interceptors[index].intercept(context) {
                check(state.compareAndSet(0, 1)) { "Route interceptor next is single-use and request-scoped" }
                invokeAround(route, context, args, call, index + 1).also { call?.phase = RoutePhase.AROUND }
            }
        } finally {
            state.store(2)
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private class ObservedCall(traceId: String?) {
        val id = traceId ?: Uuid.random().toString()
        val started = TimeSource.Monotonic.markNow()
        var phase = RoutePhase.ADMISSION
        var result = RouteResult.RESPONDED
        var handlerEntered = false
        var errorCode: Int? = null
        var actorId: String? = null
    }

    private suspend fun notifyCompletion(route: CompiledRoute, context: BufferedHttpContext, call: ObservedCall, status: Int?) {
        val completion = try {
            val finalStatus = status ?: context.response.takeIf { it.isCommitted }?.status?.code
            RouteCompletion(
                route.endpoint, call.id, if (call.phase == RoutePhase.SECURITY) {
                    (context.getAttribute(SecurityAttributes.IDENTITY) as? Identity)?.id
                } else call.actorId,
                context.request.clientAddress, call.started.elapsedNow().inWholeMilliseconds,
                call.phase, when {
                    call.result != RouteResult.RESPONDED -> call.result
                    finalStatus != null && finalStatus >= 500 -> RouteResult.FAILED
                    finalStatus != null && finalStatus >= 400 -> RouteResult.REJECTED
                    else -> RouteResult.RESPONDED
                }, finalStatus, call.errorCode, call.handlerEntered,
            )
        } catch (_: Throwable) {
            runCatching { logger()?.warn("http.route.completion.snapshot_failed") }
            return
        }
        for (observer in route.observers) {
            try {
                if (observer is RouteDiagnosticBuffer) observer.observe(completion, currentHttpTrace())
                else observer.observe(completion)
            } catch (_: Throwable) {
                runCatching { logger()?.warn("http.route.completion.observer_failed") }
            }
        }
    }

    /** live transport 已提交 → 空体快照（[BufferedHttpResponse.streamed]=true）；内存缓冲 → 完整拷贝。 */
    private fun snapshotResponse(context: BufferedHttpContext): BufferedHttpResponse {
        val response = context.response
        val buffered = response as? BufferedMemoryResponse
            ?: return BufferedHttpResponse(
                status = response.status.code,
                headers = response.headers.toMap(),
                body = ByteArray(0),
                streamed = true,
            )
        return BufferedHttpResponse(
            status = buffered.status.code,
            headers = buffered.headers.toMap(),
            body = buffered.body ?: ByteArray(0),
        )
    }

    /**
     * access log（msg=http.access）+ 异步落库（[AccessLogWriter]），所有引擎共用。
     * 在 dispatch 的 finally 中调用：异常路径（含 CancellationException 重抛）也要留下访问记录。
     */
    private fun recordDispatch(
        request: BufferedHttpRequest,
        context: BufferedHttpContext?,
        traceId: String,
        routePattern: String?,
        status: Int,
        startMs: Long,
        endMs: Long,
        bytesOut: Long,
    ) {
        val log = logger()
        val method = request.method
        val path = routePattern ?: "<unmatched>"
        // fields 这个 map（8 个 Pair + 4 次数字装箱）在进入 info() 之前就已经付掉了，
        // 而等级过滤在 info() 内部——WARN 下每个请求都在为一行不会输出的日志分配。
        if (accessLogEnabled) log?.info(
            "http.access",
            mapOf(
                "method" to method,
                "path" to path,
                "routePattern" to (routePattern ?: "-"),
                "status" to status,
                "latencyMs" to (endMs - startMs),
                "bytesIn" to request.body.size.toLong(),
                "bytesOut" to bytesOut,
                "traceId" to traceId,
            ),
        )
        val accessLogWriter = appContext?.getOrNull(AccessLogWriter::class) ?: return
        val identity = context?.attributeOrNull("identity") as? Identity
        val entry = AccessLogEntry(
            userId = identity?.id?.toLongOrNull(),
            userType = if (identity != null) 2 else 0,
            applicationName = "neton-application",
            requestMethod = method,
            requestUrl = path,
            requestParams = null,
            userIp = context?.request?.clientAddress ?: request.remoteAddress,
            userAgent = request.header("User-Agent"),
            beginTime = startMs,
            endTime = endMs,
            duration = endMs - startMs,
            resultCode = status,
            resultMsg = null,
        )
        logScope?.launch {
            try {
                accessLogWriter.write(entry)
            } catch (e: Exception) {
                log?.warn("access-log.write.failed", mapOf("path" to path), cause = e)
            }
        }
    }

    /** 5xx 未捕获异常异步落库（[ErrorLogWriter]），与旧 Ktor 适配器行为一致。 */
    private fun writeErrorLog(request: BufferedHttpRequest, context: BufferedHttpContext, routePattern: String, e: Exception) {
        val errorLogWriter = appContext?.getOrNull(ErrorLogWriter::class) ?: return
        val identity = context.attributeOrNull(SecurityAttributes.IDENTITY) as? Identity
        val entry = ErrorLogEntry(
            userId = identity?.id?.toLongOrNull(),
            userType = if (identity != null) 2 else 0,
            applicationName = "neton-application",
            requestMethod = request.method,
            requestUrl = routePattern,
            requestParams = null,
            userIp = context.request.clientAddress,
            userAgent = request.header("User-Agent"),
            exceptionName = e::class.simpleName ?: "Exception",
            exceptionMessage = e.message,
            exceptionStackTrace = e.stackTraceToString(),
        )
        logScope?.launch {
            try {
                errorLogWriter.write(entry)
            } catch (writeEx: Exception) {
                logger()?.warn("error-log.write.failed", mapOf("route" to routePattern), cause = writeEx)
            }
        }
    }

    private fun preflightResponse(request: BufferedHttpRequest): BufferedHttpResponse {
        val cors = corsConfig() ?: return errorResponse(
            HttpStatus.FORBIDDEN,
            NetonErrorCode.PERMISSION_DENIED,
            NetonErrorMessage.CORS_NOT_ENABLED,
        )
        val origin = request.header("Origin") ?: return errorResponse(
            HttpStatus.BAD_REQUEST,
            NetonErrorCode.INVALID_PARAMS,
            NetonErrorMessage.ORIGIN_REQUIRED,
        )
        if (!cors.allowsOrigin(origin)) {
            return errorResponse(HttpStatus.FORBIDDEN, NetonErrorCode.PERMISSION_DENIED, NetonErrorMessage.ORIGIN_NOT_ALLOWED)
        }
        return BufferedHttpResponse(
            status = HttpStatus.NO_CONTENT.code,
            headers = mapOf(
                "Access-Control-Allow-Methods" to listOf(cors.allowedMethods.joinToString(", ")),
                "Access-Control-Allow-Headers" to listOf(cors.allowedHeaders.joinToString(", ")),
                "Access-Control-Max-Age" to listOf(cors.maxAgeSeconds.toString()),
            ),
        )
    }

    private fun applyCors(request: BufferedHttpRequest, response: BufferedHttpResponse): BufferedHttpResponse {
        if (response.upgrade != null) return response
        val extra = corsHeaders(request)
        if (extra.isEmpty()) return response
        val headers = response.headers.toMutableMap().apply { putAll(extra) }
        // streamed 响应的 body 已由 live transport 写出；这里仅能补 CORS 头（未提交时由适配器写回）
        return BufferedHttpResponse(response.status, headers, response.body, response.streamed)
    }

    /**
     * 当前请求应追加的 CORS 响应头（含 Vary）；未命中返回空。
     * 供 live transport 在提交响应**前**注入（提交后头无法再补），buffered 路径由 [applyCors] 内部使用。
     */
    public fun corsHeaders(request: BufferedHttpRequest): Map<String, List<String>> {
        val cors = corsConfig() ?: return emptyMap()
        val origin = request.header("Origin") ?: return emptyMap()
        if (!cors.allowsOrigin(origin)) return emptyMap()
        val allowOrigin = if ("*" in cors.allowedOrigins && !cors.allowCredentials) "*" else origin
        return buildMap {
            put("Access-Control-Allow-Origin", listOf(allowOrigin))
            put("Vary", listOf("Origin"))
            if (cors.allowCredentials) put("Access-Control-Allow-Credentials", listOf("true"))
        }
    }

    private suspend fun runSecurity(
        matched: MatchedRoute,
        context: BufferedHttpContext,
        request: BufferedHttpRequest,
    ) {
        val route = matched.route
        if (!securityInstalled && !route.requireAuth && route.permission == null) {
            // Not `removeAttribute`: that goes through `attributes`, which builds the
            // map for every request just to delete a key almost none of them set.
            context.removeAttributeIfPresent(SecurityAttributes.IDENTITY)
            return
        }
        val headers = request.headers.mapValues { it.value.firstOrNull().orEmpty() }
        val requestContext = object : RequestContext {
            override val path: String = request.path
            override val method: String = request.method
            override val headers: Map<String, String> = headers
            override val routeGroup: String? = matched.routeGroup
            override val query: String = request.query
        }
        runSecurityPreHandle(
            route = matched.route,
            httpContext = context,
            requestContext = requestContext,
            securityConfig = appContext?.getOrNull(SecurityConfiguration::class),
            routeGroupSecurityConfigs = appContext?.getOrNull(RouteGroupSecurityConfigs::class),
        )
    }

    // Only canonical literals enter the index. Equality proves canonicality on a hit.
    private fun lookupRoute(method: HttpMethod, path: String): MatchedRoute? =
        exactRoutes[method]?.get(path) ?: matchRoute(method, path)

    /** True when [path] already equals its [normalizePath] form, so the exact index lookup is valid. */
    private fun isCanonicalPath(path: String): Boolean {
        if (path == "/") return true
        if (path.length < 2 || path[0] != '/' || path[path.length - 1] == '/') return false
        var index = 1
        while (index < path.length) {
            if (path[index] == '/' && path[index - 1] == '/') return false
            index++
        }
        return true
    }

    private fun matchRoute(method: HttpMethod, path: String): MatchedRoute? {
        val segments = normalizePath(path).split('/').filter(String::isNotEmpty)
        for (compiled in compiledRoutes) {
            if (compiled.route.method != method) continue
            if (compiled.tailParameter != null) continue
            val patternSegments = compiled.patternSegments
            if (patternSegments.size != segments.size) continue
            if (compiled.parameterSegments.isEmpty()) {
                var matchedAll = true
                for (index in patternSegments.indices) {
                    if (patternSegments[index] != segments[index]) {
                        matchedAll = false
                        break
                    }
                }
                if (matchedAll) return MatchedRoute(compiled, emptyMap())
            } else {
                val params = HashMap<String, String>(compiled.parameterSegments.size)
                var matchedAll = true
                for (index in patternSegments.indices) {
                    val expected = patternSegments[index]
                    val actual = segments[index]
                    if (expected.startsWith("{") && expected.endsWith("}")) {
                        params[expected.substring(1, expected.lastIndex)] = percentDecode(actual)
                    } else if (expected != actual) {
                        matchedAll = false
                        break
                    }
                }
                if (matchedAll) return MatchedRoute(compiled, params)
            }
        }
        return matchTailRoute(method, segments)
    }

    /**
     * Catch-all match, tried only after every exact and single-segment route has
     * failed. The remainder past the fixed prefix is bound verbatim (percent-
     * decoded per segment) to the tail parameter; an empty remainder is allowed
     * so a mount can serve its own index.
     */
    private fun matchTailRoute(method: HttpMethod, segments: List<String>): MatchedRoute? {
        for (compiled in tailRoutes) {
            if (compiled.route.method != method) continue
            val prefix = compiled.prefixSegmentCount
            if (segments.size < prefix) continue
            var matched = true
            for (index in 0 until prefix) {
                val expected = compiled.patternSegments[index]
                if (expected.startsWith("{") && expected.endsWith("}")) continue
                if (expected != segments[index]) { matched = false; break }
            }
            if (!matched) continue
            val remainder = if (segments.size == prefix) "" else
                segments.subList(prefix, segments.size).joinToString("/") { percentDecode(it) }
            val params = HashMap<String, String>(compiled.parameterSegments.size + 1)
            for (index in 0 until prefix) {
                val expected = compiled.patternSegments[index]
                if (expected.startsWith("{") && expected.endsWith("}")) {
                    params[expected.substring(1, expected.lastIndex)] = percentDecode(segments[index])
                }
            }
            params[compiled.tailParameter!!] = remainder
            return MatchedRoute(compiled, params)
        }
        return null
    }

    /**
     * 成功响应。
     *
     * envelope 是新建的响应对象，但**必须把 handler 在 `ctx.response` 上设过的头带上**：
     * 否则 JSON 接口根本没法设响应头 —— `Set-Cookie`（登录下发会话）、`Location`、
     * 缓存控制全部静默丢失，而且没有任何报错，只能靠抓包才发现。
     * envelope 自己的 `Content-Type` 优先，handler 覆盖不了它。
     */
    private fun successResponse(result: Any?, context: BufferedHttpContext?): BufferedHttpResponse {
        val extra = handlerHeaders(context)
        val status = successStatus(context?.response?.status, result)
        if (status == HttpStatus.NO_CONTENT) return BufferedHttpResponse(status = status.code, headers = extra)
        if (result !is JsonContent) {
            fastEnvelopeBody(NetonErrorCode.OK, "OK", result)?.let { body ->
                return BufferedHttpResponse(status = status.code, headers = jsonHeaders + extra, body = body)
            }
        }
        val data = when (result) {
            null, is Unit -> JsonNull
            is JsonContent -> envelopeJson.parseToJsonElement(result.json)
            else -> valueToJsonElement(result)
        }
        return envelopeResponse(status, ApiEnvelope.ok(data), extra)
    }

    /** handler 设过的响应头，去掉 envelope 自己负责的那些。 */
    private fun handlerHeaders(context: BufferedHttpContext?): Map<String, List<String>> {
        val set = context?.response?.headers?.toMap() ?: return emptyMap()
        if (set.isEmpty()) return emptyMap()
        return set.filterKeys { !it.equals("Content-Type", ignoreCase = true) && !it.equals("Content-Length", ignoreCase = true) }
    }

    private fun errorResponse(status: HttpStatus, code: Int, message: String): BufferedHttpResponse =
        envelopeResponse(status, ApiEnvelope.error(code, message))

    /**
     * 传输层在 handler 之前/之外拒绝请求时的信封（超时、停机、过载、请求体过大）。
     * `message` 按 status 固定为机器码（[NetonErrorMessage]），传输层的描述只进日志。
     */
    public fun transportFailureResponse(status: Int): BufferedHttpResponse = when (status) {
        HttpStatus.GATEWAY_TIMEOUT.code ->
            errorResponse(HttpStatus.GATEWAY_TIMEOUT, NetonErrorCode.TIMEOUT, NetonErrorMessage.TIMEOUT)
        HttpStatus.SERVICE_UNAVAILABLE.code ->
            errorResponse(HttpStatus.SERVICE_UNAVAILABLE, NetonErrorCode.SERVICE_UNAVAILABLE, NetonErrorMessage.SERVICE_UNAVAILABLE)
        HttpStatus.PAYLOAD_TOO_LARGE.code ->
            errorResponse(HttpStatus.PAYLOAD_TOO_LARGE, NetonErrorCode.PAYLOAD_TOO_LARGE, NetonErrorMessage.PAYLOAD_TOO_LARGE)
        HttpStatus.REQUEST_TIMEOUT.code ->
            errorResponse(HttpStatus.REQUEST_TIMEOUT, NetonErrorCode.TIMEOUT, NetonErrorMessage.REQUEST_TIMEOUT)
        else -> errorResponse(HttpStatus.INTERNAL_SERVER_ERROR, NetonErrorCode.INTERNAL_ERROR, NetonErrorMessage.INTERNAL_ERROR)
    }

    private val jsonHeaders: Map<String, List<String>> =
        mapOf("Content-Type" to listOf("application/json; charset=utf-8"))

    private fun envelopeResponse(
        status: HttpStatus,
        envelope: ApiEnvelope,
        extraHeaders: Map<String, List<String>> = emptyMap(),
    ): BufferedHttpResponse = BufferedHttpResponse(
        status = status.code,
        headers = if (extraHeaders.isEmpty()) jsonHeaders else jsonHeaders + extraHeaders,
        body = envelopeJson.encodeToString(ApiEnvelope.serializer(), envelope).encodeToByteArray(),
    )

    private fun logger(): Logger? = cachedLogger

    /** CORS is policy, not transport: it arrives via the context like the security config does. */
    private fun corsConfig(): CorsConfig? = cachedCors

    private data class MatchedRoute(
        val compiled: CompiledRoute,
        val pathParameters: Map<String, String>,
    ) {
        val route get() = compiled.route
        val routeGroup get() = compiled.routeGroup
    }

    private data class CompiledRoute(
        val route: RouteDefinition,
        val routeGroup: String?,
        val fullPattern: String,
        val patternSegments: List<String>,
        val parameterSegments: List<String>,
        /**
         * Set when the pattern ends in a catch-all `{name...}` segment: the name
         * to bind the untouched remainder of the path to. Static mounts use this
         * so `/assets` can serve `/assets/css/theme.css` at any depth. A tail
         * route matches only after every exact and single-segment route has been
         * tried, and among tail routes the longest fixed prefix wins, so a mount
         * never shadows a more specific handler.
         */
        val tailParameter: String? = null,
        /** Fixed segments before the catch-all; how specific this tail mount is. */
        val prefixSegmentCount: Int = 0,
        val endpoint: RouteEndpoint,
        val interceptors: List<RouteInterceptor>,
        val observers: List<RouteCompletionObserver>,
    )

    public companion object {
        val envelopeJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = true
        }

        private val traceCounter = AtomicLong(0)

        /**
         * 调用方已经为 access log 取过一次时钟，这里复用，省掉第二次 clock_gettime；
         * 随机数换成单调计数器，省掉每请求一个 IntRange 对象。唯一性不变（同毫秒内靠计数器区分）。
         */
        fun requestTraceId(nowMs: Long): String =
            formatRequestTraceId(nowMs, traceCounter.incrementAndFetch())

        fun String.toHttpMethod(): HttpMethod? =
            // HTTP methods arrive upper-case, so match them directly: this skips a
            // per-request `uppercase()` allocation and the enum valueOf on the hot
            // path (both showed up sampling the dispatcher). Non-standard casing
            // still resolves through the fallback.
            when (this) {
                "GET" -> HttpMethod.GET
                "POST" -> HttpMethod.POST
                "PUT" -> HttpMethod.PUT
                "DELETE" -> HttpMethod.DELETE
                "PATCH" -> HttpMethod.PATCH
                "HEAD" -> HttpMethod.HEAD
                "OPTIONS" -> HttpMethod.OPTIONS
                "TRACE" -> HttpMethod.TRACE
                else -> try {
                    HttpMethod.valueOf(uppercase())
                } catch (_: IllegalArgumentException) {
                    null
                }
            }

        fun inferRouteGroup(controllerClass: String?, configuredGroups: Set<String>): String? {
            val segments = controllerClass?.split(".") ?: return null
            return segments.dropLast(1).firstOrNull { it in configuredGroups }
        }

        internal fun joinPath(mount: String, route: String): String {
            val joined = listOf(mount, route)
                .flatMap { it.split('/').filter(String::isNotEmpty) }
                .joinToString("/", prefix = "/")
            return normalizePath(joined)
        }

        fun normalizePath(path: String): String {
            if (path.isBlank() || path == "/") return "/"
            return "/" + path.substringBefore('?').split('/').filter(String::isNotEmpty).joinToString("/")
        }

        fun matchPath(pattern: String, path: String): Map<String, String>? {
            val patternSegments = normalizePath(pattern).split('/').filter(String::isNotEmpty)
            val pathSegments = normalizePath(path).split('/').filter(String::isNotEmpty)
            if (patternSegments.size != pathSegments.size) return null

            val params = mutableMapOf<String, String>()
            for (index in patternSegments.indices) {
                val expected = patternSegments[index]
                val actual = pathSegments[index]
                if (expected.startsWith("{") && expected.endsWith("}")) {
                    params[expected.substring(1, expected.lastIndex)] = percentDecode(actual)
                } else if (expected != actual) {
                    return null
                }
            }
            return params
        }

        /**
         * HTTP status of a successful (envelope) response: what the handler set on `ctx.response.status`, 200 by default.
         *
         * A handler that only *accepts* work (queues it for a background job) answers 202 by setting
         * `response.status = HttpStatus.ACCEPTED` and returning its value as usual; the envelope is unchanged (`code = 0`).
         * Only 2xx statuses can carry a success envelope: 204 is sent without a body (the handler must return
         * nothing), and a non-2xx status with a returned value is a handler bug — the envelope would say success
         * while the status says failure — so it fails loudly ([IllegalStateException] → 500 + error log) instead of
         * being silently rewritten to 200. Errors go through `throw HttpException(...)`, which owns its status.
         */
        internal fun successStatus(set: HttpStatus?, result: Any?): HttpStatus {
            if (set == null || set == HttpStatus.OK) return HttpStatus.OK
            if (set == HttpStatus.NO_CONTENT) {
                check(result == null || result is Unit) { "SUCCESS_STATUS_NO_CONTENT_WITH_BODY" }
                return set
            }
            check(set.code in 200..299 && set.code != 205) { "SUCCESS_STATUS_INVALID" }
            return set
        }

        /**
         * Byte-exact fast encoder for the response envelope over common value shapes.
         *
         * Returns null when the value needs the general kotlinx.serialization path
         * (JsonElement payloads, exotic types, non-finite numbers); callers fall back.
         */
        internal fun fastEnvelopeBody(code: Int, message: String, value: Any?): ByteArray? {
            val sb = StringBuilder(64)
            sb.append("{\"code\":").append(code).append(",\"message\":")
            if (!appendJsonString(sb, message)) return null
            sb.append(",\"data\":")
            if (!appendJsonValue(sb, value)) return null
            sb.append('}')
            return sb.toString().encodeToByteArray()
        }

        private fun appendJsonValue(sb: StringBuilder, value: Any?): Boolean = when (value) {
            null, is Unit -> {
                sb.append("null")
                true
            }
            is JsonElement -> false
            is String -> appendJsonString(sb, value)
            is Boolean, is Byte, is Short, is Int, is Long -> {
                sb.append(value.toString())
                true
            }
            is Float, is Double -> {
                val number = (value as Number).toDouble()
                if (number.isNaN() || number.isInfinite()) {
                    false
                } else {
                    sb.append(value.toString())
                    true
                }
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) sb.append(',')
                    first = false
                    if (!appendJsonString(sb, key.toString())) return false
                    sb.append(':')
                    if (!appendJsonValue(sb, item)) return false
                }
                sb.append('}')
                true
            }
            is Iterable<*> -> appendJsonArray(sb, value.iterator())
            is Array<*> -> appendJsonArray(sb, value.iterator())
            else -> false
        }

        private fun appendJsonArray(sb: StringBuilder, values: Iterator<*>): Boolean {
            sb.append('[')
            var first = true
            for (item in values) {
                if (!first) sb.append(',')
                first = false
                if (!appendJsonValue(sb, item)) return false
            }
            sb.append(']')
            return true
        }

        private fun appendJsonString(sb: StringBuilder, value: String): Boolean {
            sb.append('"')
            // Fast path: the vast majority of keys/values (field names, ASCII
            // payloads) need no escaping. Append the whole string in one bulk copy
            // instead of N single-char appends, each re-checking capacity — the
            // ensureCapacity/append hotspot. Only fall to per-char on an escape.
            if (firstEscapeIndex(value) < 0) {
                sb.append(value)
                sb.append('"')
                return true
            }
            for (char in value) {
                when {
                    char == '"' -> sb.append("\\\"")
                    char == '\\' -> sb.append("\\\\")
                    char == '\n' -> sb.append("\\n")
                    char == '\r' -> sb.append("\\r")
                    char == '\t' -> sb.append("\\t")
                    char == '\b' -> sb.append("\\b")
                    char == '\u000C' -> sb.append("\\f")
                    char.code < 0x20 -> sb.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                    else -> sb.append(char)
                }
            }
            sb.append('"')
            return true
        }

        /** Index of the first character that needs JSON escaping, or -1 if none do. */
        private fun firstEscapeIndex(value: String): Int {
            for (i in value.indices) {
                val c = value[i]
                if (c == '"' || c == '\\' || c.code < 0x20) return i
            }
            return -1
        }

        fun valueToJsonElement(value: Any?): JsonElement = when (value) {
            null -> JsonNull
            is JsonElement -> value
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Map<*, *> -> buildJsonObject {
                value.forEach { (key, item) -> put(key.toString(), valueToJsonElement(item)) }
            }
            is Iterable<*> -> buildJsonArray { value.forEach { add(valueToJsonElement(it)) } }
            is Array<*> -> buildJsonArray { value.forEach { add(valueToJsonElement(it)) } }
            else -> JsonPrimitive(value.toString())
        }

        fun parseParameters(raw: String): Map<String, List<String>> {
            if (raw.isBlank()) return emptyMap()
            val result = linkedMapOf<String, MutableList<String>>()
            raw.split('&').forEach { pair ->
                if (pair.isEmpty()) return@forEach
                val separator = pair.indexOf('=')
                val key = percentDecode(if (separator < 0) pair else pair.substring(0, separator))
                val value = percentDecode(if (separator < 0) "" else pair.substring(separator + 1))
                result.getOrPut(key) { mutableListOf() }.add(value)
            }
            return result
        }

        /**
         * First decoded value for [name] in a raw query string, scanning rather
         * than building the whole parameter map. A keyed read is the common case
         * (handlers ask for `a`, `b`), and it does not need the map, its per-key
         * lists, or the decoded strings for keys nobody asked about.
         */
        fun queryParamFirst(raw: String, name: String): String? =
            firstValue(raw, name) { start, end -> percentDecode(raw.substring(start, end)) }

        internal fun queryInt(raw: String, name: String): Int? =
            firstValue(raw, name) { start, end ->
                parseDecimal(start, end, { raw[it].code }) {
                    percentDecode(raw.substring(start, end)).toIntOrNull()
                }
            }

        private inline fun <T> firstValue(raw: String, name: String, read: (Int, Int) -> T): T? {
            forEachValue(raw, name) { start, end -> return read(start, end) }
            return null
        }

        /** All decoded values for [name], or null if absent. Allocates only for the match. */
        fun queryParamAll(raw: String, name: String): List<String>? {
            var out: MutableList<String>? = null
            forEachValue(raw, name) { start, end ->
                (out ?: mutableListOf<String>().also { out = it }).add(percentDecode(raw.substring(start, end)))
            }
            return out
        }

        // Never search past '&' for '='. Long runs of valueless keys stay linear.
        private inline fun forEachValue(raw: String, name: String, read: (Int, Int) -> Unit) {
            var start = 0
            while (start < raw.length) {
                var keyEnd = start
                while (keyEnd < raw.length && raw[keyEnd] != '=' && raw[keyEnd] != '&') keyEnd++
                val hasValue = keyEnd < raw.length && raw[keyEnd] == '='
                val value = if (hasValue) keyEnd + 1 else keyEnd
                var end = value
                while (end < raw.length && raw[end] != '&') end++
                if (end > start && matchesDecodedKey(raw, start, keyEnd, name)) read(value, end)
                start = end + 1
            }
        }

        /** True when the raw key span [start,keyEnd) decodes to [name]. Fast path: no `%`/`+`. */
        private fun matchesDecodedKey(raw: String, start: Int, keyEnd: Int, name: String): Boolean {
            var hasEncoding = false
            for (i in start until keyEnd) {
                val c = raw[i]
                if (c == '%' || c == '+') { hasEncoding = true; break }
            }
            if (!hasEncoding) {
                if (keyEnd - start != name.length) return false
                for (i in 0 until name.length) if (raw[start + i] != name[i]) return false
                return true
            }
            return percentDecode(raw.substring(start, keyEnd)) == name
        }

        /**
         * Percent-decoding on the request path, so the common shape — nothing to
         * decode — has to cost nothing.
         *
         * The previous version allocated an `ArrayList<Byte>` (one box per byte)
         * and, for every ordinary character, a one-character `String` and a
         * `ByteArray` to append it. A query like `?a=3&b=4` went through it four
         * times. It showed up in the allocation profile of the arena baseline,
         * where no parameter contains an escape at all.
         */
        fun percentDecode(value: String): String {
            var scan = 0
            while (scan < value.length) {
                val c = value[scan]
                if (c == '%' || c == '+') break
                scan++
            }
            // Nothing to decode: hand back the same string, no allocation.
            if (scan == value.length) return value

            val raw = value.encodeToByteArray()
            val out = ByteArray(raw.size)
            var read = 0
            var write = 0
            while (read < raw.size) {
                val b = raw[read]
                when {
                    b == '+'.code.toByte() -> {
                        out[write++] = ' '.code.toByte()
                        read++
                    }
                    b == '%'.code.toByte() && read + 2 < raw.size -> {
                        val hi = hexDigit(raw[read + 1])
                        val lo = hexDigit(raw[read + 2])
                        if (hi >= 0 && lo >= 0) {
                            out[write++] = ((hi shl 4) or lo).toByte()
                            read += 3
                        } else {
                            out[write++] = b
                            read++
                        }
                    }
                    else -> {
                        out[write++] = b
                        read++
                    }
                }
            }
            return out.decodeToString(0, write)
        }

        private fun hexDigit(b: Byte): Int = when (b) {
            in '0'.code.toByte()..'9'.code.toByte() -> b - '0'.code.toByte()
            in 'a'.code.toByte()..'f'.code.toByte() -> b - 'a'.code.toByte() + 10
            in 'A'.code.toByte()..'F'.code.toByte() -> b - 'A'.code.toByte() + 10
            else -> -1
        }
    }
}

private fun neton.core.component.CorsConfig.allowsOrigin(origin: String): Boolean =
    "*" in allowedOrigins || allowedOrigins.any { it.equals(origin, ignoreCase = true) }

private class BufferedHttpContext(
    private val sourceRequest: BufferedHttpRequest,
    private val method: HttpMethod,
    private val pathParameters: Map<String, String>,
    private val appContext: NetonContext?,
    override val traceId: String,
    liveResponse: HttpResponse? = null,
) : HttpContext {
    // 请求级对象上不用 `by lazy`：每个 lazy 属性都要额外分配一个 Lazy 包装对象并做原子读，
    // 而这些对象每请求一个、只被一个协程用。重算最坏情况只是重复一次廉价计算，
    // 而 Lazy 的分配是每请求必付的。下面 RequestView 同理。
    private var requestView: HttpRequest? = null
    override val request: HttpRequest
        get() = requestView ?: BufferedHttpRequestView(sourceRequest, method, pathParameters,
            appContext?.getOrNull(neton.core.http.ClientAddressResolver::class)).also { requestView = it }

    /** 无 live transport 时的内存缓冲响应；有 live transport 时仅为兼容占位，实际写 [response]。 */
    internal val bufferedResponse: BufferedMemoryResponse? = if (liveResponse == null) BufferedMemoryResponse() else null
    override val response: HttpResponse = liveResponse ?: bufferedResponse!!
    private var sessionOrNull: HttpSession? = null
    override val session: HttpSession
        get() = sessionOrNull ?: MemoryHttpSession("buffered-http-$traceId").also { sessionOrNull = it }
    // 绝大多数请求从不写 attributes（只有安全层命中才写），急切建一个 LinkedHashMap 是白付。
    private var attributesOrNull: MutableMap<String, Any>? = null
    override val attributes: MutableMap<String, Any>
        get() = attributesOrNull ?: mutableMapOf<String, Any>().also { attributesOrNull = it }

    /** attributes 的只读探测：没建过就不建。 */
    internal fun attributeOrNull(key: String): Any? = attributesOrNull?.get(key)

    /** Removing from a map that was never built is a no-op, not a reason to build it. */
    internal fun removeAttributeIfPresent(key: String) {
        attributesOrNull?.remove(key)
    }

    override fun getApplicationContext(): NetonContext? = appContext
}

private val EMPTY_PARAMETERS: Parameters = BufferedParameters(emptyMap())

/** Equivalent to queryParam(name)?.toIntOrNull(), including the first duplicate value. */
public fun HttpRequest.queryIntOrNull(name: String): Int? =
    if (this is BufferedHttpRequestView) queryInt(name) else queryParam(name)?.toIntOrNull()

/** Parse a decimal text body with the same whitespace rules as text().trim(). */
public suspend fun HttpRequest.textIntOrNull(): Int? =
    if (this is BufferedHttpRequestView) textInt() else text().trim().toIntOrNull()

@OptIn(ExperimentalAtomicApi::class)
private class BufferedHttpRequestView(
    private val source: BufferedHttpRequest,
    override val method: HttpMethod,
    private val pathParameters: Map<String, String>,
    private val addressResolver: neton.core.http.ClientAddressResolver?,
) : HttpRequest {
    private var pathOrNull: String? = null
    override val path: String
        get() = pathOrNull ?: BufferedHttpDispatcher.normalizePath(source.path).also { pathOrNull = it }
    private var urlOrNull: String? = null
    override val url: String
        get() = urlOrNull ?: (if (source.query.isEmpty()) path else "$path?${source.query}").also { urlOrNull = it }
    override val version: String get() = source.protocolVersion
    private var headersOrNull: neton.core.http.Headers? = null
    override val headers: neton.core.http.Headers
        get() = headersOrNull ?: MapHeaders(source.headers).also { headersOrNull = it }
    private var queryParamsOrNull: Parameters? = null
    override val queryParams: Parameters
        get() = queryParamsOrNull
            ?: BufferedParameters(BufferedHttpDispatcher.parseParameters(source.query)).also { queryParamsOrNull = it }

    // Keyed reads scan the raw query instead of forcing the full map — the common
    // handler pattern (`queryParam("a")`) then allocates nothing but the decoded
    // value. Once the whole map has been materialised (someone read queryParams),
    // use it, so a mutation-free view stays consistent.
    override fun queryParam(name: String): String? {
        queryParamsOrNull?.let { return it[name] }
        return BufferedHttpDispatcher.queryParamFirst(source.query, name)
    }
    // 无路径参数的路由（跑分用的就是这种）不该为一个空 map 付两次分配。
    private var pathParamsOrNull: Parameters? = null
    override val pathParams: Parameters
        get() = pathParamsOrNull ?: (
            if (pathParameters.isEmpty()) EMPTY_PARAMETERS
            else BufferedParameters(pathParameters.mapValues { listOf(it.value) })
            ).also { pathParamsOrNull = it }
    private var cookiesOrNull: Map<String, Cookie>? = null
    override val cookies: Map<String, Cookie>
        get() = cookiesOrNull ?: parseCookies(source.header("Cookie")).also { cookiesOrNull = it }
    private var remoteAddressOrNull: String? = null
    override val remoteAddress: String
        get() = remoteAddressOrNull ?: (
            source.header("X-Forwarded-For")?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }
                ?: source.remoteAddress
            ).also { remoteAddressOrNull = it }

    /** 真实 socket 对端（不受 XFF 影响）：IP 白名单/可信代理判定必须以此为起点。 */
    override val peerAddress: String get() = source.remoteAddress
    // Most handlers never ask for the address. Only create the synchronized
    // initializer on first access. Concurrent readers must all evaluate the
    // winning Lazy so a stateful resolver runs at most once on success.
    private val addressMemo = if (addressResolver == null) null else AtomicReference<Lazy<String>?>(null)
    override val clientAddress: String
        get() {
            val memo = addressMemo ?: return peerAddress
            memo.load()?.let { return it.value }
            val pending = lazy { checkNotNull(addressResolver).resolve(this) }
            return (memo.compareAndExchange(null, pending) ?: pending).value
        }
    override val isSecure: Boolean
        get() = source.secure ?: (source.header("X-Forwarded-Proto")?.equals("https", ignoreCase = true) == true)

    override suspend fun body(): ByteArray = source.body.copyOf()
    fun queryInt(name: String): Int? {
        queryParamsOrNull?.let { return it[name]?.toIntOrNull() }
        return BufferedHttpDispatcher.queryInt(source.query, name)
    }

    fun textInt(): Int? = decimalBody(source.body)

    override suspend fun text(): String = source.body.decodeToString()
    override suspend fun json(): Any = Json.parseToJsonElement(text())

    /** multipart 解析结果缓存：同一请求内 uploadFiles() / form() 复用同一份字节解析。 */
    private var parsedMultipart: ParsedMultipart? = null

    private fun ensureMultipartParsed(): ParsedMultipart? {
        parsedMultipart?.let { return it }
        val ct = contentType ?: return null
        if (!ct.substringBefore(';').trim().equals("multipart/form-data", ignoreCase = true)) return null
        val parsed = MultipartFormParser.parse(source.body, ct) ?: return null
        parsedMultipart = parsed
        return parsed
    }

    override suspend fun form(): Parameters {
        val ct = contentType?.substringBefore(';')?.trim()
        return when {
            ct.equals("application/x-www-form-urlencoded", ignoreCase = true) ->
                BufferedParameters(BufferedHttpDispatcher.parseParameters(text()))
            ct.equals("multipart/form-data", ignoreCase = true) ->
                ensureMultipartParsed()?.asParameters() ?: BufferedParameters(emptyMap())
            else -> BufferedParameters(emptyMap())
        }
    }

    override suspend fun uploadFiles(): UploadFiles =
        ensureMultipartParsed()?.asUploadFiles() ?: UploadFiles(emptyList())

    private fun parseCookies(header: String?): Map<String, Cookie> {
        if (header.isNullOrBlank()) return emptyMap()
        return header.split(';').mapNotNull { item ->
            val separator = item.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            val name = item.substring(0, separator).trim()
            name to SimpleCookie(name, item.substring(separator + 1).trim())
        }.toMap()
    }
}

private class BufferedMemoryResponse : HttpResponse {
    override var status: HttpStatus = HttpStatus.OK
    override val headers: MutableHeaders = MapMutableHeaders()
    override val isCommitted: Boolean get() = body != null
    internal var body: ByteArray? = null
        private set
    override val bytesOut: Long get() = (body?.size ?: 0).toLong()

    override fun cookie(cookie: Cookie) {
        val value = buildString {
            append(cookie.name).append('=').append(cookie.value)
            cookie.path?.let { append("; Path=").append(it) }
            cookie.domain?.let { append("; Domain=").append(it) }
            cookie.maxAge?.let { append("; Max-Age=").append(it) }
            if (cookie.secure) append("; Secure")
            if (cookie.httpOnly) append("; HttpOnly")
            cookie.sameSite?.let { append("; SameSite=").append(it.name.lowercase().replaceFirstChar(Char::uppercase)) }
        }
        headers.add("Set-Cookie", value)
    }

    override suspend fun write(data: ByteArray) {
        check(!isCommitted) { "Response already committed" }
        body = data.copyOf()
    }

    override suspend fun redirect(url: String, status: HttpStatus) {
        check(!isCommitted) { "Response already committed" }
        this.status = status
        headers["Location"] = url
        body = ByteArray(0)
    }
}

private open class MapHeaders(initialValues: Map<String, List<String>>) : neton.core.http.Headers {
    protected val values: MutableMap<String, MutableList<String>> =
        initialValues.mapValuesTo(linkedMapOf()) { it.value.toMutableList() }

    protected fun actualName(name: String): String? = values.keys.firstOrNull { it.equals(name, true) }
    override fun get(name: String): String? = actualName(name)?.let { values[it]?.firstOrNull() }
    override fun getAll(name: String): List<String> = actualName(name)?.let { values[it].orEmpty() }.orEmpty()
    override fun contains(name: String): Boolean = actualName(name) != null
    override fun names(): Set<String> = values.keys
    override fun toMap(): Map<String, List<String>> = values.mapValues { it.value.toList() }
}

private class MapMutableHeaders : MapHeaders(emptyMap()), MutableHeaders {
    override fun set(name: String, value: String) {
        actualName(name)?.let(values::remove)
        values[name] = mutableListOf(value)
    }

    override fun add(name: String, value: String) {
        val key = actualName(name) ?: name
        values.getOrPut(key) { mutableListOf() }.add(value)
    }

    override fun remove(name: String) {
        actualName(name)?.let(values::remove)
    }

    override fun clear() = values.clear()
}

private class BufferedParameters(
    private val values: Map<String, List<String>>,
) : Parameters {
    override fun get(name: String): String? = values[name]?.firstOrNull()
    override fun getAll(name: String): List<String> = values[name].orEmpty()
    override fun contains(name: String): Boolean = name in values
    override fun names(): Set<String> = values.keys
    override fun toMap(): Map<String, List<String>> = values
}

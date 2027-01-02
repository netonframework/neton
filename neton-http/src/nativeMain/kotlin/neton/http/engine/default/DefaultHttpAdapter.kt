package neton.http.engine.default

import neton.io.net.hasDetachedReceiveOnClose
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.milliseconds
import neton.core.service.ConcurrencyPolicy
import neton.core.service.CapacityExceeded
import neton.core.service.WorkDeadline
import neton.core.service.NetonExecution
import neton.core.service.dispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import neton.core.component.NetonContext
import neton.core.http.adapter.HttpAdapter
import neton.core.http.adapter.HttpCapability
import neton.core.http.adapter.HttpServerConfig
import neton.http.adapter.BufferedHttpDispatcher
import neton.http.adapter.BufferedHttpRequest
import neton.http.adapter.BufferedHttpResponse
import neton.io.bytes.Buffer
import neton.io.core.IoStream
import neton.io.net.AcceptMode
import neton.io.net.GcTuning
import neton.io.net.TcpServerGroup
import neton.io.net.cpuCount
import neton.io.net.listenGroup
import neton.io.net.peerAddress
import neton.io.net.runReactor
import neton.logging.LoggerFactory
import neton.openssl.TlsContext
import neton.tls.tlsAccept
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
// com.netonstream:http shares the package name `neton.http` with the framework (module README,
// "Package rule"). Its types are imported under `Stream*` names so the adapter never has two
// meanings for one simple name.
import neton.http.Body as StreamBody
import neton.http.Frame as StreamFrame
import neton.http.Request as StreamRequest
import neton.http.Response as StreamResponse
import neton.http.Version as StreamVersion
import neton.http.auto.AutoServerConfig
import neton.http.h1.Http1ServerConfig
import neton.http.h1.HttpService
import neton.http.h2.Http2ServerConfig
import neton.http.header.HeaderValue as StreamHeaderValue

/**
 * Engine options that [HttpServerConfig] does not carry. The defaults reproduce hyper4k's shape:
 * one reactor per online core (Tokio's worker count), 16 MiB request bodies.
 *
 * Select non-default options with a lambda instead of the constructor reference:
 * `http({ DefaultHttpAdapter(it, DefaultHttpOptions(reactors = 2)) }) { }`.
 */
public class DefaultHttpOptions(
    /** Reactor threads connections are spread over; one per online core by default. */
    public val reactors: Int = cpuCount(),
    /** How accepted connections reach the reactors (neton-io; ReusePort is Linux/Android only). */
    public val acceptMode: AcceptMode = AcceptMode.Handoff,
    /** Request body limit on HTTP/1 and HTTP/2; beyond it the request is answered with 413. */
    public val maxRequestBodyBytes: Long = DEFAULT_MAX_REQUEST_BODY_BYTES,
    /** Chunks a streaming handler may queue ahead of the connection before `writeChunk` waits. */
    public val streamQueueCapacity: Int = DEFAULT_STREAM_QUEUE_CAPACITY,
    /** Time a client gets to complete the TLS handshake. */
    public val tlsHandshakeTimeoutMillis: Long = DEFAULT_TLS_HANDSHAKE_TIMEOUT_MILLIS,
    public val maxOpenConnections: Int = 16_384,
    public val maxBufferedRequestBytes: Long = 128L * 1024 * 1024,
    public val requestBodyTimeoutMillis: Long = 30_000,
) {
    /** HTTP/2 preface and SETTINGS acknowledgement deadlines, independent of the TLS handshake. Null disables it. */
    public var http2HandshakeTimeoutMillis: Long? = 10_000
    /** Idle time without open streams before graceful shutdown. Null disables it. */
    public var http2IdleTimeoutMillis: Long? = 60_000

    /** Set before constructing the adapter for a dedicated prior-knowledge HTTP/2 cleartext listener. */
    public var h2cOnly: Boolean = false

    init {
        require(reactors >= 1) { "reactors must be >= 1" }
        require(maxRequestBodyBytes in 1..(Int.MAX_VALUE / 2).toLong()) { "invalid request body limit" }
        require(maxOpenConnections > 0) { "maxOpenConnections must be positive" }
        require(maxBufferedRequestBytes >= 2 * maxRequestBodyBytes) {
            "maxBufferedRequestBytes must be at least twice maxRequestBodyBytes (one body plus its resize copy)"
        }
        require(requestBodyTimeoutMillis > 0) { "requestBodyTimeoutMillis must be positive" }
        require(streamQueueCapacity >= 1) { "streamQueueCapacity must be >= 1" }
        require(tlsHandshakeTimeoutMillis > 0) { "tlsHandshakeTimeoutMillis must be positive" }
    }

    public companion object {
        /** hyper4k's `MAX_REQUEST_BODY_BYTES`. */
        public const val DEFAULT_MAX_REQUEST_BODY_BYTES: Long = 16L * 1024 * 1024
        public const val DEFAULT_STREAM_QUEUE_CAPACITY: Int = 8
        public const val DEFAULT_TLS_HANDSHAKE_TIMEOUT_MILLIS: Long = 10_000
    }
}

/**
 * Neton's HTTP engine on the netonstream Kotlin/Native stack: neton-io reactors (com.netonstream:io),
 * HTTP/1.1 and HTTP/2 on one port (com.netonstream:http, hyper-util `auto`), TLS with ALPN
 * (com.netonstream:tls over OpenSSL). Requests go through the framework's shared
 * [BufferedHttpDispatcher], like every other engine.
 *
 * Externally it behaves as the hyper4k adapter does (module README has the table): request timeout
 * → 504, over [HttpServerConfig.maxConnections] concurrent requests → 503, bodies over 16 MiB → 413,
 * gzip by the same policy, graceful stop within min(timeout, 5 s).
 *
 * Ordinary handlers yield to the application worker before business code. DIRECT opts into
 * inline execution. Upgrade acceptance and socket operations always stay on the reactor.
 */
@OptIn(ExperimentalAtomicApi::class, ObsoleteWorkersApi::class)
public class DefaultHttpAdapter(
    private val serverConfig: HttpServerConfig,
    private val options: DefaultHttpOptions = DefaultHttpOptions(),
) : HttpAdapter {
    init {
        require(serverConfig.maxConnections > 0) { "maxConnections must be positive" }
        require(serverConfig.timeout >= 0) { "timeout must not be negative" }
    }

    private val dispatcher = BufferedHttpDispatcher(serverConfig)
    private var appContext: NetonContext? = null
    private var policy = ConcurrencyPolicy()
    private var target: kotlinx.coroutines.CoroutineDispatcher? = Dispatchers.Default
    private var running: ServerRun? = null
    private val lifecycle = Mutex()
    private val bufferedBytes = AtomicLong(0)
    internal var afterWorkerStarted: (suspend () -> Unit)? = null

    /** Concurrent-request admission, hyper4k's semantics: a full house or a stopping server answers 503. */
    private val accepting = AtomicBoolean(true)
    private val activeRequests = AtomicInt(0)
    private val handlerJob = SupervisorJob()
    private val handlerScope = CoroutineScope(handlerJob + Dispatchers.Default)

    /** hyper4k: `timeout = 0` turns the per-request timeout off but keeps a 5 s drain on stop. */
    private val shutdownGraceMillis: Long =
        if (serverConfig.timeout > 0) minOf(serverConfig.timeout, 5_000L) else 5_000L

    private val h2cOnly = options.h2cOnly.also {
        require(!it || serverConfig.tls == null) { "h2c requires a cleartext listener" }
    }
    private val autoConfig = AutoServerConfig(
        // HTTP/1 request bodies are timed by the connection itself (armed only once it has to wait for body bytes);
        // HTTP/2 streams are timed around the read in handle().
        Http1ServerConfig(requireHost = true, maxRequestBodySize = options.maxRequestBodyBytes, bodyReadTimeoutMillis = options.requestBodyTimeoutMillis),
        Http2ServerConfig()
            .handshakeTimeout(options.http2HandshakeTimeoutMillis?.milliseconds)
            .settingsAckTimeout(options.http2HandshakeTimeoutMillis?.milliseconds)
            .idleTimeout(options.http2IdleTimeoutMillis?.milliseconds),
    ).apply { if (h2cOnly) http2Only() }


    override val capabilities: Set<HttpCapability> = setOf(
        HttpCapability.PROTOCOL_UPGRADE,
        HttpCapability.ASYNC_HANDOFF,
        // Earned by tests, not asserted: the conformance suite's streaming checks and the
        // adapter's h2c / TLS-ALPN tests fail the build if either stops holding.
        HttpCapability.STREAMING_RESPONSE,
        HttpCapability.HTTP_2,
    )

    override fun port(): Int = serverConfig.port

    override fun adapterName(): String = "NetonStream"

    override suspend fun start(ctx: NetonContext, onStarted: (suspend (Long) -> Unit)?) {
        val run = lifecycle.withLock {
            check(running == null) { "netonstream server already started" }
            check(!handlerJob.isCancelled) { "a stopped DefaultHttpAdapter cannot be started again" }
            bindContext(ctx)
            GcTuning.fromEnvironment()
            val tlsContext = serverConfig.tls?.let { tls ->
                val certificate = runCatching { readFileBytes(tls.certificatePath) }
                val key = runCatching { readFileBytes(tls.privateKeyPath) }
                if (certificate.isFailure || key.isFailure) {
                    error(
                        "netonstream server failed to start on ${serverConfig.host}:${serverConfig.port} " +
                            "(certificate/key unreadable at ${tls.certificatePath} / ${tls.privateKeyPath})",
                    )
                }
                TlsContext(
                    server = true,
                    certificateChainPem = certificate.getOrThrow(),
                    privateKeyPem = key.getOrThrow(),
                    alpnProtocols = tls.alpnProtocols,
                )
            }
            try {
                ServerRun(this, tlsContext).also { it.start(); running = it }
            } catch (e: Throwable) {
                tlsContext?.close()
                appContext = null
                if (e is CancellationException) throw e
                throw IllegalStateException(
                    "netonstream server failed to start on ${serverConfig.host}:${serverConfig.port} (${e.message ?: e})",
                    e,
                )
            }
        }
        try {
            val coldStart = kotlin.time.Clock.System.now().toEpochMilliseconds() - run.startedAt
            logger()?.info(
                "neton.http.engine.default.started",
                buildMap {
                    put("port", serverConfig.port)
                    put("reactors", options.reactors)
                    serverConfig.tls?.let { put("alpn", it.alpnProtocols.joinToString(",").ifEmpty { "none" }) }
                },
            )
            onStarted?.invoke(coldStart)
            run.stopped.await()
        } finally {
            // Leaving start() for any reason (stop, or the caller's cancellation) must not leave the server behind.
            stop()
        }
    }

    /**
     * Stops admitting requests (503 from now on), stops accepting connections and asks each one to
     * finish gracefully (HTTP/1: no more keep-alive; HTTP/2: GOAWAY), drains in-flight requests for
     * up to min(timeout, 5 s), then closes what is left and cancels the handlers still running.
     */
    override suspend fun stop() {
        withContext(NonCancellable) {
            lifecycle.withLock {
                val run = running ?: return@withLock
                accepting.store(false)
                run.requestStop()
                run.stopped.await()
                handlerJob.cancel()
                withTimeoutOrNull(shutdownGraceMillis) { handlerJob.join() }
                run.tls?.close()
                appContext = null
                running = null
            }
        }
    }

    internal fun bindContext(ctx: NetonContext) {
        appContext = ctx
        policy = ctx.getOrNull<ConcurrencyPolicy>() ?: ConcurrencyPolicy()
        target = (ctx.getOrNull<NetonExecution>() ?: NetonExecution()).dispatcher(policy.http)
        dispatcher.bind(ctx)
    }

    // ---------------------------------------------------------------------------------------------
    // Connections
    // ---------------------------------------------------------------------------------------------

    /** One accepted connection, on its reactor: TLS if configured, then HTTP/1 or HTTP/2 until it ends. */
    @OptIn(kotlin.experimental.ExperimentalNativeApi::class)
    private suspend fun serveConnection(accepted: IoStream, tls: TlsContext?, shutdown: CompletableDeferred<Unit>) {
        // The socket's peer, taken before TLS wraps it; an IPv4 client of a dual-stack listener as IPv4.
        val peer = accepted.peerAddress?.toCanonical()?.ipString() ?: ""
        val stream = if (kotlin.native.Platform.osFamily == kotlin.native.OsFamily.LINUX &&
            (tls != null || !accepted.hasDetachedReceiveOnClose()))
            CancelledReadCloseStream(accepted) else accepted
        val io: IoStream
        val alpn: String?
        if (tls != null) {
            val secured = try {
                withTimeout(options.tlsHandshakeTimeoutMillis) { tlsAccept(stream, tls) }
            } catch (e: TimeoutCancellationException) {
                stream.close()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed handshake is the peer's business, not an error here (hyper4k: the same).
                return
            }
            io = secured
            alpn = secured.alpn
        } else {
            io = stream
            alpn = null
        }
        // Handlers of this connection are children of its own job, attached to the adapter's once per connection. A
        // handler per request attached to one job shared by every reactor made all cores contend on that job's child
        // list (measured: 180 ns per request on one thread, 3.7 us on each of eight).
        val connectionHandlers = SupervisorJob(handlerJob)
        val handlerScope = CoroutineScope(connectionHandlers + Dispatchers.Default)
        var pending: Pair<neton.http.Extensions, neton.core.http.upgrade.UpgradeDecision.Accept>? = null
        val upgrades = !h2cOnly && dispatcher.hasUpgrades
        // HTTP/1 finishes encoding one response before calling the service again.
        // HTTP/2 streams overlap and must never share mutable response headers.
        val h1Headers = neton.http.header.HeaderMap.new()
        val service = object : HttpService {
            private var decimalBuffer: ByteArray? = null
            private var inputScratch: ByteArray? = null
            override val supportsTarget: Boolean get() = true
            override val getLiteral: String? get() = dispatcher.getLiteral
            override val postLiteral: String? get() = dispatcher.postLiteral
            override fun tryBufferedTarget(method: neton.http.Method, path: String, query: String?, output: neton.http.h1.TypedOutput): StreamResponse<out StreamBody>? =
                tryProjectedTarget(method, path, query, neton.http.uri.ShortQuery.NONE, output)

            override fun tryProjectedTarget(method: neton.http.Method, path: String, query: String?, short: neton.http.uri.ShortQuery, output: neton.http.h1.TypedOutput): StreamResponse<out StreamBody>? {
                if (upgrades || target != null ||
                    policy.application != null || policy.observeHttpDispatch != null || serverConfig.timeout > 0) return null
                val empty = output.bodyLength == 0L
                val capacity = minOf(options.maxRequestBodyBytes, 1024L).toInt()
                if (!empty && output.bodyLength > capacity) return null
                val route = dispatcher.synchronous(method.asStr(), path.ifEmpty { "/" }) ?: return null
                if (!accepting.load() || !admit()) return rejection(503, !empty).toStreamResponse(null)
                var reserved = 0L
                try {
                    if (!accepting.load()) return rejection(503, !empty).toStreamResponse(null)
                    val body = if (empty) EMPTY else {
                        if (!reserveBody(2L * capacity)) return rejection(503).toStreamResponse(null)
                        reserved = 2L * capacity
                        if (route.borrowBody) {
                            val data = output.takePayload(capacity, inputScratch) ?: return null
                            inputScratch = data
                            data
                        } else output.takePayload(capacity) ?: return null
                    }
                    val number = route.number
                    if (number != null) {
                        val result = try {
                            connectionHandlers.ensureActive()
                            number.compute(neton.http.adapter.SyncQuery(query ?: "", short = short), body)
                        } catch (t: Throwable) {
                            val failed = NetonStreamLiveResponse(emptyMap(), options.streamQueueCapacity) { }
                            return checkNotNull(handlerFailure(t, StreamRequest(output.snapshotRequest(), neton.http.EmptyBody).toBuffered(body, peer, tls != null, false), failed)).toStreamResponse(null)
                        }
                        // 1..11 bytes, below both compression and queued-body thresholds.
                        // This H1 service cannot re-enter until the encoder has copied the bytes.
                        val encoded = neton.http.adapter.decimalBytes(result, decimalBuffer)
                        val snapshot = checkNotNull(ContentTypeSnapshot.forValue(route.mediaType))
                        check(snapshot.offerTo(output, encoded))
                        decimalBuffer = encoded
                        return null
                    }
                    return renderImmediate(output.snapshotRequest(), route, body, connectionHandlers, peer, tls != null, null, h1Headers, output)
                } finally {
                    release(reserved)
                }
            }

            override suspend fun call(request: StreamRequest<neton.http.Incoming>): StreamResponse<out StreamBody> =
                handle(request, peer, handlerScope, tls != null,
                    if (request.version === StreamVersion.HTTP_11) h1Headers else null,
                    if (upgrades) { decision ->
                        check(pending == null) { "Multiple upgrades on one connection" }
                        pending = request.extensions to decision
                    } else null)
        }
        val connection = if (upgrades) autoConfig.serveConnectionWithUpgrades(io, alpn, service)
            else autoConfig.serveConnection(io, alpn, service)
        try {
            serve(connection, shutdown)
            pending?.let { (extensions, decision) ->
                val upgraded = neton.http.upgradeOn(extensions)
                val executor = currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher
                val transport = DefaultUpgradedConnection(upgraded, executor)
                try { decision.run(transport, shutdown) } finally { transport.close() }
            }
        } finally {
            pending?.second?.release()
            // The connection is over. A handler still answering has no one to answer and is cancelled by its
            // request's watch (handle); one that already ended its streamed body keeps running its own follow-up
            // work. So the job is completed, not cancelled: no new handlers, the running ones decide for themselves.
            connectionHandlers.complete()
        }
    }

    private suspend fun serve(connection: neton.http.auto.AutoConnection, shutdown: CompletableDeferred<Unit>) {
        coroutineScope {
            // Resumes on this connection's reactor, where gracefulShutdown must be called.
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                shutdown.await()
                connection.gracefulShutdown()
            }
            try {
                connection.serve()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A protocol error, a reset, a timeout or a client that went away ends this
                // connection only; the library already sent what the protocol calls for.
            } finally {
                watcher.cancel()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Requests
    // ---------------------------------------------------------------------------------------------

    /**
     * One request: admit it (503 when stopping or full), read the body (413 over the limit), run
     * the handler, answer with a complete or a streamed body.
     *
     * Takes any body so the conformance suite can call it in-process with the library's
     * `FullBody`; the connection hands it its own `Incoming`.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal suspend fun handle(
        request: StreamRequest<out StreamBody>,
        peer: String = "",
        handlerScope: CoroutineScope = this.handlerScope,
        secure: Boolean = false,
        h1Headers: neton.http.header.HeaderMap<neton.http.header.HeaderValue>? = null,
        onUpgrade: ((neton.core.http.upgrade.UpgradeDecision.Accept) -> Unit)? = null,
    ): StreamResponse<out StreamBody> {
        val connectionJob = currentCoroutineContext()[Job]
        if (!accepting.load() || !admit()) {
            return rejection(503, !request.body.isEndStream).toStreamResponse(connectionJob)
        }
        var handedOff = false
        var initialBytes = 0L
        var growth: BodyReservation? = null
        try {
            if (!accepting.load()) return rejection(503, !request.body.isEndStream).toStreamResponse(connectionJob)
            val body = try {
                if (request.body.isEndStream) EMPTY
                else {
                    val capacity = minOf(options.maxRequestBodyBytes, 1024L).toInt()
                    if (!reserveBody(2L * capacity)) return rejection(503).toStreamResponse(connectionJob)
                    initialBytes = 2L * capacity
                    // The native HTTP/1 decoder can consume a complete fixed-length or single-chunk body.
                    // Never bypass the H2 timeout or copy beyond the admitted capacity.
                    val input = request.body
                    val h2 = request.version === StreamVersion.HTTP_2
                    val bufferedBody = if (!h2 && input is neton.http.Incoming) input.takeBufferedPayload(capacity) else null
                    if (bufferedBody != null) bufferedBody else {
                        val grow = BodyReservation(initialBytes)
                        growth = grow
                        if (h2) {
                            withTimeout(options.requestBodyTimeoutMillis) { readBody(input, options.maxRequestBodyBytes, grow) }
                        } else {
                            readBody(input, options.maxRequestBodyBytes, grow)
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                return bodyTimeout(dispatcher).toStreamResponse(connectionJob)
            } catch (e: neton.http.HttpError) {
                if (!e.isTimeout()) throw e
                return bodyTimeout(dispatcher).toStreamResponse(connectionJob)
            } catch (_: BodyBudgetExceeded) {
                return rejection(503).toStreamResponse(connectionJob)
            } ?: return bodyTooLarge(dispatcher).toStreamResponse(connectionJob)
            val acceptEncoding = if (serverConfig.enableCompression) headerString(request, "accept-encoding") else null
            val upgrade = onUpgrade != null && request.extensions.get<neton.http.OnUpgrade>() != null
            // Body limits, admission and the connection lifetime are already
            // established. The outer finally owns all permits on this path.
            if (!upgrade && target == null && policy.application == null && policy.observeHttpDispatch == null &&
                serverConfig.timeout <= 0) {
                val route = dispatcher.synchronous(request.method.asStr(), request.uri.path.ifEmpty { "/" })
                if (route != null) {
                    return checkNotNull(renderImmediate(request.parts, route, body, handlerScope.coroutineContext[Job], peer, secure, acceptEncoding, h1Headers, null))
                }
            }
            val ready = ResponseHandoff()
            val buffered = request.toBuffered(body, peer, secure, upgrade)
            if (buffered.canUpgrade) {
                // Keep reservation and handoff on the connection executor. No detached handler can
                // produce an accepted ticket after the HTTP connection has already been cancelled.
                val result = if (serverConfig.timeout > 0) withTimeout(serverConfig.timeout) { dispatcher.dispatch(buffered) }
                    else dispatcher.dispatch(buffered)
                result.upgrade?.let { decision ->
                    try { requireNotNull(onUpgrade)(decision) } catch (e: Throwable) { decision.release(); throw e }
                }
                return result.toEngine().toStreamResponse(connectionJob)
            }
            val live = NetonStreamLiveResponse(
                corsHeaders = dispatcher.corsHeaders(buffered),
                channelCapacity = options.streamQueueCapacity,
                onStreamStart = ready,
            )
            // Enter the release guard inline even if cancellation races submission. The timeout
            // and shared permit cover the dispatcher wait as well as suspended business work.
            val reserved = growth?.bytes ?: initialBytes
            val scheduler = target
            val budget = policy.application
            val observeDispatch = policy.observeHttpDispatch
            var immediate: EngineResponse? = null
            val handler = if (scheduler == null && budget == null && serverConfig.timeout <= 0) {
                val startMs = dispatcher.requestStart()
                val log = try {
                    handlerScope.coroutineContext.ensureActive()
                    dispatcher.requestContext(buffered, startMs)
                } catch (t: Throwable) {
                    // No request Job owns the reservation yet. The outer finally releases it.
                    return checkNotNull(handlerFailure(t, buffered, live)).toStreamResponse(connectionJob)
                }
                val id = checkNotNull(log[neton.logging.LogContext]?.requestId)
                // Install logging on the request Job itself. Deferred completion also
                // waits for child coroutines before releasing capacity.
                val task = handlerScope.async(log, start = CoroutineStart.UNDISPATCHED) {
                    coroutineContext.ensureActive()
                    observeDispatch?.let { observer ->
                        val start = kotlin.time.TimeSource.Monotonic.markNow()
                        runCatching { observer(start.elapsedNow()) }
                    }
                    dispatcher.dispatchWithLogContext(buffered, live, startMs, id)
                }
                handedOff = true
                if (task.isCompleted) {
                    immediate = finishDirect(task, buffered, live, acceptEncoding, reserved)
                } else {
                    task.invokeOnCompletion {
                        finishDirect(task, buffered, live, acceptEncoding, reserved)?.let(ready::complete)
                    }
                }
                task
            } else {
                handlerScope.launch(scheduler ?: Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        currentCoroutineContext().ensureActive()
                        suspend fun dispatch(): EngineResponse? {
                            val start = observeDispatch?.let { kotlin.time.TimeSource.Monotonic.markNow() }
                            if (scheduler != null) yield()
                            if (start != null) runCatching { observeDispatch(start.elapsedNow()) }
                            return answer(dispatcher.dispatch(buffered, live), live, acceptEncoding)
                        }
                        suspend fun timed(): EngineResponse? = if (serverConfig.timeout > 0) {
                            WorkDeadline.within(serverConfig.timeout.milliseconds) { dispatch() }
                        } else dispatch()
                        val response = if (budget == null) timed() else budget.run { timed() }
                        if (response != null) ready.complete(response)
                    } catch (t: Throwable) {
                        handlerFailure(t, buffered, live)?.let(ready::complete)
                    } finally {
                        release(reserved)
                    }
                }
            }
            handedOff = true
            if (!handler.isCompleted) {
                // The connection ending cancels a handler that is still answering. A handler that already
                // ended its streamed body keeps running: the work after the body (billing, audit) is its own.
                val watch = connectionJob?.invokeOnCompletion { if (!live.bodyFinished) handler.cancel() }
                handler.invokeOnCompletion { watch?.dispose() }
            }
            val response = try {
                immediate ?: ready.await()
            } catch (e: CancellationException) {
                handler.cancel()
                throw e
            }
            response.stream?.bindProducer(handler)
            response.upgrade?.let { decision ->
                try { requireNotNull(onUpgrade)(decision) } catch (e: Throwable) { decision.release(); throw e }
            }
            if (response.stream != null &&
                (request.method.asStr() == "HEAD" || response.status in 100..199 || response.status == 204 || response.status == 304)) {
                response.stream.markGone()
                return EngineResponse(response.status, response.headers, EMPTY).toStreamResponse(connectionJob)
            }
            return response.toStreamResponse(connectionJob, h1Headers)
        } finally {
            if (!handedOff) release(growth?.bytes ?: initialBytes)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun finishDirect(
        task: Deferred<BufferedHttpResponse>,
        request: BufferedHttpRequest,
        live: NetonStreamLiveResponse,
        encoding: String?,
        reserved: Long,
    ): EngineResponse? = try {
        answer(task.getCompleted(), live, encoding)
    } catch (t: Throwable) {
        handlerFailure(t, request, live)
    } finally {
        release(reserved)
    }

    // This path always has a complete response and never starts a stream watcher.
    private fun renderImmediate(
        parts: neton.http.RequestParts, route: neton.http.adapter.SyncRoute, body: ByteArray,
        activeJob: Job?, peer: String, secure: Boolean, acceptEncoding: String?,
        h1Headers: neton.http.header.HeaderMap<neton.http.header.HeaderValue>?,
        output: neton.http.h1.TypedOutput?,
    ): StreamResponse<out StreamBody>? {
        val bytes = try {
            activeJob?.ensureActive()
            route.render(neton.http.adapter.SyncQuery(parts.uri.query ?: ""), body)
        } catch (t: Throwable) {
            val failed = NetonStreamLiveResponse(emptyMap(), options.streamQueueCapacity) { }
            return checkNotNull(handlerFailure(t, StreamRequest(parts, neton.http.EmptyBody).toBuffered(body, peer, secure, false), failed)).toStreamResponse(null)
        }
        val snapshot = ContentTypeSnapshot.forValue(route.mediaType)
        if (output != null && snapshot != null && (!serverConfig.enableCompression || bytes.size < MIN_COMPRESS_BYTES) &&
            snapshot.offerTo(output, bytes)) return null
        val fields = snapshot?.headers
            ?: mapOf("Content-Type" to listOf(route.mediaType))
        val encoding = if (output != null && serverConfig.enableCompression && bytes.size >= MIN_COMPRESS_BYTES)
            parts.header("accept-encoding")?.let(::headerText) else acceptEncoding
        return maybeCompress(serverConfig.enableCompression, encoding,
            EngineResponse(200, fields, bytes)).toStreamResponse(null, h1Headers)
    }

    private fun handlerFailure(t: Throwable, request: BufferedHttpRequest, live: NetonStreamLiveResponse): EngineResponse? {
        val status = when (t) {
            is TimeoutCancellationException -> 504
            is CapacityExceeded, is CancellationException -> 503
            else -> {
                logger()?.error("http.unhandled", fields = mapOf("method" to request.method, "path" to request.path), cause = t)
                500
            }
        }
        return if (live.isStreaming) null else failure(status)
    }

    private fun answer(
        result: BufferedHttpResponse,
        live: NetonStreamLiveResponse,
        acceptEncoding: String?,
    ): EngineResponse? {
        return when {
            result.upgrade != null -> result.toEngine()
            live.isStreaming -> null
            live.isCommitted -> maybeCompress(serverConfig.enableCompression, acceptEncoding, live.completeResponse())
            else -> maybeCompress(serverConfig.enableCompression, acceptEncoding, result.toEngine())
        }
    }

    // Allocate the growth callback only when a body actually needs the frame reader.
    private inner class BodyReservation(initial: Long) : (Int) -> Unit {
        var bytes = initial
            private set

        override fun invoke(capacity: Int) {
            val required = 2L * capacity
            if (required <= bytes) return
            if (!reserveBody(required - bytes)) throw BodyBudgetExceeded()
            bytes = required
        }
    }

    private fun reserveBody(bytes: Long): Boolean {
        while (true) {
            val used = bufferedBytes.load()
            if (bytes > options.maxBufferedRequestBytes - used) return false
            if (bufferedBytes.compareAndSet(used, used + bytes)) return true
        }
    }

    /** One more request in flight, unless [HttpServerConfig.maxConnections] are (hyper4k: 503 when full). */
    private fun admit(): Boolean {
        val max = serverConfig.maxConnections
        while (true) {
            val n = activeRequests.load()
            if (n >= max) return false
            if (activeRequests.compareAndSet(n, n + 1)) return true
        }
    }

    private fun release(reservation: Long = 0) {
        if (reservation != 0L) bufferedBytes.addAndFetch(-reservation)
        activeRequests.addAndFetch(-1)
    }

    /** Requests admitted and not yet finished (streams included). */
    internal val inFlightRequests: Int get() = activeRequests.load()

    /** Tests: per-connection handler jobs still attached (each one leaves when its connection ends). */
    internal val connectionHandlerJobs: Int get() = handlerJob.children.count()
    internal val reservedRequestBytes: Long get() = bufferedBytes.load()

    private fun rejection(status: Int, close: Boolean = true): EngineResponse {
        val response = failure(status)
        return if (close) EngineResponse(response.status, response.headers + ("Connection" to listOf("close")), response.body) else response
    }

    private fun failure(status: Int): EngineResponse =
        dispatcher.transportFailureResponse(status).toEngine()

    private fun logger() = appContext?.getOrNull(LoggerFactory::class)?.get("neton.http")

    /**
     * Runs the reactors on a thread of their own: [HttpAdapter.start] is called inside the
     * application's `runBlocking`, and neton-io's reactor 0 blocks the thread it runs on.
     */
    private class ServerRun(val adapter: DefaultHttpAdapter, val tls: TlsContext?) {
        val startedAt = kotlin.time.Clock.System.now().toEpochMilliseconds()
        private val bound = CompletableDeferred<Unit>()
        private val stopRequested = CompletableDeferred<Unit>()
        private val shutdownSignal = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        private val worker = Worker.start(name = "neton-stream-reactor-0")

        suspend fun start() {
            worker.execute(TransferMode.SAFE, { this }) { it.serveOnThisThread() }
            try {
                adapter.afterWorkerStarted?.invoke()
                bound.await()
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    requestStop()
                    stopped.await()
                }
                throw e
            }
        }

        fun requestStop() {
            stopRequested.complete(Unit)
        }

        private fun serveOnThisThread() {
            try {
                runReactor {
                    val options = adapter.options
                    val group: TcpServerGroup = try {
                        listenGroup(
                            host = adapter.serverConfig.host,
                            port = adapter.serverConfig.port,
                            reactors = options.reactors,
                            acceptMode = options.acceptMode,
                            maxConnections = options.maxOpenConnections,
                        )
                    } catch (e: Throwable) {
                        bound.completeExceptionally(e)
                        return@runReactor
                    }
                    bound.complete(Unit)
                    val serving = launch {
                        group.serve { stream -> adapter.serveConnection(stream, tls, shutdownSignal) }
                    }
                    stopRequested.await()
                    // Stop accepting, then let every connection wind down on its own reactor.
                    group.close()
                    shutdownSignal.complete(Unit)
                    withTimeoutOrNull(adapter.shutdownGraceMillis) {
                        while (adapter.activeRequests.load() > 0 || group.activeConnections > 0) delay(DRAIN_POLL_MILLIS)
                    }
                    // hyper4k aborts the connections that are left once the grace period is over.
                    group.shutdown(0)
                    serving.join()
                    group.awaitWorkers()
                }
            } catch (e: Throwable) {
                bound.completeExceptionally(e)
            } finally {
                stopped.complete(Unit)
                worker.requestTermination(processScheduledJobs = false)
            }
        }
    }

    private companion object {
        const val DRAIN_POLL_MILLIS = 5L
    }
}

private class BodyBudgetExceeded : Exception()

/** Reads the whole request body; null when it is over [limit] (HTTP/2, or a body without the h1 limit). */
internal suspend fun readBody(body: StreamBody, limit: Long, reserveCapacity: (Int) -> Unit): ByteArray? {
    if (body.isEndStream) return EMPTY
    val declared = body.exactLength
    if (declared > limit) return null
    val initialCapacity = if (declared in 1..limit) declared.toInt() else 0
    if (initialCapacity > 0) {
        reserveCapacity(initialCapacity)
        if (body is neton.http.Incoming) body.takeBufferedBody(initialCapacity)?.let { return it }
    }
    var out = if (initialCapacity > 0) ByteArray(initialCapacity) else EMPTY
    var size = 0
    while (true) {
        // An HTTP/1 body over Http1ServerConfig.maxRequestBodySize throws the library's
        // UserBodyTooLarge here; the connection answers that with 413 and closes, so it propagates.
        val frame = body.nextFrame() ?: break
        if (frame !is StreamFrame.Data) continue
        val bytes = frame.bytes
        if (bytes.size == 0) continue
        if (size.toLong() + bytes.size > limit) return null
        if (size + bytes.size > out.size) {
            // A small chunked body often fits in its first data frame. Copy it once into an
            // exactly sized array; only subsequent frames need geometric growth and a final trim.
            val capacity = if (out.isEmpty()) bytes.size
                else minOf(limit.toInt(), maxOf(out.size * 2, size + bytes.size, 1024))
            reserveCapacity(capacity)
            out = if (size == 0) ByteArray(capacity) else out.copyOf(capacity)
        }
        bytes.copyInto(out, size)
        size += bytes.size
    }
    return if (size == out.size) out else out.copyOf(size)
}

private val EMPTY = ByteArray(0)

// Reactor-confined. HTTP/1 cancels its disconnect watch immediately before close.
// In neton-io 0.4.1 the io_uring read slot remains busy until the cancellation CQE.
// Don't return that descriptor number to accept() while the old read still owns it.
internal class CancelledReadCloseStream(private val stream: IoStream) : IoStream by stream {
    private var reader: Job? = null
    private var closing = false

    override suspend fun read(dst: Buffer): Int {
        check(reader == null) { "Concurrent stream read" }
        reader = currentCoroutineContext()[Job]
        try {
            return stream.read(dst)
        } finally {
            reader = null
            if (closing) stream.close()
        }
    }

    override fun close() {
        if (closing) return
        // A live reader may need close itself to wake it (e.g. graceful shutdown).
        if (reader?.isCancelled == true) closing = true else stream.close()
    }
}

/**
 * A client that does not finish sending its body within `requestBodyTimeoutMillis`: 408 (RFC 9110
 * §15.5.9, the client was too slow), not 504, which names a timeout of the server's own upstream.
 * The body is left unread, so the connection closes.
 */
private fun bodyTimeout(dispatcher: BufferedHttpDispatcher): EngineResponse {
    val response = dispatcher.transportFailureResponse(408).toEngine()
    return EngineResponse(response.status, response.headers + ("Connection" to listOf("close")), response.body)
}

/** An oversized body is answered with the 413 `PAYLOAD_TOO_LARGE` envelope, before the handler is involved. */
private fun bodyTooLarge(dispatcher: BufferedHttpDispatcher): EngineResponse =
    dispatcher.transportFailureResponse(413).toEngine()

/**
 * The library request as the framework's [BufferedHttpRequest]. Header lookups go straight to the
 * library's [neton.http.header.HeaderMap] (case-insensitive); the full map is only built when
 * something asks for all headers, as the hyper4k adapter does.
 *
 * [peer] is the socket's peer IP (empty in-process); the framework prefers X-Forwarded-For for
 * `remoteAddress` and keeps the socket peer as `peerAddress`.
 */
private fun StreamRequest<*>.toBuffered(body: ByteArray, peer: String, secure: Boolean, canUpgrade: Boolean): BufferedHttpRequest {
    val head = this.parts
    val uri = this.uri
    return BufferedHttpRequest(
        method = method.asStr(),
        path = uri.path.ifEmpty { "/" },
        query = uri.query ?: "",
        body = body,
        remoteAddress = peer,
        protocolVersion = when (version) {
            StreamVersion.HTTP_10 -> "HTTP/1.0"
            StreamVersion.HTTP_11 -> "HTTP/1.1"
            else -> "HTTP/2"
        },
        secure = secure,
        canUpgrade = canUpgrade,
        singleHeader = { name -> head.header(name)?.let(::headerText) },
        headersProvider = {
            val map = LinkedHashMap<String, MutableList<String>>()
            head.headers.forEach { name, value -> map.getOrPut(name.asStr()) { ArrayList(1) }.add(headerText(value)) }
            map
        },
    )
}

private fun headerString(request: StreamRequest<*>, name: String): String? = request.parts.header(name)?.let(::headerText)

/** Header bytes as text; values outside visible ASCII are decoded as UTF-8 rather than dropped. */
private fun headerText(value: StreamHeaderValue): String = value.tryToStr() ?: value.asBytes().decodeToString()

private fun BufferedHttpResponse.toEngine(): EngineResponse = EngineResponse(status, headers, body, upgrade = upgrade)

@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package neton.http.diagnostics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import neton.core.Neton
import neton.core.component.NetonComponent
import neton.core.component.NetonContext
import neton.core.http.HttpMethod
import neton.core.http.RouteCompletion
import neton.core.http.RouteCompletionObserver
import neton.core.http.RoutePhase
import neton.core.http.RouteResult
import neton.core.http.routeLifecycle
import neton.logging.LogContext
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.incrementAndFetch

/** A matched route dispatch, not proof of delivery to the client. Never use its trace ID as a metric label. */
data class HttpRouteDiagnostic(
    val traceId: String,
    val method: HttpMethod,
    val routePattern: String,
    val phase: RoutePhase,
    val result: RouteResult,
    val httpStatus: Int?,
    val durationMillis: Long,
    val handlerEntered: Boolean,
)

fun interface HttpRouteDiagnosticExporter {
    /** Called serially off the request executor. Use cancellable I/O and bound any external work. */
    suspend fun export(event: HttpRouteDiagnostic)
}

/** Samples excluded by configuration are not counted. Dropped events did not complete export. */
data class HttpRouteDiagnosticCounts(val exported: Long, val dropped: Long, val failed: Long)

interface HttpRouteDiagnostics {
    fun counts(): HttpRouteDiagnosticCounts
}

/**
 * Opt in to local HTTP diagnostics. The application owns the exporter; this does not propagate
 * incoming request IDs or tracing headers. Sampled calls never wait for export capacity.
 */
fun Neton.LaunchBuilder.httpRouteDiagnostics(
    exporter: HttpRouteDiagnosticExporter,
    capacity: Int = 256,
    shutdownMillis: Long = 1_000,
    sampleEvery: Int = 1,
) = install(HttpRouteDiagnosticsComponent(exporter, capacity, shutdownMillis, sampleEvery)) {}

internal class HttpRouteDiagnosticsComponent(
    private val exporter: HttpRouteDiagnosticExporter,
    private val capacity: Int,
    private val shutdownMillis: Long,
    private val sampleEvery: Int,
) : NetonComponent<Unit> {
    init {
        require(capacity in 1..65_536)
        require(shutdownMillis in 1..30_000)
        require(sampleEvery in 1..10_000)
    }

    override fun defaultConfig() = Unit

    override suspend fun init(ctx: NetonContext, config: Unit) {
        val buffer = RouteDiagnosticBuffer(exporter, capacity, sampleEvery)
        ctx.routeLifecycle().observe("neton.http.diagnostics", buffer)
        ctx.bind(HttpRouteDiagnostics::class, buffer)
    }

    override suspend fun start(ctx: NetonContext) = buffer(ctx).start()
    override suspend fun stop(ctx: NetonContext) = buffer(ctx).stop(shutdownMillis)

    private fun buffer(ctx: NetonContext) = ctx.get<HttpRouteDiagnostics>() as RouteDiagnosticBuffer
}

private class RouteDiagnosticBuffer(
    exporter: HttpRouteDiagnosticExporter,
    capacity: Int,
    private val sampleEvery: Int,
) : RouteCompletionObserver, HttpRouteDiagnostics {
    private val exported = AtomicLong(0)
    private val dropped = AtomicLong(0)
    private val failed = AtomicLong(0)
    private val queue = Channel<HttpRouteDiagnostic>(capacity, onUndeliveredElement = { dropped.incrementAndFetch() })
    // Independent of request and application teardown jobs: stop joins only up to its budget.
    private val worker = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
        for (event in queue) {
            try {
                withContext(LogContext(traceId = event.traceId, requestId = event.traceId)) {
                    exporter.export(event)
                }
                exported.incrementAndFetch()
            } catch (failure: CancellationException) {
                if (!currentCoroutineContext().isActive) {
                    dropped.incrementAndFetch()
                    throw failure
                }
                failed.incrementAndFetch()
            } catch (_: Throwable) {
                failed.incrementAndFetch()
            }
        }
    }

    override fun observe(completion: RouteCompletion) {
        if (sampleEvery != 1 && completion.invocationId.hashCode() % sampleEvery != 0) return
        val event = HttpRouteDiagnostic(
            completion.invocationId, completion.endpoint.method, completion.endpoint.pattern, completion.phase,
            completion.result, completion.httpStatus, completion.durationMillis, completion.handlerEntered,
        )
        if (queue.trySend(event).isFailure) dropped.incrementAndFetch()
    }

    fun start() { worker.start() }

    suspend fun stop(timeoutMillis: Long) {
        queue.close()
        try {
            withTimeoutOrNull(timeoutMillis) { worker.join() }
        } finally {
            worker.cancel()
            queue.cancel()
        }
    }

    override fun counts() = HttpRouteDiagnosticCounts(exported.load(), dropped.load(), failed.load())
}

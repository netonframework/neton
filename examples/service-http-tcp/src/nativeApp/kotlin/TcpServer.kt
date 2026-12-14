@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package sample

import kotlin.concurrent.atomics.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import neton.core.annotations.Service
import neton.core.config.ConfigLoader
import neton.core.messaging.*
import neton.core.service.*
import neton.net.MessageEndpoint
import neton.net.serve
import neton.io.core.IoStream
import neton.io.net.listenGroup
import neton.io.net.runReactor

@Service("demo")
class DemoService(
    private val context: ServiceContext,
    private val handler: StatusHandler,
    private val readiness: ServiceReadiness,
) : DrainableService {
    private lateinit var server: TcpServer

    override suspend fun init() {
        server = TcpServer(context, DemoDispatcher(handler), readiness)
    }

    override suspend fun run() = server.run()
    override suspend fun beforeDrain() { if (::server.isInitialized) server.shutdown() }
}

private class TcpServer(
    private val context: ServiceContext,
    dispatcher: DemoDispatcher,
    private val readiness: ServiceReadiness,
) {
    private val args = context.application.args
    private val config = ConfigLoader.loadModuleConfig("demo", environment = ConfigLoader.resolveEnvironment(args), args = args)
    private val port = ConfigLoader.getInt(config, "port").also { require(it in 1..65535) }
    private val sequence = AtomicLong(0)
    private val pipeline = MessagePipeline(
        dispatcher, context.worker,
        maxInFlight = ConfigLoader.getInt(config, "maxInFlight"),
        queueCapacity = ConfigLoader.getInt(config, "queueCapacity"),
        interceptors = listOf(Authenticate),
        policy = MessagePolicy(
            queueTimeout = 1.seconds,
            executionTimeout = 5.seconds,
            mapFailure = { failure ->
                when (failure) {
                    is EmptyStatus -> "EMPTY"
                    is ServiceUnavailableException -> "UNAVAILABLE"
                    is MessageOverloadedException -> "BUSY"
                    is MessageTimeoutException -> "TIMEOUT"
                    else -> throw failure
                }
            },
        ),
    )

    private val endpoint = MessageEndpoint(DemoCodec, pipeline, maxFrameBytes = 4098)

    private suspend fun onConnection(stream: IoStream) {
        val session = DemoSession(context, sequence.addAndFetch(1).toString())
        endpoint.serve(stream, session)
    }

    private val stopping = CompletableDeferred<Unit>()

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    suspend fun run() {
        // runReactor owns a thread until it exits. Keep the Core event loop free to handle SIGTERM.
        newSingleThreadContext("demo-reactor").use { thread ->
            coroutineScope {
                val worker = async(thread) { serve() }
                try {
                    worker.await()
                } finally {
                    // Also covers cancellation during startup, before beforeDrain can be called.
                    stopping.complete(Unit)
                }
            }
        }
    }

    fun shutdown() {
        stopping.complete(Unit)
    }

    private fun serve() = runReactor {
        val group = listenGroup("127.0.0.1", port, reactors = 2, maxConnections = 128)
        val accepting = async { group.serve(::onConnection) }
        try {
            println("TCP demo listening on 127.0.0.1:$port")
            readiness.ready()
            select<Unit> {
                stopping.onAwait { }
                accepting.onAwait { error("TCP listener exited unexpectedly") }
            }
        } finally {
            withContext(NonCancellable) {
                group.shutdown(gracefulTimeoutMillis = 500)
                accepting.join()
                group.awaitWorkers()
            }
        }
    }
}

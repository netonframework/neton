package sample

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import neton.application.Neton
import neton.core.annotations.Logic
import neton.core.annotations.Service
import neton.core.component.NetonContext
import neton.core.config.ConfigLoader
import neton.core.service.DrainableService
import neton.core.service.ServiceReadiness
import neton.core.service.ServiceContext
import neton.io.bytes.Buffer
import neton.io.core.IoStream
import neton.io.net.listenGroup
import neton.io.net.runReactor

fun main(args: Array<String>) = Neton.run(args)

@Logic
class EchoSettings(ctx: NetonContext) {
    private val config = ConfigLoader.loadModuleConfig(
        "echo", environment = ConfigLoader.resolveEnvironment(ctx.args), args = ctx.args,
    )
    private fun int(key: String, fallback: Int) =
        if (ConfigLoader.hasConfig(config, key)) ConfigLoader.getInt(config, key) else fallback

    val port = int("port", 19090).also { require(it in 1..65535) }
    val maxConnections = int("maxConnections", 256).also { require(it > 0) }
}

@Logic
class EchoLogic {
    // Each connection stays on its owning reactor. TCP reads do not delimit messages.
    suspend fun handle(stream: IoStream, context: ServiceContext) {
        val buffer = Buffer(4096)
        while (true) {
            buffer.clear()
            if (stream.read(buffer) < 0) return
            if (!context.accepting.value) return
            stream.write(buffer)
        }
    }
}

@Service("echo")
class EchoService(
    private val context: ServiceContext,
    private val settings: EchoSettings,
    private val logic: EchoLogic,
    private val readiness: ServiceReadiness,
) : DrainableService {
    private val stopping = CompletableDeferred<Unit>()

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    override suspend fun run() {
        // runReactor owns a thread until it exits. Keep the Core event loop free to handle SIGTERM.
        newSingleThreadContext("echo-reactor").use { thread ->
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

    override suspend fun beforeDrain() {
        stopping.complete(Unit)
    }

    private fun serve() = runReactor {
        val group = listenGroup("127.0.0.1", settings.port, reactors = 1, maxConnections = settings.maxConnections)
        val accepting = async { group.serve { stream -> logic.handle(stream, context) } }
        try {
            println("TCP echo listening on 127.0.0.1:${settings.port}")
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

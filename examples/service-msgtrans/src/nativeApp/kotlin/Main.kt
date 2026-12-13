package sample

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import msgtrans.transport.ConnectionConfig
import msgtrans.transport.Transport
import neton.application.Neton
import neton.core.annotations.*
import neton.core.config.ConfigLoader
import neton.core.messaging.*
import neton.core.service.*
import neton.io.net.runReactor

fun main(args: Array<String>) = Neton.run(args)

@Logic
class EchoLogic {
    fun echo(bytes: ByteArray): ByteArray = bytes
}

@Handler
class EchoHandler(private val logic: EchoLogic) : MessageHandler<ServiceContext, ByteArray, ByteArray> {
    override suspend fun handle(context: ServiceContext, message: ByteArray): ByteArray =
        logic.echo(message)
}

@Dispatcher
class EchoDispatcher(private val handler: EchoHandler) : MessageDispatcher<ServiceContext, ByteArray, ByteArray> {
    override suspend fun dispatch(context: ServiceContext, message: ByteArray): ByteArray =
        handler.handle(context, message)
}

@Service("rpc")
class RpcService(
    private val context: ServiceContext,
    private val readiness: ServiceReadiness,
    dispatcher: EchoDispatcher,
) : DrainableService {
    private val stopping = CompletableDeferred<Unit>()
    private val pipeline = MessagePipeline(dispatcher, context.worker, maxInFlight = 16, queueCapacity = 16)

    override suspend fun beforeDrain() { stopping.complete(Unit) }

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    override suspend fun run() {
        val args = context.application.args
        val config = ConfigLoader.loadModuleConfig("rpc", environment = ConfigLoader.resolveEnvironment(args), args = args)
        val port = ConfigLoader.getInt(config, "port")
        require(port in 1..65535)
        newSingleThreadContext("rpc-reactor").use { thread ->
            coroutineScope {
                val server = async(thread) { listen(port) }
                try { server.await() } finally { stopping.complete(Unit) }
            }
        }
    }

    private fun listen(port: Int) = runReactor {
        val connections = SupervisorJob(currentCoroutineContext().job)
        try {
            val server = Transport.bind(
                CoroutineScope(currentCoroutineContext() + connections), "127.0.0.1", port,
                ConnectionConfig(
                    inboundCapacity = 2, mailboxCapacity = 2, maxPayloadLength = 65536,
                    maxOutboundBytes = 131072, maxDecompressedPayloadLength = 65536,
                ),
                reactors = 2,
            ) { connection ->
                connection.onRequest { bytes, _ ->
                    try {
                        pipeline.dispatch(context, bytes)
                    } catch (_: ServiceUnavailableException) {
                        "UNAVAILABLE".encodeToByteArray()
                    } catch (_: MessageOverloadedException) {
                        "BUSY".encodeToByteArray()
                    }
                }
            }
            val accepting = async { server.acceptLoop() }
            try {
                readiness.ready()
                select<Unit> {
                    stopping.onAwait { }
                    accepting.onAwait { error("msgtrans listener exited") }
                }
            } finally {
                withContext(NonCancellable) {
                    server.close()
                    connections.cancelAndJoin()
                    accepting.cancelAndJoin()
                    server.awaitReactors()
                }
            }
        } finally {
            connections.cancel()
        }
    }
}

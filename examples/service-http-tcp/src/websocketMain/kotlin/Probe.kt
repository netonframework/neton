@file:OptIn(neton.websocket.spi.ExperimentalWebSocketEngineApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package sample.probe

import kotlin.concurrent.atomics.AtomicInt
import kotlinx.coroutines.flow.collect
import neton.application.Neton
import neton.core.annotations.Controller
import neton.websocket.WebSocketMessage
import neton.websocket.WebSocketSession
import neton.websocket.annotations.WebSocket
import neton.websocket.websocket
import sample.StatusLogic

fun main(args: Array<String>) = Neton.run(args) {
    websocket {
        queueCapacity = 1
        maxSuspendedSends = 1
        writeTimeoutMillis = 10000
    }
}

// One process-wide probe, shared by the slow client and the independent monitor.
private val progress = AtomicInt(-1)

@Controller("/probe")
class StatusSocket(private val logic: StatusLogic) {

    @WebSocket("/status")
    suspend fun status(session: WebSocketSession) {
        session.incoming.collect { message ->
            when ((message as? WebSocketMessage.Text)?.value) {
                "PROGRESS" -> session.send(progress.load().toString())
                "SLOW" -> if (progress.compareAndSet(-1, 0)) {
                    try {
                        val block = WebSocketMessage.Binary(ByteArray(8192))
                        repeat(4096) {
                            session.send(block)
                            progress.store(it + 1)
                        }
                    } finally {
                        progress.store(-1)
                    }
                }
                else -> session.send(logic.read())
            }
        }
    }
}

@file:OptIn(neton.websocket.spi.ExperimentalWebSocketEngineApi::class)

package sample.probe

import kotlinx.coroutines.flow.collect
import neton.application.Neton
import neton.core.annotations.Controller
import neton.websocket.WebSocketSession
import neton.websocket.annotations.WebSocket
import neton.websocket.websocket
import sample.StatusLogic

fun main(args: Array<String>) = Neton.run(args) { websocket { } }

@Controller("/probe")
class StatusSocket(private val logic: StatusLogic) {
    @WebSocket("/status")
    suspend fun status(session: WebSocketSession) {
        session.incoming.collect { session.send(logic.read()) }
    }
}

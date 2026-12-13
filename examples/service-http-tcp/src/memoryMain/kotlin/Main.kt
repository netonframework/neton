package sample

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.application.Neton
import neton.core.annotations.*
import neton.http.http
import neton.routing.routing

fun main(args: Array<String>) = Neton.run(args) {
    http { port = 18080 }
    routing { }
}

/** Single-entry cache shared across both transports. */
@Logic
class StatusLogic {
    private val lock = Mutex()
    private var cached = "empty"

    suspend fun read(): String = lock.withLock { cached }
    suspend fun update(value: String) = lock.withLock { cached = value }
}

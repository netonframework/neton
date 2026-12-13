package sample

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import neton.application.Neton
import neton.core.annotations.*

fun main(args: Array<String>) = Neton.run(args)

/** Single-entry cache shared across both transports. */
@Logic
class StatusLogic {
    private val lock = Mutex()

    private var cached = "empty"

    suspend fun checkBackend(): String = read()

    suspend fun read(): String = lock.withLock { cached }
    suspend fun update(value: String) = lock.withLock { cached = value }
}

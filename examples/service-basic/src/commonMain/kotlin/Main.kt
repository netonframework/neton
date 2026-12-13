package sample

import kotlinx.coroutines.CompletableDeferred
import neton.application.Neton
import neton.core.annotations.Logic
import neton.core.annotations.Service
import neton.core.service.NetonService
import neton.core.service.ServiceReadiness

@Logic
class SharedState {
    val message = CompletableDeferred<String>()
}

@Service
class InboxService(private val state: SharedState, private val readiness: ServiceReadiness) : NetonService {
    override suspend fun run() {
        readiness.ready()
        println(state.message.await())
    }
}

@Service(dependsOn = ["inbox"])
class ProducerService(private val state: SharedState) : NetonService {
    override suspend fun run() {
        state.message.complete("Service message received")
    }
}

fun main(args: Array<String>) = Neton.run(args)

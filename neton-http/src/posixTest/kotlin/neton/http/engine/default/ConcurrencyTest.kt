package neton.http.engine.default

import kotlinx.coroutines.*
import neton.core.messaging.MessageExecution
import neton.core.service.*
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class ConcurrencyTest {
    @Test fun configuredCpuDispatcherAndDeadlineReachTheRoute() = runBlocking {
        val observed = CompletableDeferred<kotlin.time.Duration>()
        val cpu = Dispatchers.Default.limitedParallelism(1)
        val server = startServer(listOf(get("/check") {
            val deadline = WorkDeadline.remainingOrNull()
            check(currentCoroutineContext()[ContinuationInterceptor] === cpu)
            check(deadline != null && deadline <= 5.seconds)
            it.response.text("ok")
            null
        }), setup = {
            bind(NetonExecution(cpu = cpu))
            bind(ConcurrencyPolicy(http = MessageExecution.CPU, observeHttpDispatch = {
                observed.complete(it)
                error("observer failure")
            }))
        }, config = { neton.core.http.adapter.HttpServerConfig(port = it, timeout = 5000) })
        try {
            assertEquals(200, clientRequest(server.port, "/check", false).status)
            assertFalse(withTimeout(1000) { observed.await() }.isNegative())
        } finally { server.stop() }
    }

    @Test fun sharedBudgetAndDownstreamPressureRejectThenRecover() = runBlocking {
        val global = WorkBudget("app", 1)
        val db = WorkBudget("database", 1)
        val server = startServer(listOf(get("/check") { request ->
            db.run { request.response.text("ok") }
            null
        }), setup = { bind(ConcurrencyPolicy(application = global)) })
        try {
            global.run { assertEquals(503, clientRequest(server.port, "/check", false).status) }
            db.run { assertEquals(503, clientRequest(server.port, "/check", true).status) }
            assertEquals(200, clientRequest(server.port, "/check", false).status)
            assertEquals(1L, global.snapshot().rejected)
            assertEquals(1L, db.snapshot().rejected)
            assertEquals(0, global.snapshot().active)
        } finally { server.stop() }
    }
}

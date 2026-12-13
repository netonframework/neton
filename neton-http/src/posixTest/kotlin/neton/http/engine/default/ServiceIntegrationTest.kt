package neton.http.engine.default

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import neton.core.Neton
import neton.core.component.NetonContext
import neton.core.http.adapter.HttpAdapter
import neton.core.http.adapter.HttpServerConfig
import neton.core.interfaces.ConfiguredRouteGroups
import neton.core.interfaces.RequestEngine
import neton.core.module.ModuleInitializer
import neton.core.service.NetonService
import neton.core.service.ServiceRegistry
import kotlin.test.*

class ServiceIntegrationTest {
    private class Shared {
        val message = CompletableDeferred<String>()
        val finish = CompletableDeferred<Unit>()
    }

    @Test
    fun httpReadsServiceStateAndRequiredFailureStopsRealListener() {
        ignoreSigpipe()
        val port = freePort()
        val adapter = DefaultHttpAdapter(HttpServerConfig(port = port, host = "127.0.0.1"), DefaultHttpOptions(reactors = 1))
        var stopped = 0
        val fixture = object : ModuleInitializer {
            override val moduleId = "mixed"
            override fun initialize(ctx: NetonContext) {
                ctx.bind(Shared())
                ctx.bind(HttpAdapter::class, adapter)
                ctx.bind(ConfiguredRouteGroups(emptySet()))
                val endpoint = get("/state") { request ->
                    request.response.text(ctx.get<Shared>().message.await())
                    null
                }
                ctx.bind(RequestEngine::class, FixtureRequestEngine(listOf(endpoint)))
                ctx.get<ServiceRegistry>().register("worker") {
                    object : NetonService {
                        override suspend fun run() {
                            ctx.get<Shared>().message.complete("from worker")
                            withTimeout(10_000) { ctx.get<Shared>().finish.await() }
                            error("worker exited")
                        }
                        override suspend fun stop() { stopped++ }
                    }
                }
            }
        }
        val failure = assertFailsWith<IllegalStateException> {
            Neton.run(emptyArray()) {
                modules(fixture)
                onReady {
                    val client = RawClient(port)
                    try {
                        client.send(getRequest("/state"))
                        val response = client.readResponse()
                        assertEquals(200, response.status)
                        assertEquals("from worker", response.text)
                    } finally {
                        client.close()
                    }
                    get<Shared>().finish.complete(Unit)
                }
            }
        }
        assertEquals("worker exited", failure.message)
        assertEquals(1, stopped)
    }
}

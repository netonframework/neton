package neton.core.service

import kotlinx.coroutines.*
import neton.core.Neton
import neton.core.component.NetonContext
import neton.core.event.DomainEventBus
import neton.core.event.DomainEventListener
import neton.core.module.ModuleInitializer
import kotlin.test.*

class ServiceContractTest {
    private fun module(block: (NetonContext) -> Unit) = object : ModuleInitializer {
        override val moduleId = "fixtures"
        override fun initialize(ctx: NetonContext) = block(ctx)
    }

    private fun listen(block: (ServiceTerminated) -> Unit) = object : DomainEventListener<ServiceTerminated> {
        override val listenerId = "service.test"
        override val eventType = ServiceTerminated::class
        override suspend fun onEvent(event: ServiceTerminated) = block(event)
    }

    @Test
    fun headlessWaitsForExplicitReadinessAndLastCompletion() {
        val order = mutableListOf<String>()
        val finish = CompletableDeferred<Unit>()
        Neton.run(emptyArray()) {
            modules(module { ctx ->
                ctx.get<DomainEventBus>().register(listen { order += it.reason.name })
                ctx.get<ServiceRegistry>().register("worker", explicitReady = true) { ready ->
                    object : NetonService {
                        override suspend fun init() { order += "init" }
                        override suspend fun run() {
                            yield()
                            order += "bound"
                            ready.ready()
                            finish.await()
                        }
                        override suspend fun stop() { order += "stop" }
                    }
                }
            })
            onReady {
                assertNull(getHttpPortOrNull())
                assertFailsWith<IllegalStateException> { getPort() }
                assertTrue(get<NetonContext>().isFrozen)
                order += "ready"
                finish.complete(Unit)
            }
        }
        assertEquals(listOf("init", "bound", "ready", "stop", "COMPLETED"), order)
    }

    @Test
    fun partialInitFailureRollsBackInReverseOrder() {
        val order = mutableListOf<String>()
        val failure = assertFailsWith<IllegalStateException> {
            Neton.run(emptyArray()) {
                modules(module { ctx ->
                    val services = ctx.get<ServiceRegistry>()
                    services.register("second", listOf("first")) {
                        object : NetonService {
                            override suspend fun init() { error("bind failed") }
                            override suspend fun run() = error("unreachable")
                            override suspend fun stop() { order += "second" }
                        }
                    }
                    services.register("first") {
                        object : DrainableService {
                            override suspend fun run() = awaitCancellation()
                            override suspend fun beforeDrain() { order += "drain" }
                            override suspend fun stop() { order += "first" }
                        }
                    }
                })
                onReady { fail("must not become ready") }
            }
        }
        assertEquals("bind failed", failure.message)
        assertEquals(listOf("second", "drain", "first"), order)
    }

    @Test
    fun returningBeforeExplicitReadyIsFatal() {
        assertFailsWith<IllegalStateException> {
            Neton.run(emptyArray()) {
                modules(module { ctx ->
                    ctx.get<ServiceRegistry>().register("bad", explicitReady = true) {
                        object : NetonService { override suspend fun run() {} }
                    }
                })
                onReady { fail("not listening") }
            }
        }
    }

    @Test
    fun invalidGraphNeverCreatesInstances() {
        val ctx = NetonContext(emptyArray())
        val registry = ServiceRegistry(ctx)
        registry.register("a", listOf("b")) { error("factory") }
        assertFailsWith<IllegalStateException> { registry.plan(emptyMap()) }
        registry.register("b", listOf("a")) { error("factory") }
        assertFailsWith<IllegalStateException> { registry.plan(emptyMap()) }
        assertFailsWith<IllegalStateException> { registry.register("a") { error("duplicate") } }
        assertFailsWith<IllegalStateException> { registry.plan(mapOf("b" to mapOf("enabled" to false))) }
        ctx.freeze()
        assertFailsWith<IllegalStateException> { registry.register("c") { error("late") } }
    }

    @Test
    fun optionalFailureAndObserverDoNotCancelSibling() {
        val finish = CompletableDeferred<Unit>()
        val reasons = mutableListOf<ServiceExit>()
        Neton.run(emptyArray()) {
            modules(module { ctx ->
                ctx.get<DomainEventBus>().register(listen {
                    reasons += it.reason
                    error("observer")
                })
                val services = ctx.get<ServiceRegistry>()
                services.register("optional", required = false) {
                    object : NetonService { override suspend fun run() = error("unavailable") }
                }
                services.register("worker") {
                    object : NetonService { override suspend fun run() = finish.await() }
                }
            })
            onReady { finish.complete(Unit) }
        }
        assertEquals(listOf(ServiceExit.FAILED, ServiceExit.COMPLETED), reasons)
    }

    @Test
    fun boundedRecoveryUsesFreshInstancesAndPreservesFailure() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        var count = 0
        val registration = Definition("worker", emptyList(), true, false) {
            val id = ++count
            object : NetonService {
                override suspend fun run() {
                    order += "run$id"
                    first.await()
                    error("failed$id")
                }
                override suspend fun stop() { order += "stop$id" }
            }
        }
        val config = ServiceOptions(restart = Restart.ON_FAILURE, delayMs = 1, maxAttempts = 2)
        val owner = ServiceSupervisor(this, listOf(registration to config), DomainEventBus()) { _, _ -> }
        owner.start()
        owner.markServing()
        first.complete(Unit)
        withTimeout(2_000) { owner.completed.await() }
        assertEquals("failed3", owner.failure.await().message)
        owner.stop()
        assertEquals(listOf("run1", "stop1", "run2", "stop2", "run3", "stop3"), order)
    }

    @Test
    fun shutdownCancelsBackoff() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        var count = 0
        val registration = Definition("worker", emptyList(), true, false) {
            count++
            object : NetonService {
                override suspend fun run() = first.await()
                override suspend fun stop() { stopped.complete(Unit) }
            }
        }
        val config = ServiceOptions(restart = Restart.ALWAYS, delayMs = 60_000)
        val owner = ServiceSupervisor(this, listOf(registration to config), DomainEventBus()) { _, _ -> }
        owner.start()
        owner.markServing()
        first.complete(Unit)
        stopped.await()
        withTimeout(1000) { owner.stop() }
        assertTrue(owner.completed.isCompleted)
        assertEquals(1, count)
    }
}

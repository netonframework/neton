@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package neton.core.service

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import neton.core.Neton
import neton.core.component.NetonContext
import neton.core.event.DomainEventBus
import neton.core.messaging.*
import neton.core.module.ModuleInitializer
import neton.logging.LoggerFactory
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class ConcurrencyTest {
    @Test fun serviceCannotPinTheLifecycleLoop() {
        val released = CompletableDeferred<Unit>()
        val began = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Boolean>()
        Neton.run {
            modules(object : ModuleInitializer {
                override val moduleId = "test"
                override fun initialize(ctx: NetonContext) {
                    ctx.get<ServiceRegistry>().registerWithContext("busy", explicitReady = true) { ready, context ->
                        object : NetonService {
                            override suspend fun run() {
                                assertSame(context.worker, currentCoroutineContext()[ContinuationInterceptor])
                                assertSame(context.worker, context.scope.coroutineContext[ContinuationInterceptor])
                                ready.ready()
                                began.complete(Unit)
                                val start = TimeSource.Monotonic.markNow()
                                while (!released.isCompleted && start.elapsedNow() < 2.seconds) {
                                    currentCoroutineContext().ensureActive()
                                }
                                finished.complete(released.isCompleted)
                            }
                        }
                    }
                }
            })
            onReady {
                began.await()
                val line = neton.core.command.CommandLine(listOf(neton.core.command.CommandSpec(
                    "noop", "", emptyList(), emptyList(),
                ) { _, _ -> fail("no command may run under a server") }))
                assertEquals(1, line.execute(arrayOf("noop")) { fail("competing application") })
                released.complete(Unit)
            }
        }
        assertTrue(finished.getCompleted())
    }

    @Test fun cancelledWorkReleasesCapacityAndPreservesTheEarlierDeadline() = runTest {
        val gate = WorkBudget("db", 1)
        val held = launch {
            gate.run {
                WorkDeadline.within(10.seconds) {
                    WorkDeadline.within(30.seconds) {
                        assertTrue(WorkDeadline.remainingOrNull()!! <= 10.seconds)
                        awaitCancellation()
                    }
                }
            }
        }
        runCurrent()
        assertFailsWith<CapacityExceeded> { gate.run { fail() } }
        held.cancelAndJoin()
        assertEquals(1, gate.run { 1 })
        assertEquals(BudgetSnapshot(1, 0, 2, 1), gate.snapshot())
        assertEquals(1.0 / 3, gate.snapshot().rejectionRate)
        assertNull(WorkDeadline.remainingOrNull())
        assertFailsWith<TimeoutCancellationException> {
            WorkDeadline.within(1.seconds) { gate.run { delay(2000) } }
        }
        assertEquals(0, gate.snapshot().active)
    }

    @Test fun messageBudgetsAreSharedAcrossPipelinesAndReleasedOnRestart() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val logs = neton.logging.defaultLoggerFactory(null)
        val global = WorkBudget("app", 2)
        val app = NetonContext(emptyArray()).apply {
            bind(LoggerFactory::class, logs)
            bind(NetonExecution(worker))
            bind(ConcurrencyPolicy(application = global))
        }
        val services = ServiceRegistry(app)
        val contexts = mutableListOf<ServiceContext>()
        val trace = mutableListOf<String>()
        val crash = CompletableDeferred<Unit>()
        services.registerWithContext("game") { _, context ->
            contexts += context
            object : NetonService {
                override suspend fun run() {
                    if (context.generation == 1) {
                        crash.await()
                        error("lost")
                    }
                    awaitCancellation()
                }
                override suspend fun stop() { trace += "stop" }
            }
        }
        val plan = services.plan(mapOf("game" to mapOf("parallelism" to 1, "maxInFlight" to 1,
            "restart" to mapOf("policy" to "on-failure", "delayMs" to 10))))
        val owner = ServiceSupervisor(this, plan, DomainEventBus(), testScheduler.timeSource,
            services, app.get()) { _, _ -> }
        val observed = mutableListOf<MessageCompletion>()
        fun pipe() = MessagePipeline(
            MessageDispatcher<ServiceContext, Int, Int> { _, id ->
                assertNotNull(WorkDeadline.remainingOrNull())
                if (id == 1) try { awaitCancellation() } finally {
                    withContext(NonCancellable) { delay(20); trace += "released" }
                }
                id
            }, worker, 1, 1, policy = MessagePolicy(executionTimeout = 5.seconds, observe = { observed += it }),
        )
        try {
            owner.start()
            owner.markServing()
            val first = contexts.single()
            val a = pipe()
            val b = pipe()
            val running = async { a.dispatch(first, 1) }
            runCurrent()
            assertFailsWith<MessageOverloadedException> { b.dispatch(first, 2) }
            assertEquals(1L, services.budget("game")!!.rejected)
            assertEquals(1, global.snapshot().active)
            crash.complete(Unit)
            advanceTimeBy(15)
            assertEquals(1, contexts.size)
            advanceTimeBy(20)
            runCurrent()
            assertTrue(running.isCancelled)
            assertEquals(listOf("released", "stop"), trace)
            assertEquals(2, contexts.size)
            assertFailsWith<ServiceUnavailableException> { b.dispatch(first, 3) }
            assertEquals(4, b.dispatch(contexts.last(), 4))
            assertNotNull(observed.last().queueWait)
            assertNotNull(observed.last().dispatchWait)
            assertEquals(0, global.snapshot().active)
            assertEquals(0, services.budget("game")!!.active)
        } finally {
            owner.stop()
            logs.close()
        }
    }

    @Test fun aSaturatedServiceDoesNotBlockItsSiblingOrTheControlLoop() = runBlocking {
        val logs = neton.logging.defaultLoggerFactory(null)
        val app = NetonContext(emptyArray()).apply { bind(LoggerFactory::class, logs) }
        val worker = Dispatchers.Default.limitedParallelism(2)
        val execution = NetonExecution(worker)
        app.bind(execution)
        val services = ServiceRegistry(app)
        val release = CompletableDeferred<Unit>()
        val active = CompletableDeferred<Unit>()
        val sibling = CompletableDeferred<Unit>()
        val queued = CompletableDeferred<Unit>()
        services.registerWithContext("a", explicitReady = true) { ready, context ->
            object : NetonService {
                override suspend fun run() {
                    context.scope.launch { queued.complete(Unit) }
                    ready.ready()
                    active.complete(Unit)
                    val start = TimeSource.Monotonic.markNow()
                    while (!release.isCompleted && start.elapsedNow() < 3.seconds) currentCoroutineContext().ensureActive()
                    awaitCancellation()
                }
            }
        }
        services.register("b") {
            object : NetonService {
                override suspend fun run() {
                    active.await()
                    sibling.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        val plan = services.plan(mapOf("a" to mapOf("parallelism" to 1)))
        val owner = ServiceSupervisor(this, plan, DomainEventBus(), registry = services, execution = execution) { _, _ -> }
        try {
            withTimeout(5000) {
                owner.start()
                owner.markServing()
                sibling.await()
                assertFalse(queued.isCompleted)
                release.complete(Unit)
                queued.await()
            }
        } finally {
            release.complete(Unit)
            owner.stop()
            logs.close()
        }
    }

    @Test fun serviceOptionsRejectZeroAndNegativeLimits() {
        for (key in listOf("parallelism", "maxInFlight")) {
            for (value in listOf(0, -1)) assertFailsWith<IllegalArgumentException> {
                ServiceOptions.read("game", mapOf("game" to mapOf(key to value)))
            }
        }
    }

    @Test fun cpuAndBlockingUseTheirBoundDispatcher() = runTest {
        val cpu = StandardTestDispatcher(testScheduler)
        val io = StandardTestDispatcher(testScheduler)
        val execution = NetonExecution(Dispatchers.Default, io, cpu)
        for ((mode, expected) in listOf(MessageExecution.CPU to cpu, MessageExecution.BLOCKING to io)) {
            execution.run(mode) { assertSame(expected, currentCoroutineContext()[ContinuationInterceptor]) }
        }
    }
}

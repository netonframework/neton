@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package neton.core.service

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import neton.core.component.NetonContext
import neton.core.event.DomainEventBus
import neton.core.messaging.*
import neton.logging.LoggerFactory
import kotlin.test.*

class ServiceRecoveryTest {
    private fun TestScope.supervisor(vararg entries: Pair<Definition, ServiceOptions>) =
        ServiceSupervisor(this, entries.toList(), DomainEventBus(), testScheduler.timeSource) { _, _ -> }

    @Test
    fun transitiveWithdrawalRejectsQueuedMessagesAndReopensOnlyOnFreshReady() = runTest {
        val app = NetonContext(emptyArray())
        val logs = neton.logging.defaultLoggerFactory(null)
        app.bind(LoggerFactory::class, logs)
        app.bind(NetonExecution::class, NetonExecution())
        val registry = ServiceRegistry(app)
        val crash = CompletableDeferred<Unit>()
        val ready = mutableListOf<ServiceReadiness>()
        val contexts = mutableListOf<ServiceContext>()
        registry.registerWithContext("source", explicitReady = true) { signal, context ->
            contexts += context
            ready += signal
            object : NetonService {
                override suspend fun run() {
                    if (context.generation == 1) {
                        signal.ready()
                        crash.await()
                        error("lost")
                    }
                    awaitCancellation()
                }
            }
        }
        for ((name, dependency) in listOf("middle" to "source", "edge" to "middle", "peer" to null)) {
            registry.registerWithContext(name, listOfNotNull(dependency)) { _, context ->
                contexts += context
                object : NetonService { override suspend fun run() = awaitCancellation() }
            }
        }
        val options = ServiceOptions(restart = Restart.ON_FAILURE, delayMs = 10)
        val owner = supervisor(*registry.plan(emptyMap()).map { it.first to options }.toTypedArray())
        try {
            owner.start()
            val edge = contexts[2]
            val session = object : SessionContext<String> {
                override val service = edge
                override val id = "session"
                override val user: String? = null
            }
            val release = CompletableDeferred<Unit>()
            val pipeline = MessagePipeline(
                MessageDispatcher<SessionContext<String>, Int, Int> { _, message ->
                    if (message == 1) release.await()
                    message
                }, StandardTestDispatcher(testScheduler), 1, 1,
            )
            assertFailsWith<ServiceUnavailableException> { pipeline.dispatch(session, 0) }
            owner.markServing()
            val active = async { pipeline.dispatch(session, 1) }
            val queued = async { assertFailsWith<ServiceUnavailableException> { pipeline.dispatch(session, 2) } }
            runCurrent()
            crash.complete(Unit)
            runCurrent()
            assertEquals(listOf(false, false, false, true), contexts.map { it.accepting.value })
            release.complete(Unit)
            assertEquals(1, active.await())
            queued.await()
            advanceTimeBy(10)
            runCurrent()
            ready.first().ready()
            assertFalse(edge.accepting.value)
            ready.last().ready()
            runCurrent()
            assertFalse(contexts.first().accepting.value)
            assertEquals(3, pipeline.dispatch(session, 3))
            owner.withdraw()
            assertTrue(contexts.none { it.accepting.value })
        } finally {
            owner.stop()
            logs.close()
        }
    }

    @Test
    fun alwaysBacksOffCapsAndResetsAfterStableGeneration() = runTest {
        val starts = mutableListOf<Long>()
        val definition = Definition("a", emptyList(), true, false) { _, _, _ ->
            starts += currentTime
            object : NetonService {
                override suspend fun run() { delay(if (starts.size == 4) 100 else 1) }
            }
        }
        val owner = supervisor(definition to ServiceOptions(
            restart = Restart.ALWAYS, delayMs = 10, maxDelayMs = 15, maxAttempts = 3, resetAfterMs = 100,
        ))
        owner.start()
        owner.markServing()
        owner.completed.await()
        assertEquals(listOf(0L, 11L, 27L, 43L, 153L, 169L, 185L), starts)
        assertFalse(owner.failure.isCompleted)
        owner.stop()
    }

    @Test
    fun startupTimeoutIgnoresLateReadiness() = runTest {
        lateinit var late: ServiceReadiness
        var stops = 0
        val definition = Definition("a", emptyList(), true, true) { ready, _, _ ->
            late = ready
            object : NetonService {
                override suspend fun run() = awaitCancellation()
                override suspend fun stop() { stops++ }
            }
        }
        val owner = supervisor(definition to ServiceOptions(startupTimeoutMs = 25))
        assertFailsWith<TimeoutCancellationException> { owner.start() }
        late.ready()
        assertFalse(late.admission.value)
        assertEquals(25L, currentTime)
        assertEquals(1, stops)
    }

    @Test
    fun prematureRequiredReturnRollsBackBeforeServing() = runTest {
        val definition = Definition("a", emptyList(), true, false) { _, _, _ ->
            object : NetonService { override suspend fun run() {} }
        }
        val owner = supervisor(definition to ServiceOptions())
        assertFailsWith<IllegalStateException> { owner.start() }
        assertTrue(owner.failure.isCompleted)
    }

    @Test
    fun cleanupTimeoutPreventsReplacementAndDoesNotSkipOtherOwners() = runTest {
        val trace = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val a = Definition("a", emptyList(), true, false) { _, _, _ ->
            object : DrainableService {
                override suspend fun run() = awaitCancellation()
                override suspend fun beforeDrain() { trace += "drain"; delay(5) }
                override suspend fun stop() { trace += "stop" }
            }
        }
        val b = Definition("b", listOf("a"), true, false) { _, _, _ ->
            trace += "create"
            object : NetonService {
                override suspend fun run() = release.await()
                override suspend fun stop() = awaitCancellation()
            }
        }
        val owner = supervisor(a to ServiceOptions(), b to ServiceOptions(restart = Restart.ALWAYS))
        owner.start()
        owner.markServing()
        release.complete(Unit)
        assertIs<TimeoutCancellationException>(owner.failure.await())
        awaitAll(async { owner.stop() }, async { owner.stop() })
        assertEquals(listOf("create", "drain", "stop"), trace)
    }
}

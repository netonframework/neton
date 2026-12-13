package neton.core.service

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import neton.core.component.NetonLifecycle
import neton.core.event.DomainEventBus
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Slot transitions stay on the application event loop. Workers publish through synchronized handles. */
internal class ServiceSupervisor(
    private val scope: CoroutineScope,
    private val plan: List<Pair<Definition, ServiceOptions>>,
    private val events: DomainEventBus,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val registry: ServiceRegistry? = null,
    private val execution: NetonExecution? = null,
    private val onError: (String, Throwable) -> Unit,
) : NetonLifecycle {
    private class Slot(val definition: Definition, val options: ServiceOptions) {
        val started = CompletableDeferred<Unit>()
        var generation = 0
        var ready = false
        var healthy = false
        var current: ServiceReadiness? = null
        val cleanup = Mutex()
        val instance = MutableStateFlow<NetonService?>(null)
        var execution: NetonExecution? = null
        val worker get() = execution?.worker ?: EmptyCoroutineContext
        lateinit var job: Job
    }

    private val slots = mutableListOf<Slot>()
    private val byName = mutableMapOf<String, Slot>()
    private var stopping = false
    private var remaining = plan.size
    private var serving = false
    val completed = CompletableDeferred<Unit>()
    val failure = CompletableDeferred<Throwable>()

    private fun record(slot: Slot, state: ServiceState) {
        registry?.record(slot.definition.name, ServiceStatus(state, slot.generation, slot.current?.admission?.value == true))
    }

    private fun report(name: String, error: Throwable) {
        // A broken diagnostic sink must never replace the service failure or trigger a restart.
        runCatching { onError(name, error) }
    }

    fun markServing() {
        checkFailure()
        check(!stopping) { "Service runtime already stopping" }
        slots.firstOrNull { it.definition.required && !it.healthy }?.let {
            error("Required service ${it.definition.name} unavailable during startup")
        }
        serving = true
        refreshAdmission()
    }

    // Slots are in topological order. Recovery opens prerequisites before dependants.
    private fun refreshAdmission() {
        for (slot in slots) {
            slot.healthy = slot.ready && slot.definition.dependsOn.all { byName[it]?.healthy == true }
            slot.current?.admission?.value = serving && !stopping && slot.healthy
            when {
                stopping && slot.current != null -> record(slot, ServiceState.STOPPING)
                slot.ready && !slot.healthy -> record(slot, ServiceState.DEGRADED)
                slot.ready -> record(slot, ServiceState.RUNNING)
            }
        }
    }

    private fun retire(slot: Slot) {
        slot.ready = false
        refreshAdmission()
        record(slot, ServiceState.STOPPING)
    }

    fun checkFailure() {
        terminalFailure?.let { throw it }
    }

    private var terminalFailure: Throwable? = null

    override suspend fun start() {
        try {
            for ((definition, options) in plan) {
                checkFailure()
                val unavailable = definition.dependsOn.firstOrNull { dependency ->
                    byName[dependency]?.healthy != true
                }
                if (unavailable != null) {
                    val error = IllegalStateException("Service ${definition.name} requires running service $unavailable")
                    registry?.record(definition.name, ServiceStatus(ServiceState.DEGRADED, 0, false))
                    if (definition.required) throw error
                    report(definition.name, error)
                    if (--remaining == 0) completed.complete(Unit)
                    continue
                }
                val slot = Slot(definition, options)
                slot.execution = execution?.let { shared ->
                    val parallelism = options.parallelism
                    if (parallelism == null) shared else {
                        val worker = shared.worker.limitedParallelism(parallelism)
                        NetonExecution(worker, shared.blocking, if (shared.cpu === shared.worker) worker else shared.cpu)
                    }
                }
                slots += slot
                byName[definition.name] = slot
                slot.job = scope.launch {
                    try {
                        supervise(slot)
                        record(slot, ServiceState.STOPPED)
                    } catch (error: Throwable) {
                        record(slot, if (stopping) ServiceState.STOPPED else ServiceState.FAILED)
                        if (!stopping) {
                            report(definition.name, error)
                            if (definition.required) {
                                if (terminalFailure == null) terminalFailure = error
                                failure.complete(error)
                            }
                        }
                    } finally {
                        slot.started.complete(Unit)
                        if (--remaining == 0) completed.complete(Unit)
                    }
                }
                slot.started.await()
                checkFailure()
            }
        } catch (error: Throwable) {
            // Registry only stops successfully started owners.
            withContext(NonCancellable) { stop() }
            throw error
        }
    }

    private suspend fun supervise(slot: Slot) {
        val options = slot.options
        var attempts = 0
        var pause = options.delayMs
        var generation = 0
        while (!stopping && currentCoroutineContext().isActive) {
            val result = runGeneration(slot, ++generation)
            if (stopping) return
            if (!serving && slot.definition.required && result.error == null) {
                error("Service ${slot.definition.name} stopped during startup")
            }
            val retry = serving && !result.cleanupFailed && result.reason != ServiceExit.CANCELLED &&
                (options.restart == Restart.ALWAYS ||
                    (options.restart == Restart.ON_FAILURE && result.error != null))
            if (result.readyMillis >= options.resetAfterMs) {
                attempts = 0
                pause = options.delayMs
            }
            if (!retry || attempts >= options.maxAttempts) {
                result.error?.let { throw it }
                return
            }
            result.error?.let { report(slot.definition.name, it) }
            record(slot, ServiceState.RESTARTING)
            attempts++
            delay(pause)
            pause = minOf(options.maxDelayMs, pause * 2)
        }
    }

    private data class Result(
        val reason: ServiceExit, val error: Throwable?, val cleanupFailed: Boolean, val readyMillis: Long,
    )

    private suspend fun runGeneration(slot: Slot, generation: Int): Result {
        val definition = slot.definition
        val readiness = ServiceReadiness().also {
            it.execution = slot.execution
            it.budget = registry?.budgets?.get(definition.name)
        }
        slot.current = readiness
        slot.generation = generation
        record(slot, ServiceState.STARTING)
        val since = clock.markNow()
        val entered = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        val control = checkNotNull(currentCoroutineContext()[ContinuationInterceptor])
        var readyAt: TimeMark? = null
        val readyMillis: Long
        var error: Throwable? = null
        var reason = ServiceExit.COMPLETED
        var cleanupFailed = false
        try {
            coroutineScope {
                val task = async(slot.worker) {
                    val children = Job(coroutineContext.job)
                    try {
                        val serviceScope = CoroutineScope(coroutineContext + children)
                        val instance = definition.factory(readiness, generation, serviceScope)
                        slot.instance.value = instance
                        instance.init()
                        entered.complete(Unit)
                        if (!definition.explicitReady) readiness.ready()
                        instance.run()
                        check(readiness.signal.isCompleted) { "Service ${definition.name} exited before readiness" }
                    } finally {
                        exited.complete(Unit)
                        withContext(NonCancellable + control) { retire(slot) }
                        // The parent task waits for the child job and its descendants even on cancellation.
                        children.cancel()
                    }
                }
                // A self-cancelled Deferred does not cancel its parent. Wake the waiter as well.
                task.invokeOnCompletion { cause ->
                    if (cause != null) readiness.signal.completeExceptionally(cause)
                }
                withTimeout(slot.options.startupTimeoutMs) { readiness.signal.await() }
                if (exited.isCompleted || !task.isActive) {
                    task.await()
                    return@coroutineScope
                }
                slot.ready = true
                refreshAdmission()
                readyAt = clock.markNow()
                slot.started.complete(Unit)
                task.await()
            }
        } catch (cause: Throwable) {
            error = cause
            reason = when {
                stopping -> ServiceExit.APPLICATION_SHUTDOWN
                cause is TimeoutCancellationException -> ServiceExit.FAILED
                cause is CancellationException -> ServiceExit.CANCELLED
                !entered.isCompleted -> ServiceExit.INIT_FAILED
                else -> ServiceExit.FAILED
            }
        } finally {
            if (!exited.isCompleted) retire(slot)
            slot.current = null
            readyMillis = readyAt?.elapsedNow()?.inWholeMilliseconds ?: 0L
            val instance = slot.instance.value
            slot.instance.value = null
            withContext(NonCancellable) {
                try {
                    readiness.retired.complete(Unit)
                    // Never replace a generation or close its resources under a still-live invocation.
                    if (readiness.active.value != 0) readiness.active.first { it == 0 }
                    if (instance != null) slot.cleanup.withLock {
                        withTimeout(cleanupShare(30_000)) { withContext(slot.worker) { instance.stop() } }
                    }
                } catch (cause: Throwable) {
                    cleanupFailed = true
                    if (error == null) error = cause
                    report("stop:${definition.name}", cause)
                }
                val event = ServiceTerminated(
                    definition.name, generation, reason, since.elapsedNow().inWholeMilliseconds,
                    error?.let { it::class.simpleName }, cleanupFailed,
                )
                try {
                    withTimeout(cleanupShare(5_000)) { events.publish(event) }
                } catch (cause: Throwable) {
                    report("observer:${definition.name}", cause)
                }
            }
        }
        return Result(reason, error, cleanupFailed, readyMillis)
    }

    fun withdraw() {
        stopping = true
        refreshAdmission()
    }

    private val stopped = CompletableDeferred<Unit>()
    private var shutdownStart: TimeMark? = null

    // Reserve a share of the remaining group deadline for every unfinished owner.
    private fun cleanupShare(cap: Long): Long {
        val start = shutdownStart ?: return cap
        val remaining = 30_000L - start.elapsedNow().inWholeMilliseconds
        val owners = slots.count { !it.job.isCompleted }.coerceAtLeast(1)
        return (remaining / owners).coerceIn(1L, cap)
    }

    private suspend fun drain(start: TimeMark) {
        fun remaining() = 5_000L - start.elapsedNow().inWholeMilliseconds
        val draining = slots.asReversed().mapNotNull { slot ->
            (slot.instance.value as? DrainableService)?.let { slot to it }
        }
        for ((index, pair) in draining.withIndex()) {
            val (slot, service) = pair
            if (slot.instance.value !== service) continue
            try {
                val share = remaining() / (draining.size - index)
                withTimeout(share.coerceAtLeast(1)) {
                    slot.cleanup.withLock {
                        if (slot.instance.value === service) withContext(slot.worker) { service.beforeDrain() }
                    }
                }
            } catch (error: Throwable) {
                report("drain:${slot.definition.name}", error)
            }
        }
        for (slot in slots.asReversed()) {
            val active = slot.current?.active ?: continue
            if (active.value != 0 && withTimeoutOrNull(remaining()) { active.first { it == 0 } } == null) {
                report("drain:${slot.definition.name}", IllegalStateException("Active message deadline exceeded"))
            }
        }
    }

    override suspend fun stop() = withContext(NonCancellable) {
        if (shutdownStart != null) return@withContext stopped.await()
        val start = clock.markNow()
        shutdownStart = start
        withdraw()
        try {
            drain(start)
            for (slot in slots.asReversed()) slot.job.cancelAndJoin()
        } finally {
            // Even the registry's outer timeout must not close shared resources under a live service.
            slots.forEach { it.job.cancel() }
            slots.forEach { it.job.join() }
            stopped.complete(Unit)
        }
        Unit
    }
}

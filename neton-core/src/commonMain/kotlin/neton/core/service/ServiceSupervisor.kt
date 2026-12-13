package neton.core.service

import kotlinx.coroutines.*
import neton.core.component.NetonLifecycle
import neton.core.event.DomainEventBus
import kotlin.time.TimeSource

/** All bookkeeping runs on the application event loop. Only readiness may cross threads. */
internal class ServiceSupervisor(
    private val scope: CoroutineScope,
    private val plan: List<Pair<Definition, ServiceOptions>>,
    private val events: DomainEventBus,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val onError: (String, Throwable) -> Unit,
) : NetonLifecycle {
    private class Slot(val definition: Definition, val options: ServiceOptions) {
        val started = CompletableDeferred<Unit>()
        var ready = false
        var healthy = false
        var current: ServiceReadiness? = null
        var instance: NetonService? = null
        lateinit var job: Job
    }

    private val slots = mutableListOf<Slot>()
    private val byName = mutableMapOf<String, Slot>()
    private var stopping = false
    private var remaining = plan.size
    private var serving = false
    val completed = CompletableDeferred<Unit>()
    val failure = CompletableDeferred<Throwable>()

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
        }
    }

    private fun retire(slot: Slot) {
        slot.ready = false
        refreshAdmission()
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
                    if (definition.required) throw error
                    report(definition.name, error)
                    if (--remaining == 0) completed.complete(Unit)
                    continue
                }
                val slot = Slot(definition, options)
                slots += slot
                byName[definition.name] = slot
                slot.job = scope.launch {
                    try {
                        supervise(slot)
                    } catch (error: Throwable) {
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
        val readiness = ServiceReadiness()
        slot.current = readiness
        val since = clock.markNow()
        var entered = false
        var exited = false
        var readyAt: kotlin.time.TimeMark? = null
        val readyMillis: Long
        var error: Throwable? = null
        var reason = ServiceExit.COMPLETED
        var cleanupFailed = false
        try {
            coroutineScope {
                val task = async {
                    val children = Job(coroutineContext.job)
                    try {
                        val serviceScope = CoroutineScope(coroutineContext + children)
                        val instance = definition.factory(readiness, generation, serviceScope)
                        slot.instance = instance
                        instance.init()
                        entered = true
                        if (!definition.explicitReady) readiness.ready()
                        instance.run()
                        check(readiness.signal.isCompleted) { "Service ${definition.name} exited before readiness" }
                    } finally {
                        exited = true
                        retire(slot)
                        // The parent task waits for the child job and its descendants even on cancellation.
                        children.cancel()
                    }
                }
                // A self-cancelled Deferred does not cancel its parent. Wake the waiter as well.
                task.invokeOnCompletion { cause ->
                    if (cause != null) readiness.signal.completeExceptionally(cause)
                }
                withTimeout(slot.options.startupTimeoutMs) { readiness.signal.await() }
                if (exited || !task.isActive) {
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
                !entered -> ServiceExit.INIT_FAILED
                else -> ServiceExit.FAILED
            }
        } finally {
            retire(slot)
            slot.current = null
            readyMillis = readyAt?.elapsedNow()?.inWholeMilliseconds ?: 0L
            val instance = slot.instance
            slot.instance = null
            withContext(NonCancellable) {
                try {
                    if (instance != null) withTimeout(30_000) { instance.stop() }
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
                    withTimeout(5_000) { events.publish(event) }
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
    private var stoppingJobs = false

    override suspend fun stop() {
        if (stoppingJobs) return stopped.await()
        stoppingJobs = true
        withdraw()
        try {
            for (slot in slots.asReversed()) {
                val service = slot.instance as? DrainableService
                if (service != null) {
                    try {
                        withTimeout(5_000) { service.beforeDrain() }
                    } catch (error: Throwable) {
                        report("drain:${slot.definition.name}", error)
                    }
                }
                slot.job.cancelAndJoin()
            }
        } finally {
            // Even if the registry's stop deadline elapses, do not orphan earlier services.
            slots.forEach { it.job.cancel() }
            stopped.complete(Unit)
        }
    }
}

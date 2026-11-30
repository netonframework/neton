package neton.core.component

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runtime resource with application-owned activation and shutdown.
 * Each stop has a 30-second cooperative deadline during application cleanup.
 * Implementations must not block threads indefinitely or swallow cancellation.
 */
interface NetonLifecycle {
    suspend fun start()
    suspend fun stop()
}

/** Optional lifecycle for resources that depend on actual HTTP readiness and withdrawal. */
interface NetonServingLifecycle : NetonLifecycle {
    suspend fun onServing()
    suspend fun beforeDrain()
}

/** Startup registry for module-owned clients, workers, schedulers and coroutine scopes. */
class LifecycleRegistry internal constructor(
    private val requireRegistrationOpen: () -> Unit,
) {
    private data class Entry(val name: String, val lifecycle: NetonLifecycle)

    private val entries = mutableListOf<Entry>()
    private val names = mutableSetOf<String>()
    private val started = mutableListOf<Entry>()
    private val servingLock = Mutex()
    private val withdrawn = mutableSetOf<String>()
    private var draining = false
    private var servingNotified = false

    fun register(name: String, lifecycle: NetonLifecycle) {
        requireRegistrationOpen()
        require(name.isNotBlank()) { "Lifecycle name must not be blank" }
        check(names.add(name)) { "Lifecycle '$name' is already registered" }
        entries += Entry(name, lifecycle)
    }

    internal suspend fun startAll() {
        for (entry in entries) {
            entry.lifecycle.start()
            started += entry
        }
    }

    internal suspend fun serving(markReady: () -> Unit): Boolean = servingLock.withLock {
        if (draining || servingNotified) return@withLock false
        servingNotified = true
        markReady()
        started.forEach { (it.lifecycle as? NetonServingLifecycle)?.onServing() }
        true
    }

    internal suspend fun beforeDrain(onFailure: (String, Throwable) -> Unit) = servingLock.withLock {
        draining = true
        for (entry in started.asReversed()) {
            val participant = entry.lifecycle as? NetonServingLifecycle ?: continue
            if (entry.name in withdrawn) continue
            try {
                if (withTimeoutOrNull(5_000) { participant.beforeDrain(); true } == null) {
                    onFailure(entry.name, IllegalStateException("HTTP withdrawal deadline exceeded"))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                onFailure(entry.name, error)
            }
            withdrawn += entry.name
        }
    }

    internal suspend fun stopStarted(onFailure: (String, Throwable) -> Unit) {
        for (entry in started.asReversed()) {
            try {
                kotlinx.coroutines.withTimeout(30_000) { entry.lifecycle.stop() }
            } catch (error: Throwable) {
                onFailure(entry.name, error)
            }
        }
        started.clear()
    }

    internal fun registeredNames(): List<String> = entries.map { it.name }
}

/** Lifecycle state exposed for diagnostics and contract tests. */
enum class NetonLifecycleState {
    CREATED,
    REGISTERING,
    VALIDATING,
    FROZEN,
    STARTING,
    READY,
    STOPPING,
    STOPPED,
}

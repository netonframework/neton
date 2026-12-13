package neton.core.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import neton.core.component.NetonContext
import neton.core.event.DomainEvent

/** run owns all service work. stop must tolerate partial initialization. */
interface NetonService {
    suspend fun init() {}
    suspend fun run()
    suspend fun stop() {}
}

/** Optional: withdraw admission and unblock pending operations before cancellation. */
interface DrainableService : NetonService {
    suspend fun beforeDrain()
}

/** Inject this into a service that can only report readiness from inside run, e.g. after bind. */
class ServiceReadiness internal constructor() {
    internal var execution: NetonExecution? = null
    internal var budget: WorkBudget? = null
    internal val retired = CompletableDeferred<Unit>()
    internal val active = MutableStateFlow(0)
    internal val admission = MutableStateFlow(false)
    internal val signal = CompletableDeferred<Unit>()
    fun ready() { signal.complete(Unit) }
}

enum class ServiceExit { COMPLETED, FAILED, INIT_FAILED, CANCELLED, APPLICATION_SHUTDOWN }

/** Local observation only. An observer never owns recovery. */
data class ServiceTerminated(
    val name: String,
    val generation: Int,
    val reason: ServiceExit,
    val uptimeMillis: Long,
    val errorType: String?,
    val cleanupFailed: Boolean,
) : DomainEvent

internal data class Definition(
    val name: String,
    val dependsOn: List<String>,
    val required: Boolean,
    val explicitReady: Boolean,
    val factory: (ServiceReadiness, Int, CoroutineScope) -> NetonService,
)

enum class ServiceState { STARTING, RUNNING, DEGRADED, RESTARTING, STOPPING, STOPPED, FAILED }

data class ServiceStatus(val state: ServiceState, val generation: Int, val accepting: Boolean) {
    val restarts: Int get() = (generation - 1).coerceAtLeast(0)
}

/** Per-application registry populated by generated module initializers before freeze. */
class ServiceRegistry internal constructor(private val context: NetonContext) {
    private val snapshots = MutableStateFlow<Map<String, ServiceStatus>>(emptyMap())
    val status: StateFlow<Map<String, ServiceStatus>> = snapshots.asStateFlow()

    internal fun record(name: String, status: ServiceStatus) {
        if (snapshots.value[name] != status) snapshots.value = snapshots.value + (name to status)
    }

    internal val budgets = mutableMapOf<String, WorkBudget>()
    fun budget(name: String): BudgetSnapshot? = budgets[name]?.snapshot()

    private val definitions = linkedMapOf<String, Definition>()

    fun register(
        name: String,
        dependsOn: List<String> = emptyList(),
        required: Boolean = true,
        explicitReady: Boolean = false,
        factory: (ServiceReadiness) -> NetonService,
    ) {
        add(name, dependsOn, required, explicitReady) { ready, _, _ -> factory(ready) }
    }

    fun registerWithContext(
        name: String,
        dependsOn: List<String> = emptyList(),
        required: Boolean = true,
        explicitReady: Boolean = false,
        factory: (ServiceReadiness, ServiceContext) -> NetonService,
    ) {
        add(name, dependsOn, required, explicitReady) { ready, generation, scope ->
            factory(ready, ServiceContext(context, name, generation, scope, ready))
        }
    }

    private fun add(
        name: String, dependsOn: List<String>, required: Boolean, explicitReady: Boolean,
        factory: (ServiceReadiness, Int, CoroutineScope) -> NetonService,
    ) {
        check(!context.isFrozen) { "Service registration after freeze: $name" }
        require(name.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]*"))) { "Invalid service name: $name" }
        check(name !in definitions) { "Duplicate service: $name" }
        definitions[name] = Definition(name, dependsOn.toList(), required, explicitReady, factory)
    }

    internal fun plan(config: Map<String, Any?>): List<Pair<Definition, ServiceOptions>> {
        val options = definitions.keys.associateWith { ServiceOptions.read(it, config) }
        val ordered = mutableListOf<Pair<Definition, ServiceOptions>>()
        val visited = mutableSetOf<String>()
        val path = linkedSetOf<String>()
        fun visit(name: String) {
            if (name in visited) return
            val definition = checkNotNull(definitions[name]) { "Missing service dependency: $name" }
            val setting = options.getValue(name)
            check(setting.enabled) { "Disabled service dependency: $name" }
            check(path.add(name)) { "Service dependency cycle: $path -> $name" }
            definition.dependsOn.forEach(::visit)
            path.remove(name)
            visited.add(name)
            ordered += definition to setting
        }
        definitions.keys.filter { options.getValue(it).enabled }.forEach(::visit)
        for ((definition, setting) in ordered) {
            setting.maxInFlight?.let { budgets[definition.name] = WorkBudget(definition.name, it) }
        }
        return ordered
    }

    internal val isEmpty get() = definitions.isEmpty()
}

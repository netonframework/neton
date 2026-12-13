package neton.core.command

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import neton.core.component.NetonComponent
import neton.core.component.NetonContext
import kotlin.reflect.KClass

internal class CommandCall(
    private val spec: CommandSpec,
    private val bindings: List<CommandBinding>,
    private val values: Map<String, Any>,
    val diagnostic: (String) -> Unit = { println(it) },
) {
    var result = 1
    var cleanupFailed = false
    private val ordered = linkedSetOf<CommandBinding>()

    /** Plan before allocating resources. Explicit bindings win over generated constructors. */
    fun resources(ctx: NetonContext, components: List<NetonComponent<*>>): Set<NetonComponent<*>> {
        val visiting = mutableSetOf<KClass<*>>()
        val selected = linkedSetOf<NetonComponent<*>>()
        fun requireType(type: KClass<*>) {
            if (ctx.getOrNull(type) != null) return
            check(visiting.add(type)) { "Circular command dependency: $type" }
            val binding = bindings.singleOrNull { it.type == type }
            if (binding != null) {
                if (binding !in ordered) {
                    binding.dependencies.forEach(::requireType)
                    ordered.add(binding)
                }
            } else {
                val resource = components.singleOrNull { it is CommandResource && type in it.provides }
                    ?: error("No unique command binding for $type")
                if (resource !in selected) {
                    (resource as CommandResource).requires.forEach(::requireType)
                    selected.add(resource)
                }
            }
            visiting.remove(type)
        }
        spec.dependencies.forEach(::requireType)
        return selected
    }

    suspend fun execute(ctx: NetonContext, initialized: List<NetonComponent<*>>) {
        ordered.forEach { it.bind(ctx) }
        initialized.forEach { it.prepare(ctx) }
        ctx.markValidating()
        ctx.get<neton.core.event.DomainEventBus>().seal()
        ctx.freeze()
        ctx.markStarting()
        initialized.forEach { it.start(ctx) }
        ctx.markReady()
        currentCoroutineContext().ensureActive()
        result = spec.create(ctx, values).execute().also { require(it in 0..255) }
        currentCoroutineContext().ensureActive()
    }
}

package neton.core.command

import neton.core.component.NetonContext
import kotlin.reflect.KClass

interface NetonCommand {
    suspend fun execute(): Int
}

/** Only components advertising command-safe bindings participate in one-shot execution. */
interface CommandResource {
    val provides: Set<KClass<*>>
    val requires: Set<KClass<*>> get() = emptySet()
}

// Static KSP metadata. Reading a command list must never construct business objects.
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class CommandNames(vararg val names: String)

class CommandBinding(
    val type: KClass<*>,
    val dependencies: List<KClass<*>>,
    val bind: (NetonContext) -> Unit,
)

class CommandParameter(val name: String, val type: KClass<*>, val help: String)

class CommandSpec(
    val name: String,
    val description: String,
    val parameters: List<CommandParameter>,
    val dependencies: List<KClass<*>>,
    val create: (NetonContext, Map<String, Any>) -> NetonCommand,
)

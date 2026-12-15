package neton.core.config

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*
import kotlin.reflect.KClass

class ConfigSnapshot<T : Any> internal constructor(val release: String, val value: T)

/** Read-only handle. current() never reparses or copies the document. */
class ConfigRef<T : Any> internal constructor(
    private val type: KClass<T>,
    private val capture: () -> ExternalConfigSnapshot,
) {
    fun current(): T = capture().get(type)
    fun snapshot(): ConfigSnapshot<T> = capture().let { ConfigSnapshot(it.release, it.get(type)) }
}

class ConfigSpec<T : Any>(
    val type: KClass<T>,
    internal val module: String,
    private val serializer: KSerializer<T>,
) {
    internal fun validate(candidate: ExternalConfigSnapshot) {
        val document = JsonObject(candidate.module(module).mapValues { (_, value) ->
            when (value) {
                is String -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                else -> error("Expected scalar configuration in $module")
            }
        })
        candidate.record(type, Json.decodeFromJsonElement(serializer, document))
    }
}

class ConfigRegistry internal constructor(
    specs: List<ConfigSpec<*>>,
    external: ExternalConfig?,
    args: Array<String>,
    private val checkGroup: (ExternalConfigSnapshot) -> Unit,
) {
    private val byType = specs.associateBy { it.type }
    private val capture: () -> ExternalConfigSnapshot

    init {
        require(byType.size == specs.size && specs.distinctBy { it.module }.size == specs.size) {
            "Duplicate typed configuration"
        }
        if (external != null) {
            external.typedValidation = ::validate
            capture = external::snapshot
        } else {
            val env = ConfigLoader.resolveEnvironment(args)
            val local = ExternalConfigSnapshot("local", specs.associate {
                it.module to checkNotNull(ConfigLoader.loadModuleConfig(it.module, environment = env, args = args))
            })
            validate(local)
            local.seal()
            capture = { local }
        }
    }

    private fun validate(candidate: ExternalConfigSnapshot) {
        byType.values.forEach { it.validate(candidate) }
        checkGroup(candidate)
    }

    fun snapshot(): ExternalConfigSnapshot = capture()

    fun <T : Any> ref(type: KClass<T>): ConfigRef<T> {
        check(type in byType) { "Missing configuration for ${type.simpleName}" }
        return ConfigRef(type, capture)
    }
}

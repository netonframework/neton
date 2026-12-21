package neton.ksp

import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*

/** Emit constructor factories. Network and business objects are never constructed during assembly. */
class ServiceProcessor(private val env: SymbolProcessorEnvironment) : SymbolProcessor {
    private val moduleFragments = ModuleFragmentSink.forCompilation(env.codeGenerator)

    private var processed = false
    private val validName = Regex("[A-Za-z][A-Za-z0-9_-]*")

    override fun process(resolver: Resolver): List<KSAnnotated> {
        if (processed) return emptyList()
        processed = true
        val classes = resolver.getSymbolsWithAnnotation(SERVICE).filterIsInstance<KSClassDeclaration>()
            .sortedBy { it.qualifiedName?.asString() }.toList()
        val module = env.options["neton.moduleId"]?.takeIf { it.isNotBlank() }
        val selected = !env.options["neton.modules"].isNullOrBlank()
        val controllers = resolver.getSymbolsWithAnnotation("neton.core.annotations.Controller").any()
        val commands = CommandGeneration(env, resolver)
        val hasCommands = commands.collect(module)
        if (!hasCommands && classes.isEmpty() && !controllers && !selected && env.options["neton.application"] != "true" &&
            !resolver.getSymbolsWithAnnotation("neton.core.annotations.EventHandler").any()) return emptyList()

        val registrations = linkedMapOf<String, String>()
        for (type in classes) {
            val annotation = type.annotations.first { it.annotationType.resolve().declaration.qualifiedName?.asString() == SERVICE }
            val attributes = annotation.arguments.associate { it.name?.asString() to it.value }
            val name = (attributes["name"] as? String).orEmpty().ifBlank {
                type.simpleName.asString().removeSuffix("Service").replaceFirstChar { it.lowercaseChar() }
            }
            val dependencies = (attributes["dependsOn"] as? List<*>)?.map { it.toString() }.orEmpty()
            val required = attributes["required"] != false
            val constructor = type.primaryConstructor
            val error = when {
                !validName.matches(name) || dependencies.any { !validName.matches(it) } -> "Invalid service name or dependency: $name"
                name in registrations -> "Duplicate service: $name"
                name in dependencies || dependencies.distinct().size != dependencies.size -> "Invalid dependencies for $name"
                type.classKind != ClassKind.CLASS || Modifier.ABSTRACT in type.modifiers ||
                    Modifier.INNER in type.modifiers || type.typeParameters.isNotEmpty() ||
                    type.qualifiedName == null || constructor == null ||
                    listOf(type.modifiers, constructor.modifiers).any { Modifier.PRIVATE in it || Modifier.PROTECTED in it } ->
                    "Expected a concrete service with accessible primary constructor"
                type.getAllSuperTypes().none { it.declaration.qualifiedName?.asString() == "neton.core.service.NetonService" } ->
                    "Service $name must implement NetonService"
                else -> null
            }
            if (error != null) {
                env.logger.error(error, type)
                continue
            }
            var explicit = false
            var contextual = false
            val arguments = checkNotNull(constructor).parameters.filterNot { it.hasDefault }.map { p ->
                val resolved = p.type.resolve()
                val fqn = resolved.declaration.qualifiedName?.asString()
                if (fqn == null || resolved.isError || resolved.arguments.isNotEmpty() || p.isVararg) {
                    env.logger.error("Unsupported service constructor parameter: $resolved", p)
                    return emptyList()
                }
                val expression = when (fqn) {
                    "neton.core.service.ServiceContext" -> { contextual = true; "serviceContext" }
                    "neton.core.service.ServiceReadiness" -> { explicit = true; "ready" }
                    "neton.core.component.NetonContext" -> "ctx"
                    "neton.logging.Logger" -> "ctx.get(neton.logging.LoggerFactory::class).get(\"$name\")"
                    else -> "ctx.get($fqn::class)"
                }
                "`${p.name!!.asString()}` = $expression"
            }
            val deps = dependencies.joinToString { "\"$it\"" }
            val method = if (contextual) "registerWithContext" else "register"
            val param = (if (explicit) "ready" else "_") + if (contextual) ", serviceContext" else ""
            registrations[name] = """
                ctx.get(neton.core.service.ServiceRegistry::class).$method("$name", listOf($deps), $required, $explicit) { $param ->
                    ${type.qualifiedName!!.asString()}(${arguments.joinToString()})
                }
            """.trimIndent().prependIndent("        ")
        }
        val code = registrations.values.joinToString("\n")
        if (module != null) {
            if (registrations.isNotEmpty()) {
                moduleFragments.addStat(module, "services", registrations.size)
                moduleFragments.addFragment(module, "services", "Service factories", code)
            }
            return emptyList()
        }

        val logic = sharedAnnotations.any { resolver.getSymbolsWithAnnotation(it).any() }
        // Resolve optional types only in application builds. Pure services need no HTTP artifacts.
        fun available(name: String) = resolver.getClassDeclarationByName(resolver.getKSNameFromString(name)) != null
        val defaults = buildList {
            if (controllers || selected) {
                if (available("neton.http.HttpComponent")) {
                    add("installDefault(neton.core.http.adapter.HttpAdapter::class, neton.http.HttpComponent())")
                }
                if (available("neton.routing.RoutingComponent")) {
                    add("installDefault(neton.core.interfaces.RequestEngine::class, neton.routing.RoutingComponent)")
                }
            }
        }
        val inputs = Dependencies(true, *resolver.getAllFiles().toList().toTypedArray())
        env.codeGenerator.createNewFile(inputs, "neton.application", "Neton").bufferedWriter().use { out ->
            out.appendLine("package neton.application")
            out.appendLine("object Neton {")
            if (hasCommands) out.appendLine(commands.facade(logic))
            out.appendLine("    fun run(args: Array<String> = emptyArray(), block: neton.core.Neton.LaunchBuilder.() -> Unit = {}) {")
            if (hasCommands) {
                val server = when {
                    controllers || registrations.isNotEmpty() -> "true"
                    !selected -> "false"
                    else -> "neton.application.generated.GeneratedApplicationModules.modules.any { " +
                        "(it.stats[\"services\"] ?: 0) > 0 || (it.stats[\"routes\"] ?: 0) > 0 }"
                }
                out.appendLine("        val code = cli().dispatch(args, $server, block)")
                out.appendLine("        if (code != null) {")
                out.appendLine("            if (code != 0) kotlin.system.exitProcess(code)")
                out.appendLine("            return")
                out.appendLine("        }")
                out.appendLine("        neton.core.Neton.run(if (args.firstOrNull() == \"serve\") args.drop(1).toTypedArray() else args) {")
            } else out.appendLine("        neton.core.Neton.run(args) {")
            out.appendLine("            block()")
            if (selected) {
                out.appendLine("            val selected = neton.application.generated.GeneratedApplicationModules.modules")
                out.appendLine("            modules(*selected.toTypedArray())")
            }
            if (defaults.isNotEmpty()) {
                if (!controllers) out.appendLine("            if (selected.any { (it.stats[\"routes\"] ?: 0) > 0 }) {")
                val indent = if (controllers) "            " else "                "
                defaults.forEach { out.appendLine(indent + it) }
                if (!controllers) out.appendLine("            }")
            }
            if (logic || registrations.isNotEmpty()) out.appendLine("            modules(LocalServices)")
            if (controllers) out.appendLine("            modules(neton.core.generated.GeneratedInitializer)")
            out.appendLine("        }")
            out.appendLine("    }")
            out.appendLine("}")
            if (logic || registrations.isNotEmpty()) {
                out.appendLine("private object LocalServices : neton.core.module.ModuleInitializer {")
                out.appendLine("    override val moduleId = \"application-services\"")
                out.appendLine("    override fun initialize(ctx: neton.core.component.NetonContext) {")
                if (logic) out.appendLine("        neton.module.application.generated.ApplicationLogicInitializer.initialize(ctx)")
                out.appendLine(code)
                out.appendLine("    }")
                out.appendLine("}")
            }
        }
        return emptyList()
    }

    companion object {
        internal const val SERVICE = "neton.core.annotations.Service"
    }
}

class ServiceProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor = ServiceProcessor(environment)
}

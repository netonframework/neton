package neton.ksp

import com.google.devtools.ksp.getAllSuperTypes
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*

internal const val COMMAND = "neton.core.annotations.Command"
private const val API = "neton.core.command"
private val namePattern = Regex("[a-z][a-z0-9-]*(:[a-z][a-z0-9-]*)*")
private val optionPattern = Regex("--[a-z][a-z0-9-]*")
private val reserved = setOf("serve", "list", "version", "help")
private val supported = setOf("kotlin.String", "kotlin.Int", "kotlin.Long", "kotlin.Boolean", "kotlin.Double")

private fun KSAnnotated.attributes(name: String) =
    annotations.firstOrNull { it.annotationType.resolve().declaration.qualifiedName?.asString() == name }
        ?.arguments?.associate { it.name?.asString() to it.value }

internal fun commandDeps(type: KSClassDeclaration): String =
    type.primaryConstructor!!.parameters.filterNot { it.hasDefault }.joinToString { parameter ->
        val fqn = parameter.type.resolve().declaration.qualifiedName!!.asString()
        if (fqn == "neton.logging.Logger") "neton.logging.LoggerFactory::class" else "$fqn::class"
    }

/** Selected modules contribute only static descriptors. Never invoke a serving initializer for CLI. */
internal class CommandGeneration(private val env: SymbolProcessorEnvironment, private val resolver: Resolver) {
    private val moduleFragments = ModuleFragmentSink.forCompilation(env.codeGenerator)

    private val names = mutableSetOf<String>()
    private val catalogs = mutableListOf<String>()
    private val bindings = mutableListOf<String>()
    private fun declaration(name: String) = resolver.getClassDeclarationByName(resolver.getKSNameFromString(name))

    fun collect(module: String?): Boolean {
        val entries = resolver.getSymbolsWithAnnotation(COMMAND).filterIsInstance<KSClassDeclaration>()
            .sortedBy { it.qualifiedName?.asString() }.mapNotNull(::entry).toList()
        if (entries.isNotEmpty()) {
            val pkg = if (module == null) "neton.application" else "neton.module.$module.generated"
            val inputs = Dependencies(true, *resolver.getAllFiles().toList().toTypedArray())
            env.codeGenerator.createNewFile(inputs, pkg, "GeneratedCommands").bufferedWriter().use { out ->
                out.appendLine("package $pkg")
                out.appendLine("@$API.CommandNames(${names.joinToString(transform = ::kotlinString)})")
                out.appendLine("object GeneratedCommands {")
                out.appendLine("    fun commands() = listOf(${entries.joinToString()})")
                out.appendLine("}")
            }
            catalogs += "$pkg.GeneratedCommands.commands()"
            if (module != null) {
                moduleFragments.addStat(module, "commands", entries.size)
                moduleFragments.addFragment(module, "commands", "Commands use the static catalog", "")
            }
        }
        if (module != null) return false
        for (id in env.options["neton.modules"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val pkg = "neton.module.$id.generated"
            val catalog = declaration("$pkg.GeneratedCommands")
            if (catalog != null) {
                val imported = catalog.attributes("$API.CommandNames")?.get("names") as? List<*>
                if (imported.isNullOrEmpty()) env.logger.error("Missing command names for $id")
                imported.orEmpty().forEach {
                    if (!names.add(it.toString())) env.logger.error("Duplicate command: $it in $id")
                }
                catalogs += "$pkg.GeneratedCommands.commands()"
            }
            val pascal = id.split('-').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
            val logic = "$pkg.${pascal}LogicInitializer"
            if (declaration(logic)?.declarations?.any { it.simpleName.asString() == "commandBindings" } == true) {
                bindings += "$logic.commandBindings()"
            }
        }
        return catalogs.isNotEmpty()
    }

    fun facade(localLogic: Boolean): String {
        if (localLogic) bindings += "neton.module.application.generated.ApplicationLogicInitializer.commandBindings()"
        val all = catalogs.joinToString(" + ")
        val deps = bindings.joinToString(" + ").ifEmpty { "emptyList()" }
        return """
            private fun cli() = $API.CommandLine($all, $deps)
            suspend fun execute(args: Array<String>, block: neton.core.Neton.LaunchBuilder.() -> Unit = {}): Int =
                cli().execute(args, block)
            suspend fun executeWithDiagnostics(
                args: Array<String>, diagnostic: (String) -> Unit,
                block: neton.core.Neton.LaunchBuilder.() -> Unit = {},
            ): Int = $API.CommandLine($all, $deps, diagnostic).execute(args, block)
        """.trimIndent().prependIndent("    ")
    }

    private fun entry(type: KSClassDeclaration): String? {
        fun reject(reason: String, at: KSNode = type): String? {
            env.logger.error(reason, at)
            return null
        }
        val attrs = type.attributes(COMMAND)!!
        val name = attrs["name"].toString()
        if (!namePattern.matches(name) || name in reserved) return reject("Invalid or reserved command: $name")
        if (!names.add(name)) return reject("Duplicate command: $name")
        val ctor = type.primaryConstructor
        val hidden = setOf(Modifier.PRIVATE, Modifier.PROTECTED)
        if (ctor == null || type.classKind != ClassKind.CLASS || type.qualifiedName == null ||
            type.typeParameters.isNotEmpty() || type.modifiers.any { it in hidden || it == Modifier.INNER || it == Modifier.ABSTRACT } ||
            ctor.modifiers.any { it in hidden } ||
            type.getAllSuperTypes().none { it.declaration.qualifiedName?.asString() == "$API.NetonCommand" }
        ) return reject("Expected a concrete NetonCommand with accessible primary constructor")
        val args = mutableListOf<String>()
        for (p in ctor.parameters.filterNot { it.hasDefault }) {
            val resolved = p.type.resolve()
            val fqn = resolved.declaration.qualifiedName?.asString()
            if (fqn == null || resolved.isError || resolved.arguments.isNotEmpty() || p.isVararg ||
                fqn in scopedTypes || (resolved.declaration as? KSClassDeclaration)?.getAllSuperTypes()
                    ?.any { it.declaration.qualifiedName?.asString() in scopedTypes } == true
            ) return reject("Unsupported command dependency: $resolved", p)
            val expr = if (fqn == "neton.logging.Logger") "ctx.get(neton.logging.LoggerFactory::class).get(${kotlinString(name)})"
                else "ctx.get($fqn::class)"
            args += "`${p.name!!.asString()}` = $expr"
        }
        val params = linkedMapOf<String, String>()
        val setters = mutableListOf<String>()
        for (p in type.getDeclaredProperties()) {
            val arg = p.attributes("neton.core.annotations.Argument")
            val option = p.attributes("neton.core.annotations.Option")
            val parameter = arg ?: option ?: continue
            val property = p.simpleName.asString()
            val key = option?.get("name")?.toString() ?: property
            val resolved = p.type.resolve()
            val fqn = resolved.declaration.qualifiedName?.asString()
            if (arg != null && option != null || !p.isMutable || p.modifiers.any { it in hidden } ||
                p.setter?.modifiers?.any { it in hidden } == true || fqn !in supported || resolved.isMarkedNullable ||
                (option != null && (!optionPattern.matches(key) || key in setOf("--help", "--version", "--env") ||
                    Modifier.LATEINIT in p.modifiers)) || key in params
            ) return reject("Invalid command parameter: $property", p)
            if (option == null && !property.matches(Regex("[a-zA-Z_][a-zA-Z0-9_]*"))) return reject("Invalid argument name", p)
            val quoted = kotlinString(key)
            params[key] = "$API.CommandParameter($quoted, $fqn::class, ${kotlinString(parameter["help"] as? String ?: "")})"
            setters += "values[$quoted]?.let { instance.`$property` = it as $fqn }"
        }
        val description = kotlinString(attrs["description"] as? String ?: "")
        return """
            $API.CommandSpec(${kotlinString(name)}, $description, listOf(${params.values.joinToString()}),
                listOf(${commandDeps(type)})) { ctx, values ->
                val instance = ${type.qualifiedName!!.asString()}(${args.joinToString()})
                ${setters.joinToString("\n                ")}
                instance
            }
        """.trimIndent()
    }
}

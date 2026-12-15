package neton.ksp

import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*
import com.google.devtools.ksp.validate

class BusinessProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor = BusinessProcessor(environment)
}

private const val ANNOTATIONS = "neton.core.annotations."
internal val contractName = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
internal fun KSAnnotated.mark(name: String) = annotations.firstOrNull {
    it.annotationType.resolve().declaration.qualifiedName?.asString() == ANNOTATIONS + name
}
internal fun KSAnnotation.arg(name: String) = arguments.single { it.name?.asString() == name }.value.toString()
private fun KSDeclaration.markSerializable() = annotations.any {
    it.annotationType.resolve().declaration.qualifiedName?.asString() == "kotlinx.serialization.Serializable"
}

private class BusinessProcessor(private val env: SymbolProcessorEnvironment) : SymbolProcessor {
    override fun process(resolver: Resolver): List<KSAnnotated> {
        val deferred = mutableListOf<KSAnnotated>()
        val events = mutableSetOf<Pair<String, Int>>()
        for (kind in listOf("Config", "Event")) {
            for (symbol in resolver.getSymbolsWithAnnotation(ANNOTATIONS + kind)) {
                if (!symbol.validate(apiFeatures = apiFeatures)) {
                    deferred.add(symbol)
                    continue
                }
                val d = symbol as KSDeclaration
                val name = d.simpleName.asString()
                val pkg = d.packageName.asString()
                try {
                    require(pkg.isNotEmpty() && d.parentDeclaration == null && d.typeParameters.isEmpty() &&
                        Modifier.PRIVATE !in d.modifiers) { "Expected a top-level, visible, non-generic declaration" }
                    val annotation = requireNotNull(d.mark(kind))
                    val id = annotation.arg(if (kind == "Config") "module" else "name")
                    require(contractName.matches(id)) { "Invalid contract name" }
                    if (kind == "Config") require(Regex("[A-Za-z0-9_-]{1,64}").matches(id)) {
                        "Expected a module name without the .conf suffix"
                    }
                    val visibility = if (Modifier.INTERNAL in d.modifiers) "internal " else ""
                    val body = when (kind) {
                        "Config" -> {
                            require(d is KSClassDeclaration && Modifier.DATA in d.modifiers && d.markSerializable() &&
                                d.declarations.filterIsInstance<KSPropertyDeclaration>().none { it.isMutable } &&
                                d.primaryConstructor!!.parameters.all { p ->
                                    p.isVal && p.type.resolve().declaration.qualifiedName?.asString() in
                                        setOf("kotlin.String", "kotlin.Int", "kotlin.Long", "kotlin.Double", "kotlin.Boolean")
                                }) { "Expected @Serializable data class with scalar val properties" }
                            """
                                val ${name}Spec = neton.core.config.ConfigSpec($name::class, "$id", $name.serializer())
                            """.trimIndent()
                        }
                        else -> {
                            val version = annotation.arg("version").toInt()
                            require(version > 0 && d is KSClassDeclaration && d.markSerializable() &&
                                Modifier.DATA in d.modifiers) { "Expected @Serializable event data class and positive version" }
                            require(events.add(id to version)) { "Duplicate event identity" }
                            """val ${name}Event = neton.durable.EventType($name::class, "$id", $version, $name.serializer())"""
                        }
                    }
                    env.codeGenerator.createNewFile(Dependencies(false, d.containingFile!!), pkg, name + kind)
                        .bufferedWriter().use {
                            it.write("package $pkg\n\n" + visibility + body + "\n")
                        }
                } catch (e: IllegalArgumentException) {
                    env.logger.error("@$kind $name: ${e.message}", d)
                }
            }
        }
        return deferred
    }
}

package fixture

import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.KSAnnotated

/** Test-only processor. Both the source and the generated controller need the third round. */
class LateProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment) = object : SymbolProcessor {
        private var round = 0

        override fun process(resolver: Resolver): List<KSAnnotated> {
            val (name, body) = when (++round) {
                1 -> "LateController" to """
                    @neton.core.annotations.Controller("/billing")
                    class LateController {
                        @neton.core.annotations.Get("/late")
                        fun read(): LateReply = LateReply(2)
                    }
                """
                2 -> "LateReply" to "@kotlinx.serialization.Serializable data class LateReply(val id: Long)"
                else -> return emptyList()
            }
            environment.codeGenerator.createNewFile(Dependencies.ALL_FILES, "fixture.billing", name)
                .bufferedWriter().use { it.write("package fixture.billing\n$body\n") }
            return emptyList()
        }
    }
}

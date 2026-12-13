package neton.ksp

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspSourcesDir
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import kotlin.test.*

@OptIn(ExperimentalCompilerApi::class)
class ServiceProcessorTest {
    private fun compilation(source: String, module: String? = null) = KotlinCompilation().apply {
        sources = listOf(
            SourceFile.kotlin("Service.kt", """
                package neton.core.annotations
                annotation class Service(val name: String = "", val dependsOn: Array<String> = [], val required: Boolean = true)
            """.trimIndent()),
            SourceFile.kotlin("Api.kt", """
                package neton.core.service
                interface NetonService
                interface ServiceRegistry {
                    fun register(name: String, dependencies: List<String>, required: Boolean, explicit: Boolean,
                                 factory: (Any) -> NetonService)
                }
            """.trimIndent()),
            SourceFile.kotlin("Context.kt", """
                package neton.core.component
                interface NetonContext { fun <T: Any> get(type: kotlin.reflect.KClass<T>): T }
            """.trimIndent()),
            SourceFile.kotlin("Module.kt", """
                package neton.core.module
                interface ModuleInitializer {
                    val moduleId: String
                    val stats: Map<String, Int>
                    fun initialize(ctx: neton.core.component.NetonContext)
                }
            """.trimIndent()),
            SourceFile.kotlin("Fixture.kt", """
                package fixture
                import neton.core.annotations.Service
                import neton.core.service.NetonService
                $source
            """.trimIndent()),
        )
        inheritClassPath = true
        configureKsp {
            symbolProcessorProviders += ServiceProcessorProvider()
            symbolProcessorProviders += ModuleInitializerProcessorProvider()
            if (module != null) processorOptions["neton.moduleId"] = module
            withCompilation = false
        }
    }

    @Test fun rejectsBadContractAndDuplicateNames() {
        val result = compilation("""
            @Service class Invalid
            @Service class WorkerService : NetonService
            @Service("worker") class ZService : NetonService
        """).compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertContains(result.messages, "must implement NetonService")
        assertContains(result.messages, "Duplicate service: worker")
    }

    @Test fun moduleContributesFactoriesWithoutGeneratingApplicationEntry() {
        val compilation = compilation("""
            class Dependency
            @Service class GameService(val logic: Dependency) : NetonService
        """, "runtime")
        val result = compilation.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val generated = compilation.kspSourcesDir.walk().filter { it.extension == "kt" }.toList()
        assertFalse(generated.any { it.name == "Neton.kt" })
        val initializer = generated.single { it.name.endsWith("ModuleInitializer.kt") }.readText()
        assertContains(initializer, "register(\"game\"")
        assertContains(initializer, "ctx.get(fixture.Dependency::class)")
    }
}

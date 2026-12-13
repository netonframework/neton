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
                annotation class Handler
                annotation class Dispatcher
                annotation class Logic
                annotation class Service(val name: String = "", val dependsOn: Array<String> = [], val required: Boolean = true)
            """.trimIndent()),
            SourceFile.kotlin("Messaging.kt", """
                package neton.core.messaging
                interface MessageDispatcher<C, M, R>
                interface SessionContext<U>
            """.trimIndent()),
            SourceFile.kotlin("Api.kt", """
                package neton.core.service
                class ServiceContext
                interface NetonService
                interface ServiceRegistry {
                    fun registerWithContext(name: String, dependencies: List<String>, required: Boolean, explicit: Boolean,
                                            factory: (Any, ServiceContext) -> NetonService)
                    fun register(name: String, dependencies: List<String>, required: Boolean, explicit: Boolean,
                                 factory: (Any) -> NetonService)
                }
            """.trimIndent()),
            SourceFile.kotlin("Context.kt", """
                package neton.core.component
                interface NetonContext {
                    fun <T: Any> get(type: kotlin.reflect.KClass<T>): T
                    fun <T: Any> getOrNull(type: kotlin.reflect.KClass<T>): T?
                    fun <T: Any> bind(type: kotlin.reflect.KClass<T>, value: T)
                }
            """.trimIndent()),
            SourceFile.kotlin("Core.kt", """
                package neton.core
                object Neton {
                    class LaunchBuilder { fun modules(vararg modules: neton.core.module.ModuleInitializer) {} }
                    fun run(args: Array<String>, block: LaunchBuilder.() -> Unit) {}
                }
            """.trimIndent()),
            SourceFile.kotlin("Module.kt", """
                package neton.core.module
                interface ModuleInitializer {
                    val moduleId: String
                    val stats: Map<String, Int> get() = emptyMap()
                    fun initialize(ctx: neton.core.component.NetonContext)
                }
            """.trimIndent()),
            SourceFile.kotlin("Fixture.kt", """
                package fixture
                import neton.core.annotations.*
                import neton.core.messaging.*
                import neton.core.service.NetonService
                $source
            """.trimIndent()),
        )
        inheritClassPath = true
        configureKsp {
            symbolProcessorProviders += LogicProcessorProvider()
            symbolProcessorProviders += ServiceProcessorProvider()
            symbolProcessorProviders += ModuleInitializerProcessorProvider()
            if (module != null) processorOptions["neton.moduleId"] = module
            withCompilation = false
        }
    }

    @Test fun assemblesSharedGraphBeforeContextualService() {
        val compilation = compilation("""
            @Logic class Store
            @Handler class HandlerImpl(val store: Store)
            @Dispatcher class Dispatch(val handler: HandlerImpl) : MessageDispatcher<Unit, String, Unit>
            @Service class Demo(val ctx: neton.core.service.ServiceContext, val router: Dispatch) : NetonService
        """)
        val result = compilation.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val files = compilation.kspSourcesDir.walk().filter { it.extension == "kt" }.toList()
        val graph = files.single { it.name == "ApplicationLogicInitializer.kt" }.readText()
        val indices = listOf("Store", "HandlerImpl", "Dispatch").map { graph.indexOf("ctx.bind(fixture.$it::class") }
        assertTrue(indices.all { it >= 0 } && indices == indices.sorted())
        assertContains(files.single { it.name == "Neton.kt" }.readText(), "registerWithContext")
    }

    @Test fun rejectsGenerationInSingleton() {
        val result = compilation("""
            @Handler class Bad(val ctx: neton.core.service.ServiceContext)
        """, "fixture").compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertContains(result.messages, "Cannot inject scoped")
    }

    @Test fun rejectsSessionImplementationInSharedHandler() {
        val result = compilation("""
            class Session : SessionContext<String>
            @Handler class Bad(val session: Session)
        """, "fixture").compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertContains(result.messages, "Cannot inject scoped")
    }

    @Test fun dispatcherRequiresContract() {
        val result = compilation("@Dispatcher class Invalid", "fixture").compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertContains(result.messages, "must implement MessageDispatcher")
    }

    @Test fun rejectsMessageCycle() {
        val result = compilation("""
            @Handler class A(val b: B)
            @Dispatcher class B(val a: A) : MessageDispatcher<Unit, String, Unit>
        """, "fixture").compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertContains(result.messages, "circular dependency")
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

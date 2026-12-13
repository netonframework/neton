package neton.ksp

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspSourcesDir
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import kotlin.test.*

@OptIn(ExperimentalCompilerApi::class)
class ServiceProcessorTest {
    private fun compilation(
        source: String, module: String? = null, web: Boolean = false, selected: Boolean = false,
    ) = KotlinCompilation().apply {
        sources = listOf(
            SourceFile.kotlin("Service.kt", """
                package neton.core.annotations
                annotation class Command(val name: String, val description: String = "")
                annotation class Argument(val help: String = "")
                annotation class Option(val name: String, val help: String = "")
                annotation class Controller
                annotation class Handler
                annotation class Dispatcher
                annotation class Logic
                annotation class Service(val name: String = "", val dependsOn: Array<String> = [], val required: Boolean = true)
            """.trimIndent()),
            SourceFile.kotlin("Command.kt", """
                package neton.core.command
                interface NetonCommand { suspend fun execute(): Int }
                annotation class CommandNames(vararg val names: String)
                class CommandBinding(type: kotlin.reflect.KClass<*>, deps: List<kotlin.reflect.KClass<*>>,
                    bind: (neton.core.component.NetonContext) -> Unit)
                class CommandParameter(name: String, type: kotlin.reflect.KClass<*>, help: String)
                class CommandSpec(name: String, description: String, params: List<CommandParameter>,
                    deps: List<kotlin.reflect.KClass<*>>, create: (neton.core.component.NetonContext, Map<String, Any>) -> NetonCommand)
                class CommandLine(commands: List<CommandSpec>, bindings: List<CommandBinding>, diagnostic: (String) -> Unit = {}) {
                    suspend fun execute(args: Array<String>, block: neton.core.Neton.LaunchBuilder.() -> Unit): Int = 0
                    fun dispatch(args: Array<String>, hasServer: Boolean, block: neton.core.Neton.LaunchBuilder.() -> Unit): Int? = null
                }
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
                    class LaunchBuilder {
                        fun modules(vararg modules: neton.core.module.ModuleInitializer) {}
                        fun installDefault(type: kotlin.reflect.KClass<*>, component: Any) {}
                    }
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
                import neton.core.command.NetonCommand
                $source
            """.trimIndent()),
        ) + if (!web) emptyList() else listOf(
            SourceFile.kotlin("Http.kt", "package neton.http\nclass HttpComponent"),
            SourceFile.kotlin("Adapter.kt", "package neton.core.http.adapter\ninterface HttpAdapter"),
            SourceFile.kotlin("Routing.kt", "package neton.routing\nobject RoutingComponent"),
            SourceFile.kotlin("Engine.kt", "package neton.core.interfaces\ninterface RequestEngine"),
            SourceFile.kotlin("Initializer.kt", """
                package neton.core.generated
                object GeneratedInitializer : neton.core.module.ModuleInitializer {
                    override val moduleId = "application"
                    override fun initialize(ctx: neton.core.component.NetonContext) {}
                }
            """.trimIndent()),
            SourceFile.kotlin("Selection.kt", """
                package neton.application.generated
                object GeneratedApplicationModules {
                    val modules = emptyList<neton.core.module.ModuleInitializer>()
                }
            """.trimIndent()),
        )
        inheritClassPath = true
        configureKsp {
            symbolProcessorProviders += LogicProcessorProvider()
            symbolProcessorProviders += ServiceProcessorProvider()
            symbolProcessorProviders += ModuleInitializerProcessorProvider()
            if (selected) processorOptions["neton.modules"] = "billing"
            if (module != null) processorOptions["neton.moduleId"] = module
            withCompilation = false
        }
    }

    private fun entry(source: String, selected: Boolean = false): String {
        val compilation = compilation(source, web = true, selected = selected)
        val result = compilation.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        return compilation.kspSourcesDir.walk().single { it.name == "Neton.kt" }.readText()
    }

    @Test fun commandOnlyEntryAndModuleFactories() {
        val source = """
            @Logic class UserLogic
            @Command("user:show") class Show(val logic: UserLogic) : NetonCommand {
                @Argument var id = 0L
                @Option("--json") var json = false
                override suspend fun execute() = 0
            }
        """
        val generated = entry(source)
        assertContains(generated, "suspend fun execute")
        assertContains(generated, "ApplicationLogicInitializer.commandBindings()")
        assertFalse("HttpComponent" in generated)
        val library = compilation(source, module = "billing")
        val result = library.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val catalog = library.kspSourcesDir.walk().single { it.name == "GeneratedCommands.kt" }.readText()
        assertContains(catalog, "neton.module.billing.generated")
        assertContains(catalog, "kotlin.Long::class")
        assertContains(catalog, "kotlin.Boolean::class")
    }

    @Test fun selectedCommandMetadataAndNameConflicts() {
        fun app(source: String) = compilation(source, selected = true, web = true).apply {
            sources = sources + SourceFile.kotlin("Catalog.kt", """
                package neton.module.billing.generated
                @neton.core.command.CommandNames("user:show")
                object GeneratedCommands { fun commands() = emptyList<neton.core.command.CommandSpec>() }
            """.trimIndent())
        }
        val selected = app("")
        val result = selected.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        assertContains(selected.kspSourcesDir.walk().single { it.name == "Neton.kt" }.readText(),
            "neton.module.billing.generated.GeneratedCommands.commands()")
        val duplicate = app("""
            @Command("user:show") class Show : NetonCommand { override suspend fun execute() = 0 }
        """).compile()
        assertContains(duplicate.messages, "Duplicate command")
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, duplicate.exitCode)
    }

    @Test fun rejectsInvalidCommandDeclarations() {
        val result = compilation("""
            @Command("serve") class Reserved
            @Command("bad") class Missing
            @Command("show") class Invalid : NetonCommand {
                @Option("--env") var env = ""
                override suspend fun execute() = 0
            }
            @Command("read") class Read : NetonCommand {
                @Argument val id = 1
                override suspend fun execute() = 0
            }
        """).compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        for (text in listOf("reserved command", "concrete NetonCommand", "parameter: env", "parameter: id")) {
            assertContains(result.messages, text)
        }
    }

    @Test fun controllerDefaultsAndNoArgEntry() {
        val generated = entry("@Controller class Api")
        assertContains(generated, "args: Array<String> = emptyArray()")
        assertContains(generated, "installDefault(neton.core.http.adapter.HttpAdapter::class")
        assertContains(generated, "installDefault(neton.core.interfaces.RequestEngine::class")
        assertContains(generated, "modules(neton.core.generated.GeneratedInitializer)")
    }

    @Test fun serviceWithWebLibrariesDoesNotOpenHttp() {
        assertFalse(entry("@Service class Demo : NetonService").contains("installDefault"))
    }

    @Test fun selectedModulesUseOnlyDeclaredRoutes() {
        val generated = entry("class App", selected = true)
        assertContains(generated, "if (selected.any { (it.stats[\"routes\"] ?: 0) > 0 })")
        assertContains(generated, "installDefault(")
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

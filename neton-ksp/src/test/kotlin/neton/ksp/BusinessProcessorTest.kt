package neton.ksp

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import com.tschuchort.compiletesting.kspSourcesDir
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import kotlin.test.*

@OptIn(ExperimentalCompilerApi::class)
class BusinessProcessorTest {
    private fun fixture(source: String) = KotlinCompilation().apply {
        sources = listOf(
            SourceFile.kotlin("Db.kt", "package neton.database.api\ninterface DbContext"),
            SourceFile.kotlin("Serializable.kt", "package kotlinx.serialization\nannotation class Serializable"),
            SourceFile.kotlin("Neton.kt", """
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
                    fun initialize(ctx: neton.core.component.NetonContext)
                }
            """.trimIndent()),
            SourceFile.kotlin("Context.kt", """
                package neton.core.component
                import kotlin.reflect.KClass
                class NetonContext {
                    fun <T : Any> get(type: KClass<T>): T = error("compile only")
                    fun <T : Any> getOrNull(type: KClass<T>): T? = null
                    fun <T : Any> bind(type: KClass<T>, instance: T) {}
                }
            """.trimIndent()),
            SourceFile.kotlin("Durable.kt", """
                package neton.durable
                import neton.database.api.DbContext
                class EventType<T : Any>(type: kotlin.reflect.KClass<T>, name: String, version: Int, serializer: Any)
                class EventHandlers {
                    fun register(id: String, configure: EventSubscription.() -> Unit) {}
                }
                class EventSubscription {
                    fun <T : Any> on(type: EventType<T>, handler: suspend (DbContext, T) -> Unit) {}
                }
            """.trimIndent()),
            SourceFile.kotlin("Fixture.kt", """
                package neton.core.annotations
                import neton.database.api.DbContext
                import kotlinx.serialization.Serializable
                annotation class Config(val module: String)
                annotation class Logic
                annotation class Handler
                annotation class EventHandler(val subscription: String)
                annotation class Event(val name: String, val version: Int)
                @Event("payment", 1) @Serializable data class Paid(val id: Long) { companion object { fun serializer() = Unit } }
                @Event("payment", 2) @Serializable data class PaidV2(val id: Long) { companion object { fun serializer() = Unit } }
                $source
            """.trimIndent())
        )
        inheritClassPath = true
        messageOutputStream = java.io.OutputStream.nullOutputStream()
        configureKsp {
            symbolProcessorProviders += BusinessProcessorProvider()
            symbolProcessorProviders += LogicProcessorProvider()
            symbolProcessorProviders += ServiceProcessorProvider()
            withCompilation = true
        }
    }

    @Test fun invalidContractsStopCompilation() {
        val result = fixture("""
            @Config("policy.conf") data class InvalidName(val amount: Long)
            @Config("policy") data class Mutable(var amount: Long)
            @Event("payment", 0) data class Unversioned(val id: Long)
        """).compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        assertContains(result.messages, "scalar val properties")
        assertContains(result.messages, "without the .conf suffix")
        assertContains(result.messages, "positive version")
    }

    @Test fun invalidSubscribersStopCompilation() {
        val result = fixture("""
            @Handler @EventHandler("mixed") class Mixed
            @EventHandler("bad id") class Invalid
            @EventHandler("empty") class Empty
            @EventHandler("history.record") class History {
                fun invalid() {}
                suspend fun one(db: DbContext, event: Paid) {}
                suspend fun two(db: DbContext, event: Paid) {}
            }
            @EventHandler("history.record") class OtherHistory
        """).compile()
        assertEquals(KotlinCompilation.ExitCode.COMPILATION_ERROR, result.exitCode)
        for (message in listOf("standalone concrete class", "duplicate event subscription: bad id",
            "requires at least one event method", "Expected @EventHandler suspend fun",
            "Duplicate event route in history.record", "duplicate event subscription: history.record")) {
            assertContains(result.messages, message)
        }
    }

    @Test fun standaloneSubscriberUsesExplicitIdentityAndOverloadedFunctions() {
        val compilation = fixture("""
            @EventHandler("history.record") class Renamed {
                private fun helper() = Unit
                suspend fun accept(db: DbContext, event: Paid) {}
                suspend fun accept(db: DbContext, event: PaidV2) {}
            }
        """)
        val result = compilation.compile()
        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val code = compilation.kspSourcesDir.walkTopDown().filter { it.extension == "kt" }.joinToString { it.readText() }
        assertContains(code, "ApplicationLogicInitializer.initialize(ctx)")
        assertContains(code, "register(\"history.record\")")
        assertContains(code, "on(neton.core.annotations.PaidEvent, instance::`accept`)")
        assertContains(code, "on(neton.core.annotations.PaidV2Event, instance::`accept`)")
        assertFalse(code.contains("::`helper`"))
    }
}

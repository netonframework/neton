package neton.core.command

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import neton.core.component.NetonComponent
import neton.core.component.NetonContext
import kotlin.reflect.KClass
import kotlin.test.*

class CommandLineTest {
    private class Value
    private class Logic(val value: Value)
    private class Unused

    private class Resource(val events: MutableList<String>, val failStop: Boolean = false) :
        NetonComponent<Unit>, CommandResource {
        override val provides = setOf<KClass<*>>(Value::class)
        override fun defaultConfig() = Unit
        override suspend fun init(ctx: NetonContext, config: Unit) {
            events += "init"
            ctx.bind(Value())
        }
        override suspend fun start(ctx: NetonContext) { events += "start" }
        override suspend fun stop(ctx: NetonContext) {
            events += "stop"
            check(!failStop)
        }
    }

    private fun cli(events: MutableList<String>, action: (Map<String, Any>) -> Int): CommandLine {
        val spec = CommandSpec("work", "Run once", listOf(
            CommandParameter("id", Long::class, ""),
            CommandParameter("--format", String::class, ""),
        ), listOf(Logic::class)) { ctx, values ->
            assertTrue(ctx.isFrozen)
            assertSame(ctx.get<Value>(), ctx.get<Logic>().value)
            events += "create"
            object : NetonCommand {
                override suspend fun execute(): Int {
                    events += "execute"
                    return action(values)
                }
            }
        }
        return CommandLine(listOf(spec), listOf(
            CommandBinding(Logic::class, listOf(Value::class)) { it.bind(Logic(it.get())) },
            CommandBinding(Unused::class, emptyList()) { error("unused binding") },
        ))
    }

    @Test fun embeddedCallerCanCaptureUsageDiagnostics() = runBlocking {
        val messages = mutableListOf<String>()
        val cli = CommandLine(emptyList(), diagnostic = { messages += it })
        assertEquals(2, cli.execute(arrayOf("missing")) { fail("unexpected launch") })
        assertEquals(listOf("Unknown command. Run list for available commands."), messages)
    }

    @Test fun parsesBeforeRunningTheBuilder() = runBlocking {
        val line = cli(mutableListOf()) { error("unexpected invocation") }
        for (args in listOf(listOf("--version"), listOf("list"), listOf("help", "work"), listOf("work", "-h"))) {
            assertEquals(0, line.execute(args.toTypedArray()) { fail("must not load config") })
        }
        for (args in listOf(listOf("work"), listOf("work", "bad"), listOf("work", "2", "--bad"), listOf("unknown"))) {
            assertEquals(2, line.execute(args.toTypedArray()) { fail("must not allocate") })
        }
    }

    @Test fun runsSelectedGraphOnlyAndKeepsTokenOwnership() = runBlocking {
        val events = mutableListOf<String>()
        val line = cli(events) {
            assertEquals(-7L, it["id"])
            assertEquals("--env=literal", it["--format"])
            19
        }
        val code = line.execute(arrayOf("work", "-7", "--format", "--env=literal", "--server.port=8000")) {
            install(Resource(events)) {}
            install(object : NetonComponent<Unit> {
                override fun defaultConfig() = Unit
                override suspend fun init(ctx: NetonContext, config: Unit) = fail("unrelated component")
            }) {}
            onStart { fail("serving hook") }
            onReady { fail("serving hook") }
        }
        assertEquals(19, code)
        assertEquals(listOf("init", "start", "create", "execute", "stop"), events)
    }

    @Test fun failureAndCancellationStillCloseResources() = runBlocking {
        for (mode in listOf("stop", "cancel", "fail", "invalid")) {
            val events = mutableListOf<String>()
            val line = cli(events) {
                when (mode) {
                    "cancel" -> throw CancellationException("cancel")
                    "fail" -> error("failed")
                    "invalid" -> 256
                    else -> 0
                }
            }
            suspend fun runOnce() = line.execute(arrayOf("work", "1")) { install(Resource(events, mode == "stop")) {} }
            if (mode == "cancel") assertFailsWith<CancellationException> { runOnce() }
            else assertEquals(1, runOnce())
            assertEquals("stop", events.last())
        }
    }

    @Test fun overlappingInvocationsCannotReconfigureOrCloseTheOwner() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val line = CommandLine(listOf(CommandSpec("once", "", emptyList(), emptyList()) { _, _ ->
            object : NetonCommand {
                override suspend fun execute(): Int {
                    started.complete(Unit)
                    finish.await()
                    return 0
                }
            }
        }))
        val first = async { line.execute(arrayOf("once")) }
        started.await()
        try {
            assertEquals(1, line.execute(arrayOf("once")) { fail("competing builder") })
            assertEquals(0, line.execute(arrayOf("--help")) { fail("help builder") })
        } finally { finish.complete(Unit) }
        assertEquals(0, first.await())
        assertEquals(0, line.execute(arrayOf("once")))
    }

    @Test fun preboundInstancesWin() = runBlocking {
        val events = mutableListOf<String>()
        val code = cli(events) { 0 }.execute(arrayOf("work", "2")) {
            bind(Value::class, Value())
            install(Resource(events)) {}
        }
        assertEquals(0, code)
        assertEquals(listOf("create", "execute"), events)
    }
}

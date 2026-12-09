package neton.logging.internal

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import neton.logging.LogLevel
import neton.logging.emptyFields
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Phase 2 Async Dispatcher 行为契约测试（11B.7）。
 * 需在 Native target 运行（createTestRoutingLoggerFactory 依赖 createAsyncLogDispatcher 的 Native actual）。
 */
class AsyncDispatcherPhase2ContractTest {

    @Test
    fun shutdownDeadlineIncludesAnInFlightSinkWrite() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val warning = CompletableDeferred<String>()
        val sinkClosed = CompletableDeferred<Unit>()
        val sink = object : Sink {
            override fun writeLine(line: String): Unit = runBlocking {
                entered.complete(Unit)
                release.await()
                if (line.contains("\"msg\":\"log.flush_timeout\"")) warning.complete(line)
            }
            override fun flush() = Unit
            override fun close() { sinkClosed.complete(Unit) }
        }
        val dispatcher = createAsyncLogDispatcher(mapOf("stdout" to sink), 1, 10L, 1, 80L, 1L)
        try {
            dispatcher.dispatch(setOf("stdout"), "in-flight\n", LogLevel.DEBUG)
            withTimeout(5_000) { entered.await() }
            val close = async(Dispatchers.Default) { dispatcher.close() }
            withTimeout(2_000) { close.await() }
            assertFalse(sinkClosed.isCompleted)
            assertFalse(warning.isCompleted)
            release.complete(Unit)
            assertTrue(withTimeout(5_000) { warning.await() }.contains("\"timeoutMs\":80}"))
            withTimeout(5_000) { sinkClosed.await() }
        } finally {
            release.complete(Unit)
            dispatcher.close()
        }
    }

    @Test
    fun droppedWarningNeverWritesFromTheProducer() = runBlocking {
        val writerEntered = CompletableDeferred<Unit>()
        val releaseSink = CompletableDeferred<Unit>()
        val warning = CompletableDeferred<String>()
        val sink = object : Sink {
            override fun writeLine(line: String): Unit = runBlocking {
                writerEntered.complete(Unit)
                releaseSink.await()
                if (line.contains("\"msg\":\"log.dropped\"")) warning.complete(line)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val dispatcher = createAsyncLogDispatcher(mapOf("stdout" to sink), 1, 10L, 1, 500L, 1L)
        try {
            dispatcher.dispatch(setOf("stdout"), "first\n", LogLevel.DEBUG)
            withTimeout(5_000) { writerEntered.await() }
            dispatcher.dispatch(setOf("stdout"), "queued\n", LogLevel.DEBUG)
            val producer = async(Dispatchers.Default) { dispatcher.dispatch(setOf("stdout"), "dropped\n", LogLevel.DEBUG) }
            withTimeout(2_000) { producer.await() }
            assertFalse(warning.isCompleted)
            releaseSink.complete(Unit)
            assertTrue(withTimeout(5_000) { warning.await() }.contains("\"dropped\":1,"))
        } finally {
            releaseSink.complete(Unit)
            dispatcher.close()
        }
    }

    @Test
    fun debugInfo_droppedWhenQueueFull_andLogDroppedAppears() = runBlocking {
        val collect = CollectingSink()
        val config = LoggingConfig(
            rules = listOf(
                RouteRule("all", LogLevel.entries.toSet(), msgEquals = null, sinks = listOf(SinkSpec.File("test")))
            ),
            minLevel = LogLevel.DEBUG,
            async = LoggingAsyncConfig(enabled = true, queueSize = 1, droppedWarnIntervalSec = 1L)
        )
        val sinks = mapOf("file:test" to collect)
        val factory = createTestRoutingLoggerFactory(config, sinks, queueCapacity = 1, droppedWarnIntervalSec = 1L)
        val logger = factory.get("test")

        repeat(100) { logger.debug("flood-$it", emptyFields()) }
        delay(2500) // 等待 1s 窗口触发 log.dropped

        val hasDropped = collect.lines.any { it.contains("\"msg\":\"log.dropped\"") }
        assertTrue(hasDropped, "队列满时应有 log.dropped 输出")
        (factory as RoutingLoggerFactory).close()
    }

    @Test
    fun warnError_notDroppedWhenQueueFull() = runBlocking {
        val collect = CollectingSink()
        val config = LoggingConfig(
            rules = listOf(
                RouteRule("all", LogLevel.entries.toSet(), msgEquals = null, sinks = listOf(SinkSpec.File("test")))
            ),
            minLevel = LogLevel.DEBUG,
            format = LogFormat.JSON,
            async = LoggingAsyncConfig(enabled = true, queueSize = 1)
        )
        val sinks = mapOf("file:test" to collect)
        val factory = createTestRoutingLoggerFactory(config, sinks, queueCapacity = 1)
        val logger = factory.get("test")

        repeat(50) { logger.error("err-$it", emptyFields()) }
        (factory as RoutingLoggerFactory).close()
        delay(500) // 等待 writer drain

        val errorLines = collect.lines.count { it.contains("\"level\":\"ERROR\"") }
        assertTrue(errorLines >= 49, "ERROR 不应丢，至少应有 49 条，实际 $errorLines 条")
    }
}

package neton.net

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import neton.core.service.WorkDeadline
import neton.io.bytes.Buffer
import neton.io.codec.LineCodec
import neton.io.core.IoStream
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

private class SlowStream : IoStream {
    val resume = CompletableDeferred<Unit>()
    val output = Buffer()
    override suspend fun read(dst: Buffer): Int = awaitCancellation()
    override suspend fun write(src: Buffer): Int {
        resume.await()
        val bytes = src.readAll()
        output.writeBytes(bytes)
        return bytes.size
    }
    override suspend fun flush() {}
    override fun close() {}
}

class WritePolicyTest {
    private val codec = Codec(LineCodec, LineCodec)

    @Test fun boundedByCountAndBytes() = runTest {
        for ((count, bytes) in listOf(2 to 100L, 10 to 8L)) {
            val events = mutableListOf<NetworkOutcome>()
            val endpoint = codec.reply(4, NetworkPolicy(count, bytes) { _, outcome, _ ->
                events.add(outcome)
                error("telemetry unavailable")
            }) { it }
            val stream = SlowStream()
            val a = endpoint.open(stream)
            val first = launch(start = CoroutineStart.UNDISPATCHED) { a.send("1") }
            val second = launch(start = CoroutineStart.UNDISPATCHED) { a.send("2") }
            assertEquals(0, a.availableWrites)
            assertFailsWith<WriteRejectedException> { a.send("3") }
            assertEquals(2, endpoint.open(SlowStream()).availableWrites)
            second.cancelAndJoin()
            assertEquals(1, a.availableWrites)
            stream.resume.complete(Unit)
            first.join()
            a.send("4")
            assertEquals("1\n4\n", stream.output.readAll().decodeToString())
            assertTrue(NetworkOutcome.REJECTED in events && NetworkOutcome.CANCELLED in events)
            assertEquals(2, a.availableWrites)
        }
    }

    @Test fun expiredWaiterDoesNotPoisonWriter() = runTest {
        val stream = SlowStream()
        val a = codec.reply { it }.open(stream)
        val first = launch(start = CoroutineStart.UNDISPATCHED) { a.send("1") }
        assertFailsWith<TimeoutCancellationException> { WorkDeadline.within(50.milliseconds) { a.send("2") } }
        stream.resume.complete(Unit)
        first.join()
        a.send("3")
        assertEquals("1\n3\n", stream.output.readAll().decodeToString())
    }

    @Test fun failedWriteCannotReplay() = runTest {
        val stream = SlowStream()
        val a = codec.reply { it }.open(stream)
        assertFailsWith<TimeoutCancellationException> { WorkDeadline.within(50.milliseconds) { a.send("1") } }
        assertEquals(0, a.availableWrites)
        assertFailsWith<IllegalStateException> { a.send("2") }
        assertFailsWith<TimeoutCancellationException> { WorkDeadline.within(50.milliseconds) { a.receive() } }
    }

    @Test fun partialWritePoisonsOnlyThisConnection() = runTest {
        var calls = 0
        val short = object : IoStream by SlowStream() {
            override suspend fun write(src: Buffer): Int { calls++; return 1 }
        }
        val a = codec.reply { it }.open(short)
        repeat(2) { assertFailsWith<IllegalStateException> { a.send("x") } }
        assertEquals(1, calls)
    }
}

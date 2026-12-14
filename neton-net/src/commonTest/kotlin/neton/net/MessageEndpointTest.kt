package neton.net

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import neton.core.messaging.MessageDispatcher
import neton.core.messaging.MessageOverloadedException
import neton.core.messaging.MessagePipeline
import neton.io.bytes.Buffer
import neton.io.codec.LineCodec
import neton.io.core.IoStream
import kotlin.test.*

private class MemoryStream(vararg bytes: String) : IoStream {
    private val chunks = bytes.iterator()
    val output = Buffer()
    var closed = false
    override suspend fun read(dst: Buffer): Int {
        if (!chunks.hasNext()) return -1
        val bytes = chunks.next().encodeToByteArray()
        dst.writeBytes(bytes)
        return bytes.size
    }
    override suspend fun write(src: Buffer): Int {
        val frame = src.readAll()
        output.writeBytes(frame)
        return frame.size
    }
    override suspend fun flush() {}
    override fun close() { closed = true }
}

private class CountingCodec : Codec<String, String> {
    private var count = 0
    override fun decode(buf: Buffer) = LineCodec.decode(buf)?.also { count++ }
    override fun encode(item: String, out: Buffer) = LineCodec.encode("$count:$item", out)
}

class MessageEndpointTest {
    private val lines = Codec(LineCodec, LineCodec)
    private val echo = MessageDispatcher<Unit, String, String> { _, line -> line }

    @Test fun simpleAndTypedDispatchShareOneProtocol() = runTest {
        val codec = Codec(LineCodec)
        val echoStream = MemoryStream("ok\n")
        codec.reply { it }.serve(echoStream)
        assertEquals("ok\n", echoStream.output.readAll().decodeToString())
        val named = codec.endpoint { name: String, line -> "$name:$line" }
        val stream = MemoryStream("1\n2\n")
        named.serve(stream, "A")
        assertEquals("A:1\nA:2\n", stream.output.readAll().decodeToString())
        val decision = codec.endpoint { _: Unit, line -> line.length }
        assertEquals(4, decision.dispatch(Unit, "exit"))
    }

    @Test fun factorySharesBothDirectionsButNotConnections() = runTest {
        val endpoint = MessageEndpoint(::CountingCodec, echo, 4)
        repeat(2) {
            val stream = MemoryStream("a", "\nb\nc\n")
            endpoint.serve(stream, Unit)
            assertEquals("1:a\n2:b\n3:c\n", stream.output.readAll().decodeToString())
            assertFalse(stream.closed)
        }
    }

    @Test fun truncatedAndOversizeInputCannotReachHandler() = runTest {
        var calls = 0
        val handler = MessageDispatcher<Unit, String, String> { _, line -> calls++; line }
        val endpoint = MessageEndpoint(lines, handler, 4)
        for (input in listOf("abc", "abcd", "abcd\n")) {
            assertFailsWith<IllegalArgumentException> { endpoint.serve(MemoryStream(input), Unit) }
        }
        assertEquals(0, calls)
        endpoint.serve(MemoryStream("abc\nabc\n"), Unit)
        assertEquals(2, calls)
    }

    @Test fun invalidDecoderCannotSpinOrDiscardBytes() = runTest {
        val stalls = Codec(neton.io.codec.Decoder { "no progress" }, LineCodec)
        val drops = Codec(neton.io.codec.Decoder<String> { it.skip(1); null }, LineCodec)
        assertFailsWith<IllegalArgumentException> { MessageEndpoint(stalls, echo).serve(MemoryStream("x"), Unit) }
        assertFailsWith<IllegalStateException> { MessageEndpoint(drops, echo).serve(MemoryStream("x"), Unit) }
    }

    @Test fun invalidOutputDoesNotWriteAndPoisonedWriterCannotRetry() = runTest {
        val stream = MemoryStream()
        val connection = MessageEndpoint(lines, echo, 3).open(stream)
        assertFailsWith<IllegalArgumentException> { connection.send("long") }
        assertFailsWith<IllegalStateException> { connection.send("ok") }
        assertEquals(0, stream.output.readableBytes)
    }

    @Test fun cancellationReleasesSharedAdmission() = runTest {
        val entered = CompletableDeferred<Unit>()
        val handler = MessageDispatcher<Unit, String, String> { _, line ->
            if (line == "wait") { entered.complete(Unit); awaitCancellation() }
            line
        }
        val pipeline = MessagePipeline(handler, Dispatchers.Default, maxInFlight = 1,
            execution = neton.core.messaging.MessageExecution.DIRECT)
        val endpoint = MessageEndpoint(lines, pipeline)
        val blocked = launch { endpoint.serve(MemoryStream("wait\n"), Unit) }
        entered.await()
        assertFailsWith<MessageOverloadedException> { endpoint.serve(MemoryStream("busy\n"), Unit) }
        blocked.cancelAndJoin()
        val next = MemoryStream("ok\n")
        endpoint.serve(next, Unit)
        assertEquals("ok\n", next.output.readAll().decodeToString())
    }
}

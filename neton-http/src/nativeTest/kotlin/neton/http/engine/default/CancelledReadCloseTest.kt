package neton.http.engine.default

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import neton.http.Body
import neton.http.EmptyBody
import neton.http.Response
import neton.http.h1.Http1ServerConfig
import neton.io.bytes.Buffer
import neton.io.core.IoStream
import neton.io.net.hasDetachedReceiveOnClose
import neton.io.net.connect
import neton.io.net.listen
import neton.io.net.runReactor
import kotlin.test.Test
import kotlin.test.assertEquals

class CancelledReadCloseTest {
    @Test
    fun repeatedTcpWatchCancellationClosesEveryConnection() = runReactor {
        val listener = listen("127.0.0.1", 0)
        val port = listener.localAddress.port
        val head = "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".encodeToByteArray()
        try {
            withTimeout(15000) {
                repeat(128) {
                    val client = async {
                        val peer = connect("127.0.0.1", port)
                        try {
                            val bytes = Buffer(512)
                            bytes.writeBytes(head)
                            peer.write(bytes)
                            while (peer.read(bytes) >= 0) check(bytes.readableBytes <= 512)
                            check(bytes.readAll().decodeToString().startsWith("HTTP/1.1 200 "))
                        } finally {
                            peer.close()
                        }
                    }
                    val accepted = listener.accept()
                    val stream = if (it % 2 == 0 && accepted.hasDetachedReceiveOnClose()) accepted
                        else CancelledReadCloseStream(accepted)
                    Http1ServerConfig().serveConnection(stream) {
                        yield()
                        Response.builder().body<Body>(EmptyBody)
                    }.serve()
                    client.await()
                }
            }
        } finally {
            listener.close()
        }
    }

    @Test
    fun disconnectWatchRetiresBeforeDescriptorReuse() = runBlocking {
        val parked = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val raw = object : IoStream {
            var first = true
            override suspend fun read(dst: Buffer): Int {
                if (first) {
                    first = false
                    val head = "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".encodeToByteArray()
                    dst.writeBytes(head)
                    return head.size
                }
                parked.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    // The kernel still owns the receive buffer until cancellation completes.
                    withContext(NonCancellable) { yield() }
                    events.add("read retired")
                }
            }
            override suspend fun write(src: Buffer): Int = src.readableBytes.also { src.skip(it) }
            override suspend fun flush() {}
            override fun close() { events.add("closed") }
        }
        withTimeout(3000) {
            Http1ServerConfig(headerReadTimeoutMillis = 0, keepAliveIdleTimeoutMillis = 0)
                .serveConnection(CancelledReadCloseStream(raw)) {
                    parked.await()
                    Response.builder().body<Body>(EmptyBody)
                }.serve()
        }
        assertEquals(listOf("read retired", "closed"), events)
    }

    @Test
    fun shutdownWakesLiveReaderWithoutWaitingForCancellation() = runBlocking {
        val eof = CompletableDeferred<Int>()
        val raw = object : IoStream {
            override suspend fun read(dst: Buffer): Int = eof.await()
            override suspend fun write(src: Buffer): Int = error("unexpected write")
            override suspend fun flush() {}
            override fun close() { check(eof.complete(-1)) }
        }
        val stream = CancelledReadCloseStream(raw)
        val reading = async(start = CoroutineStart.UNDISPATCHED) { stream.read(Buffer(16)) }
        stream.close()
        assertEquals(-1, withTimeout(3000) { reading.await() })
    }
}

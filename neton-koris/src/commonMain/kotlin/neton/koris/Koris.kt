package neton.koris

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import msgtrans.transport.ClientTransport
import msgtrans.transport.TcpClientTransport
import neton.openssl.TlsContext
import neton.tls.peerIdentityOf
import neton.tls.tlsConnect
import msgtrans.transport.Connection
import msgtrans.transport.Transport
import neton.core.config.ExternalConfigSource
import neton.http.client.IpAddress
import neton.http.client.ServiceAddressSource
import kotlin.io.encoding.Base64

internal fun String.encoded() = Base64.encode(encodeToByteArray())
private fun segment(value: String): String {
    require(value.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}")))
    return value
}

class KorisException(val code: Int) : Exception("koris error $code")

/** One local connection per block. A failed write is never replayed implicitly. */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
suspend fun <T> withKoris(
    namespace: String,
    port: Int = 2379,
    token: String? = null,
    block: suspend (KorisClient) -> T,
): T = session(namespace, port, token, TcpClientTransport("127.0.0.1", port), block)

/** TLS-only access. Verify the host against the certificate SAN and the caller's PEM roots. */
suspend fun <T> withKorisTls(
    namespace: String,
    host: String,
    port: Int,
    trustRootsPem: ByteArray,
    token: String? = null,
    block: suspend (KorisClient) -> T,
): T {
    require(host.isNotBlank() && trustRootsPem.isNotEmpty())
    val identity = peerIdentityOf(host)
    val tls = TlsContext(server = false, trustRootsPem = trustRootsPem)
    try {
        val transport = object : ClientTransport {
            override suspend fun open() = tlsConnect(neton.io.net.connect(host, port), tls, identity)
        }
        return session(namespace, port, token, transport, block)
    } finally {
        tls.close()
    }
}

@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private suspend fun <T> session(
    namespace: String,
    port: Int,
    token: String?,
    transport: ClientTransport,
    block: suspend (KorisClient) -> T,
): T = coroutineScope {
    val root = "/neton/${segment(namespace)}"
    require(port in 1..65535)
    val ready = CompletableDeferred<Link>()
    val stop = CompletableDeferred<Unit>()
    newSingleThreadContext("koris-io").use { dispatcher ->
        val worker = launch(dispatcher) {
            neton.io.net.runReactor {
                val link = Link(this, transport)
                ready.complete(link)
                try {
                    stop.await()
                } finally {
                    link.close()
                }
            }
        }
        worker.invokeOnCompletion { cause ->
            if (!ready.isCompleted) ready.completeExceptionally(cause ?: IllegalStateException("reactor stopped"))
        }
        try {
            block(KorisClient(ready.await(), root, token))
        } finally {
            stop.complete(Unit)
            withContext(NonCancellable) { worker.join() }
        }
    }
}

/** Connection creation belongs to the reactor. Only the next operation may reconnect. */
internal class Link(private val scope: CoroutineScope, private val transport: ClientTransport) {
    private val lock = Mutex()
    private var current: Connection? = null
    private var closed = false
    private var sequence = 0L
    private val feeds = mutableMapOf<Long, Pair<Connection, Channel<JsonObject>>>()

    suspend fun open(): Connection = lock.withLock {
        check(!closed)
        current ?: withContext(scope.coroutineContext.minusKey(Job)) {
            withTimeoutOrNull(5000) {
                val socket = Transport.connect(scope, transport)
                socket.onRequest { payload, kind ->
                    if (kind == 3 && payload.contentEquals("ping".encodeToByteArray())) "pong".encodeToByteArray()
                    else byteArrayOf()
                }
                socket.launch {
                    try {
                        socket.events().collect { message ->
                            if (message.bizType != 2) return@collect
                            val event = Json.parseToJsonElement(message.payload.decodeToString()).jsonObject
                            val id = event.getValue("id").jsonPrimitive.long
                            lock.withLock {
                                val (owner, events) = feeds[id] ?: return@withLock
                                if (owner === socket) {
                                    if (event["error"] != null) {
                                        events.close(KorisException(event.getValue("error").jsonObject.getValue("code").jsonPrimitive.int))
                                    } else if (events.trySend(event.getValue("result").jsonObject).isFailure) {
                                        events.close(KorisException(8))
                                    }
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable) {
                            lock.withLock {
                                if (socket === current) current = null
                                feeds.values.filter { it.first === socket }.forEach { it.second.close(KorisException(14)) }
                            }
                        }
                    }
                }
                current = socket
                socket
            } ?: throw KorisException(4)
        }
    }

    suspend fun request(bytes: ByteArray, socket: Connection): ByteArray {
        try {
            return socket.request(bytes, bizType = 1, timeoutMillis = 6000)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                lock.withLock { if (socket === current) current = null }
                socket.close()
            }
            throw failure
        }
    }

    suspend fun <T> feed(capacity: Int = Channel.CONFLATED, block: suspend (Connection, Long, Channel<JsonObject>) -> T): T {
        val socket = open()
        // Refresh hints conflate. History collectors must supply a bounded FIFO capacity.
        val events = Channel<JsonObject>(capacity)
        val id = lock.withLock {
            check(current === socket)
            (++sequence).also { feeds[it] = socket to events }
        }
        return try {
            block(socket, id, events)
        } finally {
            withContext(NonCancellable) { lock.withLock { feeds.remove(id) }; events.cancel() }
        }
    }

    suspend fun close() {
        val socket = lock.withLock {
            closed = true
            current.also { current = null }
        }
        socket?.close()
    }
}

/** Opaque, single-use resume capability. Never log or persist it. */
class KorisSession internal constructor(val leaseId: Long, internal val proof: String, internal val portableGrace: Int? = null)

class KorisClient internal constructor(
    internal val connection: Link,
    private val root: String,
    private val token: String?,
) {
    internal suspend fun call(op: String, body: JsonObject, socket: Connection? = null): JsonObject {
        val bytes = buildJsonObject {
            put("op", op)
            put("body", body)
            token?.let { put("token", it) }
        }.toString().encodeToByteArray()
        require(bytes.size <= 1048576)
        val reply = connection.request(bytes, socket ?: connection.open())
        val envelope = Json.parseToJsonElement(reply.decodeToString(throwOnInvalidSequence = true)).jsonObject
        envelope["error"]?.let { throw KorisException(it.jsonObject.getValue("code").jsonPrimitive.int) }
        return envelope.getValue("result").jsonObject
    }

    private suspend fun values(key: String, prefix: Boolean = false): List<String> {
        val response = call("kv.range", buildJsonObject {
            put("key", key.encoded())
            if (prefix) {
                require(key.endsWith('/'))
                put("range_end", (key.dropLast(1) + "0").encoded())
            }
        })
        check(response["more"]?.jsonPrimitive?.boolean != true)
        return response["kvs"]?.jsonArray.orEmpty().map {
            Base64.decode(it.jsonObject.getValue("value").jsonPrimitive.content).decodeToString(throwOnInvalidSequence = true)
        }
    }

    fun addresses(service: String): ServiceAddressSource {
        val prefix = "$root/services/${segment(service)}/"
        return ServiceAddressSource { values(prefix, true).map { requireNotNull(IpAddress.parse(it)) }.distinct() }
    }

    /** The caller renews before TTL and revokes on shutdown. An abandoned lease expires. */
    suspend fun register(service: String, instance: String, ip: String, ttlSeconds: Int): Long {
        require(IpAddress.parse(ip) != null && ttlSeconds > 0)
        val key = "$root/services/${segment(service)}/${segment(instance)}"
        val lease = call("lease.grant", buildJsonObject { put("TTL", ttlSeconds.toString()) })
            .getValue("ID").jsonPrimitive.long
        call("kv.put", buildJsonObject {
            put("key", key.encoded())
            put("value", ip.encoded())
            put("lease", lease.toString())
        })
        return lease
    }

    /** Keep this instance registered for the lifetime of block. Renewal loss cancels the work. */
    suspend fun <T> withRegistration(
        service: String,
        instance: String,
        ip: String,
        ttlSeconds: Int = 15,
        block: suspend () -> T,
    ): T = coroutineScope {
        require(ttlSeconds >= 2)
        val lease = register(service, instance, ip, ttlSeconds)
        val keeper = launch {
            var ttl = ttlSeconds.toLong()
            while (isActive) {
                delay(ttl * 1000L / 3)
                ttl = renew(lease)
                check(ttl > 0) { "koris lease expired" }
            }
        }
        var failure: Throwable? = null
        try {
            block()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            withContext(NonCancellable) {
                keeper.cancelAndJoin()
                try {
                    revoke(lease)
                } catch (error: Exception) {
                    failure?.addSuppressed(error) ?: throw error
                }
            }
        }
    }

    suspend fun renew(lease: Long): Long = call("lease.keepalive", buildJsonObject { put("ID", lease.toString()) })["TTL"]?.jsonPrimitive?.long ?: 0L

    suspend fun revoke(lease: Long) {
        call("lease.revoke", buildJsonObject { put("ID", lease.toString()) })
    }

    fun config(service: String): ExternalConfigSource {
        val prefix = "$root/config/${segment(service)}"
        return object : ExternalConfigSource {
            override suspend fun currentRelease(): String = segment(values("$prefix/current").single())
            override suspend fun readRelease(release: String): Map<String, String> =
                Json.decodeFromString(values("$prefix/releases/${segment(release)}").single())
        }
    }

    /** Open one session lease on this connection. A disconnect leaves a short claim window. */
    suspend fun registerSession(service: String, instance: String, ip: String, graceSeconds: Int = 15): KorisSession {
        return bind(service, instance, ip, graceSeconds, false)
    }

    /** Opt in to Raft-backed transfer. Requires access to /koris/v1/sessions/{namespace}/. */
    suspend fun registerPortableSession(service: String, instance: String, ip: String, graceSeconds: Int = 15): KorisSession =
        bind(service, instance, ip, graceSeconds, true)

    private suspend fun bind(service: String, instance: String, ip: String, graceSeconds: Int, portable: Boolean): KorisSession {
        require(graceSeconds in 3..120 && IpAddress.parse(ip) != null)
        val key = "$root/services/${segment(service)}/${segment(instance)}"
        val socket = connection.open()
        val lease = sessionLease(call(if (portable) "session.portable.grant" else "session.grant", buildJsonObject {
            put("grace_seconds", graceSeconds)
            if (portable) put("namespace", root.substringAfterLast('/'))
        }, socket), portable)
        try {
            call("kv.put", buildJsonObject {
                put("key", key.encoded())
                put("value", ip.encoded())
                put("lease", lease.leaseId.toString())
            }, socket)
        } catch (failure: Throwable) {
            withContext(NonCancellable) { socket.close() }
            throw failure
        }
        return lease
    }

    private fun sessionLease(result: JsonObject, portable: Boolean) =
        KorisSession(result.getValue("ID").jsonPrimitive.long, result.getValue("resume").jsonPrimitive.content,
            if (portable) result.getValue("TTL").jsonPrimitive.int else null)

    /** Claim locally or transfer a portable lease to another node. Discard the old handle on success. */
    suspend fun resumeSession(previous: KorisSession): KorisSession =
        sessionLease(call(if (previous.portableGrace != null) "session.portable.resume" else "session.resume", buildJsonObject {
            previous.portableGrace?.let {
                put("namespace", root.substringAfterLast('/'))
                put("grace_seconds", it)
            }
            put("ID", previous.leaseId.toString())
            put("resume", previous.proof)
        }), previous.portableGrace != null)

    /** A fresh snapshot is required initially, on changes and after any history gap. */
    fun changes(service: String): Flow<Unit> = flow {
        val key = "$root/config/${segment(service)}/current".encoded()
        while (currentCoroutineContext().isActive) {
            val snapshot = call("kv.range", buildJsonObject { put("key", key) })
            val revision = snapshot.getValue("header").jsonObject.getValue("revision").jsonPrimitive.long
            connection.feed { socket, id, events ->
                try {
                    call("watch.subscribe", buildJsonObject {
                        put("id", id)
                        put("key", key)
                        put("start_revision", revision + 1)
                        put("coalesce_ms", 25)
                    }, socket)
                    emit(Unit)
                    for (event in events) {
                        if (event["canceled"]?.jsonPrimitive?.boolean == true) break
                        emit(Unit)
                    }
                } finally {
                    withContext(NonCancellable) {
                        try {
                            call("watch.cancel", buildJsonObject { put("id", id) }, socket)
                        } catch (_: Exception) {
                            // Disconnect also discards all server-side watches.
                        }
                    }
                }
            }
        }
    }

    /** Compare current and create a previously unused release in one transaction. */
    suspend fun publish(service: String, expected: String?, release: String, files: Map<String, String>): Boolean {
        require(files.isNotEmpty())
        val prefix = "$root/config/${segment(service)}"
        val doc = "$prefix/releases/${segment(release)}"
        val pointer = "$prefix/current"
        fun compare(key: String, value: String?) = buildJsonObject {
            put("key", key.encoded())
            put("result", "EQUAL")
            if (value == null) {
                put("target", "VERSION")
                put("version", "0")
            } else {
                put("target", "VALUE")
                put("value", segment(value).encoded())
            }
        }
        fun write(key: String, value: String) = buildJsonObject {
            putJsonObject("request_put") {
                put("key", key.encoded())
                put("value", value.encoded())
            }
        }
        val result = call("kv.txn", buildJsonObject {
            put("compare", JsonArray(listOf(compare(doc, null), compare(pointer, expected))))
            put("success", JsonArray(listOf(write(doc, Json.encodeToString(files)), write(pointer, release))))
        })
        return result["succeeded"]?.jsonPrimitive?.boolean ?: false
    }
}


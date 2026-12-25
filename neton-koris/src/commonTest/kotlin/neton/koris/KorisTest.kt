package neton.koris

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import neton.core.config.getEnv

class KorisTest {
    @Test fun invalidNamespace() = runBlocking<Unit> {
        assertFailsWith<IllegalArgumentException> { withKoris("../prod") {} }
    }

    @Test fun interop() = runBlocking<Unit> {
        if (getEnv("NETON_KORIS_DISPOSABLE") != "1") return@runBlocking
        val port = getEnv("NETON_KORIS_PORT")?.toInt() ?: return@runBlocking
        getEnv("NETON_KORIS_MODE")?.let { mode ->
            withTimeout(25000) { exercise(mode, port) }
            return@runBlocking
        }
        withTimeout(45000) {
            withKoris("test", port) { writer ->
                withKoris("test", port) read@{ reader ->
                    val source = reader.config("orders")
                    val files = mapOf("orders.conf" to "limit = 5")
                    if (getEnv("NETON_KORIS_RESTART") != null) {
                        assertEquals("v3", source.currentRelease())
                        assertEquals(files, source.readRelease("v1"))
                        verifyAuth(writer, port)
                        println("KORIS_RESTART_OK")
                        return@read
                    }
                    assertEquals(12, assertFailsWith<KorisException> {
                        reader.call("bad", buildJsonObject {})
                    }.code)
                    assertTrue(writer.publish("orders", null, "v1", files))
                    assertEquals("v1", source.currentRelease())
                    assertEquals(files, source.readRelease("v1"))
                    assertFalse(writer.publish("orders", null, "v2", files))
                    assertFalse(writer.publish("orders", "v1", "v1", files))
                    val key = "/neton/test/config/orders/current".encoded()
                    val snap = reader.call("kv.range", buildJsonObject { put("key", key) })
                    val rev = snap.getValue("header").jsonObject.getValue("revision").jsonPrimitive.long
                    assertTrue(writer.publish("orders", "v1", "v2", mapOf("orders.conf" to "limit = 9")))
                    assertEquals("v2", source.currentRelease())
                    fun watchBody(start: Long) = buildJsonObject {
                        putJsonObject("create_request") {
                            put("key", key)
                            put("start_revision", start.toString())
                        }
                    }
                    val batch = reader.call("watch", watchBody(rev + 1))
                    assertEquals(1, batch.getValue("events").jsonArray.size)
                    writer.call("kv.compaction", buildJsonObject { put("revision", (rev + 1).toString()) })
                    val compacted = reader.call("watch", watchBody(rev))
                    assertTrue(compacted.getValue("canceled").jsonPrimitive.boolean)
                    runtime(writer, reader, reader)
                    val addresses = reader.addresses("orders")
                    withKoris("other", port) { other ->
                        assertFails { other.config("orders").currentRelease() }
                    }
                    assertTrue(addresses.resolve().isEmpty())
                    coroutineScope {
                        val started = CompletableDeferred<Unit>()
                        val active = launch {
                            writer.withRegistration("orders", "scoped", "127.0.0.3", 3) {
                                started.complete(Unit)
                                awaitCancellation()
                            }
                        }
                        started.await()
                        delay(4000)
                        assertEquals(1, addresses.resolve().size)
                        active.cancelAndJoin()
                        assertTrue(addresses.resolve().isEmpty())
                    }
                    val lease = writer.register("orders", "one", "127.0.0.1", 3)
                    assertEquals(1, addresses.resolve().size)
                    assertTrue(writer.renew(lease) > 0)
                    writer.revoke(lease)
                    assertTrue(addresses.resolve().isEmpty())
                    writer.register("orders", "two", "127.0.0.2", 2)
                    assertEquals(1, addresses.resolve().size)
                    withTimeout(12000) { while (addresses.resolve().isNotEmpty()) delay(150) }
                    verifySessions(reader, port)
                    println("KORIS_LIVE_OK")
                }
            }
        }
    }
}


@kotlinx.serialization.Serializable
private data class Limits(val limit: Int)

private fun runtime(writer: KorisClient, reader: KorisClient, watch: KorisClient) {
    val done = CompletableDeferred<Unit>()
    neton.core.Neton.run {
        externalConfig(
            neton.core.config.ConfigSourcePolicy(reader.config("orders"), changes = watch.changes("orders")),
            setOf("orders.conf"), pollMillis = 60000, retryMillis = 75,
        ) {}
        configs(neton.core.config.ConfigSpec(Limits::class, "orders", Limits.serializer())) {
            require(it.get<Limits>().limit > 0)
        }
        modules(object : neton.core.module.ModuleInitializer {
            override val moduleId = "koris"
            override fun initialize(ctx: neton.core.component.NetonContext) {
                ctx.get<neton.core.service.ServiceRegistry>().register("worker", explicitReady = true) { ready ->
                    object : neton.core.service.NetonService {
                        override suspend fun run() {
                            ready.ready()
                            done.await()
                        }
                    }
                }
            }
        })
        onReady {
            try {
                val ref = get<neton.core.config.ConfigRegistry>().ref(Limits::class)
                assertEquals(9, ref.current().limit)
                assertTrue(writer.publish("orders", "v2", "bad", mapOf("orders.conf" to "limit = -1")))
                val config = get<neton.core.config.ExternalConfig>()
                withTimeout(4000) {
                    while (config.status().observed != "bad") delay(25)
                }
                assertEquals(9, ref.current().limit)
                assertTrue(writer.publish("orders", "bad", "v3", mapOf("orders.conf" to "limit = 12")))
                withTimeout(4000) {
                    while (ref.current().limit != 12) delay(25)
                }
            } finally {
                done.complete(Unit)
            }
        }
    }
}

private suspend fun verifyAuth(admin: KorisClient, port: Int) {
    val credentials = buildJsonObject {
        put("name", "root")
        put("password", requireNotNull(getEnv("NETON_KORIS_TEST_PASSWORD")))
    }
    admin.call("auth.role.add", buildJsonObject { put("name", "root") })
    admin.call("auth.user.add", credentials)
    admin.call("auth.user.grant", buildJsonObject { put("role", "root"); put("user", "root") })
    admin.call("auth.enable", buildJsonObject {})
    val denied = assertFailsWith<KorisException> { admin.config("orders").currentRelease() }
    assertEquals(3, denied.code) // The existing handler maps missing identity to USER_EMPTY.
    withKoris("test", port, "invalid-fixture-token") { client ->
        assertEquals(16, assertFailsWith<KorisException> { client.config("orders").currentRelease() }.code)
    }
    val token = admin.call("auth.authenticate", credentials).getValue("token").jsonPrimitive.content
    withKoris("test", port, token) { client ->
        assertEquals("v3", client.config("orders").currentRelease())
    }
}

private suspend fun exercise(mode: String, port: Int) {
    if (mode == "tls") {
        val host = requireNotNull(getEnv("NETON_KORIS_HOST"))
        val roots = requireNotNull(getEnv("NETON_KORIS_CA")).encodeToByteArray()
        val wrong = requireNotNull(getEnv("NETON_KORIS_WRONG_CA")).encodeToByteArray()
        suspend fun login(ca: ByteArray) = withKorisTls("test", host, port, ca) { client ->
            client.call("auth.authenticate", buildJsonObject {
                put("name", "root")
                put("password", requireNotNull(getEnv("NETON_KORIS_TEST_PASSWORD")))
            }).getValue("token").jsonPrimitive.content
        }
        val failure = assertFails { login(wrong) }
        assertFalse(failure is KorisException || failure is CancellationException)
        val token = login(roots)
        withKorisTls("test", host, port, roots, token) { client ->
            if (host != "127.0.0.1" && host != "::1") {
                val denied = assertFailsWith<KorisException> {
                    client.call("auth.disable", buildJsonObject {})
                }
                assertEquals(7, denied.code)
            }
            val source = client.config("orders")
            assertEquals("v3", source.currentRelease())
            assertTrue(client.publish("orders", "v3", "v4", mapOf("orders.conf" to "limit = 18")))
            assertEquals("v4", source.currentRelease())
        }
        println("KORIS_TLS_OK")
        return
    }
    withKoris("cluster", port) { client ->
        val status = client.call("maintenance.status", buildJsonObject {})
        val id = status.getValue("header").jsonObject.getValue("member_id").jsonPrimitive.content
        val leader = status["leader"]?.jsonPrimitive?.content ?: "0"
        println("KORIS_NODE $id $leader")
        when (mode) {
            "status" -> return@withKoris
            "hold" -> {
                client.registerSession("failover", "old", "127.0.0.7", 6)
                assertEquals(1, client.addresses("failover").resolve().size)
                println("KORIS_BOUND")
                delay(30000)
            }
            "create", "update" -> {
                if (mode == "update") {
                    client.registerSession("failover", "new", "127.0.0.8", 6)
                    delay(8500)
                    withTimeout(12000) {
                        while (client.addresses("failover").resolve().size != 1) delay(200)
                    }
                    val remaining = client.call("kv.range", buildJsonObject {
                        put("key", "/neton/cluster/services/failover/new".encoded())
                    })
                    assertEquals(1, remaining.getValue("kvs").jsonArray.size)
                }
                assertEquals(id, leader)
                val next = if (mode == "create") "a" else "b"
                assertTrue(client.publish("catalog", if (mode == "create") null else "a",
                    next, mapOf("catalog.conf" to "value = \"$next\"")))
            }
            "read" -> {
                val result = client.call("kv.range", buildJsonObject {
                    put("key", "/neton/cluster/config/catalog/current".encoded())
                    put("serializable", true)
                })
                assertEquals("b".encoded(), result.getValue("kvs").jsonArray.single()
                    .jsonObject.getValue("value").jsonPrimitive.content)
            }
            else -> error("unknown fixture mode")
        }
        println("KORIS_CLUSTER_OK")
    }
}

private suspend fun verifySessions(observer: KorisClient, port: Int) {
    val addresses = observer.addresses("session")
    val first = withKoris("test", port) { client ->
        val session = client.registerSession("session", "a", "127.0.0.7", 4)
        assertEquals(6, assertFailsWith<KorisException> {
            client.registerSession("session", "b", "127.0.0.8", 4)
        }.code)
        assertEquals(9, assertFailsWith<KorisException> { observer.resumeSession(session) }.code)
        val key = "/neton/test/config/session/current".encoded()
        val header = client.call("kv.range", buildJsonObject { put("key", key) }).getValue("header").jsonObject
        val start = header.getValue("revision").jsonPrimitive.long + 1
        client.connection.feed { _, id, events ->
            fun request(window: Int) = buildJsonObject {
                put("id", id)
                put("key", key)
                put("start_revision", start)
                put("coalesce_ms", window)
            }
            client.call("watch.subscribe", request(500))
            assertEquals(6, assertFailsWith<KorisException> { client.call("watch.subscribe", request(0)) }.code)
            delay(5200)
            assertEquals(1, addresses.resolve().size)
            repeat(3) { i ->
                assertTrue(client.publish("session", if (i == 0) null else "r$i", "r${i+1}", mapOf("a" to "b")))
            }
            val hint = withTimeout(3000) { events.receive() }
            assertTrue(hint.getValue("refresh").jsonPrimitive.boolean)
            assertEquals(3, hint.getValue("batches").jsonPrimitive.int)
            assertEquals("r3", client.config("session").currentRelease())
            client.call("watch.cancel", buildJsonObject { put("id", id) })
        }
        client.connection.feed(capacity = 8) { socket, id, events ->
            client.call("watch.subscribe", buildJsonObject {
                put("id", id)
                put("key", key)
                put("start_revision", start)
            }, socket)
            val releases = withTimeout(4000) {
                buildList {
                    while (size < 3) {
                        val batch = events.receive().getValue("events").jsonArray
                        for (item in batch) add(item.jsonObject.getValue("kv").jsonObject.getValue("value").jsonPrimitive.content)
                    }
                }
            }
            assertEquals(listOf("r1", "r2", "r3").map { it.encoded() }, releases)
            client.call("watch.cancel", buildJsonObject { put("id", id) }, socket)
        }
        client.connection.feed(capacity = 1) { socket, id, events ->
            client.call("watch.subscribe", buildJsonObject {
                put("id", id)
                put("key", key)
                put("start_revision", start)
            }, socket)
            repeat(3) { i ->
                assertTrue(client.publish("session", "r${i + 3}", "r${i + 4}", mapOf("a" to "b")))
                delay(100)
            }
            val files = mapOf("large.conf" to "x".repeat(192 * 1024))
            assertTrue(client.publish("large", null, "v1", files))
            delay(4600)
            assertEquals(1, addresses.resolve().size)
            events.receive()
            assertEquals(8, assertFailsWith<KorisException> { withTimeout(3000) { events.receive() } }.code)
            client.call("watch.cancel", buildJsonObject { put("id", id) }, socket)
        }
        session
    }
    delay(300)
    assertEquals(1, addresses.resolve().size)
    val second = withKoris("test", port) { client ->
        val resumed = client.resumeSession(first)
        assertEquals(first.leaseId, resumed.leaseId)
        assertNotEquals(first.proof, resumed.proof)
        resumed
    }
    delay(300)
    assertEquals(9, assertFailsWith<KorisException> { observer.resumeSession(first) }.code)
    withTimeout(10000) { while (addresses.resolve().isNotEmpty()) delay(100) }
    assertEquals(9, assertFailsWith<KorisException> { observer.resumeSession(second) }.code)
    repeat(2) {
        val active = observer.registerSession("session", "a", "127.0.0.7", 4)
        observer.revoke(active.leaseId)
        assertTrue(addresses.resolve().isEmpty())
    }
    println("KORIS_SESSION_PUSH_OK")
}

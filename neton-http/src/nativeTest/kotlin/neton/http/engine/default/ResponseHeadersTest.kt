package neton.http.engine.default

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ResponseHeadersTest {
    private fun response(cors: Map<String, List<String>> = emptyMap()) =
        NetonStreamLiveResponse(cors, 1) { }

    @Test
    fun commonTypesPreserveBytesAndIsolateSensitivity() {
        for (value in listOf("text/plain; charset=utf-8", "application/json; charset=utf-8",
            "text/html; charset=utf-8", "application/custom")) {
            val live = response()
            live.headers["Content-Type"] = value
            val snapshot = live.headers.toMap()
            assertEquals(mapOf("Content-Type" to listOf(value)), snapshot)
            val engine = EngineResponse(200, snapshot, byteArrayOf())
            val first = engine.toStreamResponse(null).headers["content-type"]!!
            assertEquals(value, first.toStr())
            first.isSensitive = true
            val second = engine.toStreamResponse(null).headers["content-type"]!!
            assertEquals(false, second.isSensitive)
            live.headers.add("Set-Cookie", "session=1")
            assertEquals(1, snapshot.size)
            assertEquals(2, live.headers.toMap().size)
        }
    }

    @Test
    fun serialConnectionReusesOnlyStorageAndDropsEncoderHeaders() {
        val storage = neton.http.header.HeaderMap.new()
        fun send(type: String) = EngineResponse(200, mapOfType(type), byteArrayOf()).toStreamResponse(null, storage)
        val first = send("text/plain; charset=utf-8")
        assertSame(storage, first.headers)
        first.headers["content-type"]!!.isSensitive = true
        first.headers.insert("connection", neton.http.header.HeaderValue.fromStatic("close"))
        val next = send("application/json; charset=utf-8")
        assertSame(storage, next.headers)
        assertEquals(1, next.headers.len())
        assertEquals("application/json; charset=utf-8", next.headers["content-type"]!!.toStr())
        assertEquals(false, next.headers["content-type"]!!.isSensitive)
        val other = send("application/custom")
        assertEquals(false, storage === other.headers)
    }

    private fun mapOfType(type: String) = response().also { it.headers["Content-Type"] = type }.headers.toMap()

    @Test
    fun snapshotsSurviveReplacementPromotionAndClear() {
        val headers = response().headers
        assertEquals(emptyMap(), headers.toMap())
        headers.set("Content-Type", "text/plain")
        val first = headers.toMap()
        assertSame(first, headers.toMap())
        assertEquals("text/plain", headers["CONTENT-TYPE"])
        headers.set("content-type", "application/json")
        val second = headers.toMap()
        headers.add("Set-Cookie", "a=1")
        headers.add("set-cookie", "b=2")
        val third = headers.toMap()
        headers.clear()
        assertEquals(mapOf("Content-Type" to listOf("text/plain")), first)
        assertEquals(mapOf("content-type" to listOf("application/json")), second)
        assertEquals(listOf("a=1", "b=2"), third["Set-Cookie"])
        assertEquals(emptyMap(), headers.toMap())
        headers.set("X-New", "value")
        assertEquals(setOf("X-New"), headers.names())
    }

    @Test
    fun repeatedSingleHeaderKeepsSeparateValuesAndOriginalName() {
        val headers = response().headers
        headers.add("Set-Cookie", "a=1")
        val before = headers.toMap()
        headers.add("set-cookie", "b=2")
        assertEquals(listOf("a=1", "b=2"), headers.getAll("SET-COOKIE"))
        assertEquals(setOf("Set-Cookie"), headers.names())
        assertEquals(mapOf("Set-Cookie" to listOf("a=1")), before)
        headers.remove("SET-cookie")
        assertEquals(emptyMap(), headers.toMap())
    }

    @Test
    fun outgoingHeadDropsContentLengthWithoutChangingPublicSnapshot() {
        val live = response()
        live.headers.set("content-length", "999")
        val original = live.headers.toMap()
        assertEquals(emptyMap(), live.completeResponse().headers)
        live.headers.set("Content-Type", "text/plain")
        assertEquals(mapOf("Content-Type" to listOf("text/plain")), live.completeResponse().headers)
        assertEquals(mapOf("content-length" to listOf("999")), original)
        live.headers.remove("CONTENT-LENGTH")
        assertSame(live.headers.toMap(), live.completeResponse().headers)
    }

    @Test
    fun corsAndCookieValuesSurviveHeadConversion() {
        val live = response(mapOf("Access-Control-Allow-Origin" to listOf("https://example.test")))
        live.headers.set("Content-Type", "text/plain")
        live.headers.add("Set-Cookie", "a=1")
        live.headers.add("set-cookie", "b=2")
        live.headers.set("Content-Length", "999")
        val converted = live.completeResponse().toStreamResponse(null)
        val actual = linkedMapOf<String, MutableList<String>>()
        converted.headers.forEach { name, value ->
            actual.getOrPut(name.asStr()) { mutableListOf() }.add(value.tryToStr()!!)
        }
        assertEquals(
            mapOf(
                "content-type" to listOf("text/plain"),
                "set-cookie" to listOf("a=1", "b=2"),
                "access-control-allow-origin" to listOf("https://example.test"),
            ),
            actual,
        )
    }

    @Test
    fun mutationsMatchTheOriginalMapModel() {
        val random = Random(217)
        val headers = response().headers
        val model = linkedMapOf<String, MutableList<String>>()
        val names = listOf("Content-Type", "content-type", "Set-Cookie", "SET-COOKIE", "X-Test", "content-length")
        val snapshots = mutableListOf<Pair<Map<String, List<String>>, Map<String, List<String>>>>()
        repeat(1000) { step ->
            val name = names[random.nextInt(names.size)]
            val existing = model.keys.firstOrNull { it.equals(name, ignoreCase = true) }
            when (random.nextInt(5)) {
                0, 1 -> {
                    headers.set(name, "$step")
                    existing?.let(model::remove)
                    model[name] = mutableListOf("$step")
                }
                2 -> {
                    headers.add(name, "$step")
                    model.getOrPut(existing ?: name) { mutableListOf() }.add("$step")
                }
                3 -> {
                    headers.remove(name)
                    existing?.let(model::remove)
                }
                else -> {
                    headers.clear()
                    model.clear()
                }
            }
            assertEquals(model, headers.toMap(), "step $step")
            assertEquals(model.keys.toList(), headers.names().toList(), "header order at $step")
            for (key in names) {
                val expected = model.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
                assertEquals(expected?.firstOrNull(), headers[key])
                assertEquals(expected ?: emptyList(), headers.getAll(key))
                assertEquals(expected != null, headers.contains(key))
            }
            if (step % 25 == 0) snapshots += headers.toMap() to model.mapValues { it.value.toList() }
        }
        snapshots.forEach { (actual, expected) -> assertEquals(expected, actual) }
    }
}

package neton.http.adapter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.random.Random

class DecimalTextTest {
    @Test fun defaultQueryRetainsFullRangeAndFallbackSemantics() {
        for (raw in listOf("a=-2147483648", "a=2147483647", "a=2147483648", "a=-2147483649",
            "a=0&a=99", "a=&a=2", "a=%37", "a=+17", "b=2", "")) {
            val request = SyncQuery(raw)
            for (fallback in listOf(Int.MIN_VALUE, 0, 17, Int.MAX_VALUE)) {
                assertEquals(request.queryIntOrNull("a") ?: fallback, request.queryIntOrDefault("a", fallback), raw)
            }
        }
    }

    @Test fun shortQueryMatchesStringIncludingDuplicateAndEmptyFields() {
        val random = Random(88)
        val alphabet = "ab&=123-9x0~"
        fun check(raw: String) {
            val bytes = ("xx" + raw).encodeToByteArray()
            val short = neton.http.uri.ShortQuery.read(bytes, 2, bytes.size)
            bytes.fill(0)
            assertEquals(raw.length <= 9 && raw.all { it.code < 128 && it != '%' && it != '+' }, short.present)
            if (!short.present) return
            assertEquals(raw, short.text())
            val query = SyncQuery("", short = short)
            for (key in listOf("", "a", "b", "ab", "9", "=", "&", "a=b", "a&b", "你", "abcdefghi")) {
                val expected = BufferedHttpDispatcher.queryInt(raw, key)
                assertEquals(expected, query.queryIntOrNull(key), raw)
                assertEquals(expected ?: Int.MIN_VALUE, query.queryIntOrDefault(key, Int.MIN_VALUE), raw)
                assertEquals(expected ?: 42, query.queryIntOrDefault(key, 42), raw)
            }
        }
        listOf("=99999999", "a=&a=8", "a=-&a=2", "&&=8", "a=1&a=2", "a&a=1", "=4", "a=-7", "a=13&b=42", "a=%37", "a=+7", "a=你", "a=12345678").forEach(::check)
        repeat(5000) { check(CharArray(random.nextInt(11)) { alphabet.random(random) }.concatToString()) }
    }

    @Test fun keyedReadsMatchFullQueryParsingAcrossFieldBoundaries() {
        val queries = listOf("&&k&other=1&k=2=3&&", "=1&=2&&", "k=%26%3D&%6B=4&k",
            "a+b=1&a%20b=2&k=&k=3", "k=你好&k=%FF", "flag&".repeat(4096) + "k=42")
        for (raw in queries) {
            val all = BufferedHttpDispatcher.parseParameters(raw)
            for (key in listOf("k", "other", "", "a b", "flag", "missing")) {
                assertEquals(all[key]?.firstOrNull(), BufferedHttpDispatcher.queryParamFirst(raw, key))
                assertEquals(all[key], BufferedHttpDispatcher.queryParamAll(raw, key))
                assertEquals(all[key]?.firstOrNull()?.toIntOrNull(), BufferedHttpDispatcher.queryInt(raw, key))
            }
        }
    }

    @Test fun generatedTraceIdsRetainTheirFormatAndOwnTheirStorage() {
        val values = listOf(0L, 9L, 10L, 1234567890123L, Long.MAX_VALUE, Long.MIN_VALUE, -1L)
        val ids = values.flatMap { time -> values.map { seq -> formatRequestTraceId(time, seq) } }
        assertEquals(values.flatMap { time -> values.map { seq -> "req-$time-$seq" } }, ids)
    }

    @Test fun firstValueMatchesDecodedQuery() {
        for (q in listOf("", "k", "k=&k=3", "k=+7", "%6b=%2B9", "k=1%32", "k=-2147483648",
            "kk=2&k=2147483648", "k=-2147483649", "k=１２", "k=3x", "k=-", "k=003&k=5", "k=%FF")) {
            assertEquals(BufferedHttpDispatcher.queryParamFirst(q, "k")?.toIntOrNull(),
                BufferedHttpDispatcher.queryInt(q, "k"), q)
        }
    }

    @Test fun textUsesStandardTrimAndOverflowRules() {
        for (s in listOf(" +42\n", " -1", "１２", "-", "", "0", "-2147483649", "99999999999999999999999", "1 2"))
            assertEquals(s.trim().toIntOrNull(), decimalBody(s.encodeToByteArray()))
    }

    @Test fun serialDecimalReuse() {
        var previous: ByteArray? = null
        val random = Random(70)
        fun verify(value: Int) {
            val text = value.toString()
            val next = decimalBytes(value, previous)
            assertEquals(text, next.decodeToString())
            assertEquals(previous?.size == next.size, previous === next)
            previous = next
        }
        listOf(Int.MIN_VALUE, Int.MAX_VALUE, 1, 2, -1, 10, -10, 0).forEach(::verify)
        repeat(10000) { verify(random.nextInt()) }
        val route = SyncRoute.decimal { _, _ -> -123 }
        val q = SyncQuery("")
        val first = route.render(q, byteArrayOf())
        first[0] = 0
        assertEquals("-123", route.render(q, byteArrayOf()).decodeToString())
    }

    @Test fun roundTripSignedDecimal() {
        fun checkValue(v: Int) {
            val bytes = decimalBytes(v)
            assertEquals(v.toString(), bytes.decodeToString())
            assertEquals(v, decimalBody(bytes))
        }
        listOf(Int.MIN_VALUE, Int.MAX_VALUE, -10, -1, 0, 1, 9, 10, 100).forEach(::checkValue)
        val random = Random(31)
        repeat(10000) { checkValue(random.nextInt()) }
    }
}

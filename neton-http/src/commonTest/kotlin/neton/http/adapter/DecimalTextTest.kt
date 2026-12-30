package neton.http.adapter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.random.Random

class DecimalTextTest {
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

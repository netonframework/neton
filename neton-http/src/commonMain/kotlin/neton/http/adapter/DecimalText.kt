package neton.http.adapter

import neton.core.http.HttpResponse

// Defer escaped queries, Unicode digits, whitespace and uncommon signs to the
// original decoder. The accumulator cannot overflow Long before the Int check.
internal inline fun parseDecimal(start: Int, end: Int, char: (Int) -> Int, fallback: () -> Int?): Int? {
    if (start == end) return null
    val negative = char(start) == '-'.code
    var i = if (negative) start + 1 else start
    if (i == end) return null
    val limit = if (negative) 2147483648L else 2147483647L
    var n = 0L
    while (i < end) {
        val digit = char(i++) - '0'.code
        if (digit !in 0..9) return fallback()
        n = n * 10 + digit
        if (n > limit) return null
    }
    return (if (negative) -n else n).toInt()
}

internal fun decimalBody(bytes: ByteArray): Int? =
    parseDecimal(0, bytes.size, { bytes[it].toInt() }) { bytes.decodeToString().trim().toIntOrNull() }

/** Send a decimal integer with the same media type and bytes as text(value.toString()). */
public suspend fun HttpResponse.writeIntText(value: Int) {
    contentType = "text/plain; charset=utf-8"
    write(decimalBytes(value))
}

internal fun decimalBytes(value: Int): ByteArray = decimalBytes(value, null)

// Only the serial HTTP/1 encoder may supply a previous, already copied result.
internal fun decimalBytes(value: Int, previous: ByteArray?): ByteArray {
    // Negative arithmetic also represents Int.MIN_VALUE.
    var n = if (value > 0) -value else value
    var size = if (value < 0) 2 else 1
    var rest = n
    while (rest <= -10) { rest /= 10; size++ }
    val bytes = if (previous != null && previous.size == size) previous else ByteArray(size)
    do {
        bytes[--size] = ('0'.code - n % 10).toByte()
        n /= 10
    } while (n != 0)
    if (value < 0) bytes[0] = '-'.code.toByte()
    return bytes
}

// All module targets are Native. No callback or suspension between borrowing
// this thread's scratch array and copying the finished ID into an owned String.
@kotlin.native.concurrent.ThreadLocal
private val traceScratch = CharArray(5 + 2 * 19)

internal fun formatRequestTraceId(timeMs: Long, sequence: Long): String {
    if (timeMs < 0 || sequence < 0) return "req-$timeMs-$sequence"
    val chars = traceScratch
    var pos = chars.putUnsigned(chars.size, sequence)
    chars[--pos] = '-'
    pos = chars.putUnsigned(pos, timeMs)
    chars[--pos] = '-'
    chars[--pos] = 'q'
    chars[--pos] = 'e'
    chars[--pos] = 'r'
    return chars.concatToString(pos, chars.size)
}

private fun CharArray.putUnsigned(end: Int, value: Long): Int {
    var n = value
    var pos = end
    do {
        this[--pos] = '0' + (n % 10).toInt()
        n /= 10
    } while (n != 0L)
    return pos
}

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package neton.http.config

import platform.posix.*
import kotlin.test.*
import kotlin.random.Random

class PosixConfigCacheTest {
    @Test fun authenticatedScopeAgeAndReplacement() {
        val path = "/tmp/neton-b5-${getpid()}-${Random.nextLong()}"
        val key = Random.nextBytes(32)
        var time = 100L
        val files = mapOf("policy.conf" to "limit = 4")
        fun cache(env: String = "test", secret: ByteArray = key) =
            PosixConfigCache(path, "pay", env, "local", files.keys, secret, 50) { time }
        try {
            cache().store("r1", files)
            assertFails { cache("other").restore() }
            assertFails { cache(secret = Random.nextBytes(32)).restore() }
            assertFails { cache().store("r2", files + ("secret.conf" to "invalid")) }
            time = 149
            assertFailsWith<IllegalStateException> {
                cache().replace("r2", files) { error("interrupted before rename") }
            }
            repeat(3) { assertEquals("r1" to files, cache().restore()) }
            assertEquals("r1" to files, cache().restore())
            time = 99
            assertFails { cache().restore() }
            time = 150
            assertFails { cache().restore() }
            cache().store("r2", files)
            assertEquals("r2", cache().restore().first)
            val stream = checkNotNull(fopen(path, "r+b"))
            val byte = fgetc(stream)
            rewind(stream)
            fputc(byte xor 1, stream)
            fclose(stream)
            assertFails { cache().restore() }
        } finally {
            unlink(path)
        }
    }
}

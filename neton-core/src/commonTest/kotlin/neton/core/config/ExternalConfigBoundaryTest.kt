package neton.core.config

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import kotlin.test.*

class ExternalConfigBoundaryTest {
    private class Source : ExternalConfigSource {
        var release = "a"
        override suspend fun currentRelease() = release
        override suspend fun readRelease(release: String) = mapOf(
            "b5policy.conf" to "value = \"$release\"",
            "b5boot.conf" to if (release == "mixed") "port = 2" else "port = 1",
        )
    }

    @Test fun unmanagedHotFileFailsBeforeStartup() = runBlocking<Unit> {
        val config = ExternalConfig(Source(), emptyArray(), setOf("typo.conf"), {}, 50, 50)
        assertFailsWith<IllegalStateException> { config.initialize() }
        assertFailsWith<IllegalStateException> { config.snapshot() }
    }

    @Test fun cliOverridesManagedEnvironmentFile() = runBlocking {
        val source = object : ExternalConfigSource {
            override suspend fun currentRelease() = "a"
            override suspend fun readRelease(release: String) = mapOf(
                "b5policy.conf" to "value = \"base\"\nother = \"base\"",
                "b5policy.test.conf" to "value = \"test\"\nother = \"test\"",
            )
        }
        val args = arrayOf("--env=test", "--b5policy.value=cli")
        val config = ExternalConfig(source, args, emptySet(), {}, 50, 50)
        config.initialize()
        val policy = config.snapshot().module("b5policy")
        assertEquals("cli", policy["value"])
        assertEquals("test", policy["other"])
    }

    @Test fun mixedReleaseWaitsAndHotReleasePreservesCapturedView() = runBlocking {
        val source = Source()
        var mixedReads = 0
        val config = ExternalConfig(source, emptyArray(), setOf("b5policy.conf"), {
            if (it.release == "mixed") mixedReads++
        }, 50, 50)
        config.initialize()
        val initial = config.snapshot()
        source.release = "mixed"
        config.start(this)
        try {
            withTimeout(5000) {
                // A second validation proves the first publication decision completed.
                while (mixedReads < 2) delay(10)
                assertSame(initial, config.snapshot())
                source.release = "hot"
                while (config.snapshot().release != "hot") delay(10)
                assertEquals("a", initial.module("b5policy")["value"])
                assertEquals("hot", config.snapshot().module("b5policy")["value"])
            }
        } finally {
            config.stop()
        }
    }
}

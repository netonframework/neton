package neton.core.config

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlin.test.*

class ConfigRecoveryTest {
    private val files = mapOf("b5.conf" to "mode = \"ok\"")

    @Test fun compareOnlyWithinOneRolloutGroup() {
        val status = ConfigStatus(ConfigOrigin.REMOTE, "a", "a", ConfigHealth.CURRENT, 1, null, false)
        val other = status.copy(active = "b")
        assertEquals(ConfigDrift.DIFFERENT_GROUP, status.compare(other, false, false))
        assertEquals(ConfigDrift.RELEASE, status.compare(other, true, true))
        assertEquals(ConfigDrift.OVERRIDES, status.compare(status, true, false))
        assertEquals(ConfigDrift.UNKNOWN, status.compare(status, true, null))
        assertEquals(ConfigDrift.NONE, status.compare(status, true, true))
        assertEquals(ConfigDrift.DEGRADED, status.compare(status.copy(health = ConfigHealth.DENIED), true, true))
    }
    private inner class Source : ExternalConfigSource {
        var failure: Exception? = ConfigUnavailable()
        var id = "one"
        var reads = 0
        override suspend fun currentRelease(): String {
            reads++
            failure?.let { throw it }
            return id
        }
        override suspend fun readRelease(release: String) = files
    }

    private inner class Cache : ConfigReleaseCache {
        var writes = 0
        override fun restore() = "one" to files
        override fun store(release: String, files: Map<String, String>) { writes++ }
    }

    private fun config(source: ExternalConfigSource) =
        ExternalConfig(source, emptyArray(), setOf("b5.conf"), {
            require(it.module("b5")["mode"] == "ok")
        }, 1000, 50)

    @Test fun onlyPointerOutageAllowsValidatedRecovery() = runTest {
        val source = Source()
        assertFailsWith<IllegalStateException> { config(source).initialize() }
        val optional = config(ConfigSourcePolicy(source, defaults = files))
        optional.initialize()
        assertEquals(ConfigOrigin.DEFAULTS, optional.status().origin)
        assertFailsWith<IllegalStateException> {
            config(ConfigSourcePolicy(source, defaults = mapOf("b5.conf" to "mode = \"bad\""))).initialize()
        }
        for (error in listOf(ConfigAccessDenied(), IllegalArgumentException("sensitive"))) {
            source.failure = error
            assertFailsWith<IllegalStateException> { config(ConfigSourcePolicy(source, Cache())).initialize() }
        }
        val broken = object : ExternalConfigSource {
            override suspend fun currentRelease() = "one"
            override suspend fun readRelease(release: String): Map<String,String> = throw ConfigUnavailable()
        }
        assertFailsWith<IllegalStateException> { config(ConfigSourcePolicy(broken, Cache())).initialize() }
    }

    @Test fun reconnectReadsLatestAndStopJoinsBothBlockedReaders() = runTest {
        var id = "A"
        var connections = 0
        var subscribers = 0
        var readers = 0
        val hints = flow<Unit> {
            if (++connections == 1) error("offline")
            subscribers++
            try {
                awaitCancellation()
            } finally { subscribers-- }
        }
        val source = object : ExternalConfigSource {
            override suspend fun currentRelease() = id
            override suspend fun readRelease(release: String): Map<String, String> {
                if (release != "D") return files
                readers++
                try {
                    awaitCancellation()
                } finally { readers-- }
            }
        }
        val runtime = config(ConfigSourcePolicy(source, changes = hints))
        runtime.initialize()
        runtime.start(this)
        try {
            delay(10)
            id = "B"
            delay(100)
            id = "C"
            delay(950)
            assertEquals("C", runtime.status().active)
            assertEquals(1, subscribers)
            id = "D"
            delay(1010)
            assertEquals(1, readers)
        } finally {
            runtime.stop()
        }
        assertEquals(0, readers)
        assertEquals(0, subscribers)
        assertEquals("C", runtime.snapshot().release)
    }

    @Test fun publicationAndHealthAgreeEvenWhenPersistenceFails() = runTest {
        val source = Source().apply { failure = null }
        lateinit var runtime: ExternalConfig
        val recorded = mutableListOf<Pair<String, String>>()
        val cache = object : ConfigReleaseCache {
            override fun restore(): Nothing = error("unused")
            override fun store(release: String, files: Map<String, String>) {
                recorded += runtime.snapshot().release to runtime.status().active
                if (release == "two") error("private-marker")
            }
        }
        runtime = config(ConfigSourcePolicy(source, cache))
        runtime.initialize()
        runtime.start(this)
        try {
            source.id = "two"
            delay(1010)
            assertEquals(listOf("one" to "one", "two" to "two"), recorded)
            assertTrue(runtime.status().cacheWriteFailed)
            assertFalse("private-marker" in runtime.status().toString())
            assertEquals(ConfigHealth.CURRENT, runtime.status().health)
        } finally { runtime.stop() }
    }

    @Test fun hintsRecheckAndPollingRepairsMissedNotifications() = runTest {
        val source = Source()
        val cache = Cache()
        val hints = Channel<Unit>(Channel.UNLIMITED)
        val runtime = config(ConfigSourcePolicy(source, cache, changes = hints.receiveAsFlow()))
        runtime.initialize()
        assertEquals(ConfigOrigin.CACHE, runtime.status().origin)
        assertEquals(0, cache.writes)
        runtime.start(this)
        try {
            source.failure = null
            repeat(50) { hints.send(Unit) }
            delay(10)
            assertEquals(ConfigOrigin.REMOTE, runtime.status().origin)
            assertEquals(1, cache.writes)
            assertTrue(source.reads <= 4)
            source.id = "two"
            delay(1010)
            assertEquals("two", runtime.snapshot().release)
            source.failure = ConfigAccessDenied()
            hints.send(Unit)
            delay(10)
            assertEquals(ConfigHealth.DENIED, runtime.status().health)
            assertEquals("two", runtime.snapshot().release)
            source.failure = null
            delay(60)
            assertEquals(ConfigHealth.CURRENT, runtime.status().health)
            assertEquals(2, cache.writes)
        } finally {
            runtime.stop()
        }
        val reads = source.reads
        hints.send(Unit)
        delay(2000)
        assertEquals(reads, source.reads)
    }
}

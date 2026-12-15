package neton.core.config

import kotlinx.serialization.Serializable
import kotlin.test.*

class ConfigRefTest {
    @Serializable private data class Policy(val limit: Int = 7, val enabled: Boolean = true) {
        init { require(limit > 0) }
    }
    private val spec = ConfigSpec(Policy::class, "arpolicy", Policy.serializer())

    @Test fun localReferencesResolveByType() {
        val registry = ConfigRegistry(listOf(spec), null, emptyArray()) {
            assertEquals(7, it.get<Policy>().limit)
        }
        val first = registry.ref(Policy::class)
        assertSame(first.current(), registry.ref(Policy::class).current())
        assertEquals("local", first.snapshot().release)
        assertFailsWith<IllegalStateException> { registry.ref(String::class) }
        assertFailsWith<IllegalArgumentException> { ConfigRegistry(listOf(spec, spec), null, emptyArray()) {} }
    }

    @Test fun invalidCandidatesCannotReplaceTheRelease() {
        val good = ExternalConfigSnapshot("v1", mapOf("arpolicy" to mapOf("limit" to 7)))
        spec.validate(good)
        good.seal()
        assertEquals(Policy(7), good.get<Policy>())
        assertFailsWith<IllegalStateException> { spec.validate(good) }
        for (bad in listOf(mapOf("limit" to -1), mapOf("limit" to "wrong"), mapOf("limit" to 1, "typo" to 2))) {
            val next = ExternalConfigSnapshot("v2", mapOf("arpolicy" to bad))
            assertFailsWith<IllegalArgumentException> { spec.validate(next) }
            assertFailsWith<IllegalStateException> { next.get<Policy>() }
            assertEquals(7, good.get<Policy>().limit)
        }
    }
}

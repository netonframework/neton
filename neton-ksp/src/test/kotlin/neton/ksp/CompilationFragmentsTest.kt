package neton.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import java.lang.reflect.Proxy
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class CompilationFragmentsTest {
    // Deliberately equal owners. A map keyed by equals(), hashCode(), or moduleId would mix them.
    private fun owner() = Proxy.newProxyInstance(
        CodeGenerator::class.java.classLoader, arrayOf(CodeGenerator::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "equals" -> true
            "hashCode" -> 1
            else -> error("unexpected call: ${method.name}")
        }
    } as CodeGenerator

    @Test fun sameModuleHasIndependentRoundsAndCleanup() {
        val id = "billing"
        val pool = Executors.newFixedThreadPool(2)
        val ready = CyclicBarrier(2)
        val owners = listOf(owner(), owner())
        try {
            owners.mapIndexed { index, generator ->
                pool.submit {
                    val store = ModuleFragmentSink.forCompilation(generator)
                    val name = "target$index"
                    store.addImport(id, name)
                    store.addFragment(id, "jobs", name, name)
                    store.addFragment(id, "routes", name, name)
                    store.addTopLevelDeclaration(id, name)
                    store.addStat(id, "jobs", index)
                    store.addRoute(id, ManifestRoute("GET", "/$name", "", null, false, false, false, emptyList(), name))
                    ready.await(10, TimeUnit.SECONDS)
                    if (index == 0) {
                        store.resetRoutes(id)
                        assertTrue(store.getRoutes(id).isEmpty())
                        assertEquals(listOf("jobs"), store.getFragments(id).map { it.domain })
                        ModuleFragmentSink.release(generator)
                        assertFalse(ModuleFragmentSink.forCompilation(generator).hasFragments(id))
                    }
                    ready.await(10, TimeUnit.SECONDS)
                    if (index == 1) {
                        val later = ModuleFragmentSink.forCompilation(generator)
                        assertSame(store, later)
                        assertEquals(setOf(name), later.getImports(id))
                        assertEquals(listOf(name), later.getTopLevelDeclarations(id))
                        assertEquals(mapOf("jobs" to index), later.getStats(id))
                        assertEquals(listOf(name, name), later.getFragments(id).map { it.code })
                        assertEquals("/$name", later.getRoutes(id).single().pattern)
                    }
                }
            }.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
            owners.forEach(ModuleFragmentSink::release)
        }
    }
}

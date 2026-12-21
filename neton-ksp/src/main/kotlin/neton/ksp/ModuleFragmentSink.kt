package neton.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/** Keep the original standalone API binary compatible. Framework processors use forCompilation. */
object ModuleFragmentSink {
    data class Fragment(
        val domain: String,     // "routes", "validators", "jobs", "configs"
        val comment: String,    // 注释
        val code: String        // initialize() 方法体内的代码
    )

    private val standalone = CompilationFragments()
    fun addImport(moduleId: String, import: String) = standalone.addImport(moduleId, import)
    fun addImports(moduleId: String, vararg lines: String) = standalone.addImports(moduleId, *lines)
    fun addFragment(moduleId: String, domain: String, comment: String, code: String) =
        standalone.addFragment(moduleId, domain, comment, code)
    fun addTopLevelDeclaration(moduleId: String, code: String) = standalone.addTopLevelDeclaration(moduleId, code)
    fun addStat(moduleId: String, domain: String, count: Int) = standalone.addStat(moduleId, domain, count)
    fun getImports(moduleId: String) = standalone.getImports(moduleId)
    fun getFragments(moduleId: String) = standalone.getFragments(moduleId)
    fun getTopLevelDeclarations(moduleId: String) = standalone.getTopLevelDeclarations(moduleId)
    fun getStats(moduleId: String) = standalone.getStats(moduleId)
    fun hasFragments(moduleId: String) = standalone.hasFragments(moduleId)
    fun clear(moduleId: String) = standalone.clear(moduleId)

    // All providers of a KSP invocation share its CodeGenerator, including later rounds.
    // Compare identity, never equals(), moduleId, paths or worker thread. Values hold no KSP symbols.
    private val active = mutableListOf<Pair<WeakReference<CodeGenerator>, CompilationFragments>>()

    @Synchronized
    internal fun forCompilation(owner: CodeGenerator): CompilationFragments {
        active.removeAll { it.first.get() == null }
        active.firstOrNull { it.first.get() === owner }?.let { return it.second }
        return CompilationFragments().also { active += WeakReference(owner) to it }
    }

    @Synchronized
    internal fun release(owner: CodeGenerator) {
        active.removeAll { it.first.get() == null || it.first.get() === owner }
    }
}

internal class CompilationFragments {
    /** 每个 moduleId 独立的 sink 数据 */
    private class SinkData {
        val imports = mutableSetOf<String>()
        val fragments = mutableListOf<ModuleFragmentSink.Fragment>()
        val topLevelDeclarations = mutableListOf<String>()
        val stats = mutableMapOf<String, Int>()
        val routes = mutableListOf<ManifestRoute>()
    }

    private val sinks = ConcurrentHashMap<String, SinkData>()

    private fun sink(moduleId: String): SinkData =
        sinks.getOrPut(moduleId) { SinkData() }

    fun addImport(moduleId: String, import: String) {
        sink(moduleId).imports.add(import)
    }

    fun addImports(moduleId: String, vararg lines: String) {
        sink(moduleId).imports.addAll(lines)
    }

    fun addFragment(moduleId: String, domain: String, comment: String, code: String) {
        sink(moduleId).fragments.add(ModuleFragmentSink.Fragment(domain, comment, code))
    }

    fun addTopLevelDeclaration(moduleId: String, code: String) {
        sink(moduleId).topLevelDeclarations.add(code)
    }

    fun getImports(moduleId: String): Set<String> =
        sinks[moduleId]?.imports?.toSet() ?: emptySet()

    fun getFragments(moduleId: String): List<ModuleFragmentSink.Fragment> =
        sinks[moduleId]?.fragments?.toList() ?: emptyList()

    fun getTopLevelDeclarations(moduleId: String): List<String> =
        sinks[moduleId]?.topLevelDeclarations?.toList() ?: emptyList()

    fun addStat(moduleId: String, domain: String, count: Int) {
        sink(moduleId).stats[domain] = count
    }

    fun getStats(moduleId: String): Map<String, Int> =
        sinks[moduleId]?.stats?.toMap() ?: emptyMap()

    fun hasFragments(moduleId: String): Boolean =
        sinks[moduleId]?.fragments?.isNotEmpty() == true

    internal fun resetRoutes(moduleId: String) {
        sinks[moduleId]?.apply {
            routes.clear()
            fragments.removeAll { it.domain == "routes" }
            stats.remove("routes")
        }
    }

    internal fun addRoute(moduleId: String, route: ManifestRoute) {
        sink(moduleId).routes.add(route)
    }

    internal fun getRoutes(moduleId: String): List<ManifestRoute> =
        sinks[moduleId]?.routes?.sortedWith(compareBy({ it.group }, { it.method }, { it.pattern }, { it.origin })).orEmpty()

    /** 指定 moduleId 编译结束后清空（由 ModuleInitializerProcessor 调用） */
    fun clear(moduleId: String) {
        sinks.remove(moduleId)
    }
}

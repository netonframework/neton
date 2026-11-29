package neton.http.adapter

import neton.core.http.HttpMethod
import neton.core.http.RouteEndpoint
import neton.core.interfaces.RouteDefinition

internal data class MountedRoute(
    val route: RouteDefinition,
    val endpoint: RouteEndpoint,
    val segments: List<String>,
    val tailParameter: String?,
)

internal fun mountRoutes(
    routes: List<RouteDefinition>,
    configuredGroups: Set<String>,
    mounts: Map<String, String>,
): List<MountedRoute> = routes.map { route ->
    val group = route.routeGroup
        ?: BufferedHttpDispatcher.inferRouteGroup(route.controllerClass, configuredGroups)
    val mount = group?.let { mounts[it] ?: "/$it" }.orEmpty()
    val pattern = BufferedHttpDispatcher.joinPath(mount, route.pattern)
    val segments = pattern.split('/').filter(String::isNotEmpty)
    val tail = segments.lastOrNull()?.takeIf { it.startsWith("{") && it.endsWith("...}") }
    MountedRoute(
        route,
        RouteEndpoint(route.method, pattern, group, route.pattern),
        segments,
        tail?.substring(1, tail.length - 4),
    )
}

private enum class PatternSlot { PARAMETER, TAIL }
private data class MountedKey(val method: HttpMethod, val pattern: List<Any>)

/**
 * Validate the full registration list before building any lookup index. The strict
 * contract path must supply declarations before the engine discards duplicates.
 */
internal fun requireUnambiguousMountedRoutes(routes: List<MountedRoute>) {
    val seen = mutableMapOf<MountedKey, MountedRoute>()
    for (route in routes) {
        val shape = route.segments.mapIndexed { index, part ->
            when {
                index == route.segments.lastIndex && route.tailParameter != null -> PatternSlot.TAIL
                part.startsWith("{") && part.endsWith("}") -> PatternSlot.PARAMETER
                else -> part
            }
        }
        val previous = seen.put(MountedKey(route.endpoint.method, shape), route)
        require(previous == null) {
            fun origin(r: MountedRoute): String =
                listOfNotNull(r.route.controllerClass, r.route.methodName).joinToString("#").ifEmpty { "DSL" }
            "NETON_OPENAPI_MOUNT_CONFLICT: ${route.endpoint.method} " +
                "${previous!!.endpoint.pattern} (${origin(previous)}) and " +
                "${route.endpoint.pattern} (${origin(route)})"
        }
    }
}

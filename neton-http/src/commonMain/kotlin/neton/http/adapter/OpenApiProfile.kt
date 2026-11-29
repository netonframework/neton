package neton.http.adapter

import kotlinx.serialization.json.JsonObject
import neton.core.annotations.InternalNetonApi
import neton.core.http.RouteEndpoint
import neton.core.interfaces.ConfiguredRouteGroups
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteGroupMounts
import neton.core.interfaces.RouteGroupSecurityConfigs
import neton.core.module.ContractRouteContributor
import neton.core.module.ModuleInitializer

/** Resolved inputs for export; these are the same typed mount and security values used by dispatch. */
@InternalNetonApi
data class OpenApiProfile(
    val groups: ConfiguredRouteGroups,
    val mounts: RouteGroupMounts,
    val groupSecurity: RouteGroupSecurityConfigs,
    val securityEnabled: Boolean,
    val securitySchemes: Map<String, JsonObject> = emptyMap(),
    val securityBindings: Map<RouteEndpoint, List<Map<String, List<String>>>> = emptyMap(),
    val exclusions: Map<RouteEndpoint, String> = emptyMap(),
)

@InternalNetonApi
fun assembleOpenApi(
    title: String,
    version: String,
    modules: List<ModuleInitializer>,
    profile: OpenApiProfile,
): JsonObject {
    val seen = mutableSetOf<String>()
    val registry = ContractRouteRegistry()
    // The selected module ordering comes from the same generated registry as startup.
    for (module in modules) {
        check(seen.add(module.moduleId)) { "NETON_OPENAPI_MODULE_DUPLICATE: ${module.moduleId}" }
        val contributor = module as? ContractRouteContributor
            ?: error("NETON_OPENAPI_MODULE_METADATA: ${module.moduleId}")
        contributor.registerContractRoutes(registry)
    }
    val mounted = mountRoutes(registry.getRoutes(), profile.groups.names, profile.mounts.groupToMount)
    requireUnambiguousMountedRoutes(mounted)
    val exposed = mounted.filterNot { it.endpoint in profile.exclusions }
    require(exposed.map { it.endpoint }.containsAll(profile.securityBindings.keys)) {
        "NETON_OPENAPI_SECURITY: mapping for a missing or excluded endpoint"
    }
    val operations = exposed.map { route ->
        val binding = profile.securityBindings[route.endpoint]
        check(!profile.securityEnabled || binding != null) {
            "NETON_OPENAPI_SECURITY: unresolved effective authentication for ${route.endpoint}"
        }
        controllerOpenApiOperation(route, operationId(route.endpoint), binding)
    }
    return renderOpenApiDocument(title, version, mounted, profile.groupSecurity.configs,
        operations, profile.exclusions, profile.securitySchemes)
}

private class ContractRouteRegistry : RequestEngine {
    private val routes = mutableListOf<RouteDefinition>()
    private val keys = mutableSetOf<Triple<String?, String, String>>()

    override fun registerRoute(route: RouteDefinition) {
        check(keys.add(Triple(route.routeGroup, route.method.name, route.pattern))) {
            "NETON_OPENAPI_REGISTRATION_CONFLICT: ${route.method} ${route.pattern} (${route.routeGroup})"
        }
        routes += route
    }

    override fun getRoutes(): List<RouteDefinition> = routes.toList()
}

private fun operationId(endpoint: RouteEndpoint): String = buildString {
    append(endpoint.method.name.lowercase())
    for (char in endpoint.pattern) {
        if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9') append(char)
        else append('_').append(char.code.toString(16)).append('_')
    }
}

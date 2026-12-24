package neton.routing

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import neton.core.http.ControllerWire
import neton.core.http.ControllerWireMetadata
import neton.core.http.ControllerWireV2
import neton.core.http.ControllerDocumentation
import neton.core.http.ControllerWireParameter
import neton.core.http.HandlerArgs
import neton.core.http.HttpContext
import neton.core.http.HttpMethod
import neton.core.http.JsonContent
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteHandler

private val responseJson = Json { encodeDefaults = true }

/**
 * Register a static GET with no bound inputs. Its response codec also supplies the
 * offline contract. Register the same route function on the contract contributor.
 */
fun <T : Any> RequestEngine.getJson(path: String, serializer: KSerializer<T>, handler: suspend () -> T) {
    registerRoute(staticJsonRoute(path, serializer, handler))
}

/** Documentation tags never select a security group or change the mounted path. */
fun <T : Any> RequestEngine.getJson(
    path: String, serializer: KSerializer<T>, tags: List<String>, handler: suspend () -> T,
) {
    registerRoute(staticJsonRoute(path, serializer, handler, tags))
}

internal fun <T : Any> staticJsonRoute(
    path: String, serializer: KSerializer<T>, handler: suspend () -> T, tags: List<String> = emptyList(),
): RouteDefinition {
    require(path.startsWith('/') && path.none { it in "{}*?#" }) {
        "NETON_OPENAPI_BINDING: getJson requires a static path"
    }
    val labels = tags.map { it.trim() }.filter(String::isNotBlank).distinct()
    return RouteDefinition(path, HttpMethod.GET, object : RouteHandler, ControllerWireV2 {
        override fun documentation() = ControllerDocumentation(
            "", "", "", labels, "", null, false, emptyList(), emptyMap(), emptyList()
        )
        override fun wireMetadata() = ControllerWire(emptyList(), null, null, null, serializer.descriptor, null)

        override suspend fun invoke(context: HttpContext, args: HandlerArgs): JsonContent =
            JsonContent(responseJson.encodeToString(serializer, handler()))
    })
}

/** Bind exactly one required String path segment using the router's decoded arguments. */
fun <T : Any> RequestEngine.getJson(
    path: String,
    pathParameter: String,
    serializer: KSerializer<T>,
    handler: suspend (String) -> T,
) {
    registerPathJson(path, listOf(pathParameter), serializer) { args ->
        handler(requireNotNull(args.first(pathParameter) as? String))
    }
}

/** Named required String segments. No query fallback or unlisted placeholders. */
fun <T : Any> RequestEngine.getJson(
    path: String,
    pathParameters: List<String>,
    serializer: KSerializer<T>,
    handler: suspend (Map<String, String>) -> T,
) {
    val names = pathParameters.toList()
    registerPathJson(path, names, serializer) { args ->
        handler(names.associateWith { requireNotNull(args.first(it) as? String) })
    }
}

private fun <T : Any> RequestEngine.registerPathJson(
    path: String,
    names: List<String>,
    serializer: KSerializer<T>,
    handler: suspend (HandlerArgs) -> T,
) {
    val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
    val dynamic = path.split('/').filter { segment -> segment.any { it in "{}*?#" } }
    require(path.startsWith('/') && names.isNotEmpty() && names.distinct().size == names.size &&
        names.all(identifier::matches) && dynamic == names.map { "{$it}" }) {
        "NETON_OPENAPI_BINDING: expected unique path segments $names in order in $path"
    }
    val parameters = names.map { ControllerWireParameter("PATH", it, "kotlin.String", false, false) }
    registerRoute(RouteDefinition(path, HttpMethod.GET, object : RouteHandler, ControllerWireMetadata {
        override fun wireMetadata() = ControllerWire(parameters, null, null, null, serializer.descriptor, null)

        override suspend fun invoke(context: HttpContext, args: HandlerArgs): JsonContent =
            JsonContent(responseJson.encodeToString(serializer, handler(args)))
    }))
}

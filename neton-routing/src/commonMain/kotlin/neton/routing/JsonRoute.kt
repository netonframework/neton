package neton.routing

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import neton.core.http.ControllerWire
import neton.core.http.ControllerWireMetadata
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
    require(path.startsWith('/') && path.none { it in "{}*?#" }) {
        "NETON_OPENAPI_BINDING: getJson requires a static path"
    }
    registerRoute(RouteDefinition(path, HttpMethod.GET, object : RouteHandler, ControllerWireMetadata {
        override fun wireMetadata() = ControllerWire(emptyList(), null, null, null, serializer.descriptor, null)

        override suspend fun invoke(context: HttpContext, args: HandlerArgs): JsonContent =
            JsonContent(responseJson.encodeToString(serializer, handler()))
    }))
}

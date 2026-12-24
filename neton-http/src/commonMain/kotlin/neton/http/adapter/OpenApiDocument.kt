package neton.http.adapter

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import neton.core.http.ApiEnvelope
import neton.core.http.HttpMethod
import neton.core.http.RouteEndpoint
import neton.core.interfaces.RouteGroupSecurityConfig
import neton.http.RouteAuthentication
import neton.http.routeAuthentication

internal data class OpenApiOperation(
    val endpoint: RouteEndpoint,
    val operationId: String,
    val parameters: List<OpenApiParameter>,
    val responses: Map<Int, OpenApiResponse>,
    val requestBody: JsonObject? = null,
    // null means no verified mapping; an empty list means no scheme is configured.
    val securityAlternatives: List<Map<String, List<String>>>? = null,
    val docs: neton.core.http.ControllerDocumentation? = null,
)

internal enum class OpenApiParameterLocation { PATH, QUERY, HEADER, COOKIE }

internal data class OpenApiParameter(
    val location: OpenApiParameterLocation,
    val name: String,
    val required: Boolean,
    val schema: JsonObject,
)

internal data class OpenApiResponse(
    val description: String,
    val content: Map<String, JsonObject> = emptyMap(),
)

/**
 * Renders an already-resolved profile. It does not infer schema from type names or
 * run a handler to determine its status, security scheme or codec.
 */
internal fun renderOpenApiDocument(
    title: String,
    version: String,
    mounted: List<MountedRoute>,
    groupSecurity: Map<String, RouteGroupSecurityConfig>,
    operations: List<OpenApiOperation>,
    exclusions: Map<RouteEndpoint, String>,
    securitySchemes: Map<String, JsonObject> = emptyMap(),
    schemas: Map<String, JsonObject> = emptyMap(),
): JsonObject {
    require(title.isNotBlank() && version.isNotBlank())
    requireUnambiguousMountedRoutes(mounted)
    val byEndpoint = mounted.associateBy { it.endpoint }
    val documented = operations.map { it.endpoint }.toSet()
    require(documented.size == operations.size && documented.intersect(exclusions.keys).isEmpty() &&
        documented + exclusions.keys == byEndpoint.keys && exclusions.values.none(String::isBlank)) {
        "NETON_OPENAPI_COVERAGE: every mounted route must be exported or explicitly excluded exactly once"
    }
    val origins = mutableMapOf<String, String>()
    fun originOf(operation: OpenApiOperation): String {
        val endpoint = operation.endpoint
        val route = byEndpoint.getValue(endpoint).route
        val handler = listOfNotNull(route.controllerClass, route.methodName).joinToString(".")
        val location = (route.handler as? neton.core.http.ControllerWireSource)?.sourceLocation()
        return "${endpoint.method} ${endpoint.pattern} $handler".trimEnd() +
            (location?.let { " $it" } ?: "") +
            (route.routeGroup?.let { " [group=$it]" } ?: "")
    }
    for (operation in operations) {
        val origin = originOf(operation)
        val first = origins.put(operation.operationId, origin)
        require(operation.operationId.isNotBlank() && first == null) {
            "NETON_OPENAPI_OPERATION_ID: '${operation.operationId}' at " + listOfNotNull(first, origin).joinToString(" and ")
        }
    }
    val paths = operations.groupBy { it.endpoint.pattern }.ordered().mapValues { (_, items) ->
        buildJsonObject {
            for (item in items.sortedBy { it.endpoint.method.name }) {
                val route = byEndpoint.getValue(item.endpoint)
                require(route.tailParameter == null && route.route.upgrade == null) {
                    "NETON_OPENAPI_UNSUPPORTED_ROUTE: ${item.operationId}"
                }
                val auth = routeAuthentication(route.route, item.endpoint.group?.let(groupSecurity::get))
                put(item.endpoint.method.name.lowercase(), item.toJson(route, auth, securitySchemes.keys))
            }
        }
    }
    val pathShapes = paths.keys.map { it.replace(Regex("\\{[^{}]+\\}"), "{}") }
    require(pathShapes.toSet().size == pathShapes.size) { "NETON_OPENAPI_PATH_ALIAS: equivalent path templates must use one name" }
    val document = buildJsonObject {
        put("openapi", "3.2.1")
        put("info", buildJsonObject { put("title", title); put("version", version) })
        val tags = operations.filter { op ->
            op.docs?.let { it.tags.isNotEmpty() && it.tagDescription.isNotBlank() } == true
        }.groupBy { it.docs!!.tags.first() }
        if (tags.isNotEmpty()) put("tags", JsonArray(tags.ordered().map { (name, items) ->
            val text = items.map { it.docs!!.tagDescription }.distinct().singleOrNull()
                ?: error("NETON_DOC_TAG_CONFLICT: $name at " + items.map(::originOf).sorted().joinToString(" and "))
            buildJsonObject { put("name", name); put("description", text) }
        }))
        put("paths", JsonObject(paths))
        put("components", buildJsonObject {
            if (schemas.isNotEmpty()) put("schemas", JsonObject(schemas.ordered()))
            if (securitySchemes.isNotEmpty()) put("securitySchemes", JsonObject(securitySchemes.ordered()))
        })
    }
    checkLocalReferences(document, schemas.keys)
    return document
}

private fun OpenApiOperation.toJson(
    mounted: MountedRoute, auth: RouteAuthentication, schemeNames: Set<String>,
): JsonObject {
    val variables = mounted.segments.filter { it.startsWith("{") && it.endsWith("}") }
        .map { it.substring(1, it.length - 1) }
    val pathParameters = parameters.filter { it.location == OpenApiParameterLocation.PATH }
    val parameterKeys = parameters.map {
        it.location to if (it.location == OpenApiParameterLocation.HEADER) it.name.lowercase() else it.name
    }
    require(parameters.all { it.name.isNotBlank() } && parameterKeys.toSet().size == parameterKeys.size &&
        variables.size == pathParameters.size && variables.toSet() == pathParameters.map { it.name }.toSet() &&
        pathParameters.all { it.required }) {
        "NETON_OPENAPI_PARAMETERS: parameters do not match the mounted path for $operationId"
    }
    require(responses.isNotEmpty() && responses.all { (status, response) ->
        status in 100..599 && response.description.isNotBlank() &&
            (response.content.isEmpty() || (endpoint.method != HttpMethod.HEAD && status !in 100..199 && status !in setOf(204, 205, 304)))
    }) { "NETON_OPENAPI_RESPONSES: invalid responses for $operationId" }

    val alternatives = securityAlternatives.orEmpty()
    require(alternatives.all { requirement -> requirement.isNotEmpty() && schemeNames.containsAll(requirement.keys) } &&
        (auth != RouteAuthentication.REQUIRED || alternatives.isNotEmpty())) {
        "NETON_OPENAPI_SECURITY: missing or unknown security scheme for $operationId"
    }
    val security = alternatives.map { alternative ->
        JsonObject(alternative.ordered().mapValues { (_, scopes) ->
            JsonArray(scopes.distinct().sorted().map(::JsonPrimitive))
        })
    }
    return buildJsonObject {
        put("operationId", operationId)
        docs?.let {
            if (it.summary.isNotBlank()) put("summary", it.summary)
            if (it.description.isNotBlank()) put("description", it.description)
            if (it.deprecated) put("deprecated", true)
            if (it.tags.isNotEmpty()) put("tags", JsonArray(it.tags.map(::JsonPrimitive)))
        }
        if (parameters.isNotEmpty()) put("parameters", JsonArray(parameters.mapIndexed { index, parameter ->
            buildJsonObject {
                put("name", parameter.name)
                put("in", parameter.location.name.lowercase())
                put("required", parameter.required)
                docs?.parameters?.get(index)?.field?.description?.takeIf(String::isNotBlank)?.let { put("description", it) }
                if (parameter.location == OpenApiParameterLocation.QUERY) {
                    put("style", "form")
                    put("explode", true)
                }
                put("schema", parameter.schema)
            }
        }))
        requestBody?.let { put("requestBody", it) }
        put("responses", JsonObject(responses.ordered().mapKeys { it.key.toString() }.mapValues { (_, response) ->
            buildJsonObject {
                put("description", response.description)
                if (response.content.isNotEmpty()) put("content", JsonObject(response.content.ordered().mapValues { (_, schema) ->
                    buildJsonObject { put("schema", schema) }
                }))
            }
        }))
        put("security", JsonArray(if (auth != RouteAuthentication.REQUIRED && security.isNotEmpty()) {
            listOf(JsonObject(emptyMap())) + security
        } else security))
    }
}

internal fun openApiSuccessEnvelope(data: JsonObject): JsonObject {
    val success = ApiEnvelope.ok()
    return buildJsonObject {
        put("type", "object")
        put("required", JsonArray(listOf("code", "message", "data").map(::JsonPrimitive)))
        put("additionalProperties", false)
        put("properties", buildJsonObject {
            put("code", buildJsonObject { put("const", success.code) })
            put("message", buildJsonObject { put("const", success.message) })
            put("data", data)
        })
    }
}

private fun <K : Comparable<K>, V> Map<K, V>.ordered(): Map<K, V> =
    entries.sortedBy { it.key }.associate { it.key to it.value }

private fun checkLocalReferences(document: JsonObject, schemaNames: Set<String>) {
    var nodes = 0
    fun visit(value: JsonElement, depth: Int) {
        require(++nodes <= 100_000 && depth <= 64) { "NETON_OPENAPI_DOCUMENT_LIMIT" }
        when (value) {
            is JsonObject -> {
                require("\$id" !in value && "\$dynamicRef" !in value && "\$schema" !in value) {
                    "NETON_OPENAPI_SCHEMA_DIALECT: alternate bases and dynamic references are not supported"
                }
                // Validate the pointer without expanding it, including for recursive schemas.
                value["\$ref"]?.let { ref ->
                    val prefix = "#/components/schemas/"
                    require(ref is JsonPrimitive && ref.isString && ref.content.startsWith(prefix) &&
                        ref.content.removePrefix(prefix) in schemaNames) {
                        "NETON_OPENAPI_REFERENCE: missing or unsupported local schema reference"
                    }
                }
                value.values.forEach { visit(it, depth + 1) }
            }
            is JsonArray -> value.forEach { visit(it, depth + 1) }
            else -> Unit
        }
    }
    visit(document, 0)
}

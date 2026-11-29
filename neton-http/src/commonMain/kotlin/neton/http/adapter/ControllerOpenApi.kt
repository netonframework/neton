@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package neton.http.adapter

import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import neton.core.http.ControllerWireBound
import neton.core.http.ControllerWireMetadata
import neton.core.http.HttpMethod

internal fun controllerOpenApiOperation(
    mounted: MountedRoute, operationId: String, security: List<Map<String, List<String>>>? = null,
): OpenApiOperation {
    val wire = (mounted.route.handler as? ControllerWireMetadata)?.wireMetadata()
        ?: error("NETON_OPENAPI_METADATA: missing generated controller metadata for $operationId")
    check(wire.unsupported == null) { "NETON_OPENAPI_METADATA: $operationId: ${wire.unsupported}" }
    check(wire.requestValidator == null || wire.requestBounds != null) {
        "NETON_OPENAPI_VALIDATOR: no verified mapping for ${wire.requestValidator}"
    }
    val parameters = wire.parameters.map { parameter ->
        // HandlerArgs.first and its converters do not have the same semantics as
        // OpenAPI's generic query/number conversion. Do not infer those bindings.
        val location = when (parameter.source) {
            "PATH" -> OpenApiParameterLocation.PATH
            "HEADER" -> OpenApiParameterLocation.HEADER
            "COOKIE" -> OpenApiParameterLocation.COOKIE
            else -> error("NETON_OPENAPI_BINDING: unverified ${parameter.source} binding for $operationId")
        }
        check(parameter.type == "kotlin.String" && !parameter.hasDefault) {
            "NETON_OPENAPI_BINDING: unverified type or default for $operationId.${parameter.name}"
        }
        val required = when (location) {
            OpenApiParameterLocation.PATH -> true
            OpenApiParameterLocation.COOKIE -> !parameter.nullable
            else -> false // Non-null String headers bind a missing header to the empty string.
        }
        OpenApiParameter(location, parameter.name, required, buildJsonObject { put("type", "string") })
    }
    val request = wire.request?.let {
        val schema = controllerJsonSchema(it, output = false, bounds = wire.requestBounds.orEmpty())
        buildJsonObject {
            put("required", true)
            put("content", buildJsonObject { put("application/json", buildJsonObject { put("schema", schema) }) })
        }
    }
    val content = if (mounted.endpoint.method == HttpMethod.HEAD) emptyMap() else {
        val schema = wire.response?.let { controllerJsonSchema(it, output = true) }
            ?: buildJsonObject { put("type", "null") }
        mapOf("application/json" to openApiSuccessEnvelope(schema))
    }
    return OpenApiOperation(mounted.endpoint, operationId, parameters, mapOf(200 to OpenApiResponse("OK", content)),
        request, security)
}

/** The descriptor is only accepted after KSP has established a standard generated codec. */
private fun controllerJsonSchema(
    descriptor: SerialDescriptor, output: Boolean, bounds: List<ControllerWireBound> = emptyList(),
    depth: Int = 0,
): JsonObject = buildJsonObject {
    check(depth <= 24) { "NETON_OPENAPI_SCHEMA_DEPTH" }
    val type = when (descriptor.kind) {
        PrimitiveKind.STRING -> "string"
        PrimitiveKind.BOOLEAN -> "boolean"
        PrimitiveKind.INT, PrimitiveKind.LONG -> "integer"
        StructureKind.CLASS -> "object"
        else -> error("NETON_OPENAPI_CODEC: unsupported descriptor kind ${descriptor.kind}")
    }
    if (descriptor.isNullable) put("type", JsonArray(listOf(JsonPrimitive(type), JsonPrimitive("null"))))
    else put("type", type)
    when (descriptor.kind) {
        PrimitiveKind.INT -> {
            put("format", "int32")
            put("minimum", Int.MIN_VALUE)
            put("maximum", Int.MAX_VALUE)
        }
        PrimitiveKind.LONG -> {
            put("format", "int64")
            put("minimum", Long.MIN_VALUE)
            put("maximum", Long.MAX_VALUE)
        }
        StructureKind.CLASS -> {
            val names = (0 until descriptor.elementsCount).map(descriptor::getElementName)
            check(bounds.all { it.field in names }) { "NETON_OPENAPI_VALIDATOR: rule does not map to a wire field" }
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                for ((index, name) in names.withIndex()) {
                    val element = descriptor.getElementDescriptor(index)
                    val schema = controllerJsonSchema(element, output, depth = depth + 1)
                    val fieldBounds = bounds.filter { it.field == name }
                    if (fieldBounds.isEmpty()) put(name, schema) else {
                        check(!descriptor.isElementOptional(index)) {
                            "NETON_OPENAPI_VALIDATOR: unchecked default for $name"
                        }
                        val minimum = fieldBounds.filter { it.minimum }.maxOfOrNull { it.value } ?: Long.MIN_VALUE
                        val maximum = fieldBounds.filterNot { it.minimum }.minOfOrNull { it.value } ?: Long.MAX_VALUE
                        val baseMin = if (element.kind == PrimitiveKind.INT) Int.MIN_VALUE.toLong() else Long.MIN_VALUE
                        val baseMax = if (element.kind == PrimitiveKind.INT) Int.MAX_VALUE.toLong() else Long.MAX_VALUE
                        val lower = maxOf(minimum, baseMin)
                        val upper = minOf(maximum, baseMax)
                        check(lower <= upper) { "NETON_OPENAPI_VALIDATOR: empty constraint intersection for $name" }
                        put(name, JsonObject(schema + ("minimum" to JsonPrimitive(lower)) + ("maximum" to JsonPrimitive(upper))))
                    }
                }
            })
            val required = names.filterIndexed { index, _ -> output || !descriptor.isElementOptional(index) }
            if (required.isNotEmpty()) put("required", JsonArray(required.map(::JsonPrimitive)))
        }
        else -> Unit
    }
}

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
import neton.core.http.ControllerWireV2
import neton.core.http.WireFieldInfo
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.json.JsonNull

internal fun controllerOpenApiOperation(
    mounted: MountedRoute, operationId: String, security: List<Map<String, List<String>>>? = null,
): OpenApiOperation {
    val wire = (mounted.route.handler as? ControllerWireMetadata)?.wireMetadata()
        ?: error("NETON_OPENAPI_METADATA: missing route wire metadata for $operationId")
    check(wire.unsupported == null) { "NETON_OPENAPI_METADATA: $operationId: ${wire.unsupported}" }
    check(wire.requestValidator == null || wire.requestBounds != null) {
        "NETON_OPENAPI_VALIDATOR: no verified mapping for ${wire.requestValidator}"
    }
    val docs = (mounted.route.handler as? ControllerWireV2)?.documentation()
    val fields = docs?.fields.orEmpty()
    val boundPaths = wire.parameters.filter { it.source == "PATH" }.map { it.name }
    require(wire.parameters.none { it.source == "QUERY" && it.name in boundPaths }) {
        "NETON_OPENAPI_BINDING: query shadowed by path for $operationId"
    }
    val parameters = wire.parameters.mapIndexed { index, parameter ->
        val info = docs?.parameters?.get(index)
        val location = when (parameter.source) {
            "PATH" -> OpenApiParameterLocation.PATH
            "HEADER" -> OpenApiParameterLocation.HEADER
            "COOKIE" -> OpenApiParameterLocation.COOKIE
            "QUERY" -> {
                check(info != null) { "NETON_OPENAPI_BINDING: unverified QUERY binding for $operationId" }
                OpenApiParameterLocation.QUERY
            }
            else -> error("NETON_OPENAPI_BINDING: unverified ${parameter.source} binding for $operationId")
        }
        val query = location == OpenApiParameterLocation.QUERY
        if (!query && (info == null || location != OpenApiParameterLocation.PATH)) {
            check(parameter.type == "kotlin.String" && !parameter.hasDefault) {
                "NETON_OPENAPI_BINDING: unverified type or default for $operationId.${parameter.name}"
            }
        }
        check(!parameter.hasDefault || (query && info?.defaultValue != null)) {
            "NETON_OPENAPI_DEFAULT: $operationId.${parameter.name}"
        }
        val required = when (location) {
            OpenApiParameterLocation.PATH -> true
            OpenApiParameterLocation.HEADER -> false
            else -> !parameter.nullable && !parameter.hasDefault
        }
        val schema = buildJsonObject {
            if (query && parameter.type == "kotlin.collections.List") {
                require(info?.field?.example.isNullOrEmpty()) { "NETON_DOC_EXAMPLE: list parameter" }
                put("type", "array")
                put("items", scalarSchema(checkNotNull(info?.elementType)))
            } else {
                val scalar = scalarSchema(parameter.type)
                scalar.forEach { (key, value) -> put(key, value) }
                info?.defaultValue?.let { put("default", scalarValue(it, scalar)) }
                info?.field?.example?.takeIf(String::isNotEmpty)?.let { put("example", scalarValue(it, scalar)) }
            }
        }
        OpenApiParameter(location, parameter.name, required, schema)
    }
    val request = wire.request?.let {
        val schema = controllerJsonSchema(it, output = false, bounds = wire.requestBounds.orEmpty(), fields = fields)
        buildJsonObject {
            put("required", true)
            put("content", buildJsonObject { put("application/json", buildJsonObject { put("schema", schema) }) })
        }
    }
    val content = if (mounted.endpoint.method == HttpMethod.HEAD) emptyMap() else {
        val schema = wire.response?.let { controllerJsonSchema(it, output = true, fields = fields) }
            ?: buildJsonObject { put("type", "null") }
        mapOf("application/json" to openApiSuccessEnvelope(schema))
    }
    val overrides = docs?.responses.orEmpty()
    val validates = wire.requestBounds?.isNotEmpty() == true || wire.parameters.any {
        (it.source == "QUERY" || it.source == "COOKIE" || (it.source == "PATH" && it.type != "kotlin.String")) && !it.nullable && !it.hasDefault
    }
    val rejectionCodes = buildList {
        if (validates) add(neton.core.http.NetonErrorCode.INVALID_PARAMS)
        if (wire.request != null) {
            add(neton.core.http.NetonErrorCode.INVALID_PARAM_TYPE)
            add(neton.core.http.NetonErrorCode.INVALID_JSON)
        }
    }
    check(overrides.distinctBy { it.status }.size == overrides.size && overrides.all {
        it.description.isNotBlank() && (it.status == 200 ||
            (it.status == 400 && rejectionCodes.isNotEmpty() && it.bodyType == null && mounted.endpoint.method != HttpMethod.HEAD))
    }) {
        "NETON_DOC_UNVERIFIED_RESPONSE: $operationId"
    }
    val responses = mutableMapOf(200 to OpenApiResponse(overrides.find { it.status == 200 }?.description ?: "OK", content))
    if (rejectionCodes.isNotEmpty() && mounted.endpoint.method != HttpMethod.HEAD) {
        val description = overrides.find { it.status == 400 }?.description ?: "Invalid request"
        responses[400] = OpenApiResponse(description, mapOf("application/json" to errorEnvelopeSchema(rejectionCodes)))
    }
    return OpenApiOperation(mounted.endpoint, docs?.id?.takeIf(String::isNotBlank) ?: operationId, parameters,
        responses, request, security, docs)
}

private fun kotlinx.serialization.json.JsonObjectBuilder.integerRange(int32: Boolean) {
    put("format", if (int32) "int32" else "int64")
    put("minimum", if (int32) Int.MIN_VALUE.toLong() else Long.MIN_VALUE)
    put("maximum", if (int32) Int.MAX_VALUE.toLong() else Long.MAX_VALUE)
}

private fun scalarSchema(type: String) = buildJsonObject {
    when (type) {
        "kotlin.String" -> put("type", "string")
        "kotlin.Boolean" -> put("type", "boolean")
        "kotlin.Int", "kotlin.Long" -> {
            put("type", "integer")
            integerRange(type == "kotlin.Int")
        }
        else -> error("NETON_OPENAPI_BINDING: $type")
    }
}

private fun scalarValue(text: String, schema: JsonObject): JsonPrimitive = when (schema["type"]) {
    JsonPrimitive("integer") -> if (schema["format"] == JsonPrimitive("int32")) JsonPrimitive(text.toInt()) else JsonPrimitive(text.toLong())
    JsonPrimitive("boolean") -> JsonPrimitive(text.toBooleanStrict())
    JsonPrimitive("string") -> JsonPrimitive(text)
    else -> error("NETON_DOC_EXAMPLE: expected a non-null scalar")
}

/** The descriptor is only accepted after KSP has established a standard generated codec. */
internal fun controllerJsonSchema(
    descriptor: SerialDescriptor, output: Boolean, bounds: List<ControllerWireBound> = emptyList(),
    depth: Int = 0, fields: Map<String, WireFieldInfo> = emptyMap(),
    path: String = if (output) "response" else "request",
): JsonObject = buildJsonObject {
    check(depth <= 24) { "NETON_OPENAPI_SCHEMA_DEPTH" }
    val type = when (descriptor.kind) {
        PrimitiveKind.STRING -> "string"
        PrimitiveKind.BOOLEAN -> "boolean"
        PrimitiveKind.INT, PrimitiveKind.LONG -> "integer"
        StructureKind.CLASS, StructureKind.MAP -> "object"
        StructureKind.LIST -> "array"
        SerialKind.ENUM -> "string"
        else -> error("NETON_OPENAPI_CODEC: unsupported descriptor kind ${descriptor.kind}")
    }
    if (descriptor.isNullable) put("type", JsonArray(listOf(JsonPrimitive(type), JsonPrimitive("null"))))
    else put("type", type)
    fields[path]?.let {
        if (it.description.isNotBlank()) put("description", it.description)
        if (it.example.isNotEmpty()) put("example", scalarValue(it.example, buildJsonObject {
            put("type", type)
            if (descriptor.kind == PrimitiveKind.INT) put("format", "int32")
        }))
    }
    when (descriptor.kind) {
        StructureKind.MAP -> {
            val key = descriptor.getElementDescriptor(0)
            check(key.kind == PrimitiveKind.STRING && !key.isNullable) { "NETON_OPENAPI_CODEC: expected String map key" }
            put("additionalProperties", controllerJsonSchema(descriptor.getElementDescriptor(1), output,
                depth = depth + 1, fields = fields, path = "$path/*"))
        }
        StructureKind.LIST -> put("items", controllerJsonSchema(descriptor.getElementDescriptor(0), output,
            depth = depth + 1, fields = fields, path = "$path/*"))
        SerialKind.ENUM -> {
            val entries = (0 until descriptor.elementsCount).map(descriptor::getElementName)
            put("enum", JsonArray(entries.map(::JsonPrimitive) + if (descriptor.isNullable) listOf(JsonNull) else emptyList()))
            val labels = entries.mapNotNull { key -> fields["$path/@$key"]?.let { key to JsonPrimitive(it.description) } }
            if (labels.isNotEmpty()) put("x-enum-descriptions", JsonObject(labels.toMap()))
            fields[path]?.example?.takeIf(String::isNotBlank)?.let { require(it in entries) }
        }
        PrimitiveKind.INT, PrimitiveKind.LONG -> integerRange(descriptor.kind == PrimitiveKind.INT)
        StructureKind.CLASS -> {
            val names = (0 until descriptor.elementsCount).map(descriptor::getElementName)
            check(bounds.all { it.field in names }) { "NETON_OPENAPI_VALIDATOR: rule does not map to a wire field" }
            put("additionalProperties", false)
            put("properties", buildJsonObject {
                for ((index, name) in names.withIndex()) {
                    val element = descriptor.getElementDescriptor(index)
                    val key = name.replace("~", "~0").replace("/", "~1")
                    val schema = controllerJsonSchema(element, output, depth = depth + 1, fields = fields, path = "$path/$key")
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

/** BufferedHttpDispatcher catches ValidationException and uses ApiEnvelope.error. */
internal fun errorEnvelopeSchema(codes: List<Int>): JsonObject = buildJsonObject {
    val string = scalarSchema("kotlin.String")
    put("type", "object")
    put("required", JsonArray(listOf("code", "message", "data").map(::JsonPrimitive)))
    put("additionalProperties", false)
    put("properties", buildJsonObject {
        put("code", buildJsonObject {
            put("type", "integer")
            if (codes.size == 1) put("const", codes.single())
            else put("enum", JsonArray(codes.map(::JsonPrimitive)))
        })
        put("message", string)
        put("data", buildJsonObject { put("type", "null") })
        put("errors", buildJsonObject {
            put("type", "array")
            put("items", buildJsonObject {
                put("type", "object")
                put("required", JsonArray(listOf("field", "message", "code").map(::JsonPrimitive)))
                put("properties", buildJsonObject {
                    put("field", string)
                    put("message", string)
                    put("code", buildJsonObject { put("type", JsonArray(listOf("string", "null").map(::JsonPrimitive))) })
                    put("params", buildJsonObject {
                        put("type", "object")
                        put("additionalProperties", scalarSchema("kotlin.Long"))
                    })
                })
            })
        })
    })
}

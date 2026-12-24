package neton.http.engine.default

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import neton.core.http.JsonContent
import neton.core.http.ControllerWire
import neton.core.http.ControllerWireMetadata
import neton.core.http.HandlerArgs
import neton.core.http.HttpContext
import neton.core.http.HttpMethod
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteHandler
import neton.http.adapter.AuthenticationFailure
import neton.http.adapter.OpenApiProfile
import neton.http.adapter.assembleOpenApiRoutes
import neton.http.adapter.controllerOpenApiOperation
import neton.http.adapter.OpenApiResponse
import neton.http.adapter.OpenApiOperation
import kotlin.test.assertFails
import kotlin.test.assertTrue
import neton.http.adapter.mountRoutes
import neton.http.adapter.renderOpenApiDocument
import kotlin.test.Test
import kotlin.test.assertEquals

class OpenApiWireTest {
    @Serializable
    data class Reply(@SerialName("display_name") val name: String, val count: Int = 0)

    @Test fun explicitRawExceptionUsesItsOwnStatusAndMediaType() = runBlocking {
        val routes = listOf(get("/invalid") {
            throw neton.core.http.RawResponseException(422, """{"reason":"invalid"}""", "application/problem+json")
        })
        val mounted = mountRoutes(routes, emptySet(), emptyMap())
        val endpoint = mounted.single().endpoint
        assertFails { controllerOpenApiOperation(mounted.single(), "invalid") }
        val schema = buildJsonObject {
            put("type", "object")
            put("const", buildJsonObject { put("reason", "invalid") })
        }
        val error = OpenApiResponse("Invalid", mapOf("application/problem+json" to schema))
        val operation = OpenApiOperation(endpoint, "invalid", emptyList(), mapOf(422 to error))
        val doc = renderOpenApiDocument("Raw", "1", mounted, emptyMap(), listOf(operation), emptyMap())
        val responses = doc.getValue("paths").jsonObject.getValue("/invalid").jsonObject
            .getValue("get").jsonObject.getValue("responses").jsonObject
        assertEquals(setOf("422"), responses.keys)
        val server = startServer(routes)
        try {
            val client = RawClient(server.port)
            try {
                client.send(getRequest("/invalid"))
                val response = client.readResponse()
                val media = response.header("Content-Type")!!.substringBefore(';')
                val declared = responses.getValue(response.status.toString()).jsonObject.getValue("content")
                    .jsonObject.getValue(media).jsonObject.getValue("schema").jsonObject
                assertEquals(declared.getValue("const"), Json.parseToJsonElement(response.text))
            } finally { client.close() }
        } finally { server.stop() }
    }

    @Test fun committedRawAndFailedStreamDoNotAcquireAnEnvelope() = runBlocking {
        val codec = Json { encodeDefaults = true }
        val encoded = codec.encodeToString(Reply.serializer(), Reply("支付"))
        val ended = kotlinx.coroutines.CompletableDeferred<Unit>()
        val routes = listOf(
            get("/compact") { ctx ->
                ctx.response.contentType = "application/json"
                ctx.response.write(Json.encodeToString(Reply.serializer(), Reply("支付")).encodeToByteArray())
                null
            },
            get("/cancel") { ctx ->
                try {
                    ctx.response.stream {
                        writeChunk(encoded)
                        // Keep writing until the peer closes so the transport observes cancellation.
                        while (true) {
                            kotlinx.coroutines.delay(10)
                            writeChunk(encoded)
                        }
                    }
                } finally { ended.complete(Unit) }
                null
            },
            get("/raw") { ctx ->
                ctx.response.status = neton.core.http.HttpStatus.CREATED
                ctx.response.contentType = "application/json"
                ctx.response.write(encoded.encodeToByteArray())
                JsonContent("""{"unexpected":true}""")
            },
            get("/stream") { ctx ->
                ctx.response.contentType = "application/json"
                ctx.response.stream {
                    writeChunk(encoded)
                    error("after commit")
                }
                null
            }
        )
        val mounted = mountRoutes(routes, emptySet(), emptyMap())
        val raw = mounted.single { it.endpoint.pattern == "/raw" }
        assertTrue(assertFails { controllerOpenApiOperation(raw, "raw") }.message.orEmpty().contains("NETON_OPENAPI_METADATA"))
        val schema = neton.http.adapter.controllerJsonSchema(Reply.serializer().descriptor, output = true)
        val operation = OpenApiOperation(raw.endpoint, "raw", emptyList(),
            mapOf(201 to OpenApiResponse("Created", mapOf("application/json" to schema))))
        val exclusions = mounted.filterNot { it == raw }.associate { it.endpoint to "Independent codec or stream" }
        assertFails { renderOpenApiDocument("Raw", "1", mounted, emptyMap(), listOf(operation), emptyMap()) }
        val doc = renderOpenApiDocument("Raw", "1", mounted, emptyMap(), listOf(operation), exclusions)
        val paths = doc.getValue("paths").jsonObject
        assertEquals(setOf("/raw"), paths.keys)
        val responses = paths.getValue("/raw").jsonObject.getValue("get").jsonObject.getValue("responses").jsonObject
        assertEquals(setOf("201"), responses.keys)
        val server = startServer(routes)
        try {
            val client = RawClient(server.port)
            try {
                client.send(getRequest("/raw"))
                val actual = client.readResponse()
                assertEquals(201, actual.status)
                assertEquals("application/json", actual.header("Content-Type")?.substringBefore(';'))
                assertEquals(encoded, actual.text)
                assertEquals(schema.getValue("properties").jsonObject.keys, Json.parseToJsonElement(actual.text).jsonObject.keys)
                client.send(getRequest("/compact"))
                val compact = client.readResponse()
                assertEquals(200, compact.status)
                assertEquals(buildJsonObject { put("display_name", "支付") }, Json.parseToJsonElement(compact.text))
            } finally { client.close() }
            val failed = RawClient(server.port, receiveTimeoutSeconds = 3)
            try {
                failed.send(getRequest("/stream", "Connection: close\r\n"))
                assertEquals(200, failed.readHead().first)
                assertEquals(encoded, failed.nextChunk()?.decodeToString())
                val tail = failed.remainingUntilEof()
                assertTrue(tail.isEmpty() || tail == "0\r\n\r\n", tail)
            } finally { failed.close() }
            val cancelled = RawClient(server.port)
            try {
                cancelled.send(getRequest("/cancel"))
                assertEquals(200, cancelled.readHead().first)
                assertEquals(encoded, cancelled.nextChunk()?.decodeToString())
            } finally { cancelled.close() }
            neton.http.conformance.assertReleasedAfterDisconnect(
                { ended.isCompleted }, { server.adapter.inFlightRequests }, { server.adapter.reservedRequestBytes }
            )
        } finally { server.stop() }
    }

    @Test
    @OptIn(neton.core.annotations.InternalNetonApi::class)
    fun jsonEnvelopeAndMediaTypeMatchTheDocumentOverHttp1() = runBlocking {
        val responseCodec = Json { encodeDefaults = true }
        val route = RouteDefinition("/contract", HttpMethod.GET, object : RouteHandler, ControllerWireMetadata {
            private val serializer = Reply.serializer()
            override fun wireMetadata() =
                ControllerWire(emptyList(), null, null, null, serializer.descriptor, null)
            override suspend fun invoke(context: HttpContext, args: HandlerArgs): JsonContent =
                JsonContent(responseCodec.encodeToString(serializer, Reply("Neton")))
        }, allowAnonymous = true)
        val mounted = mountRoutes(listOf(route), emptySet(), emptyMap())
        val operation = controllerOpenApiOperation(mounted.single(), "contract.get")
        val document = renderOpenApiDocument("Contract", "1", mounted, emptyMap(), listOf(operation), emptyMap())
        val protected = route.copy(pattern = "/protected", allowAnonymous = false, requireAuth = true)
        val custom = protected.copy(pattern = "/challenge")
        val secured = listOf(protected, custom)
        val endpoints = mountRoutes(secured, emptySet(), emptyMap()).map { it.endpoint }
        val problem = buildJsonObject { put("type", "string"); put("const", "login required") }
        val profile = OpenApiProfile(neton.core.interfaces.ConfiguredRouteGroups(emptySet()),
            neton.core.interfaces.RouteGroupMounts(emptyMap()), neton.core.interfaces.RouteGroupSecurityConfigs(emptyMap()),
            securityEnabled = true,
            securitySchemes = mapOf("token" to buildJsonObject { put("type", "http"); put("scheme", "bearer") }),
            securityBindings = endpoints.associateWith { listOf(mapOf("token" to emptyList<String>())) },
            authenticationFailures = mapOf(endpoints.first { it.pattern == "/protected" } to AuthenticationFailure.Default,
                endpoints.first { it.pattern == "/challenge" } to AuthenticationFailure.Raw(403, "text/plain", problem)))
        fun responses(path: String, config: OpenApiProfile = profile) =
            assembleOpenApiRoutes("Contract", "1", secured, config).getValue("paths").jsonObject.getValue(path)
                .jsonObject.getValue("get").jsonObject.getValue("responses").jsonObject
        assertEquals(setOf("200", "401"), responses("/protected").keys)
        assertEquals(setOf("200", "403"), responses("/challenge").keys)
        assertEquals(setOf("200"), responses("/challenge", profile.copy(authenticationFailures = emptyMap())).keys)
        assertFails { responses("/protected", profile.copy(securityEnabled = false)) }
        assertFails { responses("/protected", profile.copy(authenticationFailures =
            endpoints.associateWith { AuthenticationFailure.Raw(200, "text/plain", problem) })) }
        assertFails { responses("/protected", profile.copy(authenticationFailures =
            endpoints.associateWith { AuthenticationFailure.Raw(401, "text/plain; charset=utf-8", problem) })) }
        assertFails { responses("/protected", profile.copy(securityBindings = emptyMap())) }
        val head = listOf(protected.copy(method = HttpMethod.HEAD))
        val headKey = mountRoutes(head, emptySet(), emptyMap()).single().endpoint
        val headProfile = profile.copy(securityBindings = mapOf(headKey to profile.securityBindings.values.first()),
            authenticationFailures = mapOf(headKey to AuthenticationFailure.Default))
        val headResponses = assembleOpenApiRoutes("Contract", "1", head, headProfile).getValue("paths").jsonObject
            .getValue("/protected").jsonObject.getValue("head").jsonObject.getValue("responses").jsonObject
        assertTrue("content" !in headResponses.getValue("401").jsonObject)
        val server = startServer(listOf(route, protected, custom), setup = {
            // Unrelated application JSON settings must not rewrite an explicitly bound response codec.
            bind(Json::class, Json { encodeDefaults = false; ignoreUnknownKeys = true })
            bind(neton.core.interfaces.SecurityConfiguration::class, neton.core.interfaces.SecurityConfiguration(
                isEnabled = true, authenticatorCount = 1, guardCount = 0,
                authenticationContext = neton.core.mock.MockAuthenticationContext(),
                defaultAuthenticator = object : neton.core.interfaces.Authenticator {
                    override val name = "absent"
                    override fun unauthenticatedResponse(context: neton.core.interfaces.RequestContext) =
                        if (context.path == "/challenge") neton.core.http.RawResponseException(403, "login required", "text/plain")
                        else null
                    override suspend fun authenticate(context: neton.core.interfaces.RequestContext) = null
                }
            ))
        })
        try {
            val denied = RawClient(server.port)
            try {
                denied.send(getRequest("/protected"))
                val rejection = denied.readResponse()
                assertEquals(401, rejection.status)
                assertEquals("application/json", rejection.header("Content-Type")?.substringBefore(';'))
                val error = Json.parseToJsonElement(rejection.text).jsonObject
                assertEquals(JsonPrimitive(neton.core.http.NetonErrorCode.AUTH_REQUIRED), error["code"])
                assertEquals(kotlinx.serialization.json.JsonNull, error["data"])
                assertTrue("display_name" !in rejection.text)
                val schema = responses("/protected").getValue(rejection.status.toString()).jsonObject
                    .getValue("content").jsonObject.getValue("application/json").jsonObject.getValue("schema").jsonObject
                val props = schema.getValue("properties").jsonObject
                assertEquals(error["code"], props.getValue("code").jsonObject["const"])
                assertTrue(props.keys.containsAll(error.keys))
                assertTrue(schema.getValue("required").jsonArray.all { it in error.keys.map(::JsonPrimitive) })
                denied.send(getRequest("/challenge"))
                val raw = denied.readResponse()
                assertEquals(403, raw.status)
                val media = raw.header("Content-Type")!!.substringBefore(';')
                val actual = responses("/challenge").getValue(raw.status.toString()).jsonObject
                    .getValue("content").jsonObject.getValue(media).jsonObject.getValue("schema").jsonObject
                assertEquals(JsonPrimitive(raw.text), actual["const"])
            } finally { denied.close() }
            val client = RawClient(server.port)
            try {
                client.send("GET /contract HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                val response = client.readResponse()
                assertEquals(200, response.status)
                assertEquals("application/json", response.header("Content-Type")?.substringBefore(';'))
                val payload = Json.parseToJsonElement(response.text).jsonObject
                val responses = document.getValue("paths").jsonObject.getValue("/contract").jsonObject
                    .getValue("get").jsonObject.getValue("responses").jsonObject
                val schema = responses.getValue(response.status.toString()).jsonObject.getValue("content").jsonObject
                    .getValue("application/json").jsonObject.getValue("schema").jsonObject
                assertEquals(payload.keys, schema.getValue("required").jsonArray.map { (it as JsonPrimitive).content }.toSet())
                assertEquals(
                    buildJsonObject { put("display_name", "Neton"); put("count", 0) },
                    payload["data"],
                )
                val data = schema.getValue("properties").jsonObject.getValue("data").jsonObject
                assertEquals(setOf("display_name", "count"),
                    data.getValue("required").jsonArray.map { (it as JsonPrimitive).content }.toSet())
                val fields = data.getValue("properties").jsonObject
                assertEquals(JsonPrimitive("string"), fields.getValue("display_name").jsonObject["type"])
                assertEquals(JsonPrimitive("integer"), fields.getValue("count").jsonObject["type"])
            } finally {
                client.close()
            }
        } finally {
            server.stop()
        }
    }
}

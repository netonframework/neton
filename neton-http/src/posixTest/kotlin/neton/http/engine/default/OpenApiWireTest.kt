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
        val server = startServer(listOf(route, protected), setup = {
            // Unrelated application JSON settings must not rewrite an explicitly bound response codec.
            bind(Json::class, Json { encodeDefaults = false; ignoreUnknownKeys = true })
            bind(neton.core.interfaces.SecurityConfiguration::class, neton.core.interfaces.SecurityConfiguration(
                isEnabled = true, authenticatorCount = 1, guardCount = 0,
                authenticationContext = neton.core.mock.MockAuthenticationContext(),
                defaultAuthenticator = object : neton.core.interfaces.Authenticator {
                    override val name = "absent"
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

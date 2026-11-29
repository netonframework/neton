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
import neton.http.adapter.mountRoutes
import neton.http.adapter.renderOpenApiDocument
import kotlin.test.Test
import kotlin.test.assertEquals

class OpenApiWireTest {
    @Serializable
    data class Reply(@SerialName("display_name") val name: String, val count: Int = 0)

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
        val server = startServer(listOf(route))
        try {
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

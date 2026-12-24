@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, neton.core.annotations.InternalNetonApi::class)

package neton.http.engine.default

import kotlinx.coroutines.runBlocking
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import neton.core.component.NetonContext
import neton.core.interfaces.ConfiguredRouteGroups
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteGroupMounts
import neton.core.interfaces.RouteGroupSecurityConfigs
import neton.core.module.ContractRouteContributor
import neton.core.module.ModuleInitializer
import neton.http.adapter.OpenApiProfile
import neton.http.adapter.assembleOpenApi
import neton.http.adapter.assembleOpenApiRoutes
import neton.http.adapter.contractRoutes
import neton.http.adapter.controllerOpenApiOperation
import neton.http.adapter.mountRoutes
import neton.http.adapter.renderOpenApiDocument
import neton.routing.getJson
import fixture.billing.ReceiptView
import neton.module.billing.generated.BillingModuleManifest
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.system
import kotlin.test.Test
import kotlin.test.assertEquals

class GeneratedOpenApiWireTest {
    @Test fun generatedConflictReportsBothLocationsWithoutPublishingThem() {
        val routes = contractRoutes(listOf(BillingModuleManifest)).filter { it.pattern == "/billing" }
        val mounted = mountRoutes(routes, emptySet(), emptyMap())
        assertEquals(2, mounted.size)
        val operations = mounted.map { controllerOpenApiOperation(it, "collision") }
        val message = kotlin.test.assertFails {
            renderOpenApiDocument("Billing", "1", mounted, emptyMap(), operations, emptyMap())
        }.message.orEmpty()
        kotlin.test.assertContains(message, "NETON_OPENAPI_OPERATION_ID")
        val sources = routes.map { (it.handler as neton.core.http.ControllerWireSource).sourceLocation() }
        assertEquals(2, sources.distinct().size)
        for (source in sources) {
            kotlin.test.assertTrue(Regex("""\([^/\\]+\.kt:[1-9][0-9]*\)""").matches(source))
            kotlin.test.assertContains(message, source)
        }
    }

    @Test
    fun generatedAndTypedGetShareContractAndResponse() = runBlocking {
        val profile = OpenApiProfile(ConfiguredRouteGroups(emptySet()), RouteGroupMounts(emptyMap()),
            RouteGroupSecurityConfigs(emptyMap()), securityEnabled = false)
        val typed = mutableListOf<RouteDefinition>()
        val engine = object : RequestEngine {
            override fun registerRoute(route: RouteDefinition) { typed += route }
            override fun getRoutes() = typed.toList()
        }
        engine.getJson("/billing", ReceiptView.serializer()) { ReceiptView("latest") }
        engine.getJson("/billing/{id}", "id", ReceiptView.serializer()) { ReceiptView(it) }
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            engine.getJson("/billing/{id}", "other", ReceiptView.serializer()) { ReceiptView(it) }
        }
        val names = mutableListOf("region", "id")
        engine.getJson("/billing/region/{region}/{id}", names, ReceiptView.serializer()) {
            ReceiptView(it.getValue("region") + "/" + it.getValue("id"))
        }
        names.clear()
        for (invalid in listOf(names, listOf("id", "region"), listOf("region"), listOf("id", "id"))) {
            kotlin.test.assertFailsWith<IllegalArgumentException> {
                engine.getJson("/billing/region/{region}/{id}", invalid, ReceiptView.serializer()) { error("registration") }
            }
        }
        val generated = contractRoutes(listOf(BillingModuleManifest)).filter {
            it.pattern.trimEnd('/') in setOf("/billing", "/billing/{id}", "/billing/region/{region}/{id}") && it.method == neton.core.http.HttpMethod.GET
        }
        assertEquals(3, generated.size)
        assertEquals(assembleOpenApiRoutes("Billing", "1", generated, profile),
            assembleOpenApiRoutes("Billing", "1", typed, profile))
        val server = startServer(typed)
        try {
            val regional = RawClient(server.port)
            try {
                regional.send("GET /billing/region/eu/25?id=other HTTP/1.1\r\nHost: localhost\r\n\r\n")
                val data = Json.parseToJsonElement(regional.readResponse().text).jsonObject.field("data")
                assertEquals(JsonPrimitive("eu/25"), data["receipt_id"])
            } finally {
                regional.close()
            }
            val pathClient = RawClient(server.port)
            try {
                pathClient.send("GET /billing/abc HTTP/1.1\r\nHost: localhost\r\n\r\n")
                val data = Json.parseToJsonElement(pathClient.readResponse().text).jsonObject.field("data")
                assertEquals(JsonPrimitive("abc"), data["receipt_id"])
            } finally {
                pathClient.close()
            }
            val client = RawClient(server.port)
            try {
                client.send("GET /billing HTTP/1.1\r\nHost: localhost\r\n\r\n")
                val response = client.readResponse()
                assertEquals(200, response.status)
                val data = Json.parseToJsonElement(response.text).jsonObject.field("data")
                assertEquals(JsonPrimitive("latest"), data["receipt_id"])
                assertEquals(JsonPrimitive(0), data["count"])
            } finally {
                client.close()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun generatedCrossModuleContractAgreesWithTheLiveRequestValidatorAndCodec() = runBlocking {
        val registered = mutableListOf<RouteDefinition>()
        BillingModuleManifest.initialize(NetonContext(emptyArray()).apply {
            bind(RequestEngine::class, object : RequestEngine {
                override fun registerRoute(route: RouteDefinition) { registered += route }
                override fun getRoutes() = registered.toList()
            })
        })
        val buildOnly = object : ModuleInitializer, ContractRouteContributor by BillingModuleManifest {
            override val moduleId = BillingModuleManifest.moduleId
            override fun initialize(ctx: NetonContext) = error("must not start a runtime module for export")
        }
        val document = assembleOpenApi("Billing", "1", listOf(buildOnly), OpenApiProfile(
            ConfiguredRouteGroups(emptySet()), RouteGroupMounts(emptyMap()), RouteGroupSecurityConfigs(emptyMap()),
            securityEnabled = false,
        ))
        assertEquals(registered.map { it.method to it.pattern }.sortedBy { it.second },
            contractRoutes(listOf(buildOnly)).map { it.method to it.pattern }.sortedBy { it.second })
        val post = document.field("paths").field("/billing").field("post")
        kotlin.test.assertFalse(document.toString().contains(".kt:"))
        val rejected = post.field("responses").field("400").field("content").field("application/json")
            .field("schema").field("properties").field("code")
        assertEquals(Json.parseToJsonElement("[10100,10102,10105]"), rejected["enum"])
        val request = post.field("requestBody").field("content").field("application/json").field("schema")
        assertEquals(JsonPrimitive(1), request.field("properties").field("count")["minimum"])
        assertEquals(JsonPrimitive(Int.MAX_VALUE), request.field("properties").field("count")["maximum"])
        assertEquals(Json.parseToJsonElement("""["count"]"""), request["required"])
        val response = post.field("responses").field("200").field("content").field("application/json").field("schema")
        assertEquals(JsonPrimitive("string"), response.field("properties").field("data")
            .field("properties").field("receipt_id")["type"])

        val page = document.field("paths").field("/billing/history/page").field("get")
            .field("responses").field("200").field("content").field("application/json").field("schema")
            .field("properties").field("data").field("properties")
        assertEquals(JsonPrimitive("string"), page.field("next_id")["type"])
        kotlin.test.assertFalse("localTrace" in page)
        assertEquals(JsonPrimitive("array"), page.field("rows")["type"])
        val value = page.field("byId").field("additionalProperties")
        assertEquals(Json.parseToJsonElement("""["object","null"]"""), value["type"])
        assertEquals(JsonPrimitive("string"), value.field("properties").field("receipt_id")["type"])
        val group = page.field("groups").field("items")
        assertEquals(JsonPrimitive("array"), group["type"])
        assertEquals(Json.parseToJsonElement("""["object","null"]"""), group.field("items")["type"])
        val server = startServer(registered)
        try {
            for ((query, status) in listOf("ref_id=9007199254740993" to 200, "ref_id=x" to 400, "ref=1" to 400)) {
                val client = RawClient(server.port)
                try {
                    client.send("GET /billing/history/page?$query HTTP/1.1\r\nHost: localhost\r\n\r\n")
                    val received = client.readResponse()
                    assertEquals(status, received.status, received.text)
                    if (status == 200) {
                        val data = Json.parseToJsonElement(received.text).jsonObject.field("data")
                        assertEquals(Json.parseToJsonElement("""{"hit":{"receipt_id":"9007199254740993","count":0},"miss":null}"""), data["byId"])
                        assertEquals(JsonPrimitive("9007199254740993"), data["next_id"])
                        kotlin.test.assertFalse("localTrace" in data)
                        assertEquals(Json.parseToJsonElement("[[null],[]]"), data["groups"])
                        assertEquals(Json.parseToJsonElement("""[{"receipt_id":"9007199254740993","count":0},null]"""), data["rows"])
                    }
                } finally {
                    client.close()
                }
            }
            getenv("NETON_OPENAPI_EXTERNAL_DIR")?.toKString()?.let { directory ->
                write("$directory/openapi.json", document.toString())
                write("$directory/port", server.port.toString())
                assertEquals(0, system("python3 \"\$NETON_OPENAPI_EXTERNAL_HARNESS\""))
            }
            val client = RawClient(server.port)
            try {
                client.send("POST /billing HTTP/1.1\r\nHost: localhost\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n\r\n{}")
                val media = client.readResponse()
                assertEquals(400, media.status)
                assertEquals("application/json", media.header("Content-Type")?.substringBefore(';'))
                assertEquals(JsonPrimitive(10102), Json.parseToJsonElement(media.text).jsonObject["code"])
                for ((body, count) in listOf(
                    "{}" to null, """{"count":null}""" to null, """{"count":0}""" to null,
                    """{"count":2147483648}""" to null, """{"count":1}""" to 1,
                    """{"count":2147483647}""" to Int.MAX_VALUE,
                )) {
                    client.send("POST /billing HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${body.length}\r\n\r\n$body")
                    val received = client.readResponse()
                    assertEquals(if (count == null) 400 else 200, received.status, body)
                    assertEquals("application/json", received.header("Content-Type")?.substringBefore(';'))
                    if (count == null) {
                        val code = if (body == """{"count":0}""") 10100 else 10105
                        assertEquals(JsonPrimitive(code), Json.parseToJsonElement(received.text).jsonObject["code"], body)
                    }
                    if (count != null) {
                        val data = Json.parseToJsonElement(received.text).jsonObject.field("data")
                        assertEquals(JsonPrimitive("new"), data["receipt_id"])
                        assertEquals(JsonPrimitive(count), data["count"])
                    }
                }
            } finally {
                client.close()
            }
        } finally {
            server.stop()
        }
    }

    private fun kotlinx.serialization.json.JsonObject.field(name: String) = getValue(name).jsonObject

    private fun write(path: String, value: String) {
        val file = checkNotNull(fopen(path, "w")) { "Cannot write external contract fixture" }
        try {
            check(fputs(value, file) >= 0)
        } finally {
            check(fclose(file) == 0)
        }
    }
}

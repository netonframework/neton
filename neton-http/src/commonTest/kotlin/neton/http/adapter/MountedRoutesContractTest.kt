package neton.http.adapter

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import neton.core.component.NetonContext
import neton.core.http.HandlerArgs
import neton.core.http.HttpContext
import neton.core.http.HttpMethod
import neton.core.http.adapter.HttpServerConfig
import neton.core.interfaces.ConfiguredRouteGroups
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteDefinition
import neton.core.interfaces.RouteGroupMounts
import neton.core.interfaces.RouteGroupSecurityConfig
import neton.core.interfaces.RouteHandler
import neton.http.RouteAuthentication
import neton.http.routeAuthentication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MountedRoutesContractTest {
    @Test
    fun mountedPathsUseDispatcherRulesAndDoNotInvokeHandlers() = runBlocking {
        var calls = 0
        val route = route("/item/{id}", "example.member.ItemController", object : RouteHandler {
            override suspend fun invoke(context: HttpContext, args: HandlerArgs): Any? {
                calls++
                return args.first("id")
            }
        })
        val groups = setOf("member")
        val mounts = mapOf("member" to "/service//v1/")
        val mounted = mountRoutes(listOf(route), groups, mounts).single()
        assertEquals("/service/v1/item/{id}", mounted.endpoint.pattern)
        assertEquals("member", mounted.endpoint.group)
        assertEquals("/item/{id}", mounted.endpoint.routePattern)
        assertEquals(0, calls)
        val schema = buildJsonObject { put("type", "string") }
        val operation = OpenApiOperation(
            mounted.endpoint, "item.get",
            listOf(OpenApiParameter(OpenApiParameterLocation.PATH, "id", true, schema)),
            mapOf(200 to OpenApiResponse("OK", mapOf("application/json" to openApiSuccessEnvelope(schema)))),
        )
        val document = renderOpenApiDocument("Items", "1", listOf(mounted), emptyMap(), listOf(operation), emptyMap())
        assertEquals(JsonPrimitive("3.2.1"), document["openapi"])
        assertEquals(0, calls)

        val dispatcher = BufferedHttpDispatcher(HttpServerConfig(port = 0))
        dispatcher.bind(NetonContext(emptyArray()).apply {
            bind(ConfiguredRouteGroups::class, ConfiguredRouteGroups(groups))
            bind(RouteGroupMounts::class, RouteGroupMounts(mounts))
            bind(RequestEngine::class, object : RequestEngine {
                override fun registerRoute(route: RouteDefinition) = error("not a mutable registry")
                override fun getRoutes() = listOf(route)
            })
        })
        val response = dispatcher.dispatch(
            BufferedHttpRequest("GET", "/service/v1/item/42", "id=99", emptyMap(), ByteArray(0)),
        )
        assertEquals(200, response.status)
        assertContains(response.body.decodeToString(), "\"data\":\"42\"")
        val body = Json.parseToJsonElement(response.body.decodeToString()).jsonObject
        val responseSchema = document.field("paths").field(mounted.endpoint.pattern).field("get")
            .field("responses").field(response.status.toString()).field("content").field("application/json").field("schema")
        assertEquals(body.keys, responseSchema.getValue("required").jsonArray.map { it as JsonPrimitive }.map { it.content }.toSet())
        assertEquals(body["code"], responseSchema.field("properties").field("code")["const"])
        assertEquals(body["message"], responseSchema.field("properties").field("message")["const"])
        assertEquals(JsonPrimitive("string"), responseSchema.field("properties").field("data")["type"])
        assertEquals(1, calls)
    }

    @Test
    fun conflictsAreCheckedAfterMountingWithoutConfusingStaticParameterAndTailRoutes() {
        val first = route("/items/{first}", "example.admin.First")
        val second = route("/items/{second}", "example.member.Second")
        val groups = setOf("admin", "member")
        val mounts = groups.associateWith { "/api" }
        val conflict = assertFailsWith<IllegalArgumentException> {
            requireUnambiguousMountedRoutes(mountRoutes(listOf(first, second), groups, mounts))
        }
        assertContains(conflict.message.orEmpty(), "NETON_OPENAPI_MOUNT_CONFLICT")
        assertContains(conflict.message.orEmpty(), "example.admin.First")
        assertContains(conflict.message.orEmpty(), "example.member.Second")
        requireUnambiguousMountedRoutes(mountRoutes(
            listOf(first, second.copy(pattern = "/items/list"), second.copy(pattern = "/items/{tail...}")),
            groups,
            mounts,
        ))
    }

    @Test
    fun authenticationDistinguishesGroupWhitelistFromTheMountedUrl() {
        val route = route("/item/{id}", "example.member.ItemController").copy(permission = "item:read")
        val whitelisted = RouteGroupSecurityConfig(true, setOf(route.pattern))
        assertEquals(RouteAuthentication.ANONYMOUS_ALLOWED, routeAuthentication(route, whitelisted))
        assertEquals(RouteAuthentication.REQUIRED, routeAuthentication(route, whitelisted.copy(
            allowAnonymous = setOf("/member/item/{id}"),
        )))
        assertEquals(RouteAuthentication.REQUIRED, routeAuthentication(route, null))
        assertEquals(RouteAuthentication.AUTHENTICATE_IF_CONFIGURED, routeAuthentication(route.copy(permission = null), null))
    }

    @Test
    fun protectedRoutesRequireAnExplicitMappingAndMissingRoutesCannotDisappear() {
        val route = route("/item", "example.member.ItemController").copy(permission = "item:read")
        val mounted = mountRoutes(listOf(route), setOf("member"), emptyMap())
        val endpoint = mounted.single().endpoint
        val operation = OpenApiOperation(endpoint, "item.get", emptyList(), mapOf(204 to OpenApiResponse("No content")))
        assertContains(assertFailsWith<IllegalArgumentException> {
            renderOpenApiDocument("Items", "1", mounted, emptyMap(), emptyList(), emptyMap())
        }.message.orEmpty(), "NETON_OPENAPI_COVERAGE")
        assertContains(assertFailsWith<IllegalArgumentException> {
            renderOpenApiDocument("Items", "1", mounted, emptyMap(), listOf(operation), emptyMap())
        }.message.orEmpty(), "NETON_OPENAPI_SECURITY")
        val cookie = buildJsonObject { put("type", "apiKey"); put("in", "cookie"); put("name", "session") }
        val mapped = operation.copy(securityAlternatives = listOf(mapOf("sessionCookie" to emptyList())))
        val document = renderOpenApiDocument("Items", "1", mounted, emptyMap(), listOf(mapped), emptyMap(),
            securitySchemes = mapOf("sessionCookie" to cookie))
        assertEquals(JsonArray(listOf(buildJsonObject { put("sessionCookie", JsonArray(emptyList())) })),
            document.field("paths").field(endpoint.pattern).field("get")["security"])
        assertEquals(false, document.toString().contains("item:read"))
    }

    @Test
    fun alternativeCredentialsAndAnonymousFallbackKeepTheirGrouping() {
        val apiKey = buildJsonObject { put("type", "apiKey"); put("in", "header"); put("name", "X-Key") }
        val cookie = buildJsonObject { put("type", "apiKey"); put("in", "cookie"); put("name", "sid") }
        val bearer = buildJsonObject { put("type", "http"); put("scheme", "bearer") }
        val schemes = mapOf("key" to apiKey, "session" to cookie, "token" to bearer)
        val required = listOf(
            buildJsonObject { put("key", JsonArray(emptyList())); put("session", JsonArray(emptyList())) },
            buildJsonObject { put("token", JsonArray(emptyList())) },
        )
        for (requiresAuth in listOf(true, false)) {
            val route = route("/item", "Item").copy(requireAuth = requiresAuth)
            val mounted = mountRoutes(listOf(route), emptySet(), emptyMap())
            val operation = OpenApiOperation(mounted.single().endpoint, "item", emptyList(),
                mapOf(204 to OpenApiResponse("No content")),
                securityAlternatives = listOf(mapOf("key" to emptyList(), "session" to emptyList()), mapOf("token" to emptyList())))
            val document = renderOpenApiDocument("Items", "1", mounted, emptyMap(), listOf(operation), emptyMap(), schemes)
            val get = document.field("paths").field("/item").field("get")
            val expected = if (requiresAuth) required else listOf(buildJsonObject {}) + required
            assertEquals(JsonArray(expected), get["security"])
            assertEquals(false, "parameters" in get)
        }
    }

    @Test
    fun localRecursiveSchemaIsPreservedWithoutResolvingExternalReferences() {
        val local = buildJsonObject { put("\$ref", "#/components/schemas/Node") }
        val node = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { put("next", local) })
        }
        val document = renderOpenApiDocument("Tree", "1", emptyList(), emptyMap(), emptyList(), emptyMap(),
            schemas = mapOf("Node" to node))
        assertEquals(node, document.field("components").field("schemas")["Node"])
        val external = buildJsonObject { put("\$ref", "https://example.invalid/tree") }
        assertContains(assertFailsWith<IllegalArgumentException> {
            renderOpenApiDocument("Tree", "1", emptyList(), emptyMap(), emptyList(), emptyMap(),
                schemas = mapOf("Node" to external))
        }.message.orEmpty(), "NETON_OPENAPI_REFERENCE")
    }

    private fun kotlinx.serialization.json.JsonObject.field(key: String) = getValue(key).jsonObject

    private fun route(
        pattern: String,
        controller: String,
        handler: RouteHandler = object : RouteHandler {
            override suspend fun invoke(context: HttpContext, args: HandlerArgs): Any? = error("must not run")
        },
    ) = RouteDefinition(pattern, HttpMethod.GET, handler, controllerClass = controller)
}

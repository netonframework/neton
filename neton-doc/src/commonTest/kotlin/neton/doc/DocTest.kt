@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package neton.doc

import kotlin.test.*
import kotlinx.serialization.json.*
import neton.core.component.NetonContext
import neton.core.http.*
import neton.core.interfaces.*
import neton.core.module.*
import neton.http.adapter.*

class DocTest {
    private val empty = ControllerDocumentation("", "", "", emptyList(), "", null, false,
        emptyList(), emptyMap(), emptyList())
    private val profile = OpenApiProfile(ConfiguredRouteGroups(setOf("shop")), RouteGroupMounts(mapOf("shop" to "/v1")),
        RouteGroupSecurityConfigs(emptyMap()), false)

    private fun module(
        path: String = "/orders", docs: ControllerDocumentation = empty,
        params: List<ControllerWireParameter> = emptyList(), group: String? = null,
    ) = object : ModuleInitializer, ContractRouteContributor {
        override val moduleId = path
        override fun initialize(ctx: NetonContext) = error("must not start")
        override fun registerContractRoutes(engine: RequestEngine) {
            val handler = object : RouteHandler, ControllerWireV2 {
                override fun wireMetadata() = ControllerWire(params, null, null, null, null, null)
                override fun documentation() = docs
                override suspend fun invoke(context: HttpContext, args: HandlerArgs) = error("must not execute")
            }
            engine.registerRoute(RouteDefinition(path, HttpMethod.GET, handler, routeGroup = group))
        }
    }

    private fun export(vararg modules: ModuleInitializer) = exportDoc(modules.toList(), profile) {
        title = "Shop"
        version = "1"
    }

    @Test fun sharesMountedRendererAndExcludesHiddenWithoutLeakingReasons() {
        val modules = listOf(module(group = "shop"), module("/health", empty.copy(hidden = "private")))
        val result = export(*modules.toTypedArray())
        assertEquals(assembleOpenApi("Shop", "1", modules, profile), result.document)
        assertEquals(setOf("/v1/orders"), result.document.getValue("paths").jsonObject.keys)
        assertEquals(2, result.coverage.size)
        assertContains(result.coverage.toString(), "private")
        assertFalse(result.document.toString().contains("private"))
    }

    @Test fun reservedPathsIncludeAssetsAndDynamicMatches() {
        assertEquals(setOf("/docs", "/docs/scalar.js", "/openapi.json"), DocConfig().paths())
        for (path in listOf("/docs", "/docs/{asset}", "/openapi.json", "/{name}")) {
            assertFailsWith<IllegalArgumentException> { export(module(path, empty.copy(hidden = "internal"))) }
        }
        assertFails { DocConfig().apply { scalar { path = "/openapi.json" } }.paths() }
        assertFails { DocConfig().apply { openApi { path = "//example.org" } }.paths() }
    }

    @Test fun explicitIdCollisionAndUnprovenStatusFailClosed() {
        val duplicate = empty.copy(id = "lookup")
        assertFails { export(module("/a", duplicate), module("/b", duplicate)) }
        for (code in listOf(400, 404, 500)) {
            assertFails { export(module(docs = empty.copy(responses = listOf(WireResponseInfo(code, "error", null))))) }
        }
        assertFails { exportDoc(listOf(module()), profile.copy(securityEnabled = true)) { title = "A"; version = "1" } }
        assertFails { exportDoc(listOf(module()), profile) {} }
        assertFails { export(module(docs = empty.copy(description = "<script>alert(1)</script>"))) }
    }

    @Test fun collectionsAndUnknownDefaults() {
        val param = ControllerWireParameter("QUERY", "ids", "kotlin.collections.List", false, false)
        val docs = empty.copy(parameters = listOf(WireParameterInfo(WireFieldInfo("Orders", ""), "kotlin.Int", null)))
        val result = export(module(docs = docs, params = listOf(param)))
        val query = result.document.getValue("paths").jsonObject.getValue("/orders").jsonObject.getValue("get")
            .jsonObject.getValue("parameters").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), query["explode"])
        assertEquals(JsonPrimitive("array"), query.getValue("schema").jsonObject["type"])
        assertFails { export(module(docs = docs, params = listOf(param.copy(hasDefault = true)))) }
    }
}

@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package neton.doc

import kotlin.test.*
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.builtins.MapSerializer
import neton.routing.group
import neton.routing.getJson
import neton.routing.get
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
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
        wire: ControllerWire = ControllerWire(params, null, null, null, null, null),
    ) = object : ModuleInitializer, ContractRouteContributor {
        override val moduleId = path
        override fun initialize(ctx: NetonContext) = error("must not start")
        override fun registerContractRoutes(engine: RequestEngine) {
            val handler = object : RouteHandler, ControllerWireV2 {
                override fun wireMetadata() = wire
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

    @Test fun requiredCookieCanRejectButAbsentHeadersAndOptionalCookiesCannot() {
        val docs = empty.copy(
            parameters = listOf(WireParameterInfo(WireFieldInfo("", ""), null, null)),
            responses = listOf(WireResponseInfo(400, "missing view", null)),
        )
        val cookie = ControllerWireParameter("COOKIE", "view", "kotlin.String", false, false)
        val response = export(module(docs = docs, params = listOf(cookie))).document
            .getValue("paths").jsonObject.getValue("/orders").jsonObject.getValue("get").jsonObject
        assertTrue("400" in response.getValue("responses").jsonObject)
        for (invalid in listOf(cookie.copy(nullable = true), cookie.copy(source = "HEADER"))) {
            assertContains(assertFails { export(module(docs = docs, params = listOf(invalid))) }.message.orEmpty(),
                "NETON_DOC_UNVERIFIED")
        }
        assertContains(assertFails {
            export(module(docs = docs, params = listOf(cookie.copy(hasDefault = true))))
        }.message.orEmpty(), "NETON_OPENAPI_BINDING")
    }

    @Test fun emptyAndFullyExcludedHaveDifferentCoverage() {
        val emptyExport = export()
        val hidden = export(module(docs = empty.copy(hidden = "operational")))
        assertEquals(emptyExport.document, hidden.document)
        assertTrue(emptyExport.coverage.isEmpty())
        assertEquals(JsonPrimitive("operational"), hidden.coverage.single().jsonObject["excluded"])
        assertFalse(hidden.document.toString().contains("operational"))
    }

    @Test fun registryRejectsMissingMetadataDuplicateIdsAndMountedConflicts() {
        val missing = object : ModuleInitializer {
            override val moduleId = "missing"
            override fun initialize(ctx: NetonContext) = error("must not start")
        }
        assertContains(assertFails { export(missing) }.message.orEmpty(), "NETON_OPENAPI_MODULE_METADATA")
        assertContains(assertFails { export(module(), module()) }.message.orEmpty(), "NETON_OPENAPI_MODULE_DUPLICATE")
        assertFailsWith<IllegalArgumentException> {
            export(module("/orders/{id}", group = "shop"), module("/v1/orders/{other}"))
        }
    }

    @Test fun stableIdsSurviveDocumentationChangesAndModuleReordering() {
        val first = export(module("/a"), module("/b"))
        val reordered = export(module("/b"), module("/a"))
        assertEquals(first.document.toString(), reordered.document.toString())
        val edit = export(module("/a", empty.copy(summary = "新说明")), module("/b"))
        fun operation(doc: DocExport) = doc.document.getValue("paths").jsonObject
            .getValue("/a").jsonObject.getValue("get").jsonObject
        assertEquals(operation(first).getValue("operationId"), operation(edit).getValue("operationId"))
        assertEquals(JsonPrimitive("新说明"), operation(edit)["summary"])
    }

    @Test fun validatorConstraintsDoNotLeakAcrossUsesOfTheSameDescriptor() {
        val descriptor = buildClassSerialDescriptor("Invoice") {
            element<Int>("count")
            element<String?>("note", isOptional = true)
        }
        val plain = ControllerWire(emptyList(), descriptor, null, null, descriptor, null)
        val checked = plain.copy(requestValidator = "positive",
            requestBounds = listOf(ControllerWireBound("count", true, 1L)))
        val routes = export(module("/plain", wire = plain), module("/checked", wire = checked))
            .document.getValue("paths").jsonObject
        fun JsonObject.field(name: String) = getValue(name).jsonObject
        fun JsonObject.schema() = field("content").field("application/json").field("schema")
        for (path in listOf("/plain", "/checked")) {
            val get = routes.field(path).field("get")
            val request = get.field("requestBody").schema()
            val response = get.field("responses").field("200").schema().field("properties").field("data")
            fun JsonObject.minimum() = field("properties").field("count").getValue("minimum").jsonPrimitive.int
            assertEquals(if (path == "/checked") 1 else Int.MIN_VALUE, request.minimum())
            assertEquals(Int.MIN_VALUE, response.minimum())
            assertFalse(JsonPrimitive("note") in request.getValue("required").jsonArray)
            assertTrue(JsonPrimitive("note") in response.getValue("required").jsonArray)
        }
        assertContains(assertFails { export(module(wire = checked.copy(requestBounds = null))) }
            .message.orEmpty(), "NETON_OPENAPI_VALIDATOR")
    }

    @Test fun groupedJsonUsesTheMountedControllerContract() {
        val codec = MapSerializer(String.serializer(), ListSerializer(Long.serializer()))
        val dsl = object : ModuleInitializer, ContractRouteContributor {
            override val moduleId = "shop"
            override fun initialize(ctx: NetonContext) = error("must not start")
            override fun registerContractRoutes(engine: RequestEngine) {
                engine.group("shop") {
                    group("billing") {
                        val labels = mutableListOf(" Payment ", "", "Receipt", "Payment")
                        getJson("/orders", codec, tags = labels) { error("must not execute") }
                        labels.clear()
                    }
                }
            }
        }
        val controller = module("/shop/billing/orders", group = "shop",
            docs = empty.copy(tags = listOf("Payment", "Receipt")),
            wire = ControllerWire(emptyList(), null, null, null, codec.descriptor, null))
        val actual = export(dsl).document
        assertEquals(export(controller).document, actual)
        assertContains(actual.toString(), "/v1/shop/billing/orders")
        val invalid = MapSerializer(Int.serializer(), String.serializer())
        val failure = assertFails {
            export(module(wire = ControllerWire(emptyList(), null, null, null, invalid.descriptor, null)))
        }
        assertContains(failure.message.orEmpty(), "NETON_OPENAPI_CODEC")
    }

    @Test fun mountedImplicitIdAndExplicitIdReportBothRoutes() {
        val mounted = module("/orders", group = "shop")
        val id = export(mounted).document.getValue("paths").jsonObject.getValue("/v1/orders")
            .jsonObject.getValue("get").jsonObject.getValue("operationId").jsonPrimitive.content
        val explicit = module("/lookup", empty.copy(id = id))
        for (modules in listOf(listOf(mounted, explicit), listOf(explicit, mounted))) {
            val error = assertFails { export(*modules.toTypedArray()) }.message.orEmpty()
            for (part in listOf("NETON_OPENAPI_OPERATION_ID", id, "GET /lookup", "GET /v1/orders", "group=shop"))
                assertContains(error, part)
        }
    }

    @Test fun tagDescriptionConflictsReportMountedOrigins() {
        val docs = empty.copy(tags = listOf("Payment", "Receipt"), tagDescription = "Payment operations")
        val first = module("/orders", docs, group = "shop")
        val second = module("/receipts", docs)
        val result = export(first, second).document
        assertEquals(1, result.getValue("tags").jsonArray.size)
        assertEquals(result, export(second, first).document)
        val conflict = module("/receipts", docs.copy(tagDescription = "Other"))
        val error = assertFails { export(first, conflict) }.message.orEmpty()
        assertContains(error, "NETON_DOC_TAG_CONFLICT: Payment")
        assertContains(error, "GET /v1/orders")
        assertContains(error, "GET /receipts")
    }

    @Test fun typedGetSharesControllerSchemaAndDynamicRoutesReportGaps() {
        val codec = ListSerializer(Long.serializer())
        fun dsl(dynamic: Boolean) = object : ModuleInitializer, ContractRouteContributor {
            override val moduleId = "shop"
            override fun initialize(ctx: NetonContext) = error("must not start")
            override fun registerContractRoutes(engine: RequestEngine) {
                if (dynamic) engine.get("/orders") { error("must not execute") }
                else engine.getJson("/orders", codec) { error("must not execute") }
            }
        }
        val controller = module(wire = ControllerWire(emptyList(), null, null, null, codec.descriptor, null))
        assertEquals(export(controller).document, export(dsl(false)).document)
        assertContains(assertFails { export(dsl(true)) }.message.orEmpty(), "NETON_OPENAPI_METADATA")
    }

    @Test fun collectionsAndUnknownDefaults() {
        val param = ControllerWireParameter("QUERY", "ids", "kotlin.collections.List", false, false)
        val docs = empty.copy(parameters = listOf(WireParameterInfo(WireFieldInfo("Orders", ""), "kotlin.Int", null)))
        val result = export(module(docs = docs, params = listOf(param)))
        val query = result.document.getValue("paths").jsonObject.getValue("/orders").jsonObject.getValue("get")
            .jsonObject.getValue("parameters").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), query["explode"])
        assertEquals(JsonPrimitive("array"), query.getValue("schema").jsonObject["type"])
        val items = query.getValue("schema").jsonObject.getValue("items").jsonObject
        assertEquals(Int.MIN_VALUE, items.getValue("minimum").jsonPrimitive.int)
        assertEquals(Int.MAX_VALUE, items.getValue("maximum").jsonPrimitive.int)
        assertFails { export(module(docs = docs, params = listOf(param.copy(hasDefault = true)))) }
    }
}

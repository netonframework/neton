@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package fixture

import neton.database.annotations.Id
import neton.database.annotations.Table
import neton.application.generated.GeneratedApplicationModules
import neton.core.component.NetonContext
import neton.core.http.ControllerWireMetadata
import neton.core.http.ControllerWireBound
import neton.core.interfaces.RequestEngine
import neton.core.interfaces.RouteDefinition

@Table("gate_anchor")
data class Anchor(@Id val id: Long = 0, val label: String = "anchor")

fun main() {
    // Generated symbol must be resolvable by the actual Native compiler/linker.
    check(AnchorTable.toString().isNotEmpty())
    check(GeneratedApplicationModules.modules.map { it.moduleId } == listOf("billing", "catalog"))
    check(GeneratedApplicationModules.manifestSha256.length == 64)
    val routes = mutableListOf<RouteDefinition>()
    val ctx = NetonContext(emptyArray()).apply {
        bind(RequestEngine::class, object : RequestEngine {
            override fun registerRoute(route: RouteDefinition) { routes += route }
            override fun getRoutes(): List<RouteDefinition> = routes.toList()
        })
    }
    GeneratedApplicationModules.modules.forEach { it.initialize(ctx) }
    for (route in routes) {
        val wire = (route.handler as ControllerWireMetadata).wireMetadata()
        check(wire.unsupported == null) { wire.unsupported.orEmpty() }
        wire.response?.let {
            check(it.getElementName(0) == "receipt_id")
            check(it.isElementOptional(1))
        }
        wire.request?.let {
            check(it.getElementName(0) == "count")
            check(wire.requestValidator == "fixture.billing.ReceiptInputNetonValidator")
            check(wire.requestBounds == listOf(ControllerWireBound("count", true, 1)))
        }
    }
    println("NETON_KSP_INCREMENTAL_OK")
}

package neton.core.http

import kotlinx.serialization.descriptors.SerialDescriptor

/** Build-time metadata implemented by opt-in KSP handlers. Never invokes the controller. */
interface ControllerWireMetadata {
    fun wireMetadata(): ControllerWire
}

data class ControllerWire(
    val parameters: List<ControllerWireParameter>,
    val request: SerialDescriptor?,
    val requestValidator: String?,
    val requestBounds: List<ControllerWireBound>?,
    val response: SerialDescriptor?,
    val unsupported: String?,
)

data class ControllerWireBound(val field: String, val minimum: Boolean, val value: Long)

interface ControllerWireBounds {
    /** Null means at least one runtime rule has no verified equivalent. */
    fun wireBounds(): List<ControllerWireBound>?

    companion object {
        fun from(validator: Any): List<ControllerWireBound>? = (validator as? ControllerWireBounds)?.wireBounds()
    }
}

data class ControllerWireParameter(
    val source: String,
    val name: String,
    val type: String,
    val nullable: Boolean,
    val hasDefault: Boolean,
)

/** Optional additive metadata. Existing v1 handlers continue to work without recompilation. */
interface ControllerWireV2 : ControllerWireMetadata {
    fun documentation(): ControllerDocumentation
}

/** Optional diagnostic location for generated routes. Never part of the exported document. */
interface ControllerWireSource {
    fun sourceLocation(): String
}

data class ControllerDocumentation(
    val id: String,
    val summary: String,
    val description: String,
    val tags: List<String>,
    val tagDescription: String,
    val hidden: String?,
    val deprecated: Boolean,
    val parameters: List<WireParameterInfo>,
    val fields: Map<String, WireFieldInfo>,
    val responses: List<WireResponseInfo>,
)

data class WireParameterInfo(
    val field: WireFieldInfo,
    val elementType: String?,
    val defaultValue: String?,
)

data class WireFieldInfo(val description: String, val example: String)
data class WireResponseInfo(val status: Int, val description: String, val bodyType: String?)

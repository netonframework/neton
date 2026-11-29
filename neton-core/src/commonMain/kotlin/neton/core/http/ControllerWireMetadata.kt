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

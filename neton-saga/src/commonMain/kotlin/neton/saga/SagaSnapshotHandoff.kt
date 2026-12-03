package neton.saga

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext

/** Pin these values from deployment control, not from an untrusted transfer response. */
data class SagaHandoffPlan(val id: String, val plan: String, val source: String, val target: String) {
    init { require(listOf(id, plan, source, target).all { it.length in 1..256 } && source != target) }
}

/** Typed, bounded snapshot for a single compensation. Application code owns its workflow-specific rows. */
class SagaSnapshotHandoff<T : Any>(db: DbContext, private val codec: KSerializer<T>, private val schemaVersion: Int) {
    private val store = CompensationStore(db)

    init { require(schemaVersion > 0) }

    suspend fun retire(plan: SagaHandoffPlan, onAttention: suspend DbContext.() -> Unit,
        snapshot: suspend DbContext.() -> T?): CompensationTransfer? =
        store.retire(plan.id, plan.plan, plan.source, plan.target, onAttention) {
            snapshot()?.let {
                val encoded = Json.encodeToString(Wire(schemaVersion, Json.encodeToString(codec, it)))
                require(bounded(encoded)) { "Saga snapshot exceeds the v1 transfer budget" }
                encoded
            }
        }

    /** A trusted source lookup runs outside the destination transaction; decoding cannot acquire a worker lease. */
    suspend fun activate(plan: SagaHandoffPlan, trustedRetirement: suspend (SagaHandoffPlan) -> CompensationTransfer?,
        verify: suspend (T) -> Boolean, apply: suspend DbContext.(T) -> Unit): String? {
        store.activation(plan.id, plan.plan, plan.target, plan.source)?.let { return it }
        val proof = withTimeoutOrNull(8_000) { trustedRetirement(plan) } ?: return null
        if (proof.id != plan.id || proof.plan != plan.plan || proof.source != plan.source || proof.target != plan.target ||
            !bounded(proof.payload)) return null
        val snapshot = try {
            val header = Json.decodeFromString<Wire>(proof.payload)
            if (header.version != schemaVersion) return null
            Json.decodeFromString(codec, header.payload)
        } catch (_: IllegalArgumentException) { return null }
        if (!verify(snapshot)) return null
        return store.activate(proof, plan.target, plan.source) { apply(snapshot) }
    }

    private fun bounded(payload: String): Boolean = payload.length <= 2_000_000 && payload.encodeToByteArray().size <= 2_000_000

    @Serializable
    private data class Wire(val version: Int, val payload: String)
}

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext

@Serializable
internal data class CheckoutParticipantPlan(
    val saga: String, val id: String, val role: String, val source: String, val target: String,
    @SerialName("v") val version: Int = 1,
)

/** Local control plane only. The caller authenticates the source and pins its incarnation. */
internal class CheckoutParticipantMigration(private val db: DbContext, private val incarnation: String, private val role: String) {
    private val json = Json { encodeDefaults = true }

    private fun params(plan: CheckoutParticipantPlan) = mapOf(
        "plan" to json.encodeToString(CheckoutParticipantPlan.serializer(), plan), "here" to incarnation, "role" to role,
    )

    private suspend fun entry(plan: CheckoutParticipantPlan, operation: String): String? {
        check(!db.inTransaction()) { "Migration control evidence must be committed before it escapes" }
        return db.transaction {
            fetchAll("SELECT $operation(CAST(:plan AS jsonb),:here,:role)::text AS result", params(plan))
                .single().stringOrNull("result")
        }
    }

    suspend fun reserve(plan: CheckoutParticipantPlan) { entry(plan, "checkout_participant_reserve") }

    suspend fun reserved(plan: CheckoutParticipantPlan): Boolean = entry(plan, "checkout_participant_reserved") == "RESERVED"

    suspend fun retire(plan: CheckoutParticipantPlan): String = checkNotNull(entry(plan, "checkout_participant_retire"))

    suspend fun retirement(plan: CheckoutParticipantPlan): String? = entry(plan, "checkout_participant_retirement")

    suspend fun activate(plan: CheckoutParticipantPlan, readCommittedSource: suspend () -> String?): String? {
        entry(plan, "checkout_participant_activation")?.let { return it }
        val proof = readCommittedSource() ?: return entry(plan, "checkout_participant_activation")
        return db.transaction {
            fetchAll("SELECT checkout_participant_activate(CAST(:plan AS jsonb),:here,:role,CAST(:proof AS jsonb))::text AS result",
                params(plan) + ("proof" to proof)).single().string("result")
        }
    }
}

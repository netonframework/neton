import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import neton.core.http.HttpHeaders
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.saga.SagaHandoffPlan

@Serializable
internal data class CheckoutGroupPeer(val incarnation: String, val origin: String)

@Serializable
internal data class CheckoutGroupConfig(
    val coordinatorSource: String, val coordinatorTarget: String,
    val stockSource: CheckoutGroupPeer, val stockTarget: CheckoutGroupPeer,
    val paymentSource: CheckoutGroupPeer, val paymentTarget: CheckoutGroupPeer,
) {
    fun businessOrigin(role: String, local: String): String? = when (role) {
        "stock" -> if (local == coordinatorSource) stockSource.origin else stockTarget.origin
        "payment" -> if (local == coordinatorSource) paymentSource.origin else paymentTarget.origin
        else -> null
    }
}

/** Only the configured coordinator can call grouped participant control routes, using a separate credential. */
internal class CheckoutSamePlanMigration(private val client: HttpClient, val config: CheckoutGroupConfig, private val auth: String) {
    private val json = Json { encodeDefaults = true }
    private fun CheckoutGroupPeer.authenticated() = CheckoutParticipantPeer(incarnation, origin, auth)
    private val participants = listOf(
        Participant("stock", config.stockSource.authenticated(), config.stockTarget.authenticated()),
        Participant("payment", config.paymentSource.authenticated(), config.paymentTarget.authenticated()),
    )

    init {
        val identities = participants.flatMap { listOf(it.source.incarnation, it.target.incarnation) } +
            listOf(config.coordinatorSource, config.coordinatorTarget)
        require(identities.all { it.isNotBlank() } && identities.distinct().size == identities.size)
        require(participants.flatMap { listOf(it.source.origin, it.target.origin) }.distinct().size == 4)
    }

    fun accepts(plan: SagaHandoffPlan) = key.matches(plan.id) && key.matches(plan.plan) &&
        plan.source == config.coordinatorSource && plan.target == config.coordinatorTarget

    /** Reserve before stopping the coordinator. Repeating the same reservations does not replace a plan. */
    suspend fun reserve(plan: SagaHandoffPlan): Boolean = accepts(plan) && participants.all { member ->
        call(member.target, "reserve", participantPlan(plan, member)) == "RESERVED"
    }

    /**
     * Called only after verifying committed coordinator retirement and its pinned membership. No local
     * transaction spans these calls. Every source is retired before the first target can open.
     * A stopped pass is repeated with the same plan; all remote commands return their original receipts.
     */
    suspend fun activateParticipants(plan: SagaHandoffPlan): Boolean {
        if (!accepts(plan)) return false
        val retirements = mutableSetOf<String>()
        for (member in participants) {
            val expected = participantPlan(plan, member)
            val receipt = call(member.source, "retire", expected)?.let { retirementId(it, expected) }
            if (receipt == null || !retirements.add(receipt)) return false
        }
        val activations = mutableSetOf<String>()
        for (member in participants) {
            val receipt = call(member.target, "activate", participantPlan(plan, member))
            if (receipt == null || !uuid.matches(receipt) || !activations.add(receipt)) return false
        }
        return true
    }

    private fun participantPlan(plan: SagaHandoffPlan, member: Participant) = CheckoutParticipantPlan(
        plan.id, plan.plan, member.role, member.source.incarnation, member.target.incarnation,
    )

    private fun retirementId(body: String, expected: CheckoutParticipantPlan): String? = try {
        val receipt = json.parseToJsonElement(body) as? JsonObject
        val receivedPlan = receipt?.get("plan")
        val id = (receipt?.get("retirement") as? JsonPrimitive)?.contentOrNull
        val digest = (receipt?.get("digest") as? JsonPrimitive)?.contentOrNull
        if (receipt != null && receivedPlan == json.encodeToJsonElement(CheckoutParticipantPlan.serializer(), expected) &&
            receipt["checkpoint"] is JsonObject && digest != null && sha256.matches(digest)
        ) id?.takeIf { uuid.matches(it) } else null
    } catch (_: IllegalArgumentException) {
        null
    }

    private suspend fun call(peer: CheckoutParticipantPeer, operation: String, plan: CheckoutParticipantPlan): String? = try {
        withTimeoutOrNull(8_000) {
            val response = client.request(HttpClientRequest(HttpClientMethod.Post,
                "${peer.origin}/saga/participant-migration/$operation", HttpHeaders.of("Authorization" to peer.authorization),
                HttpClientBody.Json(json.encodeToString(CheckoutParticipantPlan.serializer(), plan))))
            response.body.takeIf { response.statusCode == 200 }
        }
    } catch (_: HttpClientException) {
        null
    }

    private data class Participant(val role: String, val source: CheckoutParticipantPeer, val target: CheckoutParticipantPeer)

    private companion object {
        val key = Regex("[0-9a-f]{32}")
        val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        val sha256 = Regex("[0-9a-f]{64}")
    }
}

package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import kotlin.coroutines.cancellation.CancellationException

/** One immutable member of a deployment-pinned cutover, including its target's verified manifest. */
@Serializable
data class MigrationGroupMember(val plan: MigrationCutoverPlan, val manifestVersion: Long, val manifestDigest: String)

/** An opaque observation, not a transaction or permission to redirect a request. */
class MigrationActivationBarrier internal constructor(private val digest: String,
    private val proofs: Map<MigrationGroupMember, MigrationRetirementReceipt>) {
    internal fun matches(expectedGroup: String, member: MigrationGroupMember, retirement: MigrationRetirementReceipt): Boolean =
        digest == expectedGroup && proofs[member] == retirement

    internal fun retirement(member: MigrationGroupMember): MigrationRetirementReceipt? = proofs[member]
}

/**
 * All sources must be retired before any grouped target opens. A deployment pins the digest on every
 * target's cutover row at provisioning; callers cannot replace one of the members on retry. Each target
 * still activates in its own transaction. After interruption, re-read the original evidence and repeat
 * the individual activations; never roll back one already activated member.
 */
class MultiResourceMigration(db: DbContext, members: List<MigrationGroupMember>) {
    private val db = db.also { require(it.dialect is PostgresDialect) }
    private val members = members.sortedBy { it.plan.sourceResource }

    init {
        require(this.members.size in 2..16)
        val identities = this.members.flatMap { listOf(it.plan.sourceResource, it.plan.targetResource) }
        require(identities.all { it.length in 1..128 } && identities.distinct().size == identities.size)
        for ((plan, version, digest) in this.members) {
            require(plan.migration.length in 1..128 && plan.sourceEpoch >= 0 && plan.targetEpoch >= 0 &&
                plan.targetIncarnation.matches(id) && plan.planDigest.matches(hash) && plan.sourceSnapshotDigest.matches(hash) &&
                version >= 0 && digest.matches(hash) && (!plan.outboxManaged || digest == plan.sourceSnapshotDigest))
        }
    }

    /** Persist this value on every target, as part of immutable plan provisioning. */
    suspend fun groupDigest(): String {
        check(!db.inTransaction()) { "Group evidence must not join a caller transaction" }
        val canonical = "neton-cutover-group-v1:" + Json.encodeToString(members)
        return db.fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
            mapOf("input" to canonical)).single().string("digest")
    }

    internal suspend fun digestsFor(member: MigrationGroupMember): Pair<String, String> {
        require(member in members)
        return rosterDigest(db, members.map { it.plan }) to groupDigest()
    }

    /** Read committed evidence from authenticated, pinned source authorities. Missing or ambiguous is not permission. */
    suspend fun authorize(readRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?): MigrationActivationBarrier? {
        check(!db.inTransaction()) { "Group evidence must not join a caller transaction" }
        return try {
            withTimeoutOrNull(10_000) {
                val digest = groupDigest()
                val proofs = mutableMapOf<MigrationGroupMember, MigrationRetirementReceipt>()
                for (member in members) {
                    val proof = readRetirement(member.plan) ?: return@withTimeoutOrNull null
                    if (proof.plan != member.plan || !proof.receiptId.matches(id) ||
                        (member.plan.outboxManaged && proof.outboxManifest != member.manifestDigest) ||
                        proofs.values.any { it.receiptId == proof.receiptId }) return@withTimeoutOrNull null
                    proofs[member] = proof
                }
                MigrationActivationBarrier(digest, proofs.toMap())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    companion object {
        private val hash = Regex("[0-9a-f]{64}")
        private val id = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /** Provision before copying, when the immutable plans are known but target manifests are not. */
        suspend fun rosterDigest(db: DbContext, plans: List<MigrationCutoverPlan>): String {
            check(!db.inTransaction())
            val group = MultiResourceMigration(db, plans.map { MigrationGroupMember(it, 0, it.sourceSnapshotDigest) })
            val wire = "neton-cutover-roster-v1:" + Json.encodeToString(group.members.map { it.plan })
            return db.fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
                mapOf("input" to wire)).single().string("digest")
        }
    }
}

package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import neton.database.api.DbContext

/**
 * Opt-in cutover for a single dedicated, managed-only payload tenant on a pinned source database.
 * Both databases must provision the original migration plan, and the target must pin [profileDigest]
 * in its immutable activation_group. The source drain ID is the migration ID. Deploy V031 on the
 * source; every source actor must use the managed drain gate before cutover.
 *
 * [verifyExternalWriteIsolation] is an independent trusted deployment verifier, NOT a request
 * parameter or a catalog-status check. True must establish durable external writer isolation and
 * quiescence of operations outside the catalog for this exact plan and tenant. Without such a
 * verifier, keep the target closed. This class neither revokes credentials nor verifies MinIO policy.
 */
class PayloadMigrationCutover(
    private val sourceDb: DbContext,
    private val targetDb: DbContext,
    private val member: MigrationGroupMember,
    private val sourceTenant: String,
    private val verifyExternalWriteIsolation: suspend (MigrationGroupMember, String) -> Boolean,
) {
    init { require(!member.plan.outboxManaged && sourceTenant.length in 1..128) }

    private val source = MigrationBatches(sourceDb, member.plan.sourceResource)
    private val target = MigrationBatches(targetDb, member.plan.targetResource)
    private val drain = PayloadIoDrain(sourceDb, sourceTenant)

    suspend fun profileDigest(): String {
        check(!targetDb.inTransaction())
        val canonical = "neton-payload-activation-v1:${sourceTenant.length}:$sourceTenant:" + Json.encodeToString(member)
        return targetDb.fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
            mapOf("input" to canonical)).single().string("digest")
    }

    /** First activation needs all three facts; replay returns the same committed target receipt. */
    suspend fun activate(authority: MigrationAuthority, admit: suspend DbContext.() -> Unit): MigrationActivationReceipt {
        check(!sourceDb.inTransaction() && !targetDb.inTransaction())
        return target.activatePayload(authority, member, profileDigest(), { plan ->
            withTimeoutOrNull(10_000) {
                val retirement = source.retirement(plan) ?: return@withTimeoutOrNull null
                if (!drain.seal(retirement)) return@withTimeoutOrNull null
                retirement.takeIf { verifyExternalWriteIsolation(member, sourceTenant) }
            }
        }, admit)
    }
}

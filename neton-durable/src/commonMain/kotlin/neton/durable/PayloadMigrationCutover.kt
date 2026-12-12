package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import neton.database.api.DbContext

/**
 * Opt-in cutover for a single dedicated payload tenant on a pinned source database.
 * Both databases must provision the original migration plan, and the target must pin the matching
 * activation profile digest. Every actor of the source tenant must use the selected drain gate.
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

    /** Reserve this distinct profile before activation; its identity does not depend on generated target keys. */
    suspend fun ownerProfileDigest(targetTenant: String): String =
        ownerProfileDigest(targetTenant, "neton-owned-payload-activation-v1")

    /** Reserve an external-only, V052 source/V053 target cutover; not interchangeable with managed cutover. */
    suspend fun closedExternalOwnerProfileDigest(targetTenant: String): String =
        ownerProfileDigest(targetTenant, "neton-closed-external-owned-payload-activation-v1")

    private suspend fun ownerProfileDigest(targetTenant: String, domain: String): String {
        check(!targetDb.inTransaction())
        require(targetTenant.length in 1..128 && '\u0000' !in targetTenant)
        val canonical = "$domain:${sourceTenant.length}:$sourceTenant:" +
            "${targetTenant.length}:$targetTenant:" + Json.encodeToString(member.plan)
        return targetDb.fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
            mapOf("input" to canonical)).single().string("digest")
    }

    /** Inspect an opt-in target manifest after copying; independently verify it before recording verification. */
    suspend fun ownerManifest(authority: MigrationAuthority, targetTenant: String): String =
        target.ownerManifest(authority, member.plan, sourceTenant, targetTenant)

    /** Includes the original source facts and physical target bindings, before independent verification. */
    suspend fun closedExternalOwnerManifest(authority: MigrationAuthority, targetTenant: String): String =
        target.closedExternalOwnerManifest(authority, member.plan, sourceTenant, targetTenant)

    /** First activation needs all three facts; replay returns the same committed target receipt. */
    suspend fun activate(authority: MigrationAuthority, admit: suspend DbContext.() -> Unit): MigrationActivationReceipt {
        return activate(authority, profileDigest(), admit)
    }

    /**
     * Publish app owner links, real catalog references and the activation receipt atomically.
     * Apply V051 on the target. [install] must verify and lock the mapped app owners using local SQL only.
     */
    suspend fun activateOwned(authority: MigrationAuthority, targetTenant: String,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt =
        activate(authority, ownerProfileDigest(targetTenant)) {
            with(target) {
                publishPayloadOwners(authority, member.plan.sourceResource, sourceTenant, targetTenant, member.manifestDigest, install)
            }
        }

    /**
     * Before the first activation, revalidate every copied source object and owner against the
     * sealed inventory and confirm independent storage isolation for this member's manifest.
     * A committed replay returns the original receipt without consulting source or either object store.
     */
    suspend fun activateClosedExternalOwned(authority: MigrationAuthority, targetTenant: String,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt =
        activateClosedExternalOwned(authority, targetTenant, null, install)

    /** Provision the profile and the group roster first; pin the actual group once copying is verified. */
    suspend fun pinGroupedClosedExternal(authority: MigrationAuthority, targetTenant: String,
        group: MultiResourceMigration) {
        val (roster, digest) = group.digestsFor(member)
        target.pinGroupedClosedExternal(authority, member, closedExternalOwnerProfileDigest(targetTenant),
            roster, digest, sourceTenant, targetTenant)
    }

    /** The ordinary group barrier and independent closed-external proof are both mandatory. */
    suspend fun activateGroupedClosedExternalOwned(authority: MigrationAuthority, targetTenant: String,
        barrier: MigrationActivationBarrier,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt =
        activateClosedExternalOwned(authority, targetTenant, barrier, install)

    private suspend fun activateClosedExternalOwned(authority: MigrationAuthority, targetTenant: String,
        barrier: MigrationActivationBarrier?,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt {
        check(!sourceDb.inTransaction() && !targetDb.inTransaction())
        val closedDrain = PayloadIoDrain(sourceDb, sourceTenant, closedExternal = true)
        return target.activatePayload(authority, member, closedExternalOwnerProfileDigest(targetTenant), { plan ->
            withTimeoutOrNull(10_000) {
                val inventory = target.closedExternalSources(authority, plan, sourceTenant, targetTenant, member.manifestDigest)
                val retirement = source.retirement(plan) ?: return@withTimeoutOrNull null
                if (barrier != null && barrier.retirement(member) != retirement) return@withTimeoutOrNull null
                if (!closedDrain.matchesFrozenExternal(retirement, inventory)) return@withTimeoutOrNull null
                retirement.takeIf { verifyExternalWriteIsolation(member, sourceTenant) }
            }
        }, barrier) {
            with(target) {
                publishClosedExternalPayloadOwners(authority, member.plan.sourceResource, sourceTenant,
                    targetTenant, member.manifestDigest, install)
            }
        }
    }

    private suspend fun activate(authority: MigrationAuthority, profile: String,
        admit: suspend DbContext.() -> Unit): MigrationActivationReceipt {
        check(!sourceDb.inTransaction() && !targetDb.inTransaction())
        return target.activatePayload(authority, member, profile, { plan ->
            withTimeoutOrNull(10_000) {
                val retirement = source.retirement(plan) ?: return@withTimeoutOrNull null
                if (!drain.seal(retirement)) return@withTimeoutOrNull null
                retirement.takeIf { verifyExternalWriteIsolation(member, sourceTenant) }
            }
        }, admit = admit)
    }
}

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
        check(!sourceDb.inTransaction() && !targetDb.inTransaction())
        return target.activatePayload(authority, member, profileDigest(), ::managedRetirement, admit = admit)
    }

    /**
     * Publish app owner links, real catalog references and the activation receipt atomically.
     * Apply V051 on the target. [install] must verify and lock the mapped app owners using local SQL only.
     */
    suspend fun activateOwned(authority: MigrationAuthority, targetTenant: String,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): MigrationActivationReceipt =
        activateOwners(authority, targetTenant, ownerProfileDigest(targetTenant), false, null, install, ::managedRetirement)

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
        return activateOwners(authority, targetTenant, closedExternalOwnerProfileDigest(targetTenant), true, barrier, install) { plan ->
            withTimeoutOrNull(10_000) {
                val inventory = target.closedExternalSources(authority, plan, sourceTenant, targetTenant, member.manifestDigest)
                val retirement = source.retirement(plan) ?: return@withTimeoutOrNull null
                if (barrier != null && barrier.retirement(member) != retirement) return@withTimeoutOrNull null
                if (!closedDrain.matchesFrozenExternal(retirement, inventory)) return@withTimeoutOrNull null
                retirement.takeIf { verifyExternalWriteIsolation(member, sourceTenant) }
            }
        }
    }

    private suspend fun activateOwners(authority: MigrationAuthority, tenant: String, profile: String, external: Boolean,
        barrier: MigrationActivationBarrier?, install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit,
        retirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?): MigrationActivationReceipt {
        check(!sourceDb.inTransaction() && !targetDb.inTransaction())
        // Only first publication verifies live ownership. A replay may follow a legitimate detach.
        var published: List<String>? = null
        return target.activatePayload(authority, member, profile, retirement, barrier, checkInstalled = {
            if (ownerSnapshot(tenant, published = true) != published) throw MigrationBatchConflict()
        }) {
            published = publishVerifiedOwners(authority, tenant, external, install)
        }
    }

    private suspend fun DbContext.publishVerifiedOwners(authority: MigrationAuthority, tenant: String, external: Boolean,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit): List<String> {
        var locked = emptyList<String>()
        val installAndLock: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit = { owners ->
            // Keep application owner -> payload lock order. MigrationBatches rechecks its
            // canonical pending manifest after this callback, with these locks still held.
            install(owners)
            requireCallbackExit()
            locked = ownerSnapshot(tenant, published = false)
            if (locked.size != owners.size) throw MigrationBatchConflict()
        }
        with(target) {
            if (external) publishClosedExternalPayloadOwners(authority, member.plan.sourceResource, sourceTenant,
                tenant, member.manifestDigest, installAndLock)
            else publishPayloadOwners(authority, member.plan.sourceResource, sourceTenant,
                tenant, member.manifestDigest, installAndLock)
        }
        // Promotion, owner insertion and pin removal can themselves fire deferred writes.
        requireDurableCommit()
        flushDurableWrites()
        if (ownerSnapshot(tenant, published = true) != locked) throw MigrationBatchConflict()
        return locked
    }

    private suspend fun DbContext.ownerSnapshot(tenant: String, published: Boolean): List<String> {
        val expectedOwner = if (published) "p.target_owner" else "'neton-migration:'||b.receipt_id::text"
        val rows = fetchAll("""
            SELECT jsonb_build_array(to_jsonb(b),to_jsonb(p),extract(epoch FROM o.retain_until))::text AS binding,
                (p.tenant=:tenant AND o.state=:state AND o.migration_owner_pending=:pending
                 AND o.migration_bound_owner=p.target_owner AND o.digest=p.digest AND o.upload_phase='SETTLED'
                 AND NOT o.cleanup_final AND to_jsonb(o)->>'integrity_problem' IS NULL
                 AND EXISTS (SELECT FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(o.tenant,o.object_key)
                     AND r.owner=$expectedOwner)
                 AND NOT EXISTS (SELECT FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(o.tenant,o.object_key)
                     AND r.owner<>$expectedOwner)) IS TRUE AS valid
            FROM nd_migration_batch b JOIN nd_migration_batch_payload p USING (resource_id,migration_id,batch_id)
            JOIN nd_payload o USING (tenant,object_key)
            WHERE b.resource_id=:resource AND b.migration_id=:migration
            ORDER BY o.object_key LIMIT 101 FOR UPDATE OF b,p,o
        """.trimIndent(), mapOf("resource" to member.plan.targetResource, "migration" to member.plan.migration,
            "tenant" to tenant, "state" to if (published) "LIVE" else "STAGED", "pending" to !published))
        if (rows.size !in 1..100 || rows.any { !it.boolean("valid") }) throw MigrationBatchConflict()
        return rows.map { it.string("binding") }
    }

    private suspend fun managedRetirement(plan: MigrationCutoverPlan): MigrationRetirementReceipt? =
        withTimeoutOrNull(10_000) {
            val retirement = source.retirement(plan) ?: return@withTimeoutOrNull null
            if (!drain.seal(retirement)) return@withTimeoutOrNull null
            retirement.takeIf { verifyExternalWriteIsolation(member, sourceTenant) }
        }
}

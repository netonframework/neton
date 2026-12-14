package neton.durable

import kotlinx.serialization.json.Json
import neton.database.api.DbContext

/**
 * Release an authorized migrated owner by original slot. [removeOwner] must lock and remove
 * the application binding for the supplied physical key, throwing on mismatch. Only local SQL
 * belongs in the callback. Missing authority, reference or cleanup capacity aborts the transaction.
 */
suspend fun <R> DbContext.detachOwned(route: ExternalPayloadAuthorityRead, batchId: String, slot: String,
    owner: String, removeOwner: suspend DbContext.(String) -> R): R =
    route.detach(this, batchId, slot, owner, removeOwner)

/**
 * Read one migrated payload by its original batch and slot from a deployment-pinned PostgreSQL target
 * and catalog tenant. The caller authorizes that key before entry, or supplies the revocable policy
 * to the guarded lookup. This is for the generic external
 * payload migration profile, not arbitrary catalog keys or an Outbox writer.
 *
 * [readTarget] must use the pinned target store, enforce the byte limit as it reads and honor cancellation.
 * It runs with a bounded read lease; call [PayloadReadLease.checkLive] before issuing further I/O.
 */
class ExternalPayloadAuthorityRead(
    private val targetDb: DbContext,
    private val plan: MigrationCutoverPlan,
    manifestVersion: Long,
    manifestDigest: String,
    private val targetTenant: String,
    expectedGroup: String?,
    readSourceRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
    private val readTarget: suspend (key: String, maxBytes: Int, lease: PayloadReadLease) -> ByteArray,
    private val sha256: suspend (ByteArray) -> String,
) {
    constructor(targetDb: DbContext, plan: MigrationCutoverPlan, manifestVersion: Long, manifestDigest: String,
        targetTenant: String, readSourceRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
        readTarget: suspend (key: String, maxBytes: Int, lease: PayloadReadLease) -> ByteArray,
        sha256: suspend (ByteArray) -> String) :
        this(targetDb, plan, manifestVersion, manifestDigest, targetTenant, null, readSourceRetirement, readTarget, sha256)

    init {
        require(!plan.outboxManaged)
        require(targetTenant.length in 1..128 && '\u0000' !in targetTenant)
    }

    private val catalog = PayloadCatalog(targetDb, targetTenant)
    private val fencedCatalog = PayloadCatalog(targetDb, targetTenant, ioDrainEnabled = true)
    private val resolver = MigrationAuthorityResolver(plan, manifestVersion, manifestDigest,
        readSourceRetirement, MigrationBatches(targetDb, plan.targetResource).authorityReader(expectedGroup))

    /** A catalog/lease/store failure is Unknown, never evidence that the original slot did not exist. */
    suspend fun lookup(batchId: String, slot: String, readerToken: String): AuthorityLookup<ByteArray> =
        lookup(batchId, slot, readerToken) { true }

    /** [authorize] must be bounded and side-effect-free. Revocation withholds bytes and existence information. */
    suspend fun lookup(batchId: String, slot: String, readerToken: String,
        authorize: suspend () -> Boolean): AuthorityLookup<ByteArray> =
        lookup(batchId, slot, readerToken, null, authorize)

    /** Open a lease only for the authorized and currently referenced application owner. */
    suspend fun lookupOwned(batchId: String, slot: String, readerToken: String, owner: String,
        authorize: suspend () -> Boolean): AuthorityLookup<ByteArray> {
        requireMigrationPayloadOwner(owner)
        return lookup(batchId, slot, readerToken, owner, authorize)
    }

    private suspend fun lookup(batchId: String, slot: String, readerToken: String, owner: String?,
        authorize: suspend () -> Boolean): AuthorityLookup<ByteArray> {
        require(listOf(batchId, slot).all { it.length in 1..128 && '\u0000' !in it } && uuid.matches(readerToken))
        check(!targetDb.inTransaction()) { "An authority lookup must not join a caller transaction" }
        return authorityRead {
            suspend fun checkAccess() { if (!authorize()) throw CommandDenied() }
            checkAccess()
            val activation = resolver.resolve()
            checkAccess()
            if (activation == null) return@authorityRead AuthorityLookup.Unknown
            val bound = binding(activation, batchId, slot)
            checkAccess()
            if (bound?.owner != owner) throw CommandDenied()
            if (bound == null) return@authorityRead AuthorityLookup.NotFound
            if (!bound.readable || bound.referenceGeneration == null) return@authorityRead AuthorityLookup.Unknown
            val reader = if (bound.drainInstalled) fencedCatalog else catalog
            val bytes = reader.readLeased(bound.key, owner ?: "neton-migration:${bound.receipt}", readerToken,
                AUTHORITY_READ_MILLIS, AUTHORITY_READ_MILLIS,
                migrationReceipt = bound.receipt.takeIf { owner == null }) { key, digest, lease ->
                if (digest != bound.digest || binding(activation, batchId, slot) != bound) throw MigrationBatchConflict()
                checkAccess()
                lease.checkLive()
                val result = readTarget(key, bound.size, lease)
                lease.checkLive()
                checkAccess()
                if (result.size != bound.size || sha256(result) != bound.digest) {
                    if (binding(activation, batchId, slot) != bound) throw MigrationBatchConflict()
                    checkAccess()
                    throw PayloadIntegrityFailure(PayloadIntegrityProblem.DIGEST_MISMATCH)
                }
                result
            }
            checkAccess()
            val result = if (bytes != null && binding(activation, batchId, slot) == bound)
                AuthorityLookup.Found(bytes) else AuthorityLookup.Unknown
            checkAccess()
            result
        }
    }

    internal suspend fun <R> detach(context: DbContext, batchId: String, slot: String, owner: String,
        removeOwner: suspend DbContext.(String) -> R): R {
        check(context === targetDb && !context.inTransaction()) { "Expected the pinned target outside a transaction" }
        requireMigrationPayloadOwner(owner)
        require(listOf(batchId, slot).all { it.length in 1..128 && '\u0000' !in it })
        val activation = resolver.resolve() ?: throw MigrationBatchConflict()
        lateinit var bound: Binding
        return catalog.routedReferenceTransaction(context, verifyExit = {
            if (localBinding(activation, batchId, slot) != bound.copy(referenceGeneration = null))
                throw MigrationBatchConflict()
        }) {
            limitDurableWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
            bound = localBinding(activation, batchId, slot) ?: throw MigrationBatchConflict()
            if (bound.owner != owner || !bound.readable || bound.referenceGeneration == null)
                throw MigrationBatchConflict()
            val result = removeOwner(bound.key)
            requireCallbackExit()
            // Wait for concurrent owner changes before comparing the reference generation.
            if (fetchAll("""
                SELECT 1 FROM nd_payload o JOIN nd_payload_ref r USING (tenant,object_key)
                WHERE o.tenant=:tenant AND o.object_key=CAST(:key AS uuid) AND r.owner=:owner
                FOR UPDATE OF o,r
            """.trimIndent(), mapOf("tenant" to targetTenant, "key" to bound.key, "owner" to owner)).isEmpty())
                throw MigrationBatchConflict()
            if (localBinding(activation, batchId, slot) != bound) throw MigrationBatchConflict()
            if (!catalog.detach(bound.key, owner)) throw PayloadReferencePaused()
            result
        }
    }

    private data class Binding(val key: String, val digest: String, val size: Int, val receipt: String, val owner: String?,
        val readable: Boolean, val referenceGeneration: String?, val drainInstalled: Boolean,
        val bindingGeneration: String, val batchGeneration: String, val objectGeneration: String?)

    private suspend fun binding(activation: MigrationActivationReceipt, batchId: String, slot: String): Binding? =
        targetDb.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
            localBinding(activation, batchId, slot)
        }

    private suspend fun DbContext.localBinding(activation: MigrationActivationReceipt, batchId: String,
        slot: String): Binding? {
        // Use the migration controller's gate, but never hold it across object-store I/O.
        val gate = fetchAll("""
            SELECT pg_try_advisory_xact_lock_shared(hashtextextended(:gate,0)) AS held,
                to_regclass('public.nd_payload_io_drain') IS NOT NULL AS drain_installed
        """.trimIndent(), mapOf("gate" to "neton-durable:${plan.targetResource}")).single()
        if (!gate.boolean("held")) throw MigrationBatchConflict()
        val drainInstalled = gate.boolean("drain_installed")
        // An inbound activation remains queryable for audit after this tenant drains onward.
        if (drainInstalled && !PayloadIoDrain(targetDb, targetTenant).admit(this)) throw MigrationBatchConflict()
        val scope = mapOf("resource" to plan.targetResource, "migration" to plan.migration)
        // A missing authority is not a missing slot. Keep both in one snapshot and retain the
        // reference's creating transaction across this bounded GET to detect detach/re-attach.
        val rows = fetchAll("""
            SELECT audit.*,a.manifest_digest AS owner_manifest_digest,
                p.xmin::text AS binding_generation,b.xmin::text AS batch_generation,o.xmin::text AS object_generation,
                p.object_key::text AS key,p.digest,p.size_bytes,b.receipt_id::text AS receipt,
                to_jsonb(p)->>'target_owner' AS target_owner,r.xmin::text AS reference_generation,
                to_jsonb(p)->>'owner_source_tenant' AS source_tenant,
                to_jsonb(p)->>'source_profile' IS NOT NULL AS external_source,
                to_jsonb(cut)->>'closed_external_profile_digest' AS closed_profile,
                to_jsonb(cut)->>'frozen_version_profile_digest' IS NOT NULL AS frozen,
                (p.tenant=:tenant AND b.manifest_version<=a.manifest_version
                 AND o.state='LIVE' AND o.upload_phase='SETTLED' AND NOT o.cleanup_final
                 AND o.integrity_problem IS NULL AND o.digest=p.digest
                 AND (to_jsonb(o)->>'migration_bound_owner') IS NOT DISTINCT FROM (to_jsonb(p)->>'target_owner')
                 AND COALESCE(to_jsonb(o)->>'migration_owner_pending','false')='false'
                 AND (to_jsonb(p)->>'target_owner' IS NULL OR
                     to_jsonb(p)->>'owner_source_resource'=cut.source_resource)) IS TRUE AS readable
            FROM nd_migration_control c JOIN nd_migration_activation a USING (resource_id,migration_id)
            JOIN nd_migration_cutover cut USING (resource_id,migration_id)
            LEFT JOIN nd_migration_batch_payload p ON (p.resource_id,p.migration_id)=(c.resource_id,c.migration_id)
                AND p.batch_id=:batch AND p.slot=:slot
            LEFT JOIN nd_migration_batch b ON (b.resource_id,b.migration_id,b.batch_id)=(p.resource_id,p.migration_id,p.batch_id)
            LEFT JOIN nd_payload o ON (o.tenant,o.object_key)=(p.tenant,p.object_key)
            LEFT JOIN nd_payload_ref r ON (r.tenant,r.object_key)=(p.tenant,p.object_key)
                AND r.owner=COALESCE(to_jsonb(p)->>'target_owner','neton-migration:'||b.receipt_id::text)
            $verifiedOwnerRows
            WHERE cut.activation_group IS NOT DISTINCT FROM NULLIF(:activation_group,'')
              AND c.resource_id=:resource AND c.migration_id=:migration AND c.phase='ACTIVATED'
              AND c.plan_digest=:plan AND a.receipt_id=CAST(:receipt AS uuid)
              AND a.retirement_id=CAST(:retirement AS uuid) AND a.manifest_version=:version AND a.manifest_digest=:digest
              AND c.manifest_version=a.manifest_version AND c.verified_version=a.manifest_version
              AND c.verified_digest=a.manifest_digest AND cut.source_resource=:source
              AND $migrationRestoreOpen
            ORDER BY audit.audit_batch COLLATE "C",audit.audit_slot COLLATE "C" LIMIT 101
        """.trimIndent(), scope + mapOf("plan" to plan.planDigest, "receipt" to activation.receiptId,
            "activation_group" to activation.activationGroup.orEmpty(), "source" to plan.sourceResource,
            "retirement" to activation.retirementId, "digest" to activation.manifestDigest,
            "batch" to batchId, "slot" to slot, "tenant" to targetTenant,
            "version" to activation.manifestVersion))
        val row = checkedOwnerBinding(rows, targetTenant)
        val key = row.stringOrNull("key") ?: return null
        val owner = row.stringOrNull("target_owner")
        if (owner != null) {
            val source = row.stringOrNull("source_tenant") ?: throw MigrationBatchConflict()
            if (row.boolean("frozen")) {
                if (fetchAll("""
                    SELECT 1 FROM nd_frozen_version_target_pin
                    WHERE resource_id=:resource AND migration_id=:migration
                      AND document->'scope'->>'sourceTenant'=:source AND document->'scope'->>'targetTenant'=:target
                """.trimIndent(), scope + mapOf("source" to source, "target" to targetTenant)).isEmpty())
                    throw MigrationBatchConflict()
            } else {
                // Same canonical profile as PayloadMigrationCutover; grouped targets pin it separately.
                val domain = if (row.boolean("external_source")) "neton-closed-external-owned-payload-activation-v1"
                    else "neton-owned-payload-activation-v1"
                val canonical = "$domain:${source.length}:$source:${targetTenant.length}:$targetTenant:" + Json.encodeToString(plan)
                val profile = row.stringOrNull("closed_profile") ?: activation.activationGroup ?: throw MigrationBatchConflict()
                if (fetchAll("SELECT 1 WHERE encode(sha256(convert_to(:input,'UTF8')),'hex')=:profile",
                        mapOf("input" to canonical, "profile" to profile)).isEmpty()) throw MigrationBatchConflict()
            }
        }
        val size = row.long("size_bytes")
        if (size !in 0..1_048_576L) throw MigrationBatchConflict()
        return Binding(key, row.string("digest"), size.toInt(), row.string("receipt"),
            owner, row.boolean("readable"), row.stringOrNull("reference_generation"), drainInstalled,
            row.string("binding_generation"), row.string("batch_generation"), row.stringOrNull("object_generation"))
    }

    private companion object {
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

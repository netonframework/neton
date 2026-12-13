package neton.durable

import neton.database.api.DbContext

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
            if (owner != null && !bound.ownerLive) return@authorityRead AuthorityLookup.Unknown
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

    private data class Binding(val key: String, val digest: String, val size: Int, val receipt: String, val owner: String?,
        val ownerLive: Boolean, val drainInstalled: Boolean)

    private suspend fun binding(activation: MigrationActivationReceipt, batchId: String, slot: String): Binding? =
        targetDb.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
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
            val live = fetchAll("""
                SELECT 1 FROM nd_migration_control c JOIN nd_migration_activation a USING (resource_id,migration_id)
                JOIN nd_migration_cutover p USING (resource_id,migration_id)
                WHERE p.activation_group IS NOT DISTINCT FROM NULLIF(:activation_group,'')
                  AND c.resource_id=:resource AND c.migration_id=:migration AND c.phase='ACTIVATED'
                  AND c.plan_digest=:plan AND a.receipt_id=CAST(:receipt AS uuid)
                  AND $migrationRestoreOpen
            """.trimIndent(), scope + mapOf("plan" to plan.planDigest, "receipt" to activation.receiptId,
                "activation_group" to activation.activationGroup.orEmpty()))
            if (live.isEmpty()) throw MigrationBatchConflict()
            val row = fetchAll("""
                SELECT p.object_key::text AS key,p.digest,p.size_bytes,b.receipt_id::text AS receipt,
                    to_jsonb(p)->>'target_owner' AS target_owner,
                    EXISTS (SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key)
                        AND r.owner=(to_jsonb(p)->>'target_owner')) AS owner_live
                FROM nd_migration_batch_payload p JOIN nd_migration_batch b USING (resource_id,migration_id,batch_id)
                WHERE p.resource_id=:resource AND p.migration_id=:migration AND p.batch_id=:batch AND p.slot=:slot
                  AND p.tenant=:tenant AND b.manifest_version<=:version
            """.trimIndent(), scope + mapOf("batch" to batchId, "slot" to slot, "tenant" to targetTenant,
                "version" to activation.manifestVersion)).singleOrNull() ?: return@transaction null
            val size = row.long("size_bytes")
            if (size !in 0..1_048_576L) throw MigrationBatchConflict()
            Binding(row.string("key"), row.string("digest"), size.toInt(), row.string("receipt"),
                row.stringOrNull("target_owner"), row.boolean("owner_live"), drainInstalled)
        }

    private companion object {
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

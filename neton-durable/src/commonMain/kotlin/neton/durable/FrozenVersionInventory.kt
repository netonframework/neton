package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

/** Deployment configuration, not request data. V058 direct entries inherit this trusted store identity. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class FrozenVersionScope(
    val plan: MigrationCutoverPlan,
    val sourceTenant: String,
    val targetTenant: String,
    val directStore: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val managedStore: String? = null,
) {
    init {
        require(!plan.outboxManaged && plan.sourceResource != plan.targetResource &&
            plan.sourceEpoch >= 0 && plan.targetEpoch >= 0 && outboxUuid.matches(plan.targetIncarnation) &&
            inboxHash(plan.planDigest) && inboxHash(plan.sourceSnapshotDigest))
        require(listOf(plan.migration, plan.sourceResource, plan.targetResource, sourceTenant, targetTenant)
            .all { it.length in 1..128 && '\u0000' !in it })
        require(directStore == null || directStore.length in 1..1024 && directStore.isNotBlank() && '\u0000' !in directStore)
        require(managedStore == null || managedStore.length in 1..1024 && managedStore.isNotBlank() && '\u0000' !in managedStore)
    }
}

@Serializable
enum class FrozenVersionSourceKind { MANAGED_IMMUTABLE_KEY, PINNED_PROVIDER_VERSION }

@Serializable
enum class FrozenVersionInventoryProfile { MIXED_IMMUTABLE }

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class FrozenVersionEntry(
    val objectKey: String,
    val owner: String,
    val digest: String,
    val store: String,
    val providerVersion: String?,
    val profile: MigrationExternalProfile,
    val retainUntilEpochMillis: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val kind: FrozenVersionSourceKind? = null,
)

/** No object size is asserted by V058 or V060; copy must use a separately enforced bounded size check. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class FrozenVersionDocument(
    val scope: FrozenVersionScope,
    val entries: List<FrozenVersionEntry>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val inventoryProfile: FrozenVersionInventoryProfile? = null,
)

internal fun FrozenVersionDocument.validProfile(): Boolean =
    if (scope.managedStore == null) inventoryProfile == null && entries.all {
        it.kind == null && it.profile != MigrationExternalProfile.MANAGED_IMMUTABLE && it.providerVersion != null
    } else inventoryProfile == FrozenVersionInventoryProfile.MIXED_IMMUTABLE && entries.all {
        when (it.kind) {
            FrozenVersionSourceKind.MANAGED_IMMUTABLE_KEY -> it.profile == MigrationExternalProfile.MANAGED_IMMUTABLE &&
                it.providerVersion == null && it.store == scope.managedStore
            FrozenVersionSourceKind.PINNED_PROVIDER_VERSION -> it.profile != MigrationExternalProfile.MANAGED_IMMUTABLE &&
                it.providerVersion != null
            null -> false
        }
    }

private fun FrozenVersionScope.inventoryDigestFunction() =
    if (managedStore == null) "nd_frozen_version_digest" else "nd_mixed_frozen_version_digest"

@Serializable
data class FrozenVersionProposal(val document: FrozenVersionDocument, val inventoryDigest: String)

/** Recheck transport integrity. The caller must still authenticate and pin the source control channel. */
suspend fun FrozenVersionProposal.matchesDigest(db: DbContext): Boolean {
    if (!inboxHash(inventoryDigest) || document.entries.size !in 1..100 || !document.validProfile()) return false
    // Include JSON null and false for the same fields the source SQL always emits.
    val wire = frozenVersionJson.encodeToString(FrozenVersionDocument.serializer(), document)
    return db.fetchAll("""
        SELECT ${document.scope.inventoryDigestFunction()}(CAST(:document AS jsonb))=:digest AS matches
    """.trimIndent(), mapOf("document" to wire, "digest" to inventoryDigest)).single().boolean("matches")
}

private val frozenVersionJson = Json { encodeDefaults = true }

@Serializable
data class FrozenVersionIsolation(val inventoryDigest: String, val evidenceId: String)

/** Identifies a persisted fact. This value alone is not an authorization to access either store. */
@Serializable
data class FrozenVersionProof(val inventory: FrozenVersionProposal, val isolationEvidenceId: String)

/** A committed, copy-closed readiness fact from the authenticated pinned target. */
@Serializable
data class FrozenVersionTargetReady(
    val plan: MigrationCutoverPlan,
    val inventoryDigest: String,
    val manifestVersion: Long,
    val manifestDigest: String,
)

fun interface FrozenVersionIsolationVerifier {
    /**
     * Supply a durable, independently verified attestation for the exact proposal. The fence must
     * prevent mutation/deletion of the pinned versions and prove that earlier external mutations have
     * drained. A catalog status, elapsed deadline, or short-lived lock is not evidence. The verifier
     * must keep the external fence in force through copy and cutover.
     */
    suspend fun verify(proposal: FrozenVersionProposal): FrozenVersionIsolation?
}

/**
 * Publish a source-only immutable inventory before copy or retirement. No network I/O runs under
 * the resource/drain gates, and the verifier never receives the controller token.
 */
class FrozenVersionInventory(
    private val sourceDb: DbContext,
    private val scope: FrozenVersionScope,
    private val isolationVerifier: FrozenVersionIsolationVerifier,
) {
    init { require(sourceDb.dialect is PostgresDialect) }

    private val plan = scope.plan
    private val exactPlan = mapOf("resource" to plan.sourceResource, "migration" to plan.migration, "plan" to plan.planDigest)
    private val configured = mapOf("source_tenant" to scope.sourceTenant, "target_tenant" to scope.targetTenant,
        "direct_store" to scope.directStore.orEmpty())
    private val managedConfig = scope.managedStore?.let { mapOf("managed_store" to it) }.orEmpty()
    private val inventoryConfig = if (scope.managedStore == null) configured else emptyMap()
    private val managedScopeCheck = if (scope.managedStore == null) "" else "AND i.document->'scope'->>'managedStore'=:managed_store"
    private val pinSql = if (scope.managedStore == null)
        "nd_pin_frozen_version_source(:resource,:migration,:plan,:controller,:source_tenant,:target_tenant,NULLIF(:direct_store,''))"
    else "nd_pin_mixed_frozen_version_source(:resource,:migration,:plan,:controller,:source_tenant,:target_tenant,NULLIF(:direct_store,''),:managed_store)"
    private val candidateSql = if (scope.managedStore == null)
        "nd_frozen_version_candidate(:resource,:migration,:plan,:controller,:source_tenant,:target_tenant,NULLIF(:direct_store,''))"
    else "nd_mixed_frozen_version_candidate(:resource,:migration,:plan,:controller)"
    private val publishSql = if (scope.managedStore == null)
        "nd_publish_frozen_version_inventory(:resource,:migration,:plan,:controller,:source_tenant,:target_tenant,NULLIF(:direct_store,''),:expected,:isolation)"
    else "nd_publish_mixed_frozen_version_inventory(:resource,:migration,:plan,:controller,:expected,:isolation)"
    private val retireFunction = if (scope.managedStore == null)
        "nd_retire_frozen_version_source" else "nd_retire_mixed_frozen_version_source"
    private val inventoryDigestFunction = scope.inventoryDigestFunction()
    private val source = MigrationBatches(sourceDb, plan.sourceResource)

    /** V073: a grouped target can become a managed source without replacing the inbound audit. */
    suspend fun prepareSuccessor(authority: MigrationAuthority, previous: MigrationActivationReceipt,
        completion: MigrationGroupCompletion, leaseMillis: Long) {
        require(leaseMillis in 1..120_000)
        val args = controller(authority)
        val prior = previous.plan
        val group = previous.activationGroup ?: throw MigrationBatchConflict()
        if (!completion.contains(previous) || scope.managedStore == null ||
            plan.sourceResource != "payload-next:" + previous.receiptId || plan.sourceEpoch != prior.targetEpoch ||
            plan.targetEpoch <= plan.sourceEpoch || plan.migration == prior.migration ||
            plan.targetResource == prior.targetResource || plan.targetIncarnation == prior.targetIncarnation ||
            MigrationBatches(sourceDb, prior.targetResource).activation(prior, previous.manifestVersion,
                previous.manifestDigest, group) != previous) throw MigrationBatchConflict()
        val next = mapOf("resource" to plan.sourceResource, "migration" to plan.migration,
            "epoch" to plan.sourceEpoch, "target" to plan.targetResource, "generation" to plan.targetEpoch,
            "incarnation" to plan.targetIncarnation, "snapshot" to plan.sourceSnapshotDigest)
        val link = mapOf("resource" to plan.sourceResource, "prior" to prior.targetResource,
            "activation" to previous.receiptId, "pin" to group, "roster" to completion.roster,
            "receipts" to completion.evidence)
        transaction {
            if (fetchAll("""
                SELECT 1 FROM nd_frozen_version_target_pin t
                WHERE resource_id=:prior AND document->'scope'->>'targetTenant'=:tenant AND $migrationRestoreOpen
                  AND pg_try_advisory_xact_lock(hashtextextended('neton-durable:'||CAST(:resource AS text),0))
            """.trimIndent(), mapOf("prior" to prior.targetResource, "tenant" to scope.sourceTenant,
                "resource" to plan.sourceResource)).isEmpty()) throw MigrationBatchConflict()
            if (fetchAll("SELECT 1 FROM nd_migration_control WHERE resource_id=:resource",
                    mapOf("resource" to plan.sourceResource)).isEmpty()) {
                check(execute("""
                    INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,
                        controller_until,phase,verified_version,verified_digest)
                    VALUES (:resource,:migration,:plan,:controller,clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond',
                        'FROZEN',0,:snapshot)
                """.trimIndent(), args + mapOf("lease" to leaseMillis, "snapshot" to plan.sourceSnapshotDigest)) == 1L)
                check(execute("""
                    INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,
                        target_resource,target_epoch,target_incarnation,source_snapshot_digest)
                    VALUES (:resource,:migration,:resource,:epoch,:target,:generation,CAST(:incarnation AS uuid),:snapshot)
                """.trimIndent(), next) == 1L)
                check(execute("""
                    INSERT INTO nd_frozen_payload_successor(resource_id,predecessor,activation_id,group_digest,group_roster,group_receipts)
                    VALUES (:resource,:prior,CAST(:activation AS uuid),:pin,:roster,CAST(:receipts AS jsonb))
                """.trimIndent(), link) == 1L)
            }
            if (fetchAll("""
                SELECT 1 FROM nd_frozen_payload_successor s JOIN nd_migration_cutover p USING(resource_id)
                WHERE s.resource_id=:resource AND s.predecessor=:prior AND s.activation_id=CAST(:activation AS uuid)
                  AND s.group_digest=:pin AND s.group_roster=:roster AND s.group_receipts=CAST(:receipts AS jsonb)
                  AND p.migration_id=:migration AND p.source_epoch=:epoch AND p.target_resource=:target
                  AND p.target_epoch=:generation AND p.target_incarnation=CAST(:incarnation AS uuid)
                  AND p.source_snapshot_digest=:snapshot
            """.trimIndent(), next + link).isEmpty()) throw MigrationBatchConflict()
            if (!fetchAll("SELECT $pinSql AS pinned", args + configured + managedConfig).single().boolean("pinned"))
                throw MigrationBatchConflict()
        }
    }

    /** Call during source provisioning, before making migration control routes available. */
    suspend fun pinSource(authority: MigrationAuthority) {
        val args = controller(authority)
        transaction {
            if (!fetchAll("""
                SELECT $pinSql AS pinned
            """.trimIndent(), args + configured + managedConfig).single().boolean("pinned")) throw MigrationBatchConflict()
        }
    }

    /** Returns the original proof on replay under the current FROZEN controller, including after takeover. */
    suspend fun publish(authority: MigrationAuthority): FrozenVersionProof {
        val args = controller(authority)
        pinSource(authority)
        val (existing, proposal) = transaction {
            requireCurrent(args)
            val recorded = stored()
            recorded to if (recorded == null) candidate(args) else null
        }
        if (existing != null) return existing
        val expected = checkNotNull(proposal)
        val isolation = withTimeoutOrNull(5_000) { isolationVerifier.verify(expected) } ?: throw MigrationBatchConflict()
        if (isolation.inventoryDigest != expected.inventoryDigest ||
            isolation.evidenceId.length !in 1..128 || isolation.evidenceId.any { it !in '!'..'~' })
            throw MigrationBatchConflict()

        return transaction {
            requireCurrent(args)
            stored()?.let {
                if (it.inventory != expected) throw MigrationBatchConflict()
                return@transaction it
            }
            if (!fetchAll("""
                SELECT $publishSql AS published
            """.trimIndent(), args + inventoryConfig + mapOf("expected" to expected.inventoryDigest, "isolation" to isolation.evidenceId))
                    .single().boolean("published")) throw MigrationBatchConflict()
            val result = stored() ?: throw MigrationBatchConflict()
            if (result.inventory != expected) throw MigrationBatchConflict()
            result
        }
    }

    /** Admit proof discovery for copy only while the caller is the current source controller. */
    suspend fun proof(authority: MigrationAuthority): FrozenVersionProof? {
        val args = controller(authority)
        return transaction {
            requireCurrent(args)
            stored()
        }
    }

    /**
     * Retire only on a durable readiness observation fetched through the preconfigured authenticated target
     * channel. The callback must not accept an operator-supplied proof. A committed retry does not call it.
     */
    suspend fun retire(authority: MigrationAuthority,
        readTrustedTargetReady: suspend (MigrationCutoverPlan) -> FrozenVersionTargetReady?): MigrationRetirementReceipt {
        val args = controller(authority)
        source.retirement(plan)?.let {
            if (retirementReadiness(it) == null) throw MigrationBatchConflict()
            return it
        }
        val proof = proof(authority) ?: throw MigrationBatchConflict()
        val ready = withTimeoutOrNull(5_000) { readTrustedTargetReady(plan) } ?: throw MigrationBatchConflict()
        if (ready.plan != plan || ready.inventoryDigest != proof.inventory.inventoryDigest ||
            ready.manifestVersion < 0 || !inboxHash(ready.manifestDigest)) throw MigrationBatchConflict()

        val receiptId = transaction {
            fetchAll("""
                SELECT $retireFunction(:resource,:migration,:plan,:controller,
                    :inventory,CAST(:version AS bigint),:manifest)::text AS receipt
            """.trimIndent(), args + mapOf("inventory" to ready.inventoryDigest, "version" to ready.manifestVersion,
                "manifest" to ready.manifestDigest)).single().stringOrNull("receipt")
        }
        if (receiptId != null) return MigrationRetirementReceipt(plan, receiptId)
        val committed = source.retirement(plan) ?: throw MigrationBatchConflict()
        if (retirementReadiness(committed) != ready) throw MigrationBatchConflict()
        return committed
    }

    /** Read the exact target evidence bound to the original irrevocable source retirement. */
    suspend fun retirementReadiness(retirement: MigrationRetirementReceipt): FrozenVersionTargetReady? {
        check(!sourceDb.inTransaction())
        if (retirement.plan != plan || retirement.outboxManifest != null || source.retirement(plan) != retirement) return null
        return sourceDb.fetchAll("""
            SELECT r.inventory_digest,r.manifest_version,r.manifest_digest
            FROM nd_frozen_version_retirement r JOIN nd_frozen_version_inventory i USING (resource_id,migration_id,inventory_digest)
            JOIN nd_migration_control c USING (resource_id,migration_id)
            JOIN nd_migration_retirement m USING (resource_id,migration_id,receipt_id)
            WHERE r.resource_id=:resource AND r.migration_id=:migration AND c.plan_digest=:plan AND c.phase='RETIRED'
              AND r.receipt_id=CAST(:receipt AS uuid) AND $migrationRestoreOpen
              AND i.inventory_digest=$inventoryDigestFunction(i.document)
              AND i.source_tenant=:source_tenant AND i.target_tenant=:target_tenant
              AND i.direct_store IS NOT DISTINCT FROM NULLIF(:direct_store,'')
              $managedScopeCheck
        """.trimIndent(), exactPlan + configured + managedConfig + ("receipt" to retirement.receiptId)).singleOrNull()?.let {
            FrozenVersionTargetReady(plan, it.string("inventory_digest"), it.long("manifest_version"), it.string("manifest_digest"))
        }
    }

    /** Terminal evidence lookup for the pinned source. It never publishes or replaces an inventory. */
    suspend fun retiredProof(retirement: MigrationRetirementReceipt): FrozenVersionProof? {
        val ready = retirementReadiness(retirement) ?: return null
        return sourceDb.stored()?.takeIf { it.inventory.inventoryDigest == ready.inventoryDigest }
    }

    private suspend fun controller(authority: MigrationAuthority): Map<String, String> {
        check(!sourceDb.inTransaction())
        if (authority.migration != plan.migration || authority.planDigest != plan.planDigest ||
            authority.controllerToken.length !in 1..128 || '\u0000' in authority.controllerToken) throw MigrationBatchConflict()
        return exactPlan + ("controller" to authority.controllerToken)
    }

    private suspend fun DbContext.requireCurrent(args: Map<String, String>) {
        if (!fetchAll("""
            SELECT (nd_frozen_version_controller(:resource,:migration,:plan,:controller)).resource_id IS NOT NULL AS held
        """.trimIndent(), args).single().boolean("held")) throw MigrationBatchConflict()
    }

    private suspend fun DbContext.candidate(args: Map<String, String>): FrozenVersionProposal {
        val row = fetchAll("""
            WITH inventory AS MATERIALIZED (
                SELECT $candidateSql AS document
            ) SELECT document::text AS document,$inventoryDigestFunction(document) AS digest
              FROM inventory WHERE document IS NOT NULL
        """.trimIndent(), args + inventoryConfig).singleOrNull() ?: throw MigrationBatchConflict()
        return proposal(row)
    }

    private suspend fun DbContext.stored(): FrozenVersionProof? = fetchAll("""
        SELECT i.document::text AS document,i.inventory_digest AS digest,i.isolation_evidence_id
        FROM nd_frozen_version_inventory i JOIN nd_migration_control c USING (resource_id,migration_id)
        WHERE i.resource_id=:resource AND i.migration_id=:migration AND c.plan_digest=:plan AND $migrationRestoreOpen
          AND i.inventory_digest=$inventoryDigestFunction(i.document)
    """.trimIndent(), exactPlan).singleOrNull()?.let { FrozenVersionProof(proposal(it), it.string("isolation_evidence_id")) }

    private fun proposal(row: Row): FrozenVersionProposal {
        val document = Json.decodeFromString<FrozenVersionDocument>(row.string("document"))
        if (document.scope != scope || document.entries.size !in 1..100 || !document.validProfile() ||
            document.entries.zipWithNext().any { (first, second) -> first.objectKey >= second.objectKey })
            throw MigrationBatchConflict()
        return FrozenVersionProposal(document, row.string("digest"))
    }

    private suspend fun <R> transaction(work: suspend DbContext.() -> R): R = durableStorageBoundary {
        check(!sourceDb.inTransaction())
        sourceDb.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(lockMillis = 2_000, statementMillis = 5_000)
            finishMigrationWork(work)
        }
    }
}

/** Optional preflight for generic retirement: V062 also enforces this in PostgreSQL. */
internal suspend fun DbContext.requiresFrozenVersionRetirement(plan: MigrationCutoverPlan): Boolean {
    if (!fetchAll("SELECT to_regprocedure('public.nd_frozen_version_source_pinned(text,text)') IS NOT NULL AS installed")
            .single().boolean("installed")) return false
    return fetchAll("SELECT nd_frozen_version_source_pinned(:resource,:migration) AS pinned",
        mapOf("resource" to plan.sourceResource, "migration" to plan.migration)).single().boolean("pinned")
}

package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

data class MigrationAuthority(val migration: String, val planDigest: String, val controllerToken: String)

data class MigrationBatch(val id: String, val requestDigest: String, val expectedVersion: Long,
    val cursor: Long, val nextCursor: Long)

@Serializable
data class MigrationPayloadBinding(val slot: String, val tenant: String, val objectKey: String, val digest: String, val sizeBytes: Long)

@Serializable
data class MigrationOwnedPayload(val binding: MigrationPayloadBinding, val owner: String)

@Serializable
internal data class FrozenExternalPayload(val objectKey: String, val owner: String, val digest: String,
    val profile: MigrationExternalProfile, val retainUntilEpochMillis: Long, val multipartStore: String?)

internal data class PendingMigrationOwner(val owner: String, val sourceResource: String, val sourceTenant: String,
    val externalSource: FrozenExternalPayload? = null)

internal fun requireMigrationPayloadOwner(owner: String) {
    require(owner.length in 1..256 && '\u0000' !in owner && !owner.startsWith("neton-migration:"))
}

data class MigrationSourceIdentity(val resource: String, val table: String, val key: String, val consumer: String)
data class MigrationSourceRecord(val identity: MigrationSourceIdentity, val digest: String, val externalIdempotencyKey: String)
data class MigrationRecordMapping(val source: MigrationSourceRecord, val targetId: String, val created: Boolean)

@Serializable
data class MigrationBatchReceipt(val id: String, val receiptId: String, val cursor: Long, val manifestVersion: Long,
    val bindings: List<MigrationPayloadBinding> = emptyList())

/** Provision this identity on both databases; the canonical plan digest covers all of these fields. */
@Serializable
data class MigrationCutoverPlan(
    val migration: String, val planDigest: String, val sourceResource: String, val sourceEpoch: Long,
    val targetResource: String, val targetIncarnation: String, val targetEpoch: Long, val sourceSnapshotDigest: String,
    val outboxManaged: Boolean = false,
)

@Serializable
data class MigrationRetirementReceipt(val plan: MigrationCutoverPlan, val receiptId: String, val outboxManifest: String? = null)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class MigrationActivationReceipt(
    val plan: MigrationCutoverPlan, val retirementId: String, val receiptId: String,
    val manifestVersion: Long, val manifestDigest: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val activationGroup: String? = null,
)

class MigrationBatchConflict : IllegalStateException("Migration batch conflicts with its committed identity or current checkpoint")

/** PostgreSQL batch commits and cutover for explicitly provisioned, already-frozen resources. */
class MigrationBatches(private val db: DbContext, private val resource: String) {
    init { require(db.dialect is PostgresDialect && resource.length in 1..128) }

    /** Import one authenticated frozen Outbox page and advance the existing batch checkpoint atomically. */
    suspend fun copyOutbox(authority: MigrationAuthority, plan: MigrationCutoverPlan, batch: MigrationBatch,
        page: OutboxCopyPage): MigrationBatchReceipt {
        check(!db.inTransaction()) { "Outbox copy owns its transaction boundary" }
        requirePlan(plan, resource == plan.targetResource)
        requireAuthorityPlan(authority, plan)
        if (!plan.outboxManaged || batch.requestDigest != page.digest) throw MigrationBatchConflict()
        OutboxCopy.validatePage(db, page)
        db.cutover(plan)
        return commitPage(authority, batch, verifyPage = {
            OutboxCopy.requireClosedWriter(this, plan)
            OutboxCopy.verifyInstalledPage(this, batch, page)
            if (OutboxCopy.export(this, page.after, (batch.nextCursor - batch.cursor).toInt()) != page)
                throw MigrationBatchConflict()
        }) {
            cutover(plan)
            OutboxCopy.requireClosedWriter(this, plan)
            OutboxCopy.applyPage(this, plan, batch, page)
        }
    }

    /** Open the standby in the very transaction committing activation, after verifying every copied row. */
    suspend fun activateOutbox(authority: MigrationAuthority, plan: MigrationCutoverPlan, version: Long, digest: String,
        readTrustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?): MigrationActivationReceipt =
        activateOutbox(authority, plan, version, digest, readTrustedRetirement, null)

    suspend fun activateGroupedOutbox(authority: MigrationAuthority, member: MigrationGroupMember,
        barrier: MigrationActivationBarrier): MigrationActivationReceipt = activateOutbox(authority, member.plan,
        member.manifestVersion, member.manifestDigest, { barrier.retirement(member) }, barrier)

    private suspend fun activateOutbox(authority: MigrationAuthority, plan: MigrationCutoverPlan, version: Long, digest: String,
        readTrustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
        barrier: MigrationActivationBarrier?): MigrationActivationReceipt {
        if (!plan.outboxManaged || digest != plan.sourceSnapshotDigest) throw MigrationBatchConflict()
        return activatePlan(authority, plan, version, digest, {
            readTrustedRetirement(it)?.takeIf { proof -> proof.outboxManifest == digest }
        }, barrier, checkInstalled = {
            if (fetchAll("""
                SELECT 1 FROM nd_outbox_writer WHERE singleton AND resource_id=:resource AND generation=:epoch
                  AND writable AND drain_deadline IS NULL
            """.trimIndent(), mapOf("resource" to plan.targetResource, "epoch" to plan.targetEpoch)).isEmpty() ||
                OutboxCopy.manifest(this, installedTarget = true) != digest) throw MigrationBatchConflict()
        }) {
            OutboxCopy.requireClosedWriter(this, plan)
            if (OutboxCopy.manifest(this) != digest) throw MigrationBatchConflict()
            OutboxCopy.installContinuations(this, plan)
            check(execute("UPDATE nd_outbox_writer SET writable=true WHERE singleton") == 1L)
        }
    }

    /** Caller supplies a canonical digest and bounded local writes; never perform external I/O in [apply]. */
    suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, apply: suspend DbContext.() -> Unit): MigrationBatchReceipt =
        commit(authority, batch, emptyList(), emptyList()) { apply() }

    // Run only for a new page, after deferred checkpoint writes and before returning its receipt.
    internal suspend fun commitPage(authority: MigrationAuthority, batch: MigrationBatch,
        verifyPage: suspend DbContext.() -> Unit, apply: suspend DbContext.() -> Unit): MigrationBatchReceipt =
        commit(authority, batch, emptyList(), emptyList(), null, null, { apply() }, verifyPage = verifyPage)

    /**
     * [MigrationBatch.requestDigest] includes logical slots/content and source records, not attempt keys.
     * For a new batch, [attempt] must contain only fresh, managed catalog objects staged after verifying
     * their immutable bytes (including size). [apply] may import new mappings or reuse existing IDs, but
     * must preserve external keys and must not perform external I/O. A replay never invokes [apply].
     */
    suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, attempt: List<MigrationPayloadBinding>,
        records: List<MigrationSourceRecord>, apply: suspend DbContext.(List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt =
        commit(authority, batch, attempt, records, null, null, apply)

    internal suspend fun commitPayloadCopy(authority: MigrationAuthority, batch: MigrationBatch, binding: MigrationPayloadBinding,
        records: List<MigrationSourceRecord>, retainUntilEpochMillis: Long?, targetOwner: PendingMigrationOwner?,
        apply: suspend DbContext.(List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt =
        commit(authority, batch, listOf(binding), records, retainUntilEpochMillis, targetOwner, apply)

    internal suspend fun commitFrozenVersionCopy(authority: MigrationAuthority, batch: MigrationBatch,
        binding: FrozenVersionCopyBinding, owner: PendingMigrationOwner, records: List<MigrationSourceRecord>,
        admit: suspend DbContext.() -> Unit, apply: suspend DbContext.(List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt =
        commit(authority, batch, listOf(binding.target), records, binding.source.retainUntilEpochMillis, owner, apply,
            binding, admit)

    private suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, attempt: List<MigrationPayloadBinding>,
        records: List<MigrationSourceRecord>, retainUntilEpochMillis: Long?, targetOwner: PendingMigrationOwner?,
        apply: suspend DbContext.(List<MigrationRecordMapping>) -> Unit, frozen: FrozenVersionCopyBinding? = null,
        admitFrozen: (suspend DbContext.() -> Unit)? = null,
        verifyPage: (suspend DbContext.() -> Unit)? = null): MigrationBatchReceipt {
        require(batch.id.length in 1..128 && hash(batch.requestDigest))
        require(batch.cursor >= 0 && batch.nextCursor > batch.cursor && batch.expectedVersion in 0..<Long.MAX_VALUE)
        return controlled(authority, terminalPhase = if (frozen != null) "ACTIVATED" else null) { control ->
            if (control.boolean("cutover_source") || control.boolean("frozen_version_target") != (frozen != null) ||
                (frozen != null && control.string("controller_token") != authority.controllerToken)) throw MigrationBatchConflict()
            val query = scope(authority) + ("batch" to batch.id)
            val previous = fetchAll("""
                SELECT request_digest,cursor_before,cursor_after,manifest_version,receipt_id::text AS receipt
                FROM nd_migration_batch WHERE resource_id=:resource AND migration_id=:migration AND batch_id=:batch
            """.trimIndent(), query).singleOrNull()
            if (previous != null) {
                if (previous.string("request_digest") != batch.requestDigest || previous.long("cursor_before") != batch.cursor ||
                    previous.long("cursor_after") != batch.nextCursor || previous.long("manifest_version") != batch.expectedVersion + 1)
                    throw MigrationBatchConflict()
                val bindings = fetchAll("""
                    SELECT slot,tenant,object_key::text AS object_key,digest,size_bytes FROM nd_migration_batch_payload
                    WHERE resource_id=:resource AND migration_id=:migration AND batch_id=:batch
                """.trimIndent(), query).map { row ->
                    MigrationPayloadBinding(row.string("slot"), row.string("tenant"), row.string("object_key"),
                        row.string("digest"), row.long("size_bytes"))
                }.sortedBy { it.slot }
                return@controlled MigrationBatchReceipt(batch.id, previous.string("receipt"), previous.long("cursor_after"),
                    previous.long("manifest_version"), bindings)
            }
            if (control.string("phase") != "FROZEN" || control.long("cursor_pos") != batch.cursor ||
                control.long("manifest_version") != batch.expectedVersion)
                throw MigrationBatchConflict()
            if (admitFrozen != null) admitFrozen()
            require(attempt.size <= 100 && attempt.distinctBy { it.slot }.size == attempt.size &&
                attempt.distinctBy { it.objectKey }.size == attempt.size)
            require(records.size <= 1000 && records.distinctBy { it.identity }.size == records.size)
            val version = batch.expectedVersion + 1
            val receipt = fetchAll("""
                INSERT INTO nd_migration_batch(resource_id,migration_id,batch_id,request_digest,cursor_before,cursor_after,manifest_version)
                VALUES (:resource,:migration,:batch,:digest,:before,:after,:version) RETURNING receipt_id::text AS receipt
            """.trimIndent(), query + mapOf("digest" to batch.requestDigest, "before" to batch.cursor, "after" to batch.nextCursor,
                "version" to version)).single().string("receipt")
            // Catalog collectors also lock the payload row; acquire multiple keys in a stable order.
            val bindings = attempt.sortedBy { it.objectKey }
                .map { bindPayload(query, receipt, it, retainUntilEpochMillis, targetOwner, frozen) }.sortedBy { it.slot }
            val payloads = payloadCheckpoint(query, receipt, bindings.size, targetOwner, retainUntilEpochMillis)
            val mappings = records.map { mapSource(query, it) }
            apply(mappings.toList())
            requireCallbackExit()
            if (execute("""
                UPDATE nd_migration_control SET cursor_pos=:cursor,manifest_version=:version,verified_version=NULL,verified_digest=NULL
                WHERE resource_id=:resource AND migration_id=:migration AND phase='FROZEN'
                  AND cursor_pos=:before AND manifest_version=:previous
            """.trimIndent(), scope(authority) + mapOf("cursor" to batch.nextCursor, "version" to version,
                "before" to batch.cursor, "previous" to batch.expectedVersion)) != 1L) throw MigrationBatchConflict()
            flushDurableWrites()
            verifyPage?.invoke(this)
            if (payloads != payloadCheckpoint(query, receipt, bindings.size, targetOwner, retainUntilEpochMillis))
                throw MigrationBatchConflict()
            checkCheckpoint(authority, batch, receipt, bindings, mappings, control)
            MigrationBatchReceipt(batch.id, receipt, batch.nextCursor, version, bindings)
        }
    }

    // Affected-row counts and RETURNING precede AFTER triggers. Check the installed
    // checkpoint under the original gate, without expiring a batch admitted while live.
    // An absent plan is a binding too: a local migration cannot become a grouped cutover inside a callback.
    private val sameCutover = """
        COALESCE((SELECT to_jsonb(p)::text FROM nd_migration_cutover p
            WHERE p.resource_id=:resource AND p.migration_id=:migration),'')=:binding
    """.trimIndent()

    private suspend fun DbContext.checkCheckpoint(authority: MigrationAuthority, batch: MigrationBatch, receipt: String,
        bindings: List<MigrationPayloadBinding>, mappings: List<MigrationRecordMapping>, control: Row) {
        val expected = JsonArray(mappings.map { mapping ->
            val record = mapping.source
            val id = record.identity
            JsonArray(listOf(id.resource, id.table, id.key, id.consumer, record.digest,
                record.externalIdempotencyKey, mapping.targetId).map { JsonPrimitive(it) } + JsonPrimitive(mapping.created))
        })
        val rows = fetchAll("""
            SELECT b.receipt_id::text AS receipt,p.slot,p.tenant,p.object_key::text AS object_key,p.digest,p.size_bytes
            FROM nd_migration_control c JOIN nd_migration_batch b USING(resource_id,migration_id)
            LEFT JOIN nd_migration_batch_payload p USING(resource_id,migration_id,batch_id)
            WHERE c.resource_id=:resource AND c.migration_id=:migration AND b.batch_id=:batch
              AND c.plan_digest=:plan AND c.controller_token=:token AND c.phase='FROZEN'
              AND c.controller_until=CAST(:cutoff AS timestamptz)
              AND $sameCutover
              AND $migrationRestoreOpen
              AND c.verified_version IS NULL AND c.verified_digest IS NULL
              AND c.cursor_pos=:after AND c.manifest_version=:version
              AND b.request_digest=:digest AND b.cursor_before=:before AND b.cursor_after=c.cursor_pos
              AND b.manifest_version=c.manifest_version AND b.receipt_id=CAST(:receipt AS uuid)
              AND NOT EXISTS (
                  SELECT FROM jsonb_array_elements(CAST(:records AS jsonb)) e
                  LEFT JOIN nd_migration_mapping m ON m.resource_id=:resource AND m.migration_id=:migration
                    AND m.source_resource=e->>0 AND m.source_table=e->>1 AND m.source_key=e->>2 AND m.source_consumer=e->>3
                  WHERE m.target_id IS NULL OR m.record_digest<>e->>4 OR m.external_idempotency_key<>e->>5
                    OR m.target_id::text<>e->>6 OR (m.batch_id=:batch)<>(e->>7)::boolean
              )
            LIMIT 101
        """.trimIndent(), scope(authority) + mapOf("batch" to batch.id, "plan" to authority.planDigest,
            "token" to authority.controllerToken, "cutoff" to control.string("cutoff"), "binding" to control.string("binding"),
            "after" to batch.nextCursor, "version" to batch.expectedVersion + 1,
            "digest" to batch.requestDigest, "before" to batch.cursor, "receipt" to receipt, "records" to expected.toString()))
        if (rows.isEmpty() || rows.mapNotNull { row ->
                row.stringOrNull("slot")?.let { MigrationPayloadBinding(it, row.string("tenant"), row.string("object_key"),
                    row.string("digest"), row.long("size_bytes")) }
            }.sortedBy { it.slot } != bindings) throw MigrationBatchConflict()
    }

    // A batch receipt is also a promise that the copied bytes are still pinned. Check both
    // sides of the application callback, including deferred writes caused by the cursor update.
    private suspend fun DbContext.payloadCheckpoint(query: Map<String, String>, receipt: String, count: Int,
        owner: PendingMigrationOwner?, retention: Long?): List<String> {
        if (count == 0) return emptyList()
        // The original unowned profile predates the direct, multipart and V051 owner columns.
        val rows = fetchAll("""
            SELECT jsonb_build_array(p,d.retain_until,d.upload_token)::text AS witness
            FROM nd_migration_batch_payload p JOIN nd_payload d USING(tenant,object_key)
            JOIN nd_payload_ref r USING(tenant,object_key)
            WHERE p.resource_id=:resource AND p.migration_id=:migration AND p.batch_id=:batch
              AND r.owner=:pin AND d.digest=p.digest AND d.upload_phase='SETTLED'
              AND (to_jsonb(d)->>'integrity_problem') IS NULL AND NOT d.cleanup_final
              AND (to_jsonb(d)->>'multipart_owner') IS NULL AND (to_jsonb(d)->>'direct_owner') IS NULL
              AND d.state=:state AND COALESCE((to_jsonb(d)->>'migration_owner_pending')::boolean,false)=:pending
              AND (to_jsonb(p)->>'target_owner') IS NOT DISTINCT FROM NULLIF(:owner,'')
              AND (to_jsonb(d)->>'migration_bound_owner') IS NOT DISTINCT FROM (to_jsonb(p)->>'target_owner')
              AND (to_jsonb(p)->>'owner_source_resource') IS NOT DISTINCT FROM NULLIF(:source,'')
              AND (to_jsonb(p)->>'owner_source_tenant') IS NOT DISTINCT FROM NULLIF(:source_tenant,'')
              AND (NOT :pending OR NOT EXISTS (
                  SELECT FROM nd_payload_ref x WHERE x.tenant=d.tenant AND x.object_key=d.object_key AND x.owner<>r.owner
              ))
              ${if (retention == null) "" else "AND d.retain_until>=TIMESTAMPTZ 'epoch' + CAST(CAST(:retain_ms AS bigint) || ' milliseconds' AS interval)"}
            ORDER BY p.slot LIMIT 101
        """.trimIndent(), query + mapOf("pin" to "neton-migration:$receipt",
            "state" to if (owner == null) "LIVE" else "STAGED", "pending" to (owner != null),
            "owner" to owner?.owner.orEmpty(), "source" to owner?.sourceResource.orEmpty(),
            "source_tenant" to owner?.sourceTenant.orEmpty()) +
            (retention?.let { mapOf("retain_ms" to it) } ?: emptyMap()))
        if (rows.size != count) throw MigrationBatchConflict()
        return rows.map { it.string("witness") }
    }

    private suspend fun DbContext.bindPayload(query: Map<String, String>, receipt: String,
        binding: MigrationPayloadBinding, retainUntilEpochMillis: Long?, targetOwner: PendingMigrationOwner?,
        frozen: FrozenVersionCopyBinding?): MigrationPayloadBinding {
        require(binding.slot.length in 1..128 && binding.tenant.length in 1..128 &&
            uuid.matches(binding.objectKey) && hash(binding.digest) && binding.sizeBytes >= 0)
        val key = mapOf("tenant" to binding.tenant, "key" to binding.objectKey)
        val payload = fetchAll("""
            SELECT state,upload_phase,digest FROM nd_payload
            WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) FOR UPDATE
        """.trimIndent(), key).singleOrNull() ?: throw MigrationBatchConflict()
        if (payload.string("upload_phase") != "SETTLED") throw MigrationBatchConflict()
        if (frozen == null) {
            if (payload.string("state") != "STAGED" || payload.string("digest") != binding.digest)
                throw MigrationBatchConflict()
        } else {
            // Check expiry after locking, and never stage a losing attempt outside the controller transaction.
            if (execute("""
                UPDATE nd_payload SET state='STAGED',digest=:digest
                WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) AND upload_token=CAST(:token AS uuid)
                  AND state='UPLOADING' AND upload_phase='SETTLED' AND upload_until>clock_timestamp()
                  AND direct_owner IS NULL AND multipart_owner IS NULL AND provider_version IS NULL
                  AND NOT cleanup_final AND integrity_problem IS NULL AND migration_bound_owner IS NULL
            """.trimIndent(), key + mapOf("token" to frozen.uploadToken, "digest" to binding.digest)) != 1L)
                throw MigrationBatchConflict()
        }
        val ownerColumn = if (targetOwner == null) "" else ",target_owner,owner_source_resource,owner_source_tenant"
        val ownerValue = if (targetOwner == null) "" else ",:owner,:owner_source,:owner_tenant"
        val external = targetOwner?.externalSource
        val externalColumns = if (external == null) "" else
            ",source_object_key,source_owner,source_profile,source_retain_until_ms,source_multipart_store"
        val externalValues = if (external == null) "" else
            ",CAST(:source_key AS uuid),:source_owner,:source_profile,:source_retention,NULLIF(:source_store,'')"
        val frozenColumns = if (frozen == null) "" else ",frozen_inventory_digest,frozen_source_version,frozen_source_store"
        val frozenValues = if (frozen == null) "" else ",:inventory,NULLIF(:provider_version,''),:frozen_store"
        val args = query + key + mapOf("slot" to binding.slot, "digest" to binding.digest, "size" to binding.sizeBytes)
        val ownerArgs = targetOwner?.let {
            mapOf("owner" to it.owner, "owner_source" to it.sourceResource, "owner_tenant" to it.sourceTenant)
        }.orEmpty()
        val externalArgs = external?.let {
            require(it.digest == binding.digest && it.retainUntilEpochMillis == retainUntilEpochMillis)
            mapOf("source_key" to it.objectKey, "source_owner" to it.owner, "source_profile" to it.profile.name,
                "source_retention" to it.retainUntilEpochMillis, "source_store" to it.multipartStore.orEmpty())
        }.orEmpty()
        val frozenArgs = frozen?.let {
            mapOf("inventory" to it.input.inventoryDigest, "provider_version" to it.source.providerVersion.orEmpty(),
                "frozen_store" to it.source.store)
        }.orEmpty()
        if (execute("""
            INSERT INTO nd_migration_batch_payload(resource_id,migration_id,batch_id,slot,tenant,object_key,digest,size_bytes$ownerColumn$externalColumns$frozenColumns)
            VALUES (:resource,:migration,:batch,:slot,:tenant,CAST(:key AS uuid),:digest,:size$ownerValue$externalValues$frozenValues)
            ON CONFLICT (object_key) DO NOTHING
        """.trimIndent(), args + ownerArgs + externalArgs + frozenArgs) != 1L)
            throw MigrationBatchConflict()
        val pin = "neton-migration:$receipt"
        if (targetOwner == null) {
            if (!PayloadCatalog(this, binding.tenant).pinMigrationBatch(binding.objectKey, receipt)) throw MigrationBatchConflict()
        } else {
            requireMigrationPayloadOwner(targetOwner.owner)
            check(execute("""
                UPDATE nd_payload SET migration_bound_owner=:owner,migration_owner_pending=true
                WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) AND migration_bound_owner IS NULL
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_ref WHERE tenant=:tenant AND object_key=CAST(:key AS uuid))
            """.trimIndent(), key + ("owner" to targetOwner.owner)) == 1L)
            check(execute("""
                INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (:tenant,CAST(:key AS uuid),:pin)
            """.trimIndent(), key + ("pin" to pin)) == 1L)
        }
        if (retainUntilEpochMillis != null) check(execute("""
            UPDATE nd_payload SET retain_until=GREATEST(retain_until,
                TIMESTAMPTZ 'epoch' + CAST(CAST(:retain_ms AS bigint) || ' milliseconds' AS interval))
            WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
        """.trimIndent(), key + ("retain_ms" to retainUntilEpochMillis)) == 1L)
        return binding
    }

    private data class PendingOwnerRow(val pending: PendingOwner, val source: FrozenExternalPayload?,
        val cursorBefore: Long, val cursorAfter: Long)

    internal suspend fun ownerManifest(authority: MigrationAuthority, plan: MigrationCutoverPlan, sourceTenant: String,
        tenant: String): String {
        requireAuthorityPlan(authority, plan)
        requirePlan(plan, resource == plan.targetResource)
        return controlled(authority, exclusive = true) {
            cutover(plan)
            ownerManifestDigest(pendingOwners(authority, plan.sourceResource, sourceTenant, tenant))
        }
    }

    internal suspend fun closedExternalOwnerManifest(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        sourceTenant: String, targetTenant: String): String =
        withClosedExternalOwners(authority, plan, sourceTenant, targetTenant) { closedExternalDigest(it) }

    internal suspend fun closedExternalSources(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        sourceTenant: String, targetTenant: String, manifestDigest: String): List<FrozenExternalPayload> =
        withClosedExternalOwners(authority, plan, sourceTenant, targetTenant) {
            if (closedExternalDigest(it) != manifestDigest) throw MigrationBatchConflict()
            it.owners.map { entry -> entry.source }
        }

    private suspend fun <T> withClosedExternalOwners(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        sourceTenant: String, targetTenant: String, read: suspend DbContext.(ClosedExternalOwners) -> T): T {
        requireAuthorityPlan(authority, plan)
        requirePlan(plan, resource == plan.targetResource && !plan.outboxManaged)
        return controlled(authority, exclusive = true) {
            cutover(plan)
            read(closedExternalOwners(authority, plan.sourceResource, sourceTenant, targetTenant))
        }
    }

    internal suspend fun DbContext.publishPayloadOwners(authority: MigrationAuthority, sourceResource: String, sourceTenant: String,
        tenant: String, digest: String,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit) {
        val owners = pendingOwners(authority, sourceResource, sourceTenant, tenant)
        if (ownerManifestDigest(owners) != digest) throw MigrationBatchConflict()
        // The app locks and publishes its owners before any of the payload rows are locked.
        install(owners.map { it.payload })
        if (pendingOwners(authority, sourceResource, sourceTenant, tenant) != owners) throw MigrationBatchConflict()
        publishOwners(tenant, owners)
    }

    /** Use only inside activatePlan's target transaction. [install] must use local SQL only. */
    internal suspend fun DbContext.publishClosedExternalPayloadOwners(authority: MigrationAuthority, sourceResource: String,
        sourceTenant: String, targetTenant: String, digest: String,
        install: suspend DbContext.(List<MigrationOwnedPayload>) -> Unit) {
        check(inTransaction())
        val manifest = closedExternalOwners(authority, sourceResource, sourceTenant, targetTenant)
        if (closedExternalDigest(manifest) != digest) throw MigrationBatchConflict()
        val owners = manifest.owners.map { it.pending }
        install(owners.map { it.payload })
        // Keep the app-owner -> payload lock order and make the final recheck stable through publication.
        val locked = fetchAll("""
            SELECT o.object_key FROM nd_migration_batch_payload p JOIN nd_payload o USING (tenant,object_key)
            WHERE p.resource_id=:resource AND p.migration_id=:migration AND p.source_object_key IS NOT NULL
            ORDER BY o.object_key FOR UPDATE OF o
        """.trimIndent(), scope(authority))
        if (locked.size != owners.size || closedExternalOwners(authority, sourceResource, sourceTenant, targetTenant) != manifest)
            throw MigrationBatchConflict()
        publishOwners(targetTenant, owners)
    }

    private suspend fun DbContext.publishOwners(tenant: String, owners: List<PendingOwner>) =
        publishFrozenVersionOwners(tenant, owners.map { it.payload to it.receipt })

    internal suspend fun DbContext.publishFrozenVersionOwners(tenant: String, owners: List<Pair<MigrationOwnedPayload, String>>) {
        for ((payload, receipt) in owners.sortedBy { it.first.binding.objectKey }) {
            val key = mapOf("tenant" to tenant, "key" to payload.binding.objectKey,
                "pin" to "neton-migration:$receipt", "owner" to payload.owner)
            if (execute("""
                UPDATE nd_payload SET state='LIVE',migration_owner_pending=false
                WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
                  AND migration_bound_owner=:owner AND migration_owner_pending AND state='STAGED'
            """.trimIndent(), key - "pin") != 1L) throw MigrationBatchConflict()
            check(execute("""
                INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (:tenant,CAST(:key AS uuid),:owner)
            """.trimIndent(), key - "pin") == 1L)
            check(execute("""
                DELETE FROM nd_payload_ref WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) AND owner=:pin
            """.trimIndent(), key - "owner") == 1L)
        }
    }

    private suspend fun DbContext.pendingOwners(authority: MigrationAuthority, sourceResource: String, sourceTenant: String,
        tenant: String): List<PendingOwner> = loadPendingOwners(authority, sourceResource, sourceTenant, tenant,
        closedExternal = false).map { it.pending }

    private suspend fun DbContext.closedExternalOwners(authority: MigrationAuthority, sourceResource: String,
        sourceTenant: String, targetTenant: String): ClosedExternalOwners {
        val owners = loadPendingOwners(authority, sourceResource, sourceTenant, targetTenant, closedExternal = true).map {
            ClosedExternalOwner(it.pending, it.source ?: throw MigrationBatchConflict(), it.cursorBefore, it.cursorAfter)
        }
        if (owners.distinctBy { it.source.objectKey }.size != owners.size) throw MigrationBatchConflict()
        return ClosedExternalOwners(sourceResource, sourceTenant, owners)
    }

    private suspend fun DbContext.loadPendingOwners(authority: MigrationAuthority, sourceResource: String, sourceTenant: String,
        tenant: String, closedExternal: Boolean): List<PendingOwnerRow> {
        val sourceFields = if (closedExternal) """
            p.source_object_key::text AS source_key,p.source_owner,p.source_profile,p.source_retain_until_ms,
            p.source_multipart_store,c.manifest_version AS current_version,c.cursor_pos AS current_cursor,
        """.trimIndent() else "to_jsonb(p)->>'source_object_key' AS source_key,"
        val sourceRetention = if (closedExternal) "AND p.object_key IS NOT NULL AND o.object_key IS NOT NULL " +
            "AND isfinite(o.retain_until) AND " +
            "extract(epoch FROM o.retain_until)*1000>=p.source_retain_until_ms" else ""
        val bindings = if (closedExternal) """
            FROM nd_migration_batch b JOIN nd_migration_control c USING (resource_id,migration_id)
            LEFT JOIN nd_migration_batch_payload p USING (resource_id,migration_id,batch_id)
            LEFT JOIN nd_payload o ON (o.tenant,o.object_key)=(p.tenant,p.object_key)
        """.trimIndent() else """
            FROM nd_migration_batch_payload p JOIN nd_migration_batch b USING (resource_id,migration_id,batch_id)
            JOIN nd_payload o USING (tenant,object_key)
        """.trimIndent()
        val rows = fetchAll("""
            SELECT b.batch_id,p.slot,p.tenant,p.object_key::text AS object_key,p.digest,p.size_bytes,p.target_owner,
                b.receipt_id::text AS receipt,b.manifest_version,b.request_digest,p.owner_source_resource,p.owner_source_tenant,
                b.cursor_before,b.cursor_after,$sourceFields
                extract(epoch FROM o.retain_until)::text AS retention,
                (o.state='STAGED' AND o.upload_phase='SETTLED' AND o.migration_owner_pending
                 AND o.migration_bound_owner=p.target_owner AND o.digest=p.digest
                 AND to_jsonb(o)->>'integrity_problem' IS NULL $sourceRetention
                 AND EXISTS (SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(o.tenant,o.object_key)
                   AND r.owner='neton-migration:'||b.receipt_id::text)
                 AND NOT EXISTS (SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(o.tenant,o.object_key)
                   AND r.owner<>'neton-migration:'||b.receipt_id::text)) IS TRUE AS valid
            $bindings
            WHERE b.resource_id=:resource AND b.migration_id=:migration
            ORDER BY b.batch_id COLLATE "C",p.slot COLLATE "C" LIMIT 101
        """.trimIndent(), scope(authority))
        if (rows.size !in 1..100) throw MigrationBatchConflict()
        if (closedExternal) {
            var cursor = 0L
            for ((index, row) in rows.sortedBy { it.long("manifest_version") }.withIndex()) {
                if (row.long("manifest_version") != index + 1L || row.long("cursor_before") != cursor)
                    throw MigrationBatchConflict()
                cursor = row.long("cursor_after")
            }
            if (rows.distinctBy { it.string("batch_id") }.size != rows.size ||
                rows.first().long("current_version") != rows.size.toLong() || rows.first().long("current_cursor") != cursor)
                throw MigrationBatchConflict()
        }
        return rows.map { row ->
            val owner = row.stringOrNull("target_owner") ?: throw MigrationBatchConflict()
            val sourceKey = row.stringOrNull("source_key")
            if (row.string("tenant") != tenant || !row.boolean("valid") ||
                row.stringOrNull("owner_source_resource") != sourceResource ||
                row.stringOrNull("owner_source_tenant") != sourceTenant ||
                (sourceKey != null) != closedExternal) throw MigrationBatchConflict()
            val binding = MigrationPayloadBinding(row.string("slot"), tenant, row.string("object_key"), row.string("digest"),
                row.long("size_bytes"))
            val pending = PendingOwner(MigrationOwnedPayload(binding, owner), row.string("batch_id"), row.string("receipt"),
                row.long("manifest_version"), row.string("request_digest"), row.string("retention"))
            val source = sourceKey?.let {
                FrozenExternalPayload(it, row.string("source_owner"), binding.digest,
                    MigrationExternalProfile.valueOf(row.string("source_profile")), row.long("source_retain_until_ms"),
                    row.stringOrNull("source_multipart_store"))
            }
            PendingOwnerRow(pending, source, row.long("cursor_before"), row.long("cursor_after"))
        }
    }

    private suspend fun DbContext.mapSource(query: Map<String, String>, record: MigrationSourceRecord): MigrationRecordMapping {
        val (resource, table, key, consumer) = record.identity
        require(listOf(resource, table, key, consumer, record.externalIdempotencyKey).all { it.length in 1..256 } && hash(record.digest))
        val source = query + mapOf("source_resource" to resource, "source_table" to table, "source_key" to key, "consumer" to consumer)
        val previous = fetchAll("""
            SELECT target_id::text AS target_id,record_digest,external_idempotency_key FROM nd_migration_mapping
            WHERE resource_id=:resource AND migration_id=:migration AND source_resource=:source_resource
              AND source_table=:source_table AND source_key=:source_key AND source_consumer=:consumer
        """.trimIndent(), source - "batch").singleOrNull()
        if (previous != null) {
            if (previous.string("record_digest") != record.digest || previous.string("external_idempotency_key") != record.externalIdempotencyKey)
                throw MigrationBatchConflict()
            return MigrationRecordMapping(record, previous.string("target_id"), created = false)
        }
        val id = fetchAll("""
            INSERT INTO nd_migration_mapping(resource_id,migration_id,batch_id,source_resource,source_table,source_key,
                source_consumer,record_digest,external_idempotency_key)
            VALUES (:resource,:migration,:batch,:source_resource,:source_table,:source_key,:consumer,:digest,:external_key)
            RETURNING target_id::text AS target_id
        """.trimIndent(), source + mapOf("digest" to record.digest, "external_key" to record.externalIdempotencyKey))
            .single().string("target_id")
        return MigrationRecordMapping(record, id, created = true)
    }

    /** Persist verification only if the independently checked data is still the current version. */
    suspend fun recordVerified(authority: MigrationAuthority, version: Long, digest: String): Boolean =
        recordVerifiedChecked(authority, version, digest) {}

    /** Lock the resource and controller before the domain. Re-read after deferred writes in the same transaction. */
    internal suspend fun recordVerifiedChecked(authority: MigrationAuthority, version: Long, digest: String,
        lockMillis: Int = 5_000,
        verifyDomain: suspend DbContext.() -> Unit): Boolean {
        require(hash(digest))
        return controlled(authority, lockMillis = lockMillis) { row ->
            verifyDomain()
            requireCallbackExit()
            if (row.boolean("frozen_version_target") || row.long("manifest_version") != version) return@controlled false
            if (execute("UPDATE nd_migration_control SET verified_version=:version,verified_digest=:digest WHERE resource_id=:resource AND migration_id=:migration",
                    scope(authority) + mapOf("version" to version, "digest" to digest)) != 1L) throw MigrationBatchConflict()
            checkManifest(authority, row, digest, activating = false)
            verifyDomain()
            requireCallbackExit()
            true
        }
    }

    /** Local-only activation; a registered cross-database plan must use [activate]. */
    suspend fun withVerifiedManifest(authority: MigrationAuthority, version: Long, digest: String,
        apply: suspend DbContext.() -> Unit): Boolean = controlled(authority, exclusive = true) { row ->
        if (row.boolean("cutover") || !verified(row, version, digest))
            return@controlled false
        apply()
        checkManifest(authority, row, digest, activating = true)
        true
    }

    private suspend fun DbContext.checkManifest(authority: MigrationAuthority, before: Row, digest: String,
        activating: Boolean) {
        requireCallbackExit()
        flushDurableWrites()
        if (fetchAll("""
            SELECT 1 FROM nd_migration_control WHERE resource_id=:resource AND migration_id=:migration
              AND plan_digest=:plan AND controller_token=:token AND controller_until=CAST(:cutoff AS timestamptz)
              AND manifest_version=:version AND cursor_pos=:cursor AND verified_version=manifest_version
              AND $sameCutover
              AND $migrationRestoreOpen
              AND verified_digest=:digest AND (phase='FROZEN' OR (:activating AND phase='ACTIVATED'))
        """.trimIndent(), scope(authority) + mapOf("plan" to authority.planDigest, "token" to authority.controllerToken,
            "cutoff" to before.string("cutoff"), "version" to before.long("manifest_version"),
            "binding" to before.string("binding"), "cursor" to before.long("cursor_pos"),
            "digest" to digest, "activating" to activating)).size != 1)
            throw MigrationBatchConflict()
    }

    /** Target-side reservation for a trusted source caller. Authorization belongs to the control channel. */
    suspend fun reservation(plan: MigrationCutoverPlan): MigrationCutoverPlan? = standbyReservation(plan)?.plan

    /** A continuation standby must return its original offer, not just echo the cutover plan. */
    suspend fun standbyReservation(plan: MigrationCutoverPlan): MigrationStandbyReservation? {
        check(!db.inTransaction())
        requirePlan(plan, resource == plan.targetResource)
        // Ordinary Outbox moves allow copying after retirement. A pinned recovery pool must
        // instead prove that the standby can take over its outstanding reservations first.
        if (plan.outboxManaged && OutboxContinuationTransfer.hasTargetOffer(db)) {
            return storageTransaction {
                execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                limitDurableWaits(lockMillis = 500, statementMillis = 2_000)
                if (!fetchAll("SELECT pg_try_advisory_xact_lock(hashtextextended(:gate,0)) AS held",
                        mapOf("gate" to "neton-durable:$resource")).single().boolean("held"))
                    throw MigrationBatchConflict()
                if (cutover(plan).string("phase") != "FROZEN") return@storageTransaction null
                OutboxCopy.requireClosedWriter(this, plan)
                OutboxContinuationTransfer.requireReady(this, plan)
                if (OutboxCopy.manifest(this) != plan.sourceSnapshotDigest) throw MigrationBatchConflict()
                MigrationStandbyReservation(plan,
                    OutboxContinuationTransfer.offer(this, "TARGET") ?: throw MigrationBatchConflict())
            }
        }
        return db.cutover(plan).takeIf {
            it.string("phase") == "FROZEN" &&
                (it.stringOrNull("closed_external_profile_digest") == null || it.stringOrNull("activation_group") != null) &&
                (it.stringOrNull("frozen_version_profile_digest") == null || frozenVersionReady(plan))
        }?.let { MigrationStandbyReservation(plan) }
    }

    internal suspend fun verifiedInboxReservation(plan: MigrationCutoverPlan,
        checkSnapshot: suspend DbContext.(Long) -> Unit): Boolean {
        check(!db.inTransaction())
        requirePlan(plan, resource == plan.targetResource && !plan.outboxManaged)
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(lockMillis = 2_000, statementMillis = 8_000)
            val args = mapOf("gate" to "neton-durable:$resource")
            if (!fetchAll("SELECT pg_try_advisory_xact_lock(hashtextextended(:gate,0)) AS held", args)
                    .single().boolean("held")) throw MigrationBatchConflict()
            if (cutover(plan).string("phase") != "FROZEN") return@storageTransaction false
            val version = fetchAll("""
                SELECT manifest_version FROM nd_migration_control
                WHERE resource_id=:resource AND migration_id=:migration AND phase='FROZEN'
                  AND verified_version=manifest_version AND verified_digest=:digest FOR SHARE
            """.trimIndent(), mapOf("resource" to resource, "migration" to plan.migration,
                "digest" to plan.sourceSnapshotDigest)).singleOrNull() ?: return@storageTransaction false
            checkSnapshot(version.long("manifest_version"))
            requireCallbackExit()
            true
        }
    }

    /** Authoritative source lookup. A null means the matching source plan is still frozen, not redirected. */
    suspend fun retirement(plan: MigrationCutoverPlan): MigrationRetirementReceipt? {
        check(!db.inTransaction())
        requirePlan(plan, resource == plan.sourceResource)
        return retirementReceipt(plan, receiptSnapshot(plan, includeGroupedEvidence = false))
    }

    /**
     * A new retirement requires a reservation read from the preconfigured trusted target, never supplied by
     * the operator. No network I/O runs under the gate. On unknown commit, query [retirement] for this plan.
     */
    suspend fun retire(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        readTrustedReservation: suspend (MigrationCutoverPlan) -> MigrationCutoverPlan?,
    ): MigrationRetirementReceipt {
        if (plan.outboxManaged) throw MigrationBatchConflict()
        return retirePlan(authority, plan) { key -> readTrustedReservation(key)?.let { MigrationStandbyReservation(it) } }
    }

    suspend fun retireOutbox(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        readTrustedReservation: suspend (MigrationCutoverPlan) -> MigrationCutoverPlan?): MigrationRetirementReceipt {
        if (!plan.outboxManaged) throw MigrationBatchConflict()
        return retirePlan(authority, plan) { key -> readTrustedReservation(key)?.let { MigrationStandbyReservation(it) } }
    }

    /** Read [standbyReservation] from the configured target before taking the source gate. */
    suspend fun retireReservedOutbox(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        readTrustedReservation: suspend (MigrationCutoverPlan) -> MigrationStandbyReservation?): MigrationRetirementReceipt {
        if (!plan.outboxManaged) throw MigrationBatchConflict()
        return retirePlan(authority, plan, readTrustedReservation = readTrustedReservation)
    }

    internal suspend fun retirePool(authority: MigrationAuthority, plan: ResultPoolMigrationPlan,
        pool: ResultPoolMigration, readTrustedReservation: suspend (ResultPoolMigrationPlan) -> ResultPoolMigrationPlan?
    ): MigrationRetirementReceipt = retirePlan(authority, plan.cutover, { pool.checkFrozenPool(this, plan) }) {
        readTrustedReservation(plan)?.takeIf { it == plan }?.let { MigrationStandbyReservation(it.cutover) }
    }

    internal suspend fun retireInbox(authority: MigrationAuthority, plan: InboxMigrationPlan,
        inbox: InboxMigration, readTrustedReservation: suspend (InboxMigrationPlan) -> InboxMigrationPlan?
    ): MigrationRetirementReceipt = retirePlan(authority, plan.cutover, checkInbox = { inbox.checkFrozenInbox(this, plan) }) {
        readTrustedReservation(plan)?.takeIf { it == plan }?.let { MigrationStandbyReservation(it.cutover) }
    }

    private suspend fun retirePlan(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        checkPool: (suspend DbContext.() -> Unit)? = null,
        checkInbox: (suspend DbContext.() -> Unit)? = null,
        readTrustedReservation: suspend (MigrationCutoverPlan) -> MigrationStandbyReservation?,
    ): MigrationRetirementReceipt {
        requireAuthorityPlan(authority, plan)
        val prior = retirement(plan)
        if (!plan.outboxManaged && db.requiresFrozenVersionRetirement(plan)) throw MigrationBatchConflict()
        if (prior != null) return prior
        val proof = readTrustedReservation(plan) ?: throw MigrationBatchConflict()
        if (proof.plan != plan) throw MigrationBatchConflict()
        return controlled(authority, exclusive = true, terminalPhase = "RETIRED") { control ->
            val row = cutover(plan)
            if (!plan.outboxManaged && requiresFrozenVersionRetirement(plan)) throw MigrationBatchConflict()
            retirementReceipt(plan, row)?.let { return@controlled it }
            if (!verified(control, control.long("manifest_version"), plan.sourceSnapshotDigest))
                throw MigrationBatchConflict()
            if (plan.outboxManaged) OutboxCopy.requireFrozenSource(this, plan, proof.continuation)
            else {
                if (isResultPoolSource(resource) != (checkPool != null)) throw MigrationBatchConflict()
                if (checkPool != null) checkPool.invoke(this)
                else {
                    if (isInboxSource(resource) != (checkInbox != null)) throw MigrationBatchConflict()
                    checkInbox?.invoke(this)
                }
            }
            val manifest = plan.sourceSnapshotDigest.takeIf { plan.outboxManaged }
            val receipt = fetchAll("""
                INSERT INTO nd_migration_retirement(resource_id,migration_id,outbox_manifest) VALUES (:resource,:migration,:outbox)
                RETURNING receipt_id::text AS receipt
            """.trimIndent(), scope(authority) + ("outbox" to manifest)).single().string("receipt")
            setCutoverPhase(authority, "RETIRED")
            val expected = MigrationRetirementReceipt(plan, receipt, manifest)
            val saved = checkedCutover(plan, control, plan.sourceSnapshotDigest)
            if (retirementReceipt(plan, saved) != expected) throw MigrationBatchConflict()
            expected
        }
    }

    /** Authoritative target lookup, including after controller expiry. Match the original manifest to recover. */
    suspend fun activation(plan: MigrationCutoverPlan, version: Long, digest: String): MigrationActivationReceipt? =
        readActivation(plan, version, digest, standaloneOnly = false)

    /** Historical receipts are not routing proof. A missing deployment pin permits standalone targets only. */
    internal fun authorityReader(expectedGroup: String?):
        suspend (MigrationCutoverPlan, Long, String) -> MigrationActivationReceipt? {
        require(expectedGroup == null || hash(expectedGroup))
        return { plan, version, digest ->
            if (expectedGroup == null) readActivation(plan, version, digest, standaloneOnly = true)
            else activation(plan, version, digest, expectedGroup)
        }
    }

    // Do not rely on coroutine cancellation alone to interrupt a driver waiting on a relation lock.
    private suspend fun receiptSnapshot(plan: MigrationCutoverPlan, includeGroupedEvidence: Boolean): Row =
        db.transaction {
            limitDurableWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
            cutover(plan, includeGroupedEvidence)
        }

    private suspend fun readActivation(plan: MigrationCutoverPlan, version: Long, digest: String,
        standaloneOnly: Boolean): MigrationActivationReceipt? {
        check(!db.inTransaction())
        requirePlan(plan, resource == plan.targetResource)
        require(version >= 0 && hash(digest))
        val row = receiptSnapshot(plan, includeGroupedEvidence = true)
        if (standaloneOnly && row.stringOrNull("activation_group") != null) return null
        return activationReceipt(plan, version, digest, row)?.takeIf { matchesFrozenGroupReceipt(row, it) }
    }

    /** Read committed group evidence from the pinned target. [expectedActivationGroup] is the canonical group digest. */
    suspend fun activation(plan: MigrationCutoverPlan, version: Long, digest: String,
        expectedActivationGroup: String): MigrationActivationReceipt? {
        check(!db.inTransaction())
        requirePlan(plan, resource == plan.targetResource)
        require(version >= 0 && hash(digest) && hash(expectedActivationGroup))
        // One snapshot binds the target, committed receipt, and the persisted activation requirement.
        val row = receiptSnapshot(plan, includeGroupedEvidence = true)
        return groupedReceipt(plan, version, digest, expectedActivationGroup, row)
    }

    // The peer was resolved outside the transaction. Recheck only this primary's evidence under the writer fence.
    internal suspend fun requireCurrentActivation(expected: MigrationActivationReceipt) {
        check(db.inTransaction())
        val actual = try {
            val row = db.cutover(expected.plan, includeGroupedEvidence = true)
            val group = expected.activationGroup
            if (group != null) groupedReceipt(expected.plan, expected.manifestVersion, expected.manifestDigest, group, row)
            else activationReceipt(expected.plan, expected.manifestVersion, expected.manifestDigest, row)?.takeIf {
                row.stringOrNull("activation_group") == null && matchesFrozenGroupReceipt(row, it)
            }
        } catch (_: MigrationBatchConflict) {
            null
        }
        if (actual != expected) throw OutboxWriterUnavailable()
    }

    private fun groupedReceipt(plan: MigrationCutoverPlan, version: Long, digest: String,
        expectedActivationGroup: String, row: Row): MigrationActivationReceipt? {
        val group = row.stringOrNull("activation_group")?.takeIf { it == expectedActivationGroup } ?: return null
        val receipt = activationReceipt(plan, version, digest, row) ?: return null
        val profile = row.stringOrNull("closed_external_profile_digest")
        if (row.stringOrNull("activation_payload_profile") != profile || (profile != null && (
                row.longOrNull("grouped_manifest_version") != version ||
                    row.stringOrNull("grouped_manifest_digest") != digest))) return null
        if (!matchesFrozenGroupReceipt(row, receipt)) return null
        return receipt.copy(activationGroup = group)
    }

    private fun matchesFrozenGroupReceipt(row: Row, receipt: MigrationActivationReceipt): Boolean =
        row.stringOrNull("frozen_version_group_roster_digest") == null ||
            (receipt.activationGroup != null && receipt.activationGroup == row.stringOrNull("activation_group") &&
                row.stringOrNull("activation_frozen_profile") == row.stringOrNull("frozen_version_profile_digest") &&
                row.longOrNull("grouped_manifest_version") == receipt.manifestVersion &&
                row.stringOrNull("grouped_manifest_digest") == receipt.manifestDigest)

    /**
     * Activate only from the preconfigured trusted source's committed retirement lookup. The first activation
     * checks current verification and runs [admit] for bounded local readiness checks/writes (no external I/O).
     * The receipt and local opening commit together. Retry/query at the original target, never another one.
     */
    suspend fun activate(authority: MigrationAuthority, plan: MigrationCutoverPlan, version: Long, digest: String,
        readTrustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
        admit: suspend DbContext.() -> Unit,
    ): MigrationActivationReceipt {
        if (plan.outboxManaged) throw MigrationBatchConflict()
        return activatePlan(authority, plan, version, digest, readTrustedRetirement, null, admit = admit)
    }

    suspend fun activateGrouped(authority: MigrationAuthority, member: MigrationGroupMember,
        barrier: MigrationActivationBarrier, admit: suspend DbContext.() -> Unit): MigrationActivationReceipt {
        if (member.plan.outboxManaged) throw MigrationBatchConflict()
        return activatePlan(authority, member.plan, member.manifestVersion, member.manifestDigest,
            { barrier.retirement(member) }, barrier, admit = admit)
    }

    internal suspend fun activatePayload(authority: MigrationAuthority, member: MigrationGroupMember,
        profile: String, readTrustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
        barrier: MigrationActivationBarrier? = null,
        checkInstalled: (suspend DbContext.() -> Unit)? = null,
        admit: suspend DbContext.() -> Unit): MigrationActivationReceipt {
        val row = db.cutover(member.plan)
        val profileColumn = if (barrier == null) "activation_group" else "closed_external_profile_digest"
        if (member.plan.outboxManaged || row.stringOrNull(profileColumn) != profile ||
            (barrier == null && row.stringOrNull("closed_external_profile_digest") != null))
            throw MigrationBatchConflict()
        return activatePlan(authority, member.plan, member.manifestVersion, member.manifestDigest,
            readTrustedRetirement, barrier, payloadProfile = profile, checkInstalled = checkInstalled, admit = admit)
    }

    internal suspend fun pinGroupedClosedExternal(authority: MigrationAuthority, member: MigrationGroupMember,
        profile: String, roster: String, group: String, sourceTenant: String, targetTenant: String) {
        val plan = member.plan
        requireAuthorityPlan(authority, plan)
        requirePlan(plan, resource == plan.targetResource && !plan.outboxManaged)
        controlled(authority, exclusive = true) { control ->
            val row = cutover(plan)
            if (!verified(control, member.manifestVersion, member.manifestDigest) ||
                row.stringOrNull("closed_external_profile_digest") != profile ||
                row.stringOrNull("closed_external_group_roster_digest") != roster) throw MigrationBatchConflict()
            if (closedExternalDigest(closedExternalOwners(authority, plan.sourceResource, sourceTenant, targetTenant))
                != member.manifestDigest) throw MigrationBatchConflict()
            val pinned = row.stringOrNull("activation_group")
            if (pinned != null) {
                if (pinned != group) throw MigrationBatchConflict()
                return@controlled
            }
            if (execute("""
                UPDATE nd_migration_cutover SET activation_group=:group_digest,grouped_manifest_version=:version,
                    grouped_manifest_digest=:digest
                WHERE resource_id=:resource AND migration_id=:migration AND activation_group IS NULL
            """.trimIndent(), scope(authority) + mapOf("group_digest" to group, "version" to member.manifestVersion,
                "digest" to member.manifestDigest)) != 1L) throw MigrationBatchConflict()
        }
    }

    internal suspend fun DbContext.pinFrozenVersionGroup(authority: MigrationAuthority, member: MigrationGroupMember,
        profile: String, roster: String, group: String, inventory: String, activated: Boolean) {
        val row = cutover(member.plan, includeGroupedEvidence = true)
        if (row.stringOrNull("frozen_version_group_roster_digest") != roster) throw MigrationBatchConflict()
        if (activated || row.stringOrNull("activation_group") != null) {
            if (row.stringOrNull("activation_group") != group ||
                row.longOrNull("grouped_manifest_version") != member.manifestVersion ||
                row.stringOrNull("grouped_manifest_digest") != member.manifestDigest) throw MigrationBatchConflict()
            return
        }
        val pinned = fetchAll("""
            SELECT public.nd_pin_grouped_frozen_version_target(:resource,:migration,:plan,:controller,:profile,:roster,
                :group_digest,:inventory,:version,:digest) AS pinned
        """.trimIndent(), scope(authority) + mapOf("plan" to authority.planDigest, "controller" to authority.controllerToken,
            "profile" to profile, "roster" to roster, "group_digest" to group, "inventory" to inventory,
            "version" to member.manifestVersion, "digest" to member.manifestDigest)).single().boolean("pinned")
        if (!pinned) throw MigrationBatchConflict()
    }

    internal suspend fun activateFrozenVersionTarget(authority: MigrationAuthority, member: MigrationGroupMember,
        profile: String, expectedGroup: String?, acquireBarrier: (suspend () -> MigrationActivationBarrier?)?,
        readTrustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
        admit: suspend DbContext.() -> Unit): MigrationActivationReceipt =
        activatePlan(authority, member.plan, member.manifestVersion, member.manifestDigest, readTrustedRetirement, null,
            frozenProfile = profile, frozenGroup = expectedGroup, acquireFrozenBarrier = acquireBarrier, admit = admit)

    internal suspend fun activateInbox(authority: MigrationAuthority, plan: InboxMigrationPlan, version: Long,
        inbox: InboxMigration, barrier: MigrationActivationBarrier?,
        readTrustedRetirement: suspend (InboxMigrationPlan) -> MigrationRetirementReceipt?,
        admit: suspend DbContext.() -> Unit): MigrationActivationReceipt {
        val cutover = plan.cutover
        if (cutover.outboxManaged) throw MigrationBatchConflict()
        val member = MigrationGroupMember(cutover, version, cutover.sourceSnapshotDigest)
        return activatePlan(authority, cutover, version, member.manifestDigest,
            { if (barrier == null) readTrustedRetirement(plan) else barrier.retirement(member) }, barrier,
            checkInstalled = { inbox.checkInstalledInbox(this, plan) }, admit = admit)
    }

    internal suspend fun activatePool(authority: MigrationAuthority, plan: ResultPoolMigrationPlan, version: Long,
        pool: ResultPoolMigration, group: String?, barrier: MigrationActivationBarrier?,
        readTrustedRetirement: suspend (ResultPoolMigrationPlan) -> MigrationRetirementReceipt?,
        admit: suspend DbContext.() -> Unit): MigrationActivationReceipt {
        val cutover = plan.cutover
        if (cutover.outboxManaged || (group == null) != (barrier == null)) throw MigrationBatchConflict()
        return activatePlan(authority, cutover, version, cutover.sourceSnapshotDigest,
            { readTrustedRetirement(plan) }, barrier, checkInstalled = {
                pool.checkInstalledPool(this, plan, version, group)
            }, admit = admit)
    }

    private suspend fun activatePlan(authority: MigrationAuthority, plan: MigrationCutoverPlan, version: Long, digest: String,
        readTrustedRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
        barrier: MigrationActivationBarrier?,
        payloadProfile: String? = null,
        frozenProfile: String? = null,
        frozenGroup: String? = null,
        acquireFrozenBarrier: (suspend () -> MigrationActivationBarrier?)? = null,
        checkInstalled: (suspend DbContext.() -> Unit)? = null,
        admit: suspend DbContext.() -> Unit,
    ): MigrationActivationReceipt {
        requireAuthorityPlan(authority, plan)
        check(!db.inTransaction())
        requirePlan(plan, resource == plan.targetResource)
        require(version >= 0 && hash(digest))
        val member = MigrationGroupMember(plan, version, digest)
        fun checkFrozen(row: Row) {
            if (row.stringOrNull("frozen_version_profile_digest") != frozenProfile) throw MigrationBatchConflict()
            if (frozenProfile == null) return
            if ((row.stringOrNull("frozen_version_group_roster_digest") != null) != (frozenGroup != null) ||
                row.stringOrNull("activation_group") != frozenGroup || (acquireFrozenBarrier != null) != (frozenGroup != null) ||
                (frozenGroup != null && (row.longOrNull("grouped_manifest_version") != version ||
                    row.stringOrNull("grouped_manifest_digest") != digest))) throw MigrationBatchConflict()
        }
        val initial = db.cutover(plan, includeGroupedEvidence = frozenGroup != null)
        checkFrozen(initial)
        fun replay(row: Row): MigrationActivationReceipt? = activationReceipt(plan, version, digest, row)?.also {
            if (frozenGroup != null && !matchesFrozenGroupReceipt(row, it)) throw MigrationBatchConflict()
        }
        replay(initial)?.let { return it }
        val barrierProof = if (frozenGroup == null) null else {
            val trusted = acquireFrozenBarrier?.invoke() ?: throw MigrationBatchConflict()
            trusted.retirement(member)?.takeIf { trusted.matches(frozenGroup, member, it) }
                ?: throw MigrationBatchConflict()
        }
        val proof = readTrustedRetirement(plan) ?: throw MigrationBatchConflict()
        if (proof.plan != plan || !uuid.matches(proof.receiptId) || (barrierProof != null && proof != barrierProof))
            throw MigrationBatchConflict()
        return controlled(authority, exclusive = true, terminalPhase = "ACTIVATED") { control ->
            val row = cutover(plan, includeGroupedEvidence = frozenGroup != null)
            checkFrozen(row)
            val prior = replay(row)
            if (prior != null) {
                if (prior.retirementId != proof.receiptId) throw MigrationBatchConflict()
                return@controlled prior
            }
            if (!verified(control, version, digest)) throw MigrationBatchConflict()
            val expectedGroup = row.stringOrNull("activation_group")
            val closedProfile = row.stringOrNull("closed_external_profile_digest")
            if (frozenProfile != null) {
                if (closedProfile != null || payloadProfile != null) throw MigrationBatchConflict()
            } else if (closedProfile != null) {
                if (closedProfile != payloadProfile || expectedGroup == null ||
                    barrier?.matches(expectedGroup, MigrationGroupMember(plan, version, digest), proof) != true)
                    throw MigrationBatchConflict()
            } else if (payloadProfile != null) {
                if (expectedGroup != payloadProfile || barrier != null) throw MigrationBatchConflict()
            } else if (expectedGroup != null) {
                if (barrier?.matches(expectedGroup, MigrationGroupMember(plan, version, digest), proof) != true)
                    throw MigrationBatchConflict()
            } else if (barrier != null) throw MigrationBatchConflict()
            admit()
            requireCallbackExit()
            val profileColumn = when {
                frozenProfile != null -> ",frozen_version_profile_digest"
                closedProfile != null -> ",closed_external_profile_digest"
                else -> ""
            }
            val profile = frozenProfile ?: closedProfile
            val profileValue = if (profile == null) "" else ",:profile"
            val groupColumn = if (frozenGroup == null) "" else ",frozen_version_activation_group_digest"
            val groupValue = if (frozenGroup == null) "" else ",:frozen_group"
            val receipt = fetchAll("""
                INSERT INTO nd_migration_activation(resource_id,migration_id,retirement_id,manifest_version,manifest_digest$profileColumn$groupColumn)
                VALUES (:resource,:migration,CAST(:retirement AS uuid),:version,:digest$profileValue$groupValue)
                RETURNING receipt_id::text AS receipt
            """.trimIndent(), scope(authority) + mapOf("retirement" to proof.receiptId, "version" to version, "digest" to digest) +
                (profile?.let { mapOf("profile" to it) } ?: emptyMap()) +
                (frozenGroup?.let { mapOf("frozen_group" to it) } ?: emptyMap()))
                .single().string("receipt")
            setCutoverPhase(authority, "ACTIVATED")
            // Only the first opening owns a frozen snapshot. Replays may observe legitimate new work.
            checkInstalled?.invoke(this)
            val expected = MigrationActivationReceipt(plan, proof.receiptId, receipt, version, digest, frozenGroup)
            val saved = checkedCutover(plan, control, digest)
            checkFrozen(saved)
            if (saved.stringOrNull("activation_group") != expectedGroup ||
                activationReceipt(plan, version, digest, saved) != expected) throw MigrationBatchConflict()
            expected
        }
    }

    private suspend fun DbContext.checkedCutover(plan: MigrationCutoverPlan, before: Row, digest: String): Row {
        val saved = cutover(plan, includeGroupedEvidence = true)
        if (saved.string("controller_token") != before.string("controller_token") ||
            saved.string("cutoff") != before.string("cutoff") ||
            saved.long("cursor_pos") != before.long("cursor_pos") ||
            !verified(saved, before.long("manifest_version"), digest)) throw MigrationBatchConflict()
        return saved
    }

    private suspend fun DbContext.cutover(plan: MigrationCutoverPlan, includeGroupedEvidence: Boolean = false): Row {
        val groupedEvidence = if (includeGroupedEvidence) """
            ,to_jsonb(p)->>'grouped_manifest_version' AS grouped_manifest_version,
            to_jsonb(p)->>'grouped_manifest_digest' AS grouped_manifest_digest,
            to_jsonb(a)->>'closed_external_profile_digest' AS activation_payload_profile,
            to_jsonb(a)->>'frozen_version_profile_digest' AS activation_frozen_profile
        """.trimIndent() else ""
        val row = fetchAll("""
            SELECT c.plan_digest,c.phase,c.controller_token,c.controller_until::text AS cutoff,c.cursor_pos,c.manifest_version,c.verified_digest,
                c.verified_version=c.manifest_version AND c.verified_version IS NOT NULL AS verified,
                p.source_resource,p.source_epoch,p.target_resource,p.target_epoch,
                p.target_incarnation::text AS target_incarnation,p.source_snapshot_digest,p.outbox_managed,p.activation_group,
                to_jsonb(p)->>'closed_external_profile_digest' AS closed_external_profile_digest,
                to_jsonb(p)->>'closed_external_group_roster_digest' AS closed_external_group_roster_digest,
                to_jsonb(p)->>'frozen_version_profile_digest' AS frozen_version_profile_digest,
                to_jsonb(p)->>'frozen_version_group_roster_digest' AS frozen_version_group_roster_digest,
                to_jsonb(a)->>'frozen_version_activation_group_digest' AS frozen_version_activation_group_digest,
                r.receipt_id::text AS retirement,r.outbox_manifest,a.receipt_id::text AS activation,a.retirement_id::text AS activation_proof,
                a.manifest_version AS activation_version,a.manifest_digest AS activation_digest$groupedEvidence
            FROM nd_migration_control c JOIN nd_migration_cutover p USING (resource_id,migration_id)
            LEFT JOIN nd_migration_retirement r USING (resource_id,migration_id)
            LEFT JOIN nd_migration_activation a USING (resource_id,migration_id)
            WHERE c.resource_id=:resource AND c.migration_id=:migration
              AND $migrationRestoreOpen
        """.trimIndent(), mapOf("resource" to resource, "migration" to plan.migration)).singleOrNull()
            ?: throw MigrationBatchConflict()
        if (row.string("plan_digest") != plan.planDigest || row.string("source_resource") != plan.sourceResource ||
            row.long("source_epoch") != plan.sourceEpoch || row.string("target_resource") != plan.targetResource ||
            row.long("target_epoch") != plan.targetEpoch || row.string("target_incarnation") != plan.targetIncarnation ||
            row.string("source_snapshot_digest") != plan.sourceSnapshotDigest || row.boolean("outbox_managed") != plan.outboxManaged)
            throw MigrationBatchConflict()
        return row
    }

    private suspend fun frozenVersionReady(plan: MigrationCutoverPlan): Boolean = db.fetchAll("""
        SELECT 1 FROM nd_frozen_version_target_seal s JOIN nd_migration_control c USING (resource_id,migration_id)
        WHERE s.resource_id=:resource AND s.migration_id=:migration AND s.manifest_version=c.manifest_version
          AND s.manifest_version=c.verified_version AND s.manifest_digest=c.verified_digest AND $migrationRestoreOpen
    """.trimIndent(), mapOf("resource" to resource, "migration" to plan.migration)).isNotEmpty()

    internal suspend fun <T> withFrozenVersionTarget(authority: MigrationAuthority, plan: MigrationCutoverPlan,
        profile: String, allowActivated: Boolean = false, grouped: Boolean? = null, work: suspend DbContext.(Row) -> T): T {
        requireAuthorityPlan(authority, plan)
        requirePlan(plan, resource == plan.targetResource && !plan.outboxManaged)
        return controlled(authority, exclusive = true, terminalPhase = if (allowActivated) "ACTIVATED" else null) { control ->
            val row = cutover(plan)
            if (row.stringOrNull("frozen_version_profile_digest") != profile ||
                (grouped != null && (row.stringOrNull("frozen_version_group_roster_digest") != null) != grouped) ||
                control.string("controller_token") != authority.controllerToken) throw MigrationBatchConflict()
            work(control)
        }
    }

    private fun retirementReceipt(plan: MigrationCutoverPlan, row: Row): MigrationRetirementReceipt? =
        when (row.string("phase")) {
            "RETIRED" -> MigrationRetirementReceipt(plan, row.string("retirement"), row.stringOrNull("outbox_manifest"))
            "FROZEN" -> null
            else -> throw MigrationBatchConflict()
        }

    private fun activationReceipt(plan: MigrationCutoverPlan, version: Long, digest: String, row: Row): MigrationActivationReceipt? =
        when (row.string("phase")) {
            "ACTIVATED" -> {
                if (row.long("activation_version") != version || row.string("activation_digest") != digest)
                    throw MigrationBatchConflict()
                MigrationActivationReceipt(plan, row.string("activation_proof"), row.string("activation"), version, digest,
                    row.stringOrNull("frozen_version_activation_group_digest"))
            }
            "FROZEN" -> null
            else -> throw MigrationBatchConflict()
        }

    private suspend fun DbContext.setCutoverPhase(authority: MigrationAuthority, phase: String) {
        if (execute("""
            UPDATE nd_migration_control SET phase=:phase
            WHERE resource_id=:resource AND migration_id=:migration AND phase='FROZEN'
        """.trimIndent(), scope(authority) + ("phase" to phase)) != 1L) throw MigrationBatchConflict()
        flushDurableWrites()
    }

    private fun verified(row: Row, version: Long, digest: String) =
        row.boolean("verified") && row.long("manifest_version") == version && row.string("verified_digest") == digest

    private fun requirePlan(plan: MigrationCutoverPlan, localMatches: Boolean) {
        require(localMatches && plan.sourceResource != plan.targetResource &&
            listOf(plan.migration, plan.sourceResource, plan.targetResource).all { it.length in 1..128 } &&
            hash(plan.planDigest) && hash(plan.sourceSnapshotDigest) && uuid.matches(plan.targetIncarnation) &&
            plan.sourceEpoch >= 0 && plan.targetEpoch >= 0)
    }

    private fun requireAuthorityPlan(authority: MigrationAuthority, plan: MigrationCutoverPlan) {
        require(authority.migration == plan.migration && authority.planDigest == plan.planDigest)
    }

    /** Take over only the still-current expired controller, under the same exclusive resource gate. */
    suspend fun takeover(previous: MigrationAuthority, leaseMillis: Long): MigrationAuthority {
        require(leaseMillis in 1..120_000)
        return controlled(previous, exclusive = true, requireLive = false) {
            changeController(previous, leaseMillis, takeover = true)
        }
    }

    /** Renewal also fences writers; it must not silently bypass an already-held shared gate. */
    suspend fun renewController(authority: MigrationAuthority, leaseMillis: Long) {
        require(leaseMillis in 1..120_000)
        controlled(authority, exclusive = true) {
            changeController(authority, leaseMillis, takeover = false)
        }
    }

    // Pin the proposal independently of NEW, including the state a lease change must not mutate.
    private suspend fun DbContext.changeController(authority: MigrationAuthority, leaseMillis: Long,
        takeover: Boolean): MigrationAuthority {
        val key = scope(authority)
        val stable = "to_jsonb(c)-'controller_token'-'controller_until'"
        val proposed = fetchAll("""
            WITH proposal AS MATERIALIZED (
                SELECT CASE WHEN :takeover THEN gen_random_uuid()::text ELSE controller_token END AS token,
                    GREATEST(controller_until,clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond') AS cutoff,
                    $stable AS checkpoint
                FROM nd_migration_control c WHERE resource_id=:resource AND migration_id=:migration
            )
            UPDATE nd_migration_control c SET controller_token=p.token,controller_until=p.cutoff
            FROM proposal p WHERE resource_id=:resource AND migration_id=:migration
            RETURNING p.token,p.cutoff::text AS cutoff,p.checkpoint::text AS checkpoint
        """.trimIndent(), key + mapOf("lease" to leaseMillis, "takeover" to takeover)).singleOrNull()
            ?: throw MigrationBatchConflict()
        flushDurableWrites()
        val token = proposed.string("token")
        if (fetchAll("""
            SELECT 1 FROM nd_migration_control c WHERE resource_id=:resource AND migration_id=:migration
              AND controller_token=:token AND controller_until=CAST(:cutoff AS timestamptz)
              AND controller_until>clock_timestamp() AND $stable=CAST(:checkpoint AS jsonb)
        """.trimIndent(), key + mapOf("token" to token, "cutoff" to proposed.string("cutoff"),
            "checkpoint" to proposed.string("checkpoint"))).size != 1) throw MigrationBatchConflict()
        return authority.copy(controllerToken = token)
    }

    private suspend fun <T> controlled(authority: MigrationAuthority, exclusive: Boolean = false, requireLive: Boolean = true,
        terminalPhase: String? = null, lockMillis: Int = 5_000,
        work: suspend DbContext.(Row) -> T): T {
        check(!db.inTransaction()) { "Migration writes own their transaction boundary" }
        require(hash(authority.planDigest) && authority.migration.length in 1..128 && authority.controllerToken.length in 1..128)
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(lockMillis = lockMillis, statementMillis = 8_000)
            val gate = if (exclusive) "pg_try_advisory_xact_lock" else "pg_try_advisory_xact_lock_shared"
            if (!fetchAll("SELECT $gate(hashtextextended(:gate_key,0)) AS held", mapOf("gate_key" to "neton-durable:$resource"))
                    .single().boolean("held")) throw MigrationBatchConflict()
            val row = fetchAll("""
                SELECT c.plan_digest,c.controller_token,c.controller_until::text AS cutoff,c.phase,c.cursor_pos,c.manifest_version,c.verified_digest,
                    c.verified_version=c.manifest_version AND c.verified_version IS NOT NULL AS verified,
                    p.resource_id IS NOT NULL AS cutover,
                    COALESCE(to_jsonb(p)::text,'') AS binding,
                    (to_jsonb(p)->>'frozen_version_profile_digest' IS NOT NULL) AS frozen_version_target,
                    COALESCE(p.source_resource=c.resource_id,false) AS cutover_source
                FROM nd_migration_control c LEFT JOIN nd_migration_cutover p USING (resource_id,migration_id)
                WHERE c.resource_id=:resource AND c.migration_id=:migration
                  AND $migrationRestoreOpen
                FOR UPDATE OF c
            """.trimIndent(), scope(authority)).singleOrNull() ?: throw MigrationBatchConflict()
            if (row.string("plan_digest") != authority.planDigest) throw MigrationBatchConflict()
            if (row.string("phase") != "FROZEN") {
                if (terminalPhase == row.string("phase")) return@storageTransaction work(row)
                throw MigrationBatchConflict()
            }
            if (row.string("controller_token") != authority.controllerToken || fetchAll("""
                    SELECT controller_until>clock_timestamp() AS live FROM nd_migration_control
                    WHERE resource_id=:resource AND migration_id=:migration
                """.trimIndent(), scope(authority)).single().boolean("live") != requireLive) throw MigrationBatchConflict()
            work(row)
        }
    }

    private suspend fun <T> storageTransaction(block: suspend DbContext.() -> T): T =
        durableStorageBoundary { db.transaction {
            currentCoroutineContext().ensureActive()
            finishMigrationWork(block).also { currentCoroutineContext().ensureActive() }
        } }

    private fun scope(authority: MigrationAuthority) = mapOf("resource" to resource, "migration" to authority.migration)

    private fun hash(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}

// The reserved Outbox seal function is present even in backups made before control-table sealing.
internal const val migrationRestoreOpen = """to_regclass('public.nd_inbox_restore_quarantine') IS NULL
    AND to_regclass('public.nd_payload_restore_quarantine') IS NULL
    AND to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NULL"""

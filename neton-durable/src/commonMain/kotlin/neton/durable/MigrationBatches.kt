package neton.durable

import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

data class MigrationAuthority(val migration: String, val planDigest: String, val controllerToken: String)

data class MigrationBatch(val id: String, val requestDigest: String, val expectedVersion: Long,
    val cursor: Long, val nextCursor: Long)

@Serializable
data class MigrationPayloadBinding(val slot: String, val tenant: String, val objectKey: String, val digest: String, val sizeBytes: Long)

data class MigrationSourceIdentity(val resource: String, val table: String, val key: String, val consumer: String)
data class MigrationSourceRecord(val identity: MigrationSourceIdentity, val digest: String, val externalIdempotencyKey: String)
data class MigrationRecordMapping(val source: MigrationSourceRecord, val targetId: String, val created: Boolean)

@Serializable
data class MigrationBatchReceipt(val id: String, val receiptId: String, val cursor: Long, val manifestVersion: Long,
    val bindings: List<MigrationPayloadBinding> = emptyList())

class MigrationBatchConflict : IllegalStateException("Migration batch conflicts with its committed identity or current checkpoint")

/** PostgreSQL target-side batch commits. The maintenance layer owns provisioning and retirement proof. */
class MigrationBatches(private val db: DbContext, private val resource: String) {
    init { require(db.dialect is PostgresDialect && resource.length in 1..128) }

    /** Caller supplies a canonical digest and bounded local writes; never perform external I/O in [apply]. */
    suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, apply: suspend DbContext.() -> Unit): MigrationBatchReceipt =
        commit(authority, batch, emptyList(), emptyList()) { apply() }

    /**
     * [MigrationBatch.requestDigest] includes logical slots/content and source records, not attempt keys.
     * For a new batch, [attempt] must contain only fresh, managed catalog objects staged after verifying
     * their immutable bytes (including size). [apply] may import new mappings or reuse existing IDs, but
     * must preserve external keys and must not perform external I/O. A replay never invokes [apply].
     */
    suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, attempt: List<MigrationPayloadBinding>,
        records: List<MigrationSourceRecord>, apply: suspend DbContext.(List<MigrationRecordMapping>) -> Unit): MigrationBatchReceipt {
        require(batch.id.length in 1..128 && hash(batch.requestDigest))
        require(batch.cursor >= 0 && batch.nextCursor > batch.cursor && batch.expectedVersion in 0..<Long.MAX_VALUE)
        return controlled(authority) { control ->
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
            if (control.long("cursor_pos") != batch.cursor || control.long("manifest_version") != batch.expectedVersion)
                throw MigrationBatchConflict()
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
            val bindings = attempt.sortedBy { it.objectKey }.map { bindPayload(query, receipt, it) }.sortedBy { it.slot }
            val mappings = records.map { mapSource(query, it) }
            apply(mappings)
            check(execute("""
                UPDATE nd_migration_control SET cursor_pos=:cursor,manifest_version=:version,verified_version=NULL,verified_digest=NULL
                WHERE resource_id=:resource AND migration_id=:migration
            """.trimIndent(), scope(authority) + mapOf("cursor" to batch.nextCursor, "version" to version)) == 1L)
            MigrationBatchReceipt(batch.id, receipt, batch.nextCursor, version, bindings)
        }
    }

    private suspend fun DbContext.bindPayload(query: Map<String, String>, receipt: String,
        binding: MigrationPayloadBinding): MigrationPayloadBinding {
        require(binding.slot.length in 1..128 && binding.tenant.length in 1..128 &&
            uuid.matches(binding.objectKey) && hash(binding.digest) && binding.sizeBytes >= 0)
        val key = mapOf("tenant" to binding.tenant, "key" to binding.objectKey)
        val payload = fetchAll("""
            SELECT state,upload_phase,digest FROM nd_payload
            WHERE tenant=:tenant AND object_key=CAST(:key AS uuid) FOR UPDATE
        """.trimIndent(), key).singleOrNull() ?: throw MigrationBatchConflict()
        if (payload.string("state") != "STAGED" || payload.string("upload_phase") != "SETTLED" ||
            payload.string("digest") != binding.digest) throw MigrationBatchConflict()
        if (execute("""
            INSERT INTO nd_migration_batch_payload(resource_id,migration_id,batch_id,slot,tenant,object_key,digest,size_bytes)
            VALUES (:resource,:migration,:batch,:slot,:tenant,CAST(:key AS uuid),:digest,:size)
            ON CONFLICT (object_key) DO NOTHING
        """.trimIndent(), query + key + mapOf("slot" to binding.slot, "digest" to binding.digest, "size" to binding.sizeBytes)) != 1L ||
            !PayloadCatalog(this, binding.tenant).attach(binding.objectKey, "neton-migration:$receipt")) throw MigrationBatchConflict()
        return binding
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
    suspend fun recordVerified(authority: MigrationAuthority, version: Long, digest: String): Boolean {
        require(hash(digest))
        return controlled(authority) { row ->
            if (row.long("manifest_version") != version) return@controlled false
            execute("UPDATE nd_migration_control SET verified_version=:version,verified_digest=:digest WHERE resource_id=:resource AND migration_id=:migration",
                scope(authority) + mapOf("version" to version, "digest" to digest)) == 1L
        }
    }

    /** Runs a bounded, local activation step only against a still-current verification under the exclusive gate. */
    suspend fun withVerifiedManifest(authority: MigrationAuthority, version: Long, digest: String,
        apply: suspend DbContext.() -> Unit): Boolean = controlled(authority, exclusive = true) { row ->
        if (!row.boolean("verified") || row.long("manifest_version") != version || row.string("verified_digest") != digest)
            return@controlled false
        apply()
        true
    }

    /** Take over only the still-current expired controller, under the same exclusive resource gate. */
    suspend fun takeover(previous: MigrationAuthority, leaseMillis: Long): MigrationAuthority {
        require(leaseMillis in 1..120_000)
        return controlled(previous, exclusive = true, requireLive = false) {
            val token = fetchAll("""
                UPDATE nd_migration_control SET controller_token=gen_random_uuid()::text,
                    controller_until=clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond'
                WHERE resource_id=:resource AND migration_id=:migration RETURNING controller_token
            """.trimIndent(), scope(previous) + ("lease" to leaseMillis)).single().string("controller_token")
            previous.copy(controllerToken = token)
        }
    }

    /** Renewal also fences writers; it must not silently bypass an already-held shared gate. */
    suspend fun renewController(authority: MigrationAuthority, leaseMillis: Long) {
        require(leaseMillis in 1..120_000)
        controlled(authority, exclusive = true) {
            check(execute("""
                UPDATE nd_migration_control SET controller_until=GREATEST(controller_until,
                    clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond')
                WHERE resource_id=:resource AND migration_id=:migration
            """.trimIndent(), scope(authority) + ("lease" to leaseMillis)) == 1L)
        }
    }

    private suspend fun <T> controlled(authority: MigrationAuthority, exclusive: Boolean = false, requireLive: Boolean = true,
        work: suspend DbContext.(Row) -> T): T {
        check(!db.inTransaction()) { "Migration writes own their transaction boundary" }
        require(hash(authority.planDigest) && authority.migration.length in 1..128 && authority.controllerToken.length in 1..128)
        return db.transaction {
            execute("SET LOCAL lock_timeout='5s'")
            execute("SET LOCAL statement_timeout='8s'")
            val gate = if (exclusive) "pg_try_advisory_xact_lock" else "pg_try_advisory_xact_lock_shared"
            if (!fetchAll("SELECT $gate(hashtextextended(:gate_key,0)) AS held", mapOf("gate_key" to "neton-durable:$resource"))
                    .single().boolean("held")) throw MigrationBatchConflict()
            val row = fetchAll("""
                SELECT plan_digest,controller_token,phase,cursor_pos,manifest_version,verified_digest,
                  verified_version IS NOT NULL AS verified
                FROM nd_migration_control WHERE resource_id=:resource AND migration_id=:migration FOR UPDATE
            """.trimIndent(), scope(authority)).singleOrNull() ?: throw MigrationBatchConflict()
            if (row.string("plan_digest") != authority.planDigest || row.string("controller_token") != authority.controllerToken ||
                row.string("phase") != "FROZEN" || fetchAll("""
                    SELECT controller_until>clock_timestamp() AS live FROM nd_migration_control
                    WHERE resource_id=:resource AND migration_id=:migration
                """.trimIndent(), scope(authority)).single().boolean("live") != requireLive) throw MigrationBatchConflict()
            work(row)
        }
    }

    private fun scope(authority: MigrationAuthority) = mapOf("resource" to resource, "migration" to authority.migration)

    private fun hash(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}

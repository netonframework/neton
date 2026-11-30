package neton.durable

import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

data class MigrationAuthority(val migration: String, val planDigest: String, val controllerToken: String)

data class MigrationBatch(val id: String, val requestDigest: String, val expectedVersion: Long,
    val cursor: Long, val nextCursor: Long)

@Serializable
data class MigrationBatchReceipt(val id: String, val receiptId: String, val cursor: Long, val manifestVersion: Long)

class MigrationBatchConflict : IllegalStateException("Migration batch conflicts with its committed identity or current checkpoint")

/** PostgreSQL target-side batch commits. The maintenance layer owns provisioning and retirement proof. */
class MigrationBatches(private val db: DbContext, private val resource: String) {
    init { require(db.dialect is PostgresDialect && resource.length in 1..128) }

    /** Caller supplies a canonical digest and bounded local writes; never perform external I/O in [apply]. */
    suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, apply: suspend DbContext.() -> Unit): MigrationBatchReceipt {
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
                return@controlled MigrationBatchReceipt(batch.id, previous.string("receipt"), previous.long("cursor_after"), previous.long("manifest_version"))
            }
            if (control.long("cursor_pos") != batch.cursor || control.long("manifest_version") != batch.expectedVersion)
                throw MigrationBatchConflict()
            val version = batch.expectedVersion + 1
            apply()
            val receipt = fetchAll("""
                INSERT INTO nd_migration_batch(resource_id,migration_id,batch_id,request_digest,cursor_before,cursor_after,manifest_version)
                VALUES (:resource,:migration,:batch,:digest,:before,:after,:version) RETURNING receipt_id::text AS receipt
            """.trimIndent(), query + mapOf("digest" to batch.requestDigest, "before" to batch.cursor, "after" to batch.nextCursor,
                "version" to version)).single().string("receipt")
            check(execute("""
                UPDATE nd_migration_control SET cursor_pos=:cursor,manifest_version=:version,verified_version=NULL,verified_digest=NULL
                WHERE resource_id=:resource AND migration_id=:migration
            """.trimIndent(), scope(authority) + mapOf("cursor" to batch.nextCursor, "version" to version)) == 1L)
            MigrationBatchReceipt(batch.id, receipt, batch.nextCursor, version)
        }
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
}

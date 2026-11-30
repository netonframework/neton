package neton.durable

import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

data class PayloadUpload(val key: String, val token: String)
class PayloadLeaseExpired : IllegalStateException("Payload read lease expired")

/** The catalog coordinates PostgreSQL metadata; callers still authenticate and scope each operation. */
class PayloadCatalog(private val db: DbContext, private val tenant: String) {
    init {
        require(db.dialect is PostgresDialect)
        require(tenant.isNotBlank())
    }

    private val predicate = "tenant=:tenant AND object_key=CAST(:key AS uuid)"

    /** Register before granting any key-scoped, time-bounded upload capability. */
    suspend fun begin(uploadMillis: Long, retainMillis: Long, managed: Boolean = false): PayloadUpload {
        outsideTransaction()
        require(uploadMillis in 1..86_400_000 && retainMillis in uploadMillis..2_592_000_000)
        return db.fetchAll("""
            INSERT INTO nd_payload(tenant,upload_until,retain_until,upload_phase)
            VALUES (:tenant,clock_timestamp()+CAST(:upload AS bigint)*interval '1 millisecond',
                clock_timestamp()+CAST(:retain AS bigint)*interval '1 millisecond',:phase)
            RETURNING object_key::text AS key,upload_token::text AS token
        """.trimIndent(), mapOf("tenant" to tenant, "upload" to uploadMillis, "retain" to retainMillis,
            "phase" to if (managed) "UNCLAIMED" else "LEGACY"))
            .single().let { PayloadUpload(it.string("key"), it.string("token")) }
    }

    /** Exclusively issue one synchronous, non-retried PUT. Do not grant direct upload access for this key. */
    suspend fun uploadOnce(upload: PayloadUpload, put: suspend (String) -> Unit): Boolean {
        outsideTransaction()
        val params = key(upload.key) + ("token" to upload.token)
        if (db.execute("""
            UPDATE nd_payload SET upload_phase='IN_FLIGHT' WHERE $predicate AND upload_token=CAST(:token AS uuid)
              AND upload_phase='UNCLAIMED' AND state='UPLOADING' AND upload_until>clock_timestamp()
        """.trimIndent(), params) != 1L) return false
        // A thrown/unknown result deliberately leaves IN_FLIGHT, including after process death.
        put(upload.key)
        check(db.execute("""
            UPDATE nd_payload SET upload_phase='SETTLED',next_cleanup_at=clock_timestamp()
            WHERE $predicate AND upload_token=CAST(:token AS uuid) AND upload_phase='IN_FLIGHT'
        """.trimIndent(), params) == 1L)
        return true
    }

    /** Call only after verifying the immutable stored bytes against the supplied digest. */
    suspend fun stage(upload: PayloadUpload, digest: String): Boolean {
        outsideTransaction()
        require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        return db.execute("""
            UPDATE nd_payload SET state='STAGED',digest=:digest WHERE $predicate
              AND upload_token=CAST(:token AS uuid) AND state='UPLOADING' AND upload_until>clock_timestamp()
              AND upload_phase IN ('LEGACY','SETTLED')
        """.trimIndent(), key(upload.key) + mapOf("token" to upload.token, "digest" to digest)) == 1L
    }

    /** Join the owner transaction. The caller must lock the authorized owner before touching the payload. */
    suspend fun attach(objectKey: String, owner: String): Boolean {
        check(db.inTransaction())
        if (lock(objectKey)?.string("state") !in setOf("STAGED", "LIVE")) return false
        db.execute("INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (:tenant,CAST(:key AS uuid),:owner) ON CONFLICT DO NOTHING",
            key(objectKey) + ("owner" to owner))
        db.execute("UPDATE nd_payload SET state='LIVE' WHERE $predicate AND state='STAGED'", key(objectKey))
        return true
    }

    suspend fun detach(objectKey: String, owner: String): Boolean {
        check(db.inTransaction())
        lock(objectKey) ?: return false
        return db.execute("DELETE FROM nd_payload_ref WHERE $predicate AND owner=:owner", key(objectKey) + ("owner" to owner)) == 1L
    }

    /** A fixed, non-renewable lease for a bounded, buffered read. */
    suspend fun <T : Any> read(objectKey: String, owner: String, readerToken: String, leaseMillis: Long,
        getVerified: suspend (key: String, digest: String) -> T): T? =
        readRenewing(objectKey, owner, readerToken, leaseMillis, leaseMillis) { key, digest, _ -> getVerified(key, digest) }

    /** A buffered read with sequential checkpoints. The callback must verify the returned bytes before delivery. */
    suspend fun <T : Any> readRenewing(objectKey: String, owner: String, readerToken: String, leaseMillis: Long,
        hardMillis: Long, getVerified: suspend (key: String, digest: String, renew: suspend () -> Unit) -> T): T? {
        outsideTransaction()
        require(leaseMillis in 1..30_000 && hardMillis in leaseMillis..120_000)
        var started = TimeSource.Monotonic.markNow()
        var budget = leaseMillis
        var version = 0L
        val params = key(objectKey) + ("token" to readerToken)
        val digest = db.transaction {
            val row = lock(objectKey) ?: return@transaction null
            if (row.string("state") != "LIVE") return@transaction null
            val params = key(objectKey)
            if (fetchAll("SELECT 1 FROM nd_payload_ref WHERE $predicate AND owner=:owner",
                    params + ("owner" to owner)).isEmpty()) return@transaction null
            if (execute("""
                WITH now AS (SELECT clock_timestamp() AS ts)
                INSERT INTO nd_payload_reader(tenant,object_key,token,expires_at,hard_until)
                SELECT :tenant,CAST(:key AS uuid),CAST(:token AS uuid),ts+CAST(:lease AS bigint)*interval '1 millisecond',
                    ts+CAST(:hard AS bigint)*interval '1 millisecond' FROM now
                WHERE (SELECT count(*) FROM nd_payload_reader WHERE $predicate AND expires_at>ts) < 16
                ON CONFLICT DO NOTHING
            """.trimIndent(), params + mapOf("token" to readerToken, "lease" to leaseMillis, "hard" to hardMillis)) != 1L) return@transaction null
            row.string("digest")
        } ?: return null
        fun requireLive() { if (started.elapsedNow() >= budget.milliseconds) throw PayloadLeaseExpired() }
        val result = try {
            requireLive()
            getVerified(objectKey, digest) {
                requireLive()
                started = TimeSource.Monotonic.markNow()
                budget = 0 // Unknown or rejected renewal cannot authorize delivery, even if the callback catches the failure.
                budget = db.transaction {
                    lock(objectKey) ?: error("Missing payload")
                    fetchAll("""
                        WITH now AS (SELECT clock_timestamp() AS ts)
                        UPDATE nd_payload_reader SET version=version+1,
                          expires_at=LEAST(hard_until,GREATEST(expires_at,ts+CAST(:lease AS bigint)*interval '1 millisecond'))
                        FROM now WHERE $predicate AND token=CAST(:token AS uuid) AND version=:version AND expires_at>ts
                        RETURNING floor(extract(epoch FROM expires_at-ts)*1000)::bigint AS remaining
                    """.trimIndent(), params + mapOf("lease" to leaseMillis, "version" to version))
                        .singleOrNull()?.long("remaining") ?: throw PayloadLeaseExpired()
                }
                version++
                requireLive()
            }
        } finally {
            // On cancellation or an unknown release the lease stops protecting the object at its fixed expiry.
            db.transaction {
                lock(objectKey)
                execute("DELETE FROM nd_payload_reader WHERE $predicate AND token=CAST(:token AS uuid) AND version=:version",
                    params + ("version" to version))
            }
        }
        requireLive()
        return result
    }

    /** Mark before external I/O. A failed or unknown collection is safe to retry using the original key. */
    suspend fun collect(objectKey: String, delete: suspend (String) -> Unit): Boolean {
        outsideTransaction()
        val proof = db.transaction {
            val row = lock(objectKey) ?: return@transaction null
            if (row.long("finalized") == 1L) return@transaction "FINAL"
            val state = row.string("state")
            val params = key(objectKey)
            if (state !in setOf("RETIRING", "DELETED") && execute("""
                UPDATE nd_payload SET state='RETIRING' WHERE $predicate
                  AND retain_until<=clock_timestamp() AND upload_until<=clock_timestamp()
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_ref WHERE $predicate)
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE $predicate AND expires_at>clock_timestamp())
            """.trimIndent(), params) != 1L) return@transaction null
            row.string("upload_phase")
        } ?: return false
        if (proof == "FINAL") return true
        delete(objectKey)
        // Keep the tombstone: DELETE does not prove a previously issued PUT cannot complete later.
        db.execute("UPDATE nd_payload SET state='DELETED',cleanup_final=cleanup_final OR :final WHERE $predicate",
            key(objectKey) + ("final" to (proof in setOf("UNCLAIMED", "SETTLED"))))
        return true
    }

    /** Reserve a bounded sweep before doing I/O. A killed collector becomes eligible again at its persisted retry time. */
    suspend fun cleanupBatch(limit: Int, retryMillis: Long, delete: suspend (String) -> Unit): Int {
        outsideTransaction()
        require(limit in 1..100 && retryMillis in 100..60_000)
        val batch = db.fetchAll("""
            WITH due AS (
                SELECT object_key FROM nd_payload WHERE tenant=:tenant AND NOT cleanup_final
                  AND next_cleanup_at<=clock_timestamp() AND retain_until<=clock_timestamp() AND upload_until<=clock_timestamp()
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_ref r WHERE r.tenant=:tenant AND r.object_key=nd_payload.object_key)
                ORDER BY next_cleanup_at, object_key LIMIT :limit FOR UPDATE SKIP LOCKED
            ) UPDATE nd_payload SET next_cleanup_at=clock_timestamp()+CAST(:retry AS bigint)*interval '1 millisecond'
            FROM due WHERE nd_payload.tenant=:tenant AND nd_payload.object_key=due.object_key
              RETURNING nd_payload.object_key::text AS key
        """.trimIndent(), mapOf("tenant" to tenant, "limit" to limit, "retry" to retryMillis))
        return batch.count { collect(it.string("key"), delete) }
    }

    private fun key(objectKey: String) = mapOf("tenant" to tenant, "key" to objectKey)

    private suspend fun lock(objectKey: String): Row? = db.fetchAll(
        "SELECT state,digest,upload_phase,cleanup_final::int::bigint AS finalized FROM nd_payload WHERE $predicate FOR UPDATE", key(objectKey)).singleOrNull()

    private suspend fun outsideTransaction() {
        check(!db.inTransaction()) { "Payload I/O requires its own transaction boundary" }
    }
}

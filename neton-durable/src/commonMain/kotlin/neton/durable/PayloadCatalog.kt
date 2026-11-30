package neton.durable

import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

data class PayloadUpload(val key: String, val token: String)

/** The catalog coordinates PostgreSQL metadata; callers still authenticate and scope each operation. */
class PayloadCatalog(private val db: DbContext, private val tenant: String) {
    init {
        require(db.dialect is PostgresDialect)
        require(tenant.isNotBlank())
    }

    private val predicate = "tenant=:tenant AND object_key=CAST(:key AS uuid)"

    /** Register before granting any key-scoped, time-bounded upload capability. */
    suspend fun begin(uploadMillis: Long, retainMillis: Long): PayloadUpload {
        outsideTransaction()
        require(uploadMillis in 1..86_400_000 && retainMillis in uploadMillis..2_592_000_000)
        return db.fetchAll("""
            INSERT INTO nd_payload(tenant,upload_until,retain_until)
            VALUES (:tenant,clock_timestamp()+CAST(:upload AS bigint)*interval '1 millisecond',
                clock_timestamp()+CAST(:retain AS bigint)*interval '1 millisecond')
            RETURNING object_key::text AS key,upload_token::text AS token
        """.trimIndent(), mapOf("tenant" to tenant, "upload" to uploadMillis, "retain" to retainMillis))
            .single().let { PayloadUpload(it.string("key"), it.string("token")) }
    }

    /** Call only after verifying the immutable stored bytes against the supplied digest. */
    suspend fun stage(upload: PayloadUpload, digest: String): Boolean {
        outsideTransaction()
        require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        return db.execute("""
            UPDATE nd_payload SET state='STAGED',digest=:digest WHERE $predicate
              AND upload_token=CAST(:token AS uuid) AND state='UPLOADING' AND upload_until>clock_timestamp()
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

    /** A fixed, non-renewable lease for a bounded, buffered read. The caller verifies the digest before delivery. */
    suspend fun <T : Any> read(objectKey: String, owner: String, readerToken: String, leaseMillis: Long,
        getVerified: suspend (key: String, digest: String) -> T): T? {
        outsideTransaction()
        require(leaseMillis in 1..30_000)
        val started = TimeSource.Monotonic.markNow()
        val digest = db.transaction {
            val row = lock(objectKey) ?: return@transaction null
            if (row.string("state") != "LIVE") return@transaction null
            val params = key(objectKey)
            if (fetchAll("SELECT 1 FROM nd_payload_ref WHERE $predicate AND owner=:owner",
                    params + ("owner" to owner)).isEmpty()) return@transaction null
            if (execute("""
                INSERT INTO nd_payload_reader(tenant,object_key,token,expires_at)
                SELECT :tenant,CAST(:key AS uuid),CAST(:token AS uuid),clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond'
                WHERE (SELECT count(*) FROM nd_payload_reader WHERE $predicate AND expires_at>clock_timestamp()) < 16
                ON CONFLICT DO NOTHING
            """.trimIndent(), params + mapOf("token" to readerToken, "lease" to leaseMillis)) != 1L) return@transaction null
            row.string("digest")
        } ?: return null
        try {
            check(started.elapsedNow() < leaseMillis.milliseconds) { "Payload read lease expired" }
            val result = getVerified(objectKey, digest)
            check(started.elapsedNow() < leaseMillis.milliseconds) { "Payload read lease expired" }
            return result
        } finally {
            // On cancellation or an unknown release the lease stops protecting the object at its fixed expiry.
            db.transaction {
                lock(objectKey)
                execute("DELETE FROM nd_payload_reader WHERE $predicate AND token=CAST(:token AS uuid)", key(objectKey) + ("token" to readerToken))
            }
        }
    }

    /** Mark before external I/O. A failed or unknown collection is safe to retry using the original key. */
    suspend fun collect(objectKey: String, delete: suspend (String) -> Unit): Boolean {
        outsideTransaction()
        val eligible = db.transaction {
            val row = lock(objectKey) ?: return@transaction false
            val state = row.string("state")
            if (state in setOf("RETIRING", "DELETED")) return@transaction true
            val params = key(objectKey)
            execute("""
                UPDATE nd_payload SET state='RETIRING' WHERE $predicate
                  AND retain_until<=clock_timestamp() AND upload_until<=clock_timestamp()
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_ref WHERE $predicate)
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE $predicate AND expires_at>clock_timestamp())
            """.trimIndent(), params) == 1L
        }
        if (!eligible) return false
        delete(objectKey)
        // Keep the tombstone: DELETE does not prove a previously issued PUT cannot complete later.
        db.execute("UPDATE nd_payload SET state='DELETED' WHERE $predicate AND state='RETIRING'", key(objectKey))
        return true
    }

    private fun key(objectKey: String) = mapOf("tenant" to tenant, "key" to objectKey)

    private suspend fun lock(objectKey: String): Row? = db.fetchAll(
        "SELECT state,digest FROM nd_payload WHERE $predicate FOR UPDATE", key(objectKey)).singleOrNull()

    private suspend fun outsideTransaction() {
        check(!db.inTransaction()) { "Payload I/O requires its own transaction boundary" }
    }
}

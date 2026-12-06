package neton.durable

import neton.database.api.DbContext

enum class PayloadIoDrainStatus { WAITING, QUIESCENT, DEADLINE_EXCEEDED }

/** Optional, one-way buffered I/O drain. Every actor of this catalog tenant must enable it. */
internal class PayloadIoDrain(private val db: DbContext, private val tenant: String) {
    private val scoped = mapOf("tenant" to tenant)

    private suspend fun DbContext.gate(shared: Boolean): Boolean {
        val lock = if (shared) "pg_try_advisory_xact_lock_shared" else "pg_try_advisory_xact_lock"
        return fetchAll("SELECT $lock(hashtextextended('neton-payload-io-drain:'||:tenant,0)) AS held", scoped)
            .single().boolean("held")
    }

    // Call before locking a payload or reader. The exclusive cut takes no payload or reader locks.
    suspend fun admit(tx: DbContext): Boolean = with(tx) {
        gate(shared = true) && fetchAll("SELECT 1 FROM nd_payload_io_drain WHERE tenant=:tenant", scoped).isEmpty()
    }

    suspend fun admitReferenceChange(tx: DbContext): Boolean {
        check(tx.fetchAll("SELECT current_setting('transaction_isolation') AS level").single().string("level") == "read committed") {
            "Managed payload reference changes require READ COMMITTED for the drain fence"
        }
        return admit(tx)
    }

    // A missing drain has no delivery cutoff; a failed gate permits no delivery.
    suspend fun remainingDeliveryMillis(tx: DbContext): Long? = with(tx) {
        if (!gate(shared = true)) return@with 0L
        fetchAll("""
            SELECT GREATEST(0, floor(extract(epoch FROM deadline-clock_timestamp())*1000)::bigint) AS remaining
            FROM nd_payload_io_drain WHERE tenant=:tenant
        """.trimIndent(), scoped).singleOrNull()?.long("remaining")
    }

    suspend fun start(id: String, timeoutMillis: Long): PayloadIoDrainStatus? {
        require(id.length in 1..128 && timeoutMillis in 1..120_000)
        return db.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            if (!gate(shared = false)) return@transaction null
            execute("""
                INSERT INTO nd_payload_io_drain(tenant,drain_id,timeout_ms,deadline)
                VALUES (:tenant,:id,:timeout,clock_timestamp()+CAST(:timeout AS bigint)*interval '1 millisecond')
                ON CONFLICT DO NOTHING
            """.trimIndent(), scoped + mapOf("id" to id, "timeout" to timeoutMillis))
            status(this, id, timeoutMillis)
        }
    }

    suspend fun status(id: String): PayloadIoDrainStatus? = status(db, id, null)

    private suspend fun status(context: DbContext, id: String, timeoutMillis: Long?): PayloadIoDrainStatus? {
        val row = context.fetchAll("""
            SELECT timeout_ms, CASE WHEN deadline<=statement_timestamp() THEN 'DEADLINE_EXCEEDED'
              WHEN EXISTS (SELECT 1 FROM nd_payload_reader WHERE tenant=:tenant AND expires_at>statement_timestamp())
                OR EXISTS (SELECT 1 FROM nd_payload WHERE tenant=:tenant AND upload_phase IN ('LEGACY','IN_FLIGHT'))
                OR EXISTS (SELECT 1 FROM nd_payload WHERE tenant=:tenant AND NOT cleanup_final AND state='RETIRING')
                THEN 'WAITING' ELSE 'QUIESCENT' END AS status
            FROM nd_payload_io_drain WHERE tenant=:tenant AND drain_id=:id
        """.trimIndent(), scoped + ("id" to id)).singleOrNull() ?: return null
        if (timeoutMillis != null && row.long("timeout_ms") != timeoutMillis) return null
        return PayloadIoDrainStatus.valueOf(row.string("status"))
    }
}

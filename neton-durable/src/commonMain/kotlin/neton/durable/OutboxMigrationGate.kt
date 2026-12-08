package neton.durable

import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

/** Source-side maintenance for one PostgreSQL Outbox writer. Authorize callers before using this API. */
class OutboxMigrationGate(private val db: DbContext, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }

    private val binding = mapOf("resource" to writer.resourceId, "generation" to writer.generation)
    private val matchingWriter = "singleton AND resource_id=:resource AND generation=:generation"

    /** Start a bounded drain; a repeat returns the original database deadline, including after a lost response. */
    suspend fun beginDrain(graceMillis: Long): Long {
        require(graceMillis in 1..120_000)
        return underGate { row ->
            row.longOrNull("deadline")?.let { return@underGate it }
            if (!row.boolean("writable")) throw OutboxWriterUnavailable()
            fetchAll("""
                UPDATE nd_outbox_writer SET drain_deadline=date_trunc('milliseconds',clock_timestamp())
                    + CAST(:grace AS bigint)*interval '1 millisecond'
                WHERE $matchingWriter RETURNING (extract(epoch FROM drain_deadline)*1000)::bigint AS deadline
            """.trimIndent(), binding + ("grace" to graceMillis)).single().long("deadline")
        }
    }

    /** False while prior work can still finish. Freeze revokes unresolved leases without erasing their identity. */
    suspend fun freeze(): Boolean = underGate { row ->
        if (row.longOrNull("deadline") == null) throw OutboxWriterUnavailable()
        if (!row.boolean("writable")) return@underGate true
        val waiting = fetchAll("""
            SELECT EXISTS(SELECT 1 FROM nd_outbox o CROSS JOIN nd_outbox_writer w
                WHERE w.singleton AND o.delivery_state='LEASED'
                  AND LEAST(o.lease_until,w.drain_deadline)>clock_timestamp()) AS waiting
        """.trimIndent()).single().boolean("waiting")
        if (waiting) return@underGate false
        val queryDispatch = fetchAll("""
            SELECT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_result_target')
                AND attname='query_dispatch' AND NOT attisdropped) AS installed
        """.trimIndent()).single().boolean("installed")
        if (queryDispatch) {
            val queryWaiting = fetchAll("""
                SELECT 1 FROM nd_result_target t CROSS JOIN nd_outbox_writer w
                WHERE w.singleton AND t.query_dispatch->>'token' IS NOT NULL AND LEAST(
                    (t.query_dispatch->>'leaseUntil')::bigint,
                    floor(extract(epoch FROM w.drain_deadline)*1000)::bigint
                )>floor(extract(epoch FROM clock_timestamp())*1000)::bigint LIMIT 1
            """.trimIndent()).isNotEmpty()
            if (queryWaiting) return@underGate false
            execute("""
                UPDATE nd_result_target SET query_dispatch=jsonb_build_object('state','RETRY',
                    'attempts',(query_dispatch->>'attempts')::integer,'lastFailure','UNCONFIRMED')
                WHERE query_dispatch->>'state'='LEASED'
            """.trimIndent())
            execute("""
                UPDATE nd_result_target SET query_dispatch=query_dispatch-'token'-'leaseUntil'-'nextPollAt'
                WHERE query_dispatch->>'state'='HANDED_OFF' AND query_dispatch->>'token' IS NOT NULL
            """.trimIndent())
        }
        // Any network side effect is still unknown, including one with a late receipt.
        execute("""
            UPDATE nd_outbox SET delivery_state='RETRY_WAIT',lease_token=NULL,lease_until=NULL,
                last_outcome='UNCONFIRMED',next_attempt_at=clock_timestamp()
            WHERE delivery_state='LEASED'
        """.trimIndent())
        check(execute("UPDATE nd_outbox_writer SET writable=false WHERE $matchingWriter", binding) == 1L)
        true
    }

    /** Hash all frozen submission and delivery facts; this digest is part of the trusted cutover plan. */
    suspend fun manifestDigest(): String = underGate(read = true) { row ->
        requireFrozen(row)
        OutboxCopy.manifest(this)
    }

    suspend fun exportPage(after: String?, limit: Int): OutboxCopyPage? = underGate(read = true) { row ->
        requireFrozen(row)
        OutboxCopy.export(this, after, limit)
    }

    private fun requireFrozen(row: Row) {
        if (row.longOrNull("deadline") == null || row.boolean("writable")) throw OutboxWriterUnavailable()
    }

    private suspend fun <T> underGate(read: Boolean = false, block: suspend DbContext.(Row) -> T): T {
        check(!db.inTransaction()) { "Outbox maintenance cannot join a caller transaction" }
        return db.transaction {
            fetchAll("""
                SELECT set_config(name,limits.millis::text,true) FROM pg_settings
                JOIN (VALUES ('lock_timeout',2000),('statement_timeout',8000)) AS limits(name,millis) USING (name)
                WHERE setting::integer NOT BETWEEN 1 AND limits.millis
            """.trimIndent())
            val row = fetchAll("""
                SELECT writable,(extract(epoch FROM drain_deadline)*1000)::bigint AS deadline
                FROM nd_outbox_writer WHERE $matchingWriter FOR ${if (read) "SHARE" else "UPDATE"}
            """.trimIndent(), binding).singleOrNull() ?: throw OutboxWriterUnavailable()
            block(row)
        }
    }
}

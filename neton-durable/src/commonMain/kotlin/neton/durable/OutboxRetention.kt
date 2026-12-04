package neton.durable

import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

/** PostgreSQL maintenance for the bound single-target Outbox. Authorize the maintenance caller before entry. */
class OutboxRetention(db: DbContext, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }

    private val bridge = DurableTransactionBridge(db, writer)

    /** Redact expired, confirmed payloads without deleting their stable identities, receipts or audit. */
    suspend fun compactAcknowledged(limit: Int): Int {
        require(limit in 1..64)
        return bridge.standalone(write = true) {
            execute("""
                WITH due AS (
                    SELECT s.operation_id FROM nd_submission s JOIN nd_outbox o USING (operation_id)
                    WHERE NOT s.details_compacted AND s.retention_until<=extract(epoch FROM clock_timestamp())
                      AND o.delivery_state='HANDED_OFF' AND o.receipt_id IS NOT NULL AND o.evidence_conflict IS NULL
                    ORDER BY s.retention_until,s.operation_id LIMIT :limit
                ), guarded AS (
                    UPDATE nd_submission s SET details_compacted=true FROM due WHERE s.operation_id=due.operation_id
                    RETURNING s.operation_id
                ) UPDATE nd_outbox o SET payload='' FROM guarded WHERE o.operation_id=guarded.operation_id
            """.trimIndent(), mapOf("limit" to limit)).toInt()
        }
    }
}

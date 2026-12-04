package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import kotlin.coroutines.cancellation.CancellationException

/** PostgreSQL maintenance for the bound single-target Outbox. Authorize the maintenance caller before entry. */
class OutboxRetention(private val db: DbContext, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }

    private val bridge = DurableTransactionBridge(db, writer)

    /** Run explicitly from a service-owned scope. Cancel and join before closing its database. */
    suspend fun run(intervalMillis: Long, limit: Int = 32, onFailure: () -> Unit) {
        require(intervalMillis in 100..3_600_000 && limit in 1..64)
        check(!db.inTransaction()) { "Outbox retention cannot run in a caller transaction" }
        while (currentCoroutineContext().isActive) {
            try {
                compactAcknowledged(limit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutboxWriterUnavailable) {
                // Standby, drain and retirement are not worker failures.
            } catch (_: Exception) {
                onFailure()
            }
            delay(intervalMillis)
        }
    }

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

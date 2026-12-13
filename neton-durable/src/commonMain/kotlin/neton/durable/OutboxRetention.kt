package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import kotlin.coroutines.cancellation.CancellationException

/** PostgreSQL maintenance for the bound Outbox. Authorize the maintenance caller before entry. */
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
                reportWorkerFailure(onFailure)
            }
            delay(intervalMillis)
        }
    }

    /** Redact expired, confirmed payloads without deleting their stable identities, receipts or audit. */
    suspend fun compactAcknowledged(limit: Int): Int {
        require(limit in 1..64)
        return bridge.retain {
            // V026 introduced retention before V029 added the fan-out column.
            val hasGroups = fetchAll("""
                SELECT 1 AS present FROM pg_catalog.pg_attribute
                WHERE attrelid='nd_outbox'::regclass AND attname='fanout_invocation_id' AND NOT attisdropped
            """.trimIndent()).isNotEmpty()
            fun intact(alias: String): String {
                if (!hasGroups) return "TRUE"
                val invocation = "$alias.fanout_invocation_id"
                return "($invocation IS NULL OR ${outboxGroupIntact(invocation)})"
            }
            // Only these two fields may change. Keep compact fingerprints, not retained bodies, in memory.
            val fingerprint = """encode(sha256(convert_to(jsonb_build_array(
                to_jsonb(s)-'details_compacted',to_jsonb(o)-'payload')::text,'UTF8')),'hex')"""
            val selected = fetchAll("""
                SELECT o.operation_id::text AS id,$fingerprint AS witness
                FROM nd_submission s JOIN nd_outbox o USING (namespace,tenant,caller_scope,operation_id)
                WHERE NOT s.details_compacted AND s.retention_until<=extract(epoch FROM clock_timestamp())
                  AND o.delivery_state='HANDED_OFF' AND o.receipt_id IS NOT NULL AND o.evidence_conflict IS NULL
                  AND ${intact("o")}
                ORDER BY s.retention_until,s.operation_id LIMIT :limit FOR UPDATE OF o,s SKIP LOCKED
            """.trimIndent(), mapOf("limit" to limit)).associate { it.string("id") to it.string("witness") }
            if (selected.isEmpty()) return@retain 0
            val args = mapOf("ids" to selected.keys.joinToString(","))
            // A batch may redact just one member. Do not lock busy siblings, but
            // reject a changed sibling (including a previously compacted receipt).
            suspend fun peerWitnesses(): Map<String, String> {
                if (!hasGroups) return emptyMap()
                return fetchAll("""
                    WITH chosen AS (
                        SELECT operation_id,fanout_invocation_id FROM nd_outbox
                        WHERE operation_id=ANY(string_to_array(CAST(:ids AS text), ',')::uuid[])
                    )
                    SELECT o.operation_id::text AS id,
                        encode(sha256(convert_to(jsonb_build_array(s,o)::text,'UTF8')),'hex') AS witness
                    FROM nd_outbox o JOIN nd_submission s USING(operation_id)
                    WHERE o.fanout_invocation_id IN (SELECT fanout_invocation_id FROM chosen)
                      AND NOT EXISTS (SELECT 1 FROM chosen WHERE chosen.operation_id=o.operation_id)
                """.trimIndent(), args).associate { it.string("id") to it.string("witness") }
            }
            val peers = peerWitnesses()
            val changed = execute("""
                WITH guarded AS (
                    UPDATE nd_submission s SET details_compacted=true
                    FROM nd_outbox current WHERE s.operation_id=current.operation_id
                      AND s.operation_id=ANY(string_to_array(CAST(:ids AS text), ',')::uuid[])
                      AND NOT s.details_compacted AND s.retention_until<=extract(epoch FROM clock_timestamp())
                      AND current.delivery_state='HANDED_OFF' AND current.receipt_id IS NOT NULL AND current.evidence_conflict IS NULL
                      AND ${intact("current")}
                    RETURNING s.operation_id
                ) UPDATE nd_outbox o SET payload='' FROM guarded WHERE o.operation_id=guarded.operation_id
            """.trimIndent(), args).toInt()
            if (changed != selected.size) throw OutboxCompactionRejected()
            execute("SET CONSTRAINTS ALL IMMEDIATE")
            val installed = fetchAll("""
                SELECT o.operation_id::text AS id,$fingerprint AS witness
                FROM nd_submission s JOIN nd_outbox o USING (namespace,tenant,caller_scope,operation_id)
                WHERE o.operation_id=ANY(string_to_array(CAST(:ids AS text), ',')::uuid[])
                  AND s.details_compacted AND o.payload='' AND ${intact("o")}
            """.trimIndent(), args).associate { it.string("id") to it.string("witness") }
            if (installed != selected || peerWitnesses() != peers) throw OutboxCompactionRejected()
            changed
        }
    }
}

class OutboxCompactionRejected : IllegalStateException("Outbox retention could not prove the original delivery")

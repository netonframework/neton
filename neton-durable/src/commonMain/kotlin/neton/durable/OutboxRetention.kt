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

    private data class Position(val until: Long, val operation: String)

    /** Run explicitly from a service-owned scope. Cancel and join before closing its database. */
    suspend fun run(intervalMillis: Long, limit: Int = 32, onFailure: () -> Unit) {
        require(intervalMillis in 100..3_600_000 && limit in 1..64)
        check(!db.inTransaction()) { "Outbox retention cannot run in a caller transaction" }
        var reusable: Boolean? = null
        var batch = limit
        var after: Position? = null
        while (currentCoroutineContext().isActive) {
            var single: Position? = null
            try {
                if (reusable == null) {
                    reusable = db.fetchAll("SELECT to_regclass('nd_event_capacity') IS NOT NULL AS reusable")
                        .single().boolean("reusable")
                }
                val changed = compact(batch, after) { single = it }
                if (reusable) retireAcknowledged(limit)
                if (changed == 0) after = null
                batch = if (changed == 0) limit else minOf(limit, batch * 2)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutboxWriterUnavailable) {
                // Standby, drain and retirement are not worker failures.
            } catch (_: Exception) {
                // Retry a failed batch in smaller transactions. Only advance past a
                // single locked candidate; revisit skipped keys on the next pass.
                if (single != null) after = single
                batch = maxOf(1, batch / 2)
                reportWorkerFailure(onFailure)
            }
            delay(intervalMillis)
        }
    }

    /** Redact expired, confirmed payloads without deleting their stable identities, receipts or audit. */
    suspend fun compactAcknowledged(limit: Int): Int {
        require(limit in 1..64)
        return compact(limit, null) {}
    }

    /**
     * Reclaim whole, already redacted groups. Limit counts invocations, return value counts slots.
     * This maintenance operation never deletes a key or changes its receipt.
     */
    suspend fun retireAcknowledged(limit: Int = 32): Int {
        require(limit in 1..64)
        return bridge.standalone(write = true) {
            check(bridge.reusableSlots()) { "Reusable event slots require V084" }
            val members = fetchAll("""
                WITH eligible AS MATERIALIZED (
                    SELECT coalesce(o.fanout_invocation_id,o.operation_id) AS root
                    FROM nd_submission s JOIN nd_outbox o USING(operation_id)
                    WHERE NOT s.retired
                    GROUP BY 1
                    HAVING bool_and(s.details_compacted AND s.retention_until<=extract(epoch FROM clock_timestamp())
                        AND o.kind='EVENT' AND o.reply_mode='NONE' AND o.delivery_state='HANDED_OFF'
                        AND o.payload='' AND o.receipt_id IS NOT NULL AND o.evidence_conflict IS NULL
                        AND o.lease_token IS NULL AND NOT EXISTS (
                            SELECT FROM nd_outbox_recovery_audit a WHERE a.operation_id=o.operation_id))
                    ORDER BY min(s.retention_until),1 LIMIT :limit
                )
                SELECT o.operation_id::text AS id, s.retired,
                    CASE WHEN o.fanout_invocation_id IS NULL THEN NOT EXISTS (
                        SELECT FROM nd_outbox m WHERE m.fanout_invocation_id=o.operation_id
                    ) ELSE ${outboxGroupIntact("o.fanout_invocation_id")} END IS TRUE AS intact
                FROM eligible e JOIN nd_outbox o ON coalesce(o.fanout_invocation_id,o.operation_id)=e.root
                JOIN nd_submission s USING(operation_id)
                ORDER BY o.operation_id FOR UPDATE OF o,s
            """.trimIndent(), mapOf("limit" to limit))
            if (members.isEmpty()) return@standalone 0
            if (members.any { it.boolean("retired") || !it.boolean("intact") }) throw OutboxCompactionRejected()
            val args = mapOf("ids" to members.joinToString(",") { it.string("id") })
            val match = "operation_id=ANY(string_to_array(CAST(:ids AS text), ',')::uuid[])"
            val released = execute("UPDATE nd_submission_slot SET operation_id=NULL WHERE $match", args)
            val archived = execute("UPDATE nd_submission SET retired=true WHERE NOT retired AND $match", args)
            if (released.toInt() != members.size || archived != released) throw OutboxCompactionRejected()
            flushDurableWrites()
            if (!submissionSlotsIntact()) throw OutboxCompactionRejected()
            members.size
        }
    }

    private suspend fun compact(limit: Int, after: Position?, selectedOne: (Position) -> Unit): Int {
        return bridge.retain {
            // V026 introduced retention before V029 added the fan-out column.
            val schema = fetchAll("""
                SELECT EXISTS (SELECT FROM pg_catalog.pg_attribute WHERE attrelid='nd_outbox'::regclass
                    AND attname='fanout_invocation_id' AND NOT attisdropped) AS grouped,
                    to_regclass('nd_outbox_continuation') IS NOT NULL AS reserved,
                    to_regclass('nd_submission_slot') IS NOT NULL AS charged,
                    to_regclass('nd_result_plan') IS NOT NULL AS plans
            """.trimIndent()).single()
            val hasGroups = schema.boolean("grouped")
            val reserved = schema.boolean("reserved")
            val charged = schema.boolean("charged")
            if (reserved && !hasGroups) throw OutboxCompactionRejected()
            fun single(event: String, key: String) = """
                (($key.details_compacted AND $event.payload='') OR ${singleEventMatches(event, key)})
            """.trimIndent()
            fun intact(alias: String): String {
                val invocation = "$alias.fanout_invocation_id"
                // A lost fan-out link cannot authorize erasing the last copy of the envelope.
                val group = if (!hasGroups) single(alias, "s") else """
                    (CASE WHEN $invocation IS NULL THEN ${single(alias, "s")} AND NOT EXISTS (
                        SELECT FROM nd_outbox sibling WHERE sibling.fanout_invocation_id=$alias.operation_id
                    ) ELSE ${outboxGroupIntact(invocation)} END)
                """.trimIndent()
                val intact = "$group AND ${exclusiveEvent(alias, schema.boolean("plans"), hasGroups)}"
                val identity = if (charged)
                    "$intact AND EXISTS (SELECT FROM nd_submission_slot WHERE operation_id=$alias.operation_id)" else intact
                if (!reserved) return identity
                // An unspent reservation or an unresolved peer still needs the original evidence.
                return """
                    $identity AND NOT EXISTS (
                        SELECT FROM nd_outbox_continuation c
                        LEFT JOIN nd_submission p ON p.operation_id=c.parent_operation_id
                        LEFT JOIN nd_submission k ON k.operation_id=c.child_operation_id
                        LEFT JOIN nd_outbox child ON child.operation_id=c.child_operation_id
                        LEFT JOIN nd_outbox parent ON parent.operation_id=c.parent_operation_id
                        WHERE $alias.operation_id IN (c.parent_operation_id,c.child_operation_id)
                          AND ((k.namespace,k.tenant,k.caller_scope,k.submission_key,k.request_digest)=
                               (c.namespace,c.tenant,c.caller_scope,c.child_key,c.child_digest)
                            AND parent.delivery_state='HANDED_OFF' AND child.delivery_state='HANDED_OFF'
                            AND parent.receipt_id IS NOT NULL AND child.receipt_id IS NOT NULL
                            AND (p.namespace,p.tenant,p.caller_scope)=(c.namespace,c.tenant,c.caller_scope)
                            AND ${single("parent", "p")} AND ${single("child", "k")}
                            AND parent.evidence_conflict IS NULL AND child.evidence_conflict IS NULL
                            AND parent.delivery_trace_id IS NOT DISTINCT FROM child.delivery_trace_id
                            AND parent.delivery_parent_span_id IS NOT DISTINCT FROM child.delivery_parent_span_id
                            AND parent.fanout_invocation_id IS NULL AND child.fanout_invocation_id IS NULL) IS NOT TRUE
                    )
                """.trimIndent()
            }
            // V084 retains the same charge until the entire group retires.
            val charge = if (charged) ",(SELECT slot FROM nd_submission_slot WHERE operation_id=s.operation_id)" else ""
            // Only these two fields may change. Keep compact fingerprints, not retained bodies, in memory.
            val fingerprint = """encode(sha256(convert_to(jsonb_build_array(
                to_jsonb(s)-'details_compacted',to_jsonb(o)-'payload'$charge)::text,'UTF8')),'hex')"""
            val resume = if (after == null) "" else
                "AND (s.retention_until,s.operation_id) > (:until,CAST(:operation AS uuid))"
            val selection = if (after == null) mapOf("limit" to limit) else
                mapOf("limit" to limit, "until" to after.until, "operation" to after.operation)
            val rows = fetchAll("""
                SELECT o.operation_id::text AS id,s.retention_until,$fingerprint AS witness
                FROM nd_submission s JOIN nd_outbox o USING (namespace,tenant,caller_scope,operation_id)
                WHERE NOT s.details_compacted AND s.retention_until<=extract(epoch FROM clock_timestamp())
                  AND o.delivery_state='HANDED_OFF' AND o.receipt_id IS NOT NULL AND o.evidence_conflict IS NULL
                  AND ${intact("o")}
                  $resume
                ORDER BY s.retention_until,s.operation_id LIMIT :limit FOR UPDATE OF o,s SKIP LOCKED
            """.trimIndent(), selection)
            if (rows.isEmpty()) return@retain 0
            rows.singleOrNull()?.let { selectedOne(Position(it.long("retention_until"), it.string("id"))) }
            val selected = rows.associate { it.string("id") to it.string("witness") }
            val args = mapOf("ids" to selected.keys.joinToString(","))
            // A batch may redact just one member. Do not lock busy siblings, but
            // reject a changed sibling (including a previously compacted receipt).
            suspend fun peerWitnesses(): Map<String, String> {
                if (!hasGroups && !reserved) return emptyMap()
                val continuations = if (!reserved) "" else """
                    UNION ALL
                    SELECT 'reservation:'||c.parent_operation_id::text AS id,
                        encode(sha256(convert_to(jsonb_build_array(c,s,o$charge)::text,'UTF8')),'hex') AS witness
                    FROM nd_outbox_continuation c
                    LEFT JOIN nd_submission s ON s.operation_id IN (c.parent_operation_id,c.child_operation_id)
                        AND NOT EXISTS (SELECT FROM chosen WHERE chosen.operation_id=s.operation_id)
                    LEFT JOIN nd_outbox o ON o.operation_id=s.operation_id
                    WHERE c.parent_operation_id IN (SELECT operation_id FROM chosen)
                       OR c.child_operation_id IN (SELECT operation_id FROM chosen)
                """.trimIndent()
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
                    $continuations
                """.trimIndent(), args).associate { it.string("id") to it.string("witness") }
            }
            // Recovery history is bounded independently of submissions. A conflict can
            // even name an absent operation. Keep partial tuples visible on legacy schemas.
            suspend fun recoveryWitness(): String = fetchAll("""
                SELECT encode(sha256(convert_to(coalesce(string_agg(
                    encode(sha256(convert_to(jsonb_build_array(c,m,a)::text,'UTF8')),'hex'),
                    '' ORDER BY receipt_id),''),'UTF8')),'hex') AS witness
                FROM nd_management_command c FULL JOIN nd_outbox_recovery_audit a USING(receipt_id)
                LEFT JOIN nd_management_audit m USING(receipt_id)
                WHERE c.scope='$outboxRecoveryCommandScope' OR a.receipt_id IS NOT NULL
            """.trimIndent()).single().string("witness")
            // Check only the original roster: concurrent submissions can join and
            // independent workers can redact details, but neither may re-key a receipt.
            suspend fun identities(roster: String? = null): Pair<String, String> {
                val filter = when {
                    roster != null -> "WHERE s.operation_id=ANY(string_to_array(CAST(:roster AS text), ',')::uuid[])"
                    bridge.reusableSlots() -> "WHERE NOT s.retired"
                    else -> ""
                }
                val join = if (charged) "LEFT JOIN nd_submission_slot slot ON slot.operation_id=s.operation_id" else ""
                val slot = if (charged) ",slot.slot" else ""
                val result = fetchAll("""
                    SELECT string_agg(s.operation_id::text, ',' ORDER BY s.operation_id) AS roster,
                        encode(sha256(string_agg(sha256(convert_to(
                            jsonb_build_array(to_jsonb(s)-'details_compacted'$slot)::text,'UTF8')),
                            ''::bytea ORDER BY s.operation_id)), 'hex') AS witness
                    FROM nd_submission s $join $filter
                """.trimIndent(), if (roster == null) emptyMap() else mapOf("roster" to roster)).single()
                return (result.stringOrNull("roster") ?: throw OutboxCompactionRejected()) to result.string("witness")
            }
            val original = identities()
            val recovery = recoveryWitness()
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
            flushDurableWrites()
            val installed = fetchAll("""
                SELECT o.operation_id::text AS id,$fingerprint AS witness
                FROM nd_submission s JOIN nd_outbox o USING (namespace,tenant,caller_scope,operation_id)
                WHERE o.operation_id=ANY(string_to_array(CAST(:ids AS text), ',')::uuid[])
                  AND s.details_compacted AND o.payload='' AND ${intact("o")}
            """.trimIndent(), args).associate { it.string("id") to it.string("witness") }
            if (installed != selected || peerWitnesses() != peers || recoveryWitness() != recovery ||
                identities(original.first) != original)
                throw OutboxCompactionRejected()
            changed
        }
    }
}

class OutboxCompactionRejected : IllegalStateException("Outbox retention could not prove the original delivery")

package neton.durable

import kotlinx.serialization.Serializable
import neton.database.api.DbContext

/** Bounded PostgreSQL transfer page; use only on the authenticated maintenance channel. */
@Serializable
data class OutboxCopyPage(val after: String?, val last: String, val rows: String, val digest: String)

internal object OutboxCopy {
    const val MAX_PAGE = 16
    private const val MAX_RECORDS = 4096L
    private const val MAX_BYTES = 2_000_000
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun validateCursor(value: String?) = require(value == null || uuid.matches(value.removePrefix("r:")))

    // Never export lease tokens or depend on the session time zone.
    private val record = """
        jsonb_build_object('submission',jsonb_build_object(
          'namespace',s.namespace,'tenant',s.tenant,'caller_scope',s.caller_scope,'submission_key',s.submission_key,
          'operation_id',s.operation_id,'request_digest',s.request_digest,'retention_until',s.retention_until) ||
          jsonb_strip_nulls(jsonb_build_object('details_compacted',nullif(s.details_compacted,false))),
          'message',jsonb_build_object('message_id',o.message_id,'namespace',o.namespace,'tenant',o.tenant,
          'caller_scope',o.caller_scope,'operation_id',o.operation_id,'destination',o.destination,'target_id',o.target_id,
          'subscription_version',o.subscription_version,'operation_type',o.operation_type,'schema_version',o.schema_version,
          'kind',o.kind,'reply_mode',o.reply_mode,'payload',o.payload,'accept_until',o.accept_until,'execute_until',o.execute_until,
          'delivery_state',o.delivery_state,'attempts',o.attempts,'receipt_id',o.receipt_id,'last_outcome',o.last_outcome,
          'next_attempt_at',to_char(o.next_attempt_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"')) ||
          jsonb_strip_nulls(jsonb_build_object('replay_limit',nullif(o.replay_limit,0),
             'evidence_applied',nullif(o.evidence_applied,false),'evidence_conflict',o.evidence_conflict,
             'delivery_trace_id',o.delivery_trace_id,'delivery_parent_span_id',o.delivery_parent_span_id,
             'fanout_invocation_id',o.fanout_invocation_id)))
    """.trimIndent()
    private const val joined = "FROM nd_outbox o JOIN nd_submission s USING (operation_id,namespace,tenant,caller_scope)"
    private const val recoveryCommands = "FROM nd_management_command WHERE scope='$outboxRecoveryCommandScope'"
    private val stream = """
        SELECT o.message_id::text COLLATE "C" AS cursor,$record AS item $joined
        UNION ALL
        SELECT ('r:' || h.receipt_id::text) COLLATE "C",jsonb_build_object(
          'recovery',to_jsonb(h) || jsonb_build_object(
            'decided_at',to_char(h.decided_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"')))
        FROM nd_outbox_recovery_history h
    """.trimIndent()
    private const val intake = "FROM jsonb_array_elements(CAST(CAST(:rows AS text) AS jsonb)) WITH ORDINALITY AS x(item,ord)"
    private const val message = "item->'message'"
    private const val submission = "item->'submission'"
    private const val recovery = "item->'recovery'"

    suspend fun manifest(db: DbContext): String {
        val row = db.fetchAll("""
            SELECT count(*) AS total,count(*) FILTER (WHERE cursor LIKE 'r:%') AS history_count,
                (SELECT count(*) FROM nd_submission) AS submitted_count,
                (SELECT count(*) FROM nd_outbox) AS outbox_count,
                (SELECT count(*) $recoveryCommands) AS command_count,
                (SELECT count(*) FROM nd_outbox_recovery_audit) AS recovery_audit_count,
                count(*) FILTER (WHERE item->'message'->>'delivery_state'='LEASED') AS leased_count,
                encode(sha256(convert_to('neton-outbox-copy-v2:' || coalesce(string_agg(
                  encode(sha256(convert_to(item::text,'UTF8')),'hex'),'' ORDER BY cursor),''),'UTF8')),'hex') AS digest
            FROM ($stream ORDER BY cursor LIMIT ${MAX_RECORDS + 1}) records
        """.trimIndent()).single()
        val total = row.long("total")
        val history = row.long("history_count")
        if (total > MAX_RECORDS || total - history != row.long("submitted_count") ||
            total - history != row.long("outbox_count") || history != row.long("command_count") ||
            history != row.long("recovery_audit_count") ||
            row.long("leased_count") != 0L) throw MigrationBatchConflict()
        if (db.fetchAll("""
            SELECT 1 $joined WHERE o.fanout_invocation_id IS NOT NULL
            GROUP BY o.fanout_invocation_id HAVING count(*) NOT BETWEEN 2 AND 16
              OR count(*) FILTER (WHERE o.operation_id=o.fanout_invocation_id)<>1
              OR count(DISTINCT (o.namespace,o.tenant,o.caller_scope,s.request_digest,s.retention_until))<>1
            LIMIT 1
        """.trimIndent()).isNotEmpty()) throw MigrationBatchConflict()
        return row.string("digest")
    }

    suspend fun export(db: DbContext, after: String?, limit: Int): OutboxCopyPage? {
        validateCursor(after)
        require(limit in 1..MAX_PAGE)
        val row = db.fetchAll("""
            SELECT CASE WHEN octet_length(jsonb_agg(item ORDER BY cursor)::text)<=${MAX_BYTES}
                     THEN jsonb_agg(item ORDER BY cursor)::text END AS rows,max(cursor) AS last FROM (
              SELECT cursor,item FROM ($stream) records
              WHERE CAST(:after AS text) IS NULL OR cursor>CAST(:after AS text)
              ORDER BY cursor LIMIT :limit
            ) page HAVING count(*) > 0
        """.trimIndent(), mapOf("after" to after, "limit" to limit)).singleOrNull() ?: return null
        val last = row.string("last")
        val rows = row.stringOrNull("rows") ?: throw MigrationBatchConflict()
        return OutboxCopyPage(after, last, rows, digest(db, after, last, rows))
    }

    suspend fun validatePage(db: DbContext, page: OutboxCopyPage) {
        validateCursor(page.after)
        validateCursor(page.last)
        require(page.rows.length in 1..MAX_BYTES && page.rows.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_BYTES)
        if (digest(db, page.after, page.last, page.rows) != page.digest) throw MigrationBatchConflict()
    }

    private suspend fun digest(db: DbContext, after: String?, last: String, rows: String): String = db.fetchAll("""
        SELECT encode(sha256(convert_to('neton-outbox-page-v2:' || coalesce(CAST(:after AS text),'') || ':' || :last || ':' || :rows,
          'UTF8')),'hex') AS digest
    """.trimIndent(), mapOf("after" to after, "last" to last, "rows" to rows)).single().string("digest")

    suspend fun requireClosedWriter(db: DbContext, plan: MigrationCutoverPlan) {
        if (db.fetchAll("""
            SELECT 1 FROM nd_outbox_writer WHERE singleton AND resource_id=:resource AND generation=:epoch
              AND NOT writable AND drain_deadline IS NULL FOR UPDATE
        """.trimIndent(), mapOf("resource" to plan.targetResource, "epoch" to plan.targetEpoch)).isEmpty()) {
            throw MigrationBatchConflict()
        }
    }

    suspend fun requireFrozenSource(db: DbContext, plan: MigrationCutoverPlan) {
        if (db.fetchAll("""
            SELECT 1 FROM nd_outbox_writer WHERE singleton AND resource_id=:resource AND generation=:epoch
              AND NOT writable AND drain_deadline IS NOT NULL FOR SHARE
        """.trimIndent(), mapOf("resource" to plan.sourceResource, "epoch" to plan.sourceEpoch)).isEmpty() ||
            manifest(db) != plan.sourceSnapshotDigest) throw MigrationBatchConflict()
    }

    suspend fun applyPage(db: DbContext, batch: MigrationBatch, page: OutboxCopyPage) = with(db) {
        val checkpoint = fetchAll("""
            SELECT coalesce((SELECT 'r:' || receipt_id::text $recoveryCommands ORDER BY receipt_id DESC LIMIT 1),
                (SELECT message_id::text FROM nd_outbox ORDER BY message_id DESC LIMIT 1),'') AS last,
              (SELECT count(*) FROM nd_outbox) AS copied,(SELECT count(*) FROM nd_submission) AS submitted,
              (SELECT count(*) $recoveryCommands) AS history_count
        """.trimIndent()).single()
        if (checkpoint.string("last") != page.after.orEmpty() ||
            checkpoint.long("copied") + checkpoint.long("history_count") != batch.cursor ||
            checkpoint.long("submitted") != checkpoint.long("copied") || batch.nextCursor > MAX_RECORDS)
            throw MigrationBatchConflict()
        val args = mapOf("rows" to page.rows)
        val rows = fetchAll("""
            SELECT coalesce('r:' || ($recovery->>'receipt_id'),$message->>'message_id','') AS id,
              jsonb_exists(item,'recovery') AS history,
              coalesce(CASE WHEN jsonb_exists(item,'recovery') THEN
                NOT jsonb_exists(item,'message') AND NOT jsonb_exists(item,'submission')
                AND $recovery->>'scope'='$outboxRecoveryCommandScope'
                AND $recovery->>'outcome' IN ('APPLIED','CONFLICT')
                AND $recovery->>'digest' ~ '^[0-9a-f]{64}$'
                AND length($recovery->>'actor') BETWEEN 1 AND 128
                AND length($recovery->>'command_id') BETWEEN 1 AND 128
              ELSE jsonb_typeof($submission)='object'
                AND NOT jsonb_exists($message,'lease_token') AND NOT jsonb_exists($message,'lease_until')
                AND $message->>'delivery_state' IN ('READY','RETRY_WAIT','HANDED_OFF','QUARANTINED')
                AND (NOT coalesce(($submission->>'details_compacted')::boolean,false) OR
                     ($message->>'delivery_state'='HANDED_OFF' AND $message->>'payload'='' AND $message->>'receipt_id' IS NOT NULL))
              END,false) AS valid
            $intake ORDER BY ord LIMIT ${MAX_PAGE + 1}
        """.trimIndent(), args)
        if (rows.size !in 1..MAX_PAGE || rows.size.toLong() != batch.nextCursor - batch.cursor ||
            rows.any { !it.boolean("valid") })
            throw MigrationBatchConflict()
        val ids = rows.map { it.string("id") }
        if (ids.last() != page.last || rows.zip(ids).any { (row, id) ->
                if (row.boolean("history")) !id.startsWith("r:") || !uuid.matches(id.removePrefix("r:"))
                else !uuid.matches(id)
            } || !ids.zipWithNext().all { (a,b) -> a < b } ||
            (page.after != null && ids.first() <= page.after)) throw MigrationBatchConflict()
        val history = rows.count { it.boolean("history") }.toLong()
        val messages = rows.size - history
        if (messages > 0) {
            check(execute("""
                INSERT INTO nd_submission SELECT (jsonb_populate_record(NULL::nd_submission,
                  '{"details_compacted":false}'::jsonb || ($submission))).*
                $intake WHERE NOT jsonb_exists(item,'recovery')
            """.trimIndent(), args) == messages)
            check(execute("""
                INSERT INTO nd_outbox SELECT (jsonb_populate_record(NULL::nd_outbox,
                  '{"replay_limit":0,"evidence_applied":false}'::jsonb || ($message))).*
                $intake WHERE NOT jsonb_exists(item,'recovery')
            """.trimIndent(), args) == messages)
        }
        if (history > 0) {
            for (table in listOf("nd_management_command", "nd_management_audit", "nd_outbox_recovery_audit")) {
                check(execute("""
                    INSERT INTO $table SELECT (jsonb_populate_record(NULL::$table,$recovery)).*
                    $intake WHERE jsonb_exists(item,'recovery')
                """.trimIndent(), args) == history)
            }
        }
    }
}

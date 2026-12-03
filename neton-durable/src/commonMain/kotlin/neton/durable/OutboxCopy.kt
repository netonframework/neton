package neton.durable

import kotlinx.serialization.Serializable
import neton.database.api.DbContext

/** Version-one, bounded PostgreSQL transfer page; use only on the authenticated maintenance channel. */
@Serializable
data class OutboxCopyPage(val after: String?, val last: String, val rows: String, val digest: String)

internal object OutboxCopy {
    const val MAX_PAGE = 16
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun validateCursor(value: String?) = require(value == null || uuid.matches(value))

    // The v1 wire shape is explicit. Never export lease tokens or depend on the session time zone.
    private val record = """
        jsonb_build_object('submission',jsonb_build_object(
          'namespace',s.namespace,'tenant',s.tenant,'caller_scope',s.caller_scope,'submission_key',s.submission_key,
          'operation_id',s.operation_id,'request_digest',s.request_digest,'retention_until',s.retention_until),
          'message',jsonb_build_object('message_id',o.message_id,'namespace',o.namespace,'tenant',o.tenant,
          'caller_scope',o.caller_scope,'operation_id',o.operation_id,'destination',o.destination,'target_id',o.target_id,
          'subscription_version',o.subscription_version,'operation_type',o.operation_type,'schema_version',o.schema_version,
          'kind',o.kind,'reply_mode',o.reply_mode,'payload',o.payload,'accept_until',o.accept_until,'execute_until',o.execute_until,
          'delivery_state',o.delivery_state,'attempts',o.attempts,'receipt_id',o.receipt_id,'last_outcome',o.last_outcome,
          'next_attempt_at',to_char(o.next_attempt_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"')) ||
          jsonb_strip_nulls(jsonb_build_object('replay_limit',nullif(o.replay_limit,0),
             'evidence_applied',nullif(o.evidence_applied,false),'evidence_conflict',o.evidence_conflict)))
    """.trimIndent()
    private const val joined = "FROM nd_outbox o JOIN nd_submission s USING (operation_id,namespace,tenant,caller_scope)"
    private const val intake = "FROM jsonb_to_recordset(CAST(CAST(:rows AS text) AS jsonb)) AS x(submission jsonb,message jsonb)"

    suspend fun manifest(db: DbContext): String {
        val row = db.fetchAll("""
            SELECT count(*) AS copied_count,(SELECT count(*) FROM nd_submission) AS submitted_count,
                count(*) FILTER (WHERE o.delivery_state='LEASED') AS leased_count,
                encode(sha256(convert_to('neton-outbox-copy-v1:' || coalesce(string_agg(
                  encode(sha256(convert_to(($record)::text,'UTF8')),'hex'),'' ORDER BY o.message_id),''),'UTF8')),'hex') AS digest
            $joined
        """.trimIndent()).single()
        if (row.long("copied_count") != row.long("submitted_count") || row.long("copied_count") > 4096 ||
            row.long("leased_count") != 0L) throw MigrationBatchConflict()
        return row.string("digest")
    }

    suspend fun export(db: DbContext, after: String?, limit: Int): OutboxCopyPage? {
        validateCursor(after)
        require(limit in 1..MAX_PAGE)
        val row = db.fetchAll("""
            SELECT jsonb_agg(item ORDER BY message_id)::text AS rows, max(message_id::text) AS last FROM (
              SELECT o.message_id,$record AS item $joined
              WHERE CAST(:after AS text) IS NULL OR o.message_id>CAST(CAST(:after AS text) AS uuid)
              ORDER BY o.message_id LIMIT :limit
            ) page HAVING count(*) > 0
        """.trimIndent(), mapOf("after" to after, "limit" to limit)).singleOrNull() ?: return null
        val last = row.string("last")
        val rows = row.string("rows")
        return OutboxCopyPage(after, last, rows, digest(db, after, last, rows))
    }

    suspend fun validatePage(db: DbContext, page: OutboxCopyPage) {
        validateCursor(page.after)
        validateCursor(page.last)
        require(page.rows.length in 1..2_000_000 && page.rows.encodeToByteArray(throwOnInvalidSequence = true).size <= 2_000_000)
        if (digest(db, page.after, page.last, page.rows) != page.digest) throw MigrationBatchConflict()
    }

    private suspend fun digest(db: DbContext, after: String?, last: String, rows: String): String = db.fetchAll("""
        SELECT encode(sha256(convert_to('neton-outbox-page-v1:' || coalesce(CAST(:after AS text),'') || ':' || :last || ':' || :rows,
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
            SELECT coalesce((SELECT message_id::text FROM nd_outbox ORDER BY message_id DESC LIMIT 1),'') AS last,
              (SELECT count(*) FROM nd_outbox) AS copied,(SELECT count(*) FROM nd_submission) AS submitted
        """.trimIndent()).single()
        if (checkpoint.string("last") != page.after.orEmpty() || checkpoint.long("copied") != batch.cursor ||
            checkpoint.long("submitted") != batch.cursor || batch.nextCursor > 4096) throw MigrationBatchConflict()
        val args = mapOf("rows" to page.rows)
        val rows = fetchAll("""
            SELECT message->>'message_id' AS id,message->>'delivery_state' AS state,
              jsonb_exists(message,'lease_token') OR jsonb_exists(message,'lease_until') AS has_lease $intake
        """.trimIndent(), args)
        if (rows.size !in 1..MAX_PAGE || rows.size.toLong() != batch.nextCursor - batch.cursor ||
            rows.any { it.boolean("has_lease") || it.string("state") !in setOf("READY", "RETRY_WAIT", "HANDED_OFF", "QUARANTINED") })
            throw MigrationBatchConflict()
        val ids = rows.map { it.string("id") }
        if (ids.last() != page.last || !ids.all(uuid::matches) || !ids.zipWithNext().all { (a,b) -> a < b } ||
            (page.after != null && ids.first() <= page.after)) throw MigrationBatchConflict()
        check(execute("INSERT INTO nd_submission SELECT (jsonb_populate_record(NULL::nd_submission,x.submission)).* $intake", args) == rows.size.toLong())
        check(execute("""
            INSERT INTO nd_outbox SELECT (jsonb_populate_record(NULL::nd_outbox,
              '{"replay_limit":0,"evidence_applied":false}'::jsonb || x.message)).* $intake
        """.trimIndent(), args) == rows.size.toLong())
    }
}

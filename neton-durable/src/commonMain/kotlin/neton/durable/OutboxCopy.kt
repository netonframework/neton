package neton.durable

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext

/** Bounded PostgreSQL transfer page; use only on the authenticated maintenance channel. */
@Serializable
data class OutboxCopyPage(val after: String?, val last: String, val rows: String, val digest: String)

internal object OutboxCopy {
    // The V084 history is unbounded. Only a sealed full database transfer includes every identity.
    private suspend fun requireBoundedProfile(db: DbContext) {
        if (db.fetchAll("SELECT to_regclass('nd_event_capacity') IS NOT NULL AS reusable")
                .single().boolean("reusable")) throw MigrationBatchConflict()
    }

    const val MAX_PAGE = 16
    private const val MAX_RECORDS = MAX_OUTBOX_SUBMISSIONS + MAX_OUTBOX_RECOVERY_RECEIPTS
    private const val MAX_BYTES = 2_000_000
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun validateCursor(value: String?) = require(value == null || validId(value))
    private fun validId(value: String) = uuid.matches(value) ||
        (value.startsWith("r:") || value.startsWith("s:") || value.startsWith("t:")) && uuid.matches(value.substring(2)) ||
        value == OutboxContinuationTransfer.PROFILE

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
        UNION ALL
        SELECT ('s:' || p.operation_id::text) COLLATE "C",jsonb_build_object(
          'submission',to_jsonb(s), 'result_plan',jsonb_strip_nulls(to_jsonb(p)), 'targets',
          (SELECT coalesce(jsonb_agg(jsonb_build_object('target',jsonb_strip_nulls(to_jsonb(t)),'terminal',
               CASE WHEN a.receipt_id IS NOT NULL THEN to_jsonb(a) || jsonb_build_object(
                 'observed_at',to_char(a.observed_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"')) END)
               ORDER BY t.target_id COLLATE "C"),'[]'::jsonb)
           FROM nd_result_target t LEFT JOIN nd_remote_result a USING (operation_id,target_id)
           WHERE t.operation_id=p.operation_id))
        FROM nd_result_plan p JOIN nd_submission s USING (operation_id,namespace,tenant,caller_scope)
    """.trimIndent()
    private const val intake = "FROM jsonb_array_elements(CAST(CAST(:rows AS text) AS jsonb)) WITH ORDINALITY AS x(item,ord)"
    private const val message = "item->'message'"
    private const val submission = "item->'submission'"
    private const val recovery = "item->'recovery'"
    private const val resultPlan = "item->'result_plan'"
    private const val targets = "item->'targets'"
    private const val targetIntake = "CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof($targets)='array' THEN $targets ELSE '[]'::jsonb END) AS m(member)"

    // V019 archives can predate the V078 write guard. Rebuild the compact six-string JSON
    // digest from typed columns, without stripping whitespace inside caller-controlled keys.
    private const val recoveryDigest = """
        encode(sha256(convert_to(
            '[' || to_json(h.namespace)::text || ',' || to_json(h.tenant)::text ||
            ',' || to_json(h.caller_scope)::text || ',' || to_json(h.operation_id::text)::text ||
            ',' || to_json(h.expected_attempts::text)::text || ',' || to_json(h.reason_code)::text || ']',
            'UTF8')), 'hex')
    """

    // Envelopes precede recovery records. During import an allowance may still be waiting
    // for its decision on a later page; at the final manifest both directions must match.
    private fun invalidGrants(complete: Boolean) = """
        EXISTS (
            SELECT 1 FROM (
                SELECT namespace,tenant,caller_scope,operation_id,
                       min(expected_attempts) AS expected,count(*) AS decisions
                FROM nd_outbox_recovery_history WHERE outcome='APPLIED'
                GROUP BY namespace,tenant,caller_scope,operation_id
            ) g ${if (complete) "FULL" else "LEFT"} JOIN
                (SELECT * FROM nd_outbox WHERE replay_limit>0) o
                USING (namespace,tenant,caller_scope,operation_id)
            WHERE o.operation_id IS NULL OR g.decisions IS DISTINCT FROM 1
               OR o.replay_limit<>g.expected+1 OR o.attempts NOT BETWEEN g.expected AND o.replay_limit
        )
    """

    suspend fun manifest(db: DbContext, installedTarget: Boolean = false): String {
        requireBoundedProfile(db)
        if (!db.submissionSlotsIntact()) throw MigrationBatchConflict()
        val row = db.fetchAll("""
            SELECT count(*) AS total,count(*) FILTER (WHERE cursor LIKE 'r:%') AS history_count,
                count(*) FILTER (WHERE cursor LIKE 's:%') AS plan_count,
                (SELECT count(*) FROM nd_submission) AS submitted_count,
                (SELECT count(*) FROM nd_outbox) AS outbox_count,
                (SELECT count(*) FROM nd_result_plan) AS result_plan_count,
                EXISTS (SELECT 1 FROM nd_result_plan JOIN nd_outbox USING (operation_id)) AS overlapping,
                count(*) FILTER (WHERE cursor LIKE 's:%' AND
                    coalesce(jsonb_array_length(item->'targets') BETWEEN 1 AND 16,false)=false) AS invalid_plans,
                (SELECT count(*) $recoveryCommands) AS command_count,
                (SELECT count(*) FROM nd_outbox_recovery_audit) AS recovery_audit_count,
                EXISTS (SELECT 1 FROM nd_outbox_recovery_history h
                        WHERE (${auditTimeSql("h")}) IS NOT TRUE OR h.digest IS DISTINCT FROM $recoveryDigest) AS invalid_history,
                ${invalidGrants(complete = true)} AS invalid_grants,
                count(*) FILTER (WHERE item->'message'->>'delivery_state'='LEASED') AS leased_count,
                encode(sha256(convert_to('neton-outbox-copy-v2:' || coalesce(string_agg(
                  encode(sha256(convert_to(item::text,'UTF8')),'hex'),'' ORDER BY cursor),''),'UTF8')),'hex') AS digest
            FROM ($stream ORDER BY cursor LIMIT ${MAX_RECORDS + 1}) records
        """.trimIndent()).single()
        val total = row.long("total")
        val history = row.long("history_count")
        val plans = row.long("plan_count")
        if (total > MAX_RECORDS || history > MAX_OUTBOX_RECOVERY_RECEIPTS ||
            total - history > MAX_OUTBOX_SUBMISSIONS || total - history != row.long("submitted_count") ||
            total - history - plans != row.long("outbox_count") || history != row.long("command_count") ||
            plans > 64 || plans != row.long("result_plan_count") || row.long("invalid_plans") != 0L ||
            row.boolean("overlapping") || history != row.long("recovery_audit_count") ||
            row.boolean("invalid_history") || row.boolean("invalid_grants") ||
            row.long("leased_count") != 0L) throw MigrationBatchConflict()
        if (db.fetchAll("""
            SELECT 1 FROM (${outboxGroups("member.fanout_invocation_id IS NOT NULL")}) groups_checked WHERE NOT intact
            UNION ALL
            SELECT 1 FROM nd_outbox o JOIN nd_submission s USING(namespace,tenant,caller_scope,operation_id)
            WHERE o.fanout_invocation_id IS NULL AND NOT s.details_compacted
              -- A shortened retention window changes the digest. Preserve dead letters as history
              -- only when neither replay nor reconciliation is possible. Neither deadline is renewed.
              AND NOT (o.delivery_state='QUARANTINED' AND o.lease_token IS NULL AND o.lease_until IS NULL
                  AND greatest(o.accept_until,o.execute_until,s.retention_until)<=extract(epoch FROM statement_timestamp()))
              AND ${singleEventMatches("o", "s")} IS NOT TRUE
            LIMIT 1
        """.trimIndent()).isNotEmpty()) throw MigrationBatchConflict()
        if (plans > 0 && db.fetchAll("""
            SELECT 1 FROM nd_result_plan p JOIN nd_result_target t USING (operation_id)
            JOIN nd_submission s USING (operation_id)
            GROUP BY p.namespace,p.tenant,p.caller_scope,t.target_id,t.message_id
            HAVING count(*)<>1 OR bool_or(t.accept_until>s.retention_until OR s.details_compacted)
            LIMIT 1
        """.trimIndent()).isNotEmpty()) throw MigrationBatchConflict()
        if (plans > 0) {
            for (plan in db.fetchAll("SELECT operation_id::text AS id FROM nd_result_plan")) {
                if (!db.hasCompleteSenderPlan(plan.string("id"))) throw MigrationBatchConflict()
            }
        }
        val continuation = OutboxContinuationTransfer.view(db, installedTarget) ?: return row.string("digest")
        OutboxContinuationTransfer.validate(db, continuation)
        return db.fetchAll("""
            SELECT encode(sha256(convert_to('neton-outbox-copy-v3:' || :legacy || coalesce(string_agg(
                encode(sha256(convert_to(item::text,'UTF8')),'hex'),'' ORDER BY cursor),''),'UTF8')),'hex') AS digest
            FROM (${continuation.sql}) tail
        """.trimIndent(), mapOf("legacy" to row.string("digest"))).single().string("digest")
    }

    suspend fun export(db: DbContext, after: String?, limit: Int): OutboxCopyPage? {
        requireBoundedProfile(db)
        validateCursor(after)
        require(limit in 1..MAX_PAGE)
        val continuation = OutboxContinuationTransfer.view(db)
        val records = if (continuation == null) stream else "$stream UNION ALL ${continuation.sql}"
        val row = db.fetchAll("""
            SELECT (jsonb_agg(item ORDER BY cursor) FILTER (WHERE bytes<=${MAX_BYTES}))::text AS rows,
                max(cursor) FILTER (WHERE bytes<=${MAX_BYTES}) AS last FROM (
              SELECT cursor,item,sum(octet_length(item::text)+2) OVER (ORDER BY cursor) AS bytes FROM (
              SELECT cursor,item FROM ($records) records
              WHERE CAST(:after AS text) IS NULL OR cursor>CAST(:after AS text)
              ORDER BY cursor LIMIT :limit
              ) bounded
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
        if (OutboxContinuationTransfer.hasProfile(db)) throw MigrationBatchConflict()
        if (OutboxContinuationTransfer.installed(db) &&
            OutboxContinuationTransfer.offer(db, "TARGET")?.move?.matches(plan) == false) throw MigrationBatchConflict()
    }

    suspend fun requireFrozenSource(db: DbContext, plan: MigrationCutoverPlan, standby: OutboxContinuationOffer?) {
        if (OutboxContinuationTransfer.hasProfile(db) != (standby != null)) throw MigrationBatchConflict()
        if (standby != null && (!standby.move.matches(plan) || !OutboxContinuationTransfer.installed(db) ||
                OutboxContinuationTransfer.offer(db, "SOURCE") != standby))
            throw MigrationBatchConflict()
        val source = if (plan.sourceResource.startsWith("outbox-next:") &&
            db.fetchAll("SELECT 1 WHERE to_regclass('public.nd_outbox_successor') IS NOT NULL").isNotEmpty()) {
            db.fetchAll("SELECT predecessor FROM nd_outbox_successor WHERE resource_id=:resource",
                mapOf("resource" to plan.sourceResource)).singleOrNull()?.string("predecessor") ?: plan.sourceResource
        } else plan.sourceResource
        if (db.fetchAll("""
            SELECT 1 FROM nd_outbox_writer WHERE singleton AND resource_id=:resource AND generation=:epoch
              AND NOT writable AND drain_deadline IS NOT NULL FOR SHARE
        """.trimIndent(), mapOf("resource" to source, "epoch" to plan.sourceEpoch)).isEmpty() ||
            manifest(db) != plan.sourceSnapshotDigest) throw MigrationBatchConflict()
    }

    suspend fun installContinuations(db: DbContext, plan: MigrationCutoverPlan) =
        OutboxContinuationTransfer.install(db, plan)

    suspend fun applyPage(db: DbContext, plan: MigrationCutoverPlan, batch: MigrationBatch, page: OutboxCopyPage) {
        requireBoundedProfile(db)
        val rows = (Json.parseToJsonElement(page.rows) as? JsonArray)?.map {
            it as? JsonObject ?: throw MigrationBatchConflict()
        } ?: throw MigrationBatchConflict()
        if (rows.size !in 1..MAX_PAGE || rows.size.toLong() != batch.nextCursor - batch.cursor) throw MigrationBatchConflict()
        val firstTail = rows.indexOfFirst { OutboxContinuationTransfer.cursor(it) != null }.let {
            if (it < 0) rows.size else it
        }
        val target = if (OutboxContinuationTransfer.installed(db)) OutboxContinuationTransfer.offer(db, "TARGET") else null
        val (lastTail, tailCount) = if (target == null) "" to 0L else OutboxContinuationTransfer.checkpoint(db)
        if (tailCount != 0L && firstTail != 0) throw MigrationBatchConflict()
        if (firstTail == rows.size) {
            applyLegacyPage(db, batch, page)
            return
        }
        if (target == null || !target.move.matches(plan)) throw MigrationBatchConflict()
        val tail = rows.drop(firstTail)
        val ids = tail.map { OutboxContinuationTransfer.cursor(it)?.takeIf(::validId) ?: throw MigrationBatchConflict() }
        if (ids.last() != page.last || (page.after != null && ids.first() <= page.after)) throw MigrationBatchConflict()
        if (firstTail > 0) {
            val legacy = rows.take(firstTail)
            fun key(part: String, field: String) =
                ((legacy.last()[part] as? JsonObject)?.get(field) as? JsonPrimitive)?.content
            val last = key("result_plan", "operation_id")?.let { "s:$it" }
                ?: key("recovery", "receipt_id")?.let { "r:$it" } ?: key("message", "message_id")
                ?: throw MigrationBatchConflict()
            applyLegacyPage(db, batch.copy(nextCursor = batch.cursor + firstTail),
                page.copy(last = last, rows = JsonArray(legacy).toString()))
        } else {
            val checkpoint = legacyCheckpoint(db)
            val committed = checkpoint.long("copied") + checkpoint.long("history_count") + checkpoint.long("plans")
            val expectedAfter = lastTail.ifEmpty { checkpoint.string("last") }
            if (expectedAfter != page.after.orEmpty() || committed + tailCount != batch.cursor)
                throw MigrationBatchConflict()
        }
        OutboxContinuationTransfer.stage(db, tail, target)
    }

    // The page export alone cannot detect a deferred insert outside its cursor range.
    suspend fun verifyInstalledPage(db: DbContext, batch: MigrationBatch, page: OutboxCopyPage) {
        val checkpoint = legacyCheckpoint(db)
        val (lastTail, tailCount) = if (OutboxContinuationTransfer.installed(db))
            OutboxContinuationTransfer.checkpoint(db) else "" to 0L
        val submissions = checkpoint.long("copied") + checkpoint.long("plans")
        if (submissions != checkpoint.long("submitted") ||
            submissions + checkpoint.long("history_count") + tailCount != batch.nextCursor ||
            lastTail.ifEmpty { checkpoint.string("last") } != page.last) throw MigrationBatchConflict()
        if (checkpoint.long("plans") == 0L) return
        for (item in Json.parseToJsonElement(page.rows) as JsonArray) {
            val plan = (item as JsonObject)["result_plan"] as? JsonObject ?: continue
            val id = (plan["operation_id"] as? JsonPrimitive)?.content ?: throw MigrationBatchConflict()
            if (!db.hasCompleteSenderPlan(id)) throw MigrationBatchConflict()
        }
    }

    private suspend fun legacyCheckpoint(db: DbContext) = db.fetchAll("""
        SELECT coalesce((SELECT 's:' || operation_id::text FROM nd_result_plan ORDER BY operation_id DESC LIMIT 1),
            (SELECT 'r:' || receipt_id::text $recoveryCommands ORDER BY receipt_id DESC LIMIT 1),
            (SELECT message_id::text FROM nd_outbox ORDER BY message_id DESC LIMIT 1),'') AS last,
          (SELECT count(*) FROM nd_outbox) AS copied,(SELECT count(*) FROM nd_submission) AS submitted,
          (SELECT count(*) FROM nd_result_plan) AS plans,
          (SELECT count(*) $recoveryCommands) AS history_count
    """.trimIndent()).single()

    private suspend fun applyLegacyPage(db: DbContext, batch: MigrationBatch, page: OutboxCopyPage) = with(db) {
        val checkpoint = legacyCheckpoint(this)
        if (checkpoint.string("last") != page.after.orEmpty() ||
            checkpoint.long("copied") + checkpoint.long("history_count") + checkpoint.long("plans") != batch.cursor ||
            checkpoint.long("submitted") != checkpoint.long("copied") + checkpoint.long("plans") || batch.nextCursor > MAX_RECORDS)
            throw MigrationBatchConflict()
        val args = mapOf("rows" to page.rows)
        val rows = fetchAll("""
            SELECT coalesce('s:' || ($resultPlan->>'operation_id'),'r:' || ($recovery->>'receipt_id'),$message->>'message_id','') AS id,
              jsonb_exists(item,'recovery') AS history,
              coalesce($recovery->>'outcome'='APPLIED',false) AS granted,
              jsonb_exists(item,'result_plan') AS planned,
              coalesce(CASE WHEN jsonb_exists(item,'result_plan') THEN
                NOT jsonb_exists(item,'message') AND NOT jsonb_exists(item,'recovery')
                AND jsonb_typeof($submission)='object' AND $submission->>'operation_id'=$resultPlan->>'operation_id'
                AND NOT ($submission->>'details_compacted')::boolean
                AND jsonb_array_length($targets) BETWEEN 1 AND 16
                AND NOT EXISTS (
                  SELECT 1 FROM jsonb_array_elements($targets) AS members(member)
                  WHERE ((member->'target'->>'operation_id')=$resultPlan->>'operation_id'
                    AND (member->'target'->>'accept_until')::bigint<=($submission->>'retention_until')::bigint
                    AND coalesce(member->'target'->'query_dispatch'->>'state','')<>'LEASED'
                    AND NOT coalesce(jsonb_exists(member->'target'->'query_dispatch','token'),false)
                    AND ((NOT jsonb_exists(member->'target','terminal_conflict_digest') AND
                          NOT jsonb_exists(member->'target','terminal_conflict_at_ms')) OR
                         (jsonb_typeof(member->'terminal')='object'
                          AND jsonb_typeof(member->'target'->'terminal_conflict_digest')='string'
                          AND member->'target'->>'terminal_conflict_digest' ~ '^[0-9a-f]{64}$'
                          AND jsonb_typeof(member->'target'->'terminal_conflict_at_ms')='number'
                          AND member->'target'->>'terminal_conflict_at_ms' ~ '^[0-9]{1,19}$'))
                    AND (member->'terminal'='null'::jsonb OR
                        (member->'terminal'->>'operation_id')=$resultPlan->>'operation_id'
                        AND (member->'terminal'->>'target_id')=(member->'target'->>'target_id'))) IS NOT TRUE
                )
              WHEN jsonb_exists(item,'recovery') THEN
                NOT jsonb_exists(item,'message') AND NOT jsonb_exists(item,'submission') AND NOT jsonb_exists(item,'targets')
                AND $recovery->>'scope'='$outboxRecoveryCommandScope'
                AND $recovery->>'outcome' IN ('APPLIED','CONFLICT')
                AND $recovery->>'digest' ~ '^[0-9a-f]{64}$'
                AND length($recovery->>'actor') BETWEEN 1 AND 128
                AND length($recovery->>'command_id') BETWEEN 1 AND 128
              ELSE jsonb_typeof($submission)='object' AND NOT jsonb_exists(item,'targets')
                AND NOT jsonb_exists($message,'lease_token') AND NOT jsonb_exists($message,'lease_until')
                AND $message->>'delivery_state' IN ('READY','RETRY_WAIT','HANDED_OFF','QUARANTINED')
                AND (NOT jsonb_exists($message,'replay_limit') OR
                     (($message->>'replay_limit')::int BETWEEN 2 AND 33 AND
                      ($message->>'attempts')::int BETWEEN ($message->>'replay_limit')::int-1
                                                     AND ($message->>'replay_limit')::int))
                AND (NOT coalesce(($submission->>'details_compacted')::boolean,false) OR
                     ($message->>'delivery_state'='HANDED_OFF' AND $message->>'payload'='' AND $message->>'receipt_id' IS NOT NULL))
              END,false) AS valid
            $intake ORDER BY ord LIMIT ${MAX_PAGE + 1}
        """.trimIndent(), args)
        if (rows.size !in 1..MAX_PAGE || rows.size.toLong() != batch.nextCursor - batch.cursor ||
            rows.any { !it.boolean("valid") })
            throw MigrationBatchConflict()
        val ids = rows.map { it.string("id") }
        if (ids.last() != page.last || rows.zip(ids).any { (row,id) ->
                when {
                    row.boolean("planned") -> !id.startsWith("s:") || !validId(id)
                    row.boolean("history") -> !id.startsWith("r:") || !validId(id)
                    else -> !uuid.matches(id)
                }
            } || !ids.zipWithNext().all { (a,b) -> a < b } ||
            (page.after != null && ids.first() <= page.after)) throw MigrationBatchConflict()
        val history = rows.count { it.boolean("history") }.toLong()
        val plans = rows.count { it.boolean("planned") }.toLong()
        val submissions = rows.size - history
        val messages = submissions - plans
        if (checkpoint.long("history_count") + history > MAX_OUTBOX_RECOVERY_RECEIPTS ||
            checkpoint.long("submitted") + submissions > MAX_OUTBOX_SUBMISSIONS ||
            checkpoint.long("plans") + plans > 64) throw MigrationBatchConflict()
        if (submissions > 0) {
            check(execute("""
                INSERT INTO nd_submission SELECT (jsonb_populate_record(NULL::nd_submission,
                  '{"details_compacted":false}'::jsonb || ($submission))).*
                $intake WHERE NOT jsonb_exists(item,'recovery')
            """.trimIndent(), args) == submissions)
        }
        if (messages > 0) {
            check(execute("""
                INSERT INTO nd_outbox SELECT (jsonb_populate_record(NULL::nd_outbox,
                  '{"replay_limit":0,"evidence_applied":false}'::jsonb || ($message))).*
                $intake WHERE jsonb_exists(item,'message')
            """.trimIndent(), args) == messages)
        }
        if (plans > 0) {
            if (fetchAll("""
                SELECT 1 $intake WHERE jsonb_exists($resultPlan,'callback_local_effect')
                  AND NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_result_plan')
                    AND attname='callback_local_effect' AND NOT attisdropped)
                LIMIT 1
            """.trimIndent(), args).isNotEmpty()) throw MigrationBatchConflict()
            if (fetchAll("""
                SELECT 1 $intake $targetIntake
                CROSS JOIN (VALUES ('query_wire'), ('query_dispatch'), ('command_trace_id'), ('command_parent_span_id'),
                    ('terminal_conflict_digest'), ('terminal_conflict_at_ms'))
                    AS schema_column(name)
                WHERE jsonb_exists(member->'target',schema_column.name)
                  AND NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_result_target')
                    AND attname=schema_column.name AND NOT attisdropped)
                LIMIT 1
            """.trimIndent(), args).isNotEmpty()) throw MigrationBatchConflict()
            check(execute("""
                INSERT INTO nd_result_plan SELECT (jsonb_populate_record(NULL::nd_result_plan,$resultPlan)).*
                $intake WHERE jsonb_exists(item,'result_plan')
            """.trimIndent(), args) == plans)
            execute("""
                INSERT INTO nd_result_target SELECT (jsonb_populate_record(NULL::nd_result_target,member->'target')).*
                $intake $targetIntake
            """.trimIndent(), args)
            execute("""
                INSERT INTO nd_remote_result SELECT (jsonb_populate_record(NULL::nd_remote_result,
                    nullif(member->'terminal','null'::jsonb))).*
                $intake $targetIntake WHERE jsonb_typeof(member->'terminal')='object'
            """.trimIndent(), args)
        }
        if (history > 0) {
            if (fetchAll("""
                SELECT 1 $intake
                CROSS JOIN LATERAL jsonb_populate_record(NULL::nd_outbox_recovery_history,$recovery) h
                WHERE jsonb_exists(item,'recovery') AND h.digest IS DISTINCT FROM $recoveryDigest
                LIMIT 1
            """.trimIndent(), args).isNotEmpty()) throw MigrationBatchConflict()
            for (table in listOf("nd_management_command", "nd_management_audit", "nd_outbox_recovery_audit")) {
                check(execute("""
                    INSERT INTO $table SELECT (jsonb_populate_record(NULL::$table,$recovery)).*
                    $intake WHERE jsonb_exists(item,'recovery')
                """.trimIndent(), args) == history)
            }
            if (rows.any { it.boolean("granted") } &&
                fetchAll("SELECT 1 WHERE ${invalidGrants(complete = false)}").isNotEmpty())
                throw MigrationBatchConflict()
        }
    }
}

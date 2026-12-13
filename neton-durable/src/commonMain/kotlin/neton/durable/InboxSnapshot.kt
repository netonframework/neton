package neton.durable

import neton.database.api.DbContext

internal object InboxSnapshot {
    private const val maxRows = 512L
    private const val maxPage = 4
    private const val maxBytes = 3_200_000

    private class Shape(profile: InboxProfile, val returns: Boolean, val traced: Boolean, val bound: Boolean = false,
        val resultFence: Boolean = false, val invalidFailure: Boolean = false, val recoveryAudit: Boolean = false,
        val reservationFence: Boolean = false) {
        val canImportBinding = bound && returns && resultFence && reservationFence
        private val async = profile == InboxProfile.ASYNC
        val table = if (async) "nd_async_inbox" else "nd_dc03_inbox"
        val other = if (async) "nd_dc03_inbox" else "nd_async_inbox"
        val alias = if (async) "canonical_message_id" else "is_alias"
        private val deadline = if (async) "accept_until" else "expires_at"
        val columns = "namespace,tenant,source_id,target_id,message_id,invocation_id,digest,receipt_id,$deadline,$alias" +
            (if (async) ",received_at,payload,result,rejection" else "") +
            (if (traced) ",receiver_trace_id,receiver_parent_span_id" else "") +
            (if (bound) ",result_operation_id,result_send_until" else "")
        val json = "to_jsonb(i)" + (if (traced) " - 'receiver_trace_id' - 'receiver_parent_span_id'" else "") +
            (if (bound) " - 'result_operation_id' - 'result_send_until'" else "") +
            (if (async) " - 'owner_token' - 'owner_until' || jsonb_build_object('received_at'," +
            "to_char(received_at AT TIME ZONE 'UTC','YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"'))" else "") +
            (if (traced) """
                ||
                CASE WHEN i.receiver_trace_id IS NULL THEN '{}'::jsonb ELSE jsonb_build_object(
                    'receiver_trace_id',i.receiver_trace_id,'receiver_parent_span_id',i.receiver_parent_span_id) END
            """.trimIndent().let { " $it" } else "") +
            (if (bound) """
                || CASE WHEN i.result_operation_id IS NULL THEN '{}'::jsonb ELSE jsonb_build_object(
                    'result_operation_id',i.result_operation_id,'result_send_until',i.result_send_until) END
            """.trimIndent().let { " $it" } else "") +
            if (returns) """
                || coalesce((SELECT jsonb_build_object('result_delivery',
                    to_jsonb(q) - 'lease_token' - 'lease_until' - 'last_failure' - 'recovery_audit' || jsonb_build_object(
                        'state',CASE WHEN q.state='LEASED' THEN 'PENDING' ELSE q.state END,
                        'next_attempt_at',to_char(q.next_attempt_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))
                        || CASE WHEN to_jsonb(q)->>'last_failure' IS NULL THEN '{}'::jsonb
                                ELSE jsonb_build_object('last_failure',to_jsonb(q)->'last_failure') END
                        || CASE WHEN to_jsonb(q)->>'recovery_audit' IS NULL THEN '{}'::jsonb
                                ELSE jsonb_build_object('recovery_audit',to_jsonb(q)->'recovery_audit') END)
                    FROM nd_async_result_outbox q WHERE q.receipt_id=i.receipt_id AND $resultScopeMatch), '{}'::jsonb)
            """.trimIndent() else ""
        val canonicalMatch = "c.namespace=i.namespace AND c.tenant=i.tenant AND c.source_id=i.source_id AND c.target_id=i.target_id" +
            " AND c.$alias IS NULL AND c.invocation_id=i.invocation_id AND c.digest=i.digest AND c.$deadline=i.$deadline" +
            if (async) " AND c.message_id=i.canonical_message_id" else ""
    }

    suspend fun requireEmpty(db: DbContext, move: InboxMove) {
        val shape = shape(db, move)
        if (count(db, move, shape.table) != 0L || count(db, move, shape.other) != 0L) throw MigrationBatchConflict()
        if (shape.returns && count(db, move, "nd_async_result_outbox") != 0L) throw MigrationBatchConflict()
    }

    suspend fun manifest(db: DbContext, move: InboxMove, expectedRows: Long? = null): String {
        val shape = shape(db, move)
        val rows = count(db, move, shape.table)
        if (rows > maxRows || (expectedRows != null && rows != expectedRows) || count(db, move, shape.other) != 0L)
            throw MigrationBatchConflict()
        // The logical digest deliberately removes ownership. A target (including a
        // pooled standby) must independently prove that no execution rights survived.
        if (move.profile == InboxProfile.ASYNC && db.fetchAll("""
            SELECT 1 WHERE EXISTS (SELECT FROM nd_inbox_cutover WHERE $inboxWhere AND standby
                AND resource_id=:target_resource) AND (
                EXISTS (SELECT FROM nd_async_inbox WHERE $inboxWhere AND (owner_token IS NOT NULL OR owner_until IS NOT NULL))
                ${if (shape.returns) "OR EXISTS (SELECT FROM nd_async_result_outbox WHERE $inboxWhere AND (lease_token IS NOT NULL OR lease_until IS NOT NULL OR state='LEASED'))" else ""}
            )
        """.trimIndent(), move.scope.params() + ("target_resource" to move.targetResource)).isNotEmpty())
            throw MigrationBatchConflict()
        requireBoundResults(db, move, shape)
        if (shape.returns && db.fetchAll("""
            SELECT 1 FROM nd_async_result_outbox q WHERE $inboxWhere AND
                (q.lease_until>clock_timestamp() OR
                 (to_jsonb(q)->>'last_failure'='INVALID_ENVELOPE' AND q.state<>'NEEDS_ATTENTION') OR NOT EXISTS(
                    SELECT 1 FROM nd_async_inbox i WHERE i.receipt_id=q.receipt_id
                      AND $resultScopeMatch AND i.canonical_message_id IS NULL
                      AND (i.result IS NOT NULL OR i.rejection IS NOT NULL)))
            LIMIT 1
        """.trimIndent(), move.scope.params()).isNotEmpty()) throw MigrationBatchConflict()
        val row = db.fetchAll("""
            SELECT count(*) FILTER (WHERE i.${shape.alias} IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM ${shape.table} c WHERE ${shape.canonicalMatch})) AS broken,
                encode(sha256(convert_to('neton-inbox-manifest-v1:${move.profile.name}:' || coalesce(string_agg(
                  encode(sha256(convert_to((${shape.json})::text,'UTF8')),'hex'),''
                  ORDER BY i.${shape.alias} IS NOT NULL,i.message_id COLLATE "C"),''),'UTF8')),'hex') AS digest
            FROM ${shape.table} i WHERE $inboxWhere
        """.trimIndent(), move.scope.params()).single()
        if (row.long("broken") != 0L) throw MigrationBatchConflict()
        return row.string("digest")
    }

    suspend fun export(db: DbContext, move: InboxMove, cursor: Long, limit: Int): InboxCopyPage? {
        require(cursor in 0..maxRows && limit in 1..maxPage)
        val shape = shape(db, move)
        val row = db.fetchAll("""
            SELECT jsonb_agg(doc ORDER BY alias,message_id COLLATE "C")::text AS rows,count(*) AS n FROM (
                SELECT ${shape.json} AS doc,message_id,${shape.alias} IS NOT NULL AS alias
                FROM ${shape.table} i WHERE $inboxWhere
                ORDER BY alias,message_id COLLATE "C" LIMIT :limit OFFSET :cursor
            ) p HAVING count(*) > 0
        """.trimIndent(), move.scope.params() + mapOf("cursor" to cursor, "limit" to limit)).singleOrNull() ?: return null
        val rows = row.string("rows")
        bounded(rows)
        val n = row.long("n").toInt()
        return InboxCopyPage(cursor, n, rows, digest(db, move, cursor, n, rows))
    }

    suspend fun validate(db: DbContext, move: InboxMove, batch: MigrationBatch, page: InboxCopyPage) {
        require(page.cursor in 0..maxRows && page.rowCount in 1..maxPage)
        bounded(page.rows)
        if (batch.cursor != page.cursor || batch.nextCursor != page.cursor + page.rowCount || batch.nextCursor > maxRows ||
            batch.requestDigest != page.digest || digest(db, move, page.cursor, page.rowCount, page.rows) != page.digest)
            throw MigrationBatchConflict()
    }

    suspend fun verifyPage(db: DbContext, move: InboxMove, page: InboxCopyPage) {
        val shape = shape(db, move)
        if (count(db, move, shape.table) != page.cursor + page.rowCount ||
            export(db, move, page.cursor, page.rowCount) != page) throw MigrationBatchConflict()
        // The transfer format deliberately strips ownership, so equality alone cannot prove a closed standby.
        if (move.profile == InboxProfile.ASYNC && db.fetchAll("""
            SELECT 1 WHERE EXISTS (SELECT FROM nd_async_inbox WHERE $inboxWhere
                AND (owner_token IS NOT NULL OR owner_until IS NOT NULL))
            ${if (shape.returns) "OR EXISTS (SELECT FROM nd_async_result_outbox WHERE $inboxWhere AND (lease_token IS NOT NULL OR lease_until IS NOT NULL OR state='LEASED'))" else ""}
        """.trimIndent(), move.scope.params()).isNotEmpty()) throw MigrationBatchConflict()
    }

    suspend fun applyPage(db: DbContext, move: InboxMove, page: InboxCopyPage) {
        val shape = shape(db, move)
        if (count(db, move, shape.table) != page.cursor) throw MigrationBatchConflict()
        val args = move.scope.params() + ("rows" to page.rows)
        val canImportBinding = shape.canImportBinding
        if ((!shape.traced || !canImportBinding) && db.fetchAll("""
            SELECT 1 FROM jsonb_array_elements(CAST(CAST(:rows AS text) AS jsonb)) AS x(doc)
            WHERE (NOT :traced AND (jsonb_exists(doc,'receiver_trace_id') OR jsonb_exists(doc,'receiver_parent_span_id')))
               OR (NOT :bound AND (jsonb_exists(doc,'result_operation_id') OR jsonb_exists(doc,'result_send_until')))
            LIMIT 1
        """.trimIndent(), mapOf("rows" to page.rows, "traced" to shape.traced, "bound" to canImportBinding)).isNotEmpty())
            throw MigrationBatchConflict()
        // Scoped explicit columns exclude worker ownership, while foreign keys preserve async alias references.
        val inserted = db.execute("""
            INSERT INTO ${shape.table}(${shape.columns}) SELECT ${shape.columns}
            FROM jsonb_populate_recordset(NULL::${shape.table},CAST(CAST(:rows AS text) AS jsonb))
            WHERE $inboxWhere
        """.trimIndent(), args)
        if (inserted != page.rowCount.toLong()) throw MigrationBatchConflict()
        val delivery = db.fetchAll("""
            SELECT count(*) FILTER (WHERE jsonb_exists(doc,'result_delivery')) AS n,
                   count(*) FILTER (WHERE jsonb_exists(doc->'result_delivery','last_failure')) AS failures,
                   count(*) FILTER (WHERE doc->'result_delivery'->>'last_failure'='INVALID_ENVELOPE') AS invalid,
                   count(*) FILTER (WHERE doc->'result_delivery'->>'last_failure'='INVALID_ENVELOPE'
                        AND doc->'result_delivery'->>'state' IS DISTINCT FROM 'NEEDS_ATTENTION') AS unsafe,
                   count(*) FILTER (WHERE jsonb_exists(doc->'result_delivery','recovery_audit')) AS audited
            FROM jsonb_array_elements(CAST(CAST(:rows AS text) AS jsonb)) AS x(doc)
        """.trimIndent(), mapOf("rows" to page.rows)).single()
        val declared = delivery.long("n")
        if (declared == 0L) {
            requireBoundResults(db, move, shape)
            return
        }
        if (!shape.returns) throw MigrationBatchConflict()
        if (delivery.long("unsafe") != 0L || (delivery.long("invalid") != 0L && !shape.invalidFailure))
            throw MigrationBatchConflict()
        val audited = delivery.long("audited") != 0L
        if (audited && !shape.recoveryAudit) throw MigrationBatchConflict()
        val hasFailures = delivery.long("failures") != 0L
        if (hasFailures && !db.fetchAll("""
            SELECT EXISTS(SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_async_result_outbox')
                AND attname='last_failure' AND NOT attisdropped) AS installed
        """.trimIndent()).single().boolean("installed")) throw MigrationBatchConflict()
        val extraColumns = (if (hasFailures) ",last_failure" else "") + (if (audited) ",recovery_audit" else "")
        val extraValues = (if (hasFailures) ",q.last_failure" else "") + (if (audited) ",q.recovery_audit" else "")
        val copied = db.execute("""
            INSERT INTO nd_async_result_outbox(receipt_id,namespace,tenant,source_id,target_id,wire,
                send_until,state,attempts,next_attempt_at$extraColumns)
            SELECT q.receipt_id,q.namespace,q.tenant,q.source_id,q.target_id,q.wire,
                q.send_until,q.state,q.attempts,q.next_attempt_at$extraValues
            FROM jsonb_array_elements(CAST(CAST(:rows AS text) AS jsonb)) AS x(doc)
            CROSS JOIN LATERAL jsonb_populate_record(NULL::nd_async_result_outbox,doc->'result_delivery') AS q
            JOIN nd_async_inbox i ON i.receipt_id=q.receipt_id AND $resultScopeMatch
            WHERE jsonb_typeof(doc->'result_delivery')='object'
              AND q.receipt_id::text=doc->>'receipt_id' AND i.canonical_message_id IS NULL
              AND (i.result IS NOT NULL OR i.rejection IS NOT NULL)
              AND q.namespace=:ns AND q.tenant=:tenant AND q.source_id=:src AND q.target_id=:dst
              AND q.lease_token IS NULL AND q.lease_until IS NULL AND q.state<>'LEASED'
        """.trimIndent(), args)
        if (copied != declared) throw MigrationBatchConflict()
        requireBoundResults(db, move, shape)
    }

    private suspend fun requireBoundResults(db: DbContext, move: InboxMove, shape: Shape) {
        if (!shape.bound) return
        val inconsistent = if (!shape.canImportBinding) "TRUE" else """
            (i.result IS NOT NULL OR i.rejection IS NOT NULL) AND NOT EXISTS (
                SELECT 1 FROM nd_async_result_outbox q WHERE q.receipt_id=i.receipt_id AND $resultScopeMatch
                  AND ((q.state='NEEDS_ATTENTION' AND to_jsonb(q)->>'last_failure'='INVALID_ENVELOPE')
                       OR (q.send_until=i.result_send_until AND
                           CASE WHEN q.wire IS JSON OBJECT THEN q.wire::jsonb->>'operationId' END=i.result_operation_id::text))
            )
        """.trimIndent()
        if (db.fetchAll("""
            SELECT 1 FROM nd_async_inbox i WHERE $inboxWhere AND i.result_operation_id IS NOT NULL
                AND ($inconsistent) LIMIT 1
        """.trimIndent(), move.scope.params()).isNotEmpty()) throw MigrationBatchConflict()
    }

    private suspend fun shape(db: DbContext, move: InboxMove): Shape {
        if (move.profile != InboxProfile.ASYNC) return Shape(move.profile, returns = false, traced = false)
        val schema = db.fetchAll("""
            SELECT to_regclass('nd_async_result_outbox') IS NOT NULL AS delivery,
                   EXISTS(SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_async_inbox')
                       AND attname='receiver_trace_id' AND NOT attisdropped) AS traced,
                   EXISTS(SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_async_inbox')
                       AND attname='result_operation_id' AND NOT attisdropped) AS bound,
                   EXISTS(SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('nd_async_inbox')
                       AND tgname='nd_async_inbox_result_terminal_fence' AND tgenabled IN ('O','A')
                       AND NOT tgisinternal) AS result_fence,
                   EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid=to_regclass('nd_async_result_outbox')
                       AND conname='nd_async_result_outbox_failure_kind') AS invalid_failure,
                   EXISTS(SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_async_result_outbox')
                       AND attname='recovery_audit' AND NOT attisdropped) AS recovery_audit,
                   $resultReservationFence AS reservation_fence
        """.trimIndent()).single()
        return Shape(move.profile, schema.boolean("delivery"), schema.boolean("traced"), schema.boolean("bound"),
            schema.boolean("result_fence"), schema.boolean("invalid_failure"), schema.boolean("recovery_audit"),
            schema.boolean("reservation_fence"))
    }

    private const val resultScopeMatch = "q.namespace=i.namespace AND q.tenant=i.tenant AND q.source_id=i.source_id AND q.target_id=i.target_id"

    private suspend fun count(db: DbContext, move: InboxMove, table: String) = db.fetchAll("""
        SELECT count(*) AS n FROM (SELECT 1 FROM $table WHERE $inboxWhere LIMIT ${maxRows + 1}) bounded
    """.trimIndent(), move.scope.params()).single().long("n")

    private fun bounded(rows: String) {
        require(rows.length in 1..maxBytes && rows.encodeToByteArray(throwOnInvalidSequence = true).size <= maxBytes)
    }

    private suspend fun digest(db: DbContext, move: InboxMove, cursor: Long, count: Int, rows: String) = db.fetchAll("""
        SELECT encode(sha256(convert_to(jsonb_build_array('neton-inbox-page-v1',CAST(:profile AS text),CAST(:ns AS text),
            CAST(:tenant AS text),CAST(:src AS text),CAST(:dst AS text),CAST(:cursor AS bigint),CAST(:n AS integer),
            CAST(:rows AS text))::text,'UTF8')),'hex') AS digest
    """.trimIndent(), move.scope.params() + mapOf("profile" to move.profile.name, "cursor" to cursor, "n" to count, "rows" to rows))
        .single().string("digest")
}

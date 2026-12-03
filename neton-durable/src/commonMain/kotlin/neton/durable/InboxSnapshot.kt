package neton.durable

import neton.database.api.DbContext

internal object InboxSnapshot {
    private const val maxRows = 512L
    private const val maxPage = 4
    private const val maxBytes = 3_200_000

    private class Shape(profile: InboxProfile) {
        private val async = profile == InboxProfile.ASYNC
        val table = if (async) "nd_async_inbox" else "nd_dc03_inbox"
        val other = if (async) "nd_dc03_inbox" else "nd_async_inbox"
        val alias = if (async) "canonical_message_id" else "is_alias"
        private val deadline = if (async) "accept_until" else "expires_at"
        val columns = "namespace,tenant,source_id,target_id,message_id,invocation_id,digest,receipt_id,$deadline,$alias" +
            if (async) ",received_at,payload,result,rejection" else ""
        val json = "to_jsonb(i)" + if (async) " - 'owner_token' - 'owner_until' || jsonb_build_object('received_at'," +
            "to_char(received_at AT TIME ZONE 'UTC','YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"'))" else ""
        val canonicalMatch = "c.namespace=i.namespace AND c.tenant=i.tenant AND c.source_id=i.source_id AND c.target_id=i.target_id" +
            " AND c.$alias IS NULL AND c.invocation_id=i.invocation_id AND c.digest=i.digest AND c.$deadline=i.$deadline" +
            if (async) " AND c.message_id=i.canonical_message_id" else ""
    }

    suspend fun requireEmpty(db: DbContext, move: InboxMove) {
        val shape = Shape(move.profile)
        if (count(db, move, shape.table) != 0L || count(db, move, shape.other) != 0L) throw MigrationBatchConflict()
    }

    suspend fun manifest(db: DbContext, move: InboxMove): String {
        val shape = Shape(move.profile)
        if (count(db, move, shape.table) > maxRows || count(db, move, shape.other) != 0L) throw MigrationBatchConflict()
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
        val shape = Shape(move.profile)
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

    suspend fun applyPage(db: DbContext, move: InboxMove, page: InboxCopyPage) {
        val shape = Shape(move.profile)
        if (count(db, move, shape.table) != page.cursor) throw MigrationBatchConflict()
        val args = move.scope.params() + ("rows" to page.rows)
        // Scoped explicit columns exclude worker ownership, while foreign keys preserve async alias references.
        val inserted = db.execute("""
            INSERT INTO ${shape.table}(${shape.columns}) SELECT ${shape.columns}
            FROM jsonb_populate_recordset(NULL::${shape.table},CAST(CAST(:rows AS text) AS jsonb))
            WHERE $inboxWhere
        """.trimIndent(), args)
        if (inserted != page.rowCount.toLong()) throw MigrationBatchConflict()
    }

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

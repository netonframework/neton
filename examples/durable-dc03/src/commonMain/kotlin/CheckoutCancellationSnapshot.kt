import neton.database.api.DbContext

/** The application records command ownership in the same transaction as the decision. */
internal object CheckoutCancellationSnapshot {
    const val SCOPE = "checkout"
    const val ACTOR = "checkout-operator"

    suspend fun bind(db: DbContext, saga: String, command: String) {
        check(db.inTransaction())
        check(db.execute("""
            INSERT INTO saga_cancel_receipt(receipt_id,saga_id)
            SELECT receipt_id,:saga FROM nd_management_command
            WHERE scope=:scope AND actor=:actor AND command_id=:id AND outcome IS NULL
        """.trimIndent(), identity + mapOf("saga" to saga, "id" to command)) == 1L)
    }

    suspend fun read(db: DbContext, saga: String): String {
        check(db.inTransaction())
        val rows = db.fetchAll("""
            SELECT COALESCE(jsonb_agg(to_jsonb(t) - 'valid' ORDER BY t.command_id),'[]')::text AS data,
                   COALESCE(bool_and(t.valid IS TRUE),true) AS complete
            FROM (
                SELECT c.command_id,c.digest,c.receipt_id,c.outcome,a.decided_at,
                       c.scope=:scope AND c.actor=:actor AND a.outcome=c.outcome AND isfinite(a.decided_at) AS valid
                FROM saga_cancel_receipt b JOIN nd_management_command c USING(receipt_id)
                LEFT JOIN nd_management_audit a USING(receipt_id)
                WHERE b.saga_id=:saga
            ) t
        """.trimIndent(), identity + ("saga" to saga)).single()
        check(rows.boolean("complete"))
        return rows.string("data")
    }

    suspend fun restore(db: DbContext, saga: String, data: String) {
        check(db.inTransaction())
        val params = identity + mapOf("saga" to saga, "data" to data)
        // A conflicting key or receipt fails the entire activation; it cannot overwrite target history.
        val result = db.fetchAll("""
            WITH rows AS (
                SELECT * FROM jsonb_to_recordset(CAST(:data AS jsonb)) AS r(
                    command_id text,digest text,receipt_id uuid,outcome text,decided_at timestamptz
                )
            ), imported AS (
                INSERT INTO nd_management_command(scope,actor,command_id,digest,receipt_id,outcome)
                SELECT :scope,:actor,command_id,digest,receipt_id,outcome FROM rows
                WHERE length(command_id) BETWEEN 1 AND 128 AND digest ~ '^[0-9a-f]{64}$'
                      AND outcome IN ('APPLIED','CONFLICT')
                RETURNING receipt_id,outcome
            ), audited AS (
                INSERT INTO nd_management_audit(receipt_id,outcome,decided_at)
                SELECT i.receipt_id,i.outcome,r.decided_at FROM imported i JOIN rows r USING(receipt_id)
                RETURNING receipt_id
            ), linked AS (
                INSERT INTO saga_cancel_receipt(receipt_id,saga_id)
                SELECT receipt_id,:saga FROM audited
                RETURNING receipt_id
            )
            SELECT (SELECT count(*) FROM rows)=(SELECT count(*) FROM linked) AS complete
        """.trimIndent(), params).single()
        check(result.boolean("complete"))
    }

    suspend fun verify(db: DbContext, saga: String, data: String) {
        val actual = read(db, saga)
        check(db.fetchAll("""
            WITH expected AS (SELECT * FROM jsonb_to_recordset(CAST(:data AS jsonb)) AS r(
                command_id text,digest text,receipt_id uuid,outcome text,decided_at timestamptz)),
            installed AS (SELECT * FROM jsonb_to_recordset(CAST(:actual AS jsonb)) AS r(
                command_id text,digest text,receipt_id uuid,outcome text,decided_at timestamptz))
            (SELECT * FROM expected EXCEPT ALL SELECT * FROM installed)
            UNION ALL (SELECT * FROM installed EXCEPT ALL SELECT * FROM expected)
            LIMIT 1
        """.trimIndent(), mapOf("data" to data, "actual" to actual)).isEmpty())
    }

    private val identity = mapOf("scope" to SCOPE, "actor" to ACTOR)
}

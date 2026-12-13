import neton.database.api.DbContext

/** Checkout-only timer participant. The caller owns the coordinator checkpoint and retirement transaction. */
internal object CheckoutForwardTimers {
    data class Snapshot(val owners: String, val timers: String)

    suspend fun capture(db: DbContext, saga: String): Snapshot {
        check(db.inTransaction())
        val key = key(saga)
        // Owner operations lock owner before timer; claim locks only the timer and commits independently.
        db.fetchAll("SELECT 1 FROM nd_timer_owner t WHERE $scope ORDER BY t.slot FOR UPDATE", key)
        db.fetchAll("""
            SELECT 1 FROM nd_timer t WHERE $scope
            ORDER BY t.slot,t.incarnation,t.generation FOR UPDATE
        """.trimIndent(), key)

        val owners = CheckoutSnapshotRows.TIMER_OWNERS.read(db, saga)
        val rows = db.fetchAll("""
            SELECT COALESCE(jsonb_agg(
                CASE WHEN t.state='LEASED' THEN to_jsonb(t) || jsonb_build_object(
                    'state','SCHEDULED','token',NULL,'lease_until',NULL,'version',t.version+1)
                ELSE to_jsonb(t) END ORDER BY t.slot,t.incarnation,t.generation), '[]')::text AS data,
                COALESCE(jsonb_agg(
                    CASE WHEN t.state IN ('SCHEDULED','LEASED') THEN to_jsonb(t) || jsonb_build_object(
                        'state','CANCELLED','token',NULL,'lease_until',NULL,'version',t.version+1)
                    ELSE to_jsonb(t) END), '[]')::text AS retired,
                count(*) FILTER (WHERE t.state IN ('SCHEDULED','LEASED')) AS active
            FROM nd_timer t WHERE $scope
        """.trimIndent(), key).single()
        check(db.execute("""
            UPDATE nd_timer t SET state='CANCELLED',token=NULL,lease_until=NULL,version=t.version+1
            WHERE $scope AND t.state IN ('SCHEDULED','LEASED')
        """.trimIndent(), key) == rows.long("active"))
        // The transfer requeues leases, but the source must retain exactly the cancelled history.
        db.execute("SET CONSTRAINTS ALL IMMEDIATE")
        CheckoutSnapshotRows.TIMER_OWNERS.verify(db, saga, owners)
        CheckoutSnapshotRows.TIMERS.verify(db, saga, rows.string("retired"))
        return Snapshot(owners, rows.string("data"))
    }

    /** Restore before publishing the activation receipt, in the same transaction as the checkpoint. */
    suspend fun restore(db: DbContext, saga: String, snapshot: Snapshot) {
        check(db.inTransaction())
        val key = key(saga) + ("data" to snapshot.timers)
        CheckoutSnapshotRows.TIMER_OWNERS.restore(db, saga, snapshot.owners)
        val rows = "jsonb_populate_recordset(NULL::nd_timer,CAST(:data AS jsonb))"
        check(db.fetchAll("""
            SELECT 1 FROM $rows t WHERE ($scope AND t.state IN ('SCHEDULED','FIRED','CANCELLED')
                AND t.token IS NULL AND t.lease_until IS NULL
                AND (t.state<>'SCHEDULED' OR EXISTS (
                    SELECT 1 FROM nd_timer_owner o
                    WHERE (o.scope,o.slot,o.incarnation,o.generation)=(t.scope,t.slot,t.incarnation,t.generation)
                ))) IS NOT TRUE
        """.trimIndent(), key).isEmpty())
        db.execute("INSERT INTO nd_timer SELECT * FROM $rows", mapOf("data" to snapshot.timers))
    }

    private fun key(saga: String): Map<String, String> {
        require(saga.length == 32 && saga.all { it in "0123456789abcdef" })
        return mapOf("id" to saga)
    }

    private const val scope = "t.scope='checkout-reconcile' AND t.slot IN (:id||':reserve',:id||':charge')"
}

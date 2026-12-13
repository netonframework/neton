import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.saga.SagaStartBinding

@Serializable
internal data class CheckoutSnapshot(val saga: String, val version: Int, val state: String,
    val cancelRequested: Boolean, val start: SagaStartBinding?, val outbox: String, val inbox: String,
    val timerOwners: String, val timers: String, val probes: String, val lateResults: String,
    val cancellationAudit: String, val group: CheckoutGroupConfig? = null)

// Every relation is selected and validated against the same fixed checkout scope on both sides.
internal enum class CheckoutSnapshotRows(private val table: String, private val scope: String) {
    OUTBOX("saga_queue", "message_id IN (:id||':reserve:command',:id||':charge:command',:id||':release:command')"),
    INBOX("nd_dc03_inbox", """
        namespace='checkout' AND tenant='local' AND target_id='coordinator' AND is_alias IS NULL
        AND ((source_id='stock' AND message_id IN (:id||':reserve:result',:id||':release:result')) OR
             (source_id='payment' AND message_id=:id||':charge:result'))
        AND message_id=invocation_id||':result'
    """.trimIndent()),
    TIMER_OWNERS("nd_timer_owner", "scope='checkout-reconcile' AND slot IN (:id||':reserve',:id||':charge')"),
    TIMERS("nd_timer", "scope='checkout-reconcile' AND slot IN (:id||':reserve',:id||':charge')"),
    PROBES("saga_probe", "saga_id=:id"),
    LATE_RESULTS("saga_late_result", "saga_id=:id");

    suspend fun read(db: DbContext, id: String): String =
        db.fetchAll("SELECT COALESCE(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)), '[]')::text AS data FROM $table t WHERE $scope",
            mapOf("id" to id)).single().string("data")

    suspend fun verify(db: DbContext, id: String, data: String) {
        // Compare typed rows, not source timestamp formatting or row order.
        val expected = if (this == LATE_RESULTS) "to_jsonb(r)||jsonb_build_object('consumed',true)" else "to_jsonb(r)"
        check(db.fetchAll("""
            WITH expected AS (
                SELECT $expected FROM jsonb_populate_recordset(NULL::$table,CAST(:data AS jsonb)) r
            ), actual AS (SELECT to_jsonb(t) FROM $table t WHERE $scope)
            (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
            UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
            LIMIT 1
        """.trimIndent(), mapOf("id" to id, "data" to data)).isEmpty()) { "Checkout relation changed during activation: $table" }
    }

    suspend fun restore(db: DbContext, id: String, data: String) {
        val rows = "jsonb_populate_recordset(NULL::$table,CAST(:data AS jsonb))"
        check(db.fetchAll("SELECT 1 FROM $rows t WHERE ($scope) IS NOT TRUE", mapOf("id" to id, "data" to data)).isEmpty())
        db.execute("INSERT INTO $table SELECT * FROM $rows", mapOf("data" to data))
    }
}

package neton.durable

import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresOutboxAdmissionRejected
import neton.database.api.DbContext

internal class OutboxContinuationAdmission(private val db: DbContext, scope: OutboxScope) {
    private val scoped = mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller)

    suspend fun reserve(parent: String, continuation: Submission) {
        val saved = db.fetchAll("""
            INSERT INTO nd_outbox_continuation(parent_operation_id,namespace,tenant,caller_scope,child_key,child_digest)
            SELECT CAST(CAST(:parent AS text) AS uuid),:ns,:tenant,:caller,:key,$OUTBOX_SUBMISSION_DIGEST
            FROM (SELECT extract(epoch FROM clock_timestamp()) AS now) t
            WHERE :accept>t.now AND :retain<=t.now+2592000
            RETURNING child_operation_id::text AS id,parent_operation_id=CAST(CAST(:parent AS text) AS uuid)
              AND namespace=:ns AND tenant=:tenant AND caller_scope=:caller
              AND child_key=:key AND child_digest=$OUTBOX_SUBMISSION_DIGEST AS matches
        """.trimIndent(), args(parent, continuation) + mapOf("accept" to continuation.acceptUntil,
            "retain" to continuation.retentionUntil)).singleOrNull()
        if (saved?.boolean("matches") != true || lookup(parent, continuation)?.id != saved.string("id"))
            throw OutboxAdmissionRejected()
    }

    // RETURNING precedes AFTER triggers and the enlisted effect. Replays may already be delivered.
    suspend fun verifyEvent(id: String, event: Submission, trace: String?, span: String?, fresh: Boolean) {
        val envelope = if (fresh) """
            AND o.delivery_state='READY' AND o.destination=:destination AND o.target_id=:target
            AND o.subscription_version=:subscription AND o.operation_type=:operation AND o.schema_version=:schema
            AND o.payload=:payload AND o.accept_until=:accept AND o.execute_until=:execute
            AND s.retention_until=:retain
        """ else ""
        val fields = if (fresh) mapOf("destination" to event.destination, "target" to event.targetId,
            "subscription" to event.subscriptionVersion, "operation" to event.operationType,
            "schema" to event.schemaVersion, "payload" to event.payload, "accept" to event.acceptUntil,
            "execute" to event.executeUntil, "retain" to event.retentionUntil) else emptyMap()
        val saved = db.fetchAll("""
            SELECT 1 AS verified FROM nd_submission s JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
            WHERE s.namespace=:ns AND s.tenant=:tenant AND s.caller_scope=:caller AND s.submission_key=:key
              AND s.operation_id=CAST(CAST(:parent AS text) AS uuid) AND s.request_digest=$OUTBOX_SUBMISSION_DIGEST
              AND o.fanout_invocation_id IS NULL AND o.kind='EVENT' AND o.reply_mode='NONE'
              AND o.delivery_trace_id IS NOT DISTINCT FROM CAST(:trace AS text)
              AND o.delivery_parent_span_id IS NOT DISTINCT FROM CAST(:span AS text)
              $envelope
        """.trimIndent(), args(id, event) + fields + mapOf("trace" to trace, "span" to span))
        if (saved.size != 1) throw OutboxAdmissionRejected()
    }

    class Reservation(val id: String, val trace: OutboxDeliveryTrace?)

    suspend fun lookup(parent: String, continuation: Submission): Reservation? = db.fetchAll("""
        SELECT c.child_operation_id::text AS id,c.child_key=:key AND c.child_digest=$OUTBOX_SUBMISSION_DIGEST AS matches,
            o.operation_id IS NOT NULL AS parent_present,o.delivery_trace_id,o.delivery_parent_span_id
        FROM nd_outbox_continuation c
        LEFT JOIN nd_outbox o ON o.operation_id=c.parent_operation_id
          AND o.namespace=c.namespace AND o.tenant=c.tenant AND o.caller_scope=c.caller_scope
          AND o.fanout_invocation_id IS NULL
        WHERE c.parent_operation_id=CAST(CAST(:parent AS text) AS uuid)
          AND c.namespace=:ns AND c.tenant=:tenant AND c.caller_scope=:caller
    """.trimIndent(), args(parent, continuation)).singleOrNull()?.let { row ->
        if (!row.boolean("matches")) throw SubmissionConflict()
        if (!row.boolean("parent_present")) throw OutboxWriterUnavailable()
        Reservation(row.string("id"), row.stringOrNull("delivery_trace_id")?.let {
            OutboxDeliveryTrace(it, row.string("delivery_parent_span_id"))
        })
    }

    private fun args(parent: String, continuation: Submission) = scoped + mapOf(
        "parent" to parent, "key" to continuation.key, "input" to continuation.digestInput())
}

@OptIn(InternalNetonApi::class)
internal suspend fun <R> outboxContinuationAdmission(block: suspend () -> R): R = try {
    block()
} catch (failure: Exception) {
    if (failure.isPostgresOutboxAdmissionRejected()) throw OutboxAdmissionRejected()
    throw failure
}

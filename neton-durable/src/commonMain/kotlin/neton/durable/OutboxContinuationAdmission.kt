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
        if (saved?.boolean("matches") != true || lookup(parent, continuation, fresh = true)?.id != saved.string("id"))
            throw OutboxAdmissionRejected()
    }

    class Reservation(val id: String, val trace: OutboxDeliveryTrace?)

    suspend fun lookup(parent: String, continuation: Submission): Reservation? =
        lookup(parent, continuation, fresh = false)

    private var checkingExit = false
    private var mustRemainSpent = false

    private suspend fun lookup(parent: String, continuation: Submission, fresh: Boolean): Reservation? {
        val saved = read(parent, continuation) ?: return null
        if ((fresh && saved.spent) || (mustRemainSpent && !saved.spent)) throw OutboxAdmissionRejected()
        // The post-apply lookup strengthens the already registered owner check.
        if (saved.spent) mustRemainSpent = true
        if (!checkingExit) {
            // JOIN returns before the owner's remaining business SQL. Allow redemption, never rebinding.
            DurableTransactionBridge(db, saved.writer, eventOnly = true).verifyAtOwnerExit {
                val final = read(parent, continuation, verifyCapacity = fresh) ?: throw OutboxAdmissionRejected()
                if (final.writer != saved.writer || final.reservation.id != saved.reservation.id ||
                    final.reservation.trace?.traceId != saved.reservation.trace?.traceId ||
                    final.reservation.trace?.parentSpanId != saved.reservation.trace?.parentSpanId ||
                    (mustRemainSpent && !final.spent) || (fresh && !final.spent && !final.open))
                    throw OutboxAdmissionRejected()
            }
            checkingExit = true
        }
        return saved.reservation
    }

    private class Binding(val reservation: Reservation, val writer: OutboxWriter, val spent: Boolean, val open: Boolean)

    // A later BEFORE trigger can consume the same headroom before our INSERT is visible.
    // Together the two lane limits also bound submissions plus unspent reservations.
    private val capacityCheck = """
        (SELECT count(*) <= p.continuation_reserve
            AND (SELECT count(*) FROM nd_submission) - count(s.operation_id)
                <= p.physical_limit - p.continuation_reserve
         FROM nd_outbox_continuation r LEFT JOIN nd_submission s ON s.operation_id=r.child_operation_id)
    """

    private suspend fun read(parent: String, continuation: Submission, verifyCapacity: Boolean = false): Binding? = db.fetchAll("""
        SELECT c.child_operation_id::text AS id,c.child_key=:key AND c.child_digest=$OUTBOX_SUBMISSION_DIGEST AS matches,
            o.operation_id IS NOT NULL AS parent_present,o.delivery_trace_id,o.delivery_parent_span_id,
            w.resource_id,w.generation,:accept>extract(epoch FROM clock_timestamp()) AS still_open,
            child.operation_id IS NOT NULL AS spent,
            ${if (verifyCapacity) capacityCheck else "true"} AS fits,
            ((child.operation_id IS NULL AND keyed.operation_id IS NULL) OR
             (child.operation_id IS NOT NULL AND keyed.operation_id IS NOT DISTINCT FROM child.operation_id
              AND child.request_digest=c.child_digest AND event.operation_id IS NOT NULL
              AND event.fanout_invocation_id IS NULL AND event.kind='EVENT' AND event.reply_mode='NONE'
              AND event.destination=:destination AND event.target_id=:target
              AND event.subscription_version=:subscription AND event.operation_type=:operation
              AND event.schema_version=:schema AND event.accept_until=:accept AND event.execute_until=:execute
              AND child.retention_until=:retain
              AND ((NOT child.details_compacted AND event.payload=:payload) OR
                   (child.details_compacted AND event.payload='' AND event.delivery_state='HANDED_OFF'
                    AND event.receipt_id IS NOT NULL AND child.retention_until<=extract(epoch FROM clock_timestamp())))
              AND event.delivery_trace_id IS NOT DISTINCT FROM o.delivery_trace_id
              AND event.delivery_parent_span_id IS NOT DISTINCT FROM o.delivery_parent_span_id)) AS consistent
        FROM nd_outbox_continuation c
        LEFT JOIN nd_outbox_continuation_profile p ON p.singleton
        LEFT JOIN nd_outbox_writer w ON w.singleton AND w.writable
          AND (w.resource_id,w.generation)=(p.resource_id,p.generation)
        LEFT JOIN nd_outbox o ON o.operation_id=c.parent_operation_id
          AND o.namespace=c.namespace AND o.tenant=c.tenant AND o.caller_scope=c.caller_scope
          AND o.fanout_invocation_id IS NULL AND o.kind='EVENT' AND o.reply_mode='NONE'
        LEFT JOIN nd_submission child ON child.operation_id=c.child_operation_id
        LEFT JOIN nd_submission keyed ON (keyed.namespace,keyed.tenant,keyed.caller_scope,keyed.submission_key)=
          (c.namespace,c.tenant,c.caller_scope,c.child_key)
        LEFT JOIN nd_outbox event ON (event.namespace,event.tenant,event.caller_scope,event.operation_id)=
          (c.namespace,c.tenant,c.caller_scope,c.child_operation_id)
        WHERE c.parent_operation_id=CAST(CAST(:parent AS text) AS uuid)
          AND c.namespace=:ns AND c.tenant=:tenant AND c.caller_scope=:caller
    """.trimIndent(), args(parent, continuation) + mapOf(
        "destination" to continuation.destination, "target" to continuation.targetId,
        "subscription" to continuation.subscriptionVersion, "operation" to continuation.operationType,
        "schema" to continuation.schemaVersion, "payload" to continuation.payload,
        "accept" to continuation.acceptUntil, "execute" to continuation.executeUntil,
        "retain" to continuation.retentionUntil)).singleOrNull()?.let { row ->
        if (!row.boolean("matches")) throw SubmissionConflict()
        if (!row.boolean("parent_present") || row.stringOrNull("resource_id") == null) throw OutboxWriterUnavailable()
        if (!row.boolean("consistent") || !row.boolean("fits")) throw OutboxAdmissionRejected()
        val reservation = Reservation(row.string("id"), row.stringOrNull("delivery_trace_id")?.let {
            OutboxDeliveryTrace(it, row.string("delivery_parent_span_id"))
        })
        Binding(reservation, OutboxWriter(row.string("resource_id"), row.long("generation")),
            row.boolean("spent"), row.boolean("still_open"))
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

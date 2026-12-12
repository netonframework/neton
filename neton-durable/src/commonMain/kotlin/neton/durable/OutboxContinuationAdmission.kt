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
            RETURNING parent_operation_id=CAST(CAST(:parent AS text) AS uuid)
              AND namespace=:ns AND tenant=:tenant AND caller_scope=:caller
              AND child_key=:key AND child_digest=$OUTBOX_SUBMISSION_DIGEST AS matches
        """.trimIndent(), args(parent, continuation) + mapOf("accept" to continuation.acceptUntil,
            "retain" to continuation.retentionUntil)).singleOrNull()
        if (saved?.boolean("matches") != true) throw OutboxAdmissionRejected()
    }

    suspend fun lookup(parent: String, continuation: Submission): String? = db.fetchAll("""
        SELECT child_operation_id::text AS id,child_key=:key AND child_digest=$OUTBOX_SUBMISSION_DIGEST AS matches,
            EXISTS (SELECT 1 FROM nd_outbox o WHERE o.operation_id=c.parent_operation_id
              AND o.namespace=c.namespace AND o.tenant=c.tenant AND o.caller_scope=c.caller_scope
              AND o.fanout_invocation_id IS NULL) AS parent_present
        FROM nd_outbox_continuation c
        WHERE parent_operation_id=CAST(CAST(:parent AS text) AS uuid)
          AND namespace=:ns AND tenant=:tenant AND caller_scope=:caller
    """.trimIndent(), args(parent, continuation)).singleOrNull()?.let {
        if (!it.boolean("matches")) throw SubmissionConflict()
        if (!it.boolean("parent_present")) throw OutboxWriterUnavailable()
        it.string("id")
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

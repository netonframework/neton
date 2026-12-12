package neton.durable

import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresOutboxAdmissionRejected
import neton.database.api.DbContext

internal class OutboxContinuationAdmission(private val db: DbContext, scope: OutboxScope) {
    private val scoped = mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller)

    suspend fun reserve(parent: String, continuation: Submission) {
        if (db.execute("""
            INSERT INTO nd_outbox_continuation(parent_operation_id,namespace,tenant,caller_scope,child_key,child_digest)
            SELECT CAST(CAST(:parent AS text) AS uuid),:ns,:tenant,:caller,:key,$OUTBOX_SUBMISSION_DIGEST
            FROM (SELECT extract(epoch FROM clock_timestamp()) AS now) t
            WHERE :accept>t.now AND :retain<=t.now+2592000
        """.trimIndent(), args(parent, continuation) + mapOf("accept" to continuation.acceptUntil,
            "retain" to continuation.retentionUntil)) != 1L) throw OutboxAdmissionRejected()
    }

    suspend fun lookup(parent: String, continuation: Submission): String? = db.fetchAll("""
        SELECT child_operation_id::text AS id,child_key=:key AND child_digest=$OUTBOX_SUBMISSION_DIGEST AS matches
        FROM nd_outbox_continuation
        WHERE parent_operation_id=CAST(CAST(:parent AS text) AS uuid)
          AND namespace=:ns AND tenant=:tenant AND caller_scope=:caller
    """.trimIndent(), args(parent, continuation)).singleOrNull()?.let {
        if (!it.boolean("matches")) throw SubmissionConflict()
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

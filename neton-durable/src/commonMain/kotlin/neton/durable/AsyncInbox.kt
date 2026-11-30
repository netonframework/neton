package neton.durable

import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

data class InboxScope(val namespace: String, val tenant: String, val source: String, val target: String) {
    init { require(listOf(namespace, tenant, source, target).all { it.length in 1..128 && '\u0000' !in it }) }

    internal fun params() = mapOf("ns" to namespace, "tenant" to tenant, "src" to source, "dst" to target)
}

@Serializable
enum class AsyncInboxState { RECEIVED, SUCCEEDED }

@Serializable
data class AsyncInboxReceipt(val identity: DeliveryIdentity, val receiptId: String, val state: AsyncInboxState, val result: String?)

/**
 * Inline-payload, local database effects only. Authenticate scope and verify the canonical payload digest before entry.
 * A consumer must select one inbox profile for a scope; this is not a second entry point for a synchronous consumer.
 */
class AsyncInbox(private val db: DbContext, private val scope: InboxScope) {
    init { require(db.dialect is PostgresDialect) }

    private val where = "namespace=:ns AND tenant=:tenant AND source_id=:src AND target_id=:dst"

    suspend fun accept(id: DeliveryIdentity, acceptUntil: Long, canonicalPayload: String): AsyncInboxReceipt {
        validate(id)
        check(!db.inTransaction()) { "An async receipt must not escape an outer transaction" }
        requireInline(canonicalPayload)
        val params = scope.params() + mapOf("msg" to id.messageId, "inv" to id.invocationId,
            "digest" to id.requestDigest, "deadline" to acceptUntil, "payload" to canonicalPayload)
        return db.transaction {
            fetchAll("""
                INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,accept_until,payload)
                SELECT :ns,:tenant,:src,:dst,:msg,:inv,:digest,:deadline,:payload
                WHERE :deadline > extract(epoch FROM clock_timestamp()) ON CONFLICT DO NOTHING
            """.trimIndent(), params)
            val row = find(id) ?: run {
                if (fetchAll("SELECT 1 FROM nd_async_inbox WHERE $where AND invocation_id=:inv",
                        scope.params() + ("inv" to id.invocationId)).isNotEmpty()) throw DeliveryConflict()
                throw DeliveryExpired()
            }
            if (row.string("payload") != canonicalPayload) throw DeliveryConflict()
            row.receipt(id, acceptUntil)
        }
    }

    suspend fun lookup(id: DeliveryIdentity, acceptUntil: Long): AsyncInboxReceipt? {
        validate(id)
        check(!db.inTransaction()) { "An async lookup must not observe uncommitted caller writes" }
        return find(id)?.receipt(id, acceptUntil)
    }

    /** The row lock is the claim. Only bounded local transactional effects are allowed; do not perform network I/O here. */
    suspend fun processNext(effect: suspend DbContext.(DeliveryIdentity, String) -> String): Boolean {
        check(!db.inTransaction()) { "Async processing requires its own transaction" }
        return db.transaction {
            val row = fetchAll("""
                SELECT message_id,invocation_id,digest,receipt_id::text AS rid,payload
                FROM nd_async_inbox WHERE $where AND result IS NULL
                ORDER BY received_at,message_id LIMIT 1 FOR UPDATE SKIP LOCKED
            """.trimIndent(), scope.params()).singleOrNull() ?: return@transaction false
            val id = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source, scope.target,
                row.string("message_id"), row.string("invocation_id"), row.string("digest"))
            val result = effect(id, row.string("payload"))
            requireInline(result)
            check(execute("UPDATE nd_async_inbox SET result=:result WHERE receipt_id=CAST(:rid AS uuid) AND result IS NULL",
                mapOf("result" to result, "rid" to row.string("rid"))) == 1L)
            true
        }
    }

    private suspend fun find(id: DeliveryIdentity): Row? = db.fetchAll("""
        SELECT invocation_id,digest,accept_until,receipt_id::text AS rid,payload,result
        FROM nd_async_inbox WHERE $where AND message_id=:msg
    """.trimIndent(), scope.params() + ("msg" to id.messageId)).singleOrNull()

    private fun Row.receipt(id: DeliveryIdentity, acceptUntil: Long): AsyncInboxReceipt {
        if (string("invocation_id") != id.invocationId || string("digest") != id.requestDigest ||
            long("accept_until") != acceptUntil) throw DeliveryConflict()
        val result = stringOrNull("result")
        return AsyncInboxReceipt(id, string("rid"), if (result == null) AsyncInboxState.RECEIVED else AsyncInboxState.SUCCEEDED, result)
    }

    private fun validate(id: DeliveryIdentity) {
        require(id.protocolVersion == 1 && id.namespace == scope.namespace && id.tenant == scope.tenant &&
            id.source == scope.source && id.target == scope.target)
        require(listOf(id.messageId, id.invocationId).all { it.length in 1..128 && '\u0000' !in it })
        require(id.requestDigest.length == 64 && id.requestDigest.all { it in '0'..'9' || it in 'a'..'f' })
    }

    private fun requireInline(value: String) {
        require(value.length <= 65536 && '\u0000' !in value && value.encodeToByteArray().size <= 65536)
    }
}

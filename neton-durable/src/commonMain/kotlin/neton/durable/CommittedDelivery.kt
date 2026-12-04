package neton.durable

import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

@Serializable
data class DeliveryIdentity(val protocolVersion: Int, val namespace: String, val tenant: String,
    val source: String, val target: String, val messageId: String, val invocationId: String, val requestDigest: String)

@Serializable
data class DeliveryReceipt(val identity: DeliveryIdentity, val receiptId: String, val state: String, val resultVersion: Int) {
    fun confirmsSuccess(expected: DeliveryIdentity): Boolean =
        identity == expected && expected.protocolVersion == 1 && state == "SUCCEEDED" && resultVersion == 1 && receiptId.isNotBlank()
}

class DeliveryConflict : Exception()
class DeliveryExpired : Exception()

/** Synchronous local-effect profile only. Authenticate scope and verify the canonical payload digest before entry. */
class CommittedDelivery(private val db: DbContext) {
    init { require(db.dialect is PostgresDialect) }

    suspend fun receive(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit): DeliveryReceipt =
        receiveGuarded(id, expiresAt, {}, effect)

    /** Acquire application fencing before the Inbox row, using the same transaction. */
    suspend fun receiveGuarded(id: DeliveryIdentity, expiresAt: Long,
        before: suspend DbContext.() -> Unit, effect: suspend DbContext.() -> Unit): DeliveryReceipt {
        check(!db.inTransaction()) { "A receipt cannot escape an uncommitted outer transaction" }
        return db.transaction {
            inboxAdmission(id.inboxScope(), InboxProfile.COMMITTED)
            before()
            receiveInTransaction(id, expiresAt, effect)
        }
    }

    /** Join the caller's transaction without releasing an uncommitted wire ACK. */
    suspend fun applyInTransaction(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit) {
        check(db.inTransaction()) { "applyInTransaction requires a caller transaction" }
        db.inboxAdmission(id.inboxScope(), InboxProfile.COMMITTED)
        receiveInTransaction(id, expiresAt, effect)
    }

    private suspend fun receiveInTransaction(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit): DeliveryReceipt {
        require(id.protocolVersion == 1 && listOf(id.namespace, id.tenant, id.source, id.target, id.messageId,
            id.invocationId).all { it.length in 1..128 } && id.requestDigest.length == 64)
        val scope = mapOf("ns" to id.namespace, "tenant" to id.tenant, "src" to id.source, "dst" to id.target)
        val key = scope + ("msg" to id.messageId)
        val where = "namespace=:ns AND tenant=:tenant AND source_id=:src AND target_id=:dst"
        val invocation = scope + ("op" to id.invocationId)
        val parameters = invocation + mapOf("msg" to id.messageId, "digest" to id.requestDigest, "expiry" to expiresAt)
        val rowFields = "invocation_id,digest,expires_at,receipt_id::text AS rid"
        val byMessage = "SELECT $rowFields FROM nd_dc03_inbox WHERE $where AND message_id=:msg"
        suspend fun checkNew(row: Row?) {
            if (row?.boolean("in_window") != false) return
            // This entry point can join a caller transaction. Do not leave a late
            // receipt behind if the caller catches DeliveryExpired and commits.
            check(db.execute("DELETE FROM nd_dc03_inbox WHERE $where AND message_id=:msg", key) == 1L)
            throw DeliveryExpired()
        }
        return with(db) {
            val inserted = fetchAll("""
                INSERT INTO nd_dc03_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,expires_at)
                SELECT :ns,:tenant,:src,:dst,:msg,:op,:digest,:expiry WHERE :expiry > extract(epoch from clock_timestamp())
                ON CONFLICT DO NOTHING RETURNING expires_at>extract(epoch FROM clock_timestamp()) AS in_window
            """.trimIndent(), parameters)
            checkNew(inserted.singleOrNull())
            val row = fetchAll(byMessage, key).singleOrNull() ?: run {
                // A different message can refer to the same committed operation, but must have its own receipt.
                val canonical = fetchAll("SELECT $rowFields FROM nd_dc03_inbox WHERE $where AND invocation_id=:op AND is_alias IS NULL",
                    invocation).singleOrNull() ?: throw DeliveryExpired()
                if (canonical.string("digest") != id.requestDigest || canonical.long("expires_at") != expiresAt) {
                    throw DeliveryConflict()
                }
                fetchAll("""
                    INSERT INTO nd_dc03_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,expires_at,is_alias)
                    SELECT :ns,:tenant,:src,:dst,:msg,:op,:digest,:expiry,true WHERE :expiry > extract(epoch from clock_timestamp())
                    ON CONFLICT DO NOTHING RETURNING $rowFields,expires_at>extract(epoch FROM clock_timestamp()) AS in_window
                """.trimIndent(), parameters).singleOrNull().also { checkNew(it) } ?: fetchAll(byMessage, key).singleOrNull()
                    ?: throw DeliveryExpired()
            }
            if (row.string("invocation_id") != id.invocationId || row.string("digest") != id.requestDigest ||
                row.long("expires_at") != expiresAt) throw DeliveryConflict()
            if (inserted.isNotEmpty()) effect()
            DeliveryReceipt(id, row.string("rid"), "SUCCEEDED", 1)
        }
    }

    /** Read from the authoritative writer, using the same authenticated scope as receive. */
    suspend fun lookup(id: DeliveryIdentity, expiresAt: Long): DeliveryReceipt? = lookupAt(id, expiresAt, null)

    internal suspend fun lookupAt(id: DeliveryIdentity, expiresAt: Long, proof: MigrationActivationReceipt?): DeliveryReceipt? {
        check(!db.inTransaction()) { "An authoritative lookup must not observe uncommitted caller writes" }
        if (id.protocolVersion != 1) throw DeliveryConflict()
        val scope = id.inboxScope()
        return db.transaction {
            if (proof == null) inboxAdmission(scope, InboxProfile.COMMITTED) else inboxAuthorityAdmission(scope, InboxProfile.COMMITTED, proof)
            val row = fetchAll("""
                SELECT invocation_id,digest,expires_at,receipt_id::text AS rid FROM nd_dc03_inbox
                WHERE namespace=:ns AND tenant=:tenant AND source_id=:src AND target_id=:dst AND message_id=:msg
            """.trimIndent(), scope.params() + ("msg" to id.messageId)).singleOrNull() ?: return@transaction null
            if (row.string("invocation_id") != id.invocationId || row.string("digest") != id.requestDigest ||
                row.long("expires_at") != expiresAt) throw DeliveryConflict()
            DeliveryReceipt(id, row.string("rid"), "SUCCEEDED", 1)
        }
    }
}

private fun DeliveryIdentity.inboxScope() = InboxScope(namespace, tenant, source, target)

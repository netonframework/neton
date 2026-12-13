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
class CommittedDelivery(internal val db: DbContext) {
    init { require(db.dialect is PostgresDialect) }

    suspend fun receive(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit): DeliveryReceipt =
        receiveGuarded(id, expiresAt, {}, effect)

    /** Acquire application fencing before the Inbox row, using the same transaction. */
    suspend fun receiveGuarded(id: DeliveryIdentity, expiresAt: Long,
        before: suspend DbContext.() -> Unit, effect: suspend DbContext.() -> Unit): DeliveryReceipt {
        val receiptId = db.inboxTransaction(id.inboxScope(), InboxProfile.COMMITTED,
            boundaryError = "A receipt cannot escape an uncommitted outer transaction") {
            before()
            requireDurableCommit()
            receiveInTransaction(id, expiresAt, effect)
        }
        return DeliveryReceipt(id, receiptId, "SUCCEEDED", 1)
    }

    /** Requires db.transaction(delivery, scope). No wire ACK; a failed effect marks the owner rollback-only. */
    suspend fun applyInTransaction(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit) {
        db.joinCommittedInbox(id.inboxScope(), this) {
            receiveInTransaction(id, expiresAt, effect)
        }
    }

    private suspend fun receiveInTransaction(id: DeliveryIdentity, expiresAt: Long, effect: suspend DbContext.() -> Unit): String {
        require(id.protocolVersion == 1 && listOf(id.namespace, id.tenant, id.source, id.target, id.messageId,
            id.invocationId).all { it.length in 1..128 } && id.requestDigest.length == 64)
        val scope = mapOf("ns" to id.namespace, "tenant" to id.tenant, "src" to id.source, "dst" to id.target)
        val where = "namespace=:ns AND tenant=:tenant AND source_id=:src AND target_id=:dst"
        val invocation = scope + ("op" to id.invocationId)
        val parameters = invocation + mapOf("msg" to id.messageId, "digest" to id.requestDigest, "expiry" to expiresAt)
        val rowFields = "invocation_id,digest,expires_at,receipt_id::text AS rid"
        suspend fun checkNew(row: Row?) {
            if (row?.boolean("in_window") != false) return
            // This entry point can join a caller transaction. Do not leave a late
            // receipt behind if the caller catches DeliveryExpired and commits.
            db.joinedMutation {
                if (execute("DELETE FROM nd_dc03_inbox WHERE $where AND message_id=:msg AND receipt_id=CAST(:rid AS uuid)",
                        scope + mapOf("msg" to id.messageId, "rid" to row.string("rid"))) != 1L) throw InboxUnavailable()
            }
            throw DeliveryExpired()
        }
        suspend fun verifyStored(rid: String, alias: Boolean): Row {
            val stored = find(id) ?: throw InboxUnavailable()
            if (stored.string("rid") != rid || stored.boolean("alias_row") != alias ||
                stored.string("invocation_id") != id.invocationId || stored.string("digest") != id.requestDigest ||
                stored.long("expires_at") != expiresAt) throw InboxUnavailable()
            return stored
        }
        suspend fun staged(row: Row): String {
            val rid = row.string("rid")
            val alias = row.boolean("alias_row")
            val canonical = row.string("canonical_rid")
            val message = row.string("canonical_msg")
            db.atCommittedInboxExit(id.inboxScope()) {
                val stored = verifyStored(rid, alias)
                if (stored.string("canonical_rid") != canonical || stored.string("canonical_msg") != message) {
                    throw InboxUnavailable()
                }
            }
            return rid
        }
        return with(db) {
            val inserted = fetchAll("""
                INSERT INTO nd_dc03_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,expires_at)
                SELECT :ns,:tenant,:src,:dst,:msg,:op,:digest,:expiry WHERE :expiry > extract(epoch from clock_timestamp())
                ON CONFLICT DO NOTHING RETURNING receipt_id::text AS rid,expires_at>extract(epoch FROM clock_timestamp()) AS in_window
            """.trimIndent(), parameters).singleOrNull()
            checkNew(inserted)
            if (inserted != null) return@with joinedMutation {
                // The effect can run arbitrary local SQL. A changed receipt must abort even a caught JOIN.
                val rid = inserted.string("rid")
                verifyStored(rid, alias = false)
                effect()
                requireDurableCommit()
                staged(verifyStored(rid, alias = false))
            }
            val row = find(id) ?: run {
                // A different message can refer to the same committed operation, but must have its own receipt.
                val canonical = fetchAll("SELECT $rowFields FROM nd_dc03_inbox WHERE $where AND invocation_id=:op AND is_alias IS NULL",
                    invocation).singleOrNull() ?: throw DeliveryExpired()
                if (canonical.string("digest") != id.requestDigest || canonical.long("expires_at") != expiresAt) {
                    throw DeliveryConflict()
                }
                val alias = fetchAll("""
                    INSERT INTO nd_dc03_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,expires_at,is_alias)
                    SELECT :ns,:tenant,:src,:dst,:msg,:op,:digest,:expiry,true WHERE :expiry > extract(epoch from clock_timestamp())
                    ON CONFLICT DO NOTHING RETURNING $rowFields,expires_at>extract(epoch FROM clock_timestamp()) AS in_window
                """.trimIndent(), parameters).singleOrNull().also { checkNew(it) }
                if (alias == null) find(id) ?: throw DeliveryExpired()
                else joinedMutation {
                    val stored = verifyStored(alias.string("rid"), alias = true)
                    if (stored.string("canonical_rid") != canonical.string("rid")) throw InboxUnavailable()
                    stored
                }
            }
            if (row.string("invocation_id") != id.invocationId || row.string("digest") != id.requestDigest ||
                row.long("expires_at") != expiresAt) throw DeliveryConflict()
            staged(row)
        }
    }

    // A missing canonical row is not a missing message. Never acknowledge an orphan alias.
    private suspend fun find(id: DeliveryIdentity): Row? = db.fetchAll("""
        SELECT a.invocation_id,a.digest,a.expires_at,a.receipt_id::text AS rid,a.is_alias IS TRUE AS alias_row,
               c.receipt_id IS NOT NULL AS valid_binding,c.receipt_id::text AS canonical_rid,c.message_id AS canonical_msg
        FROM nd_dc03_inbox a
        LEFT JOIN nd_dc03_inbox c ON c.namespace=a.namespace AND c.tenant=a.tenant
            AND c.source_id=a.source_id AND c.target_id=a.target_id AND c.is_alias IS NULL
            AND c.invocation_id=a.invocation_id AND c.digest=a.digest AND c.expires_at=a.expires_at
        WHERE a.namespace=:ns AND a.tenant=:tenant AND a.source_id=:src AND a.target_id=:dst AND a.message_id=:msg
    """.trimIndent(), id.inboxScope().params() + ("msg" to id.messageId)).singleOrNull()?.also {
        if (!it.boolean("valid_binding")) throw InboxUnavailable()
    }

    /** Read from the authoritative writer, using the same authenticated scope as receive. */
    suspend fun lookup(id: DeliveryIdentity, expiresAt: Long): DeliveryReceipt? = lookupAt(id, expiresAt, null)

    internal suspend fun lookupAt(id: DeliveryIdentity, expiresAt: Long, proof: MigrationActivationReceipt?): DeliveryReceipt? {
        if (id.protocolVersion != 1) throw DeliveryConflict()
        val scope = id.inboxScope()
        return db.inboxTransaction(scope, InboxProfile.COMMITTED, proof) {
            val row = find(id) ?: return@inboxTransaction null
            if (row.string("invocation_id") != id.invocationId || row.string("digest") != id.requestDigest ||
                row.long("expires_at") != expiresAt) throw DeliveryConflict()
            DeliveryReceipt(id, row.string("rid"), "SUCCEEDED", 1)
        }
    }
}

private fun DeliveryIdentity.inboxScope() = InboxScope(namespace, tenant, source, target)

package neton.durable

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

internal const val outboxRecoveryCommandScope = "outbox-recovery-v1"

/** One authorized retry of the original delivery, never a fresh message or a claim of non-execution. */
data class OutboxRecoveryCommand(val operationId: String, val commandId: String, val expectedAttempts: Int, val reasonCode: String)

class OutboxRecovery(private val db: DbContext, private val scope: OutboxScope, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }

    private val gate = DurableTransactionBridge(db, writer)
    private val commands = DurableCommands(db, outboxRecoveryCommandScope)

    /** The actor and scope must come from current trusted authentication, not from the command body. */
    suspend fun replay(command: OutboxRecoveryCommand, actor: String, authorize: suspend () -> Boolean): CommandReceipt {
        val digest = authorizedDigest(command, actor, authorize)
        return commands.executeGuarded(actor, command.commandId, digest, authorize, { gate.fenceManagementWrite() }) { receipt ->
            val args = outboxOperationKey(scope, command.operationId) + ("attempts" to command.expectedAttempts)
            val updated = if (!lockOutboxOperation(scope, command.operationId)) 0L else execute("""
                UPDATE nd_outbox o SET delivery_state='READY',next_attempt_at=clock_timestamp(),replay_limit=o.attempts+1
                FROM nd_submission s WHERE o.operation_id=CAST(CAST(:id AS text) AS uuid)
                  AND o.namespace=:namespace AND o.tenant=:tenant AND o.caller_scope=:caller
                  AND s.operation_id=o.operation_id AND NOT s.details_compacted
                  AND s.retention_until>extract(epoch FROM clock_timestamp())
                  AND o.accept_until>extract(epoch FROM clock_timestamp())
                  AND o.delivery_state='QUARANTINED' AND o.attempts=:attempts AND o.replay_limit=0
            """.trimIndent(), args)
            check(execute("""
                INSERT INTO nd_outbox_recovery_audit(receipt_id,namespace,tenant,caller_scope,operation_id,expected_attempts,reason_code)
                VALUES (CAST(CAST(:receipt AS text) AS uuid),:namespace,:tenant,:caller,CAST(CAST(:id AS text) AS uuid),:attempts,:reason)
            """.trimIndent(), args + mapOf("receipt" to receipt, "reason" to command.reasonCode)) == 1L)
            if (updated == 1L) CommandDecision.APPLIED else CommandDecision.CONFLICT
        }
    }

    /** Read the original receipt of this exact command on the bound writer, without admitting a retry. */
    suspend fun lookup(command: OutboxRecoveryCommand, actor: String, authorize: suspend () -> Boolean): CommandReceipt? {
        val digest = authorizedDigest(command, actor, authorize)
        val receipt = gate.standalone(write = false) {
            fetchAll("""
                SELECT receipt_id::text AS receipt,outcome FROM nd_outbox_recovery_history
                WHERE actor=:actor AND command_id=:key AND digest=:digest
                  AND namespace=:ns AND tenant=:tenant AND caller_scope=:caller
            """.trimIndent(), mapOf("actor" to actor, "key" to command.commandId, "digest" to digest,
                "ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller))
                .singleOrNull()?.let { CommandReceipt(it.string("receipt"), CommandDecision.valueOf(it.string("outcome"))) }
        }
        // Reauthorize after storage waits and outside the transaction, even on a miss.
        if (!authorize()) throw CommandDenied()
        return receipt
    }

    private suspend fun authorizedDigest(command: OutboxRecoveryCommand, actor: String, authorize: suspend () -> Boolean): String {
        check(!db.inTransaction()) { "Outbox recovery owns its transaction boundary" }
        require(actor.length in 1..128 && command.commandId.length in 1..128)
        require(command.operationId.matches(outboxUuid) && command.expectedAttempts in 1..32)
        require(command.reasonCode.matches(Regex("[A-Z][A-Z0-9_]{0,63}")))
        if (!authorize()) throw CommandDenied()
        val input = JsonArray(listOf(scope.namespace, scope.tenant, scope.caller, command.operationId,
            command.expectedAttempts.toString(), command.reasonCode).map(::JsonPrimitive)).toString()
        return db.fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
            mapOf("input" to input)).single().string("digest")
    }
}

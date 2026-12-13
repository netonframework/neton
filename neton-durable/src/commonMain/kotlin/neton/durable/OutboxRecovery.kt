package neton.durable

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

internal const val outboxRecoveryCommandScope = "outbox-recovery-v1"
internal const val MAX_OUTBOX_RECOVERY_RECEIPTS = 4096L

/** One authorized retry of the original delivery, never a fresh message or a claim of non-execution. */
data class OutboxRecoveryCommand(val operationId: String, val commandId: String, val expectedAttempts: Int, val reasonCode: String)

/** The original audited decision, including conflicts for operations that never existed. */
data class OutboxRecoveryAudit(val receipt: CommandReceipt, val operationId: String, val expectedAttempts: Int,
    val reasonCode: String, val decidedAtUtc: String)

class OutboxRecovery(private val db: DbContext, private val scope: OutboxScope, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }

    private val gate = DurableTransactionBridge(db, writer)
    private val commands = DurableCommands(db, outboxRecoveryCommandScope)

    /** The actor and scope must come from current trusted authentication, not from the command body. */
    suspend fun replay(command: OutboxRecoveryCommand, actor: String, authorize: suspend () -> Boolean): CommandReceipt {
        validateLookup(command, actor)
        if (!authorize()) throw CommandDenied()
        val digest = db.commandDigest(command)
        return commands.executeGuarded(actor, command.commandId, digest, authorize, { gate.fenceManagementWrite() },
            verifyEvidence = { original ->
                if (readAudit(command, actor)?.receipt != original) throw CommandEvidenceUnavailable()
            }) { receipt ->
            // The writer lock serializes this check. Include the new command's uncommitted reservation.
            val used = fetchAll("""
                SELECT count(*) AS used FROM nd_management_command WHERE scope='$outboxRecoveryCommandScope'
            """.trimIndent()).single().long("used")
            if (used > MAX_OUTBOX_RECOVERY_RECEIPTS) throw OutboxAdmissionRejected()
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
            if (execute("""
                INSERT INTO nd_outbox_recovery_audit(receipt_id,namespace,tenant,caller_scope,operation_id,expected_attempts,reason_code)
                VALUES (CAST(CAST(:receipt AS text) AS uuid),:namespace,:tenant,:caller,CAST(CAST(:id AS text) AS uuid),:attempts,:reason)
            """.trimIndent(), args + mapOf("receipt" to receipt, "reason" to command.reasonCode)) != 1L)
                throw CommandEvidenceUnavailable()
            if (updated == 1L) CommandDecision.APPLIED else CommandDecision.CONFLICT
        }
    }

    /** Read the original receipt of this exact command on the bound writer, without admitting a retry. */
    suspend fun lookup(command: OutboxRecoveryCommand, actor: String, authorize: suspend () -> Boolean): CommandReceipt? {
        validateLookup(command, actor)
        if (!authorize()) throw CommandDenied()
        val audit = auditAtWriter(command, actor)
        // Reauthorize after storage waits and outside the transaction, even on a miss.
        if (!authorize()) throw CommandDenied()
        return audit?.receipt
    }

    internal suspend fun auditAtWriter(command: OutboxRecoveryCommand, actor: String): OutboxRecoveryAudit? =
        gate.readAudit { readAudit(command, actor) }

    private suspend fun DbContext.readAudit(command: OutboxRecoveryCommand, actor: String): OutboxRecoveryAudit? =
        fetchAll("""
            SELECT c.digest,h.receipt_id::text AS receipt,h.outcome,h.operation_id::text AS operation,
                h.namespace,h.tenant,h.caller_scope,h.expected_attempts,h.reason_code,
                to_char(h.decided_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS decided_at_utc
            FROM nd_management_command c LEFT JOIN nd_outbox_recovery_history h USING (receipt_id)
            WHERE c.scope='$outboxRecoveryCommandScope' AND c.actor=:actor AND c.command_id=:key
        """.trimIndent(), mapOf("actor" to actor, "key" to command.commandId)).singleOrNull()?.let {
            // Check the stored tuple before filtering: a broken join is not an absent command.
            val receipt = it.stringOrNull("receipt") ?: throw CommandEvidenceUnavailable()
            val storedScope = try {
                OutboxScope(it.string("namespace"), it.string("tenant"), it.string("caller_scope"))
            } catch (_: IllegalArgumentException) {
                throw CommandEvidenceUnavailable()
            }
            val stored = OutboxRecoveryCommand(it.string("operation"), command.commandId,
                it.int("expected_attempts"), it.string("reason_code"))
            if (commandDigest(stored, storedScope) != it.string("digest")) throw CommandEvidenceUnavailable()
            if (storedScope != scope || stored != command) return@let null
            OutboxRecoveryAudit(CommandReceipt(receipt, CommandDecision.valueOf(it.string("outcome"))),
                stored.operationId, stored.expectedAttempts, stored.reasonCode, it.string("decided_at_utc"))
        }

    internal suspend fun validateLookup(command: OutboxRecoveryCommand, actor: String) {
        check(!db.inTransaction()) { "Outbox recovery owns its transaction boundary" }
        require(actor.length in 1..128 && command.commandId.length in 1..128)
        require(command.operationId.matches(outboxUuid) && command.expectedAttempts in 1..32)
        require(command.reasonCode.matches(Regex("[A-Z][A-Z0-9_]{0,63}")))
    }

    private suspend fun DbContext.commandDigest(command: OutboxRecoveryCommand, binding: OutboxScope = scope): String {
        val input = JsonArray(listOf(binding.namespace, binding.tenant, binding.caller, command.operationId,
            command.expectedAttempts.toString(), command.reasonCode).map(::JsonPrimitive)).toString()
        return fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
            mapOf("input" to input)).single().string("digest")
    }
}

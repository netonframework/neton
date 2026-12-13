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
    suspend fun replay(command: OutboxRecoveryCommand, actor: String, authorize: suspend () -> Boolean): CommandReceipt =
        replayAt(command, actor, authorize) {}

    internal suspend fun replayAt(command: OutboxRecoveryCommand, actor: String, authorize: suspend () -> Boolean,
        verifyActivation: suspend () -> Unit): CommandReceipt {
        validateLookup(command, actor)
        if (!authorize()) throw CommandDenied()
        val digest = db.commandDigest(command)
        var planned: ReplayPlan? = null
        lateinit var writerTuple: String
        return commands.executeGuarded(actor, command.commandId, digest, authorize, {
                writerTuple = gate.fenceManagementWrite()
                verifyActivation()
            },
            verifyEvidence = { original ->
                verifyLockedOutboxWriter(writerTuple)
                verifyActivation()
                if (readAudit(command, actor)?.receipt != original) throw CommandEvidenceUnavailable()
                // A later replay reads the immutable audit, not the delivery which may have advanced.
                planned?.let { verifyReplay(command, it) }
            }) { receipt ->
            // The writer lock serializes this check. Include the new command's uncommitted reservation.
            val used = fetchAll("""
                SELECT count(*) AS used FROM nd_management_command WHERE scope='$outboxRecoveryCommandScope'
            """.trimIndent()).single().long("used")
            if (used > MAX_OUTBOX_RECOVERY_RECEIPTS) throw OutboxAdmissionRejected()
            val args = outboxOperationKey(scope, command.operationId) + ("attempts" to command.expectedAttempts)
            val plan = if (lockOutboxOperation(scope, command.operationId)) planReplay(command) else null
            planned = plan
            if (plan?.eligible == true && execute("""
                UPDATE nd_outbox o SET delivery_state='READY',
                    next_attempt_at=CAST(CAST(:due AS text) AS timestamptz),replay_limit=o.attempts+1
                WHERE $operation AND o.delivery_state='QUARANTINED' AND o.attempts=:attempts AND o.replay_limit=0
                  AND o.accept_until>extract(epoch FROM clock_timestamp())
            """.trimIndent(), args + ("due" to plan.due)) != 1L) throw CommandEvidenceUnavailable()
            if (execute("""
                INSERT INTO nd_outbox_recovery_audit(receipt_id,namespace,tenant,caller_scope,operation_id,expected_attempts,reason_code)
                VALUES (CAST(CAST(:receipt AS text) AS uuid),:namespace,:tenant,:caller,CAST(CAST(:id AS text) AS uuid),:attempts,:reason)
            """.trimIndent(), args + mapOf("receipt" to receipt, "reason" to command.reasonCode)) != 1L)
                throw CommandEvidenceUnavailable()
            if (plan?.eligible == true) CommandDecision.APPLIED else CommandDecision.CONFLICT
        }
    }

    private data class ReplayPlan(val eligible: Boolean, val due: String, val expected: String,
        val invocation: String?, val peers: List<String>)

    // The management writer gate serializes the group. A retry grant belongs to one
    // delivery only, even when a peer's state change would preserve the roster digest.
    private suspend fun DbContext.peerImages(operation: String, invocation: String?): List<String> {
        if (invocation == null) return emptyList()
        val rows = fetchAll("""
            SELECT encode(sha256(convert_to(jsonb_build_array(s,o)::text,'UTF8')),'hex') AS image
            FROM nd_outbox o JOIN nd_submission s USING(operation_id)
            WHERE o.fanout_invocation_id=CAST(:invocation AS uuid) AND o.operation_id<>CAST(:operation AS uuid)
            ORDER BY o.operation_id LIMIT $MAX_OUTBOX_FANOUT_TARGETS
        """.trimIndent(), mapOf("operation" to operation, "invocation" to invocation))
        if (rows.size !in 1 until MAX_OUTBOX_FANOUT_TARGETS) throw CommandEvidenceUnavailable()
        return rows.map { it.string("image") }
    }

    private val operation = """
        o.operation_id=CAST(CAST(:id AS text) AS uuid) AND o.namespace=:namespace
        AND o.tenant=:tenant AND o.caller_scope=:caller
    """.trimIndent()

    // Compute the intended post-image from the locked delivery, before any command or audit triggers.
    private suspend fun DbContext.planReplay(command: OutboxRecoveryCommand): ReplayPlan {
        val row = fetchAll("""
            WITH instant AS MATERIALIZED (SELECT clock_timestamp() AS due), candidate AS (
                SELECT o,s,due,NOT s.details_compacted AND s.retention_until>extract(epoch FROM due)
                    AND o.accept_until>extract(epoch FROM due) AND o.delivery_state='QUARANTINED'
                    AND o.attempts=:attempts AND o.replay_limit=0 AS eligible
                FROM nd_outbox o JOIN nd_submission s USING(operation_id) CROSS JOIN instant WHERE $operation
            )
            SELECT eligible,due::text AS due,to_jsonb(o)->>'fanout_invocation_id' AS invocation,
                encode(sha256(convert_to(jsonb_build_array(s,CASE WHEN eligible THEN
                    to_jsonb(o)||jsonb_build_object('delivery_state','READY','next_attempt_at',due,
                        'replay_limit',(o).attempts+1) ELSE to_jsonb(o) END)::text,'UTF8')),'hex') AS expected
            FROM candidate
        """.trimIndent(), outboxOperationKey(scope, command.operationId) + ("attempts" to command.expectedAttempts))
            .singleOrNull() ?: throw CommandEvidenceUnavailable()
        val invocation = row.stringOrNull("invocation")
        return ReplayPlan(row.boolean("eligible"), row.string("due"), row.string("expected"), invocation,
            peerImages(command.operationId, invocation))
    }

    private suspend fun DbContext.verifyReplay(command: OutboxRecoveryCommand, plan: ReplayPlan) {
        if (peerImages(command.operationId, plan.invocation) != plan.peers) throw CommandEvidenceUnavailable()
        val single = if (plan.eligible && plan.invocation == null) singleEventMatches("o", "s") else "TRUE"
        if (!intactMembership(command.operationId, plan.invocation) || fetchAll("""
            SELECT 1 FROM nd_outbox o JOIN nd_submission s USING(operation_id)
            WHERE $operation AND encode(sha256(convert_to(jsonb_build_array(s,o)::text,'UTF8')),'hex')=:expected
              AND $single AND (NOT :eligible OR LEAST(o.accept_until,s.retention_until)>extract(epoch FROM clock_timestamp()))
        """.trimIndent(), outboxOperationKey(scope, command.operationId) +
            mapOf("expected" to plan.expected, "eligible" to plan.eligible)).size != 1) throw CommandEvidenceUnavailable()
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

    internal suspend fun auditAtWriter(command: OutboxRecoveryCommand, actor: String,
        activation: MigrationActivationReceipt? = null): OutboxRecoveryAudit? =
        gate.readAudit(activation) { readAudit(command, actor) }

    /** Recover the original arguments and decision without replaying. Authorize the whole actor/scope audit. */
    suspend fun lookupAudit(commandId: String, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<OutboxRecoveryAudit> =
        lookupAuditAt(commandId, actor, authorize, null)

    internal suspend fun lookupAuditAt(commandId: String, actor: String, authorize: suspend () -> Boolean,
        proveAuthority: (suspend () -> MigrationActivationReceipt?)?): AuthorityLookup<OutboxRecoveryAudit> {
        check(!db.inTransaction()) { "Outbox recovery owns its transaction boundary" }
        require(listOf(actor, commandId).all { it.length in 1..128 && '\u0000' !in it })
        return authorizedAuthorityRead(authorize) {
            val activation = proveAuthority?.invoke()
            if (proveAuthority != null && activation == null) return@authorizedAuthorityRead AuthorityLookup.Unknown
            gate.readAudit(activation) { readAudit(commandId, actor) }?.let { AuthorityLookup.Found(it) }
                ?: AuthorityLookup.NotFound
        }
    }

    private suspend fun DbContext.readAudit(command: OutboxRecoveryCommand, actor: String): OutboxRecoveryAudit? =
        readAudit(command.commandId, actor, command)

    private suspend fun DbContext.readAudit(commandId: String, actor: String,
        expected: OutboxRecoveryCommand? = null): OutboxRecoveryAudit? =
        fetchAll("""
            SELECT c.digest,h.receipt_id::text AS receipt,h.outcome,h.operation_id::text AS operation,
                h.namespace,h.tenant,h.caller_scope,h.expected_attempts,h.reason_code,
                CASE WHEN ${auditTimeSql("h")} THEN
                    to_char(h.decided_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') END AS decided_at_utc
            FROM nd_management_command c LEFT JOIN nd_outbox_recovery_history h USING (receipt_id)
            WHERE c.scope='$outboxRecoveryCommandScope' AND c.actor=:actor AND c.command_id=:key
        """.trimIndent(), mapOf("actor" to actor, "key" to commandId)).singleOrNull()?.let {
            // Check the stored tuple before filtering: a broken join is not an absent command.
            val receipt = it.stringOrNull("receipt") ?: throw CommandEvidenceUnavailable()
            val decided = it.stringOrNull("decided_at_utc") ?: throw CommandEvidenceUnavailable()
            val storedScope = try {
                OutboxScope(it.string("namespace"), it.string("tenant"), it.string("caller_scope"))
            } catch (_: IllegalArgumentException) {
                throw CommandEvidenceUnavailable()
            }
            val stored = OutboxRecoveryCommand(it.string("operation"), commandId,
                it.int("expected_attempts"), it.string("reason_code"))
            if (commandDigest(stored, storedScope) != it.string("digest")) throw CommandEvidenceUnavailable()
            if (storedScope != scope || (expected != null && stored != expected)) return@let null
            OutboxRecoveryAudit(CommandReceipt(receipt, CommandDecision.valueOf(it.string("outcome"))),
                stored.operationId, stored.expectedAttempts, stored.reasonCode, decided)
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

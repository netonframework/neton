package neton.saga

import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.durable.CommandDecision
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandReceipt

// Read the binding with the decision. An inner join would hide a missing proof.
internal const val RECOVERY_COLUMNS = """
    e.evidence_id,e.expected_revision,e.invocation_id,replace(b.saga_id::text,'-','') AS recovery_saga,
    b.flow_version,i.step_id,i.direction,i.result_json,i.succeeded,i.result_schema
"""
internal const val RECOVERY_JOINS = """
    LEFT JOIN ns_serial_saga_recovery_evidence e ON e.receipt_id=c.receipt_id
    LEFT JOIN ns_saga_start b ON b.saga_id=e.saga_id
        AND b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller
    LEFT JOIN ns_serial_saga_intent i ON i.saga_id=b.saga_id AND i.invocation_id=e.invocation_id
"""

internal fun SerialSagaRecoveryCommand.digestInput(): String = Json.encodeToString(this)

internal fun Row.recoveryRequest(): String {
    val id = stringOrNull("recovery_saga") ?: throw CommandEvidenceUnavailable()
    val body = stringOrNull("result_json") ?: throw CommandEvidenceUnavailable()
    val result = try {
        Json.decodeFromString<SagaStepResult>(body)
    } catch (_: IllegalArgumentException) {
        throw CommandEvidenceUnavailable()
    }
    if (string("outcome") != "APPLIED" || result.succeeded != boolean("succeeded") ||
        result.schemaVersion != int("result_schema")) throw CommandEvidenceUnavailable()
    val ref = SagaInvocationRef(id, int("flow_version"), string("step_id"),
        SagaStepDirection.valueOf(string("direction")), string("invocation_id"))
    return SerialSagaRecoveryCommand(string("command_id"), int("expected_revision"),
        ref, result, string("evidence_id")).digestInput()
}

internal suspend fun DbContext.verifyRecoveryReceipt(scope: SagaStartScope, receipt: CommandReceipt, digest: String) {
    val row = fetchAll("""
        SELECT c.command_id,c.outcome,$RECOVERY_COLUMNS
        FROM nd_management_command c $RECOVERY_JOINS
        WHERE c.receipt_id=CAST(:receipt AS uuid)
    """.trimIndent(), scope.serialArgs + ("receipt" to receipt.receiptId)).singleOrNull()
        ?: throw CommandEvidenceUnavailable()
    val applied = receipt.decision == CommandDecision.APPLIED
    if (applied != (row.stringOrNull("evidence_id") != null) ||
        (applied && serialSagaDigest(row.recoveryRequest()) != digest)) throw CommandEvidenceUnavailable()
}

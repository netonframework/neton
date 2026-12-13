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

// The checkpoint is locked by the caller. Only the new receipt (verified separately)
// or the first conflict bit may differ across evidence and deferred audit writes.
internal suspend fun DbContext.serialDecisionProof(id: String, mark: String? = null, receipt: String? = null,
    archiveDomain: String? = null): String {
    val schema = fetchAll("""
        SELECT to_regclass('ns_serial_saga_retention') IS NOT NULL AS retention,
               to_regclass('ns_serial_saga_command_scope') IS NOT NULL AS registry
    """.trimIndent()).single()
    val retention = if (schema.boolean("retention"))
        "(SELECT to_jsonb(r) FROM ns_serial_saga_retention r WHERE r.saga_id=s.saga_id)" else "NULL::jsonb"
    val registration = if (schema.boolean("registry"))
        "(SELECT to_jsonb(m) FROM ns_serial_saga_command_scope m WHERE m.command_scope=c.scope)" else "NULL::jsonb"
    val includeArchive = schema.boolean("registry") && archiveDomain != null
    val archive = if (includeArchive)
        "(SELECT to_jsonb(m) FROM ns_serial_saga_command_scope m WHERE m.command_scope=:archive)" else "NULL::jsonb"
    val args = mapOf("id" to id, "mark" to mark, "receipt" to receipt)
    return fetchAll("""
        SELECT encode(sha256(convert_to(jsonb_build_array(b,s,$retention,$archive,
            (SELECT jsonb_agg(CASE WHEN i.invocation_id=CAST(:mark AS text)
                THEN to_jsonb(i)||jsonb_build_object('conflicting_result_seen',true) ELSE to_jsonb(i) END
                ORDER BY i.invocation_id) FROM ns_serial_saga_intent i WHERE i.saga_id=s.saga_id),
            (SELECT jsonb_agg(jsonb_build_array(e,c,a,$registration) ORDER BY e.receipt_id)
             FROM ns_serial_saga_recovery_evidence e
             LEFT JOIN nd_management_command c USING(receipt_id)
             LEFT JOIN nd_management_audit a USING(receipt_id)
             WHERE e.saga_id=s.saga_id AND e.receipt_id IS DISTINCT FROM CAST(CAST(:receipt AS text) AS uuid))
        )::text,'UTF8')),'hex') AS proof
        FROM ns_serial_saga s JOIN ns_saga_start b USING(saga_id)
        WHERE s.saga_id=CAST(CAST(:id AS text) AS uuid)
    """.trimIndent(), if (includeArchive) args + ("archive" to archiveDomain) else args)
        .singleOrNull()?.string("proof") ?: throw SerialSagaWriterFenced()
}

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

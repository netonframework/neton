package neton.saga

import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.durable.CommandDecision
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandReceipt

// Read the binding with the decision. An inner join would hide a missing proof.
internal fun recoveryColumns(countArchive: Boolean, effects: String = ""): String {
    // Archive consumes a separate revision; it cannot prove that recovery advanced the CAS.
    val archiveDelta = if (countArchive) """
        CASE WHEN EXISTS (SELECT 1 FROM ns_serial_saga_retention r
            WHERE r.saga_id=e.saga_id AND r.archived_at IS NOT NULL) THEN 1 ELSE 0 END
    """.trimIndent() else "0"
    return """
    e.evidence_id,e.expected_revision,e.invocation_id,replace(b.saga_id::text,'-','') AS recovery_saga,
    b.flow_version,i.step_id,i.direction,i.result_json,i.succeeded,i.result_schema,i.attempt,
    EXISTS (SELECT 1 FROM ns_serial_saga checkpoint WHERE checkpoint.saga_id=e.saga_id
            AND checkpoint.revision - ($archiveDelta) > e.expected_revision $effects) AS recovery_advanced
"""
}
internal const val RECOVERY_JOINS = """
    LEFT JOIN ns_serial_saga_recovery_evidence e ON e.receipt_id=c.receipt_id
    LEFT JOIN ns_saga_start b ON b.saga_id=e.saga_id
        AND b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller
    LEFT JOIN ns_serial_saga_intent i ON i.saga_id=b.saga_id AND i.invocation_id=e.invocation_id
"""

internal fun SerialSagaRecoveryCommand.digestInput(): String = Json.encodeToString(this)

// Missing V012 is not proof that no recovery exists. Untyped historical domains
// and imported workflows need the original evidence store even on receipt reads.
internal suspend fun DbContext.localWithoutRecovery(scope: SagaStartScope): Boolean =
    serialSagaCutover(scope) == null && fetchAll("""
        SELECT 1 FROM ns_serial_saga_command_scope m WHERE $SERIAL_SCOPE
          AND COALESCE(to_jsonb(m)->>'command_kind','') NOT IN ('CANCEL','ARCHIVE') LIMIT 1
    """.trimIndent(), scope.serialArgs).isEmpty()

// The checkpoint is locked by the caller. Only the new receipt (verified separately)
// or the first conflict bit may differ across evidence and deferred audit writes.
internal suspend fun DbContext.serialDecisionProof(id: String, mark: String? = null, receipt: String? = null,
    archiveDomain: String? = null, cancellation: Boolean = false): String {
    val schema = fetchAll("""
        SELECT to_regclass('ns_serial_saga_retention') IS NOT NULL AS retention,
               to_regclass('ns_serial_saga_command_scope') IS NOT NULL AS registry,
               to_regclass('ns_serial_saga_recovery_evidence') IS NOT NULL AS recovery
    """.trimIndent()).single()
    val retention = if (schema.boolean("retention"))
        "(SELECT to_jsonb(r) FROM ns_serial_saga_retention r WHERE r.saga_id=s.saga_id)" else "NULL::jsonb"
    val registration = if (schema.boolean("registry"))
        "(SELECT to_jsonb(m) FROM ns_serial_saga_command_scope m WHERE m.command_scope=c.scope)" else "NULL::jsonb"
    val includeArchive = schema.boolean("registry") && archiveDomain != null
    val archive = if (includeArchive)
        "(SELECT to_jsonb(m) FROM ns_serial_saga_command_scope m WHERE m.command_scope=:archive)" else "NULL::jsonb"
    // The gate stabilizes this pool across the decision and its deferred audit.
    // Include only grants for this Saga, never the mutable backlog of other workflows.
    val capacity = if (serialCapacityGate() == null) "NULL::jsonb" else """
        (SELECT jsonb_build_array(binding,profile,(
            SELECT jsonb_agg(jsonb_build_array(i.invocation_id,p,w) ORDER BY i.invocation_id)
            FROM ns_serial_saga_intent i
            LEFT JOIN ns_serial_saga_pending_capacity p ON p.scope=binding.pool AND p.invocation_id=i.invocation_id
            LEFT JOIN ns_serial_saga_worker_capacity w ON w.scope=binding.pool AND w.invocation_id=i.invocation_id
            WHERE i.saga_id=s.saga_id
        ))
        FROM ns_serial_saga_scope_capacity binding
        JOIN ns_serial_saga_capacity_profile profile ON profile.scope=binding.pool
        WHERE binding.namespace=b.namespace AND binding.tenant=b.tenant AND binding.caller_scope=b.caller_scope)
    """.trimIndent()
    val evidence = if (schema.boolean("recovery")) """
        (SELECT jsonb_agg(jsonb_build_array(e,c,a,$registration) ORDER BY e.receipt_id)
         FROM ns_serial_saga_recovery_evidence e
         LEFT JOIN nd_management_command c USING(receipt_id)
         LEFT JOIN nd_management_audit a USING(receipt_id)
         WHERE e.saga_id=s.saga_id AND e.receipt_id IS DISTINCT FROM CAST(CAST(:receipt AS text) AS uuid))
    """.trimIndent() else if (cancellation) {
        // V012 is optional for cancellation. The writer separately fences migrated history.
        "'no-local-recovery'::text"
    } else {
        if (!schema.boolean("registry") || receipt != null || archiveDomain == null) throw SerialSagaWriterFenced()
        val owner = fetchAll("""
            SELECT namespace,tenant,caller_scope FROM ns_saga_start WHERE saga_id=CAST(:id AS uuid)
        """.trimIndent(), mapOf("id" to id)).singleOrNull() ?: throw SerialSagaWriterFenced()
        if (!localWithoutRecovery(SagaStartScope(owner.string("namespace"), owner.string("tenant"),
                owner.string("caller_scope")))) throw SerialSagaWriterFenced()
        "'no-local-recovery'::text"
    }
    val args = mapOf("id" to id, "mark" to mark) +
        if (schema.boolean("recovery")) mapOf("receipt" to receipt) else emptyMap()
    return fetchAll("""
        SELECT encode(sha256(convert_to(jsonb_build_array(b,s,$retention,$archive,$capacity,
            (SELECT jsonb_agg(CASE WHEN i.invocation_id=CAST(:mark AS text)
                THEN to_jsonb(i)||jsonb_build_object('conflicting_result_seen',true) ELSE to_jsonb(i) END
                ORDER BY i.invocation_id) FROM ns_serial_saga_intent i WHERE i.saga_id=s.saga_id),
            $evidence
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
    // applyResult requires a dispatched invocation and advances the checkpoint. Later
    // transitions (including archive) may advance it further, never back to the CAS input.
    if (string("outcome") != "APPLIED" || int("attempt") <= 0 || !boolean("recovery_advanced") ||
        result.succeeded != boolean("succeeded") ||
        result.schemaVersion != int("result_schema")) throw CommandEvidenceUnavailable()
    val ref = SagaInvocationRef(id, int("flow_version"), string("step_id"),
        SagaStepDirection.valueOf(string("direction")), string("invocation_id"))
    return SerialSagaRecoveryCommand(string("command_id"), int("expected_revision"),
        ref, result, string("evidence_id")).digestInput()
}

internal suspend fun DbContext.verifyRecoveryReceipt(scope: SagaStartScope, receipt: CommandReceipt, digest: String,
    effects: String) {
    val row = fetchAll("""
        SELECT c.command_id,c.outcome,${recoveryColumns(serialRetentionInstalled(), effects)}
        FROM nd_management_command c $RECOVERY_JOINS
        WHERE c.receipt_id=CAST(:receipt AS uuid)
    """.trimIndent(), scope.serialArgs + ("receipt" to receipt.receiptId)).singleOrNull()
        ?: throw CommandEvidenceUnavailable()
    val applied = receipt.decision == CommandDecision.APPLIED
    if (applied != (row.stringOrNull("evidence_id") != null) ||
        (applied && serialSagaDigest(row.recoveryRequest()) != digest)) throw CommandEvidenceUnavailable()
}

package neton.saga

import neton.database.api.DbContext

internal suspend fun DbContext.hasSerialCancelBinding(): Boolean = fetchAll("""
    SELECT 1 FROM pg_catalog.pg_attribute WHERE attrelid='ns_serial_saga'::regclass
        AND attname='cancel_binding' AND NOT attisdropped
""".trimIndent()).isNotEmpty()

// Bind the existing cancel:v1 digest to its exact checkpoint, actor and command domain.
// Do not persist the cancellation reason or use the mutable current revision as an identity.
internal const val SERIAL_CANCEL_BINDING = """
    jsonb_build_object('receiptId',c.receipt_id,'proof',encode(sha256(convert_to(
        jsonb_build_array('serial-cancel-v1',s.saga_id,c.scope,c.actor,c.command_id,c.digest,c.receipt_id)::text,
        'UTF8')),'hex'))
"""

internal suspend fun DbContext.bindSerialCancellation(id: String, domain: String, actor: String, command: String) {
    if (!hasSerialCancelBinding()) return
    if (execute("""
        UPDATE ns_serial_saga s SET cancel_binding=$SERIAL_CANCEL_BINDING
        FROM nd_management_command c
        WHERE s.saga_id=CAST(:id AS uuid) AND s.stop_reason='CANCELLED' AND s.cancel_binding IS NULL
          AND c.scope=:domain AND c.actor=:actor AND c.command_id=:command AND c.outcome IS NULL
    """.trimIndent(), mapOf("id" to id, "domain" to domain, "actor" to actor, "command" to command)) != 1L)
        throw SerialSagaWriterFenced()
}

internal suspend fun DbContext.serialCancellationIntact(scope: SagaStartScope, receipt: String, effects: String,
    id: String? = null): Boolean {
    // Legacy scopes can prove a historical command, but cannot infer its business
    // rows from an opaque digest. Exact replay supplies the original Saga id.
    if (!hasSerialCancelBinding()) return id != null || effects.isEmpty()
    return fetchAll("""
        SELECT 1 FROM nd_management_command c
        JOIN ns_serial_saga s ON s.cancel_binding->>'receiptId'=c.receipt_id::text
        JOIN ns_saga_start b USING(saga_id)
        WHERE c.receipt_id=CAST(:receipt AS uuid) AND c.outcome='APPLIED'
          AND b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller
          AND s.cancel_binding IS NOT NULL AND s.cancel_binding=$SERIAL_CANCEL_BINDING
          AND s.stop_reason='CANCELLED' AND s.revision>0 $effects
          ${if (id != null) "AND s.saga_id=CAST(:id AS uuid)" else ""}
    """.trimIndent(), scope.serialArgs + ("receipt" to receipt) +
        if (id != null) mapOf("id" to id) else emptyMap()).size == 1
}

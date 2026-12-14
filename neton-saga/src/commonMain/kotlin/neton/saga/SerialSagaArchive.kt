package neton.saga

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandReceipt
import neton.durable.DurableCommands

@Serializable
data class SerialSagaArchiveCommand(val sagaId: String, val commandId: String, val expectedRevision: Int)

/** Compact executed terminal workflows without deleting the start key, results, receipts or audits.
 * Bind to an authoritative PostgreSQL primary. Keep the retention policy identical on all writers;
 * [minimumRetentionMillis] is a deployment floor, not a request parameter.
 */
class SerialSagaArchive internal constructor(private val db: DbContext, private val scope: SagaStartScope,
    private val minimumRetentionMillis: Long, private val writerEpoch: Long, private val runtime: SerialSagaCapacityDb?) {
    constructor(db: DbContext, scope: SagaStartScope, minimumRetentionMillis: Long, writerEpoch: Long) :
        this(db, scope, minimumRetentionMillis, writerEpoch, null)
    constructor(db: DbContext, scope: SagaStartScope, minimumRetentionMillis: Long) : this(db, scope, minimumRetentionMillis, 0)

    init { require(db.dialect is PostgresDialect && minimumRetentionMillis in 1..31_536_000_000L && writerEpoch >= 0) }

    private val tables = runtime?.businessTables.orEmpty().also(::validateBusinessTables)
    private val effects = serialBusinessPredicate(tables)
    private val businessFields = tables.mapIndexed { index, table ->
        """, (SELECT $businessDigest FROM public."$table" e WHERE e.saga_id=s.saga_id) AS effect_$index"""
    }.joinToString("")

    /** Authorization can be rechecked inside the transaction, so it must not perform external I/O. */
    suspend fun archive(command: SerialSagaArchiveCommand, actor: String,
        authorize: suspend () -> Boolean): CommandReceipt {
        val (domain, fingerprint) = binding(command, actor, authorize)
        val key = mapOf("id" to command.sagaId)
        var expected: String? = null
        val writer = SerialSagaWriterDb(db, scope, writerEpoch, domain, SerialCommandKind.ARCHIVE,
            runtime = runtime, commandSagaId = command.sagaId, verifyBeforeCommit = {
            if (expected != null && archiveProof(key) != expected) throw SerialSagaWriterFenced()
            if (expected == null && it?.decision == CommandDecision.APPLIED) verifyArchived(scope, command, domain, effects)
        })
        return DurableCommands(writer, domain)
            .execute(actor, command.commandId, fingerprint, authorize) decide@{
            val saga = fetchAll("""
                SELECT s.revision,s.state,$identityProof AS identity_proof,
                    (SELECT jsonb_object_agg(i.invocation_id,encode(sha256(convert_to(i.payload_json,'UTF8')),'hex'))::text
                     FROM ns_serial_saga_intent i WHERE i.saga_id=s.saga_id) AS original_payloads
                    $businessFields
                FROM ns_serial_saga s JOIN ns_saga_start b USING(saga_id)
                WHERE s.saga_id=CAST(:id AS uuid) AND b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller
                FOR UPDATE OF s
            """.trimIndent(), key + mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller))
                .singleOrNull() ?: return@decide CommandDecision.CONFLICT
            if (!authorize()) throw CommandDenied()
            if (saga.int("revision") != command.expectedRevision || saga.string("state") !in setOf("SUCCEEDED", "COMPENSATED"))
                return@decide CommandDecision.CONFLICT

            // Pin the registered effects until the redaction and its audit commit together.
            for ((index, table) in tables.withIndex()) {
                val locked = fetchAll("""SELECT $businessDigest AS digest FROM public."$table" e
                    WHERE e.saga_id=CAST(:id AS uuid) LIMIT 2 FOR SHARE""", key).singleOrNull()
                if (locked == null || locked.string("digest") != saga.stringOrNull("effect_$index"))
                    throw SerialSagaWriterFenced()
            }
            // Pin the exact payload set before computing digests. A concurrent update that
            // finishes during the lock wait must be visible to the eligibility check.
            val intents = fetchAll("""
                SELECT invocation_id FROM ns_serial_saga_intent WHERE saga_id=CAST(:id AS uuid)
                ORDER BY invocation_id FOR UPDATE
            """.trimIndent(), key)
            if (!authorize()) throw CommandDenied()
            if (intents.isEmpty()) return@decide CommandDecision.CONFLICT
            // Use one database instant for eligibility, redaction and the post-audit proof.
            val stamp = fetchAll("SELECT clock_timestamp()::text AS stamp").single().string("stamp")
            val proof = archiveProof(key, stamp)
            // Only an empty candidate is a conflict. A suppressed UPDATE may have trigger writes.
            val archived = fetchAll("""
                WITH eligible AS MATERIALIZED (
                    SELECT r.saga_id FROM ns_serial_saga_retention r
                    WHERE r.saga_id=CAST(:id AS uuid) AND r.archived_at IS NULL AND isfinite(r.terminal_at)
                      AND r.terminal_at+CAST(:millis AS bigint)*interval '1 millisecond'<=CAST(:stamp AS timestamptz)
                      AND NOT EXISTS (SELECT 1 FROM ns_serial_saga_intent i WHERE i.saga_id=r.saga_id AND (
                          i.deadline_ms>floor(extract(epoch FROM CAST(:stamp AS timestamptz))*1000)::bigint OR
                          i.lease_until_ms IS NOT NULL OR (i.result_json IS NULL AND NOT i.abandoned)))
                    FOR UPDATE
                ), changed AS (
                    UPDATE ns_serial_saga_retention r SET archived_at=CAST(:stamp AS timestamptz),
                        input_sha256=encode(sha256(convert_to(s.input_json,'UTF8')),'hex'),
                        intent_payload_digests=(SELECT coalesce(jsonb_object_agg(i.invocation_id,
                            encode(sha256(convert_to(i.payload_json,'UTF8')),'hex')),'{}'::jsonb)
                            FROM ns_serial_saga_intent i WHERE i.saga_id=r.saga_id)
                    FROM eligible e JOIN ns_serial_saga s USING(saga_id)
                    WHERE r.saga_id=e.saga_id RETURNING r.saga_id
                )
                SELECT EXISTS (SELECT FROM changed c WHERE c.saga_id=e.saga_id) AS written FROM eligible e
            """.trimIndent(), key + mapOf("millis" to minimumRetentionMillis, "stamp" to stamp))
                .singleOrNull() ?: return@decide CommandDecision.CONFLICT
            if (!archived.boolean("written")) throw SerialSagaWriterFenced()
            // FOR UPDATE skips rows deleted during the wait. Do not seal a reduced or rebound set.
            val payloads = fetchAll("""
                SELECT intent_payload_digests::text AS payloads FROM ns_serial_saga_retention
                WHERE saga_id=CAST(:id AS uuid)
            """.trimIndent(), key).single().string("payloads")
            if (payloads != saga.stringOrNull("original_payloads")) throw SerialSagaWriterFenced()
            pinArchiveIdentity(key, saga.string("identity_proof"))
            if (!authorize()) throw CommandDenied()
            expected = proof ?: throw SerialSagaWriterFenced()
            check(execute("""
                UPDATE ns_serial_saga SET input_json='null',revision=revision+1
                WHERE saga_id=CAST(:id AS uuid) AND revision=:revision
            """.trimIndent(), key + ("revision" to command.expectedRevision)) == 1L)
            check(execute("UPDATE ns_serial_saga_intent SET payload_json='null' WHERE saga_id=CAST(:id AS uuid)", key)
                == intents.size.toLong()) { "Serial Saga archive intent set changed" }
            CommandDecision.APPLIED
        }
    }

    private suspend fun DbContext.pinArchiveIdentity(key: Map<String, String>, original: String) {
        val start = fetchAll("""
            SELECT b.input_digest=encode(sha256(convert_to('neton-serial-saga-start-v1:' || s.input_json,'UTF8')),'hex') AS valid
            FROM ns_saga_start b JOIN ns_serial_saga s USING(saga_id)
            WHERE b.saga_id=CAST(:id AS uuid) FOR SHARE OF b
        """.trimIndent(), key).singleOrNull()
        if (start?.boolean("valid") != true) throw SerialSagaWriterFenced()
        verifyManagementHistory(scope, key, original, pin = true)
    }

    // Compare the locked originals with the committed shape after audit triggers have run.
    // Only the revision, redacted text and retention evidence may change.
    private suspend fun DbContext.archiveProof(key: Map<String, String>, stamp: String? = null): String? {
        val redacted = stamp == null
        val archivedAt = if (redacted) "r.archived_at" else "CAST(:stamp AS timestamptz)"
        val input = if (redacted) "r.input_sha256" else "encode(sha256(convert_to(s.input_json,'UTF8')),'hex')"
        val payloads = if (redacted) "r.intent_payload_digests" else
            "jsonb_object_agg(i.invocation_id,encode(sha256(convert_to(i.payload_json,'UTF8')),'hex'))"
        // Row locks do not protect against deferred audit triggers in our own transaction.
        val business = tables.joinToString("") { table ->
            """, (SELECT $businessDigest FROM public."$table" e WHERE e.saga_id=s.saga_id)"""
        }
        return fetchAll("""
            SELECT encode(sha256(convert_to(jsonb_build_array(
                to_jsonb(s)-'input_json'-'revision',s.revision+${if (redacted) 0 else 1},
                r.terminal_at,$archivedAt,$input,$payloads,$identityProof,
                jsonb_object_agg(i.invocation_id,to_jsonb(i)-'payload_json')
                $business
            )::text,'UTF8')),'hex') AS proof
            FROM ns_serial_saga s JOIN ns_serial_saga_retention r USING(saga_id)
            JOIN ns_saga_start b USING(saga_id)
            JOIN ns_serial_saga_intent i USING(saga_id)
            WHERE s.saga_id=CAST(:id AS uuid)
            GROUP BY s.saga_id,r.saga_id,b.namespace,b.tenant,b.caller_scope,b.flow_name,b.start_key
            ${if (redacted) "HAVING r.archived_at IS NOT NULL AND s.input_json='null' AND bool_and(i.payload_json='null')" else ""}
        """.trimIndent(), if (stamp == null) key else key + ("stamp" to stamp)).singleOrNull()?.string("proof")
    }

    suspend fun findArchive(command: SerialSagaArchiveCommand, actor: String,
        authorize: suspend () -> Boolean): CommandReceipt? {
        val (domain, fingerprint) = binding(command, actor, authorize)
        return DurableCommands(SerialSagaWriterDb(db, scope, writerEpoch, kind = SerialCommandKind.ARCHIVE,
            receiptRead = true, runtime = runtime, verifyBeforeCommit = {
                if (it?.decision == CommandDecision.APPLIED) verifyArchived(scope, command, domain, effects)
            }), domain)
            .lookup(actor, command.commandId, fingerprint, authorize)
    }

    private suspend fun binding(command: SerialSagaArchiveCommand, actor: String, authorize: suspend () -> Boolean): Pair<String, String> {
        db.requireStandaloneSaga()
        require(serialKey(actor) && serialKey(command.commandId) && command.expectedRevision >= 0 &&
            command.sagaId.matches(Regex("[0-9a-f]{32}")))
        if (!authorize()) throw CommandDenied()
        return db.serialSagaArchiveScope(scope) to digest(Json.encodeToString(command))
    }

    private suspend fun digest(value: String): String = db.fetchAll(
        "SELECT encode(sha256(convert_to(:value,'UTF8')),'hex') AS digest", mapOf("value" to value)).single().string("digest")
}

internal suspend fun DbContext.serialSagaArchiveScope(scope: SagaStartScope): String = serialSagaDigest(
    JsonArray(listOf("neton-serial-saga-archive-v1", scope.namespace, scope.tenant, scope.caller).map(::JsonPrimitive)).toString())

// Keep the pre-wait identity: locking only surviving rows would miss a concurrent deletion.
private val identityProof = """
    encode(sha256(convert_to(jsonb_build_array(to_jsonb(b),(
        SELECT jsonb_agg(jsonb_build_array(e,c,a,m) ORDER BY e.receipt_id)
        FROM ns_serial_saga_recovery_evidence e
        JOIN nd_management_command c USING(receipt_id)
        LEFT JOIN nd_management_audit a USING(receipt_id)
        LEFT JOIN ns_serial_saga_command_scope m ON m.command_scope=c.scope
        WHERE e.saga_id=b.saga_id
    ),CASE WHEN s.stop_reason='CANCELLED' THEN (
        SELECT jsonb_build_array(c,a,m)
        FROM nd_management_command c
        LEFT JOIN nd_management_audit a USING(receipt_id)
        LEFT JOIN ns_serial_saga_command_scope m ON m.command_scope=c.scope
        WHERE c.receipt_id::text=to_jsonb(s)->'cancel_binding'->>'receiptId'
    ) END)::text,'UTF8')),'hex')
"""

@OptIn(neton.core.annotations.InternalNetonApi::class)
private suspend fun DbContext.verifyManagementHistory(scope: SagaStartScope, key: Map<String, String>, original: String, pin: Boolean) {
    // Pre-V024 checkpoints have no receipt link. Once installed, a missing link is not legacy evidence.
    if (hasSerialCancelBinding()) {
        val cancellation = fetchAll("""
            SELECT s.cancel_binding->>'receiptId' AS receipt FROM ns_serial_saga s
            WHERE s.saga_id=CAST(:id AS uuid) AND (s.stop_reason='CANCELLED' OR s.cancel_binding IS NOT NULL)
        """.trimIndent(), key).singleOrNull()
        if (cancellation != null) {
            val receipt = cancellation.stringOrNull("receipt") ?: throw SerialSagaWriterFenced()
            if (fetchAll("""
                SELECT 1 FROM nd_management_command c JOIN nd_management_audit a USING(receipt_id)
                JOIN ns_serial_saga_command_scope m ON m.command_scope=c.scope
                WHERE c.receipt_id::text=:receipt AND ${neton.durable.managementEvidenceSql()}
                  AND m.namespace=:ns AND m.tenant=:tenant AND m.caller_scope=:caller
                  AND coalesce(to_jsonb(m)->>'command_kind','CANCEL')='CANCEL'
                  AND NOT EXISTS (SELECT FROM ns_serial_saga_recovery_evidence e WHERE e.receipt_id=c.receipt_id)
                ${if (pin) "FOR SHARE OF c,a,m" else ""}
            """.trimIndent(), scope.serialArgs + ("receipt" to receipt)).size != 1 ||
                !serialCancellationIntact(scope, receipt, "", key.getValue("id"))) throw SerialSagaWriterFenced()
        }
    }
    // V012 is the only link back to a Saga. If a known applied recovery lost that
    // link, comparing the surviving rows (possibly zero) cannot authorize cleanup.
    val plan = serialSagaCutover(scope)?.let { Json.decodeFromString<SerialSagaMigrationPlan>(it.string("plan")) }
    val legacy = plan?.let { legacyKinds(it).filterValues { kind -> kind == SerialCommandKind.RECOVERY }.keys.toList() }.orEmpty()
    if (fetchAll("""
        SELECT 1 FROM ns_serial_saga_command_scope m JOIN nd_management_command c ON c.scope=m.command_scope
        WHERE m.namespace=:ns AND m.tenant=:tenant AND m.caller_scope=:caller AND c.outcome='APPLIED'
          AND (to_jsonb(m)->>'command_kind'='RECOVERY' OR
               m.command_scope IN (SELECT jsonb_array_elements_text(CAST(CAST(:legacy AS text) AS jsonb))))
          AND NOT EXISTS (SELECT FROM ns_serial_saga_recovery_evidence e WHERE e.receipt_id=c.receipt_id)
        LIMIT 1
    """.trimIndent(), scope.serialArgs + ("legacy" to Json.encodeToString(legacy))).isNotEmpty())
        throw SerialSagaWriterFenced()
    // During pinning archived_at is set, but the archive revision is still pending.
    val proofs = fetchAll("""
        SELECT c.command_id,c.digest,c.outcome,${recoveryColumns(countArchive = !pin)}
        FROM ns_serial_saga_recovery_evidence e
        JOIN nd_management_command c USING(receipt_id)
        JOIN nd_management_audit a ON a.receipt_id=c.receipt_id AND a.outcome=c.outcome
        JOIN ns_saga_start b ON b.saga_id=e.saga_id
        JOIN ns_serial_saga_command_scope m ON m.command_scope=c.scope
          AND (m.namespace,m.tenant,m.caller_scope)=(b.namespace,b.tenant,b.caller_scope)
          AND coalesce(to_jsonb(m)->>'command_kind','RECOVERY')='RECOVERY'
        JOIN ns_serial_saga_intent i ON i.saga_id=e.saga_id AND i.invocation_id=e.invocation_id
        WHERE e.saga_id=CAST(:id AS uuid)
        ORDER BY e.receipt_id ${if (pin) "FOR SHARE OF e,c,a,m" else ""}
    """.trimIndent(), key)
    val locked = fetchAll("""
        SELECT $identityProof AS identity_proof,
            (SELECT count(*) FROM ns_serial_saga_recovery_evidence e WHERE e.saga_id=b.saga_id) AS total
        FROM ns_saga_start b JOIN ns_serial_saga s USING(saga_id) WHERE b.saga_id=CAST(:id AS uuid)
    """.trimIndent(), key).single()
    if (locked.string("identity_proof") != original || locked.long("total") != proofs.size.toLong())
        throw SerialSagaWriterFenced()
    for (row in proofs) {
        val request = try {
            row.recoveryRequest()
        } catch (_: CommandEvidenceUnavailable) {
            throw SerialSagaWriterFenced()
        }
        if (serialSagaDigest(request) != row.string("digest")) throw SerialSagaWriterFenced()
    }
}

// V014 has no receipt-to-Saga foreign key. Match the original compact Kotlin wire,
// not jsonb::text or the newest archive in this scope. Redaction advances revision exactly once.
internal fun archiveCommandDigestSql(quotedCommand: String) = """
    encode(sha256(convert_to('{"sagaId":"' || replace(s.saga_id::text,'-','') ||
        '","commandId":' || ($quotedCommand) || ',"expectedRevision":' ||
        (s.revision-1)::text || '}', 'UTF8')),'hex')
""".trimIndent()

internal const val businessDigest = "encode(sha256(convert_to(to_jsonb(e)::text,'UTF8')),'hex')"

internal suspend fun DbContext.verifyArchiveAudit(scope: SagaStartScope, domain: String, commandId: String, digest: String,
    effects: String) {
    val row = fetchAll("""
        SELECT replace(b.saga_id::text,'-','') AS id,s.revision
        FROM ns_saga_start b JOIN ns_serial_saga s USING(saga_id)
        JOIN ns_serial_saga_retention r USING(saga_id)
        WHERE b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller
          AND r.archived_at IS NOT NULL AND s.revision>0
          AND ${archiveCommandDigestSql("CAST(:quoted AS text)")}=:digest
        LIMIT 2
    """.trimIndent(), scope.serialArgs + mapOf("quoted" to Json.encodeToString(commandId), "digest" to digest))
        .singleOrNull() ?: throw SerialSagaWriterFenced()
    val command = SerialSagaArchiveCommand(row.string("id"), commandId, row.int("revision") - 1)
    if (serialSagaDigest(Json.encodeToString(command)) != digest) throw SerialSagaWriterFenced()
    verifyArchived(scope, command, domain, effects)
}

// Replay never redacts again. Require the archived checkpoint and its surviving recovery trail.
private suspend fun DbContext.verifyArchived(scope: SagaStartScope, command: SerialSagaArchiveCommand, domain: String,
    effects: String) {
    val key = mapOf("id" to command.sagaId)
    val row = fetchAll("""
        SELECT $identityProof AS identity_proof
        FROM ns_saga_start b JOIN ns_serial_saga s USING(saga_id)
        JOIN ns_serial_saga_retention r USING(saga_id)
        JOIN ns_serial_saga_command_scope m ON m.command_scope=:domain
          AND (m.namespace,m.tenant,m.caller_scope)=(b.namespace,b.tenant,b.caller_scope)
        WHERE b.saga_id=CAST(:id AS uuid) AND b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller
          AND coalesce(to_jsonb(m)->>'command_kind','ARCHIVE')='ARCHIVE'
          AND s.revision=:revision AND s.state IN ('SUCCEEDED','COMPENSATED') AND r.archived_at IS NOT NULL
          AND (${serialInputIntact(true)})
          $effects
    """.trimIndent(), scope.serialArgs + key + mapOf("domain" to domain,
        "revision" to command.expectedRevision.toLong() + 1)).singleOrNull() ?: throw SerialSagaWriterFenced()
    verifyManagementHistory(scope, key, row.string("identity_proof"), pin = false)
}

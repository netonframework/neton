package neton.saga

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import neton.durable.AuthorityLookup
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandReceipt
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource

/** Read over an authenticated, pinned control channel; never take this proof from an application client. */
@Serializable
data class SerialSagaRetirementProof(val plan: SerialSagaMigrationPlan, val receiptId: String, val digest: String)

fun SerialSagaRetirement.authorityProof() = SerialSagaRetirementProof(plan, receiptId, digest)

/** A bounded checkpoint view. Do not infer business success from a completed network handoff. */
@Serializable
data class SerialSagaAuthorityView(val sagaId: String, val flow: String, val flowVersion: Int, val revision: Int,
    val state: SerialSagaState, val currentInvocationId: String?, val writerEpoch: Long)

sealed interface SerialSagaAuthorityStatus {
    data class Found(val view: SerialSagaAuthorityView) : SerialSagaAuthorityStatus
    data object NotFound : SerialSagaAuthorityStatus
    data object Unknown : SerialSagaAuthorityStatus
    data object Forbidden : SerialSagaAuthorityStatus
}

internal fun Row?.serialAuthorityStatus(epoch: Long): SerialSagaAuthorityStatus {
    if (this == null) return SerialSagaAuthorityStatus.NotFound
    if (!boolean("complete")) return SerialSagaAuthorityStatus.Unknown
    return SerialSagaAuthorityStatus.Found(SerialSagaAuthorityView(string("saga_id"), string("flow_name"),
        int("flow_version"), int("revision"), SerialSagaState.valueOf(string("state")),
        stringOrNull("current_invocation"), epoch))
}

internal suspend fun awaitSerialSagaTerminal(waitMillis: Long, timeSource: TimeSource = TimeSource.Monotonic,
    read: suspend () -> SerialSagaAuthorityStatus): SerialSagaAuthorityStatus {
    require(waitMillis in 0..60_000)
    val clock = timeSource.markNow()
    return withTimeoutOrNull(if (waitMillis == 0L) 5_000L else waitMillis) {
        var observation = read()
        var finalPoll = false
        while (waitMillis > 0 && observation is SerialSagaAuthorityStatus.Found &&
            observation.view.state != SerialSagaState.SUCCEEDED &&
            observation.view.state != SerialSagaState.COMPENSATED) {
            val remaining = waitMillis - clock.elapsedNow().inWholeMilliseconds
            if (remaining <= 0) return@withTimeoutOrNull SerialSagaAuthorityStatus.Unknown
            if (finalPoll) {
                delay(remaining)
                return@withTimeoutOrNull SerialSagaAuthorityStatus.Unknown
            }
            // Leave up to 25 ms for the final authorized read, even for sub-poll budgets.
            val untilFinal = remaining - minOf(25L, (remaining + 1) / 2)
            finalPoll = untilFinal <= 100
            delay(minOf(100L, untilFinal))
            if (clock.elapsedNow().inWholeMilliseconds >= waitMillis) return@withTimeoutOrNull SerialSagaAuthorityStatus.Unknown
            observation = read()
        }
        currentCoroutineContext().ensureActive()
        if (waitMillis > 0 && clock.elapsedNow().inWholeMilliseconds >= waitMillis)
            SerialSagaAuthorityStatus.Unknown else observation
    } ?: SerialSagaAuthorityStatus.Unknown
}

/** The original recorded decision. It is not the outcome of a new management request. */
data class SerialSagaManagementAudit(val receipt: CommandReceipt, val commandId: String, val decidedAtEpochMillis: Long)

/** Use the same host-selected command scope as the original write. Archive is scoped by Saga writer. */
sealed interface SerialSagaCommandKey {
    val commandId: String
    data class Cancel(val commandScope: String, override val commandId: String) : SerialSagaCommandKey
    data class Recovery(val commandScope: String, override val commandId: String) : SerialSagaCommandKey
    data class Archive(override val commandId: String) : SerialSagaCommandKey
}

/** Resolve only a plan's activated destination. Read historical source data separately, never as fallback. */
class SerialSagaAuthorityRead(private val target: DbContext, private val plan: SerialSagaMigrationPlan,
    businessTables: List<String>,
    private val readTrustedProof: suspend (SerialSagaMigrationPlan) -> SerialSagaRetirementProof?) {
    constructor(target: DbContext, plan: SerialSagaMigrationPlan,
        readTrustedProof: suspend (SerialSagaMigrationPlan) -> SerialSagaRetirementProof?) :
        this(target, plan, emptyList(), readTrustedProof)

    private val registered = businessTables.toList()
    private val effects = serialBusinessPredicate(registered)
    init { require(target.dialect is PostgresDialect) }

    suspend fun status(sagaId: String, authorize: suspend () -> Boolean): SerialSagaAuthorityStatus {
        require(sagaId.matches(Regex("[0-9a-f]{32}")))
        return observe("b.saga_id=CAST(:id AS uuid)", mapOf("id" to sagaId), authorize)
    }

    /** Zero requests one snapshot. Positive waits recheck proof and authorization on every poll;
     * timeout returns Unknown, never a previously authorized checkpoint.
     */
    suspend fun awaitTerminal(sagaId: String, waitMillis: Long,
        authorize: suspend () -> Boolean): SerialSagaAuthorityStatus =
        awaitSerialSagaTerminal(waitMillis) { status(sagaId, authorize) }

    suspend fun findStart(flow: String, originalKey: String, authorize: suspend () -> Boolean): SerialSagaAuthorityStatus {
        require(serialKey(flow) && serialKey(originalKey))
        return observe("b.flow_name=:flow AND b.start_key=:key", mapOf("flow" to flow, "key" to originalKey), authorize)
    }

    suspend fun awaitStartTerminal(flow: String, originalKey: String, waitMillis: Long,
        authorize: suspend () -> Boolean): SerialSagaAuthorityStatus =
        awaitSerialStartTerminal(waitMillis) { findStart(flow, originalKey, authorize) }

    /** Read a known receipt for the authenticated actor, only on the proven target. A missing
     * proof is Unknown, not permission to retry a management command or read from the source.
     */
    suspend fun managementAudit(receiptId: String, actor: String, authorize: suspend () -> Boolean): AuthorityLookup<SerialSagaManagementAudit> {
        validateSerialReceipt(receiptId, actor)
        return atTarget({ throw CommandDenied() }, AuthorityLookup.Unknown, authorize) {
            // A receipt UUID alone cannot identify the scope. Hide unrelated domains.
            readSerialAudit(plan.scope, effects, actor, "c.receipt_id=CAST(:receipt AS uuid)",
                mapOf("receipt" to receiptId), plan = plan)
        }
    }

    /** Lost response lookup, not a retry or a check that a new payload matches the original. */
    suspend fun findManagementAudit(key: SerialSagaCommandKey, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<SerialSagaManagementAudit> {
        validateSerialCommand(key, actor)
        return atTarget({ throw CommandDenied() }, AuthorityLookup.Unknown, authorize) {
            readSerialCommand(plan.scope, effects, actor, key, plan)
        }
    }

    private suspend fun observe(predicate: String, args: Map<String, String>,
        authorize: suspend () -> Boolean): SerialSagaAuthorityStatus =
        atTarget({ SerialSagaAuthorityStatus.Forbidden }, SerialSagaAuthorityStatus.Unknown, authorize) {
            serialStartView(plan.scope, plan.capacityPool, effects, predicate, args).serialAuthorityStatus(plan.target.epoch)
        }

    private suspend fun <T> atTarget(denied: () -> T, unknown: T, authorize: suspend () -> Boolean,
        read: suspend DbContext.() -> T): T {
        target.requireStandaloneSaga()
        return withTimeoutOrNull(5_000) {
            if (!authorize()) return@withTimeoutOrNull denied()
            if (registered != plan.businessTables) return@withTimeoutOrNull unknown
            val value = try {
                target.transaction {
                    execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                    limitSerialSagaWaits()
                    requireSerialSagaLiveRestoreBoundary()
                }
                if (!authorize()) return@withTimeoutOrNull denied()
                val proof = readTrustedProof(plan)
                if (!authorize()) return@withTimeoutOrNull denied()
                if (proof == null || proof.plan != plan) unknown else target.transaction {
                    limitSerialSagaWaits()
                    if (!serialSagaScopeLock(plan.scope, exclusive = false)) return@transaction unknown
                    val live = readSerialActivation(plan) ?: return@transaction unknown
                    if (live.retirementId != proof.receiptId || live.digest != proof.digest) return@transaction unknown
                    if (hasSerialSagaScopeCapacity()) {
                        if (serialSagaPoolMatches(plan.scope, plan.capacityPool) != true) return@transaction unknown
                    } else if (plan.capacityPool != null) return@transaction unknown
                    read()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                unknown
            }
            if (authorize()) value else denied()
        } ?: unknown
    }
}

internal suspend fun awaitSerialStartTerminal(waitMillis: Long,
    read: suspend () -> SerialSagaAuthorityStatus): SerialSagaAuthorityStatus {
    var original: SerialSagaAuthorityView? = null
    return awaitSerialSagaTerminal(waitMillis) {
        val current = read()
        val first = original
        when {
            current is SerialSagaAuthorityStatus.Found -> {
                val view = current.view
                if (first == null) original = view
                if (first != null && (view.sagaId != first.sagaId || view.flowVersion != first.flowVersion ||
                        view.writerEpoch != first.writerEpoch || view.revision < first.revision))
                    SerialSagaAuthorityStatus.Unknown else current
            }
            first != null && current == SerialSagaAuthorityStatus.NotFound -> SerialSagaAuthorityStatus.Unknown
            else -> current
        }
    }
}

internal fun validateSerialReceipt(receiptId: String, actor: String) {
    require(receiptId.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
    require(actor.length in 1..128 && '\u0000' !in actor)
}

internal fun validateSerialCommand(key: SerialSagaCommandKey, actor: String) {
    require(actor.length in 1..128 && '\u0000' !in actor)
    when (key) {
        is SerialSagaCommandKey.Cancel -> require(serialKey(key.commandScope) &&
            key.commandId.length in 1..128 && '\u0000' !in key.commandId)
        is SerialSagaCommandKey.Recovery -> require(serialKey(key.commandScope) && serialKey(key.commandId))
        is SerialSagaCommandKey.Archive -> require(serialKey(key.commandId))
    }
}

internal suspend fun DbContext.readSerialCommand(scope: SagaStartScope, effects: String, actor: String,
    key: SerialSagaCommandKey, plan: SerialSagaMigrationPlan? = null): AuthorityLookup<SerialSagaManagementAudit> {
    val (domain, kind) = when (key) {
        is SerialSagaCommandKey.Cancel -> serialSagaCommandScope(scope, "cancel", key.commandScope) to SerialCommandKind.CANCEL
        is SerialSagaCommandKey.Recovery -> serialSagaCommandScope(scope, "recovery", key.commandScope) to SerialCommandKind.RECOVERY
        is SerialSagaCommandKey.Archive -> serialSagaArchiveScope(scope) to SerialCommandKind.ARCHIVE
    }
    return readSerialAudit(scope, effects, actor, "c.scope=:domain AND c.command_id=:cmd",
        mapOf("domain" to domain, "cmd" to key.commandId), kind, plan)
}

@OptIn(neton.core.annotations.InternalNetonApi::class)
internal suspend fun DbContext.readSerialAudit(scope: SagaStartScope, effects: String, actor: String, predicate: String,
    args: Map<String, String>, expected: SerialCommandKind? = null, plan: SerialSagaMigrationPlan? = null): AuthorityLookup<SerialSagaManagementAudit> {
    val row = fetchAll("""
        SELECT c.receipt_id::text AS receipt,c.command_id,c.outcome,c.scope,c.digest,${recoveryColumns(serialRetentionInstalled(), effects)},
               m.command_scope IS NOT NULL AS registered,to_jsonb(m)->>'command_kind' AS kind,
               CASE WHEN ${neton.durable.managementEvidenceSql()} THEN
                   floor(extract(epoch FROM a.decided_at)*1000)::bigint END AS decided
        FROM nd_management_command c LEFT JOIN nd_management_audit a USING (receipt_id)
        $RECOVERY_JOINS
        LEFT JOIN ns_serial_saga_command_scope m ON m.command_scope=c.scope
          AND m.namespace=:ns AND m.tenant=:tenant AND m.caller_scope=:caller
        WHERE $predicate AND c.actor=:actor
    """.trimIndent(), scope.serialArgs + args + ("actor" to actor)).singleOrNull()
        ?: return AuthorityLookup.NotFound
    val domain = row.string("scope")
    val declared = if (plan != null) legacyKinds(plan)[domain]
        else if (domain == serialSagaArchiveScope(scope)) SerialCommandKind.ARCHIVE else null
    if (!row.boolean("registered")) {
        // A scoped key, pinned domain or scoped recovery proof establishes ownership
        // even when the registry was lost. Never disclose an unrelated UUID.
        return if (expected != null || declared != null || row.stringOrNull("recovery_saga") != null)
            AuthorityLookup.Unknown else AuthorityLookup.NotFound
    }
    val decided = row.longOrNull("decided") ?: return AuthorityLookup.Unknown
    val outcome = row.string("outcome")
    val receipt = CommandReceipt(row.string("receipt"), CommandDecision.valueOf(outcome))
    val kind = row.stringOrNull("kind")?.let { SerialCommandKind.valueOf(it) } ?: declared
    if (declared != null && declared != kind) return AuthorityLookup.Unknown
    if (expected != null && kind != null && expected != kind) return AuthorityLookup.Unknown
    // Unlike dynamic cancel/recovery domains, the archive domain is fixed by the writer scope.
    if (kind == SerialCommandKind.ARCHIVE && declared != kind) return AuthorityLookup.Unknown
    if (row.stringOrNull("evidence_id") != null) {
        if ((kind ?: expected ?: SerialCommandKind.RECOVERY) != SerialCommandKind.RECOVERY ||
            serialSagaDigest(row.recoveryRequest()) != row.string("digest"))
            return AuthorityLookup.Unknown
    } else if (receipt.decision == CommandDecision.APPLIED) {
        when (kind) {
            SerialCommandKind.ARCHIVE -> verifyArchiveAudit(scope, domain, row.string("command_id"),
                row.string("digest"), effects)
            SerialCommandKind.CANCEL -> if (!serialCancellationIntact(scope, receipt.receiptId, effects))
                return AuthorityLookup.Unknown
            SerialCommandKind.RECOVERY, null -> return AuthorityLookup.Unknown
        }
    }
    return AuthorityLookup.Found(SerialSagaManagementAudit(receipt, row.string("command_id"), decided))
}

internal suspend fun DbContext.serialRetentionInstalled(): Boolean =
    fetchAll("SELECT to_regclass('ns_serial_saga_retention') IS NOT NULL AS installed").single().boolean("installed")

// A terminal state alone does not authorize redaction. Legacy databases without
// V014 must still have the original input. Aliases b/s refer to the start/checkpoint.
internal fun serialInputIntact(retention: Boolean): String {
    val original = "b.input_digest=encode(sha256(convert_to('neton-serial-saga-start-v1:' || s.input_json,'UTF8')),'hex')"
    if (!retention) return original
    return """
        CASE WHEN s.state IN ('SUCCEEDED','COMPENSATED') THEN EXISTS (
            SELECT 1 FROM ns_serial_saga_retention r WHERE r.saga_id=s.saga_id AND
            CASE WHEN NOT isfinite(r.terminal_at) THEN false
                 WHEN r.archived_at IS NULL THEN $original
                 WHEN NOT isfinite(r.archived_at) THEN false ELSE
                s.input_json='null' AND (
                    SELECT count(*)>0 AND bool_and(j.payload_json='null' AND j.lease_until_ms IS NULL
                        AND j.deadline_ms<=floor(extract(epoch FROM r.archived_at)*1000)::bigint
                        AND (j.result_json IS NOT NULL OR j.abandoned)
                        AND jsonb_typeof(r.intent_payload_digests->j.invocation_id)='string'
                        AND (r.intent_payload_digests->>j.invocation_id) ~ '^[0-9a-f]{64}$')
                        AND jsonb_object_agg(j.invocation_id,r.intent_payload_digests->j.invocation_id)=r.intent_payload_digests
                    FROM ns_serial_saga_intent j WHERE j.saga_id=s.saga_id
                )
            END
        ) ELSE $original AND NOT EXISTS (
            SELECT 1 FROM ns_serial_saga_retention r WHERE r.saga_id=s.saga_id
        ) END
    """.trimIndent()
}

internal suspend fun DbContext.serialStartView(scope: SagaStartScope, pool: String?, effects: String,
    predicate: String, args: Map<String, String>, replayPayload: String? = null,
    includeIntent: Boolean = false): neton.database.api.Row? {
    // Only the host supplies SQL identifiers. Keep every per-start check in
    // the same snapshot as the state, including a concurrently consumed slot.
    val capacity = if (pool == null) "" else """
        AND CASE WHEN s.state IN ('WAITING','COMPENSATING') AND i.attempt=0 THEN
            EXISTS (SELECT 1 FROM ns_serial_saga_pending_capacity p
                WHERE p.scope=:pool AND p.invocation_id=i.invocation_id
                  AND p.lane=CASE WHEN i.direction='COMPENSATION' THEN 'COMPENSATION'
                      WHEN i.ordinal=0 THEN 'NORMAL' ELSE 'RESULT' END)
        ELSE NOT EXISTS (SELECT 1 FROM ns_serial_saga_pending_capacity p
            WHERE p.scope=:pool AND p.invocation_id=i.invocation_id) END
    """
    // Pre-V021 unpooled readers must not even parse a reference to the absent relation.
    val binding = if (pool != null || hasSerialSagaScopeCapacity()) """
        AND EXISTS (SELECT 1 FROM ns_serial_saga_scope_capacity p WHERE $SERIAL_SCOPE
            AND p.pool IS NOT DISTINCT FROM CAST(:pool AS text))
    """ else ""
    val retention = serialRetentionInstalled()
    // After redaction the two hashes use different domains. A supplied payload must
    // match both or neither; disagreement is damaged evidence, not a key conflict.
    val compareArchive = retention && replayPayload != null
    val archive = if (!compareArchive) "" else """
        AND NOT EXISTS (SELECT FROM ns_serial_saga_retention r WHERE r.saga_id=s.saga_id
            AND r.archived_at IS NOT NULL AND
            (r.input_sha256=encode(sha256(convert_to(CAST(:payload AS text),'UTF8')),'hex')) IS DISTINCT FROM
            (b.input_digest=encode(sha256(convert_to('neton-serial-saga-start-v1:' || CAST(:payload AS text),'UTF8')),'hex')))
    """
    val intent = if (!includeIntent) "" else """
        s.stop_reason,s.attention_reason,i.invocation_id,i.step_id,i.direction,i.participant,i.operation,
        i.input_schema,i.result_schema,i.payload_json,i.deadline_ms,i.compensation_contract,
    """
    val params = scope.serialArgs + args + if (compareArchive) mapOf("payload" to checkNotNull(replayPayload)) else emptyMap()
    return fetchAll("""
        SELECT replace(b.saga_id::text,'-','') AS saga_id,b.flow_name,b.flow_version,b.input_digest,s.revision,s.state,s.current_invocation,
            $intent
            (s.saga_id IS NOT NULL AND (s.current_invocation IS NULL OR i.invocation_id IS NOT NULL)
             $binding
             AND (${serialInputIntact(retention)}) $archive
             AND (s.state NOT IN ('WAITING','COMPENSATING') OR
                (i.result_json IS NULL AND NOT i.abandoned AND
                 i.direction=CASE WHEN s.state='WAITING' THEN 'FORWARD' ELSE 'COMPENSATION' END))
             $effects $capacity) AS complete
        FROM ns_saga_start b LEFT JOIN ns_serial_saga s USING(saga_id)
        LEFT JOIN ns_serial_saga_intent i ON i.saga_id=b.saga_id AND i.invocation_id=s.current_invocation
        WHERE $SERIAL_SCOPE AND $predicate
    """.trimIndent(), if (binding.isEmpty()) params else params + ("pool" to pool)).singleOrNull()
}

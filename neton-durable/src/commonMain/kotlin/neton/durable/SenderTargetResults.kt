package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import neton.http.diagnostics.currentHttpTrace
import kotlin.coroutines.cancellation.CancellationException

@Serializable
data class InboxResultTarget(val identity: DeliveryIdentity, val acceptUntil: Long)

sealed interface InboxTargetResult {
    data class Observed(val receipt: AsyncInboxReceipt) : InboxTargetResult
    data object Conflict : InboxTargetResult
    data object Unknown : InboxTargetResult
}

@Serializable
data class SenderTerminalConflict(val digest: String, val observedAtEpochMillis: Long)

@Serializable
data class SenderTargetObservation(
    val target: InboxResultTarget,
    val terminal: AsyncInboxReceipt?,
    val observedAtEpochMillis: Long?,
    val terminalConflict: SenderTerminalConflict? = null,
)

@Serializable
sealed interface SenderResultPlanStatus {
    @Serializable data class Found(val targets: List<SenderTargetObservation>) : SenderResultPlanStatus
    @Serializable data object NotFound : SenderResultPlanStatus
    @Serializable data object Expired : SenderResultPlanStatus
    @Serializable data object Unknown : SenderResultPlanStatus
    @Serializable data object Forbidden : SenderResultPlanStatus
}

enum class SenderResultReconciliation { APPLIED, ALREADY_APPLIED, CONFLICT, NON_TERMINAL, UNKNOWN, EXPIRED, FORBIDDEN }

/** A handoff confirms receipt by the Inbox, never a terminal business result. */
enum class CommandHandoffObservation { APPLIED, ALREADY_APPLIED, CONFLICT, UNKNOWN, EXPIRED, FORBIDDEN }

/** Bind the authenticated peer to the original scope, operation and receiver identity before accepting a push. */
fun interface SenderResultPushAccess {
    suspend fun allowed(scope: OutboxScope, operationId: String, identity: DeliveryIdentity): Boolean
}

/** A COMMAND enqueue capability for the owning prepared DbContext transaction only. */
class EnlistedSenderCommands internal constructor(private val sender: SenderTargetResults,
    private val checkLifetime: suspend () -> Unit) {
    /** Reserve trusted identities only. Do not send externally until the outer commit is confirmed. */
    suspend fun register(key: String, targets: List<InboxResultTarget>, retentionUntil: Long): EnlistedMessage {
        checkLifetime()
        return sender.registerPrepared(key, targets, retentionUntil)
    }

    /** Effect runs only for the first acceptance. The reference does not imply commit. */
    suspend fun enqueue(key: String, commands: List<DurableQueryCommand>, retentionUntil: Long,
        effect: (suspend DbContext.(operationId: String) -> Unit)? = null): EnlistedMessage {
        checkLifetime()
        return sender.enqueuePrepared(key, commands, retentionUntil, effect)
    }

    /** Attach to the registered operation. Apply V049 before using a local effect. */
    suspend fun enqueueCallback(operationId: String, commands: List<DurableCommand>,
        effect: (suspend DbContext.(operationId: String) -> Unit)? = null): EnlistedMessage {
        checkLifetime()
        return sender.enqueueCallbackPrepared(operationId, commands, effect)
    }
}

/** Prepare the local writer before any business SQL; nested calls can only join that prepared writer. */
suspend fun <R> DbContext.transaction(sender: SenderTargetResults,
    block: suspend DbContext.(EnlistedSenderCommands) -> R): R = sender.prepareCommands(this, block)

/**
 * Result observation for externally managed commands on the authoritative Outbox writer.
 * Register trusted original identities before any external send, or enqueue QUERY commands locally.
 * This does not send or wait for delivery. Use the same scope and key to recover
 * registration after an ambiguous commit. Only the Async Inbox v1 immutable terminal profile is supported.
 * This bounded profile reserves at most 64 plans per writer database. Expiry hides results but
 * keeps the original identities reserved. This profile does not compact observed result bodies.
 */
class SenderTargetResults(private val db: DbContext, private val scope: OutboxScope, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }
    private val bridge = DurableTransactionBridge(db, writer)
    private val args = mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller)

    /** Trusted application configuration only; never reserve targets from an untrusted callback. */
    suspend fun register(key: String, targets: List<InboxResultTarget>, retentionUntil: Long): SubmissionReceipt =
        reserve(key, targets, retentionUntil, emptyMap())

    internal suspend fun registerPrepared(key: String, targets: List<InboxResultTarget>, retentionUntil: Long) =
        EnlistedMessage(reserve(key, targets, retentionUntil, emptyMap(), enlisted = true).operationId)

    /**
     * Queue all CALLBACK wires for an existing plan after the host provisions the receiver binding.
     * A retry can only prove the same stored wires; it never edits or reopens a queued plan.
     */
    suspend fun enqueueCallbackCommands(operationId: String, commands: List<DurableCommand>): SubmissionReceipt =
        attachCallback(operationId, commands, null, enlisted = false)

    internal suspend fun enqueueCallbackPrepared(operationId: String, commands: List<DurableCommand>,
        effect: (suspend DbContext.(String) -> Unit)?): EnlistedMessage =
        EnlistedMessage(attachCallback(operationId, commands, effect, enlisted = true).operationId)

    private suspend fun attachCallback(operationId: String, commands: List<DurableCommand>,
        effect: (suspend DbContext.(String) -> Unit)?, enlisted: Boolean): SubmissionReceipt {
        if (!enlisted) boundary(operationId) else require(outboxUuid.matches(operationId))
        require(commands.size in 1..16 && commands.all { it.replyMode == "CALLBACK" && it.callbackOperationId == operationId })
        val ordered = commands.sortedBy { it.identity.target }
        require(ordered.zipWithNext().none { (a, b) -> a.identity.target == b.identity.target })
        val wires = ordered.map { Json.encodeToString(it) }
        val attach: suspend DbContext.() -> SubmissionReceipt = attach@{
            val plan = when (val status = readPlan(operationId)) {
                is SenderResultPlanStatus.Found -> status
                SenderResultPlanStatus.Expired -> throw SubmissionExpired()
                else -> throw SubmissionConflict()
            }
            if (plan.targets.associate { it.target.identity.target to it.target } !=
                ordered.associate { it.identity.target to InboxResultTarget(it.identity, it.acceptUntil) })
                throw SubmissionConflict()
            val id = mapOf("id" to operationId)
            val snapshot = fetchAll("""
                SELECT t.target_id,t.query_wire,s.submission_key,s.retention_until,$EVIDENCE AS evidence
                FROM nd_result_target t JOIN nd_submission s USING(operation_id)
                LEFT JOIN nd_remote_result r USING(operation_id,target_id)
                WHERE s.operation_id=$OP ORDER BY t.target_id COLLATE "C"
            """.trimIndent(), id)
            val current = snapshot.associate { it.string("target_id") to it.stringOrNull("query_wire") }
            if (current.values.any { it != null }) {
                if (ordered.indices.any { current[ordered[it].identity.target] != wires[it] }) throw SubmissionConflict()
                val local = fetchAll("""
                    SELECT coalesce((to_jsonb(p)->>'callback_local_effect')::boolean,false) AS local
                    FROM nd_result_plan p WHERE operation_id=$OP
                """.trimIndent(), id).single().boolean("local")
                if (local != (effect != null)) throw SubmissionConflict()
                if (enlisted) pinReplay(operationId, attachable = false)
                return@attach SubmissionReceipt(operationId)
            }
            val trace = currentHttpTrace()
            val traceUpdate = if (trace == null) "" else ",command_trace_id=:trace,command_parent_span_id=:parent"
            val traceArgs = if (trace == null) emptyMap() else mapOf("trace" to trace.traceId, "parent" to trace.spanId)
            for ((index, command) in ordered.withIndex()) {
                require(command.identity.requestDigest == callbackCommandDigest(command))
                if (execute("""
                    UPDATE nd_result_target SET query_wire=:wire$traceUpdate WHERE operation_id=$OP AND target_id=:target
                        AND query_wire IS NULL AND accept_until>extract(epoch FROM clock_timestamp())
                """.trimIndent(), id + traceArgs + mapOf("wire" to wires[index], "target" to command.identity.target)) != 1L)
                    throw SubmissionExpired()
            }
            if (effect != null) {
                check(execute("UPDATE nd_result_plan SET callback_local_effect=true WHERE operation_id=$OP", id) == 1L)
                effect(operationId)
            }
            val fixed = ordered.map { InboxResultTarget(it.identity, it.acceptUntil) }
            val retention = snapshot.first().long("retention_until")
            val input = senderPlanInput("neton-sender-query-v1", fixed.first().identity.invocationId,
                retention, fixed, emptyMap())
            val attached = fixed.mapIndexed { i, target -> target.identity.target to wires[i] }.toMap()
            if (enlisted) bridge.recordCallbackAttachment(operationId)
            verifySubmission(operationId, snapshot.first().string("submission_key"), input, retention, fixed,
                attached, trace?.traceId, trace?.spanId, effect != null,
                snapshot.associate { it.string("target_id") to it.stringOrNull("evidence") })
            SubmissionReceipt(operationId)
        }
        return if (enlisted) bridge.enlistedMutation(attach) else bridge.standalone(write = true, attach)
    }

    /** Save every QUERY wire with its original identity and the result plan. Does not send or claim. */
    suspend fun enqueueQueryCommands(key: String, commands: List<DurableQueryCommand>, retentionUntil: Long): SubmissionReceipt =
        enqueueQueryCommandsImpl(key, commands, retentionUntil, null)

    /**
     * Enqueue and apply a bounded local database effect in one owned transaction. The effect runs only
     * on first acceptance and must not perform network I/O or escape the supplied [DbContext].
     */
    suspend fun enqueueQueryCommands(key: String, commands: List<DurableQueryCommand>, retentionUntil: Long,
        effect: suspend DbContext.(operationId: String) -> Unit): SubmissionReceipt =
        enqueueQueryCommandsImpl(key, commands, retentionUntil, effect)

    private suspend fun enqueueQueryCommandsImpl(key: String, commands: List<DurableQueryCommand>, retentionUntil: Long,
        effect: (suspend DbContext.(String) -> Unit)?, enlisted: Boolean = false): SubmissionReceipt {
        require(commands.all { it.replyMode == "QUERY" })
        return reserve(key, commands.map { InboxResultTarget(it.identity, it.acceptUntil) }, retentionUntil,
            commands.associateBy { it.identity.target }, effect, enlisted)
    }

    internal suspend fun enqueuePrepared(key: String, commands: List<DurableQueryCommand>, retentionUntil: Long,
        effect: (suspend DbContext.(String) -> Unit)?): EnlistedMessage =
        EnlistedMessage(enqueueQueryCommandsImpl(key, commands, retentionUntil, effect, enlisted = true).operationId)

    internal suspend fun <R> prepareCommands(context: DbContext,
        block: suspend DbContext.(EnlistedSenderCommands) -> R): R =
        bridge.transaction(context) { block(EnlistedSenderCommands(this@SenderTargetResults, bridge.outboxLifetime())) }

    private suspend fun reserve(key: String, targets: List<InboxResultTarget>, retentionUntil: Long,
        commands: Map<String, DurableQueryCommand>, effect: (suspend DbContext.(String) -> Unit)? = null,
        enlisted: Boolean = false): SubmissionReceipt {
        require(boundedKey(key) && targets.size in 1..16 && retentionUntil in 1..253_402_300_799L)
        val fixed = targets.sortedBy { it.identity.target }
        val invocation = fixed.first().identity.invocationId
        require(fixed.zipWithNext().none { (a, b) -> a.identity.target == b.identity.target })
        require(boundedKey(invocation) && fixed.all { (id, deadline) ->
            id.protocolVersion == 1 && id.namespace == scope.namespace && id.tenant == scope.tenant &&
                id.source == scope.caller && id.invocationId == invocation && boundedKey(id.target) &&
                boundedKey(id.messageId) && inboxHash(id.requestDigest) && deadline in 1..retentionUntil
        })
        val wires = commands.mapValues { Json.encodeToString(it.value) }
        val profile = when {
            wires.isEmpty() -> "neton-sender-query-v1"
            effect != null -> "neton-query-intent-local-v1"
            else -> "neton-query-intent-v1"
        }
        val input = senderPlanInput(profile, invocation, retentionUntil, fixed, wires)
        val persist: suspend DbContext.() -> SubmissionReceipt = persist@{
            val keyArgs = args + mapOf("key" to key, "input" to input)
            val existing = fetchAll("""
                SELECT operation_id::text AS id,request_digest=$DIGEST AS matches,
                    (details_compacted OR retention_until<=extract(epoch FROM clock_timestamp())) AS expired
                FROM nd_submission WHERE $SCOPE AND submission_key=:key
            """.trimIndent(), keyArgs).singleOrNull()
            if (existing != null) {
                val id = existing.string("id")
                if (!existing.boolean("matches")) throw SubmissionConflict()
                if (existing.boolean("expired")) throw SubmissionExpired()
                when (val plan = readPlan(id)) {
                    SenderResultPlanStatus.Expired -> throw SubmissionExpired()
                    is SenderResultPlanStatus.Found -> if (plan.targets.map { it.target }.sortedBy { it.identity.target } != fixed)
                        throw OutboxWriterUnavailable()
                    else -> throw OutboxWriterUnavailable()
                }
                if (enlisted) pinReplay(id, attachable = wires.isEmpty())
                return@persist SubmissionReceipt(id)
            }
            for (command in commands.values) require(command.identity.requestDigest == queryCommandDigest(command))
            if (fetchAll("SELECT 1 FROM nd_result_plan WHERE $SCOPE AND invocation_id=:inv",
                    args + ("inv" to invocation)).isNotEmpty())
                throw SubmissionConflict()
            // The receiver's message key does not include invocation. Another plan cannot reuse it.
            for ((target, _) in fixed) {
                if (fetchAll("""
                    SELECT 1 FROM nd_result_plan JOIN nd_result_target USING (operation_id)
                    WHERE $SCOPE AND target_id=:target AND message_id=:message
                """.trimIndent(), args + mapOf("target" to target.target, "message" to target.messageId)).isNotEmpty())
                    throw SubmissionConflict()
            }
            val id = fetchAll("""
                INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
                SELECT :ns,:tenant,:caller,:key,$DIGEST,:retain
                FROM (SELECT extract(epoch FROM clock_timestamp()) AS now) t
                WHERE :accept>now AND :retain<=now+2592000
                  AND (SELECT count(*) FROM nd_submission)<$MAX_OUTBOX_SUBMISSIONS AND (SELECT count(*) FROM nd_result_plan)<64
                RETURNING operation_id::text AS id
            """.trimIndent(), keyArgs + mapOf("retain" to retentionUntil, "accept" to fixed.minOf { it.acceptUntil }))
                .singleOrNull()?.string("id") ?: throw OutboxAdmissionRejected()
            check(execute("""
                INSERT INTO nd_result_plan(operation_id,namespace,tenant,caller_scope,invocation_id)
                VALUES ($OP,:ns,:tenant,:caller,:inv)
            """.trimIndent(), args + mapOf("id" to id, "inv" to invocation)) == 1L)
            val trace = if (wires.isEmpty()) null else currentHttpTrace()
            val traceColumns = if (trace == null) "" else ",command_trace_id,command_parent_span_id"
            val traceValues = if (trace == null) "" else ",:trace,:parent"
            val traceArgs = if (trace == null) emptyMap() else mapOf("trace" to trace.traceId, "parent" to trace.spanId)
            for ((target, deadline) in fixed) {
                val wire = wires[target.target]
                val wireColumn = if (wire == null) "" else ",query_wire"
                val wireValue = if (wire == null) "" else ",:wire"
                check(execute("""
                    INSERT INTO nd_result_target(operation_id,target_id,message_id,request_digest,accept_until$wireColumn$traceColumns)
                    VALUES ($OP,:target,:message,:digest,:accept$wireValue$traceValues)
                """.trimIndent(), mapOf<String, Any>("id" to id, "target" to target.target, "message" to target.messageId,
                    "digest" to target.requestDigest, "accept" to deadline) + traceArgs +
                    if (wire == null) emptyMap() else mapOf("wire" to wire)) == 1L)
            }
            effect?.invoke(this, id)
            verifySubmission(id, key, input, retentionUntil, fixed, wires, trace?.traceId, trace?.spanId, false)
            SubmissionReceipt(id)
        }
        return if (enlisted) bridge.enlistedMutation(persist) else bridge.standalone(write = true, persist)
    }

    // A replay can already be in flight. Preserve that exact snapshot, not the fresh admission state.
    private suspend fun DbContext.pinReplay(id: String, attachable: Boolean) {
        // Attachment verifies its own wires, trace and effect. Keep every other field pinned.
        val immutable = if (!attachable) "NULL::text" else """
            encode(sha256(convert_to(jsonb_build_array(s,to_jsonb(p)-'callback_local_effect',
                to_jsonb(t)-'query_wire'-'command_trace_id'-'command_parent_span_id',r)::text,'UTF8')),'hex')
        """
        suspend fun snapshot() = fetchAll("""
            SELECT encode(sha256(convert_to(jsonb_build_array(s,p,t,r)::text,'UTF8')),'hex') AS fingerprint,
                $immutable AS unchanged
            $PLAN_FROM LEFT JOIN nd_remote_result r USING (operation_id,target_id)
            WHERE s.operation_id=$OP AND $UNIQUE_SENDER_MESSAGE ORDER BY t.target_id COLLATE "C" LIMIT 17
        """.trimIndent(), mapOf("id" to id)).map { it.string("fingerprint") to it.stringOrNull("unchanged") }
        val expected = snapshot()
        if (expected.size !in 1..16) throw OutboxAdmissionRejected()
        bridge.verifyAtOwnerExit {
            val actual = snapshot()
            if (attachable && bridge.callbackAttached(id)) {
                if (actual.map { it.second } != expected.map { it.second }) throw OutboxAdmissionRejected()
            } else if (actual != expected) throw OutboxAdmissionRejected()
        }
    }

    private suspend fun verifySubmission(id: String, key: String, input: String, retention: Long,
        fixed: List<InboxResultTarget>, wires: Map<String, String>, trace: String?, span: String?,
        localCallback: Boolean, priorEvidence: Map<String, String?> = emptyMap()) {
        val expected = fixed.associateBy { it.identity.target }
        val binding = args + mapOf("id" to id, "key" to key, "input" to input, "retain" to retention,
            "inv" to fixed.first().identity.invocationId)
        suspend fun verify() {
            // A registration can acquire wires only via a checked attachment in this same transaction.
            val attached = wires.isEmpty() && bridge.callbackAttached(id)
            val saved = db.fetchAll("""
                SELECT t.target_id,t.message_id,t.request_digest,t.accept_until,$EVIDENCE AS evidence,
                    to_jsonb(t)->>'query_wire' AS wire,to_jsonb(t)->>'command_trace_id' AS trace,
                    to_jsonb(t)->>'command_parent_span_id' AS parent,
                    coalesce((to_jsonb(p)->>'callback_local_effect')::boolean,false) AS local,
                    (t.accept_until>extract(epoch FROM clock_timestamp())
                     AND (to_jsonb(t)->>'query_dispatch') IS NULL) AS fresh
                FROM nd_submission s JOIN nd_result_plan p USING(operation_id,namespace,tenant,caller_scope)
                JOIN nd_result_target t USING(operation_id)
                LEFT JOIN nd_remote_result r USING(operation_id,target_id)
                WHERE $QUERY_EXCLUSIVE AND p.operation_id=$OP AND p.namespace=:ns AND p.tenant=:tenant AND p.caller_scope=:caller
                  AND s.submission_key=:key AND s.request_digest=$DIGEST AND s.retention_until=:retain
                  AND NOT s.details_compacted AND p.invocation_id=:inv AND $UNIQUE_SENDER_MESSAGE
                LIMIT 17
            """.trimIndent(), binding)
            if (saved.size != fixed.size) throw OutboxAdmissionRejected()
            for (row in saved) {
                val target = row.string("target_id")
                val item = expected[target] ?: throw OutboxAdmissionRejected()
                if (!row.boolean("fresh") || row.stringOrNull("evidence") != priorEvidence[target] ||
                    item.identity.messageId != row.string("message_id") ||
                    item.identity.requestDigest != row.string("request_digest") ||
                    item.acceptUntil != row.long("accept_until")) throw OutboxAdmissionRejected()
                if (!attached && (row.stringOrNull("wire") != wires[target] ||
                    row.stringOrNull("trace") != trace || row.stringOrNull("parent") != span ||
                    row.boolean("local") != localCallback)) throw OutboxAdmissionRejected()
            }
        }
        bridge.verifyAtOwnerExit(fixed.minOf { it.acceptUntil }, multipleTargets = fixed.size > 1) { verify() }
    }

    /** One SQL snapshot of the fixed local plan and all previously recorded terminals. */
    suspend fun status(operationId: String, access: OutboxReadAccess): SenderResultPlanStatus =
        statusAt(operationId, access, null)

    /** Observe only; never trigger delivery. Check each terminal in the final snapshot for unfinished targets. */
    suspend fun awaitResults(operationId: String, waitMillis: Long, access: OutboxReadAccess): SenderResultPlanStatus =
        pollResults(waitMillis) { status(operationId, access) }

    /** A single target's terminal result does not imply completion of its siblings. */
    suspend fun awaitResult(operationId: String, targetId: String, waitMillis: Long,
        access: OutboxReadAccess): SenderResultPlanStatus =
        pollTargetResult(targetId, waitMillis) { status(operationId, access) }

    internal suspend fun statusAt(operationId: String, access: OutboxReadAccess,
        verifyAuthority: (suspend () -> MigrationActivationReceipt?)?): SenderResultPlanStatus {
        boundary(operationId)
        if (!access.allowed(scope, operationId)) return SenderResultPlanStatus.Forbidden
        val value = if (verifyAuthority == null) {
            uncertain(SenderResultPlanStatus.Unknown) { bridge.standalone(write = false) { readPlan(operationId) } }
        } else {
            val observation = authorityRead {
                val activation = verifyAuthority() ?: return@authorityRead AuthorityLookup.Unknown
                if (!access.allowed(scope, operationId))
                    return@authorityRead AuthorityLookup.Found(SenderResultPlanStatus.Forbidden)
                AuthorityLookup.Found(bridge.readAudit(activation) { readPlan(operationId) })
            }
            (observation as? AuthorityLookup.Found)?.value ?: SenderResultPlanStatus.Unknown
        }
        return if (access.allowed(scope, operationId)) value else SenderResultPlanStatus.Forbidden
    }

    /** Read only an exact, already committed RESULT on the authoritative writer. Null is not proof of non-delivery. */
    suspend fun proveObservedResult(proof: SenderResultProofRequest, access: SenderResultPushAccess): SenderResultPushAck? =
        proveAt(proof, access, null)

    internal suspend fun proveAt(proof: SenderResultProofRequest, access: SenderResultPushAccess,
        verifyAuthority: (suspend () -> MigrationActivationReceipt?)?): SenderResultPushAck? {
        require(outboxUuid.matches(proof.receiptId) && boundedKey(proof.identity.target))
        val plan = statusAt(proof.operationId, { scope, id -> access.allowed(scope, id, proof.identity) }, verifyAuthority)
        val terminal = (plan as? SenderResultPlanStatus.Found)?.targets
            ?.firstOrNull { it.target.identity == proof.identity }?.terminal ?: return null
        if (terminal.receiptId != proof.receiptId || terminal.state == AsyncInboxState.RECEIVED ||
            !terminal.matchesAsyncInboxResult(proof.identity)) return null
        return SenderResultPushAck(1, SenderResultPush(proof.operationId, terminal))
    }

    /**
     * [readTrusted] must use the authenticated, preconfigured peer for the original target and query
     * its authoritative Async Inbox with the supplied identity and deadline. It must never deliver.
     * Transport and suspend authorization run outside the transaction. Missing or pending evidence never
     * establishes a terminal or authorizes a resend; storage failure is ambiguous.
     * [DurableStoragePaused] during settlement is an operational pause, not a terminal observation.
     */
    suspend fun reconcile(operationId: String, targetId: String, access: OutboxReadAccess,
        readTrusted: suspend (InboxResultTarget) -> InboxTargetResult): SenderResultReconciliation =
        reconcile(operationId, targetId, access, { true }, readTrusted)

    /** [localConflictAccess] is a nonblocking in-memory revocation check; no I/O or locks. */
    suspend fun reconcile(operationId: String, targetId: String, access: OutboxReadAccess,
        localConflictAccess: () -> Boolean,
        readTrusted: suspend (InboxResultTarget) -> InboxTargetResult): SenderResultReconciliation =
        reconcileAt(operationId, targetId, access, localConflictAccess, readTrusted, null)

    internal suspend fun reconcileAt(operationId: String, targetId: String, access: OutboxReadAccess,
        localConflictAccess: () -> Boolean, readTrusted: suspend (InboxResultTarget) -> InboxTargetResult,
        authority: MigrationAuthorityResolver?): SenderResultReconciliation {
        require(boundedKey(targetId))
        var activation: MigrationActivationReceipt? = null
        val verifyAuthority: (suspend () -> MigrationActivationReceipt?)? = if (authority == null) null else {
            { authority.resolve().also { activation = it } }
        }
        val expected = when (val plan = statusAt(operationId, access, verifyAuthority)) {
            is SenderResultPlanStatus.Found -> requireNotNull(plan.targets.firstOrNull {
                it.target.identity.target == targetId
            }) { "Target was not selected for this operation" }.target
            SenderResultPlanStatus.Expired -> return SenderResultReconciliation.EXPIRED
            SenderResultPlanStatus.Forbidden -> return SenderResultReconciliation.FORBIDDEN
            else -> return SenderResultReconciliation.UNKNOWN
        }
        val proof = uncertain(InboxTargetResult.Unknown) {
            withTimeoutOrNull(5_000) { readTrusted(expected) } ?: InboxTargetResult.Unknown
        }
        if (authority?.resolve() != activation) return SenderResultReconciliation.UNKNOWN
        if (!access.allowed(scope, operationId)) return SenderResultReconciliation.FORBIDDEN
        if (proof == InboxTargetResult.Conflict) return SenderResultReconciliation.CONFLICT
        val receipt = (proof as? InboxTargetResult.Observed)?.receipt ?: return SenderResultReconciliation.UNKNOWN
        return settle(operationId, expected, receipt, activation = activation, stillAllowed = localConflictAccess)
    }

    /**
     * Record trusted push evidence without querying or sending to a peer. The host must
     * authenticate the caller and scope [access] to that receiver; the receipt is not a
     * credential. Only APPLIED and ALREADY_APPLIED confirm a durable terminal.
     * On [DurableStoragePaused], report a retryable failure without acknowledging the RESULT.
     */
    suspend fun observePushedResult(operationId: String, receipt: AsyncInboxReceipt,
        access: SenderResultPushAccess): SenderResultReconciliation =
        observePushedResult(operationId, receipt, { true }, access)

    /** [localConflictAccess] is checked under the target lock and must not block or do I/O. */
    suspend fun observePushedResult(operationId: String, receipt: AsyncInboxReceipt,
        localConflictAccess: () -> Boolean, access: SenderResultPushAccess): SenderResultReconciliation =
        observeAt(operationId, receipt, localConflictAccess, access, null)

    internal suspend fun observeAt(operationId: String, receipt: AsyncInboxReceipt,
        localConflictAccess: () -> Boolean, access: SenderResultPushAccess,
        activation: MigrationActivationReceipt?): SenderResultReconciliation {
        val identity = receipt.identity
        require(boundedKey(identity.target))
        val verify: (suspend () -> MigrationActivationReceipt?)? = if (activation == null) null else ({ activation })
        val expected = when (val plan = statusAt(operationId, { bound, id -> access.allowed(bound, id, identity) }, verify)) {
            is SenderResultPlanStatus.Found -> plan.targets.firstOrNull { it.target.identity.target == identity.target }
                ?.target ?: return SenderResultReconciliation.CONFLICT
            SenderResultPlanStatus.Expired -> return SenderResultReconciliation.EXPIRED
            SenderResultPlanStatus.Forbidden -> return SenderResultReconciliation.FORBIDDEN
            else -> return SenderResultReconciliation.UNKNOWN
        }
        return settle(operationId, expected, receipt, activation = activation, stillAllowed = localConflictAccess)
    }

    /** Accept independently authenticated RECEIVED evidence, not a worker lease or a terminal ACK.
     * [stillAllowed] is a nonblocking local revocation check repeated under the target lock. */
    suspend fun observeCommandHandoff(operationId: String, receipt: AsyncInboxReceipt,
        stillAllowed: () -> Boolean, access: SenderResultPushAccess): CommandHandoffObservation =
        handoffAt(operationId, receipt, stillAllowed, access, null)

    internal suspend fun handoffAt(operationId: String, receipt: AsyncInboxReceipt,
        stillAllowed: () -> Boolean, access: SenderResultPushAccess,
        activation: MigrationActivationReceipt?): CommandHandoffObservation {
        boundary(operationId)
        val identity = receipt.identity
        require(boundedKey(identity.target))
        if (!access.allowed(scope, operationId, identity)) return CommandHandoffObservation.FORBIDDEN
        if (receipt.state != AsyncInboxState.RECEIVED || !receipt.matchesAsyncInboxResult(identity))
            return CommandHandoffObservation.CONFLICT
        val key = args + mapOf("id" to operationId, "target" to identity.target)
        return uncertain(CommandHandoffObservation.UNKNOWN, reportStoragePause = true) {
            bridge.settleEvidence(activation) {
                // Serialize against claims and terminal evidence. Read the complete plan again after waiting.
                val locked = fetchAll("""
                    SELECT t.query_dispatch->>'state' AS state,
                        t.query_dispatch->>'receiptId' AS known,t.query_dispatch->>'lastFailure' AS failure,
                        t.query_dispatch->>'handoffConflict' AS conflict,
                        (t.query_dispatch->>'attempts')::int AS attempts,
                        $TARGET_BINDING AS binding
                    $PLAN_FROM
                    WHERE t.operation_id=$OP AND t.target_id=:target AND p.namespace=:ns
                      AND p.tenant=:tenant AND p.caller_scope=:caller AND t.query_wire IS NOT NULL
                    FOR UPDATE OF t
                """.trimIndent(), key).singleOrNull() ?: return@settleEvidence CommandHandoffObservation.UNKNOWN
                if (!stillAllowed()) return@settleEvidence CommandHandoffObservation.FORBIDDEN
                val plan = readPlan(operationId)
                if (plan == SenderResultPlanStatus.Expired) return@settleEvidence CommandHandoffObservation.EXPIRED
                val saved = (plan as? SenderResultPlanStatus.Found)?.targets?.singleOrNull {
                    it.target.identity.target == identity.target
                } ?: return@settleEvidence CommandHandoffObservation.UNKNOWN
                if (!stillAllowed()) return@settleEvidence CommandHandoffObservation.FORBIDDEN
                if (saved.target.identity != identity) return@settleEvidence CommandHandoffObservation.CONFLICT
                val known = locked.stringOrNull("known")
                val state = locked.stringOrNull("state")
                val failure = locked.stringOrNull("failure")
                val attempts = locked.intOrNull("attempts")
                if (attempts == null || attempts !in 1..8 ||
                    (state == "HANDED_OFF") != (known != null) ||
                    (known != null && (!outboxUuid.matches(known) ||
                        (saved.terminal != null && saved.terminal.receiptId != known))) ||
                    state !in setOf("HANDED_OFF", "LEASED", "RETRY", "NEEDS_ATTENTION") ||
                    (state == "NEEDS_ATTENTION" && failure !in setOf("DEADLINE_ELAPSED", "ATTEMPTS_EXHAUSTED")))
                    return@settleEvidence CommandHandoffObservation.UNKNOWN
                val original = known ?: saved.terminal?.receiptId
                if (original == receipt.receiptId) return@settleEvidence CommandHandoffObservation.ALREADY_APPLIED
                if (original != null && locked.stringOrNull("conflict") != null)
                    return@settleEvidence CommandHandoffObservation.CONFLICT
                // Preserve any live poll and its original receipt on conflict. A first handoff
                // instead replaces the send token, so its former owner can no longer settle it.
                val next = if (original == null) """
                    jsonb_build_object('state','HANDED_OFF','attempts',CAST(:attempts AS int),'receiptId',CAST(:receipt AS text))
                """ else """
                    t.query_dispatch || jsonb_build_object('handoffConflict',
                        encode(sha256(convert_to(CAST(:receipt AS text),'UTF8')),'hex'))
                """
                val id = mapOf("id" to operationId, "target" to identity.target)
                val params = id + ("receipt" to receipt.receiptId) +
                    (if (original == null) mapOf("attempts" to attempts) else emptyMap())
                val expected = fetchAll("""
                    SELECT ($next)::text AS decision FROM nd_result_target t
                    WHERE t.operation_id=$OP AND t.target_id=:target
                """.trimIndent(), params).single().string("decision")
                val proof = id + ("expected" to expected)
                check(execute("""
                    UPDATE nd_result_target SET query_dispatch=CAST(:expected AS jsonb)
                    WHERE operation_id=$OP AND target_id=:target
                """.trimIndent(), proof) == 1L)
                flushDurableWrites()
                check((readPlan(operationId) as? SenderResultPlanStatus.Found)?.targets?.singleOrNull {
                    it.target.identity.target == identity.target
                } == saved)
                check(fetchAll("""
                    SELECT 1 $PLAN_FROM
                    CROSS JOIN nd_outbox_writer w WHERE w.singleton AND w.writable
                      AND (w.drain_deadline IS NULL OR w.drain_deadline>clock_timestamp())
                      AND s.retention_until>extract(epoch FROM clock_timestamp()) AND NOT s.details_compacted
                      AND t.operation_id=$OP AND t.target_id=:target AND t.query_dispatch=CAST(:expected AS jsonb)
                      AND $TARGET_BINDING=:binding
                """.trimIndent(), proof + ("binding" to locked.string("binding"))).size == 1)
                check(stillAllowed())
                if (original == null) CommandHandoffObservation.APPLIED else CommandHandoffObservation.CONFLICT
            }
        }
    }

    internal suspend fun settlePolled(operationId: String, expected: InboxResultTarget,
        receipt: AsyncInboxReceipt, claim: Map<String, String>): SenderResultReconciliation =
        settle(operationId, expected, receipt, claim)

    private suspend fun settle(operationId: String, expected: InboxResultTarget,
        receipt: AsyncInboxReceipt, claim: Map<String, String>? = null,
        activation: MigrationActivationReceipt? = null,
        stillAllowed: () -> Boolean = { true }): SenderResultReconciliation {
        if (!receipt.matchesAsyncInboxResult(expected.identity)) return SenderResultReconciliation.CONFLICT
        if (receipt.state == AsyncInboxState.RECEIVED) return SenderResultReconciliation.NON_TERMINAL

        return uncertain(SenderResultReconciliation.UNKNOWN, reportStoragePause = true) {
            bridge.settleEvidence(activation) {
                val targetId = expected.identity.target
                val id = mapOf("id" to operationId, "target" to targetId)
                // V030 has no dispatch column. A terminal pushed independently of a
                // worker must also fence an in-flight send before its HTTP reply arrives.
                val dispatch = "(to_jsonb(t)->'query_dispatch')"
                val locked = fetchAll("""
                    SELECT $dispatch->>'receiptId' AS handoff_receipt,
                        to_jsonb(t)->>'query_dispatch' AS previous,
                        CASE WHEN $dispatch->>'state' IN ('LEASED','RETRY','NEEDS_ATTENTION')
                                  AND ($dispatch->>'attempts')::int BETWEEN 1 AND 8
                                  AND $dispatch->>'receiptId' IS NULL
                             THEN jsonb_build_object('state','HANDED_OFF','attempts',$dispatch->'attempts',
                                  'receiptId',CAST(:receipt AS text))::text
                             WHEN $dispatch->>'state'='HANDED_OFF'
                             THEN ($dispatch-'token'-'leaseUntil'-'nextPollAt')::text
                        END AS settled,
                        $TARGET_BINDING AS binding
                    $PLAN_FROM
                    WHERE t.operation_id=$OP AND t.target_id=:target FOR UPDATE OF t
                """.trimIndent(), id + ("receipt" to receipt.receiptId)).singleOrNull()
                    ?: return@settleEvidence SenderResultReconciliation.UNKNOWN
                if (!stillAllowed()) return@settleEvidence SenderResultReconciliation.FORBIDDEN
                val knownReceipt = locked.stringOrNull("handoff_receipt")
                if (knownReceipt != null && receipt.receiptId != knownReceipt)
                    return@settleEvidence SenderResultReconciliation.CONFLICT
                val pollGuard = if (claim == null) "" else """
                      AND EXISTS (SELECT 1 FROM nd_result_target t WHERE operation_id=$OP AND target_id=:target
                        AND query_dispatch->>'state'='HANDED_OFF' AND $QUERY_SETTLEMENT
                        AND query_dispatch->>'receiptId'=:receipt
                        AND (query_dispatch->>'leaseUntil')::bigint>floor(extract(epoch FROM clock_timestamp())*1000)::bigint)
                """.trimIndent()
                val fenced = """
                    EXISTS (SELECT 1 FROM nd_submission WHERE operation_id=$OP
                        AND retention_until>extract(epoch FROM clock_timestamp()) AND NOT details_compacted)
                      AND EXISTS (SELECT 1 FROM nd_outbox_writer WHERE singleton AND writable
                        AND (drain_deadline IS NULL OR drain_deadline>clock_timestamp()))
                      $pollGuard
                """.trimIndent()
                val proof = if (claim == null) id else claim + id + ("receipt" to receipt.receiptId)
                // Take a fresh snapshot after any lock wait; no candidate may win past retention.
                val plan = readPlan(operationId)
                if (!stillAllowed()) return@settleEvidence SenderResultReconciliation.FORBIDDEN
                when (plan) {
                    SenderResultPlanStatus.Expired -> return@settleEvidence SenderResultReconciliation.EXPIRED
                    is SenderResultPlanStatus.Found -> {
                        val saved = plan.targets.firstOrNull { it.target.identity.target == targetId }
                        if (saved?.target != expected) return@settleEvidence SenderResultReconciliation.CONFLICT
                        val terminal = saved.terminal
                        if (terminal != null) {
                            if (terminal == receipt) return@settleEvidence SenderResultReconciliation.ALREADY_APPLIED
                            // A mismatched receipt does not establish provenance for the same terminal fact.
                            if (terminal.receiptId != receipt.receiptId) return@settleEvidence SenderResultReconciliation.CONFLICT
                            val diagnostic = fetchAll("""
                                SELECT to_jsonb(t)->>'terminal_conflict_digest' AS digest,
                                  $CONFLICT_BINDING AS binding,
                                  floor(extract(epoch FROM clock_timestamp())*1000)::bigint AS recorded_at,
                                  jsonb_exists_all(to_jsonb(t),ARRAY['terminal_conflict_digest','terminal_conflict_at_ms']) AS installed
                                $PLAN_FROM JOIN nd_remote_result r USING(operation_id,target_id)
                                WHERE t.operation_id=$OP AND t.target_id=:target
                            """.trimIndent(), id).single()
                            if (diagnostic.stringOrNull("digest") != null)
                                return@settleEvidence SenderResultReconciliation.CONFLICT
                            if (!diagnostic.boolean("installed"))
                                return@settleEvidence SenderResultReconciliation.UNKNOWN
                            val fingerprint = "neton-sender-terminal-conflict-v1:" + Json.encodeToString(receipt)
                            val audit = proof + mapOf("fingerprint" to fingerprint, "recorded" to diagnostic.long("recorded_at"))
                            val recorded = execute("""
                                UPDATE nd_result_target SET
                                  terminal_conflict_digest=encode(sha256(convert_to(:fingerprint,'UTF8')),'hex'),
                                  terminal_conflict_at_ms=CAST(:recorded AS bigint)
                                WHERE operation_id=$OP AND target_id=:target AND terminal_conflict_digest IS NULL
                                  AND $fenced
                            """.trimIndent(), audit)
                            check(recorded == 1L)
                            flushDurableWrites()
                            check(fetchAll("""
                                SELECT 1 $PLAN_FROM JOIN nd_remote_result r USING(operation_id,target_id)
                                WHERE t.operation_id=$OP AND t.target_id=:target
                                  AND t.terminal_conflict_digest=encode(sha256(convert_to(:fingerprint,'UTF8')),'hex')
                                  AND t.terminal_conflict_at_ms=CAST(:recorded AS bigint)
                                  AND $CONFLICT_BINDING=:binding AND $fenced
                            """.trimIndent(), audit + ("binding" to diagnostic.string("binding"))).size == 1)
                            check((readPlan(operationId) as? SenderResultPlanStatus.Found)?.targets
                                ?.singleOrNull { it.target == expected }?.terminal == terminal)
                            check(stillAllowed())
                            return@settleEvidence SenderResultReconciliation.CONFLICT
                        }
                    }
                    else -> return@settleEvidence SenderResultReconciliation.UNKNOWN
                }
                val outcome = proof + mapOf("receipt" to receipt.receiptId, "state" to receipt.state.name,
                    "result" to receipt.result, "rejection" to receipt.rejection)
                val inserted = execute("""
                    INSERT INTO nd_remote_result(operation_id,target_id,receipt_id,result_version,state,result,rejection)
                    SELECT $OP,:target,CAST(CAST(:receipt AS text) AS uuid),1,:state,CAST(:result AS text),CAST(:rejection AS text)
                    WHERE $fenced
                    ON CONFLICT (operation_id,target_id) DO NOTHING
                """.trimIndent(), outcome)
                check(inserted == 1L)
                val previous = locked.stringOrNull("previous")
                val settled = if (claim == null) locked.stringOrNull("settled") ?: previous else previous
                if (settled != previous) {
                    check(execute("""
                        UPDATE nd_result_target SET query_dispatch=CAST(:settled AS jsonb)
                        WHERE operation_id=$OP AND target_id=:target AND query_dispatch=CAST(:previous AS jsonb)
                    """.trimIndent(), id + mapOf("settled" to settled, "previous" to previous)) == 1L)
                }
                flushDurableWrites()
                // A deferred write can invalidate another member without touching this receipt.
                check((readPlan(operationId) as? SenderResultPlanStatus.Found)?.targets
                    ?.singleOrNull { it.target == expected }?.terminal == receipt)
                // AFTER triggers and insert-time waits run after the original WHERE fence.
                // Throw inside the transaction so uncertain() cannot commit a substituted or late fact.
                check(fetchAll("""
                    SELECT 1 $PLAN_FROM JOIN nd_remote_result r USING(operation_id,target_id)
                    WHERE t.operation_id=$OP AND t.target_id=:target AND r.result_version=1
                      AND r.receipt_id=CAST(CAST(:receipt AS text) AS uuid) AND r.state=:state
                      AND r.result IS NOT DISTINCT FROM CAST(:result AS text)
                      AND r.rejection IS NOT DISTINCT FROM CAST(:rejection AS text)
                      AND $TARGET_BINDING=:binding
                      AND to_jsonb(t)->>'query_dispatch' IS NOT DISTINCT FROM CAST(:settled AS text)
                      AND $fenced
                """.trimIndent(), outcome + mapOf("binding" to locked.string("binding"), "settled" to settled)).size == 1)
                check(stillAllowed())
                SenderResultReconciliation.APPLIED
            }
        }
    }

    private suspend fun DbContext.readPlan(id: String): SenderResultPlanStatus {
        val rows = fetchAll("""
            SELECT $PLAN_FIELDS,
              EXISTS (SELECT FROM nd_outbox o WHERE o.operation_id=s.operation_id) AS published,
              (s.details_compacted OR s.retention_until<=extract(epoch FROM statement_timestamp())) AS expired,
              r.receipt_id::text AS receipt_id,r.state,r.result,r.rejection,
              (extract(epoch FROM r.observed_at)*1000)::bigint AS observed,
              to_jsonb(t)->>'terminal_conflict_digest' AS conflict_digest,
              CAST(to_jsonb(t)->>'terminal_conflict_at_ms' AS bigint) AS conflict_at
            FROM nd_submission s LEFT JOIN nd_result_plan p USING (operation_id,namespace,tenant,caller_scope)
            LEFT JOIN nd_result_target t USING (operation_id)
            LEFT JOIN nd_remote_result r USING (operation_id,target_id)
            WHERE s.namespace=:ns AND s.tenant=:tenant AND s.caller_scope=:caller AND s.operation_id=$OP
            ORDER BY t.target_id
            LIMIT 17
        """.trimIndent(), args + ("id" to id))
        if (rows.isEmpty()) return SenderResultPlanStatus.NotFound
        val registered = rows.first().stringOrNull("plan_id") != null
        if (registered == rows.first().boolean("published")) return SenderResultPlanStatus.Unknown
        if (!registered) return SenderResultPlanStatus.NotFound
        if (rows.first().boolean("expired")) return SenderResultPlanStatus.Expired
        if (!validSenderPlan(rows)) return SenderResultPlanStatus.Unknown
        return SenderResultPlanStatus.Found(rows.map { it.observation() })
    }

    private fun Row.observation(): SenderTargetObservation {
        val identity = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.caller, string("target_id"),
            string("message_id"), string("invocation_id"), string("request_digest"))
        val terminal = stringOrNull("receipt_id")?.let {
            AsyncInboxReceipt(identity, it, AsyncInboxState.valueOf(string("state")),
                stringOrNull("result"), stringOrNull("rejection"))
        }
        val conflict = stringOrNull("conflict_digest")?.let { SenderTerminalConflict(it, long("conflict_at")) }
        return SenderTargetObservation(InboxResultTarget(identity, long("accept_until")), terminal, longOrNull("observed"), conflict)
    }

    private suspend fun boundary(id: String) {
        require(outboxUuid.matches(id))
        check(!db.inTransaction()) { "Sender result observation cannot join an outer transaction" }
    }

    private fun boundedKey(value: String) = value.isNotBlank() && value.length <= 128 && '\u0000' !in value &&
        value.encodeToByteArray(throwOnInvalidSequence = true).size <= 128

    private suspend fun <T> uncertain(fallback: T, reportStoragePause: Boolean = false, block: suspend () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        if (reportStoragePause && failure is DurableStoragePaused) throw failure
        fallback
    }

    private companion object {
        // New targets have no evidence. Attaching a CALLBACK must preserve any earlier observations.
        const val EVIDENCE = """
            CASE WHEN r.operation_id IS NOT NULL OR to_jsonb(t)->>'terminal_conflict_digest' IS NOT NULL
                OR to_jsonb(t)->>'terminal_conflict_at_ms' IS NOT NULL
            THEN encode(sha256(convert_to(jsonb_build_array(r,to_jsonb(t)->>'terminal_conflict_digest',
                to_jsonb(t)->>'terminal_conflict_at_ms')::text,'UTF8')),'hex') END
        """
        const val SCOPE = "namespace=:ns AND tenant=:tenant AND caller_scope=:caller"
        const val OP = "CAST(CAST(:id AS text) AS uuid)"
        const val DIGEST = "'v1:sha256:' || encode(sha256(convert_to(:input,'UTF8')),'hex')"
    }
}

private fun senderPlanInput(profile: String, invocation: String, retention: Long,
    targets: List<InboxResultTarget>, wires: Map<String, String>): String =
    JsonArray(listOf(JsonPrimitive(profile), JsonPrimitive(invocation), JsonPrimitive(retention)) +
        targets.map { (id, deadline) ->
            JsonArray(listOf(JsonPrimitive(id.target), JsonPrimitive(id.messageId), JsonPrimitive(id.requestDigest),
                JsonPrimitive(deadline)) + listOfNotNull(wires[id.target]?.let(::JsonPrimitive)))
        }).toString()

// Receiver deduplication excludes the invocation, even after ownership transfer.
private const val UNIQUE_SENDER_MESSAGE = """
    NOT EXISTS (
        SELECT FROM nd_result_plan other_plan JOIN nd_result_target other_target USING(operation_id)
        WHERE other_plan.namespace=p.namespace AND other_plan.tenant=p.tenant
          AND other_plan.caller_scope=p.caller_scope AND other_plan.operation_id<>p.operation_id
          AND other_target.target_id=t.target_id AND other_target.message_id=t.message_id
    )
"""

internal const val PLAN_FIELDS = """
    p.operation_id::text AS plan_id,p.namespace,p.tenant,p.caller_scope,p.invocation_id,
    s.retention_until,s.request_digest AS plan_digest,t.target_id,t.message_id,t.request_digest,t.accept_until,
    to_jsonb(t)->>'query_wire' AS stored_wire,
    to_jsonb(p)->>'callback_local_effect' IS NOT NULL AS local_callback,
    ($UNIQUE_SENDER_MESSAGE AND NOT s.details_compacted
      AND (to_jsonb(t)->>'terminal_conflict_digest' IS NULL OR r.receipt_id IS NOT NULL)
      AND (r.receipt_id IS NULL OR to_jsonb(t)->'query_dispatch'->>'receiptId' IS NULL
        OR to_jsonb(t)->'query_dispatch'->>'receiptId'=r.receipt_id::text)) AS evidence_intact
"""
private const val PLAN_FROM = """
    FROM nd_submission s JOIN (
        SELECT plan.* FROM nd_result_plan plan
        WHERE NOT EXISTS (SELECT FROM nd_outbox event WHERE event.operation_id=plan.operation_id)
    ) p USING (operation_id,namespace,tenant,caller_scope)
    LEFT JOIN nd_result_target t USING (operation_id)
"""

private const val TARGET_BINDING = """
    encode(sha256(convert_to(jsonb_build_array(s,p,to_jsonb(t)-'query_dispatch')::text,'UTF8')),'hex')
"""

// Only the two diagnostic fields may change; preserve the dispatch and the original observation.
private const val CONFLICT_BINDING = """
    encode(sha256(convert_to(jsonb_build_array(s,p,to_jsonb(t)-'terminal_conflict_digest'-'terminal_conflict_at_ms',r)::text,'UTF8')),'hex')
"""

internal suspend fun DbContext.hasCompleteSenderPlan(id: String): Boolean =
    validSenderPlan(fetchAll("""
        SELECT $PLAN_FIELDS $PLAN_FROM
        LEFT JOIN nd_remote_result r USING (operation_id,target_id)
        WHERE p.operation_id=CAST(CAST(:id AS text) AS uuid) LIMIT 17
    """.trimIndent(), mapOf("id" to id)))

// Hash only values from the original snapshot. CALLBACK wires are attached after registration.
internal suspend fun DbContext.validSenderPlan(rows: List<Row>): Boolean {
    if (rows.size !in 1..16 || rows.first().stringOrNull("target_id") == null) return false
    val plan = rows.first()
    val invocation = plan.string("invocation_id")
    val retention = plan.long("retention_until")
    val wires = mutableMapOf<String, String>()
    var mode: String? = null
    val targets = rows.map { row ->
        val identity = DeliveryIdentity(1, plan.string("namespace"), plan.string("tenant"), plan.string("caller_scope"),
            row.string("target_id"), row.string("message_id"), invocation, row.string("request_digest"))
        val deadline = row.long("accept_until")
        if (deadline > retention || !row.boolean("evidence_intact")) return false
        val wire = row.stringOrNull("stored_wire")
        val command = if (wire == null) null else try {
            Json.decodeFromString<DurableCommand>(wire)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val current = command?.replyMode ?: "UNATTACHED"
        if (row.boolean("local_callback") && current != "CALLBACK") return false
        if (mode != null && mode != current) return false
        mode = current
        if (command != null) {
            if (command.identity != identity || command.acceptUntil != deadline) return false
            if (command.replyMode == "QUERY") wires[identity.target] = checkNotNull(wire)
            else if (command.callbackOperationId != plan.string("plan_id") ||
                callbackCommandDigest(command) != identity.requestDigest) return false
        }
        InboxResultTarget(identity, deadline)
    }.sortedBy { it.identity.target }
    val profiles = if (wires.isEmpty()) listOf("neton-sender-query-v1")
        else listOf("neton-query-intent-v1", "neton-query-intent-local-v1")
    return profiles.any { profile ->
        val input = senderPlanInput(profile, invocation, retention, targets, wires)
        fetchAll("SELECT 1 WHERE $OUTBOX_SUBMISSION_DIGEST = :expected",
            mapOf("input" to input, "expected" to plan.string("plan_digest"))).isNotEmpty()
    }
}

private val rejectionCode = Regex("[A-Z][A-Z0-9_]{0,63}")

internal fun AsyncInboxReceipt.matchesAsyncInboxResult(expected: DeliveryIdentity): Boolean =
    identity == expected && outboxUuid.matches(receiptId) && when (state) {
        AsyncInboxState.RECEIVED -> result == null && rejection == null
        AsyncInboxState.SUCCEEDED -> rejection == null && result?.let { value ->
            value.length <= 8_192 && '\u0000' !in value &&
                runCatching { value.encodeToByteArray(throwOnInvalidSequence = true).size <= 8_192 }.getOrDefault(false)
        } == true
        AsyncInboxState.FAILED -> result == null && rejection?.matches(rejectionCode) == true
    }

package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.adapter.sqlx.isPostgresResultPoolRejected
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import kotlin.random.Random
import kotlin.time.TimeSource

/** Admission is paused. Roll back the owner transaction; do not acknowledge a terminal. */
class ResultOutboxUnavailable : IllegalStateException("Durable RESULT queue unavailable")

// Membership is immutable. Check the actual charge after statement triggers, without
// acquiring the pool admission lock or requiring V057 on legacy writers.
internal suspend fun DbContext.resultChargesMatch(scope: InboxScope, receiptIds: String, released: Boolean): Boolean {
    val schema = fetchAll("""
        SELECT to_regclass('public.nd_async_result_pool_member') IS NOT NULL AS members,
               to_regclass('public.nd_async_result_pool_charge') IS NOT NULL AS charges,
               to_regclass('public.nd_async_result_pool') IS NOT NULL AS pools
    """.trimIndent()).single()
    if (!schema.boolean("members")) return !schema.boolean("charges") && !schema.boolean("pools")
    if (!schema.boolean("charges") || !schema.boolean("pools")) return false
    return fetchAll("""
        SELECT NOT EXISTS (
            SELECT 1 FROM unnest(string_to_array(:ids,',')::uuid[]) AS r(id)
            LEFT JOIN public.nd_async_result_pool_charge c ON c.receipt_id=r.id
            WHERE c.pool_id IS DISTINCT FROM CASE WHEN NOT :released THEN
                (SELECT pool_id FROM public.nd_async_result_pool_member WHERE $inboxWhere) END
        ) AS valid
    """.trimIndent(), scope.params() + mapOf("ids" to receiptIds, "released" to released)).single().boolean("valid")
}

@OptIn(InternalNetonApi::class)
internal suspend fun <T> resultPoolAdmission(block: suspend () -> T): T = try {
    block()
} catch (failure: Exception) {
    if (failure.isPostgresResultPoolRejected()) throw ResultOutboxUnavailable()
    throw failure
}

@Serializable
enum class ResultDeliveryState { PENDING, LEASED, CONFIRMED, NEEDS_ATTENTION }

@Serializable
enum class ResultDeliveryFailure { UNCONFIRMED, ATTEMPTS_EXHAUSTED, DEADLINE_ELAPSED, INVALID_ENVELOPE }

/** Delivery metadata only: no payload, credentials, or worker ownership. */
@Serializable
data class ResultDeliveryStatus(val state: ResultDeliveryState, val attempts: Int, val sendUntil: Long,
    val lastFailure: ResultDeliveryFailure? = null)

@Serializable
data class ResultEvidenceCommand(val receiptId: String, val commandId: String, val expectedAttempts: Int, val reasonCode: String)

/** One accepted decision per original RESULT. The trusted actor is not taken from the command body. */
@Serializable
data class ResultEvidenceAudit(val auditId: String, val command: ResultEvidenceCommand, val actor: String,
    val operationId: String, val decidedAtEpochMillis: Long)

private fun validEvidenceKey(receiptId: String, commandId: String, actor: String) =
    outboxUuid.matches(receiptId) && listOf(actor, commandId).all { it.length in 1..128 && '\u0000' !in it }

private fun validEvidenceFields(command: ResultEvidenceCommand, actor: String) =
    validEvidenceKey(command.receiptId, command.commandId, actor) && command.expectedAttempts in 0..8 &&
        command.reasonCode.matches(Regex("[A-Z][A-Z0-9_]{0,63}"))

internal suspend fun lookupKeyedResultDecision(receiptId: String, commandId: String, actor: String,
    readAuthorized: suspend () -> AuthorityLookup<ResultEvidenceAudit>): AuthorityLookup<ResultEvidenceAudit> {
    require(validEvidenceKey(receiptId, commandId, actor))
    // Match only after the post-read authorization check, including on conflict.
    val result = readAuthorized()
    if (result !is AuthorityLookup.Found) return result
    val audit = result.value
    if (audit.command.commandId != commandId) return AuthorityLookup.NotFound
    if (audit.actor != actor) throw CommandIdentityConflict()
    return result
}

internal suspend fun lookupExactResultDecision(command: ResultEvidenceCommand, actor: String,
    readKey: suspend () -> AuthorityLookup<ResultEvidenceAudit>): AuthorityLookup<ResultEvidenceAudit> {
    require(validEvidenceFields(command, actor))
    val result = readKey()
    if (result is AuthorityLookup.Found && result.value.command != command) throw CommandIdentityConflict()
    return result
}

/**
 * A single committed snapshot of the bounded scope. Lease counts describe stored states.
 * Backlog age starts at the earliest canonical Inbox acceptance among unconfirmed RESULTs;
 * it includes business processing time and is null when there is no such RESULT.
 * Awaiting-result counts the canonical Inbox entries considered by reserved admission before they
 * have a terminal receipt and a RESULT to send. Alias receipts do not take another slot.
 */
@Serializable
data class ResultDeliverySummary(val pending: Long, val leased: Long, val confirmed: Long, val needsAttention: Long,
    val oldestUnconfirmedAgeMillis: Long? = null, val awaitingResult: Long = 0)

/**
 * Opt-in bounded local RESULT queue. Resolve the sender operation ID and send window from trusted,
 * durable command routing, not an arbitrary URL. Pending and unresolved records are never dropped
 * to regain space. The host owns the worker lifecycle and operational handling of exhausted rows.
 */
class PostgresResultOutbox(private val db: DbContext, private val scope: InboxScope) {
    init { require(db.dialect is PostgresDialect) }

    private val args = scope.params()

    /**
     * Bind one dedicated Async Inbox scope to a trusted sender operation and deadline.
     * Apply V044, V045 and V048 on every writer and standby before enabling this sink.
     * New canonical acceptances reserve capacity and pin the RESULT binding.
     * If Neton HTTP trace context is enabled, the canonical receipt records its first trace (V037 required).
     * Drain legacy pending work before enabling this sink; unbound receipts cannot be implicitly rebound.
     */
    fun reservedTerminalSink(operationId: String, sendUntil: Long): AsyncInboxTerminalSink =
        ReservedTerminalSink(operationId, sendUntil, null)

    /**
     * Same bound RESULT contract, with a V057 charge across the configured writer-local pool.
     * The host supplies a deployment-pinned [poolId]; callers cannot select a pool per request.
     * Provision this scope before accepting new keys. Confirmation releases the outstanding charge,
     * not the retained RESULT row or the original Inbox identity.
     */
    fun pooledTerminalSink(operationId: String, sendUntil: Long, poolId: String): AsyncInboxTerminalSink {
        require(poolId.isNotBlank() && '\u0000' !in poolId &&
            poolId.encodeToByteArray(throwOnInvalidSequence = true).size <= 128)
        return ReservedTerminalSink(operationId, sendUntil, poolId)
    }

    internal inner class ReservedTerminalSink(private val operationId: String,
        private val sendUntil: Long, val poolId: String?) : AsyncInboxTerminalSink {
        init { require(outboxUuid.matches(operationId) && sendUntil in 1..253_402_300_799L) }

        fun requireOwner(ownerDb: DbContext, ownerScope: InboxScope) {
            require(ownerDb === db && ownerScope == scope) { "RESULT sink must share its Inbox database and scope" }
        }

        fun initialBinding(): Map<String, Any> = mapOf("operation" to operationId, "result_deadline" to sendUntil)

        suspend fun requirePool(transaction: DbContext) {
            check(transaction === db)
            if (!transaction.fetchAll("""
                SELECT current_setting('session_replication_role') <> 'replica'
                    AND to_regclass('public.nd_async_result_pool_member') IS NOT NULL
                    AND to_regclass('public.nd_async_result_pool_charge') IS NOT NULL
                    AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('public.nd_async_inbox')
                        AND tgname='nd_async_inbox_pool_accept' AND tgenabled IN ('O','A') AND tgtype=5
                        AND NOT tgisinternal AND tgqual IS NULL
                        AND tgfoid=to_regprocedure('public.nd_async_inbox_pool_accept()'))
                    AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('public.nd_async_result_outbox')
                        AND tgname='nd_guard_async_result_pool_materialization' AND tgenabled IN ('O','A') AND tgtype=23
                        AND NOT tgisinternal AND tgqual IS NULL
                        AND tgfoid=to_regprocedure('public.nd_guard_async_result_pool_materialization()'))
                    AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('public.nd_async_result_outbox')
                        AND tgname='nd_release_confirmed_async_result_pool_charge' AND tgenabled IN ('O','A') AND tgtype=17
                        AND NOT tgisinternal AND tgqual IS NOT NULL AND $resultReleaseColumn
                        AND tgfoid=to_regprocedure('public.nd_release_confirmed_async_result_pool_charge()'))
                    AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('public.nd_async_result_pool_charge')
                        AND tgname='nd_guard_async_result_pool_charge' AND tgenabled IN ('O','A') AND tgtype=15
                        AND NOT tgisinternal AND tgqual IS NULL
                        AND tgfoid=to_regprocedure('public.nd_async_result_pool_charge_guard()')) AS installed
            """.trimIndent()).single().boolean("installed") || !transaction.fetchAll("""
                SELECT 1 FROM public.nd_async_result_pool_member WHERE $inboxWhere AND pool_id=:pool
            """.trimIndent(), args + ("pool" to checkNotNull(poolId))).any()) throw ResultOutboxUnavailable()
        }

        suspend fun reserve(transaction: DbContext, receiptId: String, acceptUntil: Long) {
            require(acceptUntil <= sendUntil) { "Inbox acceptance cannot outlive its RESULT deadline" }
            val schema = transaction.fetchAll("""
                SELECT $resultReservationFence AS installed,
                       to_regclass('public.nd_result_pool_move') IS NOT NULL AS transferable
            """.trimIndent()).single()
            if (!schema.boolean("installed")) throw ResultOutboxUnavailable()
            reserveAccepted(transaction, receiptId, acceptUntil)
            val binding = args + mapOf("operation" to operationId, "deadline" to sendUntil, "receipt" to receiptId)
            if (poolId == null && transaction.execute("""
                UPDATE nd_async_inbox SET result_operation_id=CAST(:operation AS uuid),result_send_until=:deadline
                WHERE $inboxWhere AND receipt_id=CAST(:receipt AS uuid) AND result_operation_id IS NULL
            """.trimIndent(), binding) != 1L) throw ResultOutboxUnavailable()

            // An AFTER INSERT trigger can run without actually inserting the charge.
            // Verify only fresh canonical accepts; replays keep their original binding.
            val originalQuota = if (!schema.boolean("transferable")) "" else """
                AND NOT EXISTS (SELECT FROM public.nd_result_pool_move m
                    WHERE m.pool_id=p.pool_id AND m.outstanding_limit<>p.outstanding_limit)
            """
            val charge = if (poolId == null) "" else """
                AND EXISTS (SELECT 1 FROM public.nd_async_result_pool_charge c
                    JOIN public.nd_async_result_pool p USING (pool_id)
                    WHERE c.receipt_id=i.receipt_id AND c.pool_id=:pool
                      $originalQuota
                      AND (SELECT count(*) FROM public.nd_async_result_pool_charge WHERE pool_id=:pool)
                          <=p.outstanding_limit)
            """
            val params = if (poolId == null) binding else binding + ("pool" to poolId)
            val quota = if (poolId == null) "" else
                ",(SELECT outstanding_limit FROM public.nd_async_result_pool WHERE pool_id=:pool) AS pool_limit"
            val stored = transaction.fetchAll("""
                SELECT accept_until>extract(epoch FROM clock_timestamp()) AS live $quota
                FROM nd_async_inbox i WHERE $inboxWhere AND receipt_id=CAST(:receipt AS uuid)
                  AND $awaitingResultPredicate AND accept_until=:accept
                  AND result_operation_id=CAST(:operation AS uuid) AND result_send_until=:deadline
                  $charge
            """.trimIndent(), params + ("accept" to acceptUntil)).singleOrNull() ?: throw ResultOutboxUnavailable()
            if (!stored.boolean("live")) throw DeliveryExpired()
            if (poolId != null) transaction.pinResultPool(scope, poolId, stored.int("pool_limit"))
        }

        override suspend fun enqueue(transaction: DbContext, receipt: AsyncInboxReceipt) {
            check(transaction === db)
            db.requireInboxTerminal(scope, receipt)
            db.joinedMutation {
                val binding = fetchAll("""
                    SELECT result_operation_id::text AS operation,result_send_until AS deadline FROM nd_async_inbox
                    WHERE $inboxWhere AND receipt_id=CAST(:receipt AS uuid) AND result_operation_id IS NOT NULL
                """.trimIndent(), args + ("receipt" to receipt.receiptId)).singleOrNull() ?: throw ResultOutboxUnavailable()
                enqueueTerminal(SenderResultPush(binding.string("operation"), receipt), binding.long("deadline"))
            }
        }
    }

    /** Called after inserting a canonical Inbox row, while both the record and its reservation are uncommitted. */
    internal suspend fun reserveAccepted(transaction: DbContext, receiptId: String, acceptUntil: Long) {
        check(transaction === db && db.inTransaction()) { "RESULT reservation needs its Inbox transaction" }
        db.awaitEnqueueGate()
        checkReservation(receiptId, acceptUntil)
        // The gate excludes other writers, not later JOINs or deferred triggers in
        // this transaction. A pending receipt must still own an unused slot at exit.
        db.atAsyncInboxExit(scope) { checkReservation(receiptId, acceptUntil) }
    }

    private suspend fun checkReservation(receiptId: String, acceptUntil: Long) {
        val row = db.fetchAll("""
            SELECT :deadline>extract(epoch FROM clock_timestamp()) AS live, capacity.fits,
                   NOT EXISTS (SELECT FROM nd_async_result_outbox WHERE receipt_id=CAST(:receipt AS uuid)) AS unused
            FROM (${resultScopeCapacity(pooled = false)}) capacity
        """.trimIndent(), args + mapOf("deadline" to acceptUntil, "receipt" to receiptId)).single()
        if (!row.boolean("live")) throw DeliveryExpired()
        if (!row.boolean("fits") || !row.boolean("unused")) throw ResultOutboxUnavailable()
    }

    /** After owner admission a failed enqueue aborts the Inbox transaction even if the sink catches it. */
    suspend fun enqueue(transaction: DbContext, push: SenderResultPush, sendUntil: Long) {
        check(transaction === db) { "RESULT needs its bound owner transaction" }
        db.requireInboxTerminal(scope, push.receipt)
        db.joinedMutation { enqueueTerminal(push, sendUntil) }
    }

    private suspend fun enqueueTerminal(push: SenderResultPush, sendUntil: Long) {
        val receipt = push.receipt
        val id = receipt.identity
        require(outboxUuid.matches(push.operationId) && id.protocolVersion == 1 &&
            InboxScope(id.namespace, id.tenant, id.source, id.target) == scope &&
            receipt.state != AsyncInboxState.RECEIVED && receipt.matchesAsyncInboxResult(id) &&
            sendUntil in 1..253_402_300_799L)
        db.awaitEnqueueGate()
        val binding = args + mapOf("receipt" to receipt.receiptId, "wire" to Json.encodeToString(push), "deadline" to sendUntil)
        val scheduled = resultPoolAdmission { db.fetchAll("""
            INSERT INTO nd_async_result_outbox(receipt_id,namespace,tenant,source_id,target_id,wire,send_until,next_attempt_at)
            SELECT CAST(:receipt AS uuid),:ns,:tenant,:src,:dst,:wire,:deadline,statement_timestamp()
            WHERE (SELECT count(*) FROM nd_async_result_outbox WHERE $inboxWhere) < $resultQueueLimit
              AND (SELECT count(*) FROM nd_async_result_outbox WHERE $inboxWhere AND state<>'CONFIRMED') < $resultOutstandingLimit
            RETURNING statement_timestamp()::text AS scheduled
        """.trimIndent(), binding).singleOrNull()?.string("scheduled") } ?: throw ResultOutboxUnavailable()
        db.verifyResultAtInboxExit(scope, receipt) {
            val saved = db.fetchAll("""
                SELECT 1 FROM nd_async_result_outbox o WHERE $inboxWhere AND receipt_id=CAST(:receipt AS uuid)
                  AND wire=:wire AND send_until=:deadline AND state='PENDING' AND attempts=0
                  AND next_attempt_at=CAST(:scheduled AS timestamptz)
                  AND lease_token IS NULL AND lease_until IS NULL AND (to_jsonb(o)->>'last_failure') IS NULL
            """.trimIndent(), binding + ("scheduled" to scheduled))
            if (saved.size != 1 || !db.resultChargesMatch(scope, receipt.receiptId, released = false))
                throw ResultOutboxUnavailable()
        }
    }

    /**
     * Read a receipt on this authorized scope's selected writer. The host must authorize the
     * operator and select the writer before calling. A fenced writer throws [InboxUnavailable].
     */
    suspend fun status(receiptId: String): ResultDeliveryStatus? = statusAt(receiptId, null)

    /** Observe only; never deliver or reschedule a RESULT from a waiter. */
    suspend fun awaitDelivery(receiptId: String, waitMillis: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<ResultDeliveryStatus> {
        require(outboxUuid.matches(receiptId))
        db.requireStandaloneInbox()
        return pollResultDelivery(waitMillis) {
            authorizedAuthorityRead(authorize) {
                status(receiptId)?.let { AuthorityLookup.Found(it) } ?: AuthorityLookup.NotFound
            }
        }
    }

    internal suspend fun statusAt(receiptId: String, proof: MigrationActivationReceipt?): ResultDeliveryStatus? {
        require(outboxUuid.matches(receiptId))
        return db.inboxTransaction(scope, InboxProfile.ASYNC, proof) {
            recoveryRow(receiptId, lock = false, optionalAudit = true)?.let {
                val state = ResultDeliveryState.valueOf(it.string("state"))
                // Damaged work remains visible for diagnosis, but cannot prove confirmation.
                if (state == ResultDeliveryState.CONFIRMED && it.checkedAudit() == null &&
                    (it.stringOrNull("last_failure") != null || it.readStoredResult(bound = true) == null))
                    throw InboxUnavailable()
                ResultDeliveryStatus(state, it.int("attempts"), it.long("send_until"),
                    it.stringOrNull("last_failure")?.let(ResultDeliveryFailure::valueOf))
            }
        }
    }

    /** V047. Read only; no sender contact, settlement, or replay. Authorize audit access for this scope. */
    suspend fun lookupEvidenceAudit(receiptId: String, authorize: suspend () -> Boolean): AuthorityLookup<ResultEvidenceAudit> {
        require(outboxUuid.matches(receiptId))
        db.requireStandaloneInbox()
        return authorizedAuditRead(authorize) {
            evidenceAuditAt(receiptId, null)?.let { AuthorityLookup.Found(it) } ?: AuthorityLookup.NotFound
        }
    }

    /** Recover a lost reply by target and command ID without reconstructing the original arguments. */
    suspend fun lookupEvidenceDecision(receiptId: String, commandId: String, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<ResultEvidenceAudit> =
        lookupKeyedResultDecision(receiptId, commandId, actor) { lookupEvidenceAudit(receiptId, authorize) }

    /** Recover a lost reply with the original request and authenticated actor, without contacting the sender. */
    suspend fun lookupEvidenceDecision(command: ResultEvidenceCommand, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<ResultEvidenceAudit> =
        lookupExactResultDecision(command, actor) {
            lookupEvidenceDecision(command.receiptId, command.commandId, actor, authorize)
        }

    internal suspend fun evidenceAuditAt(receiptId: String, proof: MigrationActivationReceipt?): ResultEvidenceAudit? =
        db.inboxTransaction(scope, InboxProfile.ASYNC, proof) {
            recoveryRow(receiptId, lock = false)?.checkedAudit()
        }

    private fun Row.checkedAudit(): ResultEvidenceAudit? {
        val raw = stringOrNull("recovery_audit") ?: return null
        val audit = try {
            Json.decodeFromString<ResultEvidenceAudit>(raw)
        } catch (_: IllegalArgumentException) {
            throw InboxUnavailable()
        }
        val command = audit.command
        if (string("state") != "CONFIRMED" || stringOrNull("last_failure") != null ||
            command.receiptId != string("id") || command.expectedAttempts != int("attempts") ||
            !outboxUuid.matches(audit.auditId) || audit.decidedAtEpochMillis <= 0 ||
            !validEvidenceFields(command, audit.actor) || readStoredResult(bound = true)?.operationId != audit.operationId)
            throw InboxUnavailable()
        return audit
    }

    /** The host must authorize the scope and select its writer. Fenced writers never report zero backlog. */
    suspend fun summary(): ResultDeliverySummary = summaryAt(null)

    internal suspend fun summaryAt(proof: MigrationActivationReceipt?): ResultDeliverySummary {
        return db.inboxTransaction(scope, InboxProfile.ASYNC, proof) {
            val row = fetchAll("""
                SELECT count(*) FILTER (WHERE state='PENDING') AS pending,
                       count(*) FILTER (WHERE state='LEASED') AS leased,
                       count(*) FILTER (WHERE state='CONFIRMED') AS confirmed,
                       count(*) FILTER (WHERE state='NEEDS_ATTENTION') AS attention,
                       CASE WHEN min(input.received_at) IS NOT NULL THEN
                           greatest(0,floor(extract(epoch FROM statement_timestamp()-min(input.received_at))*1000))::bigint
                       END AS oldest_unconfirmed_age,
                       (SELECT count(*) FROM nd_async_inbox WHERE $inboxWhere AND $awaitingResultPredicate)
                         AS awaiting_result,
                       EXISTS (SELECT FROM nd_async_inbox i WHERE $inboxWhere AND $boundTerminal
                           AND NOT EXISTS (SELECT FROM nd_async_result_outbox d WHERE d.receipt_id=i.receipt_id
                               AND d.namespace=i.namespace AND d.tenant=i.tenant
                               AND d.source_id=i.source_id AND d.target_id=i.target_id)) AS missing_result
                FROM nd_async_result_outbox q
                LEFT JOIN LATERAL (
                    SELECT i.received_at FROM nd_async_inbox i
                    WHERE q.state<>'CONFIRMED' AND i.receipt_id=q.receipt_id
                ) input ON true
                WHERE $inboxWhere
            """.trimIndent(), args).single()
            if (row.boolean("missing_result")) throw InboxUnavailable()
            ResultDeliverySummary(row.long("pending"), row.long("leased"), row.long("confirmed"), row.long("attention"),
                row.longOrNull("oldest_unconfirmed_age"), row.long("awaiting_result"))
        }
    }

    /**
     * Confirm an attempted or exhausted, intact RESULT only against the original sender's independently read
     * durable proof (V047). [readTrusted] must not push or settle anything, and runs outside SQL.
     * [authorize] must be bounded and side-effect-free; it is also checked after waits and before commit.
     * No proof or a stale command returns null; a committed replay returns its original audit.
     */
    suspend fun reconcileEvidence(command: ResultEvidenceCommand, actor: String, authorize: suspend () -> Boolean,
        readTrusted: suspend (SenderResultProofRequest) -> SenderResultPushAck?): ResultEvidenceAudit? =
        reconcileEvidenceAt(command, actor, authorize, readTrusted, null)

    internal suspend fun reconcileEvidenceAt(command: ResultEvidenceCommand, actor: String, authorize: suspend () -> Boolean,
        readTrusted: suspend (SenderResultProofRequest) -> SenderResultPushAck?,
        resolver: MigrationAuthorityResolver?): ResultEvidenceAudit? {
        require(validEvidenceFields(command, actor))
        db.requireStandaloneInbox()
        suspend fun requireAccess() { if (!authorize()) throw CommandDenied() }
        suspend fun activation(): MigrationActivationReceipt? {
            if (resolver == null) return null
            val proof = resolver.resolve()
            requireAccess()
            currentCoroutineContext().ensureActive()
            return proof ?: throw InboxUnavailable()
        }
        fun Row.replay(): ResultEvidenceAudit? {
            val audit = checkedAudit()
            if (resolver != null && audit?.command?.commandId == command.commandId &&
                (audit.actor != actor || audit.command != command)) throw CommandIdentityConflict()
            return audit?.takeIf { it.actor == actor && it.command == command }
        }
        fun Row.candidate(): Boolean {
            if (int("attempts") != command.expectedAttempts || stringOrNull("last_failure") == "INVALID_ENVELOPE")
                return false
            return when (string("state")) {
                "NEEDS_ATTENTION" -> true
                "PENDING", "LEASED" -> command.expectedAttempts > 0
                else -> false
            }
        }
        requireAccess()
        val writer = activation()
        val initial = db.inboxTransaction(scope, InboxProfile.ASYNC, writer) {
            val row = recoveryRow(command.receiptId, lock = false)
            if (writer != null) inboxAuthorityAdmission(scope, InboxProfile.ASYNC, writer)
            requireAccess()
            row
        }
        requireAccess()
        if (initial == null) return null
        if (initial.stringOrNull("recovery_audit") != null) return initial.replay()
        if (!initial.candidate()) return null
        val original = initial.readStoredResult(bound = true) ?: return null
        fun Row.sameDelivery(): Boolean =
            string("wire") == initial.string("wire") && long("send_until") == initial.long("send_until") &&
                string("input_digest") == initial.string("input_digest") &&
                stringOrNull("bound_operation") == initial.stringOrNull("bound_operation") &&
                longOrNull("bound_deadline") == initial.longOrNull("bound_deadline") &&
                stringOrNull("receiver_trace_id") == initial.stringOrNull("receiver_trace_id") &&
                stringOrNull("receiver_parent_span_id") == initial.stringOrNull("receiver_parent_span_id") &&
                readStoredResult(true) == original
        val proof = SenderResultProofRequest(original.operationId, original.receipt.identity, command.receiptId)
        val evidence = withTimeoutOrNull(5_000) { readTrusted(proof) }
        requireAccess()
        val matched = evidence == SenderResultPushAck(1, original)
        // A second activation for the same logical scope cannot inherit the first proof.
        if (writer != null && activation() != writer) throw InboxUnavailable()
        val result = db.inboxTransaction(scope, InboxProfile.ASYNC, writer) {
            // Even an unavailable proof may have raced a committed command or a cutover.
            // Re-admit before answering, but only take write locks for valid evidence.
            val row = recoveryRow(command.receiptId, lock = matched)
            if (writer != null) inboxAuthorityAdmission(scope, InboxProfile.ASYNC, writer)
            requireAccess()
            if (row == null) return@inboxTransaction null
            if (row.stringOrNull("recovery_audit") != null) return@inboxTransaction row.replay()
            if (!matched || !row.candidate() || !row.sameDelivery()) return@inboxTransaction null
            if (!resultChargesMatch(scope, command.receiptId, released = false)) throw InboxUnavailable()
            val clock = fetchAll("""
                SELECT gen_random_uuid()::text AS id,
                    floor(extract(epoch FROM clock_timestamp())*1000)::bigint AS millis
            """.trimIndent()).single()
            val audit = ResultEvidenceAudit(clock.string("id"), command, actor, proof.operationId, clock.long("millis"))
            val changed = execute("""
                UPDATE nd_async_result_outbox SET state='CONFIRMED',last_failure=NULL,lease_token=NULL,lease_until=NULL,
                    recovery_audit=CAST(:audit AS jsonb)
                WHERE $inboxWhere AND receipt_id=CAST(:id AS uuid) AND state=:state AND attempts=:attempts
                  AND recovery_audit IS NULL
            """.trimIndent(), args + mapOf("id" to command.receiptId, "state" to row.string("state"),
                "attempts" to command.expectedAttempts, "audit" to Json.encodeToString(audit)))
            if (changed != 1L) throw InboxUnavailable()
            requireDurableCommit()
            flushDurableWrites()
            // Audit and pool release must describe the same decision even after trigger execution.
            val saved = recoveryRow(command.receiptId, lock = false) ?: throw InboxUnavailable()
            if (saved.checkedAudit() != audit || !saved.sameDelivery() ||
                saved.string("scheduled") != row.string("scheduled")) throw InboxUnavailable()
            if (!resultChargesMatch(scope, command.receiptId, released = true)) throw InboxUnavailable()
            // Deferred audit or release triggers may have fenced this writer during settlement.
            if (writer == null) inboxAdmission(scope, InboxProfile.ASYNC)
            else inboxAuthorityAdmission(scope, InboxProfile.ASYNC, writer)
            requireAccess()
            audit
        }
        requireAccess()
        return result
    }

    // The immutable inbound scope snapshot pins only decisions already made before
    // cutover. New decisions on this writer remain legal and join the next snapshot.
    private val inboundScope = """
        FROM nd_result_pool_move_scope s JOIN nd_result_pool_move m USING (resource_id)
        CROSS JOIN LATERAL jsonb_array_elements(m.snapshot->'scopes') AS x(doc)
        WHERE $inboxWhere AND m.standby AND doc->'scope'->>'namespace'=s.namespace
          AND doc->'scope'->>'tenant'=s.tenant AND doc->'scope'->>'source'=s.source_id
          AND doc->'scope'->>'target'=s.target_id
    """

    internal suspend fun snapshotAudits(): Map<String, String> {
        check(db.inTransaction())
        val current = linkedMapOf<String, String>()
        val installed = db.fetchAll("""
            SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('public.nd_async_result_outbox')
                AND attname='recovery_audit' AND NOT attisdropped
        """.trimIndent()).isNotEmpty()
        if (installed) {
            var after = ""
            while (true) {
                val rows = db.fetchAll("""
                    ${recoveryProjection(lock = false, optionalAudit = false)}
                      AND q.recovery_audit IS NOT NULL AND (:after='' OR q.receipt_id>CAST(NULLIF(:after,'') AS uuid))
                    ORDER BY q.receipt_id LIMIT 8
                """.trimIndent(), args + ("after" to after))
                for (row in rows) {
                    try {
                        if (row.stringOrNull("message_id") == null || row.checkedAudit() == null) throw MigrationBatchConflict()
                    } catch (_: InboxUnavailable) {
                        throw MigrationBatchConflict()
                    }
                    after = row.string("id")
                    current[after] = row.string("audit_digest")
                }
                if (current.size > 512) throw MigrationBatchConflict()
                if (rows.size < 8) break
            }
        }
        val inherited = db.fetchAll("""
            SELECT d.key AS id,d.value AS digest
            FROM (SELECT doc->'auditDigests' AS pins $inboundScope) original
            CROSS JOIN LATERAL jsonb_each_text(original.pins) d
        """.trimIndent(), args)
        if (inherited.any { current[it.string("id")] != it.string("digest") }) throw MigrationBatchConflict()
        return current
    }

    private fun recoveryProjection(lock: Boolean, optionalAudit: Boolean) = """
        SELECT q.receipt_id::text AS id,q.state,q.attempts,q.wire,q.send_until,
            ${if (optionalAudit) "to_jsonb(q)->>'last_failure'" else "q.last_failure"} AS last_failure,
            ${if (optionalAudit) "to_jsonb(q)->>'recovery_audit'" else "q.recovery_audit::text"} AS recovery_audit,
            CASE WHEN to_jsonb(q)->>'recovery_audit' IS NOT NULL THEN
                encode(sha256(convert_to(jsonb_build_array('neton-result-audit-v1',q.receipt_id,q.wire,
                    q.send_until,q.attempts,to_jsonb(q)->'recovery_audit')::text,'UTF8')),'hex')
            END AS audit_digest,
            q.next_attempt_at::text AS scheduled,i.message_id,i.invocation_id,i.digest,i.result,i.rejection,
            encode(sha256(convert_to(jsonb_build_array(i.accept_until,i.payload,
                extract(epoch FROM i.received_at))::text,'UTF8')),'hex') AS input_digest,
            to_jsonb(i)->>'receiver_trace_id' AS receiver_trace_id,
            to_jsonb(i)->>'receiver_parent_span_id' AS receiver_parent_span_id,
            to_jsonb(i)->>'result_operation_id' AS bound_operation,
            CAST(to_jsonb(i)->>'result_send_until' AS bigint) AS bound_deadline
        FROM nd_async_result_outbox q LEFT JOIN LATERAL (
            SELECT * FROM nd_async_inbox r WHERE r.receipt_id=q.receipt_id
              AND r.namespace=q.namespace AND r.tenant=q.tenant AND r.source_id=q.source_id AND r.target_id=q.target_id
              AND r.canonical_message_id IS NULL
            ${if (lock) "FOR SHARE OF r" else ""}
        ) i ON true
        WHERE q.namespace=:ns AND q.tenant=:tenant AND q.source_id=:src AND q.target_id=:dst
    """.trimIndent()

    // Only lock the canonical receipt during settlement, never across the external proof read.
    private suspend fun DbContext.recoveryRow(receiptId: String, lock: Boolean, optionalAudit: Boolean = false): Row? = fetchAll("""
        ${recoveryProjection(lock, optionalAudit)}
          AND q.receipt_id=CAST(:id AS uuid)
        ${if (lock) "FOR UPDATE OF q" else ""}
    """.trimIndent(), args + ("id" to receiptId)).singleOrNull().also { row ->
        if (fetchAll("SELECT 1 WHERE to_regclass('public.nd_result_pool_move') IS NOT NULL").isNotEmpty()) {
            val pin = fetchAll("""
                SELECT doc->'auditDigests'->>CAST(:id AS text) AS digest $inboundScope
            """.trimIndent(), args + ("id" to receiptId)).singleOrNull()?.stringOrNull("digest")
            if (pin != null && pin != row?.stringOrNull("audit_digest")) throw InboxUnavailable()
        }
        if (row != null) {
            if (row.stringOrNull("message_id") == null) throw InboxUnavailable()
        } else if (fetchAll("""
            SELECT 1 FROM nd_async_inbox i WHERE $inboxWhere AND i.receipt_id=CAST(:id AS uuid) AND $boundTerminal
        """.trimIndent(), args + ("id" to receiptId)).isNotEmpty()) throw InboxUnavailable()
    }

    /**
     * Run in an owned coroutine; cancel and join before closing the transport or database.
     * The observer also signals committed transitions to NEEDS_ATTENTION (once per sweep or settlement).
     * The durable state, not this best-effort signal, is authoritative after a crash.
     */
    suspend fun run(transport: NetonHttpResultTransport, onWorkerFailure: () -> Unit = {}) =
        run(transport, onStoragePaused = onWorkerFailure, onWorkerFailure = onWorkerFailure)

    /** Report storage pauses in the local dispatch transactions separately from ordinary failures and attention. */
    suspend fun run(transport: NetonHttpResultTransport, onStoragePaused: () -> Unit, onWorkerFailure: () -> Unit) {
        check(!db.inTransaction()) { "RESULT worker cannot join a caller transaction" }
        val schema = dispatchTransaction {
            fetchAll("SELECT state,lease_until,last_failure FROM nd_async_result_outbox LIMIT 0")
            fetchAll("SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox LIMIT 0")
            fetchAll("""
                SELECT EXISTS(SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('nd_async_inbox')
                    AND attname='result_operation_id' AND NOT attisdropped) AS bound,
                  EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid=to_regclass('nd_async_result_outbox')
                    AND conname='nd_async_result_outbox_failure_kind') AS invalid_failure
            """.trimIndent()).single()
        }
        val bound = schema.boolean("bound")
        val invalidFailure = if (schema.boolean("invalid_failure")) "INVALID_ENVELOPE" else null
        val scan = DispatchScan()
        var idle = 50L
        while (true) {
            try {
                if (!dispatch(transport, onWorkerFailure, bound, invalidFailure, scan)) delay(50)
                idle = 50
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: InboxUnavailable) {
                delay(250)
            } catch (failure: Exception) {
                reportWorkerFailure(if (failure is DurableStoragePaused) onStoragePaused else onWorkerFailure)
                delay(idle)
                idle = (idle * 2).coerceAtMost(5_000)
            }
        }
    }

    private val gateKey = """hashtextextended(jsonb_build_array('neton-result-outbox-v1',
        CAST(:ns AS text),CAST(:tenant AS text),CAST(:src AS text),CAST(:dst AS text))::text,0)"""

    private suspend fun DbContext.queueGate(): Boolean =
        fetchAll("SELECT pg_try_advisory_xact_lock($gateKey) AS acquired", args).single().boolean("acquired")

    @OptIn(InternalNetonApi::class)
    private suspend fun DbContext.awaitEnqueueGate() {
        if (queueGate()) return
        // A short dispatcher transaction must not strand a definite rejection until its claim expires.
        val timing = fetchAll("""
            SELECT setting AS previous, CASE WHEN setting::integer NOT BETWEEN 1 AND 1000
                THEN set_config('lock_timeout','1s',true) END AS capped
            FROM pg_settings WHERE name='lock_timeout'
        """.trimIndent()).single()
        try {
            fetchAll("SELECT pg_advisory_xact_lock($gateKey)::text AS acquired", args)
        } catch (failure: Exception) {
            if (failure.isPostgresLockUnavailable()) throw ResultOutboxUnavailable()
            throw failure
        }
        if (timing.stringOrNull("capped") != null) {
            fetchAll("SELECT set_config('lock_timeout',:previous,true)", mapOf("previous" to timing.string("previous")))
        }
    }

    private suspend fun <R> dispatchTransaction(block: suspend DbContext.() -> R): R =
        durableStorageBoundary {
            db.transaction {
                // A stalled settlement must release its admission lock before the next lease.
                limitDurableWaits()
                currentCoroutineContext().ensureActive()
                val result = block()
                currentCoroutineContext().ensureActive()
                result
            }
        }

    private class SettlementExpired : RuntimeException()

    private fun sweepFingerprint(lock: Boolean) = """encode(sha256(convert_to(jsonb_build_array(
        to_jsonb(o) - 'state' - 'lease_token' - 'lease_until' - 'last_failure',
        (SELECT to_jsonb(i) FROM nd_async_inbox i WHERE i.receipt_id=o.receipt_id
            ${if (lock) "FOR SHARE" else ""}))::text,'UTF8')),'hex')"""

    private suspend fun DbContext.sweepExhausted(scan: DispatchScan): List<Row> {
        // Keep the locked projection independent of UPDATE triggers. A false confirmation
        // would release a pooled reservation without evidence from the sender.
        // The canonical Inbox decision must survive quarantine for later evidence reconciliation.
        val isolated = scan.isolateSweep
        val cursor = scan.sweepAfter
        // If the transaction aborts before commit, retry in single-row mode. Never
        // infer which row a failed batch changed, even for deferred trigger errors.
        scan.isolateSweep = true
        val selection = """
                SELECT receipt_id,receipt_id::text AS id,next_attempt_at::text AS scheduled,
                    ${sweepFingerprint(false)} AS fingerprint,
                    CASE WHEN send_until<=extract(epoch FROM statement_timestamp()) THEN 'DEADLINE_ELAPSED'
                         ELSE 'ATTEMPTS_EXHAUSTED' END AS failure
                FROM nd_async_result_outbox o WHERE $inboxWhere
                  AND (state='PENDING' OR (state='LEASED' AND lease_until<=statement_timestamp()))
                  AND (attempts>=8 OR send_until<=extract(epoch FROM statement_timestamp()))
                  ${scanSuffix(cursor)}
                ORDER BY next_attempt_at,receipt_id LIMIT ${if (isolated) 1 else 32} FOR UPDATE SKIP LOCKED
        """.trimIndent()
        if (isolated) {
            val row = fetchAll(selection, scanParams(cursor)).singleOrNull() ?: return emptyList()
            scan.sweepAfter = row.string("scheduled") to row.string("id")
            check(execute("""
                UPDATE nd_async_result_outbox SET state='NEEDS_ATTENTION',lease_token=NULL,
                    lease_until=NULL,last_failure=:failure WHERE receipt_id=CAST(:receipt AS uuid)
            """.trimIndent(), mapOf("failure" to row.string("failure"), "receipt" to row.string("id"))) == 1L)
            return listOf(row)
        }
        val selected = fetchAll("""
            WITH exhausted AS MATERIALIZED (
                $selection
            ), changed AS (
                UPDATE nd_async_result_outbox o SET state='NEEDS_ATTENTION',lease_token=NULL,
                    lease_until=NULL,last_failure=e.failure
                FROM exhausted e WHERE o.receipt_id=e.receipt_id RETURNING o.receipt_id
            )
            SELECT e.receipt_id::text AS id,e.fingerprint,e.failure,c.receipt_id IS NOT NULL AS updated
            FROM exhausted e LEFT JOIN changed c USING (receipt_id)
        """.trimIndent(), args)
        check(selected.all { it.boolean("updated") })
        return selected
    }

    private suspend fun DbContext.verifySweep(selected: List<Row>) {
        if (selected.isEmpty()) return
        requireDurableCommit()
        flushDurableWrites()
        val ids = selected.joinToString(",") { it.string("id") }
        val stored = fetchAll("""
            SELECT receipt_id::text AS id,${sweepFingerprint(true)} AS fingerprint,last_failure AS failure
            FROM nd_async_result_outbox o WHERE $inboxWhere AND state='NEEDS_ATTENTION'
              AND lease_token IS NULL AND lease_until IS NULL
              AND receipt_id=ANY(string_to_array(:ids,',')::uuid[])
        """.trimIndent(), args + ("ids" to ids))
        fun List<Row>.decisions() = associate { it.string("id") to (it.string("fingerprint") to it.string("failure")) }
        check(stored.size == selected.size && stored.decisions() == selected.decisions())
        check(resultChargesMatch(scope, ids, released = false))
        inboxAdmission(scope, InboxProfile.ASYNC)
    }

    private suspend fun <R> settle(block: suspend DbContext.() -> R): R? = try {
        dispatchTransaction(block)
    } catch (_: SettlementExpired) {
        // Losing a lease is not an alarm. The successor owns the terminal decision.
        null
    }

    // A rolled-back claim must not monopolize the queue. This hint never grants a lease.
    private class DispatchScan {
        var after: Pair<String, String>? = null
        var isolateSweep = false
        var sweepAfter: Pair<String, String>? = null
    }

    private fun scanSuffix(after: Pair<String, String>?) = if (after == null) "" else """
        AND (next_attempt_at,receipt_id) >
            (CAST(CAST(:afterTime AS text) AS timestamptz),CAST(:afterId AS uuid))
    """

    private fun scanParams(after: Pair<String, String>?) = if (after == null) args else args +
        mapOf("afterTime" to after.first, "afterId" to after.second)

    private suspend fun dispatch(transport: NetonHttpResultTransport, onAttention: () -> Unit, bound: Boolean,
        invalidFailure: String?, scan: DispatchScan): Boolean {
        var swept = 0
        val binding = if (bound) ",i.result_operation_id::text AS bound_operation,i.result_send_until AS bound_deadline" else ""
        val reservation = if (bound) ",i.result_operation_id,i.result_send_until" else ""
        // Pin the canonical decision, not just the serialized push: the Inbox owns its identity and trace.
        val decision = """encode(sha256(convert_to(jsonb_build_array(
            i.message_id,i.invocation_id,i.digest,i.canonical_message_id,i.accept_until,i.payload,i.result,i.rejection,
            extract(epoch FROM i.received_at),i.receiver_trace_id,i.receiver_parent_span_id$reservation)::text,'UTF8')),'hex')"""
        val sameDecision = """
            SELECT 1 FROM nd_async_inbox i WHERE $inboxWhere AND i.receipt_id=CAST(:receipt AS uuid)
              AND i.canonical_message_id IS NULL AND $decision=:decision
        """.trimIndent()
        val owned = "receipt_id=CAST(:receipt AS uuid) AND lease_token=CAST(:token AS uuid)"
        val intact = """
            $owned AND $inboxWhere AND state='LEASED' AND attempts=:attempts AND send_until=:deadline
            AND lease_until<=CAST(:cutoff AS timestamptz)
            AND next_attempt_at=CAST(:scheduled AS timestamptz)
            AND last_failure IS NOT DISTINCT FROM CAST(:priorFailure AS text)
            AND encode(sha256(convert_to(wire,'UTF8')),'hex')=:digest
            AND EXISTS ($sameDecision)
        """.trimIndent()
        fun Row.claimArgs() = args + mapOf("receipt" to string("id"), "token" to string("token"),
            "attempts" to int("attempts"), "deadline" to long("send_until"), "cutoff" to string("cutoff"),
            "scheduled" to string("scheduled"), "priorFailure" to stringOrNull("prior_failure"),
            "digest" to string("wire_digest"), "decision" to string("decision_digest"))
        val row = dispatchTransaction {
            inboxAdmission(scope, InboxProfile.ASYNC)
            // V057 charges a new canonical receipt with a nonblocking scope lock. An idle
            // worker must not hold that lock while scanning an empty or not-yet-due queue.
            // This is a hint only: sweep and claim recheck eligibility after admission.
            val admitted = fetchAll("""
                SELECT pg_try_advisory_xact_lock($gateKey) AS acquired
                WHERE EXISTS (
                    SELECT 1 FROM nd_async_result_outbox WHERE $inboxWhere
                      AND ((state='LEASED' AND lease_until<=statement_timestamp())
                        OR (state='PENDING' AND (next_attempt_at<=statement_timestamp()
                            OR attempts>=8 OR send_until<=extract(epoch FROM statement_timestamp()))))
                )
            """.trimIndent(), args).singleOrNull()?.boolean("acquired")
            if (admitted != true) return@dispatchTransaction null
            val exhausted = sweepExhausted(scan)
            swept = exhausted.size
            if (fetchAll("""
                SELECT 1 FROM nd_async_result_outbox WHERE $inboxWhere AND state='LEASED'
                  AND lease_until>clock_timestamp() LIMIT 1
            """.trimIndent(), args).isNotEmpty()) {
                verifySweep(exhausted)
                return@dispatchTransaction null
            }
            suspend fun selectDue(after: Pair<String, String>?): Row? {
                return fetchAll("""
                WITH due AS MATERIALIZED (
                    SELECT receipt_id,wire,send_until,next_attempt_at,last_failure,attempts+1 AS attempt,gen_random_uuid() AS token,
                        LEAST(clock_timestamp()+interval '10 seconds',to_timestamp(send_until)) AS cutoff
                    FROM nd_async_result_outbox WHERE $inboxWhere AND attempts<8
                      AND send_until>extract(epoch FROM clock_timestamp())
                      AND ((state='PENDING' AND next_attempt_at<=clock_timestamp())
                        OR (state='LEASED' AND lease_until<=clock_timestamp()))
                      ${scanSuffix(after)}
                    ORDER BY next_attempt_at,receipt_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                SELECT due.receipt_id::text AS id,due.token::text AS token,due.wire,due.attempt AS attempts,
                    due.cutoff::text AS cutoff,due.next_attempt_at::text AS scheduled,due.last_failure AS prior_failure,
                    encode(sha256(convert_to(due.wire,'UTF8')),'hex') AS wire_digest,
                    i.receiver_trace_id,i.receiver_parent_span_id,i.message_id,i.invocation_id,
                    i.digest,i.result,i.rejection,due.send_until,$decision AS decision_digest$binding
                FROM due LEFT JOIN nd_async_inbox i USING (receipt_id)
                """.trimIndent(), scanParams(after)).singleOrNull()
            }
            val cursor = scan.after
            val candidate = selectDue(cursor) ?: if (cursor != null) selectDue(null) else null
            candidate?.let { claim ->
                // Remember the locked key before SQL that may throw, including deferred triggers.
                scan.after = claim.string("scheduled") to claim.string("id")
                check(execute("""
                    UPDATE nd_async_result_outbox SET state='LEASED',lease_token=CAST(:token AS uuid),
                        lease_until=CAST(CAST(:cutoff AS text) AS timestamptz),attempts=attempts+1
                    WHERE receipt_id=CAST(:receipt AS uuid)
                """.trimIndent(), mapOf("token" to claim.string("token"), "cutoff" to claim.string("cutoff"),
                    "receipt" to claim.string("id"))) == 1L)
            }
            // Claim triggers can rewrite a row quarantined earlier in this transaction.
            verifySweep(exhausted)
            candidate?.also { claim ->
                // Flush deferred writes before comparing the stored decision with the locked selection.
                if (exhausted.isEmpty()) {
                    requireDurableCommit()
                    flushDurableWrites()
                }
                check(resultChargesMatch(scope, claim.string("id"), released = false))
                inboxAdmission(scope, InboxProfile.ASYNC)
                // A claim already expired at exit must not spend an attempt without a send.
                check(fetchAll("""
                    SELECT 1 FROM nd_async_result_outbox WHERE $intact AND lease_until>clock_timestamp()
                """.trimIndent(), claim.claimArgs()).size == 1)
            }
        }
        scan.after = null
        if (swept == 0 || scan.sweepAfter == null) {
            scan.isolateSweep = false
            scan.sweepAfter = null
        }
        if (swept > 0) reportWorkerFailure(onAttention)
        if (row == null) return false
        val key = mapOf("receipt" to row.string("id"), "token" to row.string("token"))
        suspend fun DbContext.lockCutoff(): String? = fetchAll("""
            SELECT extract(epoch FROM LEAST(lease_until,to_timestamp(send_until)))::text AS cutoff
            FROM nd_async_result_outbox WHERE $intact FOR UPDATE
        """.trimIndent(), row.claimArgs()).singleOrNull()?.string("cutoff")

        // Roll back late settlement including any capacity released by the update.
        suspend fun DbContext.verifySettlement(state: String, failure: String?, cutoff: String, scheduled: String) {
            requireDurableCommit()
            flushDurableWrites()
            check(resultChargesMatch(scope, row.string("id"), released = state == "CONFIRMED"))
            val saved = fetchAll("""
                SELECT 1 FROM nd_async_result_outbox o WHERE $inboxWhere AND receipt_id=CAST(:receipt AS uuid)
                  AND state=:state AND lease_token IS NULL AND lease_until IS NULL
                  AND (to_jsonb(o)->>'recovery_audit') IS NULL
                  AND attempts=:attempts AND send_until=:deadline
                  AND last_failure IS NOT DISTINCT FROM CAST(:failure AS text)
                  AND encode(sha256(convert_to(wire,'UTF8')),'hex')=:digest
                  AND next_attempt_at=CAST(CAST(:scheduled AS text) AS timestamptz)
                  AND EXISTS ($sameDecision FOR SHARE)
            """.trimIndent(), args + mapOf("receipt" to key.getValue("receipt"), "state" to state,
                "attempts" to row.int("attempts"), "deadline" to row.long("send_until"),
                "failure" to failure, "digest" to row.string("wire_digest"),
                "decision" to row.string("decision_digest"), "scheduled" to scheduled))
            check(saved.size == 1)
            // Deferred writes may have closed this writer. Check the locked lease
            // last, after any wait for the canonical decision or the admission gate.
            inboxAdmission(scope, InboxProfile.ASYNC)
            if (!withinOriginalLease(cutoff)) throw SettlementExpired()
        }

        val push = row.readStoredResult(bound)
        if (push == null) {
            val quarantined = settle {
                inboxAdmission(scope, InboxProfile.ASYNC)
                val cutoff = lockCutoff() ?: return@settle false
                val updated = execute("""
                    UPDATE nd_async_result_outbox SET state='NEEDS_ATTENTION',lease_token=NULL,lease_until=NULL,
                        last_failure=CAST(:failure AS text)
                    WHERE $owned AND LEAST(lease_until,to_timestamp(send_until))>clock_timestamp()
                """.trimIndent(), key + ("failure" to invalidFailure)) == 1L
                if (!updated) throw SettlementExpired()
                verifySettlement("NEEDS_ATTENTION", invalidFailure, cutoff, row.string("scheduled"))
                true
            }
            if (quarantined == true) reportWorkerFailure(onAttention)
            return true
        }
        val clock = TimeSource.Monotonic.markNow()
        val budget = dispatchTransaction {
            // Admission can close after claim commit. Recheck without holding a gate over HTTP.
            inboxAdmission(scope, InboxProfile.ASYNC)
            check(resultChargesMatch(scope, row.string("id"), released = false))
            fetchAll("""
                SELECT floor(extract(epoch FROM LEAST(lease_until,to_timestamp(send_until))-clock_timestamp())*1000)::bigint AS millis
                FROM nd_async_result_outbox WHERE $intact
            """.trimIndent(), row.claimArgs()).singleOrNull()?.long("millis")
        } ?: return true
        val remaining = (budget - clock.elapsedNow().inWholeMilliseconds).coerceAtMost(5_000)
        val confirmed = remaining > 0 && withTimeoutOrNull(remaining) {
            val trace = row.stringOrNull("receiver_trace_id")
            withDeliveryParent(trace, row.stringOrNull("receiver_parent_span_id")) { transport.deliver(push) }
        } == true
        val ceiling = (250L shl (row.int("attempts") - 1)).coerceAtMost(5_000)
        val state = settle {
            inboxAdmission(scope, InboxProfile.ASYNC)
            // A lock-only blocker need not make PostgreSQL re-evaluate an UPDATE predicate.
            // Acquire the row first so the lease check below uses time after the wait.
            val cutoff = lockCutoff() ?: return@settle null
            check(resultChargesMatch(scope, row.string("id"), released = false))
            val update = fetchAll("""
                WITH schedule AS MATERIALIZED (
                    SELECT clock_timestamp()+CAST(:retry AS bigint)*interval '1 millisecond' AS due
                )
                UPDATE nd_async_result_outbox SET lease_token=NULL,lease_until=NULL,
                    state=CASE WHEN :confirmed THEN 'CONFIRMED'
                               WHEN attempts>=8 OR send_until<=extract(epoch FROM statement_timestamp()) THEN 'NEEDS_ATTENTION'
                               ELSE 'PENDING' END,
                    last_failure=CASE WHEN :confirmed THEN NULL
                                      WHEN send_until<=extract(epoch FROM statement_timestamp()) THEN 'DEADLINE_ELAPSED'
                                      WHEN attempts>=8 THEN 'ATTEMPTS_EXHAUSTED' ELSE 'UNCONFIRMED' END,
                    next_attempt_at=schedule.due FROM schedule
                WHERE $owned AND LEAST(lease_until,to_timestamp(send_until))>clock_timestamp()
                RETURNING state,schedule.due::text AS scheduled
            """.trimIndent(), key + mapOf("confirmed" to confirmed, "retry" to Random.nextLong(ceiling / 2, ceiling + 1)))
                .singleOrNull() ?: throw SettlementExpired()
            val settled = update.string("state")
            // A deadline crossed during the update is rejected by the original cutoff below.
            val exhausted = row.int("attempts") >= 8
            check(settled == when {
                confirmed -> "CONFIRMED"
                exhausted -> "NEEDS_ATTENTION"
                else -> "PENDING"
            })
            val failure = when {
                confirmed -> null
                exhausted -> "ATTEMPTS_EXHAUSTED"
                else -> "UNCONFIRMED"
            }
            verifySettlement(settled, failure, cutoff, update.string("scheduled"))
            settled
        }
        if (state == "NEEDS_ATTENTION") reportWorkerFailure(onAttention)
        return true
    }

    private fun Row.readStoredResult(bound: Boolean): SenderResultPush? {
        val push = try {
            Json.decodeFromString<SenderResultPush>(string("wire"))
        } catch (_: IllegalArgumentException) {
            return null
        }
        val receipt = push.receipt
        val expected = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source, scope.target,
            string("message_id"), string("invocation_id"), string("digest"))
        if (!outboxUuid.matches(push.operationId) || receipt.receiptId != string("id") ||
            receipt.state == AsyncInboxState.RECEIVED || !receipt.matchesAsyncInboxResult(expected) ||
            receipt.result != stringOrNull("result") || receipt.rejection != stringOrNull("rejection")) return null
        if (bound) {
            val operation = stringOrNull("bound_operation")
            if (operation != null && (push.operationId != operation || long("bound_deadline") != long("send_until"))) return null
        }
        return push
    }
}

private const val resultQueueLimit = 4096L
private const val resultOutstandingLimit = 256L
private const val awaitingResultPredicate = "canonical_message_id IS NULL AND result IS NULL AND rejection IS NULL"
// V045 requires a co-committed delivery. Older, unbound Inbox rows have no such obligation.
private const val boundTerminal = """i.canonical_message_id IS NULL AND to_jsonb(i)->>'result_operation_id' IS NOT NULL
    AND (i.result IS NOT NULL OR i.rejection IS NOT NULL)"""

// Count a reservation or its materialized delivery, never an alias. Pool migration must
// preserve these per-scope limits even if the shared pool has more free permits.
internal fun resultScopeCapacity(pooled: Boolean) = """
    SELECT reserved + recorded <= $resultQueueLimit AND reserved + outstanding <= $resultOutstandingLimit AS fits,
           unbound = 0 AS all_bound
    FROM (SELECT count(*) AS reserved,
                 ${if (pooled) "count(*) FILTER (WHERE result_operation_id IS NULL)" else "0"} AS unbound
          FROM nd_async_inbox WHERE $inboxWhere AND $awaitingResultPredicate) pending
    CROSS JOIN (SELECT count(*) AS recorded,count(*) FILTER (WHERE state<>'CONFIRMED') AS outstanding
                FROM nd_async_result_outbox WHERE $inboxWhere) deliveries
"""

internal const val resultReleaseColumn = """
    tgattr::text=(SELECT attnum::text FROM pg_catalog.pg_attribute
        WHERE attrelid=to_regclass('public.nd_async_result_outbox') AND attname='state' AND NOT attisdropped)
"""

internal const val resultReservationFence = """
    EXISTS(SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('nd_async_result_outbox')
        AND tgname='nd_async_result_reservation_capacity' AND tgenabled IN ('O','A')
        AND tgtype=7 AND tgqual IS NULL AND NOT tgisinternal
        AND tgfoid=to_regprocedure('nd_preserve_async_result_reservations()'))
"""

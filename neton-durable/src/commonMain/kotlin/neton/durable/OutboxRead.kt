package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource

/**
 * Evaluate current authorization without opening or retaining an Outbox transaction.
 * Reconciliation also invokes this under the settlement lock: use a fast, cancellable local check,
 * not network I/O or a second Outbox operation.
 */
fun interface OutboxReadAccess {
    suspend fun allowed(scope: OutboxScope, operationId: String): Boolean
}

@Serializable
enum class OutboxDeliveryState { READY, RETRY_WAIT, LEASED, HANDED_OFF, QUARANTINED }

/** Authoritative local delivery observation. A handoff is not a remote business result. */
@Serializable
data class OutboxOperationView(val operationId: String, val messageId: String, val targetId: String,
    val deliveryState: OutboxDeliveryState, val receiptId: String?, val attempts: Int, val writer: OutboxWriter)

@Serializable
sealed interface OutboxOperationStatus {
    @Serializable data class Found(val view: OutboxOperationView) : OutboxOperationStatus
    @Serializable data class NotFound(val writer: OutboxWriter) : OutboxOperationStatus
    @Serializable data object Expired : OutboxOperationStatus
    @Serializable data object Unknown : OutboxOperationStatus
    @Serializable data object Forbidden : OutboxOperationStatus
}

@Serializable
sealed interface OutboxResultStatus {
    @Serializable data object ResultNotRequested : OutboxResultStatus
    @Serializable data class NotFound(val writer: OutboxWriter) : OutboxResultStatus
    @Serializable data object Expired : OutboxResultStatus
    @Serializable data object Unknown : OutboxResultStatus
    @Serializable data object Forbidden : OutboxResultStatus
}

enum class OutboxHandoffReconciliation { APPLIED, ALREADY_APPLIED, CONFLICT, UNKNOWN, FORBIDDEN }

/** Record independent authenticated receiver evidence while the restored PostgreSQL writer remains sealed. */
class RestoredOutboxReconciliation(db: DbContext, scope: OutboxScope, writer: OutboxWriter) {
    private val reader = OutboxReader(db, DurableTransactionBridge(db, writer), scope, writer)

    /** [readTrustedProof] must query the original recipient; never call its delivery endpoint. */
    suspend fun reconcile(operationId: String, access: OutboxReadAccess,
        readTrustedProof: suspend (OutboxEvent) -> DeliveryReceipt?): OutboxHandoffReconciliation =
        reader.reconcileHandoff(operationId, access, readTrustedProof, restoredOnly = true)
}

internal class OutboxReader(private val db: DbContext, private val bridge: DurableTransactionBridge,
    private val scope: OutboxScope, private val writer: OutboxWriter) {

    suspend fun status(operationId: String, access: OutboxReadAccess,
        activation: MigrationActivationReceipt? = null): OutboxOperationStatus {
        checkBoundary(operationId)
        if (!access.allowed(scope, operationId)) return OutboxOperationStatus.Forbidden
        val observation = try {
            bridge.readSnapshot(activation) read@{ profile ->
                val row = fetchAll("""
                    SELECT (s.details_compacted OR s.retention_until<=extract(epoch FROM statement_timestamp())) AS expired,
                      o.message_id::text AS message_id,o.target_id,o.delivery_state,o.receipt_id,o.attempts,
                      (${profile.eventBinding()}) AND ${exclusiveEvent("o", profile.boolean("plans_enabled"))} AS bound
                    FROM nd_submission s LEFT JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
                    WHERE s.namespace=:namespace AND s.tenant=:tenant AND s.caller_scope=:caller
                      AND s.operation_id=CAST(CAST(:id AS text) AS uuid)
                """.trimIndent(), mapOf("namespace" to scope.namespace, "tenant" to scope.tenant,
                    "caller" to scope.caller, "id" to operationId)).singleOrNull()
                    ?: return@read OutboxOperationStatus.NotFound(writer)
                if (!row.boolean("bound")) return@read OutboxOperationStatus.Unknown
                if (row.boolean("expired")) return@read OutboxOperationStatus.Expired
                val messageId = row.stringOrNull("message_id") ?: return@read OutboxOperationStatus.Unknown
                OutboxOperationStatus.Found(OutboxOperationView(operationId, messageId, row.string("target_id"),
                    OutboxDeliveryState.valueOf(row.string("delivery_state")), row.stringOrNull("receipt_id"),
                    row.int("attempts"), writer))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            OutboxOperationStatus.Unknown
        }
        return if (access.allowed(scope, operationId)) observation else OutboxOperationStatus.Forbidden
    }

    suspend fun fanOutStatus(invocationId: String, access: OutboxReadAccess,
        proveAuthority: (suspend () -> MigrationActivationReceipt?)? = null): OutboxFanOutStatus {
        checkBoundary(invocationId)
        return withTimeoutOrNull(AUTHORITY_READ_MILLIS) {
            if (!access.allowed(scope, invocationId)) return@withTimeoutOrNull OutboxFanOutStatus.Forbidden
            val activation = proveAuthority?.invoke()
            if (proveAuthority != null) {
                if (activation == null) return@withTimeoutOrNull OutboxFanOutStatus.Unknown
                if (!access.allowed(scope, invocationId)) return@withTimeoutOrNull OutboxFanOutStatus.Forbidden
            }
            val observation = try {
                bridge.readSnapshot(activation) { profile -> readFanOut(invocationId, profile.boolean("plans_enabled")) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                OutboxFanOutStatus.Unknown
            }
            if (access.allowed(scope, invocationId)) observation else OutboxFanOutStatus.Forbidden
        } ?: OutboxFanOutStatus.Unknown
    }

    // A detached anchor must not silently become a single EVENT while siblings still reference it.
    private fun Row.eventBinding(): String {
        val single = """(o.operation_id IS NULL OR s.details_compacted OR
            s.retention_until<=extract(epoch FROM statement_timestamp()) OR ${singleEventMatches("o", "s")})"""
        return if (!boolean("groups_enabled")) single else """
            CASE WHEN o.fanout_invocation_id IS NULL THEN NOT EXISTS (
                SELECT FROM nd_outbox sibling WHERE sibling.fanout_invocation_id=s.operation_id
            ) AND $single
            ELSE ${outboxGroupIntact("o.fanout_invocation_id")} IS TRUE
                AND ${exclusiveEvent("o", boolean("plans_enabled"), grouped = true)} END
        """
    }

    /** The caller has proven activation. Resolve the original key and group in one writer snapshot. */
    suspend fun findSubmission(key: String, activation: MigrationActivationReceipt? = null): SubmissionLookup {
        currentCoroutineContext().ensureActive()
        require(key.isNotBlank() && key.length <= 128 && '\u0000' !in key &&
            key.encodeToByteArray(throwOnInvalidSequence = true).size <= 128)
        check(!db.inTransaction()) { "Outbox lookup must not observe an uncommitted transaction" }
        return try {
            bridge.readSnapshot(activation) { profile ->
                val plans = profile.boolean("plans_enabled")
                val fields = if (plans) ",$PLAN_FIELDS" else ""
                val joins = if (plans) """
                    LEFT JOIN nd_result_plan p USING (operation_id,namespace,tenant,caller_scope)
                    LEFT JOIN nd_result_target t ON t.operation_id=p.operation_id
                    LEFT JOIN nd_remote_result r ON r.operation_id=t.operation_id AND r.target_id=t.target_id
                """ else ""
                val rows = fetchAll("""
                    SELECT s.operation_id::text AS id, o.operation_id IS NOT NULL AS published,
                        ${profile.eventBinding()} AS bound,
                        (s.details_compacted OR s.retention_until<=extract(epoch FROM statement_timestamp())) AS expired $fields
                    FROM nd_submission s LEFT JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
                    $joins
                    WHERE s.namespace=:ns AND s.tenant=:tenant AND s.caller_scope=:caller AND s.submission_key=:key
                    LIMIT 17
                """.trimIndent(), mapOf("ns" to scope.namespace, "tenant" to scope.tenant,
                    "caller" to scope.caller, "key" to key))
                val row = rows.firstOrNull()
                val hasPlan = plans && row?.stringOrNull("plan_id") != null
                when {
                    row == null -> SubmissionLookup.NotFound(writer)
                    !row.boolean("bound") -> SubmissionLookup.Unknown
                    row.boolean("expired") -> SubmissionLookup.Expired
                    row.boolean("published") == hasPlan -> SubmissionLookup.Unknown
                    hasPlan && !validSenderPlan(rows) -> SubmissionLookup.Unknown
                    else -> SubmissionLookup.Found(SubmissionReceipt(row.string("id")))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            SubmissionLookup.Unknown
        }
    }

    private suspend fun DbContext.readFanOut(invocationId: String, plans: Boolean): OutboxFanOutStatus {
        // Under READ COMMITTED, a single statement gives all targets the same snapshot and expiry instant.
        // A missing group index is not proof of absence when the submission still exists.
        val otherPlan = if (plans) "EXISTS (SELECT FROM nd_result_plan p WHERE p.operation_id=a.operation_id)" else "FALSE"
        val rows = fetchAll("""
            SELECT o.operation_id::text AS operation_id,o.message_id::text AS message_id,
              o.target_id,o.delivery_state,o.receipt_id,o.attempts,
              CASE WHEN o.operation_id IS NULL THEN NOT EXISTS (
                  SELECT FROM nd_submission a LEFT JOIN nd_outbox e USING(namespace,tenant,caller_scope,operation_id)
                  WHERE a.operation_id=q.id AND a.namespace=:namespace AND a.tenant=:tenant AND a.caller_scope=:caller
                    AND NOT (CASE WHEN e.operation_id IS NULL THEN $otherPlan
                                  ELSE ${exclusiveEvent("e", plans)} AND
                                      (e.fanout_invocation_id IS NOT NULL OR ${singleEventMatches("e", "a")}) END)
              ) ELSE ${outboxGroupIntact("CAST(CAST(:id AS text) AS uuid)")} IS TRUE
                     AND ${exclusiveEvent("o", plans)} END AS bound,
              (s.details_compacted OR s.retention_until<=extract(epoch FROM statement_timestamp())) AS expired
            FROM (SELECT CAST(CAST(:id AS text) AS uuid) AS id) q
            LEFT JOIN nd_outbox o ON o.fanout_invocation_id=q.id
              AND o.namespace=:namespace AND o.tenant=:tenant AND o.caller_scope=:caller
            LEFT JOIN nd_submission s USING(namespace,tenant,caller_scope,operation_id)
            LIMIT ${MAX_OUTBOX_FANOUT_TARGETS + 1}
        """.trimIndent(), outboxOperationKey(scope, invocationId))
        if (rows.singleOrNull()?.let { it.stringOrNull("operation_id") == null && it.boolean("bound") } == true)
            return OutboxFanOutStatus.NotFound(writer)
        if (rows.size !in 2..MAX_OUTBOX_FANOUT_TARGETS ||
            rows.count { it.string("operation_id") == invocationId } != 1 ||
            rows.any { !it.boolean("bound") }) return OutboxFanOutStatus.Unknown
        if (rows.any { it.boolean("expired") }) return OutboxFanOutStatus.Expired
        val members = rows.map {
            OutboxOperationView(it.string("operation_id"), it.string("message_id"), it.string("target_id"),
                OutboxDeliveryState.valueOf(it.string("delivery_state")), it.stringOrNull("receipt_id"),
                it.int("attempts"), writer)
        }.sortedBy { it.targetId }
        return OutboxFanOutStatus.Found(invocationId, members, writer)
    }

    suspend fun awaitHandoff(operationId: String, waitMillis: Long, access: OutboxReadAccess): OutboxOperationStatus {
        checkBoundary(operationId)
        return pollHandoff(waitMillis) { status(operationId, access) }
    }

    suspend fun reconcileHandoff(operationId: String, access: OutboxReadAccess,
        readTrustedProof: suspend (OutboxEvent) -> DeliveryReceipt?, restoredOnly: Boolean = false,
        authority: MigrationAuthorityResolver? = null): OutboxHandoffReconciliation {
        checkBoundary(operationId)
        if (!access.allowed(scope, operationId)) return OutboxHandoffReconciliation.FORBIDDEN
        val activation = authority?.resolve()
        if (authority != null && activation == null) return OutboxHandoffReconciliation.UNKNOWN
        val event = try {
            evidenceFence(restoredOnly, activation) { delivery(operationId)?.outboxEvent(this) }
        } catch (paused: DurableStoragePaused) {
            throw paused
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } ?: return OutboxHandoffReconciliation.UNKNOWN
        // Loading the event may have waited on storage; don't start a peer lookup on a stale grant.
        if (!access.allowed(scope, operationId)) return OutboxHandoffReconciliation.FORBIDDEN
        val proof = try {
            withTimeoutOrNull(5_000) { readTrustedProof(event) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } ?: return OutboxHandoffReconciliation.UNKNOWN
        // The peer lookup can outlive the original proof. Never resolve inside the writer transaction.
        if (authority?.resolve() != activation) return OutboxHandoffReconciliation.UNKNOWN
        if (!access.allowed(scope, operationId)) return OutboxHandoffReconciliation.FORBIDDEN
        return try {
            evidenceFence(restoredOnly, activation) {
                if (!lockOutboxOperation(scope, operationId)) return@evidenceFence OutboxHandoffReconciliation.UNKNOWN
                // The operator may lose access while waiting for the writer or the delivery row.
                val authorized = withTimeoutOrNull(1_000) { access.allowed(scope, operationId) }
                    ?: return@evidenceFence OutboxHandoffReconciliation.UNKNOWN
                if (!authorized) return@evidenceFence OutboxHandoffReconciliation.FORBIDDEN
                val matches = proof.confirmsHandoff(event.identity)
                val fingerprint = (if (matches) "receipt:" else "identity:") +
                    proof.receiptId.filter { it in '!'..'~' }.take(128)
                val current = delivery(operationId, proof, matches, fingerprint)
                    ?: return@evidenceFence OutboxHandoffReconciliation.UNKNOWN
                if (current.outboxEvent(this) != event) return@evidenceFence OutboxHandoffReconciliation.CONFLICT
                val receiptId = current.stringOrNull("receipt_id")
                if (!matches || (receiptId != null && receiptId != proof.receiptId)) {
                    if (current.stringOrNull("evidence_conflict") != null)
                        return@evidenceFence OutboxHandoffReconciliation.CONFLICT
                    val recorded = execute("""
                        UPDATE nd_outbox SET evidence_conflict=encode(sha256(convert_to(:fingerprint,'UTF8')),'hex')
                        WHERE message_id=CAST(CAST(:message AS text) AS uuid) AND evidence_conflict IS NULL
                        AND EXISTS (SELECT 1 FROM nd_submission s WHERE s.operation_id=nd_outbox.operation_id
                          AND NOT s.details_compacted AND s.retention_until>extract(epoch FROM clock_timestamp()))
                    """.trimIndent(), mapOf("message" to event.identity.messageId, "fingerprint" to fingerprint))
                    check(recorded == 1L)
                    verifySettlement(operationId, current)
                    return@evidenceFence OutboxHandoffReconciliation.CONFLICT
                }
                if (receiptId != null) return@evidenceFence OutboxHandoffReconciliation.ALREADY_APPLIED
                val settled = execute("""
                    UPDATE nd_outbox SET delivery_state='HANDED_OFF',receipt_id=:receipt,last_outcome=NULL,evidence_applied=true,
                        lease_token=NULL,lease_until=NULL WHERE message_id=CAST(CAST(:message AS text) AS uuid)
                        AND EXISTS (SELECT 1 FROM nd_submission s WHERE s.operation_id=nd_outbox.operation_id
                          AND NOT s.details_compacted AND s.retention_until>extract(epoch FROM clock_timestamp()))
                """.trimIndent(), mapOf("receipt" to proof.receiptId, "message" to event.identity.messageId))
                check(settled == 1L)
                val saved = verifySettlement(operationId, current)
                check(saved.outboxEvent(this) == event && saved.stringOrNull("receipt_id") == proof.receiptId &&
                    saved.boolean("confirmed"))
                OutboxHandoffReconciliation.APPLIED
            }
        } catch (paused: DurableStoragePaused) {
            throw paused
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            OutboxHandoffReconciliation.UNKNOWN
        }
    }

    private suspend fun <T> evidenceFence(restoredOnly: Boolean, activation: MigrationActivationReceipt?,
        block: suspend DbContext.() -> T): T =
        if (restoredOnly) durableStorageBoundary { bridge.restoredEvidence(block) }
        else bridge.settleEvidence(activation, block)

    private suspend fun DbContext.verifySettlement(operationId: String, planned: Row): Row {
        flushDurableWrites()
        val saved = checkNotNull(delivery(operationId))
        check(saved.string("image") == planned.string("image"))
        return saved
    }

    // Membership proves the immutable routing plan, not the other members' receipts.
    // A concurrent peer settlement may conservatively require a fresh proof lookup.
    private suspend fun DbContext.delivery(operationId: String, proof: DeliveryReceipt? = null,
        matches: Boolean = false, fingerprint: String = ""): Row? {
        val image = if (proof == null) "to_jsonb(o)" else """
            to_jsonb(o) || CASE WHEN :matches AND o.receipt_id IS NULL THEN
                jsonb_build_object('delivery_state','HANDED_OFF','receipt_id',CAST(:receipt AS text),
                    'last_outcome',NULL,'evidence_applied',true,'lease_token',NULL,'lease_until',NULL)
            ELSE jsonb_build_object('evidence_conflict',coalesce(o.evidence_conflict,
                encode(sha256(convert_to(:fingerprint,'UTF8')),'hex'))) END
        """.trimIndent()
        val args = outboxOperationKey(scope, operationId)
        return fetchAll("""
        SELECT o.namespace,o.tenant,o.caller_scope,o.target_id,o.message_id::text AS message_id,
          coalesce(o.fanout_invocation_id,o.operation_id)::text AS wire_invocation_id,
          o.destination,o.subscription_version,o.operation_type,o.schema_version,
          o.payload,o.accept_until,o.execute_until,o.receipt_id,
          o.evidence_conflict,encode(sha256(convert_to(jsonb_build_array(s,$image,
              CASE WHEN o.fanout_invocation_id IS NOT NULL THEN (
                  SELECT jsonb_agg(sha256(convert_to(jsonb_build_array(k,m)::text,'UTF8')) ORDER BY m.operation_id)
                  FROM nd_outbox m JOIN nd_submission k USING(operation_id)
                  WHERE m.fanout_invocation_id=o.fanout_invocation_id AND m.operation_id<>o.operation_id
              ) END)::text,'UTF8')),'hex') AS image,
          (o.delivery_state='HANDED_OFF' AND o.evidence_applied AND o.lease_token IS NULL AND o.lease_until IS NULL) AS confirmed
        FROM nd_outbox o JOIN nd_submission s USING(namespace,tenant,caller_scope,operation_id)
        WHERE o.namespace=:namespace AND o.tenant=:tenant AND o.caller_scope=:caller
          AND o.operation_id=CAST(CAST(:id AS text) AS uuid) AND NOT s.details_compacted
          AND ${outboxDeliveryIntact("o")}
          AND ${exclusiveEvent("o", bridge.plansEnabled(), grouped = true)}
          AND s.retention_until>extract(epoch FROM clock_timestamp())
        """.trimIndent(), if (proof == null) args else args + mapOf(
            "matches" to matches, "receipt" to proof.receiptId, "fingerprint" to fingerprint)).singleOrNull()
    }

    private suspend fun checkBoundary(operationId: String) {
        currentCoroutineContext().ensureActive()
        require(operationId.matches(outboxUuid))
        check(!db.inTransaction()) { "Outbox status must not observe an uncommitted transaction" }
    }

}

private fun OutboxOperationView.handoffFinished() =
    deliveryState == OutboxDeliveryState.HANDED_OFF || deliveryState == OutboxDeliveryState.QUARANTINED

internal suspend fun pollHandoff(waitMillis: Long, read: suspend () -> OutboxOperationStatus): OutboxOperationStatus =
    pollDurable(waitMillis, OutboxOperationStatus.Unknown, read) {
        it is OutboxOperationStatus.Found && !it.view.handoffFinished()
    }

internal suspend fun pollFanOut(waitMillis: Long, read: suspend () -> OutboxFanOutStatus): OutboxFanOutStatus =
    pollDurable(waitMillis, OutboxFanOutStatus.Unknown, read) {
        it is OutboxFanOutStatus.Found && it.members.any { member -> !member.handoffFinished() }
    }

internal suspend fun pollResults(waitMillis: Long, read: suspend () -> SenderResultPlanStatus): SenderResultPlanStatus =
    pollDurable(waitMillis, SenderResultPlanStatus.Unknown, read) {
        it is SenderResultPlanStatus.Found && it.targets.any { target -> target.terminal == null }
    }

/** Select only after validating the complete fixed plan; a missing member of a damaged plan is Unknown. */
internal suspend fun pollTargetResult(targetId: String, waitMillis: Long,
    read: suspend () -> SenderResultPlanStatus): SenderResultPlanStatus {
    require(targetId.isNotBlank())
    return pollResults(waitMillis) {
        when (val plan = read()) {
            is SenderResultPlanStatus.Found -> {
                val target = plan.targets.singleOrNull { it.target.identity.target == targetId }
                if (target == null) SenderResultPlanStatus.NotFound else SenderResultPlanStatus.Found(listOf(target))
            }
            else -> plan
        }
    }
}

/** Every observation includes fresh authorization and writer checks. Never reuse an earlier snapshot on timeout. */
internal suspend fun <T : Any> pollDurable(budget: Long, unknown: T, read: suspend () -> T, pending: (T) -> Boolean): T {
    require(budget in 0..60_000)
    currentCoroutineContext().ensureActive()
    if (budget == 0L) return read()
    val clock = TimeSource.Monotonic.markNow()
    return withTimeoutOrNull(budget) {
        val finalWindow = (budget / 10).coerceIn(1, 50)
        var observation = read()
        while (observation == unknown || pending(observation)) {
            currentCoroutineContext().ensureActive()
            val remaining = budget - clock.elapsedNow().inWholeMilliseconds
            if (remaining <= finalWindow) return@withTimeoutOrNull read()
            delay((remaining - finalWindow).coerceAtMost(100))
            observation = read()
        }
        observation
    } ?: unknown
}

internal val outboxUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal suspend fun DbContext.limitOutboxReadStatements() {
    // A native DB call may finish after coroutine cancellation. Cap each SQL wait inside the transaction.
    currentCoroutineContext().ensureActive()
    limitDurableWaits(lockMillis = 1_000, statementMillis = 1_000, requireReadCommitted = true)
    currentCoroutineContext().ensureActive()
}

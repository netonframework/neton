package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import neton.http.diagnostics.currentHttpTrace
import kotlin.time.TimeSource
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@Serializable
data class InboxScope(val namespace: String, val tenant: String, val source: String, val target: String) {
    init { require(listOf(namespace, tenant, source, target).all { it.length in 1..128 && '\u0000' !in it }) }

    internal fun params() = mapOf("ns" to namespace, "tenant" to tenant, "src" to source, "dst" to target)
}

@Serializable
enum class AsyncInboxState { RECEIVED, SUCCEEDED, FAILED }

@Serializable
data class AsyncInboxReceipt(val identity: DeliveryIdentity, val receiptId: String, val state: AsyncInboxState,
    val result: String?, val rejection: String? = null)

/**
 * Enqueue the canonical terminal receipt using the supplied owner transaction. Only bounded
 * local durable writes are allowed; never send, start independent work, or open another database
 * transaction here. Failure rolls back the terminal and any successful effect in that transaction.
 */
fun interface AsyncInboxTerminalSink {
    suspend fun enqueue(transaction: DbContext, receipt: AsyncInboxReceipt)
}

/** A safe, stable domain code; do not include arbitrary exception text or customer data in durable receipts. */
class AsyncInboxRejected(val code: String) : Exception("Async Inbox effect rejected") {
    init { require(code.matches(Regex("[A-Z][A-Z0-9_]{0,63}"))) }
}

/**
 * Inline-payload, local database effects only. Authenticate scope and verify the canonical payload digest before entry.
 * A consumer must select one inbox profile for a scope; this is not a second entry point for a synchronous consumer.
 */
class AsyncInbox private constructor(private val db: DbContext, private val scope: InboxScope,
    private val terminalSink: AsyncInboxTerminalSink?, private val traceEffects: Boolean) {
    constructor(db: DbContext, scope: InboxScope, terminalSink: AsyncInboxTerminalSink? = null) :
        this(db, scope, terminalSink, false)

    /** V037 required. Correlate local effect logs with the first committed ingress, not later retries. */
    fun withEffectTracing(): AsyncInbox = AsyncInbox(db, scope, terminalSink, true)

    private val effectColumns = if (traceEffects) ",receiver_trace_id,receiver_parent_span_id" else ""

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun DbContext.runEffect(row: Row, id: DeliveryIdentity,
        effect: suspend DbContext.(DeliveryIdentity, String) -> String, budgetMillis: Long? = null): String {
        val trace = if (traceEffects) row.stringOrNull("receiver_trace_id") else null
        val payload = row.string("payload")
        val correlation = durableCorrelation(trace, trace?.let { Uuid.random().toHexString().take(16) },
            trace?.let { row.string("receiver_parent_span_id") })
        return localInboxEffect(scope, correlation, budgetMillis) {
            effect(id, payload).also { requireCallbackExit() }
        } ?: throw DecisionClaimExpired()
    }
    private val reservedSink = terminalSink as? PostgresResultOutbox.ReservedTerminalSink

    init {
        require(db.dialect is PostgresDialect)
        reservedSink?.requireOwner(db, scope)
    }

    private val where = "namespace=:ns AND tenant=:tenant AND source_id=:src AND target_id=:dst"
    // A replacement worker may not have the original sink. Older schemas lack V044 columns.
    private val bindingColumns = if (reservedSink != null) ",result_operation_id,result_send_until"
        else ",to_jsonb(nd_async_inbox)->>'result_operation_id',to_jsonb(nd_async_inbox)->>'result_send_until'"
    // A replacement worker may disable tracing, but cannot replace the original parent or reset backlog age.
    private val traceBinding = if (traceEffects) effectColumns
        else ",to_jsonb(nd_async_inbox)->>'receiver_trace_id',to_jsonb(nd_async_inbox)->>'receiver_parent_span_id'"
    private val inputDigest = """encode(sha256(convert_to(jsonb_build_array(
        message_id,invocation_id,digest,accept_until,extract(epoch FROM received_at),
        payload$traceBinding$bindingColumns)::text,'UTF8')),'hex')"""
    private val original = "$where AND canonical_message_id IS NULL AND receipt_id=CAST(:rid AS uuid) AND $inputDigest=:input"
    private class HandlerRejection(val rejection: AsyncInboxRejected, val cutoff: String) : Exception()
    private class DecisionClaimExpired : Exception()

    internal suspend fun <R> transaction(context: DbContext, route: InboxAuthorityRead?,
        block: suspend DbContext.(EnlistedAsyncInbox) -> R): R {
        check(context === db) { "Async Inbox requires its bound DbContext" }
        return db.prepareAsyncInbox(this, scope, route, block)
    }

    internal suspend fun enqueue(enlisted: EnlistedAsyncInbox, id: DeliveryIdentity, acceptUntil: Long, payload: String) {
        db.requireAsyncEnlistment(scope, enlisted)
        db.joinedMutation {
            persist(id, acceptUntil, payload, ingressTrace(), null, enlisted)
        }
    }

    // Worker-local scheduling hint only. A rollback leaves the original receipt eligible.
    // Seek with the ready index instead of accumulating skipped IDs or scanning by offset.
    private class RecoveryScan {
        var probeGrant = false
        var after: Map<String, String> = emptyMap()
            private set
        val filter: String get() = if (after.isEmpty()) "" else
            "AND (received_at,message_id) > (CAST(CAST(:afterTime AS text) AS timestamptz),:afterMessage)"

        fun selected(row: Row) {
            after = mapOf("afterTime" to row.string("received"), "afterMessage" to row.string("message_id"))
        }

        fun reset() {
            after = emptyMap()
            probeGrant = false
        }
    }

    /**
     * Run a lifecycle-owned worker, with bounded backoff on unexpected transaction failures.
     * After a failed attempt, later eligible messages may run before the original is retried.
     * Re-enters through the durable Inbox; the effect must remain local and transactional.
     * Supply [rejectionLeaseMillis] when the effect can throw [AsyncInboxRejected]. Cancel and join before closing the pool.
     */
    suspend fun runWorker(pollMillis: Long = 50, rejectionLeaseMillis: Long? = null,
        onWorkerFailure: () -> Unit = {}, effect: suspend DbContext.(DeliveryIdentity, String) -> String) =
        runWorker(pollMillis, rejectionLeaseMillis, onStoragePaused = onWorkerFailure,
            onWorkerFailure = onWorkerFailure, effect = effect)

    /** Report storage exhaustion separately from other failures. Both observers must be nonblocking. */
    suspend fun runWorker(pollMillis: Long = 50, rejectionLeaseMillis: Long? = null,
        onStoragePaused: () -> Unit,
        onWorkerFailure: () -> Unit = {}, effect: suspend DbContext.(DeliveryIdentity, String) -> String) {
        db.requireStandaloneInbox()
        require(pollMillis in 10..5_000 && (rejectionLeaseMillis == null || rejectionLeaseMillis in 1..60_000))
        db.fetchAll("SELECT result,rejection,owner_token$effectColumns FROM nd_async_inbox LIMIT 0")
        var backoff = pollMillis
        val scan = RecoveryScan()
        while (true) {
            currentCoroutineContext().ensureActive()
            val previous = scan.after
            try {
                val processed = if (rejectionLeaseMillis == null) processNext(scan, effect)
                    else processNextDeciding(rejectionLeaseMillis, scan, effect)
                // A lost decision grant also returns false, but selected a real candidate.
                // Wrap only at the end of the scan; an empty suffix must not reset failure backoff.
                if (processed || scan.after == previous) scan.reset()
                if (processed || previous.isEmpty()) backoff = pollMillis
                if (!processed) delay(pollMillis)
            } catch (_: InboxUnavailable) {
                scan.reset()
                delay(250)
                backoff = pollMillis
            } catch (failure: Exception) {
                // A nested handler/sink timeout rolled back one attempt, not the worker.
                currentCoroutineContext().ensureActive()
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                if (failure is DurableStoragePaused) scan.reset()
                reportWorkerFailure(if (failure is DurableStoragePaused) onStoragePaused else onWorkerFailure)
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(5_000L)
            }
        }
    }

    suspend fun accept(id: DeliveryIdentity, acceptUntil: Long, canonicalPayload: String): AsyncInboxReceipt {
        return acceptAt(id, acceptUntil, canonicalPayload, ingressTrace())
    }

    private suspend fun ingressTrace() = if (reservedSink == null && !traceEffects) null
        else currentHttpTrace()?.let { OutboxDeliveryTrace(it.traceId, it.spanId) }

    internal suspend fun acceptAt(id: DeliveryIdentity, acceptUntil: Long, canonicalPayload: String,
        trace: OutboxDeliveryTrace?, resultQueue: PostgresResultOutbox? = null): AsyncInboxReceipt =
        persist(id, acceptUntil, canonicalPayload, trace, resultQueue, null)

    private suspend fun persist(id: DeliveryIdentity, acceptUntil: Long, canonicalPayload: String,
        trace: OutboxDeliveryTrace?, resultQueue: PostgresResultOutbox?, enlisted: EnlistedAsyncInbox?): AsyncInboxReceipt {
        validate(id)
        requireInline(canonicalPayload)
        val params = scope.params() + mapOf("msg" to id.messageId, "inv" to id.invocationId,
            "digest" to id.requestDigest, "deadline" to acceptUntil, "payload" to canonicalPayload)
        val traceColumns = if (trace == null) "" else ",receiver_trace_id,receiver_parent_span_id"
        val traceValues = if (trace == null) "" else ",:trace,:parent"
        val traceArgs = if (trace == null) emptyMap() else mapOf("trace" to trace.traceId, "parent" to trace.parentSpanId)
        val pooledSink = reservedSink?.takeIf { it.poolId != null }
        val bindingColumns = if (pooledSink != null) ",result_operation_id,result_send_until" else ""
        val bindingValues = if (pooledSink != null) ",CAST(CAST(:operation AS text) AS uuid),:result_deadline" else ""
        // A reconfigured sink must not reject an existing key or alias before conflict lookup.
        val bindingDeadline = if (pooledSink != null) "AND :deadline<=:result_deadline" else ""
        val bindingArgs = pooledSink?.initialBinding().orEmpty()
        val write: suspend DbContext.() -> AsyncInboxReceipt = {
            pooledSink?.requirePool(this)
            // Preserve deferred replay diagnostics without flushing a JOIN owner's pending work.
            val verifyReplay: (suspend () -> Unit)? = if (enlisted != null) null else ({
                val prior = find(id, snapshot = true)
                if (prior != null) {
                    flushDurableWrites { throw InboxUnavailable() }
                    val current = find(id, snapshot = true) ?: throw InboxUnavailable()
                    if (current.string("fingerprint") != prior.string("fingerprint") ||
                        (prior.stringOrNull("result") != null || prior.stringOrNull("rejection") != null) &&
                        (prior.stringOrNull("result") != current.stringOrNull("result") ||
                            prior.stringOrNull("rejection") != current.stringOrNull("rejection"))) throw InboxUnavailable()
                }
            })
            val inserted = insertInboxRow("""
                INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,accept_until,
                    payload$traceColumns$bindingColumns)
                SELECT :ns,:tenant,:src,:dst,:msg,:inv,:digest,:deadline,:payload$traceValues$bindingValues
                WHERE :deadline > extract(epoch FROM clock_timestamp()) $bindingDeadline ON CONFLICT DO NOTHING
                RETURNING accept_until>extract(epoch FROM clock_timestamp()) AS in_window,receipt_id::text AS rid
            """.trimIndent(), params + traceArgs + bindingArgs, verifyReplay)
            // The row can wait in INSERT after the input filter has already passed.
            if (inserted?.boolean("in_window") == false) throw DeliveryExpired()
            if (inserted != null) {
                // Legacy producers cannot opt a configured scope out of its pool, even
                // when the V057 acceptance trigger is disabled. Do not charge replays.
                if (pooledSink == null && !resultChargesMatch(scope, inserted.string("rid"), released = false))
                    throw ResultOutboxUnavailable()
                if (reservedSink != null) reservedSink.reserve(this, inserted.string("rid"), acceptUntil)
                else resultQueue?.reserveAccepted(this, inserted.string("rid"), acceptUntil)
            }
            // Only a new canonical receipt owns this ingress. Replays may arrive on another trace.
            val verifyTrace = inserted != null && (trace != null || traceEffects)
            val stored = find(id, verifyTrace, snapshot = true)
            if (inserted != null) {
                if (stored == null || stored.string("rid") != inserted.string("rid") ||
                    !stored.boolean("pending_canonical") || stored.stringOrNull("result") != null ||
                    stored.stringOrNull("rejection") != null) throw InboxUnavailable()
                if (verifyTrace && (stored.stringOrNull("receiver_trace_id") != trace?.traceId ||
                        stored.stringOrNull("receiver_parent_span_id") != trace?.parentSpanId)) throw InboxUnavailable()
            }
            var fresh = inserted != null
            val row = stored ?: run {
                val canonical = fetchAll("""
                    SELECT message_id,digest,accept_until,payload,receipt_id::text AS rid FROM nd_async_inbox
                    WHERE $where AND invocation_id=:inv AND canonical_message_id IS NULL
                """.trimIndent(), scope.params() + ("inv" to id.invocationId)).singleOrNull() ?: throw DeliveryExpired()
                if (canonical.string("digest") != id.requestDigest || canonical.long("accept_until") != acceptUntil ||
                    canonical.string("payload") != canonicalPayload) throw DeliveryConflict()
                val alias = insertInboxRow("""
                    INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,accept_until,payload,canonical_message_id)
                    SELECT :ns,:tenant,:src,:dst,:msg,:inv,:digest,:deadline,'',:canonical
                    WHERE :deadline > extract(epoch FROM clock_timestamp()) ON CONFLICT DO NOTHING
                    RETURNING accept_until>extract(epoch FROM clock_timestamp()) AS in_window,receipt_id::text AS rid
                """.trimIndent(), params - "payload" + ("canonical" to canonical.string("message_id")), verifyReplay)
                if (alias?.boolean("in_window") == false) throw DeliveryExpired()
                val saved = find(id, snapshot = true) ?: throw DeliveryExpired()
                if (saved.string("canonical_rid") != canonical.string("rid")) throw InboxUnavailable()
                if (alias != null) {
                    fresh = true
                    if (saved.string("rid") != alias.string("rid") ||
                        saved.stringOrNull("canonical_message_id") != canonical.string("message_id")) throw InboxUnavailable()
                }
                saved
            }
            if (row.string("payload") != canonicalPayload) throw DeliveryConflict()
            val receipt = row.receipt(id, acceptUntil)
            // Pin the authoritative row after discarded attempts have been rolled back.
            val fingerprint = row.string("fingerprint")
            val canonical = inserted != null
            val reserved = row.string("canonical_rid").takeIf { !canonical && row.boolean("bound") }
            atAsyncInboxExit(scope, acceptUntil.takeIf { fresh && enlisted != null }, reserved) {
                if (canonical && !resultChargesMatch(scope, receipt.receiptId, released = false))
                    throw ResultOutboxUnavailable()
                val saved = find(id, snapshot = true) ?: throw InboxUnavailable()
                if (saved.string("fingerprint") != fingerprint) throw InboxUnavailable()
                // A worker may advance an existing RECEIVED row, never rewrite a terminal.
                if ((canonical || receipt.state != AsyncInboxState.RECEIVED) &&
                    saved.receipt(id, acceptUntil) != receipt) throw InboxUnavailable()
                if (canonical && !saved.boolean("pending_canonical")) throw InboxUnavailable()
                if (fresh && !saved.boolean("live")) throw DeliveryExpired()
            }
            receipt
        }
        return resultPoolAdmission {
            if (enlisted == null) db.inboxTransaction(scope, InboxProfile.ASYNC, block = write)
            else db.write()
        }
    }

    suspend fun lookup(id: DeliveryIdentity, acceptUntil: Long): AsyncInboxReceipt? = lookupAt(id, acceptUntil, null)

    /** Wait for a decision without claiming work. A final RECEIVED observation is not success. */
    suspend fun awaitResult(id: DeliveryIdentity, acceptUntil: Long, waitMillis: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<AsyncInboxReceipt> {
        validate(id)
        db.requireStandaloneInbox()
        return pollAsyncReceipt(waitMillis) {
            authorizedAuthorityRead(authorize) {
                lookup(id, acceptUntil)?.let { AuthorityLookup.Found(it) } ?: AuthorityLookup.NotFound
            }
        }
    }

    internal suspend fun lookupAt(id: DeliveryIdentity, acceptUntil: Long, proof: MigrationActivationReceipt?): AsyncInboxReceipt? {
        validate(id)
        return db.inboxTransaction(scope, InboxProfile.ASYNC, proof) {
            find(id)?.receipt(id, acceptUntil)
        }
    }

    // A successful UPDATE count alone cannot establish what the terminal sink and business effect committed.
    private suspend fun DbContext.verifyTerminal(input: Row, result: String?, rejection: String?, deadline: String? = null) {
        val verify = takeInboxResultCheck(scope)
        atAsyncInboxExit(scope) {
            verify?.invoke()
            checkTerminal(input, result, rejection, verify != null)
            if (deadline != null && !withinOriginalLease(deadline)) throw DecisionClaimExpired()
        }
    }

    private suspend fun DbContext.checkTerminal(input: Row, result: String?, rejection: String?, verified: Boolean) {
        val terminal = fetchAll("""
            SELECT to_jsonb(nd_async_inbox)->>'result_operation_id' AS operation
            FROM nd_async_inbox WHERE $original AND owner_token IS NULL AND owner_until IS NULL
              AND result IS NOT DISTINCT FROM CAST(:result AS text)
              AND rejection IS NOT DISTINCT FROM CAST(:rejection AS text)
        """.trimIndent(), scope.params() + mapOf("rid" to input.string("rid"), "input" to input.string("input_digest"),
            "result" to result, "rejection" to rejection)).singleOrNull() ?: error("Inbox terminal decision changed")
        val bound = terminal.stringOrNull("operation") != null
        if (bound && !verified) throw ResultOutboxUnavailable()
        if (bound && fetchAll("""
            SELECT 1 FROM nd_async_inbox i JOIN nd_async_result_outbox q USING (receipt_id)
            WHERE i.receipt_id=CAST(:rid AS uuid) AND q.send_until=i.result_send_until
              AND q.wire::jsonb->>'operationId'=i.result_operation_id::text
        """.trimIndent(), mapOf("rid" to input.string("rid"))).size != 1) throw ResultOutboxUnavailable()
    }

    private suspend fun DbContext.publishTerminal(receipt: AsyncInboxReceipt) {
        publishInboxTerminal(scope, receipt, checkNotNull(terminalSink))
        // A sink may consume shutdown while unwinding after the RESULT insert.
        currentCoroutineContext().ensureActive()
        // Let the sink finish its local SQL, but never publish a rollback-only decision.
        requireDurableCommit()
    }

    /** The row lock is the claim. Only bounded local transactional effects are allowed; do not perform network I/O here. */
    suspend fun processNext(effect: suspend DbContext.(DeliveryIdentity, String) -> String): Boolean =
        processNext(null, effect)

    private suspend fun processNext(scan: RecoveryScan?, effect: suspend DbContext.(DeliveryIdentity, String) -> String): Boolean {
        return db.inboxTransaction(scope, InboxProfile.ASYNC) {
            val row = fetchAll("""
                SELECT received_at::text AS received,message_id,invocation_id,digest,receipt_id::text AS rid,payload$effectColumns,$inputDigest AS input_digest,
                       owner_token::text AS locked_token,extract(epoch FROM owner_until)::text AS locked_cutoff
                FROM nd_async_inbox WHERE $where AND canonical_message_id IS NULL AND result IS NULL AND rejection IS NULL
                    AND (owner_until IS NULL OR owner_until<=clock_timestamp())
                    ${scan?.filter.orEmpty()}
                ORDER BY received_at,message_id LIMIT 1 FOR NO KEY UPDATE SKIP LOCKED
            """.trimIndent(), scope.params() + scan?.after.orEmpty()).singleOrNull() ?: return@inboxTransaction false
            scan?.selected(row)
            val identity = identity(row)
            val result = runEffect(row, identity, effect)
            currentCoroutineContext().ensureActive()
            requireDurableCommit()
            requireInline(result)
            val receiptId = row.string("rid")
            // Do not extend the terminal index-update window in which alias inserts may wait.
            if (terminalSink != null) publishTerminal(
                AsyncInboxReceipt(identity, receiptId, AsyncInboxState.SUCCEEDED, result))
            // The lock excludes other transactions, not grant changes by local effect or sink SQL.
            check(execute("""
                UPDATE nd_async_inbox SET result=:result,owner_token=NULL,owner_until=NULL
                WHERE receipt_id=CAST(:rid AS uuid) AND result IS NULL AND rejection IS NULL
                  AND owner_token IS NOT DISTINCT FROM CAST(:locked_token AS uuid)
                  AND extract(epoch FROM owner_until) IS NOT DISTINCT FROM CAST(:locked_cutoff AS numeric)
            """.trimIndent(), mapOf("result" to result, "rid" to receiptId,
                "locked_token" to row.stringOrNull("locked_token"), "locked_cutoff" to row.stringOrNull("locked_cutoff"))) == 1L)
            verifyTerminal(row, result, null)
            true
        }
    }

    private suspend fun claimDecision(leaseMillis: Long, scan: RecoveryScan?): Row? = try {
        db.inboxTransaction(scope, InboxProfile.ASYNC) {
            val eligible = """
                $where AND canonical_message_id IS NULL AND result IS NULL AND rejection IS NULL
                  AND (owner_until IS NULL OR owner_until<=clock_timestamp())
            """.trimIndent()
            var filter = scan?.filter.orEmpty()
            var args = scope.params() + scan?.after.orEmpty()
            if (scan != null) {
                // An aborting trigger returns no candidate. On retry, advance the
                // worker's hint under the row lock before attempting the grant.
                if (scan.probeGrant) {
                    val locked = fetchAll("""
                        SELECT receipt_id::text AS rid,message_id,received_at::text AS received
                        FROM nd_async_inbox WHERE $eligible $filter
                        ORDER BY received_at,message_id LIMIT 1 FOR NO KEY UPDATE SKIP LOCKED
                    """.trimIndent(), args).singleOrNull() ?: return@inboxTransaction null
                    scan.selected(locked)
                    filter = "AND receipt_id=CAST(:selected AS uuid)"
                    args = scope.params() + ("selected" to locked.string("rid"))
                }
                scan.probeGrant = true
            }
            fetchAll("""
            WITH candidate AS (
                SELECT receipt_id,message_id,received_at::text AS received,$inputDigest AS input_digest,gen_random_uuid() AS token,
                       clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond' AS cutoff
                FROM nd_async_inbox WHERE $eligible $filter
                ORDER BY received_at,message_id LIMIT 1 FOR NO KEY UPDATE SKIP LOCKED
            ), installed AS (
                UPDATE nd_async_inbox i SET owner_token=c.token,owner_until=c.cutoff
                FROM candidate c WHERE i.receipt_id=c.receipt_id RETURNING 1
            ) SELECT c.receipt_id::text AS rid,c.token::text AS token,c.input_digest,c.message_id,c.received,
                     extract(epoch FROM c.cutoff)::text AS cutoff,EXISTS (SELECT FROM installed) AS written
              FROM candidate c
            """.trimIndent(), args + ("lease" to leaseMillis)).singleOrNull()?.also {
                scan?.probeGrant = false
                scan?.selected(it)
                // A suppressed UPDATE may have trigger writes; only an empty candidate can commit as idle.
                if (!it.boolean("written")) throw DecisionClaimExpired()
                suspend fun checkGrant(comparison: String) {
                    val grant = fetchAll("""
                        SELECT owner_until>clock_timestamp() AS live FROM nd_async_inbox
                        WHERE $original AND owner_token=CAST(:token AS uuid)
                          AND extract(epoch FROM owner_until)$comparison CAST(:cutoff AS numeric)
                          AND result IS NULL AND rejection IS NULL
                    """.trimIndent(), scope.params() + mapOf("rid" to it.string("rid"), "token" to it.string("token"),
                        "input" to it.string("input_digest"), "cutoff" to it.string("cutoff"))).singleOrNull()
                    checkNotNull(grant) { "Inbox claim changed" }
                    if (!grant.boolean("live")) throw DecisionClaimExpired()
                }
                checkGrant("=")
                // Drain may shorten the grant at commit, never extend it or replace its token.
                atAsyncInboxExit(scope) { checkGrant("<=") }
            }
        }
    } catch (_: DecisionClaimExpired) {
        currentCoroutineContext().ensureActive()
        null
    }

    /** Use for handlers with definitive rejection. A persisted claim fences the separate failure transaction. */
    suspend fun processNextDeciding(leaseMillis: Long, effect: suspend DbContext.(DeliveryIdentity, String) -> String): Boolean =
        processNextDeciding(leaseMillis, null, effect)

    private suspend fun processNextDeciding(leaseMillis: Long, scan: RecoveryScan?,
        effect: suspend DbContext.(DeliveryIdentity, String) -> String): Boolean {
        require(leaseMillis in 1..60_000)
        val claim = claimDecision(leaseMillis, scan) ?: return false
        val key = scope.params() + mapOf("rid" to claim.string("rid"), "token" to claim.string("token"),
            "input" to claim.string("input_digest"), "cutoff" to claim.string("cutoff"))
        val owns = """$original AND owner_token=CAST(:token AS uuid) AND result IS NULL AND rejection IS NULL
            AND extract(epoch FROM owner_until)<=CAST(:cutoff AS numeric)"""
        val live = "$owns AND owner_until>clock_timestamp()"
        // A drain may shorten a committed lease. Capture the locked deadline before UPDATE clears it.
        suspend fun DbContext.lockDeadline() = fetchAll("""
            SELECT extract(epoch FROM owner_until)::text AS effective_cutoff
            FROM nd_async_inbox WHERE $owns FOR NO KEY UPDATE
        """.trimIndent(), key).singleOrNull()?.string("effective_cutoff")
        suspend fun DbContext.verifyDecision(updated: Long, result: String?, rejection: String?, deadline: String) {
            if (updated != 1L) throw DecisionClaimExpired()
            verifyTerminal(claim, result, rejection, deadline)
        }
        return try {
            db.inboxTransaction(scope, InboxProfile.ASYNC) {
                val deadline = lockDeadline() ?: return@inboxTransaction false
                // Only the locked grant is authoritative: drain may have shortened it since claim.
                val started = TimeSource.Monotonic.markNow()
                val row = fetchAll("""
                    SELECT message_id,invocation_id,digest,payload$effectColumns,
                        floor(extract(epoch FROM owner_until-clock_timestamp())*1000)::bigint AS remaining
                    FROM nd_async_inbox WHERE $live
                """.trimIndent(), key).singleOrNull() ?: return@inboxTransaction false
                val budget = minOf(leaseMillis, row.long("remaining")) - started.elapsedNow().inWholeMilliseconds
                if (budget <= 0) return@inboxTransaction false
                val identity = identity(row)
                val result = try {
                    runEffect(row, identity, effect, budget)
                } catch (rejected: AsyncInboxRejected) {
                    currentCoroutineContext().ensureActive()
                    throw HandlerRejection(rejected, deadline)
                }
                currentCoroutineContext().ensureActive()
                requireDurableCommit()
                requireInline(result)
                if (terminalSink != null) {
                    // Local effect SQL can invalidate the grant. Do not enter the sink on stale evidence.
                    if (fetchAll("SELECT 1 FROM nd_async_inbox WHERE $live AND extract(epoch FROM owner_until)=CAST(:locked AS numeric)",
                            key + ("locked" to deadline)).isEmpty()) throw DecisionClaimExpired()
                    publishTerminal(AsyncInboxReceipt(identity, claim.string("rid"), AsyncInboxState.SUCCEEDED, result))
                }
                val updated = execute("""
                    UPDATE nd_async_inbox SET result=:result,owner_token=NULL,owner_until=NULL
                    WHERE $live AND extract(epoch FROM owner_until)=CAST(:locked AS numeric)
                """.trimIndent(), key + mapOf("result" to result, "locked" to deadline))
                verifyDecision(updated, result, null, deadline)
                true
            }
        } catch (_: DecisionClaimExpired) {
            currentCoroutineContext().ensureActive()
            false
        } catch (failed: HandlerRejection) {
            // The effect transaction has unwound; never persist FAILED in that transaction.
            currentCoroutineContext().ensureActive()
            try { db.inboxTransaction(scope, InboxProfile.ASYNC) {
                val deadline = lockDeadline() ?: return@inboxTransaction false
                if (!withinOriginalLease(failed.cutoff)) return@inboxTransaction false
                if (terminalSink != null) {
                    val row = fetchAll("""
                        SELECT message_id,invocation_id,digest FROM nd_async_inbox WHERE $live
                          AND extract(epoch FROM owner_until)<=CAST(:effect_cutoff AS numeric)
                    """.trimIndent(), key + ("effect_cutoff" to failed.cutoff))
                        .singleOrNull() ?: return@inboxTransaction false
                    publishTerminal(
                        AsyncInboxReceipt(identity(row), claim.string("rid"), AsyncInboxState.FAILED, null, failed.rejection.code))
                }
                val updated = execute("""
                    UPDATE nd_async_inbox SET rejection=:code,owner_token=NULL,owner_until=NULL
                    WHERE $live AND extract(epoch FROM owner_until)=CAST(:locked AS numeric)
                      AND extract(epoch FROM owner_until)<=CAST(:effect_cutoff AS numeric)
                """.trimIndent(), key + mapOf("code" to failed.rejection.code, "locked" to deadline,
                    "effect_cutoff" to failed.cutoff))
                verifyDecision(updated, null, failed.rejection.code, deadline)
                true
            } } catch (_: DecisionClaimExpired) {
                currentCoroutineContext().ensureActive()
                false
            }
        }
    }

    private fun identity(row: Row) = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source, scope.target,
        row.string("message_id"), row.string("invocation_id"), row.string("digest"))

    private suspend fun find(id: DeliveryIdentity, verifyTrace: Boolean = false, snapshot: Boolean = false): Row? = db.fetchAll("""
        SELECT a.invocation_id,a.digest,a.accept_until,a.receipt_id::text AS rid,c.payload,c.result,c.rejection,
               (a.canonical_message_id IS NULL AND a.owner_token IS NULL AND a.owner_until IS NULL) AS pending_canonical,
               c.message_id IS NOT NULL AS valid_binding,a.canonical_message_id,c.receipt_id::text AS canonical_rid
               ${if (snapshot) """,a.accept_until>extract(epoch FROM clock_timestamp()) AS live,
               to_jsonb(c)->>'result_operation_id' IS NOT NULL AS bound,
               encode(sha256(convert_to(jsonb_build_array(
                   CASE WHEN a.canonical_message_id IS NOT NULL THEN to_jsonb(a) END,
                   to_jsonb(c)-'owner_token'-'owner_until'-'result'-'rejection')::text,'UTF8')),'hex') AS fingerprint""" else ""}
               ${if (verifyTrace) ",a.receiver_trace_id,a.receiver_parent_span_id" else ""}
        FROM nd_async_inbox a LEFT JOIN nd_async_inbox c ON c.namespace=a.namespace AND c.tenant=a.tenant
          AND c.source_id=a.source_id AND c.target_id=a.target_id AND c.message_id=coalesce(a.canonical_message_id,a.message_id)
          AND c.canonical_message_id IS NULL AND c.invocation_id=a.invocation_id
          AND c.digest=a.digest AND c.accept_until=a.accept_until
        WHERE a.namespace=:ns AND a.tenant=:tenant AND a.source_id=:src AND a.target_id=:dst AND a.message_id=:msg
    """.trimIndent(), scope.params() + ("msg" to id.messageId)).singleOrNull()?.also {
        if (!it.boolean("valid_binding")) throw InboxUnavailable()
    }

    private fun Row.receipt(id: DeliveryIdentity, acceptUntil: Long): AsyncInboxReceipt {
        if (string("invocation_id") != id.invocationId || string("digest") != id.requestDigest ||
            long("accept_until") != acceptUntil) throw DeliveryConflict()
        val result = stringOrNull("result")
        val rejection = stringOrNull("rejection")
        val state = when {
            rejection != null -> AsyncInboxState.FAILED
            result != null -> AsyncInboxState.SUCCEEDED
            else -> AsyncInboxState.RECEIVED
        }
        return AsyncInboxReceipt(id, string("rid"), state, result, rejection)
    }

    private fun validate(id: DeliveryIdentity) {
        require(id.protocolVersion == 1 && id.namespace == scope.namespace && id.tenant == scope.tenant &&
            id.source == scope.source && id.target == scope.target)
        require(listOf(id.messageId, id.invocationId).all { it.length in 1..128 && '\u0000' !in it })
        require(id.requestDigest.length == 64 && id.requestDigest.all { it in '0'..'9' || it in 'a'..'f' })
    }

    private fun requireInline(value: String) {
        require(value.length <= 65536 && '\u0000' !in value && value.encodeToByteArray().size <= 65536)
    }
}

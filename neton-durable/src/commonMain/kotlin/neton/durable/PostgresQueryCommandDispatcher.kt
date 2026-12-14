package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import kotlin.random.Random
import kotlin.time.TimeSource

internal const val QUERY_ENVELOPE = """encode(sha256(convert_to(jsonb_build_array(t.operation_id,t.target_id,t.message_id,
    t.request_digest,t.query_wire,t.accept_until,t.command_trace_id,t.command_parent_span_id)::text,'UTF8')),'hex')"""

// A drain can shorten a lease while HTTP is in flight, but cannot enlarge it or rewrite the intent.
internal const val QUERY_EXCLUSIVE = "NOT EXISTS (SELECT FROM nd_outbox event WHERE event.operation_id=t.operation_id)"

internal const val QUERY_SETTLEMENT = """
    $QUERY_EXCLUSIVE AND
    t.query_dispatch->>'token'=:token AND $QUERY_ENVELOPE=:envelope
    AND (t.query_dispatch-'leaseUntil')=(CAST(:dispatch AS jsonb)-'leaseUntil')
    AND (t.query_dispatch->>'leaseUntil')::bigint<=(CAST(:dispatch AS jsonb)->>'leaseUntil')::bigint
"""

/** Sends queued QUERY intents and separately polls their pinned authoritative result endpoints. */
class PostgresQueryCommandDispatcher(private val db: DbContext, private val scope: OutboxScope,
    writer: OutboxWriter, private val transport: NetonHttpQueryCommandTransport) {
    init { require(db.dialect is PostgresDialect) }

    private val bridge = DurableTransactionBridge(db, writer)
    private val results = SenderTargetResults(db, scope, writer)
    private val args = mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller)
    private val lookupTargets = transport.lookupTargets(scope).takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }

    /** Own this coroutine and cancel/join it before closing the transport or database. */
    suspend fun run(onWorkerFailure: () -> Unit = {}) = run(onWorkerFailure, onWorkerFailure)

    /** Report disk exhaustion separately without changing durable state or the original retry schedule. */
    suspend fun run(onStoragePaused: () -> Unit, onWorkerFailure: () -> Unit) {
        check(!db.inTransaction())
        db.transaction {
            limitDurableWaits()
            fetchAll("SELECT query_dispatch,command_trace_id,command_parent_span_id FROM nd_result_target LIMIT 0")
        }
        // Keep one in-flight operation. A failed send transaction must not suppress
        // reconciliation of already handed-off commands (or reset its backoff).
        val sends = DispatchLane(onWorkerFailure)
        val polls = DispatchLane(onWorkerFailure)
        val sweep = SweepScan()
        var storageBackoff = 50L
        while (true) {
            try {
                val sent = sends.attempt { dispatch(onWorkerFailure, sweep, sends.scan) }
                val polled = lookupTargets != null && polls.attempt { pollResult(onWorkerFailure, polls.scan) }
                if (!sent && !polled) delay(100)
                storageBackoff = 50
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutboxWriterUnavailable) {
                delay(250)
            } catch (_: DurableStoragePaused) {
                currentCoroutineContext().ensureActive()
                reportWorkerFailure(onStoragePaused)
                delay(workerRecoveryDelay(storageBackoff))
                storageBackoff = (storageBackoff * 2).coerceAtMost(5_000)
            }
        }
    }

    private class DispatchLane(private val onFailure: () -> Unit) {
        val scan = ClaimScan()
        private var backoff = 50L
        private var failedAt: kotlin.time.TimeMark? = null
        private var retryMillis = 0L

        suspend fun attempt(work: suspend () -> Boolean): Boolean {
            currentCoroutineContext().ensureActive()
            if (failedAt?.let { it.elapsedNow().inWholeMilliseconds < retryMillis } == true) return false
            return try {
                val progressed = work()
                failedAt = null
                backoff = 50
                progressed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (closed: OutboxWriterUnavailable) {
                throw closed
            } catch (paused: DurableStoragePaused) {
                throw paused
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                reportWorkerFailure(onFailure)
                failedAt = TimeSource.Monotonic.markNow()
                retryMillis = workerRecoveryDelay(backoff)
                backoff = (backoff * 2).coerceAtMost(5_000)
                false
            }
        }
    }

    private fun Row.claimKey() = mapOf("id" to string("id"), "target" to string("target_id"),
        "token" to string("token"), "dispatch" to string("expected"), "envelope" to string("envelope"))

    private data class SweepCursor(val until: Long, val id: String, val target: String)

    private class SweepScan {
        var isolate = false
        var after: SweepCursor? = null
    }

    private data class ClaimCursor(val due: Long, val id: String, val target: String)

    private class ClaimScan {
        var isolate = false
        var after: ClaimCursor? = null
    }

    private suspend fun claim(onWorkerFailure: () -> Unit, scan: ClaimScan, sweep: SweepScan? = null,
        lookups: String? = null): Row? {
        currentCoroutineContext().ensureActive()
        var isolated = false
        suspend fun DbContext.checkedClaim(): Row? {
            val row = acquire(scan, lookups) ?: return null
            check(row.boolean("installed")) { "QUERY claim skipped a locked target" }
            flushDurableWrites()
            val id = row.string("id")
            check(fetchAll("SELECT 1 FROM nd_result_target t WHERE $intact", row.claimKey()).size == 1)
            if (hasCompleteSenderPlan(id)) return row
            // No wire left the process. Undo the provisional send attempt, never a prior handoff.
            val isolation = fetchAll("""
                WITH invalid AS MATERIALIZED (
                    SELECT t.operation_id,t.target_id,$envelope AS envelope,
                    (t.query_dispatch-'token'-'leaseUntil'-'nextPollAt') || jsonb_build_object(
                        'state','NEEDS_ATTENTION','lastFailure','PLAN_INTEGRITY',
                        'attempts',(t.query_dispatch->>'attempts')::integer -
                            CASE WHEN t.query_dispatch->>'state'='LEASED' THEN 1 ELSE 0 END) AS expected
                    FROM nd_result_target t WHERE $intact
                )
                $isolateTargets
            """.trimIndent(), row.claimKey()).single()
            check(isolation.stringOrNull("proof") != null)
            verifyIsolation(isolation)
            isolated = true
            return null
        }
        var swept = false
        val claimed = bridge.standalone(write = true) {
            currentCoroutineContext().ensureActive()
            val exhausted = sweep?.let { sweepExhausted(it) }
            swept = exhausted?.stringOrNull("proof") != null
            val candidate = checkedClaim()
            // Both claim and PLAN_INTEGRITY triggers can rewrite earlier quarantines.
            if (exhausted != null) verifyIsolation(exhausted)
            candidate
        }
        // Restart at the head after commit, including an empty pass, so repaired keys cannot starve.
        scan.isolate = false
        scan.after = null
        if (sweep != null && (!swept || sweep.after == null)) {
            sweep.isolate = false
            sweep.after = null
        }
        if (isolated) reportWorkerFailure(onWorkerFailure)
        return claimed
    }

    private suspend fun renew(key: Map<String, String>, poll: Boolean): Map<String, String>? =
        bridge.settleEvidence {
            val window = if (poll) "s.retention_until" else "t.accept_until"
            val row = fetchAll("""
                SELECT w.drain_deadline IS NOT NULL AS draining,
                    (t.query_dispatch->>'leaseUntil')::bigint AS previous,
                    LEAST($now+10000,$window*1000) AS proposed
                FROM nd_result_target t JOIN nd_submission s USING(operation_id)
                CROSS JOIN nd_outbox_writer w WHERE w.singleton AND $owned AND $QUERY_SETTLEMENT
                  AND NOT s.details_compacted AND $window*1000>$now
                  AND (t.query_dispatch->>'leaseUntil')::bigint>$now
                  AND (w.drain_deadline IS NULL OR w.drain_deadline>clock_timestamp())
                  AND (w.drain_deadline IS NOT NULL OR t.query_dispatch=CAST(:dispatch AS jsonb))
                  AND NOT EXISTS(SELECT 1 FROM nd_remote_result r
                      WHERE r.operation_id=t.operation_id AND r.target_id=t.target_id)
                FOR UPDATE OF t
            """.trimIndent(), key).singleOrNull() ?: return@settleEvidence null
            val previous = row.long("previous")
            val proposed = row.long("proposed")
            if (row.boolean("draining") || proposed <= previous) return@settleEvidence key
            val patch = if (poll) """{"leaseUntil":$proposed,"nextPollAt":$proposed}"""
                else """{"leaseUntil":$proposed}"""
            currentCoroutineContext().ensureActive()
            val expected = fetchAll("""
                UPDATE nd_result_target t SET query_dispatch=t.query_dispatch || CAST(:patch AS jsonb)
                WHERE $intact AND (t.query_dispatch->>'leaseUntil')::bigint>$now
                RETURNING (CAST(:dispatch AS jsonb) || CAST(:patch AS jsonb))::text AS expected
            """.trimIndent(), key + ("patch" to patch)).single().string("expected")
            val renewed = key + ("dispatch" to expected)
            flushDurableWrites()
            check(fetchAll("""
                SELECT 1 FROM nd_result_target t WHERE $intact AND $now<CAST(:previousMillis AS bigint)
            """.trimIndent(), renewed + ("previousMillis" to previous)).size == 1)
            renewed
        }

    private suspend fun DbContext.verifyIsolation(isolation: Row) {
        check(isolation.boolean("intact")) { "QUERY isolation skipped a locked target" }
        val proof = isolation.stringOrNull("proof") ?: return
        flushDurableWrites()
        check(fetchAll("""
            SELECT 1 FROM jsonb_to_recordset(CAST(:proof AS jsonb))
                AS i(operation_id uuid,target_id text,envelope text,expected jsonb)
            LEFT JOIN nd_result_target t USING(operation_id,target_id)
            WHERE NOT $QUERY_EXCLUSIVE OR t.query_dispatch IS DISTINCT FROM i.expected OR $envelope IS DISTINCT FROM i.envelope
            LIMIT 1
        """.trimIndent(), mapOf("proof" to proof)).isEmpty()) { "QUERY isolation changed a locked target" }
    }

    private suspend fun DbContext.sweepExhausted(scan: SweepScan): Row? {
        val single = scan.isolate
        val after = scan.after
        // Stay in single-row mode if any part of this transaction fails, including commit.
        scan.isolate = true
        val suffix = if (after == null) "" else """
            AND (t.accept_until,t.operation_id,t.target_id) > (CAST(:until AS bigint),CAST(:id AS uuid),:target)
        """
        val selection = """
            SELECT t.operation_id,t.target_id,t.accept_until,$envelope AS envelope,
                jsonb_build_object('state','NEEDS_ATTENTION',
                    'attempts',coalesce((t.query_dispatch->>'attempts')::integer,0),
                    'lastFailure',CASE WHEN t.accept_until*1000<=$now THEN 'DEADLINE_ELAPSED'
                        ELSE 'ATTEMPTS_EXHAUSTED' END) AS expected
            FROM nd_result_target t JOIN nd_result_plan p USING (operation_id)
            WHERE $scopeSql AND $QUERY_EXCLUSIVE AND t.query_wire IS NOT NULL
              AND coalesce(t.query_dispatch->>'state','RETRY') IN ('RETRY','LEASED')
              AND coalesce((t.query_dispatch->>'leaseUntil')::bigint,0)<=$now
              AND (t.accept_until*1000<=$now OR coalesce((t.query_dispatch->>'attempts')::integer,0)>=8)
              $suffix
            ORDER BY t.accept_until,t.operation_id,t.target_id
            LIMIT ${if (single) 1 else 32} FOR UPDATE OF t SKIP LOCKED
        """.trimIndent()
        if (!single) return fetchAll("""
            WITH invalid AS MATERIALIZED ($selection)
            $isolateTargets
        """.trimIndent(), args).single()

        val params = if (after == null) args else args + mapOf("until" to after.until,
            "id" to after.id, "target" to after.target)
        val locked = fetchAll("""
            SELECT i.accept_until,i.operation_id::text AS id,i.target_id,to_jsonb(i)::text AS item
            FROM ($selection) i
        """.trimIndent(), params).singleOrNull() ?: return null
        // Advance before UPDATE: even a trigger exception must not pin this worker to the same row.
        scan.after = SweepCursor(locked.long("accept_until"), locked.string("id"), locked.string("target_id"))
        return fetchAll("""
            WITH invalid AS MATERIALIZED (
                SELECT * FROM jsonb_to_record(CAST(:item AS jsonb))
                    AS i(operation_id uuid,target_id text,envelope text,expected jsonb)
            )
            $isolateTargets
        """.trimIndent(), mapOf("item" to locked.string("item"))).single()
    }

    private suspend fun DbContext.acquire(scan: ClaimScan, lookups: String?): Row? {
        val poll = lookups != null
        val params = if (lookups == null) args else args + ("lookups" to lookups)
        val dueAt = if (poll) "coalesce((t.query_dispatch->>'nextPollAt')::bigint,0)"
            else "coalesce((t.query_dispatch->>'nextAt')::bigint,0)"
        val eligibility = if (poll) """
            t.query_dispatch->>'state'='HANDED_OFF'
            AND t.target_id IN (SELECT jsonb_array_elements_text(CAST(:lookups AS jsonb)))
            AND NOT s.details_compacted AND s.retention_until*1000>$now
        """ else """
            t.accept_until*1000>$now AND coalesce((t.query_dispatch->>'attempts')::integer,0)<8
            AND coalesce(t.query_dispatch->>'state','RETRY') IN ('RETRY','LEASED')
            AND coalesce((t.query_dispatch->>'leaseUntil')::bigint,0)<=$now
        """
        fun selection(filter: String) = """
            FROM nd_result_target t JOIN nd_result_plan p USING (operation_id)
            ${if (poll) "JOIN nd_submission s USING (operation_id)" else ""}
            WHERE $scopeSql AND $QUERY_EXCLUSIVE AND t.query_wire IS NOT NULL AND $eligibility
              AND $dueAt<=$now
              AND NOT EXISTS(SELECT 1 FROM nd_remote_result r WHERE r.operation_id=t.operation_id AND r.target_id=t.target_id)
              AND NOT EXISTS(SELECT 1 FROM nd_result_target live JOIN nd_result_plan p USING (operation_id)
                WHERE $scopeSql AND (live.query_dispatch->>'leaseUntil')::bigint>$now)
              $filter
            ORDER BY $dueAt,t.operation_id,t.target_id
            LIMIT 1 FOR UPDATE OF t SKIP LOCKED
        """

        // Arm recovery before UPDATE and keep it armed through deferred checks and commit.
        val recovery = scan.isolate
        scan.isolate = true
        val locked = if (recovery) {
            val after = scan.after
            val suffix = if (after == null) "" else """
                AND ($dueAt,t.operation_id,t.target_id) > (CAST(:due AS bigint),CAST(:id AS uuid),:target)
            """
            val keys = if (after == null) params else params + mapOf("due" to after.due,
                "id" to after.id, "target" to after.target)
            val key = fetchAll("""
                SELECT $dueAt AS scheduled,t.operation_id::text AS id,t.target_id
                ${selection(suffix)}
            """.trimIndent(), keys).singleOrNull() ?: return null
            ClaimCursor(key.long("scheduled"), key.string("id"), key.string("target_id")).also { scan.after = it }
        } else null

        val filter = if (locked == null) "" else "AND t.operation_id=CAST(:id AS uuid) AND t.target_id=:target"
        val claimParams = if (locked == null) params else params + mapOf("id" to locked.id, "target" to locked.target)
        val lease = if (poll) """
            t.query_dispatch||jsonb_build_object(
                'token',gen_random_uuid(),'leaseUntil',LEAST($now+10000,s.retention_until*1000),
                'nextPollAt',LEAST($now+10000,s.retention_until*1000))
        """ else """
            jsonb_build_object('state','LEASED',
                'attempts',coalesce((t.query_dispatch->>'attempts')::integer,0)+1,
                'token',gen_random_uuid(),'leaseUntil',LEAST($now+10000,t.accept_until*1000))
        """
        val detail = if (poll) "due.claim->>'receiptId' AS receipt_id" else "(due.claim->>'attempts')::integer AS attempts"
        return fetchAll("""
            WITH due AS MATERIALIZED (
                SELECT t.operation_id,t.target_id,t.message_id,t.request_digest,p.invocation_id,$envelope AS envelope,
                    t.query_wire,t.accept_until,t.command_trace_id,t.command_parent_span_id,$lease AS claim
                ${selection(filter)}
            ), claimed AS (
                UPDATE nd_result_target t SET query_dispatch=due.claim
                FROM due WHERE t.operation_id=due.operation_id AND t.target_id=due.target_id
                RETURNING due.operation_id::text AS id,due.target_id,due.query_wire,due.accept_until,
                    due.command_trace_id,due.command_parent_span_id,
                    due.claim::text AS expected,due.envelope,due.claim->>'token' AS token,$detail,
                    due.message_id,due.request_digest,due.invocation_id
            )
            SELECT claimed.*,claimed.id IS NOT NULL AS installed
            FROM due LEFT JOIN claimed ON claimed.id=due.operation_id::text AND claimed.target_id=due.target_id
        """.trimIndent(), claimParams).singleOrNull()
    }

    private suspend fun dispatch(onWorkerFailure: () -> Unit, sweep: SweepScan, scan: ClaimScan): Boolean {
        val row = claim(onWorkerFailure, scan, sweep) ?: return false
        val command = Json.decodeFromString<DurableQueryCommand>(row.string("query_wire"))
        check(command.identity == DeliveryIdentity(1, scope.namespace, scope.tenant, scope.caller, row.string("target_id"),
            row.string("message_id"), row.string("invocation_id"), row.string("request_digest")) &&
            command.acceptUntil == row.long("accept_until") &&
            (command.callbackOperationId == null || command.callbackOperationId == row.string("id")))
        val mark = TimeSource.Monotonic.markNow()
        val budget = bridge.standalone(write = false) {
            fetchAll("""
                SELECT LEAST(t.accept_until*1000,(t.query_dispatch->>'leaseUntil')::bigint,
                    floor(extract(epoch FROM w.drain_deadline)*1000)::bigint)-$now AS millis
                FROM nd_result_target t CROSS JOIN nd_outbox_writer w WHERE w.singleton AND $intact
                  AND NOT EXISTS(SELECT 1 FROM nd_remote_result r WHERE r.operation_id=t.operation_id AND r.target_id=t.target_id)
            """.trimIndent(), row.claimKey()).singleOrNull()?.long("millis")
        } ?: return true
        val remaining = (budget - mark.elapsedNow().inWholeMilliseconds).coerceAtMost(5_000)
        if (remaining <= 0) return true
        val (key, receipt) = withDispatchLease(row.claimKey(), 1_000, remaining, { renew(it, poll = false) }) {
            row.withTrace { transport.deliver(command) }
        } ?: return true
        currentCoroutineContext().ensureActive()
        val attempts = row.int("attempts")
        val cap = (250L shl (attempts - 1)).coerceAtMost(5_000)
        settleOwned(key, poll = false, next = """
            jsonb_strip_nulls(jsonb_build_object(
                'state',CASE WHEN CAST(:receipt AS text) IS NOT NULL THEN 'HANDED_OFF'
                      WHEN :attempts>=8 THEN 'NEEDS_ATTENTION' ELSE 'RETRY' END,
                'attempts',CAST(:attempts AS integer),'receiptId',CAST(:receipt AS text),
                'lastFailure',CASE WHEN CAST(:receipt AS text) IS NOT NULL THEN NULL
                      WHEN :attempts>=8 THEN 'ATTEMPTS_EXHAUSTED' ELSE 'UNCONFIRMED' END,
                'nextAt',CASE WHEN CAST(:receipt AS text) IS NULL THEN $now+CAST(:delay AS bigint) END))
        """.trimIndent(), values = mapOf("receipt" to receipt?.receiptId, "attempts" to attempts,
            "delay" to Random.nextLong(cap / 2, cap + 1)))
        return true
    }

    private suspend fun pollResult(onWorkerFailure: () -> Unit, scan: ClaimScan): Boolean {
        val lookups = lookupTargets ?: return false
        val row = claim(onWorkerFailure, scan, lookups = lookups) ?: return false
        val command = Json.decodeFromString<DurableQueryCommand>(row.string("query_wire"))
        check(command.identity == DeliveryIdentity(1, scope.namespace, scope.tenant, scope.caller, row.string("target_id"),
            row.string("message_id"), row.string("invocation_id"), row.string("request_digest")) &&
            command.acceptUntil == row.long("accept_until") &&
            (command.callbackOperationId == null || command.callbackOperationId == row.string("id")))
        val mark = TimeSource.Monotonic.markNow()
        val budget = bridge.standalone(write = false) {
            fetchAll("""
                SELECT LEAST(s.retention_until*1000,(t.query_dispatch->>'leaseUntil')::bigint,
                    floor(extract(epoch FROM w.drain_deadline)*1000)::bigint)-$now AS millis
                FROM nd_result_target t JOIN nd_submission s USING (operation_id)
                CROSS JOIN nd_outbox_writer w WHERE w.singleton AND $intact
            """.trimIndent(), row.claimKey()).singleOrNull()?.long("millis")
        } ?: return true
        val remaining = (budget - mark.elapsedNow().inWholeMilliseconds).coerceAtMost(5_000)
        if (remaining <= 0) return true
        val (key, receipt) = withDispatchLease(row.claimKey(), 1_000, remaining, { renew(it, poll = true) }) {
            row.withTrace { transport.query(command) }
        } ?: return true
        currentCoroutineContext().ensureActive()
        if (receipt != null && receipt.receiptId == row.string("receipt_id") && receipt.state != AsyncInboxState.RECEIVED) {
            results.settlePolled(row.string("id"), InboxResultTarget(command.identity, command.acceptUntil), receipt, key)
        }
        settleOwned(key, poll = true, next = """
            (t.query_dispatch-'token'-'leaseUntil')||jsonb_build_object(
                'nextPollAt',LEAST($now+CAST(:delay AS bigint),s.retention_until*1000))
        """.trimIndent(), values = mapOf("delay" to Random.nextLong(500, 1001)))
        return true
    }

    private suspend fun settleOwned(key: Map<String, Any>, poll: Boolean, next: String, values: Map<String, Any?>) {
        bridge.settleEvidence {
            // Pin the exact decision before any trigger can change the receipt, attempts or next deadline.
            val window = if (poll) "s.retention_until" else "t.accept_until"
            val phase = if (poll) "t.query_dispatch->>'state'='HANDED_OFF' AND NOT s.details_compacted"
                else "t.query_dispatch->>'state'='LEASED'"
            val decision = fetchAll("""
                SELECT LEAST((t.query_dispatch->>'leaseUntil')::bigint, $window * 1000,
                    floor(extract(epoch FROM w.drain_deadline)*1000)::bigint) AS cutoff,
                    ($next)::text AS expected
                FROM nd_result_target t JOIN nd_submission s USING(operation_id)
                CROSS JOIN nd_outbox_writer w WHERE w.singleton AND $owned AND $phase AND $QUERY_SETTLEMENT FOR UPDATE OF t
            """.trimIndent(), key + values).singleOrNull() ?: return@settleEvidence
            val args = key + mapOf("cutoff" to decision.long("cutoff"), "expected" to decision.string("expected"))
            check(execute("""
                UPDATE nd_result_target t SET query_dispatch=CAST(:expected AS jsonb)
                FROM nd_submission s, nd_outbox_writer w
                WHERE w.singleton AND s.operation_id=t.operation_id AND $owned AND $phase AND $QUERY_SETTLEMENT
                  AND $now<CAST(:cutoff AS bigint) AND $now<$window * 1000
                  AND (w.drain_deadline IS NULL OR w.drain_deadline>clock_timestamp())
            """.trimIndent(), args) == 1L) { "QUERY settlement lost the locked lease" }
            flushDurableWrites()
            check(fetchAll("""
                SELECT 1 FROM nd_result_target t WHERE t.operation_id=CAST(:id AS uuid)
                  AND t.target_id=:target AND t.query_dispatch=CAST(:expected AS jsonb)
                  AND $QUERY_EXCLUSIVE AND $QUERY_ENVELOPE=:envelope
                  AND t.query_dispatch->>'token' IS NULL AND t.query_dispatch->>'leaseUntil' IS NULL
                  AND $now<CAST(:cutoff AS bigint)
            """.trimIndent(), args - "token" - "dispatch").size == 1)
        }
    }

    private suspend fun <T> Row.withTrace(work: suspend () -> T): T {
        return withDeliveryParent(stringOrNull("command_trace_id"), stringOrNull("command_parent_span_id")) { work() }
    }

    private companion object {
        // Compare the locked intent, not RETURNING values that a trigger could already have changed.
        const val isolateTargets = """
            , isolated AS (
                UPDATE nd_result_target t SET query_dispatch=i.expected
                FROM invalid i WHERE t.operation_id=i.operation_id AND t.target_id=i.target_id
                RETURNING t.operation_id,t.target_id
            )
            SELECT jsonb_agg(to_jsonb(i))::text AS proof,
                NOT EXISTS (SELECT operation_id,target_id FROM invalid EXCEPT SELECT * FROM isolated) AS intact
            FROM invalid i
        """
        const val scopeSql = "p.namespace=:ns AND p.tenant=:tenant AND p.caller_scope=:caller"
        const val now = "floor(extract(epoch FROM clock_timestamp())*1000)::bigint"
        const val owned = "$QUERY_EXCLUSIVE AND t.operation_id=CAST(:id AS uuid) AND t.target_id=:target AND t.query_dispatch->>'token'=:token"
        const val envelope = QUERY_ENVELOPE
        const val intact = "$owned AND t.query_dispatch=CAST(:dispatch AS jsonb) AND $envelope=:envelope"
    }
}

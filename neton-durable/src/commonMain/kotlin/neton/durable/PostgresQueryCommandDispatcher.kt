package neton.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import kotlin.random.Random
import kotlin.time.TimeSource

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
        var backoff = 50L
        while (true) {
            try {
                val sent = dispatch(onWorkerFailure)
                val polled = pollResult(onWorkerFailure)
                if (!sent && !polled) delay(100)
                backoff = 50
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutboxWriterUnavailable) {
                delay(250)
            } catch (failure: Exception) {
                reportWorkerFailure(if (failure is DurableStoragePaused) onStoragePaused else onWorkerFailure)
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(5_000)
            }
        }
    }

    private fun Row.claimKey() = mapOf("id" to string("id"), "target" to string("target_id"),
        "token" to string("token"), "dispatch" to string("expected"), "envelope" to string("envelope"))

    private suspend fun claim(onWorkerFailure: () -> Unit, acquire: suspend DbContext.() -> Row?): Row? {
        var isolated = false
        val claimed = bridge.standalone(write = true) {
            val row = acquire() ?: return@standalone null
            val id = row.string("id")
            check(fetchAll("SELECT 1 FROM nd_result_target t WHERE $intact", row.claimKey()).size == 1)
            if (hasCompleteSenderPlan(id)) return@standalone row
            // No wire left the process. Undo the provisional send attempt, never a prior handoff.
            check(execute("""
                UPDATE nd_result_target t SET query_dispatch=
                    (t.query_dispatch-'token'-'leaseUntil'-'nextPollAt') || jsonb_build_object(
                        'state','NEEDS_ATTENTION','lastFailure','PLAN_INTEGRITY',
                        'attempts',(t.query_dispatch->>'attempts')::integer -
                            CASE WHEN t.query_dispatch->>'state'='LEASED' THEN 1 ELSE 0 END)
                WHERE $owned
            """.trimIndent(), mapOf("id" to id, "target" to row.string("target_id"), "token" to row.string("token"))) == 1L)
            isolated = true
            null
        }
        if (isolated) reportWorkerFailure(onWorkerFailure)
        return claimed
    }

    private suspend fun dispatch(onWorkerFailure: () -> Unit): Boolean {
        val row = claim(onWorkerFailure) {
            execute("""
                WITH exhausted AS (
                    SELECT t.operation_id,t.target_id FROM nd_result_target t JOIN nd_result_plan p USING (operation_id)
                    WHERE $scopeSql AND t.query_wire IS NOT NULL
                      AND coalesce(t.query_dispatch->>'state','RETRY') IN ('RETRY','LEASED')
                      AND coalesce((t.query_dispatch->>'leaseUntil')::bigint,0)<=$now
                      AND (t.accept_until*1000<=$now OR coalesce((t.query_dispatch->>'attempts')::integer,0)>=8)
                    ORDER BY t.accept_until,t.operation_id,t.target_id
                    LIMIT 32 FOR UPDATE OF t SKIP LOCKED
                )
                UPDATE nd_result_target t SET query_dispatch=jsonb_build_object('state','NEEDS_ATTENTION',
                    'attempts',coalesce((t.query_dispatch->>'attempts')::integer,0),
                    'lastFailure',CASE WHEN t.accept_until*1000<=$now THEN 'DEADLINE_ELAPSED' ELSE 'ATTEMPTS_EXHAUSTED' END)
                FROM exhausted WHERE t.operation_id=exhausted.operation_id AND t.target_id=exhausted.target_id
            """.trimIndent(), args)
            fetchAll("""
                WITH due AS (
                    SELECT t.operation_id,t.target_id,t.message_id,t.request_digest,p.invocation_id,$envelope AS envelope,
                        t.query_wire,t.accept_until,t.command_trace_id,t.command_parent_span_id,
                        jsonb_build_object('state','LEASED',
                            'attempts',coalesce((t.query_dispatch->>'attempts')::integer,0)+1,
                            'token',gen_random_uuid(),'leaseUntil',LEAST($now+10000,t.accept_until*1000)) AS claim
                    FROM nd_result_target t JOIN nd_result_plan p USING (operation_id)
                    WHERE $scopeSql AND t.query_wire IS NOT NULL AND t.accept_until*1000>$now
                      AND coalesce((t.query_dispatch->>'attempts')::integer,0)<8
                      AND coalesce(t.query_dispatch->>'state','RETRY') IN ('RETRY','LEASED')
                      AND coalesce((t.query_dispatch->>'nextAt')::bigint,0)<=$now
                      AND coalesce((t.query_dispatch->>'leaseUntil')::bigint,0)<=$now
                      AND NOT EXISTS(SELECT 1 FROM nd_remote_result r WHERE r.operation_id=t.operation_id AND r.target_id=t.target_id)
                      AND NOT EXISTS (
                          SELECT 1 FROM nd_result_target live JOIN nd_result_plan p USING (operation_id)
                          WHERE $scopeSql AND (live.query_dispatch->>'leaseUntil')::bigint>$now)
                    ORDER BY coalesce((t.query_dispatch->>'nextAt')::bigint,0),t.operation_id,t.target_id
                    LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                ) UPDATE nd_result_target t SET query_dispatch=due.claim
                FROM due WHERE t.operation_id=due.operation_id AND t.target_id=due.target_id
                RETURNING due.operation_id::text AS id,due.target_id,due.query_wire,due.accept_until,
                    due.command_trace_id,due.command_parent_span_id,
                    due.claim::text AS expected,due.envelope,due.claim->>'token' AS token,
                    (due.claim->>'attempts')::integer AS attempts,
                    due.message_id,due.request_digest,due.invocation_id
            """.trimIndent(), args).singleOrNull()
        } ?: return false
        val command = Json.decodeFromString<DurableQueryCommand>(row.string("query_wire"))
        check(command.identity == DeliveryIdentity(1, scope.namespace, scope.tenant, scope.caller, row.string("target_id"),
            row.string("message_id"), row.string("invocation_id"), row.string("request_digest")) &&
            command.acceptUntil == row.long("accept_until") &&
            (command.callbackOperationId == null || command.callbackOperationId == row.string("id")))
        val key = mapOf<String, Any>("id" to row.string("id"), "target" to row.string("target_id"), "token" to row.string("token"))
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
        val receipt = if (remaining > 0) withTimeoutOrNull(remaining) { row.withTrace { transport.deliver(command) } } else null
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

    private suspend fun pollResult(onWorkerFailure: () -> Unit): Boolean {
        val lookups = lookupTargets ?: return false
        val row = claim(onWorkerFailure) {
            fetchAll("""
                WITH due AS (
                    SELECT t.operation_id,t.target_id,t.message_id,t.request_digest,p.invocation_id,$envelope AS envelope,
                        t.query_wire,t.accept_until,t.command_trace_id,t.command_parent_span_id,
                        t.query_dispatch||jsonb_build_object(
                            'token',gen_random_uuid(),'leaseUntil',LEAST($now+10000,s.retention_until*1000),
                            'nextPollAt',LEAST($now+10000,s.retention_until*1000)) AS claim
                    FROM nd_result_target t JOIN nd_result_plan p USING (operation_id) JOIN nd_submission s USING (operation_id)
                    WHERE $scopeSql AND t.query_dispatch->>'state'='HANDED_OFF' AND t.query_wire IS NOT NULL
                      AND t.target_id IN (SELECT jsonb_array_elements_text(CAST(:lookups AS jsonb)))
                      AND NOT s.details_compacted AND s.retention_until*1000>$now
                      AND coalesce((t.query_dispatch->>'nextPollAt')::bigint,0)<=$now
                      AND NOT EXISTS(SELECT 1 FROM nd_remote_result r WHERE r.operation_id=t.operation_id AND r.target_id=t.target_id)
                      AND NOT EXISTS(SELECT 1 FROM nd_result_target live JOIN nd_result_plan p USING (operation_id)
                        WHERE $scopeSql AND (live.query_dispatch->>'leaseUntil')::bigint>$now)
                    ORDER BY coalesce((t.query_dispatch->>'nextPollAt')::bigint,0),t.operation_id,t.target_id
                    LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                ) UPDATE nd_result_target t SET query_dispatch=due.claim
                FROM due WHERE t.operation_id=due.operation_id AND t.target_id=due.target_id
                RETURNING due.operation_id::text AS id,due.target_id,due.query_wire,due.accept_until,
                    due.command_trace_id,due.command_parent_span_id,
                    due.claim::text AS expected,due.envelope,due.claim->>'token' AS token,due.claim->>'receiptId' AS receipt_id,
                    due.message_id,due.request_digest,due.invocation_id
            """.trimIndent(), args + ("lookups" to lookups)).singleOrNull()
        } ?: return false
        val command = Json.decodeFromString<DurableQueryCommand>(row.string("query_wire"))
        check(command.identity == DeliveryIdentity(1, scope.namespace, scope.tenant, scope.caller, row.string("target_id"),
            row.string("message_id"), row.string("invocation_id"), row.string("request_digest")) &&
            command.acceptUntil == row.long("accept_until") &&
            (command.callbackOperationId == null || command.callbackOperationId == row.string("id")))
        val key = mapOf<String, Any>("id" to row.string("id"), "target" to row.string("target_id"), "token" to row.string("token"))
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
        val receipt = if (remaining > 0) withTimeoutOrNull(remaining) { row.withTrace { transport.query(command) } } else null
        if (receipt != null && receipt.receiptId == row.string("receipt_id") && receipt.state != AsyncInboxState.RECEIVED) {
            results.settlePolled(row.string("id"), InboxResultTarget(command.identity, command.acceptUntil), receipt, row.string("token"))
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
                    ($next)::text AS expected,t.command_trace_id,t.command_parent_span_id
                FROM nd_result_target t JOIN nd_submission s USING(operation_id)
                CROSS JOIN nd_outbox_writer w WHERE w.singleton AND $owned AND $phase FOR UPDATE OF t
            """.trimIndent(), key + values).singleOrNull() ?: return@settleEvidence
            val args = key + mapOf("cutoff" to decision.long("cutoff"), "expected" to decision.string("expected"))
            if (execute("""
                UPDATE nd_result_target t SET query_dispatch=CAST(:expected AS jsonb)
                FROM nd_submission s, nd_outbox_writer w
                WHERE w.singleton AND s.operation_id=t.operation_id AND $owned AND $phase
                  AND $now<CAST(:cutoff AS bigint) AND $now<$window * 1000
                  AND (w.drain_deadline IS NULL OR w.drain_deadline>clock_timestamp())
            """.trimIndent(), args) == 1L) check(fetchAll("""
                SELECT 1 FROM nd_result_target t WHERE t.operation_id=CAST(:id AS uuid)
                  AND t.target_id=:target AND t.query_dispatch=CAST(:expected AS jsonb)
                  AND t.command_trace_id IS NOT DISTINCT FROM CAST(:trace AS text)
                  AND t.command_parent_span_id IS NOT DISTINCT FROM CAST(:parent AS text)
                  AND t.query_dispatch->>'token' IS NULL AND t.query_dispatch->>'leaseUntil' IS NULL
                  AND $now<CAST(:cutoff AS bigint)
            """.trimIndent(), (args - "token") + mapOf("trace" to decision.stringOrNull("command_trace_id"),
                "parent" to decision.stringOrNull("command_parent_span_id"))).size == 1)
        }
    }

    private suspend fun <T> Row.withTrace(work: suspend () -> T): T {
        return withDeliveryParent(stringOrNull("command_trace_id"), stringOrNull("command_parent_span_id")) { work() }
    }

    private companion object {
        const val scopeSql = "p.namespace=:ns AND p.tenant=:tenant AND p.caller_scope=:caller"
        const val now = "floor(extract(epoch FROM clock_timestamp())*1000)::bigint"
        const val owned = "t.operation_id=CAST(:id AS uuid) AND t.target_id=:target AND t.query_dispatch->>'token'=:token"
        const val envelope = """encode(sha256(convert_to(jsonb_build_array(t.operation_id,t.target_id,t.message_id,
            t.request_digest,t.query_wire,t.accept_until,t.command_trace_id,t.command_parent_span_id)::text,'UTF8')),'hex')"""
        const val intact = "$owned AND t.query_dispatch=CAST(:dispatch AS jsonb) AND $envelope=:envelope"
    }
}

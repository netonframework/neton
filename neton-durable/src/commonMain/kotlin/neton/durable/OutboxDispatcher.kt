package neton.durable

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.time.TimeSource

/** Immutable Neton EVENT/NONE envelope. The transport must use a trusted route, never interpret destination as a URL. */
@Serializable
data class OutboxEvent(val identity: DeliveryIdentity, val destination: String, val subscriptionVersion: Int,
    val operationType: String, val schemaVersion: Int, val payload: String, val acceptUntil: Long, val executeUntil: Long) {
    internal fun digestInput(): String = JsonArray(listOf(
        JsonPrimitive("neton-outbox-event-v1"), JsonPrimitive("EVENT"), JsonPrimitive("NONE"),
        JsonPrimitive(identity.namespace), JsonPrimitive(identity.tenant), JsonPrimitive(identity.source),
        JsonPrimitive(identity.target), JsonPrimitive(identity.invocationId),
        JsonPrimitive(destination), JsonPrimitive(subscriptionVersion), JsonPrimitive(operationType),
        JsonPrimitive(schemaVersion), JsonPrimitive(payload), JsonPrimitive(acceptUntil), JsonPrimitive(executeUntil),
    )).toString()

    internal suspend fun digest(db: DbContext): String = db.fetchAll(
        "SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest", mapOf("input" to digestInput()),
    ).single().string("digest")
}

/** Resolve a trusted peer with persistent message deduplication, and return only authenticated protocol evidence. */
fun interface OutboxTransport {
    suspend fun deliver(event: OutboxEvent): DeliveryReceipt?
}

internal fun DeliveryReceipt.confirmsHandoff(expected: DeliveryIdentity): Boolean =
    identity == expected && resultVersion == 1 && receiptId.length in 1..128 && receiptId.all { it in '!'..'~' } &&
        (state == "RECEIVED" || state == "SUCCEEDED" || state == "FAILED")

private fun Row.unsignedEvent() =
    OutboxEvent(DeliveryIdentity(1, string("namespace"), string("tenant"), string("caller_scope"),
        string("target_id"), string("message_id"), string("wire_invocation_id"), ""), string("destination"),
        int("subscription_version"), string("operation_type"), int("schema_version"), string("payload"),
        long("accept_until"), long("execute_until"))

internal suspend fun Row.outboxEvent(db: DbContext): OutboxEvent {
    val event = unsignedEvent()
    return event.copy(identity = event.identity.copy(requestDigest = event.digest(db)))
}

/** The application authenticates the peer, checks the destination and supported schema before invoking this receiver. */
class OutboxEventReceiver(private val db: DbContext) {
    private val inbox = CommittedDelivery(db)

    suspend fun receive(event: OutboxEvent, effect: suspend DbContext.(OutboxEvent) -> Unit): DeliveryReceipt {
        validate(event)
        return inbox.receive(event.identity, event.acceptUntil) { effect(event) }
    }

    /** Absence is not proof that a delivery did not execute. Apply the same peer and scope checks as for receive. */
    suspend fun lookup(event: OutboxEvent): DeliveryReceipt? {
        validate(event)
        return inbox.lookup(event.identity, event.acceptUntil)
    }

    private suspend fun validate(event: OutboxEvent) {
        require(event.subscriptionVersion > 0 && event.schemaVersion > 0 && event.acceptUntil > 0 &&
            event.executeUntil >= event.acceptUntil && event.executeUntil <= 253_402_300_799L &&
            event.destination.length in 1..128 && event.operationType.length in 1..128 &&
            event.payload.length <= 16_384 && '\u0000' !in event.payload &&
            event.payload.encodeToByteArray(throwOnInvalidSequence = true).size <= 16_384)
        if (event.digest(db) != event.identity.requestDigest) throw DeliveryConflict()
    }
}

/**
 * The worker never retains a database session while sending. Cancellation leaves the lease recoverable.
 * Ordinary [onWorkerFailure] exceptions cannot stop recovery; cancellation is propagated.
 */
class OutboxDispatcher(private val db: DbContext, private val writer: OutboxWriter,
    private val transport: OutboxTransport, private val concurrency: Int = 2, private val maxAttempts: Int = 8,
    private val pollMillis: Long = 250, private val sendMillis: Long = 5_000, private val leaseMillis: Long = 15_000,
    private val initialBackoffMillis: Long = 250, private val maxBackoffMillis: Long = 30_000,
    private val onWorkerFailure: () -> Unit = {}) {
    init {
        require(db.dialect is PostgresDialect && concurrency in 1..64 && maxAttempts in 1..32)
        require(pollMillis in 10..60_000 && sendMillis in 50..<leaseMillis && leaseMillis in 100..120_000)
        require(initialBackoffMillis in 10..maxBackoffMillis && maxBackoffMillis <= 120_000)
    }

    /** Start one lifecycle-owned runner per service instance; cancel and join it before closing the client/pool. */
    suspend fun run() = run(onStoragePaused = onWorkerFailure)

    /** Report durable claim or settlement storage exhaustion separately from other worker failures. */
    suspend fun run(onStoragePaused: () -> Unit) {
        check(!db.inTransaction()) { "Outbox dispatch must not join a caller transaction" }
        // Fail early for a missing or incorrectly installed schema, before accepting worker traffic.
        dispatchTransaction {
            fetchAll("""
                SELECT o.lease_until,o.fanout_invocation_id,w.dispatch_limit,w.drain_deadline
                FROM nd_outbox o CROSS JOIN nd_outbox_writer w LIMIT 0
            """.trimIndent())
        }
        coroutineScope {
            repeat(concurrency) {
                launch {
                    var recoveryDelay = pollMillis.coerceAtMost(5_000)
                    val scan = DispatchScan()
                    while (currentCoroutineContext().isActive) {
                        try {
                            if (!dispatchOne(scan)) delay(pollMillis)
                            recoveryDelay = pollMillis.coerceAtMost(5_000)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            // A storage error may race shutdown; cancellation is not a worker failure.
                            currentCoroutineContext().ensureActive()
                            // A failed commit is ambiguous; wait, then recover via the persisted claim.
                            reportWorkerFailure(if (failure is DurableStoragePaused) onStoragePaused else onWorkerFailure)
                            delay(workerRecoveryDelay(recoveryDelay))
                            recoveryDelay = (recoveryDelay * 2).coerceAtMost(5_000)
                        }
                    }
                }
            }
        }
    }

    private data class Claim(val event: OutboxEvent, val attempts: Int, val trace: OutboxDeliveryTrace?,
        val key: Map<String, String>, val plans: Boolean)

    // Internal PostgreSQL comparison only. Keep both fan-out IDs, not just the wire invocation.
    private fun fingerprint(attempts: String) = """
        encode(sha256(convert_to(jsonb_build_array(
            o.namespace,o.tenant,o.caller_scope,o.target_id,o.message_id,o.operation_id,o.fanout_invocation_id,
            o.destination,o.subscription_version,o.operation_type,o.schema_version,o.payload,o.accept_until,o.execute_until,
            $attempts,o.replay_limit,o.delivery_trace_id,o.delivery_parent_span_id
        )::text,'UTF8')),'hex')
    """.trimIndent()
    private val claimFingerprint = fingerprint("o.attempts")
    private val nextFingerprint = fingerprint("o.attempts+1")
    private val groupIntact = outboxDeliveryIntact("o")
    // A drain may shorten a lease but cannot give an old worker more time to acknowledge.
    private val ownedClaim = """
        o.message_id=CAST(:message AS uuid) AND o.lease_token=CAST(:token AS uuid)
        AND o.delivery_state='LEASED' AND o.lease_until<=CAST(CAST(:granted AS text) AS timestamptz)
        AND o.next_attempt_at=CAST(CAST(:scheduled AS text) AS timestamptz)
        AND $claimFingerprint=:fingerprint AND $groupIntact
    """.trimIndent()

    private val binding = mapOf("resource" to writer.resourceId, "generation" to writer.generation)

    private suspend fun <T> dispatchTransaction(block: suspend DbContext.() -> T): T =
        durableStorageBoundary {
            db.transaction {
                limitDurableWaits(lockMillis = 2_000, statementMillis = leaseMillis.coerceAtMost(8_000).toInt())
                block().also { currentCoroutineContext().ensureActive() }
            }
        }

    private suspend fun DbContext.authoritative(claim: Boolean): Row? {
        return fetchAll("""
            SELECT dispatch_limit,ctid::text AS writer_tuple,
                to_regclass('nd_result_plan') IS NOT NULL AS plans_enabled
            FROM nd_outbox_writer WHERE singleton AND writable AND resource_id=:resource
              AND generation=:generation ${if (claim) "AND drain_deadline IS NULL" else ""}
              FOR ${if (claim) "UPDATE SKIP LOCKED" else "SHARE"}
        """.trimIndent(), binding).singleOrNull()
    }

    // Worker-local scheduling hints only. A failed UPDATE says nothing about which
    // member of the batch was bad, so revisit it one locked row at a time.
    private class DispatchScan {
        var isolated = false
        var after: Pair<String, String>? = null
        var probeClaim = false
        var claimAfter: Pair<String, String>? = null
    }

    private val expiredSelection = """
        message_id,CASE WHEN attempts=0 THEN 'EXPIRED_UNSENT' ELSE 'UNCONFIRMED' END AS outcome,
            encode(sha256(convert_to((to_jsonb(o)-'delivery_state'-'lease_token'-'lease_until'-'last_outcome')::text,
                'UTF8')),'hex') AS digest
        FROM nd_outbox o WHERE
        ((delivery_state IN ('READY','RETRY_WAIT')) OR (delivery_state='LEASED'
          AND LEAST(lease_until,to_timestamp(accept_until))<=clock_timestamp()))
        AND (attempts >= CASE WHEN replay_limit>0 THEN replay_limit ELSE :attempts END
            OR accept_until <= extract(epoch FROM clock_timestamp()))
    """.trimIndent()

    private suspend fun DbContext.sweepExpired(scan: DispatchScan, exclusive: String): String? {
        val selection = "$expiredSelection AND $exclusive"
        val params = mapOf("attempts" to maxAttempts)
        if (scan.isolated) {
            val cursor = scan.after
            val suffix = if (cursor == null) "" else """
                AND (next_attempt_at,message_id) > (CAST(CAST(:scheduled AS text) AS timestamptz),CAST(:id AS uuid))
            """
            val args = if (cursor == null) params else params + mapOf("scheduled" to cursor.first, "id" to cursor.second)
            val row = fetchAll("""
                WITH expired AS MATERIALIZED (
                    SELECT next_attempt_at::text AS scheduled,$selection $suffix
                    ORDER BY next_attempt_at,message_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                SELECT e.message_id::text AS id,e.scheduled,e.outcome,
                    jsonb_build_array(to_jsonb(e))::text AS proof FROM expired e
            """.trimIndent(), args).singleOrNull()
            if (row == null) {
                scan.after = null
                scan.isolated = false
                return null
            }
            // Advance before triggering immediate or deferred effects, even if they abort.
            scan.after = row.string("scheduled") to row.string("id")
            check(execute("""
                UPDATE nd_outbox SET delivery_state='QUARANTINED', lease_token=NULL, lease_until=NULL,
                    last_outcome=:outcome WHERE message_id=CAST(:id AS uuid)
            """.trimIndent(), mapOf("outcome" to row.string("outcome"), "id" to row.string("id"))) == 1L)
            return row.string("proof")
        }
        val quarantine = fetchAll("""
            WITH expired AS MATERIALIZED (
                SELECT $selection ORDER BY next_attempt_at,message_id LIMIT 64 FOR UPDATE SKIP LOCKED
            ), fenced AS (
                UPDATE nd_outbox o SET delivery_state='QUARANTINED', lease_token=NULL, lease_until=NULL,
                last_outcome=expired.outcome
                FROM expired WHERE o.message_id=expired.message_id RETURNING o.message_id
            )
            SELECT jsonb_agg(to_jsonb(e))::text AS proof,
                NOT EXISTS (SELECT message_id FROM expired EXCEPT SELECT message_id FROM fenced) AS intact
            FROM expired e
        """.trimIndent(), params).single()
        check(quarantine.boolean("intact")) { "EVENT quarantine skipped a locked delivery" }
        return quarantine.stringOrNull("proof")
    }

    private val eligible = """
        attempts < CASE WHEN replay_limit>0 THEN replay_limit ELSE :attempts END
        AND accept_until > extract(epoch FROM clock_timestamp())
        AND $groupIntact
        AND ((delivery_state IN ('READY','RETRY_WAIT') AND next_attempt_at <= clock_timestamp())
          OR (delivery_state='LEASED' AND lease_until <= clock_timestamp()))
    """.trimIndent()

    // Only after a failed claim: remember the locked key before even a BEFORE
    // trigger can abort. Recheck eligibility in the UPDATE under the same lock.
    private suspend fun DbContext.probeDue(scan: DispatchScan, exclusive: String): String? {
        val after = scan.claimAfter
        val suffix = if (after == null) "" else """
            AND (next_attempt_at,message_id) > (CAST(CAST(:scheduled AS text) AS timestamptz),CAST(:id AS uuid))
        """
        val args = mapOf("attempts" to maxAttempts) + if (after == null) emptyMap()
            else mapOf("scheduled" to after.first, "id" to after.second)
        val row = fetchAll("""
            SELECT message_id::text AS id,next_attempt_at::text AS scheduled
            FROM nd_outbox o WHERE $eligible AND $exclusive $suffix
            ORDER BY next_attempt_at,message_id LIMIT 1 FOR UPDATE SKIP LOCKED
        """.trimIndent(), args).singleOrNull()
        scan.claimAfter = row?.let { it.string("scheduled") to it.string("id") }
        return scan.claimAfter?.second
    }

    private suspend fun claim(scan: DispatchScan): Claim? = dispatchTransaction {
        // The shared writer binding serializes only short claim transactions, so the cap is cross-process.
        val admission = authoritative(claim = true) ?: return@dispatchTransaction null
        val limit = admission.int("dispatch_limit")
        currentCoroutineContext().ensureActive()
        val limits = mapOf("attempts" to maxAttempts, "lease" to leaseMillis)
        val plans = admission.boolean("plans_enabled")
        val exclusive = exclusiveEvent("o", plans, grouped = true)
        val proof = sweepExpired(scan, exclusive)
        if (fetchAll("""
            SELECT count(*) AS n FROM nd_outbox WHERE delivery_state='LEASED'
              AND LEAST(lease_until,to_timestamp(accept_until))>clock_timestamp()
        """.trimIndent())
            .single().long("n") >= limit) {
            verifyAdmission(admission, proof)
            return@dispatchTransaction null
        }
        val selected = if (scan.probeClaim) probeDue(scan, exclusive) else null
        if (scan.probeClaim && selected == null) {
            scan.probeClaim = false
            verifyAdmission(admission, proof)
            return@dispatchTransaction null
        }
        val restriction = if (selected == null) "" else "AND o.message_id=CAST(:selected AS uuid)"
        val row = fetchAll("""
            WITH dispatcher AS MATERIALIZED (SELECT set_config('neton.outbox_fanout_dispatch','1',true)), due AS MATERIALIZED (
                SELECT o.message_id,$nextFingerprint AS expected,o.next_attempt_at,gen_random_uuid() AS token,
                    LEAST(clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond',
                        to_timestamp(o.accept_until)) AS granted FROM nd_outbox o
                WHERE $eligible AND $exclusive $restriction
                ORDER BY next_attempt_at,message_id LIMIT 1 FOR UPDATE SKIP LOCKED
            ), claimed AS (
            UPDATE nd_outbox o SET delivery_state='LEASED', lease_token=due.token,
                lease_until=due.granted, attempts=o.attempts+1
            FROM due CROSS JOIN dispatcher WHERE o.message_id=due.message_id RETURNING o.namespace,o.tenant,o.caller_scope,o.target_id,
              o.message_id::text AS message_id,coalesce(o.fanout_invocation_id,o.operation_id)::text AS wire_invocation_id,
              o.destination,o.subscription_version,
              o.operation_type,o.schema_version,o.payload,o.accept_until,o.execute_until,due.token::text AS lease_token,o.attempts,
              due.granted::text AS granted,due.next_attempt_at::text AS scheduled,
              o.delivery_trace_id,o.delivery_parent_span_id,due.expected AS fingerprint,
              ($claimFingerprint=due.expected) AS intact
            )
            SELECT claimed.*,claimed.message_id IS NOT NULL AS installed
            FROM due LEFT JOIN claimed ON claimed.message_id=due.message_id::text
        """.trimIndent(), if (selected == null) limits else limits + ("selected" to selected)).singleOrNull()
        if (row == null) {
            verifyAdmission(admission, proof)
            return@dispatchTransaction null
        }
        check(row.boolean("installed")) { "EVENT claim skipped a locked delivery" }
        check(row.boolean("intact")) { "EVENT claim changed the selected delivery" }
        val event = row.unsignedEvent()
        val key = mapOf("message" to event.identity.messageId, "token" to row.string("lease_token"),
            "granted" to row.string("granted"), "scheduled" to row.string("scheduled"),
            "fingerprint" to row.string("fingerprint"))
        // Include deferred triggers in the wire digest check before commit.
        verifyAdmission(admission, proof)
        val digest = fetchAll("""
            SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest FROM nd_outbox o
            WHERE $ownedClaim AND $exclusive AND o.lease_until=CAST(CAST(:granted AS text) AS timestamptz)
        """.trimIndent(), key + ("input" to event.digestInput())).single().string("digest")
        val trace = row.stringOrNull("delivery_trace_id")?.let { OutboxDeliveryTrace(it, row.string("delivery_parent_span_id")) }
        Claim(event.copy(identity = event.identity.copy(requestDigest = digest)), row.int("attempts"), trace, key, plans)
    }

    private suspend fun DbContext.verifyAdmission(admission: Row, proof: String? = null) {
        flushDurableWrites()
        verifyLockedOutboxWriter(admission.string("writer_tuple"))
        // A later claim in the same transaction can still change swept rows.
        if (proof != null) {
            check(fetchAll("""
                SELECT 1 FROM jsonb_to_recordset(CAST(:proof AS jsonb)) AS e(message_id uuid,outcome text,digest text)
                LEFT JOIN nd_outbox o USING(message_id)
                WHERE NOT ${exclusiveEvent("o", admission.boolean("plans_enabled"), grouped = true)}
                  OR o.delivery_state IS DISTINCT FROM 'QUARANTINED' OR o.lease_token IS NOT NULL
                  OR o.lease_until IS NOT NULL OR o.last_outcome IS DISTINCT FROM e.outcome
                  OR encode(sha256(convert_to((to_jsonb(o)-'delivery_state'-'lease_token'-'lease_until'-'last_outcome')::text,
                       'UTF8')),'hex') IS DISTINCT FROM e.digest
                LIMIT 1
            """.trimIndent(), mapOf("proof" to proof)).isEmpty()) { "EVENT quarantine changed a locked delivery" }
        }
    }

    private suspend fun renew(key: Map<String, String>): Map<String, String>? = dispatchTransaction {
        val admission = authoritative(claim = false) ?: return@dispatchTransaction null
        val exclusive = exclusiveEvent("o", admission.boolean("plans_enabled"), grouped = true)
        val row = fetchAll("""
            SELECT w.drain_deadline IS NOT NULL AS draining,
                LEAST(to_timestamp(o.accept_until),
                    clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond')::text AS proposed
            FROM nd_outbox o CROSS JOIN nd_outbox_writer w WHERE w.singleton AND $ownedClaim AND $exclusive
              AND LEAST(o.lease_until,w.drain_deadline,to_timestamp(o.accept_until))>clock_timestamp()
              AND (w.drain_deadline IS NOT NULL OR o.lease_until=CAST(CAST(:granted AS text) AS timestamptz))
            FOR UPDATE OF o
        """.trimIndent(), key + ("lease" to leaseMillis)).singleOrNull() ?: return@dispatchTransaction null
        val proposed = row.string("proposed")
        if (row.boolean("draining") || proposed == key.getValue("granted")) return@dispatchTransaction key
        currentCoroutineContext().ensureActive()
        val updated = execute("""
            UPDATE nd_outbox o SET lease_until=CAST(CAST(:proposed AS text) AS timestamptz)
            WHERE $ownedClaim AND $exclusive AND o.lease_until=CAST(CAST(:granted AS text) AS timestamptz)
              AND o.lease_until>clock_timestamp() AND o.lease_until<CAST(CAST(:proposed AS text) AS timestamptz)
        """.trimIndent(), key + ("proposed" to proposed))
        verifyAdmission(admission)
        check(updated == 1L) { "EVENT renewal lost the locked lease" }
        val renewed = key + ("granted" to proposed)
        // A trigger may have blocked past the old grant, or rewritten the new one.
        check(fetchAll("""
            SELECT 1 FROM nd_outbox o WHERE $ownedClaim AND $exclusive AND o.lease_until=CAST(CAST(:granted AS text) AS timestamptz)
              AND clock_timestamp()<CAST(CAST(:previous AS text) AS timestamptz)
        """.trimIndent(), renewed + ("previous" to key.getValue("granted"))).size == 1)
        renewed
    }

    private suspend fun dispatchOne(scan: DispatchScan): Boolean {
        check(!db.inTransaction()) { "Outbox dispatch must not join a caller transaction" }
        currentCoroutineContext().ensureActive()
        val claim = try {
            claim(scan)
        } catch (failure: Exception) {
            scan.isolated = true
            scan.probeClaim = true
            throw failure
        } ?: return false
        scan.probeClaim = false
        scan.claimAfter = null
        val beforeAuthorization = TimeSource.Monotonic.markNow()
        val budget = dispatchTransaction {
            fetchAll("""
                SELECT floor(extract(epoch FROM (LEAST(o.lease_until,w.drain_deadline,
                    to_timestamp(o.accept_until))-clock_timestamp()))*1000)::bigint AS millis
                FROM nd_outbox o CROSS JOIN nd_outbox_writer w WHERE w.singleton AND w.writable
                  AND w.resource_id=:resource AND w.generation=:generation
                  AND $ownedClaim AND ${exclusiveEvent("o", claim.plans, grouped = true)}
            """.trimIndent(), binding + claim.key).singleOrNull()?.long("millis")
        } ?: return true
        val permitted = (budget - beforeAuthorization.elapsedNow().inWholeMilliseconds).coerceAtMost(sendMillis)
        // A claim can cross the send cutoff before I/O starts. The sweep handles expired claims.
        if (permitted <= 0) return true
        val (key, ack) = withDispatchLease(claim.key, minOf(leaseMillis / 3, sendMillis / 2), permitted, ::renew) {
            withDeliveryParent(claim.trace?.traceId, claim.trace?.parentSpanId) { transport.deliver(claim.event) }
        } ?: return true
        val valid = ack?.takeIf { it.confirmsHandoff(claim.event.identity) }
        val shift = (claim.attempts - 1).coerceAtMost(14)
        val cap = (initialBackoffMillis shl shift).coerceAtMost(maxBackoffMillis)
        val jitter = Random.nextLong(cap / 2, cap + 1)
        currentCoroutineContext().ensureActive()
        settle(key, valid?.receiptId, jitter)
        return true
    }

    private suspend fun settle(key: Map<String, String>, receiptId: String?, jitter: Long) {
        dispatchTransaction {
            val admission = authoritative(claim = false) ?: return@dispatchTransaction
            val exclusive = exclusiveEvent("o", admission.boolean("plans_enabled"), grouped = true)
            val cutoff = fetchAll("""
                SELECT cutoff::text AS cutoff FROM (
                    SELECT LEAST(o.lease_until,to_timestamp(o.accept_until),w.drain_deadline) AS cutoff
                    FROM nd_outbox o CROSS JOIN nd_outbox_writer w
                    WHERE w.singleton AND $ownedClaim AND $exclusive
                    FOR UPDATE OF o
                ) locked_claim WHERE cutoff>clock_timestamp()
            """.trimIndent(), key).singleOrNull()?.string("cutoff") ?: return@dispatchTransaction
            val scheduled = fetchAll("""
                WITH schedule AS MATERIALIZED (
                    SELECT clock_timestamp()+CAST(:delay AS bigint)*interval '1 millisecond' AS due
                )
                UPDATE nd_outbox SET lease_token=NULL,lease_until=NULL,receipt_id=:receipt,
                    delivery_state=CASE WHEN CAST(:receipt AS text) IS NOT NULL THEN 'HANDED_OFF'
                        WHEN attempts>=CASE WHEN replay_limit>0 THEN replay_limit ELSE :attempts END
                            OR accept_until<=extract(epoch FROM clock_timestamp()) THEN 'QUARANTINED'
                        ELSE 'RETRY_WAIT' END,
                    next_attempt_at=schedule.due,
                    last_outcome=CASE WHEN CAST(:receipt AS text) IS NULL THEN 'UNCONFIRMED' ELSE NULL END
                FROM schedule
                WHERE message_id=CAST(:message AS uuid) AND lease_token=CAST(:token AS uuid)
                  AND LEAST(lease_until,to_timestamp(accept_until))>clock_timestamp()
                  AND EXISTS (SELECT 1 FROM nd_outbox_writer WHERE singleton AND
                    (drain_deadline IS NULL OR drain_deadline>clock_timestamp()))
                RETURNING schedule.due::text AS scheduled
            """.trimIndent(), mapOf("message" to key.getValue("message"), "token" to key.getValue("token"),
                "receipt" to receiptId, "attempts" to maxAttempts, "delay" to jitter))
                .singleOrNull()?.string("scheduled")
            // The update clears the lease. Recheck its original deadline after any trigger waits.
            verifyAdmission(admission)
            checkNotNull(scheduled) { "EVENT settlement lost the locked lease" }
            check(fetchAll("""
                SELECT 1 FROM nd_outbox o WHERE message_id=CAST(:message AS uuid)
                  AND lease_token IS NULL AND lease_until IS NULL
                  AND next_attempt_at=CAST(CAST(:scheduled AS text) AS timestamptz)
                  AND receipt_id IS NOT DISTINCT FROM CAST(:receipt AS text)
                  AND $claimFingerprint=:fingerprint
                  AND $groupIntact AND $exclusive
                  AND delivery_state=CASE WHEN CAST(:receipt AS text) IS NOT NULL THEN 'HANDED_OFF'
                      WHEN attempts>=CASE WHEN replay_limit>0 THEN replay_limit ELSE :attempts END THEN 'QUARANTINED'
                      ELSE 'RETRY_WAIT' END
                  AND last_outcome IS NOT DISTINCT FROM
                      CASE WHEN CAST(:receipt AS text) IS NULL THEN 'UNCONFIRMED' ELSE NULL END
                  AND clock_timestamp()<CAST(:cutoff AS timestamptz)
            """.trimIndent(), mapOf("message" to key.getValue("message"), "receipt" to receiptId,
                "fingerprint" to key.getValue("fingerprint"), "attempts" to maxAttempts, "cutoff" to cutoff,
                "scheduled" to scheduled)).size == 1)
        }
    }
}

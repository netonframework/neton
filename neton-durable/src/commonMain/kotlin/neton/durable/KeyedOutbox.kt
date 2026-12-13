package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import neton.http.diagnostics.currentHttpTrace
import kotlin.coroutines.cancellation.CancellationException

/** Supply these values from current authorization, never from an untrusted request body. */
data class OutboxScope(val namespace: String, val tenant: String, val caller: String) {
    init { requireOutboxKeys(namespace, tenant, caller) }
}

/** Trusted deployment binding, not a client-selected route. An unfenced old primary is not safe to use. */
@Serializable
data class OutboxWriter(val resourceId: String, val generation: Long) {
    init {
        requireOutboxKeys(resourceId)
        require(generation > 0)
    }
}

/** One fixed EVENT target, no reply. Payload is canonical, immutable UTF-8 text; deadlines are UTC epoch seconds. */
class Submission(
    val key: String,
    val destination: String,
    val targetId: String,
    val subscriptionVersion: Int,
    val operationType: String,
    val schemaVersion: Int,
    val payload: String,
    val acceptUntil: Long,
    val executeUntil: Long,
    val retentionUntil: Long,
) {
    init {
        requireOutboxKeys(key, destination, targetId, operationType)
        require(subscriptionVersion > 0 && schemaVersion > 0)
        require(payload.length <= MAX_PAYLOAD && '\u0000' !in payload &&
            payload.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_PAYLOAD)
        require(acceptUntil > 0 && acceptUntil <= executeUntil && executeUntil <= retentionUntil &&
            retentionUntil <= 253_402_300_799L)
    }

    internal fun digestInput(): String = JsonArray(listOf(
        JsonPrimitive("neton-outbox-v1"), JsonPrimitive("EVENT"), JsonPrimitive("NONE"),
        JsonPrimitive(destination), JsonPrimitive(targetId), JsonPrimitive(subscriptionVersion),
        JsonPrimitive(operationType), JsonPrimitive(schemaVersion), JsonPrimitive(payload),
        JsonPrimitive(acceptUntil), JsonPrimitive(executeUntil), JsonPrimitive(retentionUntil),
    )).toString()
}

/** Local committed acceptance, not a transport receipt. */
data class SubmissionReceipt(val operationId: String)

/** A reference only. This type neither implies nor observes commit. */
class EnlistedMessage internal constructor(val operationId: String)

sealed interface SubmissionLookup {
    data class Found(val receipt: SubmissionReceipt) : SubmissionLookup
    /** No key visible at this writer observation. Retry only with the original key and content. */
    data class NotFound(val writer: OutboxWriter) : SubmissionLookup
    data object Expired : SubmissionLookup
    data object Unknown : SubmissionLookup
}

class SubmissionConflict : IllegalStateException("Outbox key is already bound to a different submission")
class SubmissionExpired : IllegalStateException("Outbox key has expired and cannot be reused")
class OutboxAdmissionRejected : IllegalStateException("Outbox capacity or submission deadline exceeded")
class OutboxWriterUnavailable : IllegalStateException("Outbox writer binding is not authoritative")

/**
 * PostgreSQL submission for one fixed target. The application owns the [OutboxDispatcher] lifecycle.
 * Bind to the exact Neton DbContext on the authoritative primary; authorize before each use.
 * This bounded profile admits at most 4096 distinct keys per database, including expired keys.
 * Keys remain reserved; reaching the cap rejects new work rather than forgetting old identities.
 */
class DurableClient(
    private val db: DbContext,
    private val scope: OutboxScope,
    private val writer: OutboxWriter,
) {
    init { require(db.dialect is PostgresDialect) }
    private val bridge = DurableTransactionBridge(db, writer, eventOnly = true)
    private val reader = OutboxReader(db, bridge, scope, writer)

    suspend fun status(operationId: String, access: OutboxReadAccess): OutboxOperationStatus =
        reader.status(operationId, access)

    /** Observe local handoff without holding a database transaction while waiting. */
    suspend fun awaitHandoff(operationId: String, waitMillis: Long, access: OutboxReadAccess): OutboxOperationStatus =
        reader.awaitHandoff(operationId, waitMillis, access)

    /** Query a trusted peer outside the transaction. No result or transport failure authorizes a retry. */
    suspend fun reconcileHandoff(operationId: String, access: OutboxReadAccess,
        readTrustedProof: suspend (OutboxEvent) -> DeliveryReceipt?): OutboxHandoffReconciliation =
        reader.reconcileHandoff(operationId, access, readTrustedProof)

    /** This profile never requests a business result, even after a durable handoff. */
    suspend fun awaitResult(operationId: String, access: OutboxReadAccess): OutboxResultStatus = when (val view = status(operationId, access)) {
        is OutboxOperationStatus.Found -> OutboxResultStatus.ResultNotRequested
        is OutboxOperationStatus.NotFound -> OutboxResultStatus.NotFound(view.writer)
        OutboxOperationStatus.Expired -> OutboxResultStatus.Expired
        OutboxOperationStatus.Unknown -> OutboxResultStatus.Unknown
        OutboxOperationStatus.Forbidden -> OutboxResultStatus.Forbidden
    }

    /** Failures (including cancellation during COMMIT) are not evidence of rollback; find by the same key. */
    suspend fun submit(submission: Submission): SubmissionReceipt {
        check(!db.inTransaction()) { "Outbox submit requires its own transaction boundary; use enqueue" }
        return bridge.standalone(write = true) {
            SubmissionReceipt(append(submission, standalone = true))
        }
    }

    suspend fun findSubmission(key: String): SubmissionLookup {
        requireOutboxKeys(key)
        check(!db.inTransaction()) { "Outbox lookup must not observe an uncommitted transaction" }
        return try {
            bridge.standalone(write = false) {
                val row = fetchAll("""
                    SELECT s.operation_id::text AS id, o.operation_id IS NOT NULL AS published,
                        to_jsonb(o)->>'fanout_invocation_id' AS group_id,
                        (o.operation_id IS NULL OR to_jsonb(o)->>'fanout_invocation_id' IS NOT NULL
                            OR ${singleEventMatches("o", "s")}) AS bound,
                        (s.details_compacted OR s.retention_until <= extract(epoch FROM clock_timestamp())) AS expired
                    FROM nd_submission s LEFT JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
                    WHERE $SCOPED_KEY
                """.trimIndent(), keyArgs(key)).singleOrNull()
                when {
                    row == null -> SubmissionLookup.NotFound(writer)
                    row.boolean("expired") -> SubmissionLookup.Expired
                    !row.boolean("bound") || !intactMembership(row.string("id"), row.stringOrNull("group_id")) ->
                        SubmissionLookup.Unknown
                    !row.boolean("published") && !hasResultPlan(row.string("id")) -> SubmissionLookup.Unknown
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

    // V030 query plans share the key space but deliberately have no event envelope.
    private suspend fun hasResultPlan(id: String): Boolean {
        if (db.fetchAll("SELECT 1 WHERE to_regclass('nd_result_plan') IS NOT NULL").isEmpty()) return false
        return db.hasCompleteSenderPlan(id)
    }

    suspend fun enqueue(submission: Submission): EnlistedMessage {
        bridge.requireEnlisted()
        return EnlistedMessage(append(submission))
    }

    /**
     * Accept an ordinary parent and reserve one exact continuation in the same owner transaction.
     * Trusted workflow code derives [continuation] at acceptance; never accept a recovery lane or
     * continuation envelope from an untrusted request. Requires the provisioned PostgreSQL V055
     * writer profile. Both keys are retained permanently; this does not reserve disk space.
     */
    suspend fun enqueueWithContinuation(parent: Submission, continuation: Submission): EnlistedMessage =
        bridge.enlistedMutation {
            require(parent.key != continuation.key && continuation.acceptUntil <= parent.retentionUntil)
            val reservations = OutboxContinuationAdmission(db, scope)
            val prior = existing(parent)
            if (prior != null) {
                if (reservations.lookup(prior, continuation) == null) throw SubmissionConflict()
                return@enlistedMutation EnlistedMessage(prior)
            }
            val id = appendFresh(parent, continuationParent = true)
            reservations.reserve(id, continuation)
            val trace = currentHttpTrace()
            verifyEvent(id, parent, trace?.traceId, trace?.spanId, fresh = true)
            EnlistedMessage(id)
        }

    /**
     * Redeem the exact reserved key of this authenticated scope and original parent.
     * The host still verifies that the workflow authorizes the transition before calling.
     * [apply] is local transactional work, only invoked for the first acceptance.
     */
    suspend fun enqueueContinuation(parentOperationId: String, submission: Submission,
        apply: suspend DbContext.(EnlistedMessage) -> Unit = {}): EnlistedMessage =
        bridge.enlistedMutation {
            require(outboxUuid.matches(parentOperationId))
            val reservations = OutboxContinuationAdmission(db, scope)
            val reserved = reservations.lookup(parentOperationId, submission)
                ?: throw OutboxAdmissionRejected()
            val prior = existing(submission)
            if (prior != null && prior != reserved.id) throw SubmissionConflict()
            val message = EnlistedMessage(prior ?: appendFresh(submission, reserved.id, inheritedTrace = reserved.trace))
            if (prior == null) {
                apply(message)
                val persisted = reservations.lookup(parentOperationId, submission)
                if (persisted?.id != reserved.id || persisted.trace?.traceId != reserved.trace?.traceId ||
                    persisted.trace?.parentSpanId != reserved.trace?.parentSpanId) throw OutboxAdmissionRejected()
            }
            verifyEvent(reserved.id, submission, reserved.trace?.traceId,
                reserved.trace?.parentSpanId, fresh = prior == null)
            message
        }

    internal suspend fun enqueueComposed(submission: Submission): EnlistedMessage =
        bridge.enlistedMutation { EnlistedMessage(append(submission)) }

    internal suspend fun <R> transaction(context: DbContext, block: suspend DbContext.() -> R): R =
        bridge.transaction(context, block)

    private suspend fun append(submission: Submission, standalone: Boolean = false): String =
        appendFresh(submission, shared = bridge.hasSharedAdmission(), standalone = standalone)

    private suspend fun existing(submission: Submission, standalone: Boolean = false): String? {
        val key = keyArgs(submission.key)
        val input = submission.digestInput()
        // Delivery state and leases may advance under shared admission. Pin only the original envelope.
        val envelope = if (standalone) "" else """, (
            SELECT encode(sha256(convert_to(jsonb_build_array(o.message_id,o.destination,o.target_id,
                o.subscription_version,o.operation_type,o.schema_version,o.kind,o.reply_mode,o.payload,
                o.accept_until,o.execute_until,o.delivery_trace_id,o.delivery_parent_span_id,
                to_jsonb(o)->>'fanout_invocation_id',nd_submission.retention_until)::text,'UTF8')),'hex')
            FROM nd_outbox o WHERE o.operation_id=nd_submission.operation_id
              AND o.namespace=nd_submission.namespace AND o.tenant=nd_submission.tenant
              AND o.caller_scope=nd_submission.caller_scope
        ) AS fingerprint"""
        suspend fun read() = db.fetchAll("""
            SELECT operation_id::text AS id, request_digest = $OUTBOX_SUBMISSION_DIGEST AS matches,
                EXISTS (
                    SELECT FROM nd_outbox o WHERE o.operation_id=nd_submission.operation_id
                      AND o.namespace=nd_submission.namespace AND o.tenant=nd_submission.tenant
                      AND o.caller_scope=nd_submission.caller_scope
                      AND to_jsonb(o)->>'fanout_invocation_id' IS NULL
                      AND ${singleEventMatches("o", "nd_submission")}
                ) AS published,
                (details_compacted OR retention_until <= extract(epoch FROM clock_timestamp())) AS expired
                $envelope
            FROM nd_submission WHERE $SCOPED_KEY
        """.trimIndent(), key + ("input" to input)).singleOrNull()
        val prior = read() ?: return null
        if (!prior.boolean("matches")) throw SubmissionConflict()
        if (prior.boolean("expired")) throw SubmissionExpired()
        if (!prior.boolean("published")) throw OutboxWriterUnavailable()
        val id = prior.string("id")
        if (!standalone) {
            val fingerprint = prior.stringOrNull("fingerprint") ?: throw OutboxWriterUnavailable()
            bridge.verifyAtOwnerExit {
                val saved = read() ?: throw OutboxAdmissionRejected()
                if (!saved.boolean("matches") || !saved.boolean("published") || saved.boolean("expired") || saved.string("id") != id ||
                    saved.stringOrNull("fingerprint") != fingerprint) throw OutboxAdmissionRejected()
            }
        }
        return id
    }

    private suspend fun appendFresh(submission: Submission, reservedId: String? = null,
        continuationParent: Boolean = false, inheritedTrace: OutboxDeliveryTrace? = null, shared: Boolean = false,
        standalone: Boolean = false): String {
        // Check persisted values, not just row counts: a trigger can redirect a reserved write.
        // Legacy single-event writers do not require the V029 fan-out column.
        val singleTarget = if (continuationParent || reservedId != null) "AND fanout_invocation_id IS NULL" else ""
        // V079 owns the physical bound. Avoid a second key lookup and an unprotected count.
        val ordinary = !continuationParent && reservedId == null
        val unused = "NOT EXISTS (SELECT 1 FROM nd_submission WHERE $SCOPED_KEY)"
        val capacity = "(SELECT count(*) FROM nd_submission) < $MAX_OUTBOX_SUBMISSIONS"
        val admission = when {
            shared -> unused
            ordinary -> "$unused AND $capacity"
            else -> capacity // Continuation callers already checked their exact reservation.
        }
        // A delayed redemption can run in an unrelated request or a worker with no HTTP context.
        val trace = if (reservedId == null) currentHttpTrace() else null
        val row = db.fetchAll("""
            WITH eligible AS (
                SELECT 1 FROM (SELECT extract(epoch FROM clock_timestamp()) AS now) t
                WHERE :accept > t.now AND :retain <= t.now + 2592000
                    AND $admission
            ), admitted AS (
                INSERT INTO nd_submission(namespace, tenant, caller_scope, submission_key, request_digest, retention_until, operation_id)
                SELECT :ns, :tenant, :caller, :key, $OUTBOX_SUBMISSION_DIGEST, :retain,
                       COALESCE(CAST(CAST(:reserved AS text) AS uuid),gen_random_uuid())
                FROM eligible
                ${if (shared) "ON CONFLICT (namespace,tenant,caller_scope,submission_key) DO NOTHING" else ""}
                RETURNING operation_id, namespace, tenant, caller_scope,
                    namespace=:ns AND tenant=:tenant AND caller_scope=:caller AND submission_key=:key
                    AND request_digest=$OUTBOX_SUBMISSION_DIGEST AND retention_until=:retain
                    AND (CAST(:reserved AS text) IS NULL OR operation_id::text=CAST(:reserved AS text)) AS matches
            ), published AS (
                INSERT INTO nd_outbox(namespace, tenant, caller_scope, operation_id, destination, target_id, subscription_version,
                                      operation_type, schema_version, kind, reply_mode, payload, accept_until, execute_until,
                                      delivery_trace_id, delivery_parent_span_id)
                SELECT namespace, tenant, caller_scope, operation_id, :destination, :target, :subscription,
                       :operation, :schema, 'EVENT', 'NONE', :payload, :accept, :execute,
                       CAST(:trace AS text), CAST(:parent AS text)
                FROM admitted WHERE matches
                RETURNING operation_id, namespace, tenant, caller_scope, message_id,
                    destination=:destination AND target_id=:target AND subscription_version=:subscription
                    AND operation_type=:operation AND schema_version=:schema AND payload=:payload
                    AND accept_until=:accept AND execute_until=:execute AND delivery_state='READY'
                    $singleTarget
                    AND delivery_trace_id IS NOT DISTINCT FROM CAST(:trace AS text)
                    AND delivery_parent_span_id IS NOT DISTINCT FROM CAST(:parent AS text) AS matches
            )
            SELECT a.operation_id::text AS id, p.message_id::text AS message, coalesce(p.matches,false) AS published
            FROM eligible LEFT JOIN admitted a ON true
            LEFT JOIN published p USING (operation_id, namespace, tenant, caller_scope)
        """.trimIndent(), keyArgs(submission.key) + mapOf(
            "input" to submission.digestInput(), "reserved" to reservedId,
            "destination" to submission.destination, "target" to submission.targetId,
            "subscription" to submission.subscriptionVersion, "operation" to submission.operationType,
            "schema" to submission.schemaVersion, "payload" to submission.payload, "accept" to submission.acceptUntil,
            "execute" to submission.executeUntil, "retain" to submission.retentionUntil,
            "trace" to (inheritedTrace?.traceId ?: trace?.traceId),
            "parent" to (inheritedTrace?.parentSpanId ?: trace?.spanId),
        )).singleOrNull()
        if (ordinary && (row == null || shared && row.stringOrNull("id") == null)) {
            // A concurrent insert can win after the initial lookup. READ COMMITTED
            // needs a new statement to see its receipt. Never replay a continuation effect.
            existing(submission, standalone)?.let { return it }
        }
        // No candidate means a read-only refusal. A candidate without a key means an
        // INSERT was attempted: a suppressing BEFORE trigger may already have written.
        if (row == null) throw OutboxAdmissionRejected()
        return db.joinedMutation {
            if (!row.boolean("published")) throw OutboxAdmissionRejected()
            val id = row.string("id")
            val message = row.string("message")
            val traceId = inheritedTrace?.traceId ?: trace?.traceId
            val parentSpan = inheritedTrace?.parentSpanId ?: trace?.spanId
            bridge.verifyAtOwnerExit(submission.acceptUntil) {
                verifyEvent(id, submission, traceId, parentSpan, fresh = true, message = message)
            }
            // Continuations verify after the reservation or enlisted effect instead.
            if (!standalone && !continuationParent && reservedId == null)
                verifyEvent(id, submission, traceId, parentSpan, fresh = true, message = message)
            id
        }
    }

    // RETURNING precedes AFTER triggers and the enlisted effect. Replays may already be delivered.
    private suspend fun verifyEvent(id: String, event: Submission, trace: String?, span: String?, fresh: Boolean,
        message: String? = null) {
        val envelope = if (fresh) """
            AND o.delivery_state='READY' AND o.destination=:destination AND o.target_id=:target
            AND o.subscription_version=:subscription AND o.operation_type=:operation AND o.schema_version=:schema
            AND o.payload=:payload AND o.accept_until=:accept AND o.execute_until=:execute
            AND o.accept_until>extract(epoch FROM clock_timestamp())
            AND s.retention_until=:retain AND NOT s.details_compacted
            AND o.attempts=0 AND o.last_outcome IS NULL AND o.next_attempt_at<=clock_timestamp()
            AND o.replay_limit=0 AND NOT o.evidence_applied AND o.evidence_conflict IS NULL
        """ else ""
        val fields = if (fresh) mapOf("destination" to event.destination, "target" to event.targetId,
            "subscription" to event.subscriptionVersion, "operation" to event.operationType,
            "schema" to event.schemaVersion, "payload" to event.payload, "accept" to event.acceptUntil,
            "execute" to event.executeUntil, "retain" to event.retentionUntil) else emptyMap()
        val saved = db.fetchAll("""
            SELECT 1 AS verified FROM nd_submission s JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
            WHERE s.namespace=:ns AND s.tenant=:tenant AND s.caller_scope=:caller AND s.submission_key=:key
              AND s.operation_id=CAST(CAST(:id AS text) AS uuid) AND s.request_digest=$OUTBOX_SUBMISSION_DIGEST
              AND (to_jsonb(o)->>'fanout_invocation_id') IS NULL AND o.kind='EVENT' AND o.reply_mode='NONE'
              AND o.delivery_trace_id IS NOT DISTINCT FROM CAST(:trace AS text)
              AND o.delivery_parent_span_id IS NOT DISTINCT FROM CAST(:span AS text)
              AND (CAST(:message AS text) IS NULL OR o.message_id::text=CAST(:message AS text))
              $envelope
        """.trimIndent(), keyArgs(event.key) + mapOf("id" to id, "input" to event.digestInput()) + fields +
            mapOf("trace" to trace, "span" to span, "message" to message))
        if (saved.size != 1) throw OutboxAdmissionRejected()
    }

    private fun keyArgs(key: String) =
        mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller, "key" to key)
}

/** Prepare before business SQL; nested calls JOIN only an already prepared transaction. */
suspend fun <R> DbContext.transaction(durable: DurableClient, block: suspend DbContext.() -> R): R =
    durable.transaction(this, block)

private fun requireOutboxKeys(vararg values: String) {
    require(values.all { it.isNotBlank() && it.length <= 128 && '\u0000' !in it &&
        it.encodeToByteArray(throwOnInvalidSequence = true).size <= 128 })
}

private const val MAX_PAYLOAD = 16_384
internal const val MAX_OUTBOX_SUBMISSIONS = 4096L
private const val SCOPED_KEY = "namespace=:ns AND tenant=:tenant AND caller_scope=:caller AND submission_key=:key"
internal const val OUTBOX_SUBMISSION_DIGEST = "'v1:sha256:' || encode(sha256(convert_to(:input, 'UTF8')), 'hex')"

package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import neton.core.event.DomainEvent
import neton.core.event.DomainEventStore
import neton.core.event.PendingEventRecord
import neton.core.event.StoredEventRecord
import neton.database.api.DbContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass

/** Stable application identity and absolute deadlines, unchanged across retries. */
data class LegacyEventIdentity(
    val eventId: String, val acceptUntil: Long, val executeUntil: Long, val retentionUntil: Long,
)

/**
 * Explicit replacement for one retired RETRYABLE route, never a second publisher.
 * The host supplies the trusted activation and the same immutable event ID on every attempt.
 * No old table is claimed or modified. Quarantined history is never a new submission.
 */
class LegacyEventBridge(
    private val db: DbContext, private val scope: OutboxScope, private val writer: OutboxWriter,
    planId: String, manifest: String, activationReceipt: String,
) {
    private val gate = DurableTransactionBridge(db, writer)
    private val client = DurableClient(db, scope, writer)
    private val binding = mapOf("plan" to planId, "manifest" to manifest, "receipt" to activationReceipt,
        "resource" to writer.resourceId, "epoch" to writer.generation, "ns" to scope.namespace,
        "tenant" to scope.tenant, "listener" to scope.caller)

    init {
        require(outboxUuid.matches(planId) && outboxUuid.matches(activationReceipt))
        require(manifest.matches(Regex("[0-9a-f]{64}")))
    }

    internal suspend fun <R> transaction(context: DbContext, block: suspend DbContext.() -> R): R =
        gate.transaction(context, block)

    /**
     * Publisher port for a bus whose only RETRYABLE listener is this retired route.
     * Resolve identity inside the owning transaction so even a caught mapping error aborts it.
     * Only the Durable relay may claim or acknowledge deliveries after takeover.
     */
    fun publisherStore(
        identify: suspend DbContext.(PendingEventRecord) -> LegacyEventIdentity,
    ): DomainEventStore = publisherPort { record ->
        if (record.listenerId != scope.caller) throw SubmissionConflict()
        val key = identify(record)
        enqueue(key.eventId, record, key.acceptUntil, key.executeUntil, key.retentionUntil)
    }

    private fun publisherPort(
        write: suspend DbContext.(PendingEventRecord) -> Unit,
    ): DomainEventStore = object : DomainEventStore {
        override suspend fun append(record: PendingEventRecord) {
            gate.enlistedMutation { write(record) }
        }

        override suspend fun claimDue(now: Long, limit: Int, staleBefore: Long): List<StoredEventRecord> = emptyList()
        override suspend fun markDelivered(id: Long, claimToken: String, now: Long) = false
        override suspend fun markFailed(id: Long, claimToken: String, now: Long, nextAttemptAt: Long?, error: String) = false
    }

    /**
     * Explicit bus binding when the sealed wire type differs from the Kotlin event name.
     * Other RETRYABLE listeners keep their own application appenders and workers. No
     * failure on the migrated route can be redirected to an application appender.
     */
    fun publisherStore(
        eventType: KClass<out DomainEvent>,
        operationType: String,
        retained: Map<String, suspend DbContext.(PendingEventRecord) -> Unit>,
        identify: suspend DbContext.(PendingEventRecord) -> LegacyEventIdentity,
    ): DomainEventStore {
        val type = requireNotNull(eventType.qualifiedName)
        val appenders = retained.toMap()
        require(operationType.isNotBlank() && appenders.keys.none { it.isBlank() || it == scope.caller })
        return publisherPort { record ->
            if (record.listenerId == scope.caller) {
                if (record.eventType != type) throw SubmissionConflict()
                val key = identify(record)
                enqueue(key.eventId, record.copy(eventType = operationType), key.acceptUntil,
                    key.executeUntil, key.retentionUntil)
            } else {
                val append = appenders[record.listenerId] ?: throw SubmissionConflict()
                append(this, record)
            }
        }
    }

    suspend fun enqueue(eventId: String, record: PendingEventRecord, acceptUntil: Long,
        executeUntil: Long, retentionUntil: Long): EnlistedMessage = gate.enlistedMutation {
        val plans = gate.plansEnabled()
        val route = resolve(eventId, plans).route
        if (record.listenerId != scope.caller || record.eventType != route.type) throw SubmissionConflict()
        val submission = Submission(route.key, route.destination, route.target, route.subscription,
            route.type, route.schema, record.payload, acceptUntil, executeUntil, retentionUntil)
        val result = client.enqueue(submission)
        if (route.imported != null && result.operationId != route.imported) throw OutboxWriterUnavailable()
        gate.verifyAtOwnerExit {
            val saved = resolve(eventId, plans)
            if (saved.route != route || saved.id != result.operationId) throw OutboxWriterUnavailable()
        }
        result
    }

    suspend fun lookup(eventId: String): SubmissionLookup = lookup(eventId) { true }

    /** Authorize the immutable event ID in this listener scope, both before and after observation. */
    suspend fun lookup(eventId: String, authorize: suspend () -> Boolean): SubmissionLookup =
        when (val observation = status(eventId, authorize)) {
            is OutboxOperationStatus.Found -> SubmissionLookup.Found(SubmissionReceipt(observation.view.operationId))
            is OutboxOperationStatus.NotFound -> SubmissionLookup.NotFound(writer)
            OutboxOperationStatus.Expired -> SubmissionLookup.Expired
            OutboxOperationStatus.Unknown -> SubmissionLookup.Unknown
            OutboxOperationStatus.Forbidden -> throw CommandDenied()
        }

    /** Resolve the legacy ID and its delivery in one snapshot. EVENT/NONE has no business result. */
    suspend fun status(eventId: String, authorize: suspend () -> Boolean): OutboxOperationStatus {
        check(!db.inTransaction())
        currentCoroutineContext().ensureActive()
        return withTimeoutOrNull(AUTHORITY_READ_MILLIS) {
            if (!authorize()) return@withTimeoutOrNull OutboxOperationStatus.Forbidden
            val observation = try {
                gate.readSnapshot(null) { resolve(eventId, it.boolean("plans_enabled")).status }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                OutboxOperationStatus.Unknown
            }
            currentCoroutineContext().ensureActive()
            if (authorize()) observation else OutboxOperationStatus.Forbidden
        } ?: OutboxOperationStatus.Unknown
    }

    suspend fun awaitHandoff(eventId: String, waitMillis: Long,
        authorize: suspend () -> Boolean): OutboxOperationStatus {
        var original: OutboxOperationView? = null
        return pollHandoff(waitMillis) {
            val current = status(eventId, authorize)
            val prior = original
            when {
                current is OutboxOperationStatus.Found -> {
                    val view = current.view
                    if (prior == null) original = view
                    if (prior != null && (prior.operationId != view.operationId || prior.messageId != view.messageId))
                        OutboxOperationStatus.Unknown else current
                }
                prior != null && current is OutboxOperationStatus.NotFound -> OutboxOperationStatus.Unknown
                else -> current
            }
        }
    }

    private data class Route(val key: String, val imported: String?, val destination: String,
        val target: String, val subscription: Int, val type: String, val schema: Int)

    private data class Resolved(val route: Route, val id: String?, val status: OutboxOperationStatus)

    private suspend fun resolve(eventId: String, plans: Boolean): Resolved {
        require(eventId.isNotBlank() && '\u0000' !in eventId &&
            eventId.encodeToByteArray(throwOnInvalidSequence = true).size <= 256)
        // Observe the receipt and the envelope in one snapshot. Delivery may advance independently,
        // but an imported event must still match the immutable entry, not just its two UUIDs.
        val row = db.fetchAll("""
            SELECT p.destination,p.target,p.subscription_version,p.event_type,p.schema_version,
                e.snapshot->>'invocation_id' AS imported,k.key,s.operation_id::text AS id,
                s.request_digest,s.retention_until,s.details_compacted,o.accept_until,o.execute_until,
                o.message_id::text AS message_id,o.delivery_state,o.receipt_id,o.attempts,
                coalesce(e.snapshot->>'payload',o.payload) AS payload,
                (s.details_compacted OR s.retention_until<=extract(epoch FROM clock_timestamp())) IS TRUE AS expired
            FROM nd_legacy_outbox.plan p
            LEFT JOIN nd_legacy_outbox.entry e ON e.plan_id=p.id AND e.listener=p.listener AND e.old_id=:event
            CROSS JOIN LATERAL (SELECT coalesce(e.snapshot->>'submission_key','event-v1:' || encode(sha256(convert_to(
                jsonb_build_array(p.namespace,p.tenant,p.listener,CAST(:event AS text))::text,'UTF8')),'hex')) AS key) k
            LEFT JOIN nd_submission s ON s.namespace=p.namespace AND s.tenant=p.tenant
                AND s.caller_scope=p.listener AND s.submission_key=k.key
            LEFT JOIN nd_outbox o ON (o.namespace,o.tenant,o.caller_scope,o.operation_id)=
                (s.namespace,s.tenant,s.caller_scope,s.operation_id)
            WHERE p.id=CAST(CAST(:plan AS text) AS uuid) AND p.phase='ACTIVATED'
              AND p.activation_receipt=CAST(CAST(:receipt AS text) AS uuid)
              AND p.manifest=:manifest AND p.manifest=nd_legacy_outbox.manifest(p.id)
              AND p.namespace=:ns AND p.tenant=:tenant AND p.listener=:listener
              AND p.resource=:resource AND p.epoch=:epoch-1 AND e.quarantine IS NULL
              AND ${exclusiveEvent("o", plans)}
              AND ((e.old_id IS NULL AND s.operation_id IS NULL) OR (
                  o.kind='EVENT' AND o.reply_mode='NONE' AND o.destination=p.destination AND o.target_id=p.target
                  AND o.subscription_version=p.subscription_version AND o.operation_type=p.event_type
                  AND o.schema_version=p.schema_version AND to_jsonb(o)->>'fanout_invocation_id' IS NULL
                  AND (NOT s.details_compacted OR (o.payload='' AND o.delivery_state='HANDED_OFF'
                      AND s.retention_until<=extract(epoch FROM clock_timestamp())))
                  AND (e.old_id IS NULL OR (
                      s.operation_id::text=e.snapshot->>'invocation_id' AND o.message_id::text=e.snapshot->>'message_id'
                      AND s.retention_until::text=e.snapshot->>'retention_until'
                      AND o.accept_until::text=e.snapshot->>'accept_until'
                      AND o.execute_until::text=e.snapshot->>'execute_until'
                      AND (s.details_compacted OR o.payload=e.snapshot->>'payload')))))
        """.trimIndent(), binding + ("event" to eventId)).singleOrNull() ?: throw OutboxWriterUnavailable()
        val route = Route(row.string("key"), row.stringOrNull("imported"), row.string("destination"),
            row.string("target"), row.int("subscription_version"), row.string("event_type"), row.int("schema_version"))
        val id = row.stringOrNull("id")
        if (id != null && (route.imported != null || !row.boolean("details_compacted"))) {
            val original = Submission(route.key, route.destination, route.target, route.subscription, route.type,
                route.schema, row.string("payload"), row.long("accept_until"), row.long("execute_until"),
                row.long("retention_until"))
            if (db.fetchAll("SELECT 1 WHERE :digest=$OUTBOX_SUBMISSION_DIGEST",
                    mapOf("digest" to row.string("request_digest"), "input" to original.digestInput())).isEmpty())
                throw OutboxWriterUnavailable()
        }
        val status = when {
            id == null -> OutboxOperationStatus.NotFound(writer)
            row.boolean("expired") -> OutboxOperationStatus.Expired
            else -> OutboxOperationStatus.Found(OutboxOperationView(id, row.string("message_id"), route.target,
                OutboxDeliveryState.valueOf(row.string("delivery_state")), row.stringOrNull("receipt_id"),
                row.int("attempts"), writer))
        }
        return Resolved(route, id, status)
    }
}

suspend fun <R> DbContext.transaction(events: LegacyEventBridge, block: suspend DbContext.() -> R): R =
    events.transaction(this, block)

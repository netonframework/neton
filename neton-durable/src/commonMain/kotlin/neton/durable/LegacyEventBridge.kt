package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import neton.core.event.PendingEventRecord
import neton.database.api.DbContext
import kotlin.coroutines.cancellation.CancellationException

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

    suspend fun enqueue(eventId: String, record: PendingEventRecord, acceptUntil: Long,
        executeUntil: Long, retentionUntil: Long): EnlistedMessage = gate.enlistedMutation {
        val route = resolve(eventId)
        if (record.listenerId != scope.caller || record.eventType != route.type) throw SubmissionConflict()
        val submission = Submission(route.key, route.destination, route.target, route.subscription,
            route.type, route.schema, record.payload, acceptUntil, executeUntil, retentionUntil)
        val result = client.enqueue(submission)
        if (route.imported != null && result.operationId != route.imported) throw OutboxWriterUnavailable()
        gate.verifyAtOwnerExit {
            if (resolve(eventId) != route) throw OutboxWriterUnavailable()
        }
        result
    }

    suspend fun lookup(eventId: String): SubmissionLookup {
        check(!db.inTransaction())
        return try {
            gate.readAudit {
                val route = resolve(eventId)
                val row = fetchAll("""
                    SELECT s.operation_id::text AS id, o.operation_id IS NOT NULL AS published,
                        (s.details_compacted OR s.retention_until<=extract(epoch FROM clock_timestamp())) AS expired
                    FROM nd_submission s LEFT JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
                    WHERE namespace=:ns AND tenant=:tenant AND caller_scope=:listener AND s.submission_key=:key
                """.trimIndent(), scopeArgs(route.key)).singleOrNull()
                when {
                    row == null && route.imported == null -> SubmissionLookup.NotFound(writer)
                    row == null || !row.boolean("published") -> SubmissionLookup.Unknown
                    row.boolean("expired") -> SubmissionLookup.Expired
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

    private fun scopeArgs(key: String) = mapOf("ns" to scope.namespace, "tenant" to scope.tenant,
        "listener" to scope.caller, "key" to key)

    private data class Route(val key: String, val imported: String?, val destination: String,
        val target: String, val subscription: Int, val type: String, val schema: Int)

    private suspend fun resolve(eventId: String): Route {
        require(eventId.isNotBlank() && '\u0000' !in eventId &&
            eventId.encodeToByteArray(throwOnInvalidSequence = true).size <= 256)
        val row = db.fetchAll("""
            SELECT p.destination,p.target,p.subscription_version,p.event_type,p.schema_version,
                e.snapshot->>'invocation_id' AS imported,
                coalesce(e.snapshot->>'submission_key','event-v1:' || encode(sha256(convert_to(
                    jsonb_build_array(p.namespace,p.tenant,p.listener,CAST(:event AS text))::text,'UTF8')),'hex')) AS key
            FROM nd_legacy_outbox.plan p
            LEFT JOIN nd_legacy_outbox.entry e ON e.plan_id=p.id AND e.listener=p.listener AND e.old_id=:event
            WHERE p.id=CAST(CAST(:plan AS text) AS uuid) AND p.phase='ACTIVATED'
              AND p.activation_receipt=CAST(CAST(:receipt AS text) AS uuid)
              AND p.manifest=:manifest AND p.manifest=nd_legacy_outbox.manifest(p.id)
              AND p.namespace=:ns AND p.tenant=:tenant AND p.listener=:listener
              AND p.resource=:resource AND p.epoch=:epoch-1 AND e.quarantine IS NULL
              AND (e.old_id IS NULL OR EXISTS (
                  SELECT FROM nd_submission s JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
                  WHERE s.namespace=p.namespace AND s.tenant=p.tenant AND s.caller_scope=p.listener
                    AND s.submission_key=e.snapshot->>'submission_key'
                    AND s.operation_id::text=e.snapshot->>'invocation_id' AND o.message_id::text=e.snapshot->>'message_id'))
        """.trimIndent(), binding + ("event" to eventId)).singleOrNull() ?: throw OutboxWriterUnavailable()
        return Route(row.string("key"), row.stringOrNull("imported"), row.string("destination"),
            row.string("target"), row.int("subscription_version"), row.string("event_type"), row.int("schema_version"))
    }
}

suspend fun <R> DbContext.transaction(events: LegacyEventBridge, block: suspend DbContext.() -> R): R =
    events.transaction(this, block)

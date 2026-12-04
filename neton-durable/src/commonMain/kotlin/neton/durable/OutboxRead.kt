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

/** Evaluate current authorization without opening or retaining an Outbox transaction. */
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

    suspend fun status(operationId: String, access: OutboxReadAccess): OutboxOperationStatus {
        checkBoundary(operationId)
        if (!access.allowed(scope, operationId)) return OutboxOperationStatus.Forbidden
        val observation = try {
            bridge.standalone(write = false) {
                val row = fetchAll("""
                    SELECT (s.details_compacted OR s.retention_until<=extract(epoch FROM clock_timestamp())) AS expired,
                      o.message_id::text AS message_id,o.target_id,o.delivery_state,o.receipt_id,o.attempts
                    FROM nd_submission s LEFT JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
                    WHERE s.namespace=:namespace AND s.tenant=:tenant AND s.caller_scope=:caller
                      AND s.operation_id=CAST(CAST(:id AS text) AS uuid)
                """.trimIndent(), mapOf("namespace" to scope.namespace, "tenant" to scope.tenant,
                    "caller" to scope.caller, "id" to operationId)).singleOrNull()
                    ?: return@standalone OutboxOperationStatus.NotFound(writer)
                if (row.boolean("expired")) return@standalone OutboxOperationStatus.Expired
                val messageId = row.stringOrNull("message_id") ?: return@standalone OutboxOperationStatus.Unknown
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

    suspend fun awaitHandoff(operationId: String, waitMillis: Long, access: OutboxReadAccess): OutboxOperationStatus {
        require(waitMillis in 0..60_000)
        if (waitMillis == 0L) return status(operationId, access)
        checkBoundary(operationId)
        val clock = TimeSource.Monotonic.markNow()
        return withTimeoutOrNull(waitMillis) { pollUntil(operationId, waitMillis, clock, access) }
            ?: OutboxOperationStatus.Unknown
    }

    suspend fun reconcileHandoff(operationId: String, access: OutboxReadAccess,
        readTrustedProof: suspend (OutboxEvent) -> DeliveryReceipt?, restoredOnly: Boolean = false): OutboxHandoffReconciliation {
        checkBoundary(operationId)
        if (!access.allowed(scope, operationId)) return OutboxHandoffReconciliation.FORBIDDEN
        val event = try {
            evidenceFence(restoredOnly) { delivery(operationId)?.outboxEvent(this) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } ?: return OutboxHandoffReconciliation.UNKNOWN
        val proof = try {
            withTimeoutOrNull(5_000) { readTrustedProof(event) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        } ?: return OutboxHandoffReconciliation.UNKNOWN
        if (!access.allowed(scope, operationId)) return OutboxHandoffReconciliation.FORBIDDEN
        return try {
            evidenceFence(restoredOnly) {
                if (!lockDelivery(operationId)) return@evidenceFence OutboxHandoffReconciliation.UNKNOWN
                val current = delivery(operationId) ?: return@evidenceFence OutboxHandoffReconciliation.UNKNOWN
                if (current.outboxEvent(this) != event) return@evidenceFence OutboxHandoffReconciliation.CONFLICT
                val receiptId = current.stringOrNull("receipt_id")
                val matches = proof.confirmsHandoff(event.identity)
                if (!matches || (receiptId != null && receiptId != proof.receiptId)) {
                    val recorded = execute("""
                        UPDATE nd_outbox SET evidence_conflict=encode(sha256(convert_to(:fingerprint,'UTF8')),'hex')
                        WHERE message_id=CAST(CAST(:message AS text) AS uuid) AND evidence_conflict IS NULL
                        AND EXISTS (SELECT 1 FROM nd_submission s WHERE s.operation_id=nd_outbox.operation_id
                          AND NOT s.details_compacted AND s.retention_until>extract(epoch FROM clock_timestamp()))
                    """.trimIndent(), mapOf("message" to event.identity.messageId, "fingerprint" to
                        (if (matches) "receipt:" else "identity:") + proof.receiptId.filter { it in '!'..'~' }.take(128)))
                    if (recorded == 0L && delivery(operationId) == null)
                        return@evidenceFence OutboxHandoffReconciliation.UNKNOWN
                    return@evidenceFence OutboxHandoffReconciliation.CONFLICT
                }
                if (receiptId != null) return@evidenceFence OutboxHandoffReconciliation.ALREADY_APPLIED
                val settled = execute("""
                    UPDATE nd_outbox SET delivery_state='HANDED_OFF',receipt_id=:receipt,last_outcome=NULL,evidence_applied=true,
                        lease_token=NULL,lease_until=NULL WHERE message_id=CAST(CAST(:message AS text) AS uuid)
                        AND EXISTS (SELECT 1 FROM nd_submission s WHERE s.operation_id=nd_outbox.operation_id
                          AND NOT s.details_compacted AND s.retention_until>extract(epoch FROM clock_timestamp()))
                """.trimIndent(), mapOf("receipt" to proof.receiptId, "message" to event.identity.messageId))
                if (settled == 1L) OutboxHandoffReconciliation.APPLIED else OutboxHandoffReconciliation.UNKNOWN
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            OutboxHandoffReconciliation.UNKNOWN
        }
    }

    private suspend fun <T> evidenceFence(restoredOnly: Boolean, block: suspend DbContext.() -> T): T =
        if (restoredOnly) bridge.restoredEvidence(block) else bridge.settleEvidence(block)

    // A row lock can outlive the validity observed by the locking statement.
    private suspend fun DbContext.lockDelivery(operationId: String): Boolean = fetchAll("""
        SELECT 1 FROM nd_outbox WHERE namespace=:namespace AND tenant=:tenant AND caller_scope=:caller
          AND operation_id=CAST(CAST(:id AS text) AS uuid) FOR UPDATE
    """.trimIndent(), deliveryKey(operationId)).isNotEmpty()

    private suspend fun DbContext.delivery(operationId: String): Row? = fetchAll("""
        SELECT o.namespace,o.tenant,o.caller_scope,o.target_id,o.message_id::text AS message_id,
          o.operation_id::text AS operation_id,o.destination,o.subscription_version,o.operation_type,o.schema_version,
          o.payload,o.accept_until,o.execute_until,o.receipt_id
        FROM nd_outbox o JOIN nd_submission s USING(namespace,tenant,caller_scope,operation_id)
        WHERE o.namespace=:namespace AND o.tenant=:tenant AND o.caller_scope=:caller
          AND o.operation_id=CAST(CAST(:id AS text) AS uuid) AND NOT s.details_compacted
          AND s.retention_until>extract(epoch FROM clock_timestamp())
    """.trimIndent(), deliveryKey(operationId)).singleOrNull()

    private fun deliveryKey(operationId: String) =
        mapOf("namespace" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller, "id" to operationId)

    private suspend fun pollUntil(operationId: String, budget: Long, clock: kotlin.time.TimeMark,
        access: OutboxReadAccess): OutboxOperationStatus {
        val finalWindow = (budget / 10).coerceIn(1, 50)
        while (true) {
            val observation = status(operationId, access)
            if (observation != OutboxOperationStatus.Unknown &&
                (observation !is OutboxOperationStatus.Found || observation.view.deliveryState in terminal)) return observation
            val remaining = budget - clock.elapsedNow().inWholeMilliseconds
            if (remaining <= finalWindow) return status(operationId, access)
            delay((remaining - finalWindow).coerceAtMost(100))
        }
    }

    private suspend fun checkBoundary(operationId: String) {
        require(operationId.matches(outboxUuid))
        check(!db.inTransaction()) { "Outbox status must not observe an uncommitted transaction" }
    }

    private companion object {
        val terminal = setOf(OutboxDeliveryState.HANDED_OFF, OutboxDeliveryState.QUARANTINED)
    }
}

internal val outboxUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

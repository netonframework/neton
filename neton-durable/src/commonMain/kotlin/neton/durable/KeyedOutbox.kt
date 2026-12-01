package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/** Supply these values from current authorization, never from an untrusted request body. */
data class OutboxScope(val namespace: String, val tenant: String, val caller: String) {
    init { requireOutboxKeys(namespace, tenant, caller) }
}

/** Trusted deployment binding, not a client-selected route. An unfenced old primary is not safe to use. */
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
 * Local PostgreSQL acceptance only: no relay, fan-out, external payload, cleanup or migration.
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

    /** Failures (including cancellation during COMMIT) are not evidence of rollback; find by the same key. */
    suspend fun submit(submission: Submission): SubmissionReceipt {
        check(!db.inTransaction()) { "Outbox submit requires its own transaction boundary; use enqueue" }
        return db.transaction {
            lockWriter(write = true)
            SubmissionReceipt(append(submission))
        }
    }

    suspend fun findSubmission(key: String): SubmissionLookup {
        requireOutboxKeys(key)
        check(!db.inTransaction()) { "Outbox lookup must not observe an uncommitted transaction" }
        return try {
            db.transaction {
                lockWriter(write = false)
                val row = fetchAll("""
                    SELECT operation_id::text AS id, retention_until <= extract(epoch FROM clock_timestamp()) AS expired
                    FROM nd_submission WHERE $SCOPED_KEY
                """.trimIndent(), keyArgs(key)).singleOrNull()
                when {
                    row == null -> SubmissionLookup.NotFound(writer)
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

    suspend fun enqueue(submission: Submission): EnlistedMessage {
        requireEnlistment()
        return EnlistedMessage(append(submission))
    }

    internal suspend fun <R> transaction(context: DbContext, block: suspend DbContext.() -> R): R {
        check(context === db) { "Outbox requires its exact bound DbContext" }
        if (db.inTransaction()) {
            requireEnlistment()
            return db.transaction(block)
        }
        check(currentCoroutineContext()[OutboxEnlistment] == null) { "Unexpected Outbox transaction scope" }
        return db.transaction {
            lockWriter(write = true)
            val enlistment = OutboxEnlistment(db, writer)
            withContext(enlistment) {
                enlistment.owner = checkNotNull(currentCoroutineContext()[Job])
                try {
                    block(db)
                } finally {
                    enlistment.owner = null
                }
            }
        }
    }

    private suspend fun requireEnlistment() {
        val context = currentCoroutineContext()
        context.ensureActive()
        val proof = context[OutboxEnlistment]
        check(proof != null && proof.db === db && proof.writer == writer &&
            proof.owner != null && proof.owner === context[Job] && db.inTransaction()) {
            "Outbox enqueue requires an active, prepared transaction in the owning coroutine"
        }
    }

    private suspend fun DbContext.lockWriter(write: Boolean) {
        // Bound lock waits without relaxing a shorter limit configured by the deployment.
        val settings = fetchAll("""
            SELECT current_setting('transaction_isolation') AS isolation,
                CASE WHEN setting::integer NOT BETWEEN 1 AND 5000 THEN set_config('lock_timeout', '5s', true) END
            FROM pg_settings WHERE name='lock_timeout'
        """.trimIndent()).single()
        // A fresh snapshot after acquiring the writer row is required for admission and lookup.
        check(settings.string("isolation") == "read committed") { "Outbox requires READ COMMITTED" }
        val binding = fetchAll("""
            SELECT resource_id, generation, writable FROM nd_outbox_writer
            WHERE singleton FOR ${if (write) "UPDATE" else "SHARE"}
        """.trimIndent()).singleOrNull()
        if (binding == null || !binding.boolean("writable") ||
            binding.string("resource_id") != writer.resourceId || binding.long("generation") != writer.generation) {
            throw OutboxWriterUnavailable()
        }
    }

    private suspend fun append(submission: Submission): String {
        val key = keyArgs(submission.key)
        val input = submission.digestInput()
        val prior = db.fetchAll("""
            SELECT operation_id::text AS id, request_digest = $DIGEST AS matches,
                retention_until <= extract(epoch FROM clock_timestamp()) AS expired
            FROM nd_submission WHERE $SCOPED_KEY
        """.trimIndent(), key + ("input" to input)).singleOrNull()
        if (prior != null) {
            if (!prior.boolean("matches")) throw SubmissionConflict()
            if (prior.boolean("expired")) throw SubmissionExpired()
            return prior.string("id")
        }

        // One statement even if business code catches a rejection inside the outer transaction.
        return db.fetchAll("""
            WITH admitted AS (
                INSERT INTO nd_submission(namespace, tenant, caller_scope, submission_key, request_digest, retention_until)
                SELECT :ns, :tenant, :caller, :key, $DIGEST, :retain
                FROM (SELECT extract(epoch FROM clock_timestamp()) AS now) t
                WHERE :accept > t.now AND :retain <= t.now + 2592000
                    AND (SELECT count(*) FROM nd_submission) < 4096
                RETURNING operation_id, namespace, tenant, caller_scope
            )
            INSERT INTO nd_outbox(namespace, tenant, caller_scope, operation_id, destination, target_id, subscription_version,
                                  operation_type, schema_version, kind, reply_mode, payload, accept_until, execute_until)
            SELECT namespace, tenant, caller_scope, operation_id, :destination, :target, :subscription,
                   :operation, :schema, 'EVENT', 'NONE', :payload, :accept, :execute
            FROM admitted RETURNING operation_id::text AS id
        """.trimIndent(), key + mapOf(
            "input" to input, "destination" to submission.destination, "target" to submission.targetId,
            "subscription" to submission.subscriptionVersion, "operation" to submission.operationType,
            "schema" to submission.schemaVersion, "payload" to submission.payload, "accept" to submission.acceptUntil,
            "execute" to submission.executeUntil, "retain" to submission.retentionUntil,
        )).singleOrNull()?.string("id") ?: throw OutboxAdmissionRejected()
    }

    private fun keyArgs(key: String) =
        mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller, "key" to key)
}

/** Prepare before business SQL; nested calls JOIN only an already prepared transaction. */
suspend fun <R> DbContext.transaction(durable: DurableClient, block: suspend DbContext.() -> R): R =
    durable.transaction(this, block)

private class OutboxEnlistment(val db: DbContext, val writer: OutboxWriter) :
    AbstractCoroutineContextElement(OutboxEnlistment) {
    var owner: Job? = null
    companion object Key : CoroutineContext.Key<OutboxEnlistment>
}

private fun requireOutboxKeys(vararg values: String) {
    require(values.all { it.isNotBlank() && it.length <= 128 && '\u0000' !in it &&
        it.encodeToByteArray(throwOnInvalidSequence = true).size <= 128 })
}

private const val MAX_PAYLOAD = 16_384
private const val SCOPED_KEY = "namespace=:ns AND tenant=:tenant AND caller_scope=:caller AND submission_key=:key"
private const val DIGEST = "'v1:sha256:' || encode(sha256(convert_to(:input, 'UTF8')), 'hex')"

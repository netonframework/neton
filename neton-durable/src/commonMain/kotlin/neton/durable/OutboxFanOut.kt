package neton.durable

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import neton.http.diagnostics.currentHttpTrace

data class OutboxFanOutTarget(val targetId: String, val destination: String, val subscriptionVersion: Int = 1)

/** [operationId] addresses this target's handoff, recovery and retention. */
@Serializable
data class OutboxFanOutMember(val targetId: String, val operationId: String, val messageId: String)

@Serializable
data class OutboxFanOutReceipt(val invocationId: String, val members: List<OutboxFanOutMember>)

/** An identity only, not a committed receipt. */
class EnlistedFanOut internal constructor(val invocationId: String, val members: List<OutboxFanOutMember>)

/** Only the owning prepared transaction can use this capability. */
class OutboxFanOutEnlistment internal constructor(private val fanOut: OutboxFanOut,
    private val checkLifetime: suspend () -> Unit) {
    suspend fun enqueue(key: String, targets: List<OutboxFanOutTarget>, operationType: String, schemaVersion: Int,
        payload: String, acceptUntil: Long, executeUntil: Long, retentionUntil: Long,
        effect: (suspend DbContext.(invocationId: String) -> Unit)? = null): EnlistedFanOut {
        checkLifetime()
        return fanOut.enqueuePrepared(key, targets, operationType, schemaVersion, payload, acceptUntil, executeUntil,
            retentionUntil, effect)
    }
}

/** Prepare the writer before business SQL; a nested call can only join an already prepared writer. */
suspend fun <R> DbContext.transaction(fanOut: OutboxFanOut, block: suspend DbContext.(OutboxFanOutEnlistment) -> R): R =
    fanOut.prepare(this, block)

/** One observation of the local delivery group. Handoff does not imply a business result. */
@Serializable
sealed interface OutboxFanOutStatus {
    @Serializable data class Found(val invocationId: String, val members: List<OutboxOperationView>,
        val writer: OutboxWriter) : OutboxFanOutStatus
    @Serializable data class NotFound(val writer: OutboxWriter) : OutboxFanOutStatus
    @Serializable data object Expired : OutboxFanOutStatus
    @Serializable data object Unknown : OutboxFanOutStatus
    @Serializable data object Forbidden : OutboxFanOutStatus
}

/**
 * PostgreSQL EVENT/NONE fan-out. Resolve trusted destinations before calling this API.
 * There is no business-result wait: each member has independent durable handoff.
 * The original scope/key identifies the entire fixed set. Retry unchanged input after
 * an ambiguous submit; a change to any target, body or deadline is a conflict.
 */
class OutboxFanOut(private val db: DbContext, private val scope: OutboxScope, writer: OutboxWriter) {
    init { require(db.dialect is PostgresDialect) }
    private val bridge = DurableTransactionBridge(db, writer)
    private val reader = OutboxReader(db, bridge, scope, writer)

    /**
     * Observe the invocation, not a child operation ID. [access] must authorize the whole invocation.
     * The read does not poll or send. Expiration hides the whole group's delivery details.
     */
    suspend fun status(invocationId: String, access: OutboxReadAccess): OutboxFanOutStatus =
        reader.fanOutStatus(invocationId, access)

    /** Wait for every member to hand off or quarantine. A Found snapshot may still be pending at the deadline. */
    suspend fun awaitHandoff(invocationId: String, waitMillis: Long, access: OutboxReadAccess): OutboxFanOutStatus =
        pollFanOut(waitMillis) { status(invocationId, access) }

    internal suspend fun status(invocationId: String, access: OutboxReadAccess,
        proveAuthority: suspend () -> MigrationActivationReceipt?): OutboxFanOutStatus =
        reader.fanOutStatus(invocationId, access, proveAuthority)

    suspend fun submit(key: String, targets: List<OutboxFanOutTarget>, operationType: String, schemaVersion: Int,
        payload: String, acceptUntil: Long, executeUntil: Long, retentionUntil: Long): OutboxFanOutReceipt =
        append(key, targets, operationType, schemaVersion, payload, acceptUntil, executeUntil, retentionUntil, null, false)

    internal suspend fun <R> prepare(context: DbContext, block: suspend DbContext.(OutboxFanOutEnlistment) -> R): R =
        bridge.transaction(context) { block(OutboxFanOutEnlistment(this@OutboxFanOut, bridge.outboxLifetime())) }

    internal suspend fun enqueuePrepared(key: String, targets: List<OutboxFanOutTarget>, operationType: String, schemaVersion: Int,
        payload: String, acceptUntil: Long, executeUntil: Long, retentionUntil: Long,
        effect: (suspend DbContext.(String) -> Unit)?): EnlistedFanOut {
        val enlisted = append(key, targets, operationType, schemaVersion, payload, acceptUntil, executeUntil, retentionUntil,
            effect, true)
        return EnlistedFanOut(enlisted.invocationId, enlisted.members)
    }

    private suspend fun append(key: String, targets: List<OutboxFanOutTarget>, operationType: String, schemaVersion: Int,
        payload: String, acceptUntil: Long, executeUntil: Long, retentionUntil: Long,
        effect: (suspend DbContext.(String) -> Unit)?, enlisted: Boolean): OutboxFanOutReceipt {
        require(targets.size in 2..MAX_OUTBOX_FANOUT_TARGETS)
        val ordered = targets.sortedBy { it.targetId }
        require(ordered.zipWithNext().none { (first, second) -> first.targetId == second.targetId })
        for (target in ordered) Submission(key, target.destination, target.targetId, target.subscriptionVersion,
            operationType, schemaVersion, payload, acceptUntil, executeUntil, retentionUntil)
        val rows = JsonArray(ordered.mapIndexed { index, target ->
            JsonArray(listOf(JsonPrimitive(index), JsonPrimitive(target.targetId), JsonPrimitive(target.destination),
                JsonPrimitive(target.subscriptionVersion)))
        })
        val profile = if (effect == null) "neton-outbox-fanout-v1" else "neton-outbox-fanout-local-v1"
        val input = JsonArray(listOf(JsonPrimitive(profile), rows, JsonPrimitive(operationType),
            JsonPrimitive(schemaVersion), JsonPrimitive(payload), JsonPrimitive(acceptUntil), JsonPrimitive(executeUntil),
            JsonPrimitive(retentionUntil))).toString()
        val lookup = mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller,
            "key" to key, "input" to input)
        val persist: suspend DbContext.() -> OutboxFanOutReceipt = {
            val prior = fetchAll("""
                SELECT operation_id::text AS id, request_digest=$FANOUT_DIGEST AS matches,
                    (details_compacted OR retention_until<=extract(epoch FROM clock_timestamp())) AS expired
                FROM nd_submission WHERE namespace=:ns AND tenant=:tenant AND caller_scope=:caller AND submission_key=:key
            """.trimIndent(), lookup).singleOrNull()
            val trace = if (prior == null) currentHttpTrace() else null
            val invocation = if (prior != null) {
                if (!prior.boolean("matches")) throw SubmissionConflict()
                if (prior.boolean("expired")) throw SubmissionExpired()
                prior.string("id")
            } else {
                // One statement and one writer transaction: neither workers nor a failed
                // admission can see a subset of the target set.
                fetchAll("""
                    WITH gate AS MATERIALIZED (
                        SELECT gen_random_uuid() AS invocation
                        FROM (SELECT extract(epoch FROM clock_timestamp()) AS now) t
                        WHERE :accept>t.now AND :retain<=t.now+2592000
                          AND ${bridge.occupiedSlots()}+CAST(:size AS bigint)<=$MAX_OUTBOX_SUBMISSIONS
                    ), members AS MATERIALIZED (
                        SELECT invocation, CASE WHEN value->>0='0' THEN invocation ELSE gen_random_uuid() END AS operation,
                            CASE WHEN value->>0='0' THEN CAST(:key AS text)
                                 WHEN CAST(:size AS bigint)>2 THEN ${sizedMemberKey("invocation", "(value->>1)", "CAST(:size AS bigint)")}
                                 ELSE ${outboxFanOutMemberKey("invocation", "(value->>1)")}
                            END AS member_key,
                            value->>1 AS target, value->>2 AS destination, (value->>3)::integer AS subscription
                        FROM gate CROSS JOIN jsonb_array_elements(CAST(CAST(:targets AS text) AS jsonb))
                    ), reserved AS (
                        INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,operation_id,request_digest,retention_until)
                        SELECT :ns,:tenant,:caller,member_key,operation,$FANOUT_DIGEST,:retain FROM members
                        RETURNING operation_id
                    ), queued AS (
                        INSERT INTO nd_outbox(namespace,tenant,caller_scope,operation_id,destination,target_id,
                            subscription_version,operation_type,schema_version,kind,reply_mode,payload,accept_until,execute_until,
                            delivery_trace_id,delivery_parent_span_id,fanout_invocation_id)
                        SELECT :ns,:tenant,:caller,operation,destination,target,subscription,:operation,:schema,'EVENT','NONE',
                            :payload,:accept,:execute,CAST(:trace AS text),CAST(:parent AS text),invocation
                        FROM members JOIN reserved ON reserved.operation_id=members.operation
                        RETURNING operation_id
                    )
                    SELECT invocation::text AS id FROM gate JOIN queued ON queued.operation_id=gate.invocation
                """.trimIndent(), lookup + mapOf("targets" to rows.toString(), "size" to ordered.size, "accept" to acceptUntil,
                    "retain" to retentionUntil, "execute" to executeUntil, "operation" to operationType,
                    "schema" to schemaVersion, "payload" to payload, "trace" to trace?.traceId, "parent" to trace?.spanId))
                    .singleOrNull()?.string("id") ?: throw OutboxAdmissionRejected()
            }
            // A replay may already have delivered or compacted members. Only fresh groups
            // must still have their original body, caller trace and unused delivery budget.
            val fresh = if (prior == null) """
                AND NOT s.details_compacted AND o.payload=:payload AND o.delivery_state='READY'
                AND o.accept_until>extract(epoch FROM clock_timestamp())
                AND o.attempts=0 AND o.replay_limit=0 AND o.next_attempt_at<=clock_timestamp()
                AND o.last_outcome IS NULL AND NOT o.evidence_applied AND o.evidence_conflict IS NULL
                AND o.delivery_trace_id IS NOT DISTINCT FROM CAST(:trace AS text)
                AND o.delivery_parent_span_id IS NOT DISTINCT FROM CAST(:parent AS text)
            """ else "AND ${outboxGroupIntact("CAST(CAST(:invocation AS text) AS uuid)")}"
            val args = lookup + mapOf("invocation" to invocation, "targets" to rows.toString(),
                "operation" to operationType, "schema" to schemaVersion, "retain" to retentionUntil,
                "accept" to acceptUntil, "execute" to executeUntil) + if (prior == null)
                mapOf("payload" to payload, "trace" to trace?.traceId, "parent" to trace?.spanId) else emptyMap()
            val legacyKey = outboxFanOutMemberKey("o.fanout_invocation_id", "o.target_id")
            val sizedKey = sizedMemberKey("o.fanout_invocation_id", "o.target_id", ordered.size.toString())
            val memberKeys = when {
                ordered.size == 2 -> legacyKey
                prior == null -> sizedKey
                else -> "$legacyKey,$sizedKey"
            }
            // A replay can already have receipts, leases or compacted bodies. Pin their
            // actual state under the writer lock rather than requiring a fresh READY row.
            val snapshot = if (enlisted || prior == null) """
                encode(sha256(convert_to(jsonb_build_array(o,s)::text,'UTF8')),'hex')
            """ else "NULL::text"
            suspend fun readMembers(): List<Pair<OutboxFanOutMember, String?>> {
                val saved = fetchAll("""
                    SELECT o.target_id,o.operation_id::text AS operation,o.message_id::text AS message,
                      $snapshot AS fingerprint,
                      (t.value IS NOT NULL AND s.operation_id IS NOT NULL
                      AND (o.operation_id=o.fanout_invocation_id)=(t.value->>0='0')
                      AND CASE WHEN t.value->>0='0' THEN s.submission_key=CAST(:key AS text)
                          ELSE s.submission_key IN ($memberKeys) END
                      AND s.request_digest=$FANOUT_DIGEST AND s.retention_until=:retain
                      AND ${exclusiveEvent("o", bridge.plansEnabled())}
                      AND o.destination=t.value->>2 AND o.subscription_version=(t.value->>3)::integer
                      AND o.operation_type=:operation AND o.schema_version=:schema
                      AND o.accept_until=:accept AND o.execute_until=:execute
                      $fresh
                      ) IS TRUE AS matches
                    FROM nd_outbox o LEFT JOIN nd_submission s USING(namespace,tenant,caller_scope,operation_id)
                    LEFT JOIN jsonb_array_elements(CAST(CAST(:targets AS text) AS jsonb)) t ON o.target_id=t.value->>1
                    WHERE o.namespace=:ns AND o.tenant=:tenant AND o.caller_scope=:caller
                      AND o.fanout_invocation_id=CAST(CAST(:invocation AS text) AS uuid)
                """.trimIndent(), args).map {
                    if (!it.boolean("matches")) throw OutboxAdmissionRejected()
                    OutboxFanOutMember(it.string("target_id"), it.string("operation"), it.string("message")) to
                        it.stringOrNull("fingerprint")
                }.sortedBy { it.first.targetId }
                if (saved.map { it.first.targetId } != ordered.map { it.targetId }) throw OutboxAdmissionRejected()
                return saved
            }
            val expected = readMembers()
            if (enlisted || prior == null) {
                bridge.verifyAtOwnerExit(if (prior == null) acceptUntil else null, multipleTargets = true) {
                    if (readMembers() != expected) throw OutboxAdmissionRejected()
                }
            }
            if (prior == null && effect != null) {
                effect.invoke(this, invocation)
                if (enlisted && readMembers() != expected) throw OutboxAdmissionRejected()
            }
            OutboxFanOutReceipt(invocation, expected.map { it.first })
        }
        return if (enlisted) bridge.enlistedMutation(persist) else bridge.standalone(write = true, persist)
    }
}

private const val FANOUT_DIGEST = "'v1:sha256:' || encode(sha256(convert_to(:input,'UTF8')),'hex')"
internal const val MAX_OUTBOX_FANOUT_TARGETS = 16

internal fun outboxFanOutMemberKey(invocationSql: String, targetSql: String) =
    "'fanout:v1:' || encode(sha256(convert_to($invocationSql::text || ':' || $targetSql,'UTF8')),'hex')"

private fun sizedMemberKey(invocation: String, target: String, size: String) =
    "'fanout:v2:' || encode(sha256(convert_to($invocation::text || ':' || ($size)::text || ':' || $target,'UTF8')),'hex')"

// Match Kotlin String.compareTo (UTF-16 code units), independent of database locale.
// PostgreSQL compares supplementary code points after the entire BMP by default.
private const val TARGET_ORDER = """
    ARRAY(SELECT CASE WHEN ascii(ch) BETWEEN 57344 AND 65535 THEN ascii(ch)+1114112 ELSE ascii(ch) END
          FROM regexp_split_to_table(member.target_id,'') AS chars(ch))
"""

// Reconstruct the compact JsonArray used at submission, not jsonb::text (which adds spaces).
// A fully redacted group has no body to hash. V2 keys retain the cardinality independently.
internal fun outboxGroups(predicate: String) = """
    SELECT m.fanout_invocation_id,
    (
    count(*) BETWEEN 2 AND $MAX_OUTBOX_FANOUT_TARGETS
    AND bool_and((m.operation_id=m.fanout_invocation_id)=(m.ordinal=0))
    AND count(DISTINCT m.target_id)=count(*) AND count(k.operation_id)=count(*)
    AND count(DISTINCT (m.namespace,m.tenant,m.caller_scope,k.request_digest,k.retention_until,
        m.operation_type,m.schema_version,m.accept_until,m.execute_until,
        m.delivery_trace_id,m.delivery_parent_span_id))=1
    AND count(DISTINCT m.payload) FILTER (WHERE NOT k.details_compacted)<=1
    AND (bool_and(m.ordinal=0 OR k.submission_key=(${outboxFanOutMemberKey("m.fanout_invocation_id", "m.target_id")}))
      OR (count(*)>2 AND bool_and(m.ordinal=0 OR k.submission_key=(${sizedMemberKey("m.fanout_invocation_id", "m.target_id", "m.width")}))))
    AND (bool_and(k.details_compacted AND m.delivery_state='HANDED_OFF' AND m.payload='') OR min(k.request_digest) IN (
        ${groupDigest("neton-outbox-fanout-v1")},
        ${groupDigest("neton-outbox-fanout-local-v1")}
    ))) IS TRUE AS intact
    FROM (
        SELECT member.*,row_number() OVER (PARTITION BY member.fanout_invocation_id ORDER BY $TARGET_ORDER)-1 AS ordinal,
            count(*) OVER (PARTITION BY member.fanout_invocation_id) AS width
        FROM nd_outbox member WHERE $predicate
    ) m LEFT JOIN nd_submission k USING(namespace,tenant,caller_scope,operation_id)
    GROUP BY m.fanout_invocation_id
""".trimIndent()

private fun groupDigest(profile: String) = """
    'v1:sha256:' || encode(sha256(convert_to(
        '["$profile",[' || string_agg('[' || m.ordinal::text || ',' || to_json(m.target_id)::text || ',' ||
          to_json(m.destination)::text || ',' || m.subscription_version::text || ']',',' ORDER BY m.ordinal)
        || '],' || to_json(min(m.operation_type))::text || ',' || min(m.schema_version)::text || ','
        || to_json(min(m.payload) FILTER (WHERE NOT k.details_compacted))::text || ','
        || min(m.accept_until)::text || ',' || min(m.execute_until)::text || ',' || min(k.retention_until)::text || ']',
        'UTF8')),'hex')
""".trimIndent()

internal fun outboxGroupIntact(invocation: String) = """
    (SELECT intact FROM (${outboxGroups("member.fanout_invocation_id=$invocation")}) groups_checked)
""".trimIndent()

// A null group id is not proof of single delivery: even every member could have
// lost its link. Reconstruct Submission.digestInput without jsonb whitespace.
internal fun singleEventMatches(event: String, submission: String) = """
    ($event.kind='EVENT' AND $event.reply_mode='NONE' AND NOT $submission.details_compacted
    AND $submission.request_digest='v1:sha256:' || encode(sha256(convert_to(
        '["neton-outbox-v1","EVENT","NONE",' || to_json($event.destination)::text || ',' ||
        to_json($event.target_id)::text || ',' || $event.subscription_version::text || ',' ||
        to_json($event.operation_type)::text || ',' || $event.schema_version::text || ',' ||
        to_json($event.payload)::text || ',' || $event.accept_until::text || ',' ||
        $event.execute_until::text || ',' || $submission.retention_until::text || ']','UTF8')),'hex'))
""".trimIndent()

internal suspend fun DbContext.hasSenderPlanTable(): Boolean =
    fetchAll("SELECT to_regclass('nd_result_plan') IS NOT NULL AS enabled").single().boolean("enabled")

// Before V030 the plan relation does not exist. Never generate a reference on those writers.
internal fun exclusiveEvent(alias: String, plans: Boolean, grouped: Boolean = false): String {
    if (!plans) return "TRUE"
    val single = "NOT EXISTS (SELECT FROM nd_result_plan p WHERE p.operation_id=$alias.operation_id)"
    if (!grouped) return single
    return """($single AND ($alias.fanout_invocation_id IS NULL OR NOT EXISTS (
        SELECT FROM nd_outbox peer JOIN nd_result_plan p USING(operation_id)
        WHERE peer.fanout_invocation_id=$alias.fanout_invocation_id)))"""
}

internal fun outboxDeliveryIntact(event: String) = """
    (CASE WHEN $event.fanout_invocation_id IS NULL THEN EXISTS (
        SELECT FROM nd_submission original WHERE original.operation_id=$event.operation_id
          AND original.namespace=$event.namespace AND original.tenant=$event.tenant
          AND original.caller_scope=$event.caller_scope AND ${singleEventMatches(event, "original")}
    ) ELSE ${outboxGroupIntact("$event.fanout_invocation_id")} END)
""".trimIndent()

// Single-event lookups also support databases predating V029. Only query the
// fan-out index when the optional column actually contains a group identity.
internal suspend fun DbContext.intactMembership(operation: String, invocation: String?): Boolean {
    val plans = hasSenderPlanTable()
    if (invocation == null) return !plans || fetchAll("""
        SELECT 1 FROM nd_result_plan WHERE operation_id=CAST(:operation AS uuid)
    """.trimIndent(), mapOf("operation" to operation)).isEmpty()
    return fetchAll("""
        SELECT 1 AS intact FROM nd_outbox o
        WHERE o.operation_id=CAST(CAST(:operation AS text) AS uuid)
          AND o.fanout_invocation_id=CAST(CAST(:invocation AS text) AS uuid)
          AND ${outboxGroupIntact("o.fanout_invocation_id")}
          AND ${exclusiveEvent("o", plans, grouped = true)}
    """.trimIndent(), mapOf("operation" to operation, "invocation" to invocation)).size == 1
}

package neton.durable

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import neton.database.api.DbContext
import neton.database.api.Row

@Serializable
data class OutboxContinuationMove(val migration: String, val sourceResource: String, val sourceEpoch: Long,
    val targetResource: String, val targetEpoch: Long, val targetIncarnation: String) {
    init {
        OutboxWriter(sourceResource, sourceEpoch)
        OutboxWriter(targetResource, targetEpoch)
        require(migration.encodeToByteArray().size in 1..128 && '\u0000' !in migration &&
            sourceResource != targetResource && targetEpoch > sourceEpoch && outboxUuid.matches(targetIncarnation))
    }

    internal fun matches(plan: MigrationCutoverPlan) = plan.outboxManaged && migration == plan.migration &&
        sourceResource == plan.sourceResource && sourceEpoch == plan.sourceEpoch && targetResource == plan.targetResource &&
        targetEpoch == plan.targetEpoch && targetIncarnation == plan.targetIncarnation
}

@Serializable
data class OutboxContinuationOffer(val move: OutboxContinuationMove, val offerId: String) {
    init { require(outboxUuid.matches(offerId)) }
}

@Serializable
data class MigrationStandbyReservation(val plan: MigrationCutoverPlan, val continuation: OutboxContinuationOffer? = null)

internal object OutboxContinuationTransfer {
    const val PROFILE = "z:profile"
    const val MAX_TAIL = 4096

    suspend fun installed(db: DbContext): Boolean = db.fetchAll("""
        SELECT to_regclass('public.nd_outbox_continuation_import') IS NOT NULL
           AND to_regprocedure('public.nd_outbox_continuation_target_ready()') IS NOT NULL
           AND $migrationRestoreOpen AS installed
    """.trimIndent()).single().boolean("installed")

    suspend fun hasProfile(db: DbContext): Boolean =
        db.fetchAll("SELECT to_regclass('public.nd_outbox_continuation_profile') IS NOT NULL AS installed")
            .single().boolean("installed") &&
            db.fetchAll("SELECT EXISTS (SELECT 1 FROM nd_outbox_continuation_profile) AS enabled").single().boolean("enabled")

    private fun Row.offer() = OutboxContinuationOffer(OutboxContinuationMove(string("migration_id"),
        string("wire_source"), long("source_epoch"), string("target_resource"), long("target_epoch"),
        string("incarnation")), string("offer"))

    suspend fun offer(db: DbContext, side: String): OutboxContinuationOffer? = db.fetchAll("""
        SELECT *,target_incarnation::text AS incarnation,offer_id::text AS offer,
            COALESCE('outbox-next:' || (to_jsonb(m)->>'prior_activation'),source_resource) AS wire_source
        FROM nd_outbox_continuation_move m WHERE singleton AND side=:side
    """.trimIndent(), mapOf("side" to side)).singleOrNull()?.offer()

    suspend fun pin(db: DbContext, move: OutboxContinuationMove, side: String, id: String?): OutboxContinuationOffer =
        db.fetchAll("""
            INSERT INTO nd_outbox_continuation_move(side,migration_id,source_resource,source_epoch,target_resource,
                target_epoch,target_incarnation,offer_id)
            VALUES (:side,:migration,:source,:source_epoch,:target,:target_epoch,
                CAST(CAST(:incarnation AS text) AS uuid),COALESCE(CAST(CAST(:offer AS text) AS uuid),gen_random_uuid()))
            RETURNING *,target_incarnation::text AS incarnation,offer_id::text AS offer,
                COALESCE('outbox-next:' || (to_jsonb(nd_outbox_continuation_move)->>'prior_activation'),source_resource) AS wire_source
        """.trimIndent(), mapOf("side" to side, "migration" to move.migration, "source" to move.sourceResource,
            "source_epoch" to move.sourceEpoch, "target" to move.targetResource, "target_epoch" to move.targetEpoch,
            "incarnation" to move.targetIncarnation, "offer" to id)).single().offer()

    suspend fun pristine(db: DbContext, move: OutboxContinuationMove): Boolean = db.submissionSlotsIntact() && db.fetchAll("""
        SELECT NOT EXISTS (SELECT 1 FROM nd_submission)
           AND NOT EXISTS (SELECT 1 FROM nd_management_command WHERE scope='outbox-recovery-v1')
           AND NOT EXISTS (SELECT 1 FROM nd_outbox_recovery_audit)
           AND NOT EXISTS (SELECT 1 FROM nd_outbox_continuation_import)
           AND NOT EXISTS (SELECT 1 FROM nd_outbox_continuation_profile)
           AND NOT EXISTS (SELECT 1 FROM nd_outbox_continuation)
           AND NOT EXISTS (SELECT 1 FROM nd_migration_activation)
           AND NOT EXISTS (SELECT 1 FROM nd_migration_control
               WHERE resource_id=:target AND (migration_id<>:migration OR phase<>'FROZEN'))
           AND NOT EXISTS (SELECT 1 FROM nd_migration_cutover WHERE resource_id=:target AND (NOT outbox_managed OR
               (migration_id,source_resource,source_epoch,target_epoch,target_incarnation::text) IS DISTINCT FROM
               (CAST(:migration AS text),CAST(:source AS text),CAST(:source_epoch AS bigint),
                CAST(:target_epoch AS bigint),CAST(:incarnation AS text)))) AS pristine
    """.trimIndent(), mapOf("target" to move.targetResource, "migration" to move.migration,
        "source" to move.sourceResource, "source_epoch" to move.sourceEpoch, "target_epoch" to move.targetEpoch,
        "incarnation" to move.targetIncarnation)).single().boolean("pristine")

    private const val STATE = "public.nd_outbox_continuation_state_v1"
    private const val MAX_STATE_BYTES = 4096

    private suspend fun projectsState(db: DbContext) = db.fetchAll("""
        SELECT to_regclass('$STATE') IS NOT NULL AS enabled
    """.trimIndent()).single().boolean("enabled")

    private fun liveTail(project: Boolean, target: Boolean) = """
        SELECT ('t:'||c.parent_operation_id::text) COLLATE "C" AS cursor,jsonb_build_object('continuation',to_jsonb(c))
            ${if (project) "||jsonb_build_object('state',s.state)" else ""} AS item
        FROM nd_outbox_continuation c ${if (project) "JOIN $STATE s USING(parent_operation_id)" else ""}
        UNION ALL SELECT 'z:profile' COLLATE "C",jsonb_build_object('profile',jsonb_build_object(
            'physical_limit',p.physical_limit,'continuation_reserve',p.continuation_reserve,'offer_id',m.offer_id))
            ${if (project) "||jsonb_build_object('state_version',1)" else ""}
        FROM nd_outbox_continuation_profile p JOIN nd_outbox_continuation_move m
          ON ${if (target) "m.side='TARGET' AND (p.resource_id,p.generation)=(m.target_resource,m.target_epoch)"
                else "m.side='SOURCE' AND (p.resource_id,p.generation)=(m.source_resource,m.source_epoch)"}
    """
    private const val stagedTail = """SELECT cursor COLLATE "C",item FROM nd_outbox_continuation_import"""

    data class View(val sql: String, val target: Boolean)

    suspend fun view(db: DbContext, installedTarget: Boolean = false): View? {
        val live = hasProfile(db)
        if (!installed(db)) {
            if (live) throw MigrationBatchConflict()
            return null
        }
        if (offer(db, "TARGET") != null && !live) {
            if (installedTarget) throw MigrationBatchConflict()
            return View(stagedTail, true)
        }
        if (!live) return null
        if (!db.fetchAll("""
            SELECT 1 FROM nd_outbox_continuation_profile p JOIN nd_outbox_writer w
              ON (p.resource_id,p.generation)=(w.resource_id,w.generation)
        """.trimIndent()).any()) throw MigrationBatchConflict()
        val project = projectsState(db)
        if (project && db.fetchAll("""
            SELECT 1 FROM nd_outbox_continuation c FULL JOIN $STATE s USING(parent_operation_id)
            GROUP BY c.parent_operation_id
            HAVING c.parent_operation_id IS NULL OR count(*)<>1 OR count(s.parent_operation_id)<>1
                OR bool_and(jsonb_typeof(s.state)='object' AND octet_length(s.state::text)<=$MAX_STATE_BYTES) IS NOT TRUE
            LIMIT 1
        """.trimIndent()).isNotEmpty()) throw MigrationBatchConflict()
        return View(liveTail(project, installedTarget), installedTarget)
    }

    fun cursor(row: JsonObject): String? = when {
        "continuation" in row -> "t:" + ((row["continuation"] as? JsonObject)?.get("parent_operation_id") as? JsonPrimitive
            ?: throw MigrationBatchConflict()).content
        "profile" in row -> PROFILE
        else -> null
    }

    suspend fun checkpoint(db: DbContext): Pair<String, Long> = db.fetchAll("""
        SELECT coalesce(max(cursor COLLATE "C"),'') AS last,count(*) AS total FROM nd_outbox_continuation_import
    """.trimIndent()).single().let { it.string("last") to it.long("total") }

    suspend fun stage(db: DbContext, rows: List<JsonObject>, target: OutboxContinuationOffer) {
        val (last, total) = checkpoint(db)
        val cursors = rows.map { cursor(it) ?: throw MigrationBatchConflict() }
        if (last == PROFILE || total + rows.size > MAX_TAIL ||
            cursors.first() <= last || !cursors.zipWithNext().all { (a, b) -> a < b })
            throw MigrationBatchConflict()
        val project = projectsState(db)
        rows.forEach { validateWire(it, target.offerId, project) }
        val exact = db.fetchAll("""
            WITH expected AS (
                SELECT CASE WHEN jsonb_exists(item,'profile') THEN 'z:profile'
                       ELSE 't:'||(item->'continuation'->>'parent_operation_id') END AS cursor,item
                FROM jsonb_array_elements(CAST(CAST(:rows AS text) AS jsonb)) entries(item)
            ), saved AS (
                INSERT INTO nd_outbox_continuation_import(cursor,item)
                SELECT cursor,item FROM expected
                WHERE NOT jsonb_exists(item,'state') OR octet_length((item->'state')::text)<=$MAX_STATE_BYTES
                RETURNING cursor,item
            )
            SELECT NOT EXISTS (TABLE expected EXCEPT ALL TABLE saved) AS exact
        """.trimIndent(), mapOf("rows" to JsonArray(rows).toString())).single().boolean("exact")
        if (!exact) throw MigrationBatchConflict()
    }

    private fun validateWire(row: JsonObject, offerId: String, project: Boolean) {
        if (row.size != (if (project) 2 else 1)) throw MigrationBatchConflict()
        if ("profile" in row) {
            if (project && row["state_version"] != JsonPrimitive(1)) throw MigrationBatchConflict()
            val entry = row["profile"] as? JsonObject ?: throw MigrationBatchConflict()
            if (entry.keys != setOf("physical_limit", "continuation_reserve", "offer_id") ||
                entry["offer_id"] != JsonPrimitive(offerId)) throw MigrationBatchConflict()
            fun limit(key: String): Int {
                val value = entry[key] as? JsonPrimitive ?: throw MigrationBatchConflict()
                if (value.isString) throw MigrationBatchConflict()
                return value.content.toIntOrNull() ?: throw MigrationBatchConflict()
            }
            if (limit("physical_limit") !in 2..MAX_OUTBOX_SUBMISSIONS.toInt() ||
                limit("continuation_reserve") !in 1..<limit("physical_limit")) throw MigrationBatchConflict()
        } else {
            if (project && row["state"] !is JsonObject) throw MigrationBatchConflict()
            val entry = row["continuation"] as? JsonObject ?: throw MigrationBatchConflict()
            if (entry.keys != setOf("parent_operation_id", "namespace", "tenant", "caller_scope",
                    "child_key", "child_digest", "child_operation_id")) throw MigrationBatchConflict()
            for ((key, field) in entry) {
                val value = (field as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw MigrationBatchConflict()
                val valid = when (key) {
                    "parent_operation_id", "child_operation_id" -> outboxUuid.matches(value)
                    "child_digest" -> Regex("v1:sha256:[0-9a-f]{64}").matches(value)
                    else -> value.isNotBlank() && '\u0000' !in value &&
                        value.encodeToByteArray(throwOnInvalidSequence = true).size <= 128
                }
                if (!valid) throw MigrationBatchConflict()
            }
        }
    }

    suspend fun validate(db: DbContext, view: View) {
        val pinned = offer(db, if (view.target) "TARGET" else "SOURCE") ?: throw MigrationBatchConflict()
        // Check both the scoped child key and child UUID; a different row under either is corruption.
        val valid = db.fetchAll("""
            WITH facts AS (${view.sql}), limits AS (
                SELECT item->'profile' AS p FROM facts WHERE cursor='z:profile'
            ), claims AS (
                SELECT (jsonb_populate_record(NULL::nd_outbox_continuation,item->'continuation')).*
                FROM facts WHERE cursor LIKE 't:%'
            ), usage AS (
                SELECT count(*) AS reserved,count(child.operation_id) AS spent,count(*) FILTER (WHERE
                    p.operation_id IS NULL OR parent_event.operation_id IS NULL OR parent_event.fanout_invocation_id IS NOT NULL
                    OR c.child_operation_id IS NULL OR c.parent_operation_id=c.child_operation_id
                    OR (c.child_digest ~ '^v1:sha256:[0-9a-f]{64}$') IS NOT TRUE
                    OR octet_length(c.child_key) NOT BETWEEN 1 AND 128
                    OR (child.operation_id IS NULL AND keyed.operation_id IS NOT NULL)
                    OR (child.operation_id IS NOT NULL AND ((child.namespace,child.tenant,child.caller_scope,
                        child.submission_key,child.request_digest) IS DISTINCT FROM
                        (c.namespace,c.tenant,c.caller_scope,c.child_key,c.child_digest) OR message.operation_id IS NULL
                        OR message.fanout_invocation_id IS NOT NULL
                        OR message.delivery_trace_id IS DISTINCT FROM parent_event.delivery_trace_id
                        OR message.delivery_parent_span_id IS DISTINCT FROM parent_event.delivery_parent_span_id))
                    OR EXISTS (SELECT 1 FROM claims other WHERE other.child_operation_id=c.parent_operation_id)
                ) AS invalid
                FROM claims c
                LEFT JOIN nd_submission p ON (p.namespace,p.tenant,p.caller_scope,p.operation_id)=
                    (c.namespace,c.tenant,c.caller_scope,c.parent_operation_id)
                LEFT JOIN nd_outbox parent_event ON parent_event.operation_id=p.operation_id
                LEFT JOIN nd_submission child ON child.operation_id=c.child_operation_id
                LEFT JOIN nd_submission keyed ON (keyed.namespace,keyed.tenant,keyed.caller_scope,keyed.submission_key)=
                    (c.namespace,c.tenant,c.caller_scope,c.child_key)
                LEFT JOIN nd_outbox message ON message.operation_id=child.operation_id
            )
            SELECT coalesce((SELECT count(*) FROM limits)=1 AND invalid=0
                AND p->>'offer_id'=CAST(:offer_id AS text)
                AND reserved=(SELECT count(DISTINCT parent_operation_id) FROM claims)
                AND reserved=(SELECT count(DISTINCT child_operation_id) FROM claims)
                AND reserved=(SELECT count(DISTINCT (namespace,tenant,caller_scope,child_key)) FROM claims)
                AND (p->>'physical_limit')::int BETWEEN 2 AND $MAX_OUTBOX_SUBMISSIONS
                AND (p->>'continuation_reserve')::int BETWEEN 1 AND (p->>'physical_limit')::int-1
                AND reserved<=(p->>'continuation_reserve')::int
                AND (SELECT count(*) FROM nd_submission)+reserved-spent<=(p->>'physical_limit')::int
                AND (SELECT count(*) FROM nd_submission)-spent<=(p->>'physical_limit')::int-(p->>'continuation_reserve')::int,
                false) AS valid FROM usage LEFT JOIN limits ON true
        """.trimIndent(), mapOf("offer_id" to pinned.offerId)).single().boolean("valid")
        if (!valid) throw MigrationBatchConflict()
    }

    suspend fun hasTargetOffer(db: DbContext): Boolean =
        db.fetchAll("SELECT to_regclass('public.nd_outbox_continuation_move') IS NOT NULL AS present")
            .single().boolean("present") && offer(db, "TARGET") != null

    /** Check the standby without executing application callbacks. Repeated under the activation gate. */
    suspend fun requireReady(db: DbContext, plan: MigrationCutoverPlan): Boolean {
        if (!installed(db) || offer(db, "TARGET")?.move?.matches(plan) != true || hasProfile(db) ||
            !db.fetchAll("SELECT nd_outbox_continuation_target_ready() AS ready").single().boolean("ready"))
            throw MigrationBatchConflict()
        val project = projectsState(db)
        val marked = db.fetchAll("""
            SELECT coalesce(item->'state_version'='1'::jsonb,false) AS marked
            FROM nd_outbox_continuation_import WHERE cursor='z:profile'
        """.trimIndent()).single().boolean("marked")
        if (project != marked) throw MigrationBatchConflict()
        if (project) {
            // An empty, insertable view can still lack the V1 columns needed after source retirement.
            // PostgreSQL INSERT bit (8), or an enabled ROW | INSERT | INSTEAD OF trigger (1 | 4 | 64).
            val usable = db.fetchAll("""
                SELECT relkind='v' AND has_table_privilege(oid,'SELECT') AND has_table_privilege(oid,'INSERT')
                  AND 2=(SELECT count(*) FROM pg_catalog.pg_attribute a
                    WHERE a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped AND
                      ((a.attname='parent_operation_id' AND a.atttypid='pg_catalog.uuid'::regtype)
                       OR (a.attname='state' AND a.atttypid='pg_catalog.jsonb'::regtype)))
                  AND ((pg_relation_is_updatable(oid,false) & 8)<>0 OR EXISTS (
                    SELECT 1 FROM pg_catalog.pg_trigger
                    WHERE tgrelid=c.oid AND NOT tgisinternal AND tgenabled IN ('O','A')
                      AND (tgtype & 69)=69
                  )) AS usable
                FROM pg_catalog.pg_class c WHERE oid=to_regclass('$STATE')
            """.trimIndent()).singleOrNull()?.boolean("usable") == true
            if (!usable || db.fetchAll("SELECT 1 FROM $STATE LIMIT 1").isNotEmpty()) throw MigrationBatchConflict()
        }
        return project
    }

    suspend fun install(db: DbContext, plan: MigrationCutoverPlan) {
        if (!hasTargetOffer(db)) return
        val project = requireReady(db, plan)
        val (last, total) = checkpoint(db)
        if (last != PROFILE) throw MigrationBatchConflict()
        if (db.execute("""
            INSERT INTO nd_outbox_continuation_profile(resource_id,generation,physical_limit,continuation_reserve)
            SELECT :resource,:epoch,(item->'profile'->>'physical_limit')::int,(item->'profile'->>'continuation_reserve')::int
            FROM nd_outbox_continuation_import WHERE cursor='z:profile'
        """.trimIndent(), mapOf("resource" to plan.targetResource, "epoch" to plan.targetEpoch)) != 1L)
            throw MigrationBatchConflict()
        if (db.execute("""
            INSERT INTO nd_outbox_continuation
            SELECT (jsonb_populate_record(NULL::nd_outbox_continuation,item->'continuation')).*
            FROM nd_outbox_continuation_import WHERE cursor LIKE 't:%'
        """.trimIndent()) != total - 1L) throw MigrationBatchConflict()
        if (project) installState(db, total - 1L)
    }

    // Only the pre-provisioned application view can install state. Never execute identifiers from a page.
    private suspend fun installState(db: DbContext, expected: Long) {
        val snapshot = """
            SELECT (item->'continuation'->>'parent_operation_id')::uuid AS parent_operation_id,item->'state' AS state
            FROM nd_outbox_continuation_import WHERE cursor LIKE 't:%'
        """
        if (db.fetchAll("SELECT 1 FROM $STATE LIMIT 1").isNotEmpty()) throw MigrationBatchConflict()
        if (db.execute("""
            INSERT INTO $STATE(parent_operation_id,state)
            SELECT parent_operation_id,state FROM ($snapshot) rows
            WHERE jsonb_typeof(state)='object' AND octet_length(state::text)<=$MAX_STATE_BYTES
            ORDER BY parent_operation_id
        """.trimIndent()) != expected) throw MigrationBatchConflict()
        if (db.fetchAll("""
            WITH original AS ($snapshot), installed AS (SELECT parent_operation_id,state FROM $STATE)
            (TABLE original EXCEPT ALL TABLE installed) UNION ALL (TABLE installed EXCEPT ALL TABLE original)
            LIMIT 1
        """.trimIndent()).isNotEmpty()) throw MigrationBatchConflict()
    }
}

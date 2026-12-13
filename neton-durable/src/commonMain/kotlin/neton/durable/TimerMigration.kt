package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

@Serializable
data class TimerMove(val scope: String, val id: String, val source: String, val target: String) {
    init {
        require(listOf(scope, id, source, target).all { it.isNotBlank() && it.length <= 128 && '\u0000' !in it })
        require(source != target)
    }
}

@Serializable
data class TimerTransfer(val move: TimerMove, val retirementId: String, val digest: String, val snapshot: String)

/** Committed source evidence for routing, without transferring the timer snapshot again. */
@Serializable
data class TimerRetirementReceipt(val move: TimerMove, val retirementId: String, val digest: String) {
    internal fun matches(expected: TimerMove) =
        move == expected && timerUuid.matches(retirementId) && timerDigest.matches(digest)
}

/** Committed target activation, bound to the original source retirement and snapshot digest. */
@Serializable
data class TimerActivationReceipt(val move: TimerMove, val receiptId: String, val retirementId: String, val digest: String)

internal val timerUuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val timerDigest = Regex("[0-9a-f]{64}")
private const val TIMER_LOCK_KEY = "hashtextextended(:scope,72669234)"

/**
 * A bounded, one-way migration of one timer scope. Resource names identify pinned database incarnations.
 * Authenticated lookups must read the configured primary. None of the remote callbacks run in a transaction.
 * Only unused leases are requeued: the exclusive fence waits for started local effects to commit or roll back.
 */
class TimerMigration(private val db: DbContext, private val resource: String) {
    init { require(db.dialect is PostgresDialect && resource.length in 1..128) }

    suspend fun reserve(move: TimerMove): Boolean = maintenance(move, move.target, false) {
        val row = timerFence(move.scope)
        if (row != null) return@maintenance row.string("plan") == plan(move) && row.string("phase") != "RETIRED"
        if (!empty(move.scope)) return@maintenance false
        execute("INSERT INTO nd_timer_cutover(scope,plan,phase) VALUES(:scope,:plan,'STANDBY')", move.args())
        true
    }

    suspend fun reservation(move: TimerMove): TimerMove? {
        check(!db.inTransaction() && resource == move.target)
        return proofRead {
            timerFence(move.scope)?.takeIf {
                it.string("plan") == plan(move) && it.string("phase") in setOf("STANDBY", "ACTIVE")
            }?.let { move }
        }?.value
    }

    suspend fun freeze(move: TimerMove, reservation: suspend (TimerMove) -> TimerMove?): TimerTransfer? {
        check(!db.inTransaction() && resource == move.source)
        val local = proofRead { retirementInTransaction(move) } ?: return null
        local.value?.let { return it }
        if (withTimeoutOrNull(8_000) { reservation(move) } != move) return null
        return maintenance(move, move.source, null) {
            retirementInTransaction(move)?.let { return@maintenance it }
            if (timerFence(move.scope) != null) return@maintenance null
            require(countRows("nd_timer_owner", move.scope) + countRows("nd_timer", move.scope) <= 4096)
            if (!validHistory(move.scope)) return@maintenance null
            execute("""
                UPDATE nd_timer SET state='SCHEDULED',token=NULL,lease_until=NULL,version=version+1
                WHERE scope=:scope AND state='LEASED'
            """.trimIndent(), mapOf("scope" to move.scope))
            val snapshot = snapshot(move.scope)
            require(bounded(snapshot))
            val digest = digest(move, snapshot)
            val receipt = fetchAll("""
                INSERT INTO nd_timer_cutover(scope,plan,phase,receipt_id,snapshot,digest)
                VALUES(:scope,:plan,'RETIRED',gen_random_uuid(),:snapshot,:digest)
                RETURNING receipt_id::text AS receipt
            """.trimIndent(), move.args() + mapOf("snapshot" to snapshot, "digest" to digest)).single().string("receipt")
            TimerTransfer(move, receipt, digest, snapshot)
        }
    }

    suspend fun retirement(move: TimerMove): TimerTransfer? {
        check(!db.inTransaction() && resource == move.source)
        return proofRead { retirementInTransaction(move) }?.value
    }

    /** Read committed evidence on the pinned source outside the caller's transaction. */
    suspend fun retirementReceipt(move: TimerMove): TimerRetirementReceipt? {
        check(!db.inTransaction() && resource == move.source)
        return proofRead {
            fetchAll("""
                SELECT receipt_id::text AS receipt,digest FROM nd_timer_cutover
                WHERE scope=:scope AND plan=:plan AND phase='RETIRED'
            """.trimIndent(), move.args()).singleOrNull()?.let {
                TimerRetirementReceipt(move, it.string("receipt"), it.string("digest"))
            }
        }?.value
    }

    /** Read committed evidence on the pinned target without activating it or contacting the source. */
    suspend fun activationReceipt(move: TimerMove): TimerActivationReceipt? {
        check(!db.inTransaction() && resource == move.target)
        return proofRead {
            fetchAll("""
                SELECT receipt_id::text AS receipt,source_receipt_id::text AS retirement,digest
                FROM nd_timer_cutover WHERE scope=:scope AND plan=:plan AND phase='ACTIVE'
            """.trimIndent(), move.args()).singleOrNull()?.let {
                TimerActivationReceipt(move, it.string("receipt"), it.string("retirement"), it.string("digest"))
            }
        }?.value
    }

    suspend fun activate(move: TimerMove, retired: suspend (TimerMove) -> TimerTransfer?): String? {
        check(!db.inTransaction() && resource == move.target)
        val local = proofRead { activation(move) } ?: return null
        local.value?.let { return it }
        val proof = withTimeoutOrNull(8_000) { retired(move) } ?: return null
        if (!TimerRetirementReceipt(proof.move, proof.retirementId, proof.digest).matches(move) ||
            !bounded(proof.snapshot) || db.digest(move, proof.snapshot) != proof.digest) return null
        return maintenance(move, move.target, null) {
            activation(move)?.let { return@maintenance it }
            val row = timerFence(move.scope)
            if (row?.string("plan") != plan(move) || row.string("phase") != "STANDBY" ||
                !empty(move.scope)) return@maintenance null
            val args = mapOf("scope" to move.scope, "rows" to proof.snapshot)
            for ((table, field) in listOf("nd_timer_owner" to "owners", "nd_timer" to "timers")) {
                val records = "jsonb_populate_recordset(NULL::$table,(CAST(CAST(:rows AS text) AS jsonb))->'$field')"
                check(fetchAll("SELECT 1 FROM $records r WHERE r.scope IS DISTINCT FROM :scope", args).isEmpty())
                execute("INSERT INTO $table SELECT * FROM $records", mapOf("rows" to proof.snapshot))
            }
            check(countRows("nd_timer_owner", move.scope) + countRows("nd_timer", move.scope) <= 4096)
            check(snapshot(move.scope) == proof.snapshot)
            check(validHistory(move.scope)) { "Invalid timer transfer history" }
            check(fetchAll("SELECT 1 FROM nd_timer WHERE scope=:scope AND (state='LEASED' OR token IS NOT NULL)",
                mapOf("scope" to move.scope)).isEmpty())
            fetchAll("""
                UPDATE nd_timer_cutover SET phase='ACTIVE',receipt_id=gen_random_uuid(),
                    source_receipt_id=CAST(:receipt AS uuid),digest=:digest
                WHERE scope=:scope RETURNING receipt_id::text AS receipt
            """.trimIndent(), mapOf("scope" to move.scope, "digest" to proof.digest,
                "receipt" to proof.retirementId)).single().string("receipt")
        }
    }

    private class ProofRead<T>(val value: T)

    private suspend fun <T> proofRead(work: suspend DbContext.() -> T): ProofRead<T>? = db.transaction {
        execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY")
        limitTimerWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
        if (!timerRestoreAvailable()) return@transaction null
        ProofRead(work())
    }

    private suspend fun <T> maintenance(move: TimerMove, expected: String, denied: T, work: suspend DbContext.() -> T): T {
        check(!db.inTransaction() && resource == expected)
        return db.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitTimerWaits()
            if (!timerRestoreAvailable()) return@transaction denied
            timerLock(move.scope, exclusive = true)
            work()
        }
    }

    private suspend fun DbContext.retirementInTransaction(move: TimerMove): TimerTransfer? =
        timerFence(move.scope)?.takeIf { it.string("phase") == "RETIRED" && it.string("plan") == plan(move) }?.let {
            TimerTransfer(move, it.string("receipt"), it.string("digest"), it.string("snapshot"))
        }

    private suspend fun DbContext.activation(move: TimerMove): String? =
        timerFence(move.scope)?.takeIf { it.string("phase") == "ACTIVE" && it.string("plan") == plan(move) }?.string("receipt")

    // Terminal rows from prior incarnations remain queryable. Only current work may be live.
    private suspend fun DbContext.validHistory(scope: String): Boolean = fetchAll("""
        SELECT 1 FROM nd_timer_owner WHERE scope=:scope AND length(slot) NOT BETWEEN 1 AND 128
        UNION ALL
        SELECT 1 FROM nd_timer t LEFT JOIN nd_timer_owner o USING(scope,slot)
        WHERE t.scope=:scope AND (o.slot IS NULL OR t.generation<=0 OR t.due_ms<0
            OR (t.incarnation=o.incarnation AND t.generation>o.generation)
            OR (t.state IN ('SCHEDULED','LEASED') AND
                (t.incarnation,t.generation) IS DISTINCT FROM (o.incarnation,o.generation)))
        LIMIT 1
    """.trimIndent(), mapOf("scope" to scope)).isEmpty()

    private suspend fun DbContext.snapshot(scope: String): String = fetchAll("""
        SELECT jsonb_build_object('owners', COALESCE(
            (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.slot COLLATE "C") FROM nd_timer_owner t WHERE t.scope=:scope), '[]'::jsonb),
            'timers', COALESCE(
            (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.slot COLLATE "C",t.incarnation,t.generation) FROM nd_timer t WHERE t.scope=:scope),
            '[]'::jsonb))::text AS snapshot
    """.trimIndent(), mapOf("scope" to scope)).single().string("snapshot")

    private suspend fun DbContext.digest(move: TimerMove, snapshot: String): String = fetchAll(
        "SELECT encode(sha256(convert_to(:data,'UTF8')),'hex') AS digest",
        mapOf("data" to "neton-timer-move-v1:${plan(move)}:$snapshot")).single().string("digest")

    private suspend fun DbContext.countRows(table: String, scope: String): Long =
        fetchAll("SELECT count(*) AS n FROM $table WHERE scope=:scope", mapOf("scope" to scope)).single().long("n")

    private suspend fun DbContext.empty(scope: String) = countRows("nd_timer_owner", scope) == 0L
    private fun bounded(snapshot: String) = snapshot.length <= 2_000_000 && snapshot.encodeToByteArray().size <= 2_000_000
}

private fun plan(move: TimerMove) = Json.encodeToString(move)
private fun TimerMove.args() = mapOf("scope" to scope, "plan" to plan(this))

private suspend fun DbContext.timerFence(scope: String) =
    fetchAll("SELECT plan,phase,receipt_id::text AS receipt,snapshot,digest FROM nd_timer_cutover WHERE scope=:scope",
        mapOf("scope" to scope)).singleOrNull()

private suspend fun DbContext.timerLock(scope: String, exclusive: Boolean) {
    val fn = if (exclusive) "pg_advisory_xact_lock" else "pg_advisory_xact_lock_shared"
    val isolation = fetchAll("""
        SELECT $fn($TIMER_LOCK_KEY)::text AS locked,
            current_setting('transaction_isolation') AS level
    """.trimIndent(), mapOf("scope" to scope)).single().string("level")
    check(isolation == "read committed") { "Timer admission requires a fresh snapshot after the migration lock" }
}

/** Cap timer SQL waits before taking any migration or domain lock; never widen host limits. */
internal suspend fun DbContext.limitTimerWaits(lockMillis: Int = 5_000, statementMillis: Int = 10_000) =
    limitDurableWaits(lockMillis, statementMillis)

internal suspend fun DbContext.timerAuthority(scope: String): Boolean {
    check(inTransaction())
    if (!timerRestoreAvailable()) return false
    timerLock(scope, exclusive = false)
    return timerWriterPhaseOpen(scope)
}

internal suspend fun DbContext.tryTimerOwnerWrite(scope: String): Boolean {
    check(inTransaction())
    if (!timerRestoreAvailable()) return false
    if (!fetchAll("SELECT pg_try_advisory_xact_lock_shared($TIMER_LOCK_KEY) AS held",
            mapOf("scope" to scope)).single().boolean("held")) return false
    return timerWriterPhaseOpen(scope)
}

private suspend fun DbContext.timerWriterPhaseOpen(scope: String): Boolean {
    val phase = fetchAll("SELECT phase FROM nd_timer_cutover WHERE scope=:scope",
        mapOf("scope" to scope)).singleOrNull()?.string("phase")
    return phase == null || phase == "ACTIVE"
}

/** Validate both sides of the handoff under the same fence as the timer operation. */
internal suspend fun DbContext.routedTimerAdmission(proof: TimerRetirementReceipt) {
    check(inTransaction())
    val scope = mapOf("scope" to proof.move.scope)
    check(fetchAll("SELECT current_setting('transaction_isolation') AS level").single().string("level") ==
        "read committed") { "Timer admission requires a fresh snapshot after the migration lock" }
    if (!timerRestoreAvailable()) throw TimerAuthorityUnavailable()
    if (!fetchAll("SELECT pg_try_advisory_xact_lock_shared($TIMER_LOCK_KEY) AS held",
            scope).single().boolean("held")) throw TimerAuthorityUnavailable()
    if (fetchAll("""
        SELECT 1 FROM nd_timer_cutover
        WHERE scope=:scope AND plan=:plan AND phase='ACTIVE'
          AND source_receipt_id=CAST(:receipt AS uuid) AND digest=:digest
    """.trimIndent(), proof.move.args() + mapOf("receipt" to proof.retirementId, "digest" to proof.digest)).isEmpty())
        throw TimerAuthorityUnavailable()
}

internal suspend fun DbContext.timerRestoreAvailable(): Boolean {
    val gate = fetchAll("""
        SELECT current_setting('transaction_isolation') AS isolation,
            pg_try_advisory_xact_lock_shared(hashtextextended('neton:timer:backup-restore',0)) AS held
    """.trimIndent()).single()
    check(gate.string("isolation") == "read committed") { "Timer restore admission requires READ COMMITTED" }
    if (!gate.boolean("held")) return false
    // Take a fresh snapshot after the lock; the marker is private to the restore owner.
    return fetchAll("SELECT to_regclass('public.nd_timer_restore_quarantine') IS NULL AS writable")
        .single().boolean("writable")
}

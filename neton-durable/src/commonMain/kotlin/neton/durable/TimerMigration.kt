package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

/** Set [includeCommands] only for a dedicated same-name DurableCommands scope on both resources. */
@Serializable
data class TimerMove(val scope: String, val id: String, val source: String, val target: String,
    val includeCommands: Boolean = false) {
    init {
        require(listOf(scope, id, source, target).all { it.isNotBlank() && it.length <= 128 && '\u0000' !in it })
        require(source != target)
        require(!includeCommands || scope != outboxRecoveryCommandScope)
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
        if (!empty(move)) return@maintenance false
        execute("INSERT INTO nd_timer_cutover(scope,plan,phase) VALUES(:scope,:plan,'STANDBY')", move.args())
        flushCutoverConstraints()
        val installed = timerFence(move.scope)
        check(timerRestoreAvailable() && installed?.string("plan") == plan(move) &&
            installed.string("phase") == "STANDBY" && empty(move)) {
            "Timer reservation evidence changed"
        }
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
        val local = proofRead { retirementEvidence(move, includeSnapshot = true) } ?: return null
        // An existing but inconsistent fence is not a fresh move. Do not poll the target.
        local.value?.let { return it.transfer(move) }
        if (withTimeoutOrNull(8_000) { reservation(move) } != move) return null
        return maintenance(move, move.source, null) {
            retirementInTransaction(move)?.let { return@maintenance it }
            if (timerFence(move.scope) != null) return@maintenance null
            require(rowCount(move) <= 4096)
            if (!validHistory(move.scope) || !validCommands(move)) return@maintenance null
            // Derive the intended transfer before a trigger can suppress or alter lease release.
            val snapshot = snapshot(move, requeue = true)
            require(bounded(snapshot))
            execute("""
                UPDATE nd_timer SET state='SCHEDULED',token=NULL,lease_until=NULL,version=version+1
                WHERE scope=:scope AND state='LEASED'
            """.trimIndent(), mapOf("scope" to move.scope))
            val digest = digest(move, snapshot)
            val receipt = newReceipt()
            execute("""
                INSERT INTO nd_timer_cutover(scope,plan,phase,receipt_id,snapshot,digest)
                VALUES(:scope,:plan,'RETIRED',CAST(:receipt AS uuid),:snapshot,:digest)
            """.trimIndent(), move.args() + mapOf("snapshot" to snapshot, "digest" to digest, "receipt" to receipt))
            val transfer = TimerTransfer(move, receipt, digest, snapshot)
            flushCutoverConstraints()
            check(timerRestoreAvailable() && retirementInTransaction(move) == transfer) {
                "Timer retirement evidence changed"
            }
            transfer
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
            retirementEvidence(move, includeSnapshot = false)?.takeIf { it.boolean("verified") }?.let {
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
            val row = timerFence(move.scope)
            if (row?.string("plan") != plan(move)) return@maintenance null
            // A competing controller may have activated while our source lookup was in flight.
            if (row.string("phase") == "ACTIVE") {
                return@maintenance if (row.string("retirement") == proof.retirementId &&
                    row.string("digest") == proof.digest) row.string("receipt") else null
            }
            if (row.string("phase") != "STANDBY" || !empty(move)) return@maintenance null
            val args = mapOf("scope" to move.scope, "rows" to proof.snapshot)
            for ((table, field) in listOf("nd_timer_owner" to "owners", "nd_timer" to "timers")) {
                val records = "jsonb_populate_recordset(NULL::$table,(CAST(CAST(:rows AS text) AS jsonb))->'$field')"
                check(fetchAll("SELECT 1 FROM $records r WHERE r.scope IS DISTINCT FROM :scope", args).isEmpty())
                execute("INSERT INTO $table SELECT * FROM $records", mapOf("rows" to proof.snapshot))
            }
            if (move.includeCommands) importCommands(move, proof.snapshot)
            check(rowCount(move) <= 4096)
            check(snapshot(move) == proof.snapshot)
            check(validCommands(move)) { "Invalid timer command history" }
            check(validHistory(move.scope)) { "Invalid timer transfer history" }
            check(fetchAll("SELECT 1 FROM nd_timer WHERE scope=:scope AND (state='LEASED' OR token IS NOT NULL)",
                mapOf("scope" to move.scope)).isEmpty())
            val receipt = newReceipt()
            execute("""
                UPDATE nd_timer_cutover SET phase='ACTIVE',receipt_id=CAST(:activation AS uuid),
                    source_receipt_id=CAST(:receipt AS uuid),digest=:digest
                WHERE scope=:scope
            """.trimIndent(), mapOf("scope" to move.scope, "digest" to proof.digest,
                "receipt" to proof.retirementId, "activation" to receipt))
            flushCutoverConstraints()
            val installed = timerFence(move.scope)
            check(timerRestoreAvailable() && installed?.string("phase") == "ACTIVE" && installed.string("plan") == plan(move) &&
                installed.string("receipt") == receipt && installed.string("retirement") == proof.retirementId &&
                installed.string("digest") == proof.digest && snapshot(move) == proof.snapshot) {
                "Timer activation evidence changed"
            }
            receipt
        }
    }

    // Maintenance owns the transaction. Drain deferred triggers before the final evidence read,
    // not at COMMIT when a late timer or audit write could escape snapshot verification.
    private suspend fun DbContext.flushCutoverConstraints() {
        flushDurableWrites()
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
            finishMigrationWork(work)
        }
    }

    // Compare the seal and the drained rows in one PostgreSQL snapshot. A late timer or audit
    // write invalidates both the transfer and the compact routing proof, even if the seal is intact.
    private suspend fun DbContext.retirementEvidence(move: TimerMove, includeSnapshot: Boolean): Row? = fetchAll("""
        SELECT receipt_id::text AS receipt,digest${if (includeSnapshot) ",snapshot" else ""},
            CASE WHEN phase='RETIRED' AND plan=:plan THEN
                digest=encode(sha256(convert_to('neton-timer-move-v1:'||plan||':'||snapshot,'UTF8')),'hex')
                AND snapshot=(${snapshotSql(move)})
            ELSE false END AS verified
        FROM nd_timer_cutover WHERE scope=:scope
    """.trimIndent(), move.args()).singleOrNull()

    private fun Row.transfer(move: TimerMove): TimerTransfer? =
        if (boolean("verified")) TimerTransfer(move, string("receipt"), string("digest"), string("snapshot")) else null

    private suspend fun DbContext.retirementInTransaction(move: TimerMove): TimerTransfer? =
        retirementEvidence(move, includeSnapshot = true)?.transfer(move)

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

    private suspend fun DbContext.newReceipt() =
        fetchAll("SELECT gen_random_uuid()::text AS receipt").single().string("receipt")

    private suspend fun DbContext.validCommands(move: TimerMove): Boolean = !move.includeCommands || fetchAll("""
        SELECT 1 FROM nd_management_command c LEFT JOIN nd_management_audit a USING(receipt_id)
        WHERE c.scope=:scope AND (c.outcome IS NULL OR c.outcome IS DISTINCT FROM a.outcome
            OR c.digest !~ '^[0-9a-f]{64}$' OR (${auditTimeSql("a")}) IS NOT TRUE
            OR length(c.actor) NOT BETWEEN 1 AND 128 OR length(c.command_id) NOT BETWEEN 1 AND 128)
        LIMIT 1
    """.trimIndent(), mapOf("scope" to move.scope)).isEmpty()

    private suspend fun DbContext.importCommands(move: TimerMove, snapshot: String) {
        val commands = "jsonb_populate_recordset(NULL::nd_management_command,CAST(CAST(:rows AS text) AS jsonb)->'commands')"
        val rows = mapOf("rows" to snapshot)
        check(fetchAll("SELECT 1 FROM $commands c WHERE c.scope IS DISTINCT FROM :scope",
            rows + ("scope" to move.scope)).isEmpty())
        execute("INSERT INTO nd_management_command SELECT * FROM $commands", rows)
        execute("""
            INSERT INTO nd_management_audit SELECT a.* FROM
                jsonb_populate_recordset(NULL::nd_management_audit,CAST(CAST(:rows AS text) AS jsonb)->'audits') a
            JOIN nd_management_command c USING(receipt_id) WHERE c.scope=:scope
        """.trimIndent(), rows + ("scope" to move.scope))
    }

    private suspend fun DbContext.snapshot(move: TimerMove, requeue: Boolean = false): String =
        fetchAll(snapshotSql(move, requeue), mapOf("scope" to move.scope)).single().string("snapshot")

    private fun snapshotSql(move: TimerMove, requeue: Boolean = false) = """
        SELECT jsonb_build_object(${if (move.includeCommands) commandSnapshot else ""}'owners', COALESCE(
            (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.slot COLLATE "C") FROM nd_timer_owner t WHERE t.scope=:scope), '[]'::jsonb),
            'timers', COALESCE(
            (SELECT jsonb_agg(CASE WHEN $requeue AND t.state='LEASED' THEN
                to_jsonb(t) || jsonb_build_object('state','SCHEDULED','token',NULL,'lease_until',NULL,'version',t.version+1)
                ELSE to_jsonb(t) END ORDER BY t.slot COLLATE "C",t.incarnation,t.generation) FROM nd_timer t WHERE t.scope=:scope),
            '[]'::jsonb))::text AS snapshot
    """.trimIndent()

    // Independent primaries and restore sessions can have different TimeZone settings.
    // YYYY omits the era. Never let a BC write reproduce the sealed AD timestamp.
    private val commandSnapshot = """
        'commands', COALESCE((SELECT jsonb_agg(to_jsonb(c) ORDER BY c.receipt_id)
            FROM nd_management_command c WHERE c.scope=:scope), '[]'::jsonb),
        'audits', COALESCE((SELECT jsonb_agg(to_jsonb(a) || jsonb_build_object('decided_at',
            CASE WHEN ${auditTimeSql("a")} THEN
                to_char(a.decided_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') END) ORDER BY a.receipt_id)
            FROM nd_management_audit a JOIN nd_management_command c USING(receipt_id)
            WHERE c.scope=:scope), '[]'::jsonb),
    """.trimIndent()

    private suspend fun DbContext.digest(move: TimerMove, snapshot: String): String = fetchAll(
        "SELECT encode(sha256(convert_to(:data,'UTF8')),'hex') AS digest",
        mapOf("data" to "neton-timer-move-v1:${plan(move)}:$snapshot")).single().string("digest")

    private suspend fun DbContext.countRows(table: String, scope: String): Long =
        fetchAll("SELECT count(*) AS n FROM $table WHERE scope=:scope", mapOf("scope" to scope)).single().long("n")

    private suspend fun DbContext.rowCount(move: TimerMove) =
        countRows("nd_timer_owner", move.scope) + countRows("nd_timer", move.scope) +
            if (move.includeCommands) 2L * countRows("nd_management_command", move.scope) else 0L

    private suspend fun DbContext.empty(move: TimerMove) = rowCount(move) == 0L
    private fun bounded(snapshot: String) = snapshot.length <= 2_000_000 && snapshot.encodeToByteArray().size <= 2_000_000
}

private fun plan(move: TimerMove) = Json.encodeToString(move)
private fun TimerMove.args() = mapOf("scope" to scope, "plan" to plan(this))

private suspend fun DbContext.timerFence(scope: String) =
    fetchAll("SELECT plan,phase,receipt_id::text AS receipt,source_receipt_id::text AS retirement,snapshot,digest FROM nd_timer_cutover WHERE scope=:scope",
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

// A read of the immutable command history can linearize while maintenance holds
// the write gate. Check both sides of the read so a retired source cannot deny a new key.
internal suspend fun DbContext.requireLocalCommandHistory(scope: String) {
    if (!fetchAll("SELECT to_regclass('nd_timer_cutover') IS NOT NULL AS installed").single().boolean("installed")) return
    if (!timerCommandHistoryLocal(scope)) throw CommandEvidenceUnavailable()
}

private suspend fun DbContext.timerCommandHistoryLocal(scope: String): Boolean {
    val row = fetchAll("SELECT plan,phase FROM nd_timer_cutover WHERE scope=:scope",
        mapOf("scope" to scope)).singleOrNull() ?: return true
    return row.string("phase") == "ACTIVE" || !Json.decodeFromString<TimerMove>(row.string("plan")).includeCommands
}

internal suspend fun DbContext.tryTimerCommandWrite(scope: String): Boolean {
    check(inTransaction())
    // V006 can also be installed without timer migration. Acquire before reading the
    // plan so a concurrent first reservation cannot miss a committing decision.
    if (!fetchAll("SELECT to_regclass('nd_timer_cutover') IS NOT NULL AS installed").single().boolean("installed"))
        return true
    if (!fetchAll("SELECT pg_try_advisory_xact_lock_shared($TIMER_LOCK_KEY) AS held",
            mapOf("scope" to scope)).single().boolean("held")) return false
    return timerCommandHistoryLocal(scope)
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
internal suspend fun DbContext.routedTimerAdmission(proof: TimerRetirementReceipt): String {
    check(inTransaction())
    val scope = mapOf("scope" to proof.move.scope)
    check(fetchAll("SELECT current_setting('transaction_isolation') AS level").single().string("level") ==
        "read committed") { "Timer admission requires a fresh snapshot after the migration lock" }
    if (!timerRestoreAvailable()) throw TimerAuthorityUnavailable()
    if (!fetchAll("SELECT pg_try_advisory_xact_lock_shared($TIMER_LOCK_KEY) AS held",
            scope).single().boolean("held")) throw TimerAuthorityUnavailable()
    return fetchAll("""
        SELECT receipt_id::text AS activation FROM nd_timer_cutover
        WHERE scope=:scope AND plan=:plan AND phase='ACTIVE'
          AND source_receipt_id=CAST(:receipt AS uuid) AND digest=:digest
    """.trimIndent(), proof.move.args() + mapOf("receipt" to proof.retirementId, "digest" to proof.digest))
        .singleOrNull()?.string("activation") ?: throw TimerAuthorityUnavailable()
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

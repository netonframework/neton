package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.adapter.sqlx.isPostgresManagementEvidenceRejected
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

// Our UTC wire format has four year digits and no era. Reject instead of
// serializing a different instant with the same audit representation.
internal fun auditTimeSql(alias: String) =
    """$alias.decided_at >= TIMESTAMPTZ '0001-01-01 00:00:00+00' AND $alias.decided_at < TIMESTAMPTZ '10000-01-01 00:00:00+00'"""

/** Snapshot and authority queries use c for the command and a for its optional audit row. */
@InternalNetonApi
fun managementEvidenceSql(): String = """
    (c.outcome IN ('APPLIED','CONFLICT') AND a.outcome=c.outcome
     AND c.digest ~ '^[0-9a-f]{64}$' AND ${auditTimeSql("a")}
     AND length(c.actor) BETWEEN 1 AND 128 AND length(c.command_id) BETWEEN 1 AND 128)
""".trimIndent()

@Serializable
enum class CommandDecision { APPLIED, CONFLICT }

@Serializable
data class CommandReceipt(val receiptId: String, val decision: CommandDecision)

/** Original decision time from the audit, not the time of a replay or import. */
@Serializable
data class CommandAudit(val receipt: CommandReceipt, val decidedAtUtc: String)

class CommandDenied : Exception()
class CommandIdentityConflict : Exception()
/** The decision cannot be proven. Do not infer absence or issue a replacement command. */
class CommandEvidenceUnavailable : IllegalStateException("Management decision unavailable")

/** Fixed command outcomes plus one audit record, scoped to an authenticated actor. */
class DurableCommands @InternalNetonApi constructor(
    private val db: DbContext,
    private val scope: String,
    private val requireDomainAuthority: suspend DbContext.() -> Unit,
) {
    @OptIn(InternalNetonApi::class)
    constructor(db: DbContext, scope: String) : this(db, scope, {})
    init { require(db.dialect is PostgresDialect && scope.length in 1..128) }

    /**
     * Only return CONFLICT for a definitive business decision. [authorize] must be bounded and
     * side-effect-free: it is also checked in the transaction, after acquiring the key and after
     * the local decision. A later denial withholds the response, not an already committed decision.
     */
    suspend fun execute(actor: String, commandId: String, digest: String, authorize: suspend () -> Boolean,
        decide: suspend DbContext.() -> CommandDecision): CommandReceipt =
        executeGuarded(actor, commandId, digest, authorize, {}) { decide() }

    /**
     * Prepare the timer fence before the first decision takes application locks. Replays return
     * their original receipt without requiring a writable timer scope. A pause leaves no command key.
     */
    suspend fun execute(actor: String, commandId: String, digest: String, timers: DurableTimers,
        authorize: suspend () -> Boolean, decide: suspend DbContext.(EnlistedTimers) -> CommandDecision): CommandReceipt {
        check(timers.database === db) { "Command and timer scope require the same bound DbContext" }
        val evidence = TimerExitEvidence()
        return executeGuarded(actor, commandId, digest, authorize, {}, { evidence.verify() }) {
            TimerTransaction.enlistCommand(this, timers, evidence, decide)
        }
    }

    @OptIn(InternalNetonApi::class)
    internal suspend fun executeGuarded(actor: String, commandId: String, digest: String, authorize: suspend () -> Boolean,
        fence: suspend DbContext.() -> Unit, verifyEvidence: suspend DbContext.(CommandReceipt) -> Unit = {},
        decide: suspend DbContext.(String) -> CommandDecision): CommandReceipt {
        validateDigest(digest)
        val key = preflight(actor, commandId, authorize)
        return deliverAuthorized(authorize) {
            // The completeness guards can also reject a deferred check at commit.
            try {
                durableStorageBoundary { commit(key, digest, authorize, fence, verifyEvidence, decide) }
            } catch (failure: Exception) {
                if (failure.isPostgresManagementEvidenceRejected()) throw CommandEvidenceUnavailable()
                throw failure
            }
        }
    }

    private suspend fun commit(key: Map<String, String>, digest: String, authorize: suspend () -> Boolean, fence: suspend DbContext.() -> Unit,
        verifyEvidence: suspend DbContext.(CommandReceipt) -> Unit,
        decide: suspend DbContext.(String) -> CommandDecision): CommandReceipt = db.transaction {
        limitDurableWaits(requireReadCommitted = true)
        requireDomainAuthority()
        fence()
        if (!timerRestoreAvailable()) throw CommandEvidenceUnavailable()
        // A committed replay needs neither an INSERT lock nor a speculative trigger invocation.
        // Keep the authority fence and domain verification even on this read-only path.
        execute("SAVEPOINT nd_command_reservation")
        limitDurableWaits(lockMillis = 1_000)
        replay(key, digest, verifyEvidence)?.let { return@transaction it }
        // Restore the write wait budget. A concurrent first submission can still win after the miss.
        execute("ROLLBACK TO SAVEPOINT nd_command_reservation")
        val inserted = managementSql {
            fetchAll("""
                INSERT INTO nd_management_command(scope,actor,command_id,digest) VALUES (:scope,:actor,:id,:digest)
                ON CONFLICT DO NOTHING RETURNING receipt_id::text AS receipt,
                    ($where AND digest=:digest AND outcome IS NULL) AS matches
            """.trimIndent(), key + ("digest" to digest)).singleOrNull()
        }
        if (inserted == null) {
            // ON CONFLICT suppresses the row, not writes made by BEFORE INSERT triggers.
            execute("ROLLBACK TO SAVEPOINT nd_command_reservation")
            return@transaction replay(key, digest, verifyEvidence) ?: throw CommandEvidenceUnavailable()
        }
        if (!inserted.boolean("matches")) throw CommandEvidenceUnavailable()
        val receipt = inserted.string("receipt")
        // Only new decisions race the scope snapshot. Replays keep their immutable receipt
        // even while an exclusive cutover is draining active writers.
        if (scope != outboxRecoveryCommandScope && !tryTimerCommandWrite(scope)) throw TimerTransactionPaused()
        if (!authorize()) throw CommandDenied()
        requireCallbackExit()
        val decision = decide(receipt)
        requireCallbackExit()
        val decided = managementSql {
            if (execute("UPDATE nd_management_command SET outcome=:outcome WHERE $where AND outcome IS NULL",
                key + ("outcome" to decision.name)) != 1L) throw CommandEvidenceUnavailable()
            // Capture the database clock once, independently of any trigger rewriting NEW.decided_at.
            fetchAll("""
                WITH stamp AS (SELECT clock_timestamp() AS instant)
                INSERT INTO nd_management_audit(receipt_id,outcome,decided_at)
                SELECT CAST(:receipt AS uuid),:outcome,instant FROM stamp
                RETURNING to_char((SELECT instant FROM stamp) AT TIME ZONE 'UTC',$auditFormat) AS decided
            """.trimIndent(), mapOf("receipt" to receipt, "outcome" to decision.name))
                .singleOrNull()?.string("decided") ?: throw CommandEvidenceUnavailable()
        }
        // This command owns its transaction. Run deferred audit effects before
        // comparing the final command, domain evidence and business decision.
        flushDurableWrites()
        // Affected-row counts cannot prove that the first response will match a later lookup.
        val expected = CommandReceipt(receipt, decision)
        val persisted = try {
            find(key, digest)
        } catch (_: CommandIdentityConflict) {
            throw CommandEvidenceUnavailable()
        }
        if (persisted != CommandAudit(expected, decided)) throw CommandEvidenceUnavailable()
        verifyEvidence(expected)
        requireCallbackExit()
        if (!authorize()) throw CommandDenied()
        requireCallbackExit()
        if (!timerRestoreAvailable()) throw CommandEvidenceUnavailable()
        managementSql { requireLocalCommandHistory(scope) }
        expected
    }

    // An immutable decision can still belong to a retired history. Check after the
    // last wait without taking a write gate: draining alone does not revoke reads.
    private suspend fun DbContext.replay(key: Map<String, String>, digest: String,
        verifyEvidence: suspend DbContext.(CommandReceipt) -> Unit): CommandReceipt? {
        val receipt = try {
            find(key, digest)?.receipt ?: return null
        } catch (conflict: CommandIdentityConflict) {
            managementSql { requireLocalCommandHistory(scope) }
            throw conflict
        }
        verifyEvidence(receipt)
        requireCallbackExit()
        managementSql { requireLocalCommandHistory(scope) }
        currentCoroutineContext().ensureActive()
        return receipt
    }

    suspend fun lookup(actor: String, commandId: String, digest: String, authorize: suspend () -> Boolean): CommandReceipt? =
        readDecision(actor, commandId, digest.also(::validateDigest), authorize, {}, localHistory = true) { it.receipt }

    /** Authorize the actor's command scope. A retired source cannot answer even a missing key. */
    suspend fun lookupAudit(actor: String, commandId: String, authorize: suspend () -> Boolean): CommandAudit? =
        readDecision(actor, commandId, null, authorize, {}, localHistory = true) { it }

    internal suspend fun lookupAuditGuarded(actor: String, commandId: String, authorize: suspend () -> Boolean,
        fence: suspend DbContext.() -> Unit): CommandAudit? =
        readDecision(actor, commandId, null, authorize, fence) { it }

    /** Only the command decision, not proof of remote completion. Authorize the actor's
     * entire command scope. Migrated callers must use the pinned authority instead. */
    suspend fun lookupReceipt(actor: String, commandId: String, authorize: suspend () -> Boolean): CommandReceipt? =
        lookupAudit(actor, commandId, authorize)?.receipt

    internal suspend fun lookupReceiptGuarded(actor: String, commandId: String, authorize: suspend () -> Boolean,
        fence: suspend DbContext.() -> Unit): CommandReceipt? =
        readDecision(actor, commandId, null, authorize, fence) { it.receipt }

    internal suspend fun lookupGuarded(actor: String, commandId: String, digest: String, authorize: suspend () -> Boolean,
        fence: suspend DbContext.() -> Unit): CommandReceipt? {
        validateDigest(digest)
        return readDecision(actor, commandId, digest, authorize, fence) { it.receipt }
    }

    @OptIn(InternalNetonApi::class)
    private suspend fun <T : Any> readDecision(actor: String, commandId: String, digest: String?, authorize: suspend () -> Boolean,
        fence: suspend DbContext.() -> Unit, localHistory: Boolean = false, project: (CommandAudit) -> T): T? {
        val key = preflight(actor, commandId, authorize)
        return deliverAuthorized(authorize) {
            try {
                db.transaction {
                    limitDurableWaits(lockMillis = 1_000, requireReadCommitted = true)
                    requireDomainAuthority()
                    fence()
                    if (!timerRestoreAvailable()) throw CommandEvidenceUnavailable()
                    if (localHistory) requireLocalCommandHistory(scope)
                    // Transaction decorators verify the requested result before commit.
                    find(key, digest, verifyLocalHistory = localHistory)?.let(project)
                }
            } catch (failure: Exception) {
                if (failure.isPostgresLockUnavailable()) throw CommandEvidenceUnavailable()
                throw failure
            }
        }
    }

    private suspend fun <T> deliverAuthorized(authorize: suspend () -> Boolean, observe: suspend () -> T): T {
        val outcome = try {
            observe()
        } catch (conflict: CommandIdentityConflict) {
            if (!authorize()) throw CommandDenied()
            throw conflict
        }
        if (!authorize()) throw CommandDenied()
        return outcome
    }

    private val digestPattern = Regex("[0-9a-f]{64}")

    private fun validateDigest(digest: String) = require(digestPattern.matches(digest))

    private suspend fun preflight(actor: String, id: String, authorize: suspend () -> Boolean): Map<String, String> {
        check(!db.inTransaction()) { "An authoritative command receipt requires its own transaction boundary" }
        require(actor.length in 1..128 && id.length in 1..128)
        if (!authorize()) throw CommandDenied()
        return mapOf("scope" to scope, "actor" to actor, "id" to id)
    }

    // Never translate the SQLSTATE of an enlisted business callback or its deferred effects.
    @OptIn(InternalNetonApi::class)
    private suspend fun <T> managementSql(block: suspend () -> T): T = try {
        block()
    } catch (failure: Exception) {
        if (failure.isPostgresLockUnavailable()) throw CommandEvidenceUnavailable()
        throw failure
    }

    private suspend fun DbContext.find(key: Map<String, String>, digest: String?,
        verifyLocalHistory: Boolean = false): CommandAudit? = managementSql {
        // An inner join would turn a damaged decision into a missing command.
        val row = fetchAll("""
            SELECT c.digest,c.receipt_id::text AS receipt,c.outcome,a.outcome AS audited,
                CASE WHEN ${auditTimeSql("a")} THEN
                    to_char(a.decided_at AT TIME ZONE 'UTC',$auditFormat) END AS decided
            FROM nd_management_command c LEFT JOIN nd_management_audit a USING (receipt_id)
            WHERE $where
        """.trimIndent(), key).singleOrNull()
        // The audit read may have waited across retirement. Even a digest conflict
        // would disclose a decision from a history this writer no longer owns.
        if (verifyLocalHistory) requireLocalCommandHistory(scope)
        if (row == null) return@managementSql null
        val outcome = row.stringOrNull("outcome") ?: throw CommandEvidenceUnavailable()
        if (row.stringOrNull("audited") != outcome) throw CommandEvidenceUnavailable()
        val decided = row.stringOrNull("decided") ?: throw CommandEvidenceUnavailable()
        val stored = row.string("digest")
        if (!digestPattern.matches(stored)) throw CommandEvidenceUnavailable()
        if (digest != null && stored != digest) throw CommandIdentityConflict()
        CommandAudit(CommandReceipt(row.string("receipt"), CommandDecision.valueOf(outcome)), decided)
    }

    private val auditFormat = """'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'"""
    private val where = "scope=:scope AND actor=:actor AND command_id=:id"
}

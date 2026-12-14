package neton.durable

import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

internal fun TimerOwner.validateLookup() {
    require(slot.length in 1..128 && '\u0000' !in slot && generation >= 0 && timerUuid.matches(incarnation))
}

internal suspend fun awaitTimerTerminal(waitMillis: Long, read: suspend () -> AuthorityLookup<TimerStatus>) =
    pollBoundObservation(waitMillis, read, { it.dueMs }) {
        it.state == TimerState.SCHEDULED || it.state == TimerState.LEASED
    }

enum class TimerState { SCHEDULED, LEASED, FIRED, CANCELLED }

/** Exact generation status; never exposes the worker token. */
data class TimerStatus(val timer: TimerOwner, val dueMs: Long, val state: TimerState)

/** The routed timer operation was not admitted. This is not a stale owner or an empty queue. */
class TimerAuthorityUnavailable : IllegalStateException("Timer target authority is unavailable")

/**
 * Access a migrated timer scope only on its activated target. Bind [targetDb], [move], and
 * [readSourceRetirement] from trusted deployment configuration, never request data. Authorize the
 * scope and slots before invoking this API. The callback must read committed evidence from the
 * authenticated, pinned source primary without caching or following redirects, and honor cancellation.
 * There is no fallback to the source or replay on uncertain results.
 */
class TimerAuthority(
    private val targetDb: DbContext,
    private val move: TimerMove,
    private val readSourceRetirement: suspend (TimerMove) -> TimerRetirementReceipt?,
) {
    init { require(targetDb.dialect is PostgresDialect) }

    // Share only the scheduling hint. Every write still resolves a fresh retirement proof.
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    internal val claimPass = kotlin.concurrent.atomics.AtomicReference<DurableTimers.ClaimPass?>(null)

    /**
     * Read the exact incarnation and generation, including terminal history. After a lost schedule
     * acknowledgement, look up the original expected owner's next generation and compare [TimerStatus.dueMs].
     * Neither a hit nor a miss replays the request or proves an arbitrary application effect.
     */
    suspend fun lookup(timer: TimerOwner): AuthorityLookup<TimerStatus> = lookup(timer) { true }

    suspend fun lookup(timer: TimerOwner, authorize: suspend () -> Boolean): AuthorityLookup<TimerStatus> {
        timer.validateLookup()
        checkBoundary()
        return authorizedAuthorityRead(authorize) {
            if (!localAvailable()) return@authorizedAuthorityRead AuthorityLookup.Unknown
            val proof = retirement() ?: return@authorizedAuthorityRead AuthorityLookup.Unknown
            if (!authorize()) throw CommandDenied()
            timers(proof).readGeneration(timer)
        }
    }

    /** Pin the exact generation, not the slot's current owner. Renew retirement proof on every poll. */
    suspend fun awaitTerminal(timer: TimerOwner, waitMillis: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<TimerStatus> =
        awaitTimerTerminal(waitMillis) { lookup(timer, authorize) }

    suspend fun recreate(slot: String, updateOwner: suspend DbContext.() -> Unit = {}): TimerOwner =
        write { recreate(slot, updateOwner) }

    suspend fun retire(expected: TimerOwner, canArchive: suspend DbContext.() -> Boolean,
        archive: suspend DbContext.() -> Unit): Boolean = write { retire(expected, canArchive, archive) }

    suspend fun schedule(expected: TimerOwner, dueMs: Long): TimerOwner? = write { schedule(expected, dueMs) }
    suspend fun cancel(expected: TimerOwner): TimerOwner? = write { cancel(expected) }
    suspend fun claim(leaseMillis: Long): TimerClaim? = write { claim(leaseMillis) }
    suspend fun claimSlot(slot: String, leaseMillis: Long): TimerClaim? = write { claimSlot(slot, leaseMillis) }
    suspend fun renew(claim: TimerClaim, leaseMillis: Long): TimerClaim? = write { renew(claim, leaseMillis) }
    suspend fun abandon(claim: TimerClaim): Boolean = write { abandon(claim) }
    suspend fun fire(claim: TimerClaim, effect: suspend DbContext.() -> Unit): Boolean = write { fire(claim, effect) }
    suspend fun fireAndSchedule(claim: TimerClaim, dueMs: Long, effect: suspend DbContext.() -> Unit): TimerOwner? =
        write { fireAndSchedule(claim, dueMs, effect) }
    suspend fun fireWhen(claim: TimerClaim, before: suspend DbContext.() -> Boolean,
        effect: suspend DbContext.() -> Unit): Boolean = write { fireWhen(claim, before, effect) }

    /** Resolve the original decision only on the verified target, never on a retired copy. */
    suspend fun lookupCommand(actor: String, commandId: String, digest: String,
        authorize: suspend () -> Boolean): CommandReceipt? {
        val timers = commandTimers(authorize)
        return DurableCommands(targetDb, move.scope).lookupGuarded(actor, commandId, digest, authorize) {
            timers.prepareOwnerWrites()
        }
    }

    /** Recover a receipt by key. This does not verify that a proposed retry has the original digest. */
    suspend fun lookupCommand(actor: String, commandId: String, authorize: suspend () -> Boolean): CommandReceipt? {
        val timers = commandTimers(authorize)
        return DurableCommands(targetDb, move.scope).lookupReceiptGuarded(actor, commandId, authorize) {
            timers.prepareOwnerWrites()
        }
    }

    suspend fun lookupCommandAudit(actor: String, commandId: String, authorize: suspend () -> Boolean): CommandAudit? {
        val timers = commandTimers(authorize)
        return DurableCommands(targetDb, move.scope).lookupAuditGuarded(actor, commandId, authorize,
            fence = { timers.prepareOwnerWrites() })
    }

    suspend fun executeCommand(actor: String, commandId: String, digest: String, authorize: suspend () -> Boolean,
        decide: suspend DbContext.(EnlistedTimers) -> CommandDecision): CommandReceipt {
        val timers = commandTimers(authorize)
        val evidence = TimerExitEvidence()
        return DurableCommands(targetDb, move.scope).executeGuarded(actor, commandId, digest, authorize,
            fence = { timers.prepareOwnerWrites() }, verifyEvidence = { evidence.verify() }) {
            TimerTransaction.admitted(this, timers, this@TimerAuthority, commandEvidence = evidence, block = decide)
        }
    }

    private suspend fun commandTimers(authorize: suspend () -> Boolean): DurableTimers {
        checkBoundary()
        check(move.includeCommands) { "Timer plan does not own command history" }
        if (!authorize()) throw CommandDenied()
        return resolveWriteAuthority()
    }

    private suspend fun checkBoundary() {
        check(!targetDb.inTransaction()) { "Routed timer access must not join a caller transaction" }
    }

    private suspend fun retirement() = readSourceRetirement(move)?.takeIf { it.matches(move) }

    private suspend fun localAvailable() = targetDb.transaction {
        execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY")
        limitTimerWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
        timerRestoreAvailable()
    }

    private fun timers(proof: TimerRetirementReceipt) = DurableTimers(targetDb, move.scope, proof, this)

    private suspend fun <T> write(mutate: suspend DurableTimers.() -> T): T {
        checkBoundary()
        return resolveWriteAuthority().mutate()
    }

    internal suspend fun <R> prepare(context: DbContext, block: suspend DbContext.(EnlistedTimers) -> R): R =
        TimerTransaction.open(context, targetDb, this, ::resolveWriteAuthority, block)

    private suspend fun resolveWriteAuthority(): DurableTimers {
        val receipt = authorityRead {
            if (!localAvailable()) return@authorityRead AuthorityLookup.Unknown
            retirement()?.let { AuthorityLookup.Found(it) } ?: AuthorityLookup.Unknown
        }
        if (receipt !is AuthorityLookup.Found) throw TimerAuthorityUnavailable()
        // A proof deadline must never wrap a mutation; a write failure may have committed.
        return timers(receipt.value)
    }
}

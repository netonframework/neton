package neton.durable

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.requireDurableOwnerExit
import neton.database.api.transactionIdentity
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class TimerTransactionPaused : IllegalStateException("Timer scope cannot be prepared for writing")
class TimerOwnerChanged : IllegalStateException("Timer owner no longer matches")

// Only worker operations translate contention. Owner transactions retain the driver's SQLSTATE.
@OptIn(InternalNetonApi::class)
internal suspend fun <R> DbContext.timerWrite(worker: Boolean = false, block: suspend DbContext.() -> R): R = try {
    currentCoroutineContext().ensureActive()
    durableStorageBoundary {
        transaction {
            currentCoroutineContext().ensureActive()
            block().also { currentCoroutineContext().ensureActive() }
        }
    }
} catch (failure: Exception) {
    currentCoroutineContext().ensureActive()
    if (worker && failure.isPostgresLockUnavailable()) throw TimerTransactionPaused()
    throw failure
}

/** Owner writes on the exact timer resource enlisted in the current transaction. */
class EnlistedTimers internal constructor(private val transaction: TimerTransaction) {
    /** Lock and compare before any owner effects, when a mismatch is a permanent command decision. */
    suspend fun matchesOwner(expected: TimerOwner): Boolean = transaction.use { lockExpectedOwner(expected) }

    suspend fun recreate(slot: String, updateOwner: suspend DbContext.() -> Unit = {}): TimerOwner =
        transaction.use { recreate(slot, updateOwner) }

    suspend fun schedule(expected: TimerOwner, dueMs: Long): TimerOwner =
        transaction.use { checkNotNull(schedule(expected, dueMs)) }

    suspend fun cancel(expected: TimerOwner): TimerOwner =
        transaction.use { checkNotNull(cancel(expected)) }

    /** Archive a matching owner or roll back. Neither callback may do external I/O. */
    suspend fun retire(expected: TimerOwner, canArchive: suspend DbContext.() -> Boolean,
        archive: suspend DbContext.() -> Unit) {
        transaction.use { check(retire(expected, canArchive, archive)) }
    }
}

/** Open the local timer fence before the application block locks or updates its owner. */
suspend fun <R> DbContext.transaction(timers: DurableTimers, block: suspend DbContext.(EnlistedTimers) -> R): R =
    TimerTransaction.open(this, timers.database, timers, { timers }, block)

/** Resolve the pinned source evidence before opening the target write transaction. */
suspend fun <R> DbContext.transaction(authority: TimerAuthority, block: suspend DbContext.(EnlistedTimers) -> R): R =
    authority.prepare(this, block)

// A slot may advance repeatedly in a JOIN. Keep the last owner but every generation's final state.
internal class TimerExitEvidence {
    var verifyFence: suspend () -> Unit = {}
    val owners = mutableMapOf<String, suspend () -> Unit>()
    val generations = mutableMapOf<TimerOwner, suspend () -> Unit>()

    suspend fun verify() {
        verifyFence()
        owners.values.forEach { it() }
        generations.values.forEach { it() }
    }
}

@OptIn(DbTransactionBridgeApi::class)
internal class TimerTransaction(
    private val db: DbContext,
    private val binding: Any,
    private val identity: Any,
    private val timers: DurableTimers,
    private val settlingSlot: String?,
    val evidence: TimerExitEvidence,
) : AbstractCoroutineContextElement(Key) {
    private val capability = EnlistedTimers(this)
    private var owner: Job? = null
    private var failure: Throwable? = null

    private suspend fun requireOwner() {
        val context = currentCoroutineContext()
        context.ensureActive()
        check(context[Key] === this && owner != null && context[Job] === owner &&
            db.transactionIdentity() === identity) { "Timer writes require their prepared transaction and owning coroutine" }
        check(failure == null) { "Timer transaction must roll back" }
    }

    suspend fun <R> use(block: suspend DurableTimers.() -> R): R {
        val active = currentCoroutineContext()[Key]
        if (active != null && active !== this && active.db === db) {
            // Only the current owner can poison its batch, never a child probing a stale handle.
            active.requireOwner()
            return active.rollbackOnFailure { error("Timer capability has expired") }
        }
        requireOwner()
        return rollbackOnFailure { block(timers) }
    }

    suspend fun <R> mutate(resource: DurableTimers, slot: String?, block: suspend DbContext.() -> R, stale: (R) -> Boolean): R {
        requireOwner()
        return rollbackOnFailure {
            check(resource === timers) { "Cannot use another timer resource in a prepared transaction" }
            check(slot == null || slot != settlingSlot) { "Only lease settlement may change the firing timer" }
            block(db).also { if (stale(it)) throw TimerOwnerChanged() }
        }
    }

    private inline fun <R> rollbackOnFailure(block: () -> R): R = try {
        block()
    } catch (problem: Throwable) {
        if (failure == null) failure = problem
        throw problem
    }

    companion object Key : CoroutineContext.Key<TimerTransaction> {
        suspend fun <R> open(context: DbContext, db: DbContext, binding: Any,
            resolve: suspend () -> DurableTimers, block: suspend DbContext.(EnlistedTimers) -> R): R {
            check(context === db) { "Timer writes require their exact bound DbContext" }
            val joined = currentCoroutineContext()[Key]
            if (db.transactionIdentity() != null) {
                check(joined != null) { "Timer writes require a prepared timer transaction" }
                joined.requireOwner()
                return joined.rollbackOnFailure {
                    check(joined.binding === binding) { "Timer writes require a prepared timer transaction" }
                    block(db, joined.capability)
                }
            }
            check(joined == null) { "Unexpected timer transaction scope" }
            val timers = resolve()
            return db.timerWrite {
                check(this === db)
                execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                timers.prepareOwnerWrites()
                admitted(db, timers, binding, block = block)
            }
        }

        /** For a command's first decision, after reserving its key but before it takes business locks. */
        suspend fun <R> enlistCommand(context: DbContext, timers: DurableTimers,
            evidence: TimerExitEvidence,
            block: suspend DbContext.(EnlistedTimers) -> R): R {
            timers.prepareOwnerWrites()
            return admitted(context, timers, timers, commandEvidence = evidence, block = block)
        }

        /** The caller already holds the timer fence in this transaction. Never resolve remote evidence here. */
        suspend fun <R> admitted(db: DbContext, timers: DurableTimers, binding: Any, settlingSlot: String? = null,
            commandEvidence: TimerExitEvidence? = null,
            block: suspend DbContext.(EnlistedTimers) -> R): R {
            check(db === timers.database && currentCoroutineContext()[Key] == null)
            val active = checkNotNull(db.transactionIdentity())
            val scope = TimerTransaction(db, binding, active, timers, settlingSlot, commandEvidence ?: TimerExitEvidence())
            scope.evidence.verifyFence = timers::verifyWriteFence
            return withContext(scope) {
                scope.owner = checkNotNull(currentCoroutineContext()[Job])
                try {
                    val value = block(db, scope.capability)
                    scope.failure?.let { throw it }
                    scope.requireOwner()
                    db.requireDurableOwnerExit()
                    // Command owners flush after inserting the audit, not before it.
                    if (commandEvidence == null) {
                        db.flushDurableWrites()
                        scope.evidence.verify()
                        scope.requireOwner()
                    }
                    value
                } finally {
                    scope.owner = null
                }
            }
        }
    }
}

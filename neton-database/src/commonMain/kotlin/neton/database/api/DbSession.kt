package neton.database.api

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.database.adapter.sqlx.SqlxDbContext
import neton.database.sql.Dialect
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Provider-neutral database execution session. */
interface DbSession {
    val dialect: Dialect

    suspend fun query(sql: String, params: Map<String, Any?> = emptyMap()): List<Row>

    suspend fun execute(sql: String, params: Map<String, Any?> = emptyMap()): Long
}

/** Resolves the root or coroutine-scoped transaction session. */
interface DbSessionProvider {
    val dialect: Dialect

    suspend fun current(): DbSession

    suspend fun <R> transaction(block: suspend () -> R): R

    /** 当前协程是否处在 [transaction] 块内。 */
    suspend fun inTransaction(): Boolean
}

internal interface DbTransactionRunner {
    suspend fun <R> run(block: suspend (DbSession) -> R): R
}

/** Framework-only SPI for checking a Neton-owned transaction without exposing its session. */
@RequiresOptIn
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class DbTransactionBridgeApi

/** Compare by reference. Null means no transaction; unsupported and foreign contexts fail closed. */
@DbTransactionBridgeApi
suspend fun DbContext.transactionIdentity(): Any? =
    (this as? SqlxDbContext ?: error("Transaction bridge requires a Neton database context"))
        .transactionIdentity()

internal suspend fun DbSessionProvider.transactionIdentity(): Any? {
    val scope = currentCoroutineContext()[TransactionSession] ?: return null
    check(current() === scope.session) { "Transaction bridge requires the active database session" }
    return scope.session.identity
}

/** A joined framework mutation failed after writes. Only the outer runner may roll back. */
@DbTransactionBridgeApi
suspend fun DbContext.markTransactionRollbackOnly(cause: Throwable) {
    boundTransactionSession().markFailed(cause)
}

/** Framework-only final reads, after the outer block and its children, on the same session. */
@DbTransactionBridgeApi
suspend fun DbContext.verifyTransactionBeforeCommit(verify: suspend () -> Unit) {
    boundTransactionSession().addVerification(verify)
}

/** Share a final-read accumulator across nested JOINs. Keys must be private to the bridge
 * and resource-qualified. The bridge owns synchronization of accumulator mutations.
 */
@DbTransactionBridgeApi
suspend fun <T : Any> DbContext.transactionVerificationState(key: Any, create: () -> T, verify: suspend (T) -> Unit): T =
    boundTransactionSession().verificationState(key, create, verify)

/** Call only at the owning bridge's exit, before flushing or verifying under its pinned Job. */
@DbTransactionBridgeApi
suspend fun DbContext.requireDurableOwnerExit() {
    requireTransactionCommittable()
    // Waiting here can deadlock a child that needs the writer lock held until commit.
    check(currentCoroutineContext().job.children.none()) { "Durable transaction has unfinished child jobs" }
}

/** Check before flushing deferred effects. The runner still checks again before COMMIT. */
@DbTransactionBridgeApi
suspend fun DbContext.requireTransactionCommittable() {
    currentCoroutineContext().ensureActive()
    boundTransactionSession().requireCommittable()
}

@OptIn(DbTransactionBridgeApi::class)
private suspend fun DbContext.boundTransactionSession(): ScopedDbSession {
    val session = checkNotNull(currentCoroutineContext()[TransactionSession]).session
    check(transactionIdentity() === session.identity)
    return session
}

/** Shared coroutine-scoping behavior used by every database adapter. */
internal class CoroutineDbSessionProvider(
    private val root: DbSession,
    private val transactions: DbTransactionRunner,
) : DbSessionProvider {
    override val dialect: Dialect get() = root.dialect

    override suspend fun current(): DbSession =
        ownedSession() ?: root

    override suspend fun inTransaction(): Boolean = ownedSession() != null

    private suspend fun ownedSession(): ScopedDbSession? {
        val scope = currentCoroutineContext()[TransactionSession] ?: return null
        check(scope.provider === this) { "Cannot use another database resource inside an active transaction" }
        return scope.session.also { it.requireActive() }
    }

    override suspend fun <R> transaction(block: suspend () -> R): R {
        val joined = ownedSession()
        if (joined != null) {
            // JOIN has no savepoint: catching the inner failure cannot undo its writes.
            try {
                return block()
            } catch (failure: Throwable) {
                joined.markFailed(failure)
                throw failure
            }
        }
        return transactions.run { transactionSession ->
            val scoped = ScopedDbSession(transactionSession)
            try {
                val owner = TransactionSession(this, scoped)
                val result = withContext(owner) { block() }
                // Check after structured children finish, before returning to the driver's COMMIT.
                currentCoroutineContext().ensureActive()
                scoped.requireCommittable()
                scoped.verify(owner)
                result
            } finally {
                scoped.close()
            }
        }
    }
}

@OptIn(ExperimentalAtomicApi::class)
private class ScopedDbSession(
    private val delegate: DbSession,
) : DbSession {
    private val active = AtomicBoolean(true)
    private val failure = AtomicReference<Throwable?>(null)
    private class Verification(val read: suspend () -> Unit, val next: Verification?,
        val key: Any? = null, val state: Any? = null)
    private val pending = AtomicReference<Verification?>(null)
    val identity = Any()

    override val dialect: Dialect get() = delegate.dialect

    override suspend fun query(sql: String, params: Map<String, Any?>): List<Row> {
        requireActive()
        return delegate.query(sql, params)
    }

    override suspend fun execute(sql: String, params: Map<String, Any?>): Long {
        requireActive()
        return delegate.execute(sql, params)
    }

    fun requireActive() = check(active.load()) { "Transaction session is no longer active" }

    fun markFailed(cause: Throwable) {
        requireActive()
        failure.compareAndSet(null, cause)
    }

    fun requireCommittable() { failure.load()?.let { throw it } }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> verificationState(key: Any, create: () -> T, verify: suspend (T) -> Unit): T {
        requireActive()
        while (true) {
            val head = pending.load()
            var item = head
            while (item != null) {
                if (item.key == key) return item.state as T
                item = item.next
            }
            val state = create()
            if (pending.compareAndSet(head, Verification({ verify(state) }, head, key, state))) return state
        }
    }

    fun addVerification(read: suspend () -> Unit) {
        requireActive()
        do {
            val head = pending.load()
        } while (!pending.compareAndSet(head, Verification(read, head)))
    }

    suspend fun verify(owner: TransactionSession) {
        val head = pending.load() ?: return
        withContext(owner) {
            var item: Verification? = head
            while (item != null) {
                item.read()
                item = item.next
            }
        }
        currentCoroutineContext().ensureActive()
        requireCommittable()
        check(pending.load() === head) { "Cannot enlist writes during final verification" }
    }

    fun close() {
        active.store(false)
        pending.store(null)
    }
}

private class TransactionSession(
    val provider: CoroutineDbSessionProvider,
    val session: ScopedDbSession,
) : AbstractCoroutineContextElement(TransactionSession) {
    companion object Key : CoroutineContext.Key<TransactionSession>
}

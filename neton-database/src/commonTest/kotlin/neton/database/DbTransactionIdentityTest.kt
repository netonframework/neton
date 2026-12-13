package neton.database

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import neton.database.adapter.sqlx.SqlxDbContext
import neton.database.api.CoroutineDbSessionProvider
import neton.database.api.DbContext
import neton.database.api.DbSession
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.DbTransactionRunner
import neton.database.api.Row
import neton.database.api.markTransactionRollbackOnly
import neton.database.api.requireDurableOwnerExit
import neton.database.api.requireTransactionCommittable
import neton.database.api.transactionIdentity
import neton.database.api.verifyTransactionBeforeCommit
import neton.database.sql.PostgresDialect
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

@OptIn(DbTransactionBridgeApi::class)
class DbTransactionIdentityTest {
    @Test
    fun ownerExitRejectsPendingChildrenButAllowsJoinedWork() = runTest {
        val runner = BridgeRunner()
        val db: DbContext = dbWith(runner)
        val failure = assertFailsWith<IllegalStateException> {
            db.transaction {
                CoroutineScope(currentCoroutineContext()).launch { kotlinx.coroutines.awaitCancellation() }
                requireDurableOwnerExit()
            }
        }
        assertEquals("Durable transaction has unfinished child jobs", failure.message)
        assertEquals(1, runner.rollbacks)
        db.transaction {
            CoroutineScope(currentCoroutineContext()).launch {}.join()
            requireDurableOwnerExit()
        }
    }

    @Test
    fun joinedChecksBelongToTheOuterTransactionAndNeverFollowTheSession() = runTest {
        val runner = BridgeRunner()
        val db: DbContext = dbWith(runner)
        val foreign: DbContext = dbWith(BridgeRunner())
        assertFailsWith<IllegalStateException> { db.verifyTransactionBeforeCommit {} }
        val writes = runner.session.executed
        db.transaction {
            val owner = checkNotNull(transactionIdentity())
            assertFailsWith<IllegalStateException> { foreign.verifyTransactionBeforeCommit {} }
            transaction {
                verifyTransactionBeforeCommit {
                    assertSame(owner, transactionIdentity())
                    execute("verify")
                }
            }
            assertEquals(emptyList(), writes)
            execute("outer")
        }
        assertEquals(listOf("outer", "verify"), writes)
        assertFailsWith<RollbackProbe> {
            db.transaction { verifyTransactionBeforeCommit { throw RollbackProbe() } }
        }
        assertFailsWith<RollbackProbe> {
            db.transaction {
                verifyTransactionBeforeCommit { execute("must not run") }
                markTransactionRollbackOnly(RollbackProbe())
            }
        }
        assertFailsWith<IllegalStateException> {
            db.transaction {
                verifyTransactionBeforeCommit { verifyTransactionBeforeCommit { execute("late") } }
            }
        }
        assertFailsWith<IllegalStateException> {
            db.transaction {
                verifyTransactionBeforeCommit {
                    CoroutineScope(currentCoroutineContext()).launch {
                        verifyTransactionBeforeCommit { execute("late child") }
                    }
                }
            }
        }
        db.transaction { execute("next") }
        assertEquals(4, runner.rollbacks)
        assertEquals(listOf("outer", "verify", "next"), writes)
    }

    @Test
    fun rollbackOnlyPreservesFirstFailureAndDoesNotFollowTheReusedSession() = runTest {
        val db: DbContext = dbWith(BridgeRunner())
        val foreign: DbContext = dbWith(BridgeRunner())
        val first = IllegalStateException("first")
        assertFailsWith<IllegalStateException> { db.markTransactionRollbackOnly(first) }
        assertFailsWith<IllegalStateException> { db.requireTransactionCommittable() }
        db.transaction {
            assertFailsWith<IllegalStateException> { foreign.markTransactionRollbackOnly(first) }
            assertFailsWith<IllegalStateException> { foreign.requireTransactionCommittable() }
            requireTransactionCommittable()
        }
        val failure = assertFailsWith<IllegalStateException> {
            db.transaction {
                transaction { markTransactionRollbackOnly(first) }
                markTransactionRollbackOnly(IllegalStateException("later"))
                assertSame(first, assertFailsWith<IllegalStateException> { requireTransactionCommittable() })
            }
        }
        assertSame(first, failure)
        assertEquals(42, db.transaction { requireTransactionCommittable(); 42 })
    }

    @Test
    fun identityIsScopedToOneTransactionEvenWhenTheRunnerReusesItsSession() = runTest {
        val runner = BridgeRunner()
        val db: DbContext = dbWith(runner)
        assertNull(db.transactionIdentity())
        val first = db.transaction {
            val outer = checkNotNull(transactionIdentity())
            transaction { assertSame(outer, transactionIdentity()) }
            outer
        }
        assertEquals(1, runner.starts)
        assertNull(db.transactionIdentity())
        db.transaction { assertNotSame(first, checkNotNull(transactionIdentity())) }
        assertEquals(2, runner.starts)
    }

    @Test
    fun foreignProviderCannotJoinBorrowOrOpenAnotherTransaction() = runTest {
        val first = BridgeRunner()
        val second = BridgeRunner()
        val a: DbContext = dbWith(first)
        val b: DbContext = dbWith(second)
        val alias = object : DbContext by a {}
        a.transaction {
            val identity = checkNotNull(transactionIdentity())
            assertFailsWith<IllegalStateException> { b.transactionIdentity() }
            assertFailsWith<IllegalStateException> { b.inTransaction() }
            assertFailsWith<IllegalStateException> { b.execute("foreign") }
            assertFailsWith<IllegalStateException> { b.transaction { throw AssertionError("foreign transaction ran") } }
            assertFailsWith<IllegalStateException> { alias.transactionIdentity() }
            assertSame(identity, transactionIdentity())
            execute("owned")
        }
        assertEquals(listOf("owned"), first.session.executed)
        assertEquals(emptyList(), second.session.executed)
        assertEquals(0, second.starts)
    }

    @Test
    fun capturedScopeCannotProveOrExecuteAfterRollback() = runTest {
        val runner = BridgeRunner()
        val db: DbContext = dbWith(runner)
        lateinit var captured: CoroutineContext
        assertFailsWith<RollbackProbe> {
            db.transaction {
                captured = currentCoroutineContext().minusKey(Job)
                checkNotNull(transactionIdentity())
                throw RollbackProbe()
            }
        }
        assertEquals(1, runner.rollbacks)
        assertNull(db.transactionIdentity())
        withContext(captured) {
            assertFailsWith<IllegalStateException> { db.transactionIdentity() }
            assertFailsWith<IllegalStateException> { db.execute("escaped") }
        }
        assertEquals(emptyList(), runner.session.executed)
    }

    @Test
    fun independentCoroutinesGetDifferentIdentitiesOnTheSameProvider() = runTest {
        val db: DbContext = dbWith(BridgeRunner())
        val entered = CompletableDeferred<Any>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            db.transaction {
                entered.complete(checkNotNull(transactionIdentity()))
                release.await()
            }
        }
        try {
            val identity = entered.await()
            db.transaction { assertNotSame(identity, checkNotNull(transactionIdentity())) }
        } finally {
            release.complete(Unit)
        }
        first.await()
    }

    private fun dbWith(runner: BridgeRunner): SqlxDbContext =
        SqlxDbContext(CoroutineDbSessionProvider(BridgeSession(), runner))

    private class BridgeRunner : DbTransactionRunner {
        val session = BridgeSession()
        var starts = 0
        var rollbacks = 0

        override suspend fun <R> run(block: suspend (DbSession) -> R): R {
            starts++
            return try {
                block(session)
            } catch (error: Throwable) {
                rollbacks++
                throw error
            }
        }
    }

    private class BridgeSession : DbSession {
        override val dialect = PostgresDialect
        val executed = mutableListOf<String>()
        override suspend fun query(sql: String, params: Map<String, Any?>): List<Row> = emptyList()
        override suspend fun execute(sql: String, params: Map<String, Any?>): Long {
            executed += sql
            return 1
        }
    }

    private class RollbackProbe : RuntimeException()
}

package neton.saga

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.saga.RecoveryQueueLane.COMPENSATION
import neton.saga.RecoveryQueueLane.NORMAL
import neton.saga.RecoveryQueueLane.RESULT
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class SerialSagaCapacityPostgresTest {
    @Test
    fun capacityProofCannotEscapeItsOwningCoroutineOrTransaction() = postgres { left, right, scope ->
        val capacity = capacity(scope)
        lateinit var escaped: SerialSagaCapacity.Gate
        left.transaction {
            capacity.withGate(this) {
                escaped = this
                reservePending("owned", NORMAL)
                coroutineScope {
                    async {
                        assertFailsWith<IllegalStateException> { escaped.releasePending("owned") }
                        assertFailsWith<IllegalStateException> { escaped.reservePending("foreign", COMPENSATION) }
                        assertFailsWith<IllegalStateException> { escaped.availableWorkerLanes() }
                    }.await()
                }
                assertEquals(NORMAL, pendingLane("owned"))
                assertNull(pendingLane("foreign"))
            }
            assertFailsWith<IllegalStateException> { escaped.releasePending("owned") }
        }
        right.transaction {
            capacity.withGate(this) {
                assertFailsWith<IllegalStateException> { escaped.releasePending("owned") }
                assertEquals(NORMAL, pendingLane("owned"))
                assertNull(pendingLane("foreign"))
                assertTrue(releasePending("owned"))
                reservePending("recovery", COMPENSATION)
                reservePending("result", RESULT)
                reservePending("replacement", NORMAL)
            }
        }
    }

    @Test
    fun pendingAdmissionIsSerializedAndBothRecoveryLanesAreReserved() = postgres { left, right, scope ->
        pendingWriteFailures(left, right, "$scope-fault")
        val a = capacity(scope)
        val b = capacity(scope)
        coroutineScope {
            val admitted = CompletableDeferred<Unit>()
            val contending = CompletableDeferred<Unit>()
            val winner = async {
                left.transaction {
                    a.withGate(this) {
                        reservePending("first", NORMAL)
                        admitted.complete(Unit)
                        contending.await()
                    }
                }
            }
            admitted.await()
            val loser = async {
                val denied = assertFailsWith<SerialSagaPendingCapacityPaused> {
                    right.transaction {
                        contending.complete(Unit)
                        b.withGate(this) { reservePending("second", NORMAL) }
                    }
                }
                assertEquals(RecoveryQueuePause.NORMAL_LIMIT, denied.reason)
            }
            winner.await()
            loser.await()
        }
        right.transaction {
            b.withGate(this) {
                assertEquals(NORMAL, pendingLane("first"))
                assertNull(pendingLane("second"))
                reservePending("undo", COMPENSATION)
            }
        }
        assertEquals(RecoveryQueuePause.LANE_RESERVATION, assertFailsWith<SerialSagaPendingCapacityPaused> {
            left.transaction { a.withGate(this) { reservePending("another-undo", COMPENSATION) } }
        }.reason)
        left.transaction { a.withGate(this) { reservePending("continue", RESULT) } }
        right.transaction { b.withGate(this) { reservePending("continue", RESULT) } }
        assertEquals(RecoveryQueuePause.PHYSICAL_BOUND, assertFailsWith<SerialSagaPendingCapacityPaused> {
            right.transaction { b.withGate(this) { reservePending("overflow", RESULT) } }
        }.reason)

        assertFailsWith<IllegalStateException> {
            left.transaction {
                a.withGate(this) {
                    assertTrue(releasePending("first"))
                    error("abort checkpoint transition")
                }
            }
        }
        right.transaction {
            b.withGate(this) {
                assertEquals(NORMAL, pendingLane("first"))
                assertTrue(releasePending("first"))
                reservePending("second", NORMAL)
            }
        }
        assertFailsWith<SerialSagaCapacityProfileMismatch> {
            right.transaction {
                SerialSagaCapacity(scope, limits, limits.copy(physical = 4)).withGate(this) {
                    error("mismatched instance reached admission")
                }
            }
        }
        assertFailsWith<SerialSagaCapacityProfileMismatch> {
            left.transaction {
                SerialSagaCapacity(scope, limits.copy(physical = 4), limits).withGate(this) {
                    error("mismatched instance reached admission")
                }
            }
        }
    }

    private suspend fun pendingWriteFailures(left: DbContext, right: DbContext, scope: String) {
        val pool = capacity(scope)
        val probe = "pending_probe_${Random.nextInt(Int.MAX_VALUE)}"
        // The sequence survives rollback; neither the trigger nor the caller's marker should.
        left.execute("CREATE TABLE $probe (n bigserial, source text)")
        suspend fun verify(attempts: Long, expected: RecoveryQueueLane?) {
            val witness = right.fetchAll("SELECT last_value,is_called FROM ${probe}_n_seq").single()
            assertTrue(witness.boolean("is_called"))
            assertEquals(attempts, witness.long("last_value"))
            assertTrue(right.fetchAll("SELECT 1 FROM $probe").isEmpty())
            right.transaction { pool.withGate(this) { assertEquals(expected, pendingLane("intent")) } }
        }
        try {
            var reserved = false
            assertFailsWith<IllegalStateException> {
                left.transaction {
                    execute("""
                        CREATE FUNCTION $probe() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            UPDATE ns_serial_saga_pending_capacity SET lane='RESULT'
                            WHERE scope=NEW.scope AND invocation_id=NEW.invocation_id;
                            IF FOUND THEN INSERT INTO $probe(source) VALUES ('drift'); END IF;
                            RETURN NULL;
                        END $$
                    """.trimIndent())
                    execute("""
                        CREATE CONSTRAINT TRIGGER $probe AFTER INSERT ON ns_serial_saga_pending_capacity
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION $probe()
                    """.trimIndent())
                    pool.withGate(this) {
                        reservePending("intent", NORMAL)
                        assertEquals(NORMAL, pendingLane("intent"))
                    }
                    reserved = true
                }
            }
            assertTrue(reserved)
            verify(1L, null)
            right.transaction { pool.withGate(this) { reservePending("intent", NORMAL) } }

            var caught: IllegalStateException? = null
            val failure = assertFailsWith<IllegalStateException> {
                left.transaction {
                    execute("""
                        CREATE FUNCTION $probe() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            INSERT INTO $probe(source) VALUES ('suppressed');
                            RETURN NULL;
                        END $$
                    """.trimIndent())
                    execute("""
                        CREATE TRIGGER $probe BEFORE DELETE ON ns_serial_saga_pending_capacity
                        FOR EACH ROW EXECUTE FUNCTION $probe()
                    """.trimIndent())
                    pool.withGate(this) {
                        caught = assertFailsWith<IllegalStateException> { releasePending("intent") }
                    }
                    assertEquals(1L, execute("INSERT INTO $probe(source) VALUES ('after catch')"))
                }
            }
            assertSame(assertNotNull(caught), failure)
            verify(3L, NORMAL)
            right.transaction { pool.withGate(this) { assertTrue(releasePending("intent")) } }
        } finally {
            // A broken implementation might have committed the fault DDL with the reservation.
            left.execute("DROP TRIGGER IF EXISTS $probe ON ns_serial_saga_pending_capacity")
            left.execute("DROP FUNCTION IF EXISTS $probe()")
            left.execute("DROP TABLE $probe")
        }
    }

    @Test
    fun workerPermitsAreSharedAndReclaimedWithoutReleasingNewerAttempts() = postgres { left, right, scope ->
        val a = capacity(scope)
        val b = capacity(scope)
        val lease = left.fetchAll("""
            SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint+60000 AS deadline
        """.trimIndent()).single().long("deadline")
        val joined = left.transaction {
            val tx = this
            a.withGate(tx) {
                reservePending("joined", NORMAL)
                val old = assertNotNull(tryAcquireWorker("joined", 1, NORMAL, lease))
                b.withGate(tx) {
                    assertTrue(releasePending("joined"))
                    assertTrue(releaseWorker(old))
                    reservePending("joined", COMPENSATION)
                    assertNotNull(tryAcquireWorker("joined", 2, RESULT, lease))
                }
            }
        }
        var rewritten = false
        assertFailsWith<IllegalStateException> {
            right.transaction {
                b.withGate(this) {
                    assertTrue(releaseWorker(joined))
                    assertNotNull(tryAcquireWorker("joined", 3, NORMAL, lease))
                }
                assertEquals(1L, execute("""
                    UPDATE ns_serial_saga_worker_capacity SET token=gen_random_uuid()
                    WHERE scope=:scope AND invocation_id='joined'
                """.trimIndent(), mapOf("scope" to scope)))
                rewritten = true
            }
        }
        assertTrue(rewritten)
        left.transaction {
            a.withGate(this) {
                assertEquals(COMPENSATION, pendingLane("joined"))
                assertTrue(releasePending("joined"))
                assertTrue(releaseWorker(joined))
            }
        }
        val first = left.transaction {
            a.withGate(this) { assertNotNull(tryAcquireWorker("invoke", 1, NORMAL, lease)) }
        }
        right.transaction {
            // Even zero-row DML fires statement triggers. Keep a free RESULT lane so
            // the duplicate acquisition is refused by identity, not by capacity.
            execute("CREATE TEMP TABLE capacity_statements (op text) ON COMMIT DROP")
            execute("""
                CREATE FUNCTION witness_capacity_statement() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO capacity_statements VALUES (TG_TABLE_NAME || ':' || TG_OP);
                    RETURN NULL;
                END $$
            """.trimIndent())
            execute("""
                CREATE TRIGGER pending_statement AFTER DELETE ON ns_serial_saga_pending_capacity
                FOR EACH STATEMENT EXECUTE FUNCTION witness_capacity_statement()
            """.trimIndent())
            execute("""
                CREATE TRIGGER worker_statement AFTER INSERT OR DELETE ON ns_serial_saga_worker_capacity
                FOR EACH STATEMENT EXECUTE FUNCTION witness_capacity_statement()
            """.trimIndent())
            b.withGate(this) {
                assertFalse(releasePending("missing"))
                assertFalse(releasePending("missing", NORMAL))
                assertEquals(setOf(COMPENSATION, RESULT), availableWorkerLanes())
                assertNull(tryAcquireWorker("invoke", 2, RESULT, lease))
                assertTrue(fetchAll("SELECT op FROM capacity_statements").isEmpty())

                reservePending("probe", NORMAL)
                assertTrue(releasePending("probe"))
                val stale = assertNotNull(tryAcquireWorker("probe", 1, RESULT, lease))
                assertTrue(releaseWorker(stale))
                val current = assertNotNull(tryAcquireWorker("probe", 2, RESULT, lease))
                assertFalse(releaseWorker(stale))
                assertTrue(hasLiveWorker("probe"))
                assertTrue(releaseWorker(current))
                assertEquals(listOf("ns_serial_saga_pending_capacity:DELETE",
                    "ns_serial_saga_worker_capacity:DELETE", "ns_serial_saga_worker_capacity:DELETE",
                    "ns_serial_saga_worker_capacity:INSERT", "ns_serial_saga_worker_capacity:INSERT"),
                    fetchAll("SELECT op FROM capacity_statements ORDER BY op").map { it.string("op") })
            }
            execute("DROP TRIGGER worker_statement ON ns_serial_saga_worker_capacity")
            execute("DROP TRIGGER pending_statement ON ns_serial_saga_pending_capacity")
            execute("DROP FUNCTION witness_capacity_statement()")
        }
        val recovery = right.transaction {
            b.withGate(this) {
                assertTrue(hasLiveWorker("invoke"))
                assertNull(tryAcquireWorker("invoke", 2, RESULT, lease))
                assertNull(tryAcquireWorker("more-normal", 1, NORMAL, lease))
                assertEquals(setOf(COMPENSATION, RESULT), availableWorkerLanes())
                val undo = assertNotNull(tryAcquireWorker("undo", 1, COMPENSATION, lease))
                assertNull(tryAcquireWorker("more-undo", 1, COMPENSATION, lease))
                assertNotNull(tryAcquireWorker("query", 2, RESULT, lease))
                assertTrue(availableWorkerLanes().isEmpty())
                assertNull(tryAcquireWorker("more-query", 2, RESULT, lease))
                undo
            }
        }
        // Move the persisted lease into the past without waiting on a wall-clock timeout.
        assertEquals(1L, left.execute("""
            UPDATE ns_serial_saga_worker_capacity SET lease_until_ms=1
            WHERE scope=:scope AND invocation_id='invoke'
        """.trimIndent(), mapOf("scope" to scope)))
        val replacement = right.transaction {
            b.withGate(this) {
                assertFalse(hasLiveWorker("invoke"))
                assertNotNull(tryAcquireWorker("invoke", 2, RESULT, lease))
            }
        }
        left.transaction {
            a.withGate(this) {
                assertFalse(releaseWorker(first))
                assertTrue(hasLiveWorker("invoke"))
                assertTrue(availableWorkerLanes().isEmpty())
                assertTrue(releaseWorker(recovery))
                assertTrue(releaseWorker(replacement))
                assertFalse(releaseWorker(replacement))
                assertEquals(setOf(NORMAL, COMPENSATION, RESULT), availableWorkerLanes())
                assertNull(tryAcquireWorker("expired", 1, NORMAL, 1))
            }
        }
        assertFailsWith<IllegalStateException> {
            left.transaction {
                a.withGate(this) {
                    assertNotNull(tryAcquireWorker("abort", 1, NORMAL, lease))
                    error("abort dispatch claim")
                }
            }
        }
        right.transaction { b.withGate(this) { assertFalse(hasLiveWorker("abort")) } }
    }

    @Test
    fun concurrentWorkersCannotDoubleSpendTheNormalSlot() = postgres { left, right, scope ->
        val lease = left.fetchAll("""
            SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint+60000 AS deadline
        """.trimIndent()).single().long("deadline")
        val go = CompletableDeferred<Unit>()
        coroutineScope {
            val claims = listOf(left, right).mapIndexed { index, db ->
                async {
                    val replica = capacity(scope)
                    go.await()
                    db.transaction {
                        replica.withGate(this) { tryAcquireWorker("worker-$index", 1, NORMAL, lease) }
                    }
                }
            }
            go.complete(Unit)
            assertEquals(1, claims.mapNotNull { it.await() }.size)
        }
        right.transaction {
            capacity(scope).withGate(this) { assertEquals(setOf(COMPENSATION, RESULT), availableWorkerLanes()) }
        }
    }

    @Test
    fun gateContentionRollsBackAndPreservesShorterLockTimeout() = postgres { left, right, scope ->
        val a = capacity(scope)
        val b = capacity(scope)
        coroutineScope {
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val owner = async {
                left.transaction {
                    a.withGate(this) {
                        held.complete(Unit)
                        release.await()
                    }
                }
            }
            held.await()
            try {
                assertFailsWith<RecoveryQueueGateBusy> {
                    right.transaction {
                        execute("SET LOCAL lock_timeout='100ms'")
                        b.withGate(this) { error("contended gate was entered") }
                    }
                }
            } finally {
                release.complete(Unit)
            }
            owner.await()
        }
        right.transaction {
            execute("SET LOCAL lock_timeout='100ms'")
            b.withGate(this) { reservePending("retry", NORMAL) }
            assertEquals("100ms", fetchAll("SELECT current_setting('lock_timeout') AS setting").single().string("setting"))
        }
    }

    @Test
    fun rewrittenFirstProfileRollsBackBeforeAdmission() = postgres { left, right, scope ->
        val key = mapOf("scope" to scope)
        val marker = "$scope-marker"
        assertFailsWith<SerialSagaCapacityProfileMismatch> {
            left.transaction {
                capacity(marker).withGate(this) {}
                execute("""
                    CREATE TEMP TABLE ns_serial_saga_capacity_profile
                    (LIKE ns_serial_saga_capacity_profile INCLUDING ALL) ON COMMIT DROP
                """.trimIndent())
                execute("""
                    CREATE FUNCTION pg_temp.rewrite_capacity() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE ns_serial_saga_capacity_profile SET worker_limit = NEW.worker_limit + 1
                        WHERE scope = NEW.scope;
                        RETURN NEW;
                    END;
                    $$
                """.trimIndent())
                execute("""
                    CREATE TRIGGER rewrite_capacity AFTER INSERT ON ns_serial_saga_capacity_profile
                    FOR EACH ROW EXECUTE FUNCTION pg_temp.rewrite_capacity()
                """.trimIndent())
                assertFailsWith<SerialSagaCapacityProfileMismatch> {
                    capacity(scope).withGate(this) { error("rewritten profile reached admission") }
                }
            }
        }
        right.transaction {
            assertTrue(fetchAll("SELECT 1 FROM ns_serial_saga_capacity_profile WHERE scope=:scope",
                mapOf("scope" to marker)).isEmpty())
            capacity(scope).withGate(this) { reservePending("retry", NORMAL) }
            assertEquals(limits.physical, fetchAll("""
                SELECT worker_limit FROM ns_serial_saga_capacity_profile WHERE scope=:scope
            """.trimIndent(), key).single().int("worker_limit"))
        }
    }

    @Test
    fun handledFirstQueueDenialCannotCommitTriggerWrites() = postgres { left, right, scope ->
        val gate = PostgresRecoveryQueueGate(scope, 3, 1, 1)
        val failure = assertFailsWith<IllegalStateException> {
            left.transaction {
                execute("""
                    CREATE TEMP TABLE ns_recovery_queue_profile
                    (LIKE ns_recovery_queue_profile INCLUDING ALL) ON COMMIT DROP
                """.trimIndent())
                execute("""
                    CREATE FUNCTION pg_temp.suppress_profile() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        INSERT INTO public.ns_recovery_queue_profile VALUES (NEW.scope,4,1,1);
                        RETURN NULL;
                    END;
                    $$
                """.trimIndent())
                execute("""
                    CREATE TRIGGER suppress_profile BEFORE INSERT ON ns_recovery_queue_profile
                    FOR EACH ROW EXECUTE FUNCTION pg_temp.suppress_profile()
                """.trimIndent())
                assertFalse(gate.enter(this))
            }
        }
        assertEquals("Recovery queue profile was not persisted as requested", failure.message)
        right.transaction {
            assertTrue(fetchAll("SELECT 1 FROM ns_recovery_queue_profile WHERE scope=:scope",
                mapOf("scope" to scope)).isEmpty())
            assertTrue(gate.enter(this))
        }
    }

    private val limits = SerialSagaCapacityLimits(3, 1, 1)
    private fun capacity(scope: String) = SerialSagaCapacity(scope, limits, limits)

    private fun postgres(block: suspend (DbContext, DbContext, String) -> Unit) = runBlocking {
        val uri = getEnv("NETON_SERIAL_SAGA_TEST_DB")?.takeIf { it.isNotBlank() } ?: return@runBlocking
        require(Regex("postgresql://[^:/@]+:[^/@]+@127\\.0\\.0\\.1:[0-9]+/neton_serial_saga_test").matches(uri)) {
            "Use the disposable loopback neton_serial_saga_test database with USER:PASSWORD credentials"
        }
        val config = DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
        SqlxDatabase.withIsolatedContext(config) { left ->
            SqlxDatabase.withIsolatedContext(config) { right ->
                withTimeout(30_000) { block(left, right, "capacity-test-${Random.nextLong()}") }
            }
        }
    }
}

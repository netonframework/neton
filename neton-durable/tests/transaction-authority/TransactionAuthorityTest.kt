package neton.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class TransactionAuthorityTest {
    private val scope = OutboxScope("test", "tenant", "caller")
    private val sourceWriter = OutboxWriter("origin", 1)
    private val targetWriter = OutboxWriter("destination", 2)
    private val missing = "00000000-0000-0000-0000-000000000001"

    @Test
    fun maintenanceUsesExactBridgeAndFreezesAtomically() = runBlocking {
        postgres("maintenance") { db ->
            db.provision(targetWriter, writable = true)
            val gate = OutboxMigrationGate(db, targetWriter)
            val bridge = DurableTransactionBridge(db, targetWriter)
            val id = db.submit(targetWriter, "leased")
            db.transaction {
                assertFailsWith<IllegalStateException> { gate.beginDrain(20_000) }
            }
            postgres("maintenance") { otherPool ->
                otherPool.transaction {
                    assertFailsWith<IllegalStateException> { gate.beginDrain(20_000) }
                }
                val wrapper = object : DbContext by db {}
                assertFailsWith<IllegalStateException> {
                    OutboxMigrationGate(wrapper, targetWriter).beginDrain(20_000)
                }
                assertFailsWith<OutboxWriterUnavailable> {
                    OutboxMigrationGate(db, targetWriter.copy(generation = 1)).beginDrain(20_000)
                }
                assertTrue(otherPool.fetchAll("SELECT 1 FROM nd_outbox_writer WHERE writable AND drain_deadline IS NULL").isNotEmpty())
                bridge.maintenance(read = false) {
                    assertSame(db, this)
                    assertTrue(inTransaction())
                    assertFailsWith<IllegalStateException> { bridge.requireEnlisted() }
                }
                db.execute("""
                    UPDATE nd_outbox SET delivery_state='LEASED',attempts=1,lease_token=CAST(:token AS uuid),
                        lease_until=clock_timestamp()+interval '1 hour'
                """.trimIndent(), mapOf("token" to missing))
                val deadline = gate.beginDrain(20_000)
                assertEquals(deadline, gate.beginDrain(5_000))
                assertFalse(gate.freeze())
                assertFailsWith<OutboxWriterUnavailable> { gate.exportPage(null, 1) }
                db.execute("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 second'")
                db.execute("""
                    CREATE FUNCTION reject_freeze() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'fixture freeze rollback'; END;
                    $$
                """.trimIndent())
                db.execute("""
                    CREATE TRIGGER reject_freeze BEFORE UPDATE OF writable ON nd_outbox_writer
                    FOR EACH ROW WHEN (NOT NEW.writable) EXECUTE FUNCTION reject_freeze()
                """.trimIndent())
                val failure = assertFailsWith<Exception> { gate.freeze() }
                assertTrue(failure.message.orEmpty().contains("fixture freeze rollback"))
                assertDelivery(otherPool, id, "LEASED", 1)
                assertEquals(missing, otherPool.fetchAll("SELECT lease_token::text AS token FROM nd_outbox").single().string("token"))
                assertTrue(otherPool.fetchAll("SELECT 1 FROM nd_outbox_writer WHERE writable").isNotEmpty())
                db.execute("DROP TRIGGER reject_freeze ON nd_outbox_writer")
                assertTrue(gate.freeze())
                assertTrue(gate.freeze())
                assertDelivery(otherPool, id, "RETRY_WAIT", 1)
                assertTrue(otherPool.fetchAll("SELECT 1 FROM nd_outbox WHERE lease_token IS NULL AND lease_until IS NULL").isNotEmpty())
                assertTrue(otherPool.fetchAll("SELECT 1 FROM nd_outbox_writer WHERE NOT writable").isNotEmpty())
                assertNotNull(gate.exportPage(null, 1))
                assertFailsWith<OutboxWriterUnavailable> {
                    otherPool.submit(targetWriter, "no-new-work")
                }
            }
        }
    }

    @Test
    fun recoveryAuditFollowsProvenCutoverAndFailsClosed() = runBlocking {
        postgres("source") { source ->
            postgres("target") { target ->
                source.provision(sourceWriter, writable = true)
                target.provision(targetWriter, writable = false)
                val replayable = source.submit(sourceWriter, "replayable")
                source.execute("UPDATE nd_outbox SET delivery_state='QUARANTINED',attempts=1,last_outcome='UNCONFIRMED'")
                val applied = OutboxRecoveryCommand(replayable, "applied", 1, "REVIEWED")
                val conflict = applied.copy(operationId = missing, commandId = "conflict")
                val recovery = OutboxRecovery(source, scope, sourceWriter)
                val appliedReceipt = recovery.replay(applied, "operator") { true }
                val conflictReceipt = recovery.replay(conflict, "operator") { true }
                assertEquals(CommandDecision.APPLIED, appliedReceipt.decision)
                assertEquals(CommandDecision.CONFLICT, conflictReceipt.decision)
                val original = assertNotNull(recovery.auditAtWriter(applied, "operator"))
                val originalConflict = assertNotNull(recovery.auditAtWriter(conflict, "operator"))
                assertTrue(original.decidedAtUtc.endsWith("Z"))
                assertEquals(OutboxRecoveryAudit(appliedReceipt, replayable, 1, "REVIEWED", original.decidedAtUtc), original)
                assertEquals(appliedReceipt, recovery.lookup(applied, "operator") { true })
                assertEquals(conflictReceipt, originalConflict.receipt)
                assertEquals(AuthorityLookup.Found(original), recovery.lookupAudit(applied.commandId, "operator") { true })
                assertEquals(AuthorityLookup.Found(originalConflict), recovery.lookupAudit(conflict.commandId, "operator") { true })
                assertNull(recovery.lookup(applied.copy(reasonCode = "OTHER"), "operator") { true })

                val gate = OutboxMigrationGate(source, sourceWriter)
                gate.beginDrain(1)
                assertTrue(gate.freeze())
                assertEquals(AuthorityLookup.Unknown, recovery.lookupAudit(applied.commandId, "operator") { true })
                assertEquals(AuthorityLookup.Unknown, recovery.lookupAudit("absent", "operator") { true })
                val manifest = gate.manifestDigest()
                val plan = MigrationCutoverPlan("audit-cutover", "a".repeat(64), sourceWriter.resourceId,
                    sourceWriter.generation, targetWriter.resourceId, "00000000-0000-0000-0000-000000000002",
                    targetWriter.generation, manifest, outboxManaged = true)
                val controller = MigrationAuthority(plan.migration, plan.planDigest, "controller")
                val origin = MigrationBatches(source, sourceWriter.resourceId)
                val destination = MigrationBatches(target, targetWriter.resourceId)
                source.reserve(plan, sourceWriter.resourceId, controller)
                target.reserve(plan, targetWriter.resourceId, controller)
                val page = assertNotNull(gate.exportPage(null, 16))
                assertNull(gate.exportPage(page.last, 16))
                // The cursor counts one Outbox row plus its two independent recovery decisions.
                destination.copyOutbox(controller, plan, MigrationBatch("page", page.digest, 0, 0, 3), page)
                assertTrue(origin.recordVerified(controller, 0, manifest))
                assertTrue(destination.recordVerified(controller, 1, manifest))
                var proofReads = 0
                var sourceAvailable = true
                val routing = OutboxAuthorityRead(target, plan, 1) {
                    assertFalse(target.inTransaction())
                    proofReads++
                    if (sourceAvailable) origin.retirement(it) else null
                }
                suspend fun lookup(command: OutboxRecoveryCommand = applied, authorized: suspend () -> Boolean = { true }) =
                    routing.lookupRecoveryAudit(scope, command, "operator", authorized)
                suspend fun byKey(key: String = applied.commandId, authorized: suspend () -> Boolean = { true }) =
                    routing.lookupRecoveryAudit(scope, key, "operator", authorized)
                assertFailsWith<CommandDenied> { byKey { false } }
                assertFailsWith<CommandDenied> { lookup { false } }
                assertEquals(0, proofReads)
                assertEquals(AuthorityLookup.Unknown, lookup())
                origin.retireOutbox(controller, plan, destination::reservation)
                assertEquals(AuthorityLookup.Unknown, byKey())
                assertEquals(AuthorityLookup.Unknown, lookup())
                destination.activateOutbox(controller, plan, 1, manifest, origin::retirement)

                assertEquals(AuthorityLookup.Found(original), lookup())
                assertEquals(AuthorityLookup.Found(originalConflict), lookup(conflict))
                val absent = applied.copy(commandId = "absent")
                assertEquals(AuthorityLookup.Found(original), byKey())
                assertEquals(AuthorityLookup.Found(originalConflict), byKey(conflict.commandId))
                assertEquals(AuthorityLookup.NotFound, byKey(absent.commandId))
                assertEquals(AuthorityLookup.NotFound, routing.lookupRecoveryAudit(scope, applied.commandId, "other") { true })
                assertEquals(AuthorityLookup.NotFound, lookup(absent))
                assertEquals(AuthorityLookup.NotFound, lookup(applied.copy(reasonCode = "OTHER")))
                assertEquals(AuthorityLookup.NotFound, routing.lookupRecoveryAudit(scope, applied, "other") { true })
                for (other in listOf(scope.copy(namespace = "other"), scope.copy(tenant = "other"), scope.copy(caller = "other"))) {
                    assertEquals(AuthorityLookup.NotFound, routing.lookupRecoveryAudit(other, applied, "operator") { true })
                    assertEquals(AuthorityLookup.NotFound, routing.lookupRecoveryAudit(other, applied.commandId, "operator") { true })
                }
                for (command in listOf(applied, absent)) {
                    val before = proofReads
                    assertFailsWith<CommandDenied> {
                        byKey(command.commandId) {
                            assertFalse(target.inTransaction())
                            proofReads == before
                        }
                    }
                    var authorized = true
                    assertFailsWith<CommandDenied> {
                        lookup(command) {
                            assertFalse(target.inTransaction())
                            authorized.also { authorized = false }
                        }
                    }
                }
                target.transaction {
                    assertFailsWith<IllegalStateException> { lookup() }
                    assertFailsWith<IllegalStateException> { byKey() }
                }
                locked(target, "SELECT 1 FROM nd_outbox_writer FOR UPDATE") {
                    assertEquals(AuthorityLookup.Unknown, withTimeout(3_500) { lookup() })
                }
                locked(target, "LOCK TABLE nd_outbox_recovery_audit IN ACCESS EXCLUSIVE MODE") {
                    assertEquals(AuthorityLookup.Unknown, withTimeout(3_500) { lookup() })
                }
                sourceAvailable = false
                assertEquals(AuthorityLookup.Unknown, byKey())
                assertEquals(AuthorityLookup.Unknown, lookup())
                sourceAvailable = true
                assertFailsWith<TimeoutCancellationException> {
                    val cancelled = OutboxAuthorityRead(target, plan, 1) { awaitCancellation() }
                    withTimeout(50) { cancelled.lookupRecoveryAudit(scope, applied, "operator") { true } }
                }
                assertEquals(AuthorityLookup.Found(original), lookup())
                target.execute("UPDATE nd_outbox_writer SET writable=false")
                assertEquals(AuthorityLookup.Unknown, byKey())
                assertEquals(AuthorityLookup.Unknown, byKey(absent.commandId))
                assertEquals(AuthorityLookup.Unknown, lookup())
                assertEquals(AuthorityLookup.Unknown, lookup(absent))
                target.execute("UPDATE nd_outbox_writer SET writable=true,generation=generation+1")
                assertEquals(AuthorityLookup.Unknown, lookup())
                assertDelivery(target, replayable, "READY", 1)
                assertEquals(2L, target.fetchAll("SELECT count(*) AS n FROM nd_outbox_recovery_history").single().long("n"))
            }
        }
    }

    private suspend fun locked(db: DbContext, query: String, test: suspend () -> Unit) = coroutineScope {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocker = async {
            db.transaction {
                execute(query)
                held.complete(Unit)
                release.await()
            }
        }
        try {
            held.await()
            test()
            assertFalse(blocker.isCompleted)
        } finally {
            release.complete(Unit)
        }
    }

    private suspend fun postgres(database: String, test: suspend (DbContext) -> Unit) {
        val port = checkNotNull(getEnv("NETON_DURABLE_AUTHORITY_TEST_PORT")?.toIntOrNull()) {
            "Run the dedicated PostgreSQL test runner"
        }
        require(port in 1..65_535)
        val uri = "postgresql://durable_test:local@127.0.0.1:$port/durable_test_$database"
        SqlxDatabase.withIsolatedContext(DatabaseConfig(DatabaseDriver.POSTGRESQL, uri, maxConnections = 4)) { db ->
            withTimeout(25_000) { test(db) }
        }
    }

    private suspend fun DbContext.provision(writer: OutboxWriter, writable: Boolean) {
        execute("INSERT INTO nd_outbox_writer(resource_id,generation,writable,dispatch_limit) VALUES (:id,:epoch,:writable,1)",
            mapOf("id" to writer.resourceId, "epoch" to writer.generation, "writable" to writable))
    }

    private suspend fun DbContext.submit(writer: OutboxWriter, key: String): String {
        val now = fetchAll("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint AS now").single().long("now")
        return DurableClient(this, scope, writer).submit(
            Submission(key, "event", "receiver", 1, "test", 1, "inline", now + 60, now + 120, now + 180)).operationId
    }

    private suspend fun DbContext.delivery(id: String): Pair<String, Int> = fetchAll(
        "SELECT delivery_state,attempts FROM nd_outbox WHERE operation_id=CAST(:id AS uuid)", mapOf("id" to id),
    ).single().let { it.string("delivery_state") to it.int("attempts") }

    private suspend fun assertDelivery(db: DbContext, id: String, state: String, attempts: Int) {
        assertEquals(state to attempts, db.delivery(id))
    }

    private suspend fun DbContext.reserve(plan: MigrationCutoverPlan, local: String, authority: MigrationAuthority) {
        transaction {
            val args = mapOf("local" to local, "migration" to plan.migration)
            execute("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:local,:migration,:digest,:token,clock_timestamp()+interval '1 hour','FROZEN')
            """.trimIndent(), args + mapOf("digest" to plan.planDigest, "token" to authority.controllerToken))
            execute("""
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                VALUES (:local,:migration,:source,:origin,:target,CAST(:incarnation AS uuid),:epoch,:snapshot,true)
            """.trimIndent(), args + mapOf("source" to plan.sourceResource, "origin" to plan.sourceEpoch,
                "target" to plan.targetResource, "incarnation" to plan.targetIncarnation, "epoch" to plan.targetEpoch,
                "snapshot" to plan.sourceSnapshotDigest))
        }
    }

}

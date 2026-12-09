package neton.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class OutboxFanOutStatusTest {
    private val scope = OutboxScope("fanout", "tenant", "caller")
    private val writer = OutboxWriter("fanout-test", 2)
    private val allow = OutboxReadAccess { _, _ -> true }
    private val missing = "00000000-0000-0000-0000-000000000001"

    @Test
    fun scopedReadAndAuthorization() = postgres { db ->
        val fanOut = OutboxFanOut(db, scope, writer)
        val receipt = submit(db, "scoped", listOf("zeta", "alpha"))
        val id = receipt.invocationId
        var checks = 0
        val found = assertIs<OutboxFanOutStatus.Found>(fanOut.status(id) { actualScope, actualId ->
            assertFalse(db.inTransaction())
            assertEquals(scope, actualScope)
            assertEquals(id, actualId)
            checks++
            true
        })
        assertEquals(2, checks)
        assertEquals(id, found.invocationId)
        assertEquals(writer, found.writer)
        assertEquals(receipt.members.map {
            OutboxOperationView(it.operationId, it.messageId, it.targetId, OutboxDeliveryState.READY, null, 0, writer)
        }, found.members)
        assertEquals(found, Json.decodeFromString<OutboxFanOutStatus>(Json.encodeToString<OutboxFanOutStatus>(found)))
        assertEquals(OutboxFanOutStatus.NotFound(writer), fanOut.status(receipt.members.last().operationId, allow))
        val now = db.now()
        val single = DurableClient(db, scope, writer).submit(
            Submission("single", "dest", "alpha", 1, "event", 1, "private", now + 60, now + 120, now + 180))
        assertEquals(OutboxFanOutStatus.NotFound(writer), fanOut.status(single.operationId, allow))
        for (otherScope in listOf(scope.copy(namespace = "other"), scope.copy(tenant = "other"),
            scope.copy(caller = "other"))) {
            assertEquals(OutboxFanOutStatus.NotFound(writer), OutboxFanOut(db, otherScope, writer).status(id, allow))
        }
        assertEquals(OutboxFanOutStatus.Forbidden, fanOut.status(id) { _, _ -> false })
        var authorize = true
        assertEquals(OutboxFanOutStatus.Forbidden, fanOut.status(id) { _, _ ->
            assertFalse(db.inTransaction())
            authorize.also { authorize = false }
        })
        assertFailsWith<IllegalArgumentException> { fanOut.status("not-a-uuid", allow) }
        db.transaction {
            assertFailsWith<IllegalStateException> { fanOut.status(id, allow) }
        }
    }

    @Test
    fun freshSnapshotAfterFenceAndIndependentDeliveryStates() = postgres { db ->
        val receipt = submit(db, "snapshot")
        val id = receipt.invocationId
        val locked = CompletableDeferred<Unit>()
        coroutineScope {
            val mutation = async {
                db.transaction {
                    fetchAll("SELECT 1 FROM nd_outbox_writer FOR UPDATE")
                    execute("""
                        UPDATE nd_outbox SET delivery_state='HANDED_OFF',receipt_id='ack',attempts=2
                        WHERE operation_id=CAST(:id AS uuid)
                    """.trimIndent(), mapOf("id" to id))
                    locked.complete(Unit)
                    withTimeout(2_500) {
                        while (true) {
                            fetchAll("SELECT pg_stat_clear_snapshot()")
                            if (fetchAll("""
                                SELECT 1 FROM pg_stat_activity WHERE pid<>pg_backend_pid()
                                  AND wait_event_type='Lock' AND query LIKE '%FOR SHARE%'
                            """.trimIndent()).isNotEmpty()) break
                            delay(10)
                        }
                    }
                }
            }
            locked.await()
            val found = assertIs<OutboxFanOutStatus.Found>(OutboxFanOut(db, scope, writer).status(id, allow))
            mutation.await()
            assertEquals(listOf(OutboxDeliveryState.HANDED_OFF, OutboxDeliveryState.READY),
                found.members.map { it.deliveryState })
            assertEquals(listOf("ack", null), found.members.map { it.receiptId })
            assertEquals(listOf(2, 0), found.members.map { it.attempts })
        }
    }

    @Test
    fun boundsExpiryAndInvalidMembership() = postgres { db ->
        val fanOut = OutboxFanOut(db, scope, writer)
        val full = submit(db, "full", (1..16).map { "target-$it" })
        assertEquals(16, assertIs<OutboxFanOutStatus.Found>(fanOut.status(full.invocationId, allow)).members.size)
        val extra = submit(db, "extra", listOf("spare1", "spare2"))
        db.execute("UPDATE nd_outbox SET fanout_invocation_id=CAST(:root AS uuid) WHERE operation_id=CAST(:child AS uuid)",
            mapOf("root" to full.invocationId, "child" to extra.members.last().operationId))
        assertEquals(OutboxFanOutStatus.Unknown, fanOut.status(full.invocationId, allow))
        assertEquals(OutboxFanOutStatus.Unknown, fanOut.status(extra.invocationId, allow))

        val left = submit(db, "left")
        val right = submit(db, "right")
        db.transaction {
            val ids = mapOf("left" to left.members.last().operationId, "right" to right.members.last().operationId)
            execute("""
                UPDATE nd_submission child SET request_digest=anchor.request_digest,retention_until=anchor.retention_until
                FROM nd_submission anchor WHERE child.operation_id=CAST(:right AS uuid)
                  AND anchor.operation_id=CAST(:left AS uuid)
            """.trimIndent(), ids)
            execute("UPDATE nd_outbox SET fanout_invocation_id=NULL WHERE operation_id=CAST(:id AS uuid)",
                mapOf("id" to ids.getValue("left")))
            execute("UPDATE nd_outbox SET fanout_invocation_id=CAST(:root AS uuid) WHERE operation_id=CAST(:child AS uuid)",
                mapOf("root" to left.invocationId, "child" to ids.getValue("right")))
        }
        assertEquals(OutboxFanOutStatus.Unknown, fanOut.status(left.invocationId, allow))

        val expired = submit(db, "expired")
        db.execute("UPDATE nd_submission SET details_compacted=true WHERE operation_id=CAST(:id AS uuid)",
            mapOf("id" to expired.members.last().operationId))
        assertEquals(OutboxFanOutStatus.Expired, fanOut.status(expired.invocationId, allow))
        val elapsed = submit(db, "elapsed")
        db.execute("""
            UPDATE nd_submission SET retention_until=1 WHERE operation_id IN
              (SELECT operation_id FROM nd_outbox WHERE fanout_invocation_id=CAST(:id AS uuid))
        """.trimIndent(), mapOf("id" to elapsed.invocationId))
        assertEquals(OutboxFanOutStatus.Expired, fanOut.status(elapsed.invocationId, allow))
    }

    @Test
    fun authorityProofLiveFenceAndDeadline() = postgres { db ->
        val receipt = submit(db, "authority")
        val id = receipt.invocationId
        val digest = "a".repeat(64)
        val plan = MigrationCutoverPlan("fanout-cutover", digest, "source", 1, writer.resourceId,
            "00000000-0000-0000-0000-000000000002", writer.generation, digest, outboxManaged = true)
        val retirement = MigrationRetirementReceipt(plan, "00000000-0000-0000-0000-000000000003", digest)
        var proof: MigrationRetirementReceipt? = null
        var proofReads = 0
        val authority = OutboxAuthorityRead(db, plan, 1) {
            assertFalse(db.inTransaction())
            proofReads++
            proof
        }
        assertEquals(OutboxFanOutStatus.Forbidden, authority.fanOutStatus(scope, id) { _, _ -> false })
        assertEquals(0, proofReads)
        assertEquals(OutboxFanOutStatus.Unknown, authority.fanOutStatus(scope, id, allow))
        proof = retirement
        assertEquals(OutboxFanOutStatus.Unknown, authority.fanOutStatus(scope, id, allow))
        db.activateFixture(plan, retirement)
        proof = retirement.copy(outboxManifest = "b".repeat(64))
        assertEquals(OutboxFanOutStatus.Unknown, authority.fanOutStatus(scope, id, allow))
        proof = retirement
        assertIs<OutboxFanOutStatus.Found>(authority.fanOutStatus(scope, id, allow))
        assertEquals(OutboxFanOutStatus.NotFound(writer), authority.fanOutStatus(scope, missing, allow))
        assertReadFailsWhileBlocked(db, "LOCK TABLE nd_migration_activation IN ACCESS EXCLUSIVE MODE") {
            authority.fanOutStatus(scope, id, allow)
        }
        assertReadFailsWhileBlocked(db, "LOCK TABLE nd_outbox IN ACCESS EXCLUSIVE MODE") {
            authority.fanOutStatus(scope, id, allow)
        }
        assertReadFailsWhileBlocked(db, "SELECT 1 FROM nd_outbox_writer FOR UPDATE") {
            authority.fanOutStatus(scope, id, allow)
        }
        assertIs<OutboxFanOutStatus.Found>(authority.fanOutStatus(scope, id, allow))
        assertEquals(OutboxFanOutStatus.Unknown, OutboxFanOut(db, scope, writer.copy(generation = 1)).status(id, allow))
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(50) { authority.fanOutStatus(scope, id) { _, _ -> awaitCancellation() } }
        }
        db.execute("UPDATE nd_outbox_writer SET writable=false")
        try {
            assertEquals(OutboxFanOutStatus.Unknown, authority.fanOutStatus(scope, id, allow))
            assertEquals(OutboxFanOutStatus.Unknown, authority.fanOutStatus(scope, missing, allow))
        } finally {
            db.execute("UPDATE nd_outbox_writer SET writable=true")
        }
    }

    private suspend fun assertReadFailsWhileBlocked(db: DbContext, lock: String,
        read: suspend () -> OutboxFanOutStatus) = coroutineScope {
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val blocker = async {
            db.transaction {
                execute(lock)
                locked.complete(Unit)
                release.await()
            }
        }
        try {
            locked.await()
            assertEquals(OutboxFanOutStatus.Unknown, withTimeout(3_500) { read() }, lock)
            assertFalse(blocker.isCompleted)
        } finally {
            release.complete(Unit)
        }
    }

    private fun postgres(block: suspend (DbContext) -> Unit) = runBlocking {
        val uri = checkNotNull(getEnv("NETON_FANOUT_TEST_URI")) { "Run the dedicated PostgreSQL test runner" }
        check(Regex("postgresql://fanout_test:local@127\\.0\\.0\\.1:[0-9]+/neton_fanout_status_test").matches(uri))
        SqlxDatabase.withIsolatedContext(DatabaseConfig(DatabaseDriver.POSTGRESQL, uri, maxConnections = 4)) { db ->
            db.execute("INSERT INTO nd_outbox_writer(resource_id,generation,writable) VALUES (:resource,:generation,true) " +
                "ON CONFLICT (singleton) DO NOTHING", mapOf("resource" to writer.resourceId, "generation" to writer.generation))
            withTimeout(20_000) { block(db) }
        }
    }

    private suspend fun DbContext.now() =
        fetchAll("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint AS now").single().long("now")

    private suspend fun submit(db: DbContext, key: String, targets: List<String> = listOf("beta", "alpha")): OutboxFanOutReceipt {
        val now = db.now()
        return OutboxFanOut(db, scope, writer).submit(key, targets.map { OutboxFanOutTarget(it, "dest") },
            "event", 1, "private", now + 60, now + 120, now + 180)
    }

    private suspend fun DbContext.activateFixture(plan: MigrationCutoverPlan, retirement: MigrationRetirementReceipt) {
        val args = mapOf("resource" to plan.targetResource, "migration" to plan.migration, "digest" to plan.planDigest,
            "source" to plan.sourceResource, "incarnation" to plan.targetIncarnation, "snapshot" to plan.sourceSnapshotDigest,
            "retirement" to retirement.receiptId)
        transaction {
            execute("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:resource,:migration,:digest,'test',clock_timestamp(),'FROZEN')
            """.trimIndent(), args.filterKeys { it in setOf("resource", "migration", "digest") })
            execute("""
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                VALUES (:resource,:migration,:source,1,:resource,CAST(:incarnation AS uuid),2,:snapshot,true)
            """.trimIndent(), args - setOf("retirement", "digest"))
            execute("""
                INSERT INTO nd_migration_activation(resource_id,migration_id,retirement_id,manifest_version,manifest_digest)
                VALUES (:resource,:migration,CAST(:retirement AS uuid),1,:snapshot)
            """.trimIndent(), args - setOf("source", "incarnation", "digest"))
            assertTrue(execute("UPDATE nd_migration_control SET phase='ACTIVATED' WHERE resource_id=:resource",
                mapOf("resource" to plan.targetResource)) == 1L)
        }
    }
}

package neton.saga

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.durable.DurableClient
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.OutboxAdmissionRejected
import neton.durable.OutboxDispatcher
import neton.durable.OutboxEventReceiver
import neton.durable.OutboxFanOut
import neton.durable.OutboxFanOutTarget
import neton.durable.OutboxMigrationGate
import neton.durable.OutboxResultStatus
import neton.durable.OutboxScope
import neton.durable.OutboxWriter
import neton.durable.SubmissionConflict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class Dc30OutboxDeliveryContractTest {
    private val scope = OutboxScope("dc30", "tenant", "sender")
    private val writer = OutboxWriter("outbox-fixture", 1)
    private val targets = listOf(OutboxFanOutTarget("alpha", "notifications"), OutboxFanOutTarget("beta", "notifications"))

    private fun config(key: String, role: String): DatabaseConfig? {
        val uri = getEnv("NETON_DC30_${key}_URI")
        if (uri == null && getEnv("NETON_DC30_REQUIRED") != "true") return null
        require(uri != null && Regex("postgresql://[^/]+@127[.]0[.]0[.]1:[0-9]+/dc03_${role}_[a-f0-9]{32}").matches(uri))
        return DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
    }

    private suspend fun DbContext.deadline() =
        fetchAll("SELECT extract(epoch FROM clock_timestamp())::bigint+600 AS n").single().long("n")

    @Test
    fun atomicEnqueueAndRestartFromCommittedReceiverReceipt() = runBlocking {
        val source = config("DELIVERY", "outbox") ?: return@runBlocking
        val receiver = checkNotNull(config("DELIVERY_RECEIVER", "receiver"))
        withTimeout(30_000) {
            SqlxDatabase.withIsolatedContext(source) { db ->
                SqlxDatabase.withIsolatedContext(receiver) { remote -> verifyDelivery(db, remote) }
            }
        }
    }

    private suspend fun verifyDelivery(db: DbContext, remote: DbContext) = coroutineScope {
        val accept = db.deadline()
        val fanout = OutboxFanOut(db, scope, writer)
        suspend fun enqueue(key: String, order: List<OutboxFanOutTarget> = targets, payload: String = "7") =
            fanout.submit(key, order, "credit", 1, payload, accept, accept, accept + 600)
        db.execute("""
            INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
            SELECT 'filler','tenant','caller',n::text,'v1:sha256:' || repeat('a',64),:deadline
            FROM generate_series(1,4095) n
        """.trimIndent(), mapOf("deadline" to accept))
        assertFailsWith<OutboxAdmissionRejected> { enqueue("once") }
        assertEquals(0L, db.fetchAll("SELECT count(*) AS n FROM nd_outbox").single().long("n"))
        assertEquals(0L, db.fetchAll("SELECT count(*) AS n FROM nd_submission WHERE namespace='dc30'").single().long("n"))
        db.execute("DELETE FROM nd_submission WHERE namespace='filler'")

        val first = async { enqueue("once") }
        val second = async { enqueue("once", targets.reversed()) }
        val enrolled = first.await()
        assertEquals(enrolled, second.await())
        assertEquals(2, enrolled.members.map { it.messageId }.toSet().size)
        assertFailsWith<SubmissionConflict> { enqueue("once", payload = "8") }
        assertFails {
            db.execute("""
                UPDATE nd_outbox SET delivery_state='LEASED',lease_token=gen_random_uuid(),lease_until=now()+interval '1 hour'
                WHERE target_id='alpha'
            """.trimIndent())
        }.also { assertTrue(it.message.orEmpty().contains("requires the V029 dispatcher")) }

        val inbox = OutboxEventReceiver(remote)
        suspend fun states() = db.fetchAll("SELECT delivery_state FROM nd_outbox ORDER BY target_id")
            .map { it.string("delivery_state") }
        suspend fun await(expected: List<String>) = withTimeout(10_000) {
            while (states() != expected) delay(20)
        }
        suspend fun receive(event: neton.durable.OutboxEvent): neton.durable.DeliveryReceipt {
            val member = enrolled.members.single { it.targetId == event.identity.target }
            assertEquals(member.messageId, event.identity.messageId)
            assertEquals(enrolled.invocationId, event.identity.invocationId)
            return inbox.receive(event) { execute("UPDATE ledger SET balance=balance+7, applies=applies+1 WHERE id=1") }
        }
        val dispatcher = launch {
            OutboxDispatcher(db, writer, { event ->
                receive(event).takeUnless { event.identity.target == "beta" }
            }, concurrency = 1, pollMillis = 20, initialBackoffMillis = 60_000, maxBackoffMillis = 60_000).run()
        }
        try {
            await(listOf("HANDED_OFF", "RETRY_WAIT"))
        } finally {
            dispatcher.cancelAndJoin()
        }
        assertEquals(2, remote.fetchAll("SELECT applies FROM ledger").single().int("applies"))
        db.execute("UPDATE nd_outbox SET next_attempt_at=clock_timestamp() WHERE target_id='beta'")
        val restarted = launch {
            OutboxDispatcher(db, writer, { receive(it) }, concurrency = 1, pollMillis = 20).run()
        }
        try {
            await(listOf("HANDED_OFF", "HANDED_OFF"))
        } finally {
            restarted.cancelAndJoin()
        }
        val client = DurableClient(db, scope, writer)
        for (member in enrolled.members) {
            assertEquals(OutboxResultStatus.ResultNotRequested, client.awaitResult(member.operationId) { _, _ -> true })
            val receipt = remote.fetchAll("SELECT receipt_id::text AS id FROM nd_dc03_inbox WHERE message_id=:id",
                mapOf("id" to member.messageId)).single().string("id")
            val row = db.fetchAll("SELECT attempts,receipt_id FROM nd_outbox WHERE message_id::text=:id",
                mapOf("id" to member.messageId)).single()
            assertEquals(receipt, row.string("receipt_id"))
            assertEquals(if (member.targetId == "alpha") 1 else 2, row.int("attempts"))
        }
        assertEquals(2, remote.fetchAll("SELECT applies FROM ledger").single().int("applies"))
        val retention = neton.durable.OutboxRetention(db, writer)
        db.execute("UPDATE nd_submission SET retention_until=1600000002")
        assertEquals(0, retention.compactAcknowledged(2))
        // Recreate an expired envelope with the matching original digest, without sleeping.
        val input = """["neton-outbox-fanout-v1",[[0,"alpha","notifications",1],[1,"beta","notifications",1]],"credit",1,"7",1600000000,1600000001,1600000002]"""
        db.execute("UPDATE nd_outbox SET accept_until=1600000000,execute_until=1600000001")
        db.execute("UPDATE nd_submission SET request_digest='v1:sha256:' || encode(sha256(convert_to(:input,'UTF8')),'hex')",
            mapOf("input" to input))
        assertEquals(1, retention.compactAcknowledged(1))
        db.execute("UPDATE nd_outbox SET payload='8' WHERE payload='7'")
        assertEquals(0, retention.compactAcknowledged(1))
        assertEquals("8", db.fetchAll("SELECT payload FROM nd_outbox WHERE payload<>''").single().string("payload"))
        db.execute("UPDATE nd_outbox SET payload='7' WHERE payload='8'")
        assertEquals(1, retention.compactAcknowledged(1))
        assertEquals(2L, db.fetchAll("SELECT count(*) AS n FROM nd_outbox WHERE payload='' AND fanout_invocation_id IS NOT NULL")
            .single().long("n"))
    }

    @Test
    fun partialCopyCannotActivateAndOriginalKeySurvivesTransfer() = runBlocking {
        val source = config("COPY_SOURCE", "outbox_migration") ?: return@runBlocking
        val target = checkNotNull(config("COPY_TARGET", "outbox_migration"))
        withTimeout(30_000) {
            SqlxDatabase.withIsolatedContext(source) { origin ->
                SqlxDatabase.withIsolatedContext(target) { standby -> verifyCopy(origin, standby) }
            }
        }
    }

    private suspend fun verifyCopy(origin: DbContext, standby: DbContext) {
        val accept = origin.deadline()
        val destination = OutboxWriter("dc30-copy-target", 2)
        standby.execute("UPDATE nd_outbox_writer SET resource_id=:resource,generation=2,writable=false",
            mapOf("resource" to destination.resourceId))
        suspend fun submit(db: DbContext, binding: OutboxWriter) = OutboxFanOut(db, scope, binding)
            .submit("copy", targets, "credit", 1, "9", accept, accept, accept + 600)
        val original = submit(origin, writer)
        val gate = OutboxMigrationGate(origin, writer)
        gate.beginDrain(1)
        assertTrue(gate.freeze())
        val digest = gate.manifestDigest()
        val plan = MigrationCutoverPlan("dc30-copy", "b".repeat(64), writer.resourceId, writer.generation,
            destination.resourceId, "8a100000-0000-4000-8000-000000000001", destination.generation, digest, true)
        val authority = MigrationAuthority(plan.migration, plan.planDigest, "operator")
        for ((db, resource) in listOf(origin to writer.resourceId, standby to destination.resourceId)) {
            val args = mapOf("resource" to resource, "migration" to plan.migration)
            db.execute("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:resource,:migration,:plan,:token,now()+interval '1 hour','FROZEN')
            """.trimIndent(), args + mapOf("plan" to plan.planDigest, "token" to authority.controllerToken))
            db.execute("""
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                VALUES (:resource,:migration,:source,1,:destination,CAST(CAST(:incarnation AS text) AS uuid),2,:digest,true)
            """.trimIndent(), args + mapOf("source" to plan.sourceResource, "destination" to plan.targetResource,
                "incarnation" to plan.targetIncarnation, "digest" to digest))
        }
        val sourceControl = MigrationBatches(origin, writer.resourceId)
        val targetControl = MigrationBatches(standby, destination.resourceId)
        val first = assertNotNull(gate.exportPage(null, 1))
        val second = assertNotNull(gate.exportPage(first.last, 1))
        val firstBatch = MigrationBatch("first", first.digest, 0, 0, 1)
        val firstReceipt = targetControl.copyOutbox(authority, plan, firstBatch, first)
        assertEquals(firstReceipt, targetControl.copyOutbox(authority, plan, firstBatch, first))
        assertTrue(sourceControl.recordVerified(authority, 0, digest))
        val retirement = sourceControl.retireOutbox(authority, plan) { targetControl.reservation(it) }
        assertTrue(targetControl.recordVerified(authority, 1, digest))
        assertFailsWith<neton.durable.MigrationBatchConflict> {
            targetControl.activateOutbox(authority, plan, 1, digest) { retirement }
        }
        val secondBatch = MigrationBatch("second", second.digest, 1, 1, 2)
        targetControl.copyOutbox(authority, plan, secondBatch, second)
        assertTrue(targetControl.recordVerified(authority, 2, digest))
        standby.execute("""
            UPDATE nd_outbox SET delivery_trace_id=repeat('c',32),delivery_parent_span_id=repeat('d',16)
            WHERE target_id='beta'
        """.trimIndent())
        assertFailsWith<neton.durable.MigrationBatchConflict> {
            targetControl.activateOutbox(authority, plan, 2, digest) { retirement }
        }
        assertEquals(0L, standby.fetchAll("SELECT count(*) AS n FROM nd_outbox_writer WHERE writable").single().long("n"))
        standby.execute("UPDATE nd_outbox SET delivery_trace_id=NULL,delivery_parent_span_id=NULL WHERE target_id='beta'")
        targetControl.activateOutbox(authority, plan, 2, digest) { retirement }
        assertEquals(original, submit(standby, destination))
        // Supplementary characters precede U+E000 in Kotlin's UTF-16 comparison.
        val unicodeTargets = listOf("\ue000", "\ud800\udc00", "a, \"b\"").mapIndexed { i, name ->
            OutboxFanOutTarget(name, "dest\t$i", i + 1)
        }
        suspend fun unicodeGroup() = OutboxFanOut(standby, scope, destination).submit(
            "unicode", unicodeTargets, "credit", 1, "quote\"\n, \\ \u0001", accept, accept, accept + 600)
        val receipt = unicodeGroup()
        assertEquals(receipt, unicodeGroup())
        standby.execute("""
            UPDATE nd_submission k SET submission_key='fanout:v1:' ||
                encode(sha256(convert_to(o.fanout_invocation_id::text || ':' || o.target_id,'UTF8')),'hex')
            FROM nd_outbox o WHERE k.operation_id=o.operation_id AND o.operation_id<>o.fanout_invocation_id
              AND o.fanout_invocation_id=CAST(CAST(:id AS text) AS uuid)
        """.trimIndent(), mapOf("id" to receipt.invocationId))
        assertEquals(receipt, unicodeGroup())
    }
}

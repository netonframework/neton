package neton.saga

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.durable.CommandDecision
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class SerialSagaPostgresTest {
    @Test
    fun keyedRollbackPinnedVersionAndReverseCompensation() = postgres { db, scope ->
        val v1 = runtime(db, scope)
        assertFailsWith<IllegalArgumentException> { v1.start("flow", "key", 1, JsonPrimitive(17)) }
        assertNull(v1.findStart("flow", "key"))
        val started = v1.start("flow", "key", 1, payload)
        val both = runtime(db, scope, definition(1), definition(2, "new"))
        assertEquals(started, both.findStart("flow", "key"))
        assertEquals(started, both.start("flow", "key", 1, payload))
        assertFailsWith<SagaStartConflict> { both.start("flow", "key", 2, payload) }
        assertFailsWith<SagaStartConflict> { both.start("flow", "key", 1, JsonPrimitive("different")) }
        assertNull(runtime(db, scope.copy(tenant = "other")).status(started.sagaId))
        assertEquals("new.first", runtime(db, scope.copy(caller = "new"), definition(2, "new")).let { newer ->
            current(newer, newer.start("flow", "key", 2, payload).sagaId).operation
        })

        val sent = mutableListOf<SagaStepIntent>()
        val transport = Transport(dispatch = { wire ->
            assertTrue(!db.inTransaction())
            sent += wire
            if (wire.operation == "fail") failed else success
        })
        repeat(5) { assertEquals(SagaWorkerOutcome.PROGRESSED, both.runOne(transport)) }
        assertEquals(SagaWorkerOutcome.IDLE, both.runOne(transport))
        assertEquals(listOf("first", "second", "fail", "undo.second", "undo.first"), sent.map { it.operation })
        assertEquals(listOf("undo.first", "undo.second", "undo.fail"), sent.take(3).map { it.compensation?.operation })
        assertEquals(listOf(payload, success.payload, success.payload), sent.take(3).map { it.payload })
        assertTrue(sent.all { it.ref.flowVersion == 1 })
        assertEquals(5, sent.map { it.ref.invocationId }.toSet().size)
        assertEquals(SerialSagaState.COMPENSATED, both.status(started.sagaId)?.state)
        assertEquals(SagaResultDisposition.DUPLICATE, both.recordResult(sent.first().ref, success))
        assertEquals(SagaResultDisposition.CONFLICT, both.recordResult(sent.first().ref, failed))
        val history = assertNotNull(both.history(started.sagaId))
        assertEquals(sent, history.map { it.intent })
        assertEquals(listOf(sent.first().ref), history.filter { it.conflictingResultSeen }.map { it.intent.ref })
    }

    @Test
    fun cancellationAndLateResultFenceWorkerAndReverseOnlyAfterProof() = postgres { db, scope ->
        val runtime = runtime(db, scope)
        val id = runtime.start("flow", "late", 1, payload).sagaId
        runtime.runOne(Transport(dispatch = { success }))
        val second = current(runtime, id)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = SagaCancelCommand(id, "cancel", 1, "customer cancelled")
        coroutineScope {
            val worker = async {
                runtime.runOne(Transport(dispatch = {
                    assertEquals(second, it)
                    entered.complete(Unit)
                    release.await()
                    failed
                }))
            }
            entered.await()
            assertEquals(SagaWorkerOutcome.IDLE, runtime.runOne(Transport()))
            val receipt = runtime.cancel("ops", stopped, "operator") { true }
            assertEquals(CommandDecision.APPLIED, receipt.decision)
            assertEquals(receipt, runtime.cancel("ops", stopped, "operator") { true })
            assertEquals(receipt, runtime.findCancel("ops", stopped, "operator") { true })
            assertEquals(second, current(runtime, id))
            assertEquals(SagaResultDisposition.NOT_MATCHED,
                runtime.recordResult(second.ref.copy(flowVersion = 2), success))
            assertEquals(SagaResultDisposition.NOT_MATCHED,
                runtime.recordResult(second.ref.copy(direction = SagaStepDirection.COMPENSATION), success))
            assertEquals(SagaResultDisposition.INVALID, runtime.recordResult(second.ref, success.copy(schemaVersion = 99)))
            assertEquals(SagaResultDisposition.APPLIED, runtime.recordResult(second.ref, success))
            release.complete(Unit)
            worker.await()
        }
        assertEquals("undo.second", current(runtime, id).operation)
        assertEquals(SagaResultDisposition.CONFLICT, runtime.recordResult(second.ref, failed))
        repeat(2) { runtime.runOne(Transport(dispatch = { success })) }
        assertEquals(SerialSagaState.COMPENSATED, runtime.status(id)?.state)
        assertEquals("CANCELLED", runtime.status(id)?.stopReason)
    }

    @Test
    fun restartQueriesOriginalInvocationAndNeverCompensatesUnknown() = postgres { db, scope ->
        val first = runtime(db, scope)
        val id = first.start("flow", "unknown", 1, payload).sagaId
        first.runOne(Transport(dispatch = { success }))
        val pending = current(first, id)
        first.runOne(Transport(dispatch = { assertEquals(pending, it); null }))

        val restarted = runtime(db, scope)
        due(db, pending)
        restarted.runOne(Transport(query = { assertEquals(pending, it); null }))
        due(db, pending)
        restarted.runOne(Transport())
        assertEquals(SerialSagaState.NEEDS_ATTENTION, restarted.status(id)?.state)
        assertEquals("ATTEMPTS_EXHAUSTED", restarted.status(id)?.attentionReason)
        assertEquals(pending, current(restarted, id))
        assertEquals(2, restarted.history(id)?.last()?.attempts)
        assertEquals(SagaWorkerOutcome.IDLE, restarted.runOne(Transport()))

        assertEquals(SagaResultDisposition.APPLIED, restarted.recordResult(pending.ref, success))
        val undo = current(restarted, id)
        assertEquals("undo.second", undo.operation)
        assertNotEquals(pending.ref.invocationId, undo.ref.invocationId)
        restarted.runOne(Transport(dispatch = { assertEquals(undo, it); failed }))
        assertEquals("COMPENSATION_FAILED", restarted.status(id)?.attentionReason)
        assertEquals(SagaWorkerOutcome.IDLE, restarted.runOne(Transport()))
        assertEquals(3, restarted.history(id)?.size)
    }

    @Test
    fun expiredDispatchCannotOverwriteAuthorityAfterTakeover() = postgres { db, scope ->
        val original = runtime(db, scope)
        val id = original.start("flow", "takeover", 1, payload).sagaId
        val pending = current(original, id)
        val dispatched = CompletableDeferred<Unit>()
        val deliverOldResult = CompletableDeferred<Unit>()
        coroutineScope {
            val oldWorker = async {
                original.runOne(Transport(dispatch = {
                    assertEquals(pending, it)
                    dispatched.complete(Unit)
                    deliverOldResult.await()
                    failed
                }))
            }
            dispatched.await()
            val restarted = runtime(db, scope)
            assertEquals(SagaWorkerOutcome.IDLE, restarted.runOne(Transport()))
            // Expire the durable lease without letting the original coroutine time out.
            assertEquals(1L, db.execute("""
                UPDATE ns_serial_saga_intent SET lease_until_ms=0,due_ms=0
                WHERE invocation_id=:inv AND attempt=1 AND result_json IS NULL
            """.trimIndent(), mapOf("inv" to pending.ref.invocationId)))
            assertEquals(SagaWorkerOutcome.PROGRESSED, restarted.runOne(Transport(query = {
                assertEquals(pending, it)
                success
            })))
            val advanced = assertNotNull(restarted.status(id))
            assertEquals("second", advanced.current?.operation)
            val history = restarted.history(id)
            assertEquals(2, history?.first()?.attempts)
            deliverOldResult.complete(Unit)
            assertEquals(SagaWorkerOutcome.PROGRESSED, oldWorker.await())
            assertEquals(advanced, restarted.status(id))
            assertEquals(history, restarted.history(id))
            assertEquals(SagaResultDisposition.DUPLICATE, restarted.recordResult(pending.ref, success))
        }
    }

    @Test
    fun automaticWorkerSurvivesTransportAndObserverFailureThenCancelsCleanly() = postgres { db, scope ->
        val runtime = runtime(db, scope)
        assertFailsWith<IllegalArgumentException> { runtime.runWorker(Transport(), pollMillis = 1) }
        db.transaction {
            assertFailsWith<IllegalStateException> { runtime.runWorker(Transport()) }
        }
        val id = runtime.start("flow", "worker-failure", 1, payload).sagaId
        val first = current(runtime, id)
        val failedDispatch = CompletableDeferred<Unit>()
        val queried = CompletableDeferred<SagaStepIntent>()
        coroutineScope {
            val job = launch {
                runtime.runWorker(Transport(dispatch = {
                    check(it == first) { "An uncertain invocation must not be dispatched twice" }
                    error("Transport failed after claim")
                }, query = {
                    queried.complete(it)
                    awaitCancellation()
                }), pollMillis = 10, onWorkerFailure = {
                    failedDispatch.complete(Unit)
                    error("Diagnostics failed")
                })
            }
            try {
                failedDispatch.await()
                db.execute("UPDATE ns_serial_saga_intent SET lease_until_ms=0,due_ms=0 WHERE invocation_id=:inv",
                    mapOf("inv" to first.ref.invocationId))
                assertEquals(first, queried.await())
            } finally {
                job.cancelAndJoin()
            }
            assertTrue(job.isCancelled)
        }
        assertEquals(first, current(runtime, id))
        assertEquals(2, runtime.history(id)?.single()?.attempts)
    }

    @Test
    fun missingDefinitionAndExpiredUnsentIntentNeverDispatch() = postgres { db, scope ->
        val old = runtime(db, scope)
        val missing = old.start("flow", "missing", 1, payload).sagaId
        val onlyNew = runtime(db, scope, definition(2, "new"))
        onlyNew.runOne(Transport())
        assertEquals("MISSING_DEFINITION", onlyNew.status(missing)?.attentionReason)
        assertEquals(0, old.history(missing)?.single()?.attempts)

        val expired = old.start("flow", "expired", 1, payload).sagaId
        old.runOne(Transport(dispatch = { success }))
        val pending = current(old, expired)
        val args = mapOf("inv" to pending.ref.invocationId)
        db.execute("UPDATE ns_serial_saga_intent SET due_ms=0,deadline_ms=0 WHERE invocation_id=:inv", args)
        old.runOne(Transport())
        assertEquals("undo.first", current(old, expired).operation)
        assertEquals("DEADLINE", old.status(expired)?.stopReason)
        assertEquals(SagaResultDisposition.NOT_MATCHED, old.recordResult(pending.ref, success))
        assertTrue(old.history(expired)!![1].abandoned)
        old.runOne(Transport(dispatch = { success }))
        assertEquals(SerialSagaState.COMPENSATED, old.status(expired)?.state)
    }

    private fun postgres(block: suspend (DbContext, SagaStartScope) -> Unit) = runBlocking {
        val uri = getEnv("NETON_SERIAL_SAGA_TEST_DB")?.takeIf { it.isNotBlank() } ?: return@runBlocking
        require(Regex("postgresql://[^:/@]+:[^/@]+@127\\.0\\.0\\.1:[0-9]+/neton_serial_saga_test").matches(uri)) {
            "Use the disposable loopback neton_serial_saga_test database with USER:PASSWORD credentials"
        }
        val scope = SagaStartScope("serial-saga-test", Random.nextLong().toString(), "test")
        val config = DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)
        SqlxDatabase.withIsolatedContext(config) { db -> withTimeout(30_000) { block(db, scope) } }
    }

    private suspend fun due(db: DbContext, intent: SagaStepIntent) {
        db.execute("UPDATE ns_serial_saga_intent SET due_ms=0 WHERE invocation_id=:inv",
            mapOf("inv" to intent.ref.invocationId))
    }

    private suspend fun current(runtime: SerialSagaRuntime, id: String) = assertNotNull(runtime.status(id)?.current)

    private fun runtime(db: DbContext, scope: SagaStartScope, vararg definitions: SerialSagaDefinition) =
        SerialSagaRuntime(db, scope, definitions.toList().ifEmpty { listOf(definition(1)) })

    private fun definition(version: Int, prefix: String = ""): SerialSagaDefinition {
        val schema = SagaPayloadSchema(1) { it is JsonPrimitive && it.isString }
        val policy = SagaStepPolicy(60_000, maxAttempts = 2)
        fun action(op: String) = SerialSagaAction("participant", op, schema, schema, policy) {
            it.completed.lastOrNull()?.result ?: it.input
        }
        fun step(id: String) = SerialSagaStep(id, action(if (prefix.isEmpty()) id else "$prefix.$id"), action("undo.$id"))
        return SerialSagaDefinition("flow", version, schema, listOf(step("first"), step("second"), step("fail")))
    }

    private class Transport(
        val dispatch: suspend (SagaStepIntent) -> SagaStepResult? = { error("Unexpected dispatch: ${it.ref}") },
        val query: suspend (SagaStepIntent) -> SagaStepResult? = { error("Unexpected query: ${it.ref}") },
    ) : SagaStepTransport {
        override suspend fun dispatch(intent: SagaStepIntent) = dispatch.invoke(intent)
        override suspend fun query(intent: SagaStepIntent) = query.invoke(intent)
    }

    private val payload = JsonPrimitive("start")
    private val success = SagaStepResult(1, true, JsonPrimitive("ok"))
    private val failed = SagaStepResult(1, false, JsonPrimitive("rejected"))
}

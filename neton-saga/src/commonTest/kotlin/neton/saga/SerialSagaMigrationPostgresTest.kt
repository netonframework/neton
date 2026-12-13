package neton.saga

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.durable.AuthorityLookup
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandIdentityConflict
import neton.durable.MigrationActivationReceipt
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationGroupMember
import neton.durable.TimerActivationReceipt
import neton.durable.TimerMove
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(InternalNetonApi::class)
class SerialSagaMigrationPostgresTest {
    @Test
    fun copiesPinnedWorkflowScopedKeysAndOriginalManagementReceipts() = postgres { source, target, plan ->
        val from = runtime(source, plan.scope)
        val to = runtime(target, plan.scope, plan.target.epoch)
        val key = from.start("flow", "recover", 2, payload)
        val cancelled = from.start("flow", "cancel", 1, payload)
        val other = runtime(target, plan.scope.copy(caller = "other"))
        val otherKey = other.start("flow", "recover", 1, payload)
        val cancel = SagaCancelCommand(cancelled.sagaId, "cancel", 0, "requested")
        val cancellation = from.cancel("legacy", cancel, "operator") { true }
        val staleCancel = cancel.copy(commandId = "stale")
        val conflict = from.cancel("legacy", staleCancel, "operator") { true }
        assertEquals(CommandDecision.APPLIED, cancellation.decision)
        assertEquals(CommandDecision.CONFLICT, conflict.decision)
        val cancelKey = SerialSagaCommandKey.Cancel("legacy", cancel.commandId)
        val cancelAudit = assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(
            from.findManagementAudit(cancelKey, "operator") { true })
        assertEquals(cancellation, cancelAudit.value.receipt)
        assertEquals(cancel.commandId, cancelAudit.value.commandId)
        assertEquals(cancelAudit, from.managementAudit(cancellation.receiptId, "operator") { true })
        val conflictAudit = assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(
            from.findManagementAudit(cancelKey.copy(commandId = staleCancel.commandId), "operator") { true })
        assertEquals(conflict, conflictAudit.value.receipt)
        assertEquals(conflictAudit, from.managementAudit(conflict.receiptId, "operator") { true })
        // Simulate receipts written before V013 could record their hashed scope.
        source.execute("DELETE FROM ns_serial_saga_command_scope WHERE command_scope=:scope",
            mapOf("scope" to source.serialSagaCommandScope(plan.scope, "cancel", "legacy")))

        val first = assertNotNull(from.status(key.sagaId)?.current)
        assertEquals("first.v2", first.operation)
        from.runOne(transport(dispatch = { assertEquals(first, it); null }))
        source.execute("UPDATE ns_serial_saga_intent SET due_ms=0 WHERE invocation_id=:inv",
            mapOf("inv" to first.ref.invocationId))
        from.runOne(transport())
        val unknown = assertNotNull(from.status(key.sagaId))
        assertEquals("ATTEMPTS_EXHAUSTED", unknown.attentionReason)
        val recover = SerialSagaRecoveryCommand(commandId = "recover", ref = first.ref,
            expectedRevision = unknown.revision, evidenceId = "proof", result = success)
        val invalid = recover.copy(commandId = "conflict", expectedRevision = unknown.revision - 1)
        val recoveryConflict = from.recoverWithEvidence("dynamic", invalid, "operator") { true }
        val recovery = from.recoverWithEvidence("dynamic", recover, "operator") { true }
        assertEquals(CommandDecision.CONFLICT, recoveryConflict.decision)
        assertEquals(CommandDecision.APPLIED, recovery.decision)
        val recoveryKey = SerialSagaCommandKey.Recovery("dynamic", recover.commandId)
        val recoveryAudit = assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(
            from.findManagementAudit(recoveryKey, "operator") { true })
        assertEquals(recovery, recoveryAudit.value.receipt)
        assertEquals(recover.commandId, recoveryAudit.value.commandId)
        assertEquals(recoveryAudit, from.managementAudit(recovery.receiptId, "operator") { true })
        assertEquals(AuthorityLookup.NotFound, from.findManagementAudit(recoveryKey.copy(commandId = "absent"), "operator") { true })
        assertEquals(AuthorityLookup.NotFound, from.managementAudit("00000000-0000-4000-8000-000000000000", "operator") { true })
        assertEquals(AuthorityLookup.NotFound, from.findManagementAudit(recoveryKey, "another") { true })
        assertEquals(AuthorityLookup.NotFound, from.managementAudit(recovery.receiptId, "another") { true })
        // Permit entry, then revoke before either lookup can deliver the stored decision.
        var checks = 0
        assertFailsWith<CommandDenied> { from.findManagementAudit(recoveryKey, "operator") { ++checks == 1 } }
        assertEquals(2, checks)
        checks = 0
        assertFailsWith<CommandDenied> { from.managementAudit(recovery.receiptId, "operator") { ++checks == 1 } }
        assertEquals(2, checks)
        assertEquals(source.serialSagaDigest(Json.encodeToString(recover)), source.fetchAll("""
            SELECT digest FROM nd_management_command WHERE receipt_id=CAST(:receipt AS uuid)
        """.trimIndent(), mapOf("receipt" to recovery.receiptId)).single().string("digest"))
        val history = from.history(key.sagaId)
        val checkpoint = from.status(key.sagaId)

        val a = SerialSagaMigration(source, plan.source)
        val b = SerialSagaMigration(target, plan.target)
        assertTrue(a.prepareSource(plan))
        assertTrue(b.reserve(plan))
        assertNull(b.activate(plan, a::retirement))
        assertFailsWith<SerialSagaWriterFenced> { to.start("flow", "new", 1, payload) }
        val proof = assertNotNull(a.freeze(plan, b::reservation))
        assertNull(b.activation(plan))
        // Neither the retired source nor the empty standby is authoritative for a negative read.
        for (closed in listOf(from, to)) {
            assertEquals(AuthorityLookup.Unknown, closed.managementAudit(recovery.receiptId, "operator") { true })
            assertEquals(AuthorityLookup.Unknown, closed.findManagementAudit(recoveryKey, "operator") { true })
        }
        assertEquals(proof, SerialSagaMigration(source, plan.source).freeze(plan) { error("Retirement already committed") })
        val changed = plan.copy(migrationId = "other")
        assertFalse(a.prepareSource(changed))
        assertFalse(b.reserve(changed))
        assertNull(a.retirement(changed))
        assertNull(b.activate(changed) { proof })
        val retargeted = plan.copy(target = plan.target.copy(incarnation = "replacement", epoch = plan.target.epoch + 1))
        val replacement = SerialSagaMigration(target, retargeted.target)
        assertFalse(replacement.reserve(retargeted))
        assertNull(replacement.activation(retargeted))
        assertNull(b.activate(plan) { proof.copy(receiptId = "00000000-0000-0000-0000-000000000000") })
        assertNull(b.activate(plan) { proof.copy(snapshot = proof.snapshot + " ") })
        assertFailsWith<SerialSagaWriterFenced> { to.findStart("flow", "recover") }

        // Even a canonical snapshot with a valid transfer digest cannot rebind the original command.
        val snapshot = Json.parseToJsonElement(proof.snapshot).jsonObject
        val evidence = snapshot.getValue("evidence").jsonArray.single().jsonObject
        val substituted = JsonObject(evidence + ("evidence_id" to JsonPrimitive("substituted")))
        val altered = JsonObject(snapshot + ("evidence" to JsonArray(listOf(substituted))))
        val canonical = target.fetchAll("SELECT CAST(CAST(:body AS text) AS jsonb)::text AS body",
            mapOf("body" to altered.toString())).single().string("body")
        val alteredDigest = target.serialSagaDigest(
            "neton-serial-saga-move-v1:${Json.encodeToString(plan)}:${proof.receiptId}:$canonical")
        assertFailsWith<CommandEvidenceUnavailable> {
            b.activate(plan) { proof.copy(snapshot = canonical, digest = alteredDigest) }
        }
        assertNull(b.activation(plan))
        assertEquals(plan, b.reservation(plan)?.plan)

        // A digest-valid but noncanonical transfer must roll back every import and keep standby closed.
        val malformed = proof.snapshot.dropLast(1) + ",\"unexpected\":[]}"
        val digest = target.serialSagaDigest("neton-serial-saga-move-v1:${Json.encodeToString(plan)}:${proof.receiptId}:$malformed")
        assertFailsWith<IllegalStateException> { b.activate(plan) { proof.copy(snapshot = malformed, digest = digest) } }
        assertFailsWith<SerialSagaWriterFenced> { to.findStart("flow", "recover") }
        assertEquals(plan, b.reservation(plan)?.plan)
        val activation = assertNotNull(SerialSagaMigration(target, plan.target).activate(plan, a::retirement))
        assertEquals(proof.receiptId, activation.retirementId)
        assertEquals(activation, b.activation(plan))
        assertEquals(activation, SerialSagaMigration(target, plan.target).activate(plan) { error("Activation already committed") })
        assertEquals(key, to.start("flow", "recover", 2, payload))
        assertFailsWith<SagaStartConflict> { to.start("flow", "recover", 1, payload) }
        assertEquals(otherKey, other.findStart("flow", "recover"))
        assertEquals(checkpoint, to.status(key.sagaId))
        assertEquals(history, to.history(key.sagaId))
        assertEquals(cancelAudit, to.findManagementAudit(cancelKey, "operator") { true })
        assertEquals(conflictAudit, to.managementAudit(conflict.receiptId, "operator") { true })
        assertEquals(recoveryAudit, to.managementAudit(recovery.receiptId, "operator") { true })
        assertEquals(recoveryAudit, to.findManagementAudit(recoveryKey, "operator") { true })
        assertEquals(cancellation, to.findCancel("legacy", cancel, "operator") { true })
        assertEquals(conflict, to.cancel("legacy", staleCancel, "operator") { true })
        assertEquals(recoveryConflict, to.findEvidenceRecovery("dynamic", invalid, "operator") { true })
        assertEquals(recovery, to.recoverWithEvidence("dynamic", recover, "operator") { true })
        assertFailsWith<CommandIdentityConflict> {
            to.recoverWithEvidence("dynamic", recover.copy(evidenceId = "different"), "operator") { true }
        }
        val args = mapOf("receipt" to recovery.receiptId)
        val changeProof = """
            UPDATE ns_serial_saga_recovery_evidence SET evidence_id=:proof WHERE receipt_id=CAST(:receipt AS uuid)
        """.trimIndent()
        assertEquals(1L, target.execute(changeProof, args + ("proof" to "substituted")))
        assertFailsWith<CommandEvidenceUnavailable> {
            to.findEvidenceRecovery("dynamic", recover, "operator") { true }
        }
        val reader = SerialSagaAuthorityRead(target, plan) { proof.authorityProof() }
        assertEquals(AuthorityLookup.Unknown, reader.managementAudit(recovery.receiptId, "operator") { true })
        assertEquals(AuthorityLookup.Unknown, to.managementAudit(recovery.receiptId, "operator") { true })
        assertEquals(AuthorityLookup.Unknown, to.findManagementAudit(recoveryKey, "operator") { true })
        assertEquals(1L, target.execute(changeProof, args + ("proof" to "proof")))
        assertEquals(recoveryAudit, reader.findManagementAudit(recoveryKey, "operator") { true })
        assertEquals(recoveryAudit, to.findManagementAudit(recoveryKey, "operator") { true })
        assertEquals(recovery, to.findEvidenceRecovery("dynamic", recover, "operator") { true })
        val audit = "SELECT outcome,decided_at::text AS decided FROM nd_management_audit WHERE receipt_id=CAST(:receipt AS uuid)"
        assertEquals(source.fetchAll(audit, args).single().string("decided"),
            target.fetchAll(audit, args).single().string("decided"))
        assertEquals("proof", target.fetchAll("""
            SELECT evidence_id FROM ns_serial_saga_recovery_evidence WHERE receipt_id=CAST(:receipt AS uuid)
        """.trimIndent(), args).single().string("evidence_id"))
        if (retentionInstalled(source)) {
            val retained = """
                SELECT terminal_at::text AS terminal FROM ns_serial_saga_retention WHERE saga_id=CAST(:id AS uuid)
            """.trimIndent()
            val id = mapOf("id" to cancelled.sagaId)
            assertEquals(source.fetchAll(retained, id).single().string("terminal"),
                target.fetchAll(retained, id).single().string("terminal"))
        }
        val undo = assertNotNull(to.status(key.sagaId)?.current)
        assertEquals("undo", undo.operation)
        assertEquals(SagaWorkerOutcome.PROGRESSED, to.runOne(transport(dispatch = { assertEquals(undo, it); success })))
        assertEquals(SerialSagaState.COMPENSATED, to.status(key.sagaId)?.state)
        assertEquals(SagaResultDisposition.DUPLICATE, to.recordResult(first.ref, success))
        assertFailsWith<SerialSagaWriterFenced> { from.start("flow", "new", 1, payload) }
        assertFailsWith<SerialSagaWriterFenced> { from.cancel("legacy", cancel.copy(commandId = "late"), "operator") { true } }
        assertFailsWith<SerialSagaWriterFenced> { from.recoverWithEvidence("dynamic", recover, "operator") { true } }
        assertFailsWith<SerialSagaWriterFenced> { runtime(target, plan.scope).start("flow", "stale", 1, payload) }
        verifyDependencyReplay(source, target, plan)
    }

    private suspend fun verifyDependencyReplay(source: DbContext, target: DbContext, base: SerialSagaMigrationPlan) {
        val member = MigrationGroupMember(MigrationCutoverPlan(base.migrationId, "a".repeat(64), "events", 1,
            "events-new", "00000000-0000-0000-0000-000000000001", 2, "b".repeat(64)), 7, "c".repeat(64))
        val timer = TimerMove("deadlines", base.migrationId, "timer", "timer-new", includeCommands = true)
        val plan = base.copy(scope = base.scope.copy(caller = "mixed"), dependencies = listOf(member),
            timerDependencies = listOf(timer))
        val dependency = MigrationActivationReceipt(member.plan, "00000000-0000-0000-0000-000000000002",
            "00000000-0000-0000-0000-000000000003", member.manifestVersion, member.manifestDigest)
        val clock = TimerActivationReceipt(timer, "00000000-0000-0000-0000-000000000004",
            "00000000-0000-0000-0000-000000000005", "d".repeat(64))
        val runtime = runtime(source, plan.scope)
        val start = runtime.start("flow", "mixed", 1, payload)
        val command = SagaCancelCommand(start.sagaId, "cancel", 0, "requested")
        val original = runtime.cancel("legacy", command, "operator") { true }
        val from = SerialSagaMigration(source, plan.source)
        val to = SerialSagaMigration(target, plan.target)
        assertTrue(from.prepareSource(plan))
        assertTrue(to.reserve(plan))
        val retired = assertNotNull(from.freeze(plan, to::reservation))
        val opened = assertNotNull(to.activateAfterDependencies(plan, from::retirement, { dependency }, { clock }))
        val reader = SerialSagaAuthorityRead(target, plan) { from.retirement(it)?.authorityProof() }
        val key = SerialSagaCommandKey.Cancel("legacy", command.commandId)
        suspend fun byKey() = reader.findManagementAudit(key, "operator") { true }
        suspend fun byId() = reader.managementAudit(original.receiptId, "operator") { true }
        val audit = assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(byKey())
        assertEquals(original, audit.value.receipt)
        assertEquals(audit.value, assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(byId()).value)

        val update = "UPDATE ns_serial_saga_cutover SET snapshot=:snapshot WHERE $SERIAL_SCOPE"
        assertEquals(1L, source.execute(update, plan.scope.serialArgs + ("snapshot" to retired.snapshot + " ")))
        assertFailsWith<IllegalStateException> { from.retirement(plan) }
        assertEquals(AuthorityLookup.Unknown, byKey())
        assertEquals(1L, source.execute(update, plan.scope.serialArgs + ("snapshot" to retired.snapshot)))

        suspend fun replaceEvidence(event: MigrationActivationReceipt, time: TimerActivationReceipt) {
            assertEquals(1L, target.execute("""
                UPDATE ns_serial_saga_cutover SET dependency_evidence=CAST(CAST(:event AS text) AS jsonb),
                    timer_dependency_evidence=CAST(CAST(:timer AS text) AS jsonb) WHERE $SERIAL_SCOPE
            """.trimIndent(), plan.scope.serialArgs + mapOf("event" to Json.encodeToString(listOf(event)),
                "timer" to Json.encodeToString(listOf(time)))))
        }
        val next = base.copy(scope = plan.scope, migrationId = "next", source = plan.target,
            target = SerialSagaMigrationEndpoint("third", "third-db", 12))
        for ((event, time) in listOf(
            dependency.copy(manifestVersion = 8) to clock,
            dependency to clock.copy(move = timer.copy(includeCommands = false)),
            dependency to clock.copy(retirementId = dependency.receiptId),
            dependency to clock.copy(receiptId = opened.receiptId),
        )) {
            replaceEvidence(event, time)
            assertFailsWith<IllegalStateException> { to.activation(plan) }
            assertFailsWith<IllegalStateException> { to.prepareNextSource(next, opened) }
            assertEquals(AuthorityLookup.Unknown, byId())
            assertEquals(AuthorityLookup.Unknown, byKey())
            assertEquals(SerialSagaAuthorityStatus.Unknown, reader.status(start.sagaId) { true })
        }
        replaceEvidence(dependency, clock)
        assertEquals(opened, SerialSagaMigration(target, plan.target).activate(plan) { error("No peer on replay") })
        assertEquals(audit.value, assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(byId()).value)
        assertEquals(audit.value, assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(byKey()).value)
        assertFalse(to.prepareNextSource(next, opened.copy(timerDependencyEvidence = listOf(
            clock.copy(retirementId = dependency.retirementId)))))
        assertEquals(opened, to.activation(plan))
    }

    @Test
    fun inFlightReplyCannotWriteRetiredSourceAndTargetOnlyQueriesOriginalClaim() = postgres { source, target, plan ->
        val from = runtime(source, plan.scope, attempts = 2)
        val to = runtime(target, plan.scope, plan.target.epoch, attempts = 2)
        val a = SerialSagaMigration(source, plan.source)
        val b = SerialSagaMigration(target, plan.target)
        assertTrue(a.prepareSource(plan))
        assertTrue(b.reserve(plan))
        val id = from.start("flow", "in-flight", 2, payload).sagaId
        val original = assertNotNull(from.status(id)?.current)
        val args = mapOf("inv" to original.ref.invocationId)
        val schedule = "SELECT lease_until_ms,due_ms FROM ns_serial_saga_intent WHERE invocation_id=:inv"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val discarded = mutableListOf<SagaDiscardedReplyReason>()
        coroutineScope {
            val worker = async {
                from.runOne(transport(dispatch = {
                    assertEquals(original, it)
                    entered.complete(Unit)
                    release.await()
                    failed
                })) {
                    discarded += it
                    error("the observer must not change the settled worker outcome")
                }
            }
            entered.await()
            assertNull(a.freeze(plan, b::reservation))
            val cutoff = source.fetchAll("""
                SELECT drain_deadline::text AS deadline FROM ns_serial_saga_cutover WHERE tenant=:tenant AND phase='DRAINING'
            """.trimIndent(), mapOf("tenant" to plan.scope.tenant)).single().string("deadline")
            assertNull(a.freeze(plan, b::reservation))
            assertEquals(cutoff, source.fetchAll("SELECT drain_deadline::text AS deadline FROM ns_serial_saga_cutover WHERE tenant=:tenant",
                mapOf("tenant" to plan.scope.tenant)).single().string("deadline"))
            assertFailsWith<SerialSagaWriterFenced> { from.start("flow", "during-drain", 2, payload) }
            assertNull(a.retirement(plan))
            assertNull(b.activate(plan, a::retirement))
            assertEquals(SagaWorkerOutcome.IDLE, from.runOne(transport()))
            // Simulate an expired database lease while the original transport still has a reply.
            source.execute("UPDATE ns_serial_saga_intent SET lease_until_ms=1,due_ms=2 WHERE invocation_id=:inv", args)
            val history = from.history(id)
            val proof = assertNotNull(a.freeze(plan, b::reservation))
            assertNotNull(b.activate(plan, a::retirement))
            val retired = source.fetchAll(schedule, args).single()
            val imported = target.fetchAll(schedule, args).single()
            assertEquals(1L, retired.long("lease_until_ms"))
            assertNull(imported.longOrNull("lease_until_ms"))
            assertEquals(retired.long("due_ms"), imported.long("due_ms"))
            assertEquals(proof, a.retirement(plan))
            assertEquals(history, to.history(id))
            assertEquals(id, to.findStart("flow", "in-flight")?.sagaId)
            assertEquals(SagaResultDisposition.RETRY_AUTHORITY, from.recordResult(original.ref, success))
            assertEquals(SagaResultDisposition.RETRY_AUTHORITY, to.recordResult(original.ref, success, plan.source.epoch))
            assertEquals(SagaResultDisposition.NOT_MATCHED, to.recordResult(original.ref.copy(flowVersion = 1), success))
            assertEquals(SagaWorkerOutcome.IDLE, from.runOne(transport()))
            release.complete(Unit)
            assertEquals(SagaWorkerOutcome.PROGRESSED, worker.await())
        }
        assertEquals(listOf(SagaDiscardedReplyReason.FENCED_WRITER), discarded)
        assertFailsWith<SerialSagaWriterFenced> { from.history(id) }
        val unsettled = "SELECT result_json IS NULL AS unsettled FROM ns_serial_saga_intent WHERE invocation_id=:inv"
        assertTrue(source.fetchAll(unsettled, args).single().boolean("unsettled"))
        assertEquals(1, to.history(id)?.single()?.attempts)
        assertFalse(source.transaction { serialSagaWriterAuthorized(plan.scope, plan.source.epoch) })
        assertTrue(target.transaction { serialSagaWriterAuthorized(plan.scope, plan.target.epoch) })
        assertEquals(SagaWorkerOutcome.PROGRESSED, to.runOne(transport(query = { assertEquals(original, it); null })))
        assertEquals(2, to.history(id)?.single()?.attempts)
        assertEquals(SagaResultDisposition.APPLIED, to.recordResult(original.ref, success, plan.target.epoch))
        assertEquals(SagaResultDisposition.CONFLICT, to.recordResult(original.ref, failed, plan.target.epoch))
        assertTrue(source.fetchAll(unsettled, args).single().boolean("unsettled"))
    }

    @Test
    fun rejectsDirtyTargetAndPreservesArchivedSource() = postgres { source, target, plan ->
        val a = SerialSagaMigration(source, plan.source)
        val b = SerialSagaMigration(target, plan.target)
        val dirtyScope = plan.scope.copy(caller = "dirty")
        runtime(target, dirtyScope).start("flow", "dirty", 1, payload)
        assertFalse(b.reserve(plan.copy(scope = dirtyScope)))
        assertTrue(a.prepareSource(plan))
        assertTrue(b.reserve(plan))
        if (!retentionInstalled(source)) return@postgres
        val from = runtime(source, plan.scope)
        val id = from.start("flow", "retained", 1, payload).sagaId
        from.cancel("ops", SagaCancelCommand(id, "cancel", 0, "archive fixture"), "operator") { true }
        source.transaction {
            assertTrue(serialSagaWriterAuthorized(plan.scope, plan.source.epoch))
            check(execute("""
                UPDATE ns_serial_saga_retention SET archived_at=clock_timestamp(), input_sha256=repeat('0',64),
                    intent_payload_digests='{}'::jsonb WHERE saga_id=CAST(:id AS uuid)
            """.trimIndent(), mapOf("id" to id)) == 1L)
        }
        assertNull(a.freeze(plan, b::reservation))
        assertNull(a.retirement(plan))
        assertFailsWith<SerialSagaWriterFenced> { from.findStart("flow", "retained") }
        val key = mapOf("id" to id)
        source.execute("""
            UPDATE ns_serial_saga_retention SET terminal_at=clock_timestamp()-interval '1 second',
                archived_at=NULL,input_sha256=NULL,intent_payload_digests=NULL WHERE saga_id=CAST(:id AS uuid)
        """.trimIndent(), key)
        source.execute("UPDATE ns_serial_saga_intent SET deadline_ms=1,due_ms=0 WHERE saga_id=CAST(:id AS uuid)", key)
        val archive = SerialSagaArchiveCommand(id, "archive-retained", assertNotNull(from.status(id)).revision)
        val decision = from.archiveStore(1).archive(archive, "operator") { true }
        assertEquals(CommandDecision.APPLIED, decision.decision)
        assertNotNull(a.freeze(plan, b::reservation))
        assertNotNull(b.activate(plan, a::retirement))
        val query = "SELECT to_jsonb(r)::text AS doc FROM ns_serial_saga_retention r WHERE saga_id=CAST(:id AS uuid)"
        assertEquals(source.fetchAll(query, key).single().string("doc"), target.fetchAll(query, key).single().string("doc"))
    }

    @Test
    fun capacityAndArchiveFollowOnePlanWithoutReopeningSource() = postgres { source, target, original ->
        if (!retentionInstalled(source) || !source.fetchAll("""
            SELECT to_regclass('ns_serial_saga_capacity_profile') IS NOT NULL AS installed
        """.trimIndent()).single().boolean("installed")) return@postgres
        val pool = "pool-${original.scope.tenant}"
        val plan = original.copy(capacityPool = pool)
        val limits = SerialSagaCapacityLimits(3, 1, 1)
        val capacity = SerialSagaCapacity(pool, limits, limits)
        val definitions = listOf(definition(1, 1))
        val from = SerialSagaRuntime(source, plan.scope, definitions, 0, capacity)
        val to = SerialSagaRuntime(target, plan.scope, definitions, plan.target.epoch, capacity)
        val old = from.start("flow", "archive", 1, payload).sagaId
        from.cancel("ops", SagaCancelCommand(old, "cancel", 0, "archive fixture"), "operator") { true }
        source.execute("UPDATE ns_serial_saga_intent SET deadline_ms=1,due_ms=0 WHERE saga_id=CAST(:id AS uuid)", mapOf("id" to old))
        source.execute("UPDATE ns_serial_saga_retention SET terminal_at=clock_timestamp()-interval '1 second' WHERE saga_id=CAST(:id AS uuid)",
            mapOf("id" to old))
        val archive = SerialSagaArchiveCommand(old, "archive", assertNotNull(from.status(old)).revision)
        val oldArchive = SerialSagaArchive(source, plan.scope, 1)
        val receipt = oldArchive.archive(archive, "operator") { true }
        assertEquals(CommandDecision.APPLIED, receipt.decision)
        val next = from.start("flow", "pending", 1, payload)
        val otherScope = plan.scope.copy(caller = "other")
        val other = SerialSagaRuntime(target, otherScope, definitions, capacity)
        val blocker = other.start("flow", "capacity", 1, payload)
        val a = SerialSagaMigration(source, plan.source, capacity)
        val b = SerialSagaMigration(target, plan.target, capacity)
        assertTrue(a.prepareSource(plan))
        assertTrue(b.reserve(plan))
        assertNotNull(a.freeze(plan, b::reservation))
        val reader = SerialSagaAuthorityRead(target, plan) { a.retirement(it)?.authorityProof() }
        assertEquals(SerialSagaAuthorityStatus.Unknown, reader.findStart("flow", "pending") { true })
        assertEquals(AuthorityLookup.Unknown, reader.managementAudit(receipt.receiptId, "operator") { true })
        assertFailsWith<SerialSagaWriterFenced> { oldArchive.archive(archive, "operator") { true } }
        assertFailsWith<SerialSagaPendingCapacityPaused> { b.activate(plan, a::retirement) }
        assertNull(b.activation(plan))
        assertFailsWith<SerialSagaWriterFenced> { to.findStart("flow", "pending") }
        val otherReceipt = other.cancel("ops", SagaCancelCommand(blocker.sagaId, "cancel", 0, "release capacity"), "operator") { true }
        val activation = assertNotNull(b.activate(plan, a::retirement))
        assertEquals(activation, b.activate(plan) { error("Activation already committed") })
        val current = assertIs<SerialSagaAuthorityStatus.Found>(reader.findStart("flow", "pending") { true }).view
        assertEquals(next.sagaId, current.sagaId)
        assertEquals(plan.target.epoch, current.writerEpoch)
        assertEquals(SerialSagaAuthorityStatus.NotFound, reader.findStart("flow", "missing") { true })
        var grant = true
        assertEquals(SerialSagaAuthorityStatus.Forbidden, reader.status(next.sagaId) { grant.also { grant = false } })
        val wrongReader = SerialSagaAuthorityRead(target, plan) { a.retirement(it)?.authorityProof()?.copy(digest = "0".repeat(64)) }
        assertEquals(SerialSagaAuthorityStatus.Unknown, wrongReader.status(next.sagaId) { true })
        assertEquals(AuthorityLookup.Unknown, wrongReader.managementAudit(receipt.receiptId, "operator") { true })
        val audit = assertIs<AuthorityLookup.Found<SerialSagaManagementAudit>>(
            reader.managementAudit(receipt.receiptId, "operator") { true }).value
        assertEquals(receipt, audit.receipt)
        assertEquals(archive.commandId, audit.commandId)
        val archiveKey = SerialSagaCommandKey.Archive(archive.commandId)
        assertEquals(AuthorityLookup.Found(audit), to.findManagementAudit(archiveKey, "operator") { true })
        assertEquals(AuthorityLookup.Found(audit), to.managementAudit(receipt.receiptId, "operator") { true })
        assertEquals(AuthorityLookup.NotFound, to.managementAudit(otherReceipt.receiptId, "operator") { true })
        assertEquals(source.fetchAll("""
            SELECT floor(extract(epoch FROM decided_at)*1000)::bigint AS decided
            FROM nd_management_audit WHERE receipt_id=CAST(:receipt AS uuid)
        """.trimIndent(), mapOf("receipt" to receipt.receiptId)).single().long("decided"), audit.decidedAtEpochMillis)
        assertEquals(AuthorityLookup.NotFound, reader.managementAudit(receipt.receiptId, "other") { true })
        assertEquals(AuthorityLookup.NotFound, reader.managementAudit(otherReceipt.receiptId, "operator") { true })
        grant = true
        assertFailsWith<CommandDenied> { reader.managementAudit(receipt.receiptId, "operator") { grant.also { grant = false } } }
        val newArchive = SerialSagaArchive(target, plan.scope, 1, plan.target.epoch)
        assertEquals(receipt, newArchive.findArchive(archive, "operator") { true })
        assertEquals(receipt, newArchive.archive(archive, "operator") { true })
        assertEquals(next, to.start("flow", "pending", 1, payload))
        val invocation = assertNotNull(to.status(next.sagaId)?.current)
        assertEquals(SagaWorkerOutcome.PROGRESSED, to.runOne(transport(dispatch = { assertEquals(invocation, it); success })))
        assertEquals("last", to.status(next.sagaId)?.current?.operation)
        assertEquals(SagaWorkerOutcome.IDLE, from.runOne(transport()))
    }

    private suspend fun retentionInstalled(db: DbContext) =
        db.fetchAll("SELECT to_regclass('ns_serial_saga_retention') IS NOT NULL AS installed").single().boolean("installed")

    private fun postgres(block: suspend (DbContext, DbContext, SerialSagaMigrationPlan) -> Unit) = runBlocking {
        val uri = getEnv("NETON_SERIAL_SAGA_TEST_DB")?.takeIf { it.isNotBlank() } ?: return@runBlocking
        require(Regex("postgresql://[^:/@]+:[^/@]+@127\\.0\\.0\\.1:[0-9]+/neton_serial_saga_test").matches(uri))
        val scope = SagaStartScope("serial-saga-migration-test", Random.nextLong().toString(), "caller")
        val plan = SerialSagaMigrationPlan("move", scope, SerialSagaMigrationEndpoint("source", "source-db", 0),
            SerialSagaMigrationEndpoint("target", "target-db", 11), listOf("legacy"))
        SqlxDatabase.withIsolatedContext(DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)) { source ->
            SqlxDatabase.withIsolatedContext(DatabaseConfig(DatabaseDriver.POSTGRESQL, uri + "_target")) { target ->
                withTimeout(30_000) { block(source, target, plan) }
            }
        }
    }

    private fun runtime(db: DbContext, scope: SagaStartScope, epoch: Long = 0, attempts: Int = 1) =
        SerialSagaRuntime(db, scope, listOf(definition(1, attempts), definition(2, attempts)), epoch)

    private fun definition(version: Int, attempts: Int): SerialSagaDefinition {
        val schema = SagaPayloadSchema(1) { it is JsonPrimitive && it.isString }
        val policy = SagaStepPolicy(60_000, maxAttempts = attempts, leaseMillis = 20_000)
        fun action(operation: String) = SerialSagaAction("participant", operation, schema, schema, policy) { it.input }
        return SerialSagaDefinition("flow", version, schema,
            listOf(SerialSagaStep("first", action("first.v$version"), action("undo")), SerialSagaStep("last", action("last"), null)))
    }

    private fun transport(
        dispatch: suspend (SagaStepIntent) -> SagaStepResult? = { error("Unexpected dispatch: ${it.ref}") },
        query: suspend (SagaStepIntent) -> SagaStepResult? = { error("Unexpected query: ${it.ref}") },
    ) = object : SagaStepTransport {
        override suspend fun dispatch(intent: SagaStepIntent) = dispatch.invoke(intent)
        override suspend fun query(intent: SagaStepIntent) = query.invoke(intent)
    }

    private val payload = JsonPrimitive("order")
    private val success = SagaStepResult(1, true, JsonPrimitive("accepted"))
    private val failed = SagaStepResult(1, false, JsonPrimitive("rejected"))
}

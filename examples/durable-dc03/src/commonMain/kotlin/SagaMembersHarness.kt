import kotlinx.serialization.builtins.serializer
import neton.database.api.DbContext
import neton.saga.CompensationClaim
import neton.saga.CompensationFinish
import neton.saga.CompensationStore
import neton.saga.PostgresRecoveryQueueGate
import neton.saga.SagaCancelCommand
import neton.saga.SagaCancellation
import neton.saga.SagaStartScope
import neton.saga.SagaStarts
import neton.saga.SerialSagaWriterFenced
import neton.saga.SagaCompensationMember
import neton.saga.SagaHandoffPlan
import neton.saga.WholeSagaSnapshotHandoff

private class StopBeforeSagaActivation : Exception()

internal suspend fun verifyRestoredCompensation(source: DbContext, target: DbContext) {
    suspend fun fenced(block: suspend () -> Unit) {
        try {
            block()
            error("Restored store returned an authoritative result")
        } catch (_: SerialSagaWriterFenced) {
            // Missing records and ordinary SQL errors must not satisfy this check.
        }
    }
    for (db in listOf(source, target)) {
        val store = CompensationStore(db)
        val snapshots = WholeSagaSnapshotHandoff(db, String.serializer(), 1)
        val queue = PostgresRecoveryQueueGate("archived", 3, 1, 1)
        fenced { queue.requireLiveDispatch(db) }
        fenced { db.transaction { queue.enter(this) } }
        fenced { store.claim("standalone", 10_000) { error("attention on restored command") } }
        fenced { store.retirement("standalone") }
        fenced { store.activation("standalone", "original", "target-1", "source-1") }
        fenced { store.findRecovery("standalone", "recovery", 1, 1, "actor", "evidence") { _, _, _ -> true } }
        fenced { db.transaction { store.admitResult("first") } }
        fenced { snapshots.retirement("members") }
        fenced { db.transaction { snapshots.acceptsNewCommands("members") } }
        fenced {
            snapshots.activate(SagaHandoffPlan("members", "pinned-members", "source-1", "target-1"),
                { error("restored target queried a peer") }, { _, _ -> true }) { error("import on restored target") }
        }
        fenced { SagaStarts(db, SagaStartScope("app", "local", "caller")).findStart("flow", "original") }
        fenced { SagaCancellation(db, "app").findCancel(SagaCancelCommand("members", "cancel", 1, "stop"), "actor") { true } }
    }
}

internal suspend fun verifySagaMembers(source: DbContext, target: DbContext) {
    val plan = SagaHandoffPlan("members", "pinned-members", "source-1", "target-1")
    val checkpoint = "original"
    val members = listOf("first", "second")
    val writer = WholeSagaSnapshotHandoff(source, String.serializer(), 1)
    val origin = CompensationStore(source)
    source.transaction {
        writer.register(plan.id, members.reversed().map { SagaCompensationMember(it, 3) })
        execute("INSERT INTO saga_state(id,state) VALUES ('members','COMPENSATING')")
    }
    val claims = members.map { origin.claim(it, 120_000) {} as CompensationClaim.Acquired }
    suspend fun retire() = writer.retire(plan, lockCheckpoint = {
        fetchAll("SELECT id FROM saga_state WHERE id='members' FOR UPDATE").size == 1
    }, onAttention = { error("unexpected attention") }) { checkpoint }
    check(retire() == null && writer.retirement(plan.id) == null)
    check(!origin.renew(claims.last(), 120_000))
    check(origin.finish(claims.first(), true, {}, {}) == CompensationFinish.HANDED_OFF)
    check(retire() == null && writer.retirement(plan.id) == null)
    check(origin.finish(claims.last(), true, {}, {}) == CompensationFinish.HANDED_OFF)
    val proof = checkNotNull(retire())
    check(retire() == proof)
    check(members.all { origin.claim(it, 120_000) {} == CompensationClaim.Unavailable.RETIRED })

    fun reader() = WholeSagaSnapshotHandoff(target, String.serializer(), 1)
    suspend fun activate(fail: Boolean, sourceAvailable: Boolean = true) = reader().activate(plan, {
        if (sourceAvailable) writer.retirement(plan.id) else error("durable receipt should be local")
    }, verify = { snapshot, ids -> snapshot == checkpoint && ids == members }) {
        check(it == checkpoint)
        execute("INSERT INTO saga_state(id,state) VALUES ('members','COMPENSATED')")
        if (fail) throw StopBeforeSagaActivation()
    }
    try {
        activate(fail = true)
        error("activation did not execute the failing checkpoint callback")
    } catch (_: StopBeforeSagaActivation) {
        for (table in listOf("ns_saga_snapshot", "ns_saga_compensation_member", "ns_compensation", "saga_state"))
            check(target.fetchAll("SELECT 1 FROM $table").isEmpty())
    }
    val receipt = checkNotNull(activate(fail = false))
    check(activate(fail = false, sourceAvailable = false) == receipt)
    val destination = CompensationStore(target)
    check(members.all { destination.claim(it, 120_000) {} == CompensationClaim.Unavailable.HANDED_OFF })
    verifyCommandHandoff(source, target)
}

private suspend fun verifyCommandHandoff(source: DbContext, target: DbContext) {
    val origin = CompensationStore(source)
    val id = "standalone"
    suspend fun DbContext.commandSnapshot() = fetchAll("""
        SELECT jsonb_build_array(
            (SELECT to_jsonb(c) FROM ns_compensation c WHERE id='standalone'),
            (SELECT to_jsonb(d) FROM ns_compensation_drain d WHERE id='standalone'),
            (SELECT to_jsonb(h) FROM ns_compensation_handoff h WHERE id='standalone'),
            (SELECT to_jsonb(s) FROM saga_state s WHERE id='standalone')
        )::text AS snapshot
    """.trimIndent()).single().string("snapshot")

    suspend fun DbContext.rejectDrift(change: String, attempt: suspend () -> Unit) {
        val before = commandSnapshot()
        execute("CREATE SEQUENCE command_drift_seen")
        execute("""
            CREATE FUNCTION drift_command_handoff() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                $change WHERE id=NEW.id;
                IF FOUND THEN PERFORM nextval('command_drift_seen'); END IF;
                RETURN NULL;
            END $$
        """.trimIndent())
        execute("""
            CREATE CONSTRAINT TRIGGER drift_command_handoff AFTER INSERT ON ns_compensation_handoff
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.id='standalone')
            EXECUTE FUNCTION drift_command_handoff()
        """.trimIndent())
        try {
            val failure = runCatching { attempt() }.exceptionOrNull()
            check(failure is IllegalStateException) { "Expected rejected handoff drift ($change), got $failure" }
            check(fetchAll("SELECT is_called AND last_value=1 AS witnessed FROM command_drift_seen")
                .single().boolean("witnessed"))
            check(commandSnapshot() == before) { "Handoff drift escaped rollback: $change" }
        } finally {
            execute("DROP TRIGGER drift_command_handoff ON ns_compensation_handoff")
            execute("DROP FUNCTION drift_command_handoff()")
            execute("DROP SEQUENCE command_drift_seen")
        }
    }

    source.transaction { origin.register(id, 3) }
    val claim = origin.claim(id, 120_000) {} as CompensationClaim.Acquired
    suspend fun retire(plan: String) = origin.retire(id, plan, "source-1", "target-1",
        onAttention = { error("unexpected attention") }) { "checkpoint" }
    check(retire("original") == null)
    source.execute("""
        CREATE FUNCTION reject_duplicate_drain() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN RAISE EXCEPTION 'unexpected drain insert'; END $$
    """.trimIndent())
    source.execute("""CREATE TRIGGER reject_duplicate BEFORE INSERT ON ns_compensation_drain
        FOR EACH ROW EXECUTE FUNCTION reject_duplicate_drain()""")
    check(retire("original") == null && retire("different") == null)
    check(origin.finish(claim, true, {}, {}) == CompensationFinish.HANDED_OFF)
    source.rejectDrift("UPDATE ns_compensation SET retired=false") { retire("original") }
    val proof = checkNotNull(retire("original"))
    check(retire("original") == proof && retire("different") == null)
    suspend fun activate() = CompensationStore(target).activate(proof, "target-1", "source-1") {
        check(it == "checkpoint")
        execute("INSERT INTO saga_state(id,state) VALUES ('standalone','COMPENSATED')")
    }
    target.rejectDrift("UPDATE ns_compensation SET generation=generation+1") { activate() }
    target.rejectDrift("UPDATE ns_compensation_handoff SET activation_id=gen_random_uuid()") { activate() }
    val receipt = checkNotNull(activate())
    target.execute("""
        CREATE FUNCTION reject_duplicate_import() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN RAISE EXCEPTION 'unexpected compensation insert'; END $$
    """.trimIndent())
    target.execute("""CREATE TRIGGER reject_duplicate BEFORE INSERT ON ns_compensation
        FOR EACH ROW EXECUTE FUNCTION reject_duplicate_import()""")
    check(activate() == receipt)
    check(origin.claim(id, 120_000) {} == CompensationClaim.Unavailable.RETIRED)
    check(CompensationStore(target).claim(id, 120_000) {} == CompensationClaim.Unavailable.HANDED_OFF)
    println("Standalone compensation PASS: original drain, local receipt and single import")
}

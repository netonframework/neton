import kotlinx.serialization.builtins.serializer
import neton.database.api.DbContext
import neton.saga.CompensationClaim
import neton.saga.CompensationFinish
import neton.saga.CompensationStore
import neton.saga.SagaCompensationMember
import neton.saga.SagaHandoffPlan
import neton.saga.WholeSagaSnapshotHandoff

private class StopBeforeSagaActivation : Exception()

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
    val proof = checkNotNull(retire("original"))
    check(retire("original") == proof && retire("different") == null)
    suspend fun activate() = CompensationStore(target).activate(proof, "target-1", "source-1") {
        check(it == "checkpoint")
        execute("INSERT INTO saga_state(id,state) VALUES ('standalone','COMPENSATED')")
    }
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

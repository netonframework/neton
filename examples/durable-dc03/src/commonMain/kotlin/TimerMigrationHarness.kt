import neton.core.config.getEnv
import neton.database.api.DbContext
import neton.durable.DurableTimers
import neton.durable.TimerClaim
import neton.durable.TimerMigration
import neton.durable.TimerMove
import neton.durable.TimerOwner

internal suspend fun verifyTimerMigration(source: DbContext, target: DbContext) {
    val plan = TimerMove("transfer", "timer-move-1", "timer-source-1", "timer-target-1")
    val from = TimerMigration(source, plan.source)
    val to = TimerMigration(target, plan.target)
    val sourceTimers = DurableTimers(source, plan.scope)
    val targetTimers = DurableTimers(target, plan.scope)
    fun claimFromEnv(slot: String): TimerClaim {
        val fields = checkNotNull(getEnv("DC03_TIMER_OLD")).split('|')
        return TimerClaim(TimerOwner(slot, fields[0], fields[1].toLong()), fields[2], fields[3].toLong())
    }
    suspend fun DbContext.record(claim: TimerClaim) {
        check(execute("INSERT INTO fixture_timer_effect(slot,token,outcome) VALUES(:slot,CAST(:token AS uuid),'FIRED')",
            mapOf("slot" to claim.owner.slot, "token" to claim.token)) == 1L)
    }
    when (checkNotNull(getEnv("DC03_TIMER_STEP"))) {
        "prepare" -> {
            check(to.reserve(plan))
            check(!to.reserve(plan.copy(id = "other")))
            check(targetTimers.claim(30_000) == null)
            checkNotNull(sourceTimers.schedule(sourceTimers.recreate("finished"), 0))
            check(sourceTimers.fire(checkNotNull(sourceTimers.claim(30_000))) {})
            checkNotNull(sourceTimers.schedule(sourceTimers.recreate("draining"), 0))
            checkNotNull(sourceTimers.schedule(sourceTimers.recreate("pending"), 0))
            checkNotNull(sourceTimers.schedule(sourceTimers.recreate("future"), Long.MAX_VALUE))
            check(sourceTimers.claim(60_000)?.owner?.slot == "draining")
            check(sourceTimers.claim(60_000)?.owner?.slot == "pending")
        }
        "fire" -> {
            val claim = claimFromEnv("draining")
            check(sourceTimers.fire(claim) {
                fetchAll("SELECT id FROM timer_fire_gate WHERE id=1 FOR UPDATE")
                record(claim)
            })
        }
        "freeze" -> {
            val proof = checkNotNull(from.freeze(plan, to::reservation))
            check(from.freeze(plan) { error("original proof is already committed") } == proof)
            check(sourceTimers.claim(30_000) == null && targetTimers.claim(30_000) == null)
        }
        "activate" -> {
            check(to.activate(plan) { from.retirement(it)?.copy(digest = "0".repeat(64)) } == null)
            println(checkNotNull(to.activate(plan, from::retirement)))
        }
        "verify" -> {
            val receipt = checkNotNull(getEnv("DC03_TIMER_RECEIPT"))
            check(to.activate(plan) { error("original activation is already committed") } == receipt)
            check(!to.reserve(plan.copy(id = "wrong")))
            val stale = claimFromEnv("pending")
            check(!sourceTimers.fire(stale) { error("retired source") })
            val live = checkNotNull(targetTimers.claim(30_000))
            check(live.owner == stale.owner && live.token != stale.token && live.version > stale.version)
            check(!targetTimers.fire(stale) { error("old token imported") })
            check(targetTimers.fire(live) { record(live) })
            check(!targetTimers.fire(live) { error("duplicate effect") } && targetTimers.claim(30_000) == null)
        }
        else -> error("Unknown timer migration step")
    }
}

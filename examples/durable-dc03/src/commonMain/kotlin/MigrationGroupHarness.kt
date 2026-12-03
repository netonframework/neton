import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import neton.database.api.DbContext
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationGroupMember
import neton.durable.MultiResourceMigration

internal suspend fun verifyMigrationGroup(source: DbContext, target: DbContext) {
    val members = listOf("a", "b").map { slot ->
        val digest = slot.repeat(64)
        MigrationGroupMember(MigrationCutoverPlan("group", "c".repeat(63) + slot, "origin-$slot", 1,
            "target-$slot", "$slot$slot$slot$slot$slot$slot$slot$slot-0000-4000-8000-000000000001", 2, digest), 0, digest)
    }
    val (first, second) = members
    val group = MultiResourceMigration(target, members)
    val digest = group.groupDigest()
    suspend fun DbContext.provision(member: MigrationGroupMember, local: String, barrier: String?) {
        val plan = member.plan
        execute("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase,
                verified_version,verified_digest)
            VALUES (:local,:migration,:plan,'token',clock_timestamp()+interval '1 minute','FROZEN',0,:digest)
        """.trimIndent(), mapOf("local" to local, "migration" to plan.migration, "plan" to plan.planDigest,
            "digest" to member.manifestDigest))
        execute("""
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES (:local,:migration,:source,:sourceEpoch,:target,CAST(CAST(:incarnation AS text) AS uuid),:targetEpoch,:snapshot,:group)
        """.trimIndent(), mapOf("local" to local, "migration" to plan.migration, "source" to plan.sourceResource,
            "sourceEpoch" to plan.sourceEpoch, "target" to plan.targetResource, "incarnation" to plan.targetIncarnation,
            "targetEpoch" to plan.targetEpoch, "snapshot" to plan.sourceSnapshotDigest, "group" to barrier))
    }
    for (member in members) {
        source.provision(member, member.plan.sourceResource, null)
        target.provision(member, member.plan.targetResource, digest)
    }
    target.execute("CREATE TABLE fixture_group_open(resource text PRIMARY KEY)")
    fun authority(member: MigrationGroupMember) = MigrationAuthority("group", member.plan.planDigest, "token")
    fun local(member: MigrationGroupMember) = MigrationBatches(target, member.plan.targetResource)
    suspend fun retire(member: MigrationGroupMember) = MigrationBatches(source, member.plan.sourceResource)
        .retire(authority(member), member.plan, local(member)::reservation)
    suspend fun proof(plan: MigrationCutoverPlan) = MigrationBatches(source, plan.sourceResource).retirement(plan)
    suspend fun open(member: MigrationGroupMember, barrier: neton.durable.MigrationActivationBarrier) =
        local(member).activateGrouped(authority(member), member, barrier) {
            check(execute("INSERT INTO fixture_group_open(resource) VALUES (:id)", mapOf("id" to member.plan.targetResource)) == 1L)
        }

    val retirement = retire(first)
    check(group.authorize(::proof) == null)
    expectBlocked {
        local(first).activate(authority(first), first.plan, 0, first.manifestDigest, ::proof) { error("partial retirement opened a target") }
    }
    check(local(first).activation(first.plan, 0, first.manifestDigest) == null)
    check(retire(first) == retirement)
    retire(second)

    val substituted = members.map { if (it == second) it.copy(manifestVersion = 1) else it }
    val wrong = checkNotNull(MultiResourceMigration(target, substituted).authorize(::proof))
    expectBlocked { open(first, wrong) }
    val resumed = MultiResourceMigration(target, members.reversed())
    check(resumed.groupDigest() == digest)
    val barrier = checkNotNull(resumed.authorize(::proof))
    val firstActivation = open(first, barrier)
    // Ignore the first response: a fresh controller re-reads the original evidence before continuing.
    val replay = checkNotNull(MultiResourceMigration(target, members).authorize(::proof))
    check(open(first, replay) == firstActivation)
    coroutineScope {
        val left = async { try { open(second, replay) } catch (_: MigrationBatchConflict) { null } }
        val right = async {
            try { open(second, replay) } catch (_: MigrationBatchConflict) { null }
        }
        val a = left.await()
        val b = right.await()
        check((a ?: b) != null)
        if (a != null && b != null) check(a == b)
    }
    check(target.fetchAll("SELECT count(*) AS n FROM fixture_group_open").single().long("n") == 2L)
    check(source.fetchAll("SELECT count(*) AS n FROM nd_migration_control WHERE phase='RETIRED' AND migration_id='group'")
        .single().long("n") == 2L)
}

private suspend fun expectBlocked(call: suspend () -> Unit) {
    try { call() } catch (_: MigrationBatchConflict) { return }
    error("The migration barrier was bypassed")
}

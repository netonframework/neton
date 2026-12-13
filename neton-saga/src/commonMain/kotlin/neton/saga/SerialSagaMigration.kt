package neton.saga

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import neton.durable.CommandEvidenceUnavailable
import neton.durable.MigrationActivationReceipt
import neton.durable.MigrationGroupMember
import neton.durable.MultiResourceMigration
import neton.durable.TimerActivationReceipt
import neton.durable.TimerMove

@Serializable
data class SerialSagaMigrationEndpoint(val resource: String, val incarnation: String, val epoch: Long) {
    init { require(serialKey(resource) && serialKey(incarnation) && epoch >= 0) }
}

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SerialSagaMigrationPlan(
    val migrationId: String,
    val scope: SagaStartScope,
    val source: SerialSagaMigrationEndpoint,
    val target: SerialSagaMigrationEndpoint,
    // Complete inventory of commandScope values used before V013; old cancellation digests are opaque.
    val legacyCommandScopes: List<String>,
    val capacityPool: String? = null,
    val dependencies: List<MigrationGroupMember> = emptyList(),
    val timerDependencies: List<TimerMove> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val dependencyGroup: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val businessTables: List<String> = emptyList(),
) {
    init {
        validateBusinessTables(businessTables)
        require(serialKey(migrationId) && source.resource != target.resource && source.epoch < target.epoch)
        require(legacyCommandScopes.size <= 64 && legacyCommandScopes.all(::serialKey) &&
            legacyCommandScopes == legacyCommandScopes.distinct().sorted())
        require(capacityPool == null || serialKey(capacityPool))
        val endpoints = dependencies.flatMap { listOf(it.plan.sourceResource, it.plan.targetResource) } +
            timerDependencies.flatMap { listOf(it.source, it.target) }
        require(dependencies.size + timerDependencies.size <= 16 && endpoints.distinct().size == endpoints.size &&
            endpoints.all { serialKey(it) && it != source.resource && it != target.resource })
        require(dependencies == dependencies.sortedBy { it.plan.sourceResource })
        require(timerDependencies == timerDependencies.sortedBy { it.source } &&
            timerDependencies.all { it.id == migrationId && serialKey(it.scope) })
        require(dependencyGroup == null || (dependencies.size >= 2 && dependencyGroup.matches(Regex("[0-9a-f]{64}"))))
        require(dependencies.all {
            it.plan.migration == migrationId && it.plan.sourceEpoch >= 0 &&
                it.plan.sourceEpoch < it.plan.targetEpoch && it.manifestVersion >= 0 &&
                listOf(it.plan.planDigest, it.plan.sourceSnapshotDigest, it.manifestDigest)
                    .all { digest -> digest.matches(Regex("[0-9a-f]{64}")) }
        })
    }
}

@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class SerialSagaReservation(val plan: SerialSagaMigrationPlan, val retentionEnabled: Boolean,
    val typedCommands: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val cancelBindings: Boolean = false) {
    constructor(plan: SerialSagaMigrationPlan, retentionEnabled: Boolean, typedCommands: Boolean) :
        this(plan, retentionEnabled, typedCommands, false)
    constructor(plan: SerialSagaMigrationPlan, retentionEnabled: Boolean) : this(plan, retentionEnabled, false)
}

@Serializable
data class SerialSagaRetirement(
    val plan: SerialSagaMigrationPlan,
    val receiptId: String,
    val digest: String,
    val snapshot: String,
)

@Serializable
data class SerialSagaActivation(
    val plan: SerialSagaMigrationPlan,
    val receiptId: String,
    val retirementId: String,
    val digest: String,
    val dependencyEvidence: List<MigrationActivationReceipt> = emptyList(),
    val timerDependencyEvidence: List<TimerActivationReceipt> = emptyList(),
)

/**
 * Bounded, one-way handoff of one dedicated SerialSagaRuntime scope. Configure each coordinator
 * with its trusted primary database incarnation; reserve before exposing target traffic. Upgrade
 * or stop all writers that bypass V013 before using this protocol (including raw SQL and archive
 * writers). Source and target lookups are trusted control-channel calls, not supplied proofs from
 * clients. Keep the original plan and the retired source available until activation commits.
 * Install V014 on both databases or neither before preparing the move; do not change that profile
 * during cutover. Install V023 on targets before sources. On V013-V022 include all historical
 * management domains in legacyCommandScopes; untyped decisions cannot be inferred from a UUID.
 * A freeze attempt publishes a fixed drain deadline and stops new claims before
 * waiting for admitted work. Retries never reopen the source or move that deadline.
 *
 * Source rows remain as historical reads, not routing authority. In-flight sends cannot be revoked;
 * participant deadlines and durable idempotency still apply. A claimed intent is never resent by
 * the target, and authenticated late evidence can be routed to the target using the original ref.
 */
class SerialSagaMigration(private val db: DbContext, private val endpoint: SerialSagaMigrationEndpoint,
    private val capacity: SerialSagaCapacity?, businessTables: List<String>) {
    constructor(db: DbContext, endpoint: SerialSagaMigrationEndpoint, capacity: SerialSagaCapacity?) :
        this(db, endpoint, capacity, emptyList())
    constructor(db: DbContext, endpoint: SerialSagaMigrationEndpoint) : this(db, endpoint, null)

    // Only local configuration supplies identifiers. Each public table has one immutable
    // row per start, inserted through the same prepared transaction as enqueueStart.
    private val registered = businessTables.toList().also(::validateBusinessTables)
    private val businessParts = registered.map { name ->
        val table = "public.\"$name\""
        Part("business_$name", table, "SELECT e.* FROM $table e JOIN ($starts) b USING(saga_id)", "r.saga_id")
    }
    private val writeDb = if (capacity == null) db else SerialSagaCapacityDb(db, capacity)
    init { require(db.dialect is PostgresDialect) }

    suspend fun prepareSource(plan: SerialSagaMigrationPlan): Boolean = pin(plan, plan.source, "SOURCE", "RETIRED")

    /** V022: explicitly compare the complete local activation before pinning a different outbound
     * plan. The old group's receipts remain historical only; no dependency is implicitly activated.
     */
    suspend fun prepareNextSource(plan: SerialSagaMigrationPlan, previous: SerialSagaActivation): Boolean {
        boundary(plan.source)
        val prior = previous.plan
        if (prior.businessTables != registered || plan.businessTables != registered ||
            prior.target != endpoint || prior.scope != plan.scope || prior.capacityPool != plan.capacityPool ||
            prior.migrationId == plan.migrationId || !plan.legacyCommandScopes.containsAll(prior.legacyCommandScopes) ||
            (prior.dependencyGroup != null && prior.dependencyGroup == plan.dependencyGroup) ||
            !previous.matchesPlan() ||
            !matchesDependencyGroup(prior, prior.dependencies) || !matchesDependencyGroup(plan, plan.dependencies)) return false
        val evidence = Json.encodeToString(previous)
        return maintenance(plan, plan.source) {
            val row = serialSagaCutover(plan.scope) ?: return@maintenance false
            if (row.long("writer_epoch") != endpoint.epoch || row.boolean("retention_enabled") != retentionInstalled() ||
                serialSagaPoolMatches(plan.scope, plan.capacityPool) != true) return@maintenance false
            val args = plan.scope.serialArgs + mapOf("next" to canonical(plan), "previous" to evidence)
            suspend fun pinned() = fetchAll("""
                SELECT phase FROM ns_serial_saga_cutover c WHERE $SERIAL_SCOPE AND plan=:next
                  AND writer_epoch=:epoch AND predecessor_activation=:previous
                  AND phase IN ('SOURCE','DRAINING','RETIRED')
                  AND to_jsonb(c)->>'dependency_evidence' IS NULL
                  AND to_jsonb(c)->>'timer_dependency_evidence' IS NULL
            """.trimIndent(), args + ("epoch" to endpoint.epoch)).singleOrNull()?.string("phase")
            if (row.string("phase") != "ACTIVE") return@maintenance pinned() != null
            if (readSerialActivation(prior) != previous || !businessReady(plan)) return@maintenance false
            // Standalone deployments need neither optional dependency evidence column.
            val clearDependencies = if (previous.dependencyEvidence.isEmpty()) "" else ",dependency_evidence=NULL"
            val clearTimers = if (previous.timerDependencyEvidence.isEmpty()) "" else ",timer_dependency_evidence=NULL"
            val changed = execute("""
                UPDATE ns_serial_saga_cutover SET phase='SOURCE',plan=:next,predecessor_activation=:previous,
                    receipt_id=NULL,source_receipt_id=NULL,digest=NULL$clearDependencies$clearTimers
                WHERE $SERIAL_SCOPE AND phase='ACTIVE' AND plan=:prior AND predecessor_activation IS NULL
            """.trimIndent(), args + ("prior" to canonical(prior)))
            // A trigger can replace the predecessor on the one transition V022 permits.
            if (changed != 1L) throw SerialSagaWriterFenced()
            flushSagaWrites()
            if (pinned() != "SOURCE" || pinnedRetention(plan) != row.boolean("retention_enabled") ||
                serialSagaPoolMatches(plan.scope, plan.capacityPool) != true || !businessReady(plan))
                throw SerialSagaWriterFenced()
            true
        }
    }

    suspend fun reserve(plan: SerialSagaMigrationPlan): Boolean = pin(plan, plan.target, "STANDBY", "ACTIVE")

    suspend fun reservation(plan: SerialSagaMigrationPlan): SerialSagaReservation? =
        readBoundary(plan.target) { reserved(plan) }

    suspend fun freeze(plan: SerialSagaMigrationPlan,
        trustedReservation: suspend (SerialSagaMigrationPlan) -> SerialSagaReservation?): SerialSagaRetirement? {
        if (plan.businessTables != registered) return null
        retirement(plan)?.let { return it }
        if (!readBoundary(plan.source) { phase(plan, "SOURCE") || phase(plan, "DRAINING") }) return retirement(plan)
        val reservation = withTimeoutOrNull(8_000) { trustedReservation(plan) } ?: return retirement(plan)
        if (reservation.plan != plan) return null
        return maintenance(plan, plan.source) {
            readRetirement(plan)?.let { return@maintenance it }
            if (pinnedRetention(plan) != reservation.retentionEnabled || hasNonSerialStarts(plan)) return@maintenance null
            if (!reservation.typedCommands && hasCommandKind()) return@maintenance null
            if (hasSerialCancelBinding() && !reservation.cancelBindings) return@maintenance null
            if (phase(plan, "SOURCE")) check(execute("""
                UPDATE ns_serial_saga_cutover SET phase='DRAINING',drain_deadline=clock_timestamp()+interval '60 seconds'
                WHERE $SERIAL_SCOPE AND phase='SOURCE'
            """.trimIndent(), plan.scope.serialArgs) == 1L)
            if (!phase(plan, "DRAINING") || hasLiveLease(plan) || !capacityReady(plan)) return@maintenance null
            if (!businessReady(plan)) return@maintenance null
            registerLegacyScopes(plan)
            val parts = snapshotParts(plan, reservation.retentionEnabled)
            val snapshot = snapshot(plan, parts)
            if (!completeManagement(plan, reservation.cancelBindings)) throw CommandEvidenceUnavailable()
            val receipt = fetchAll("SELECT gen_random_uuid()::text AS id").single().string("id")
            val digest = transferDigest(plan, receipt, snapshot)
            check(execute("""
                UPDATE ns_serial_saga_cutover SET phase='RETIRED', receipt_id=CAST(:receipt AS uuid),
                    digest=:digest,snapshot=:snapshot WHERE $SERIAL_SCOPE
            """.trimIndent(), plan.scope.serialArgs + mapOf("receipt" to receipt, "digest" to digest, "snapshot" to snapshot)) == 1L)
            serialCapacityGate()?.let { gate ->
                for (row in fetchAll(pending.rows, plan.scope.serialArgs))
                    check(gate.releasePending(row.string("invocation_id"), RecoveryQueueLane.valueOf(row.string("lane"))))
            }
            val proof = SerialSagaRetirement(plan, receipt, digest, snapshot)
            flushSagaWrites()
            // Releasing pending reservations is the only permitted change after export.
            val retired = if (capacity == null) snapshot else fetchAll("""
                SELECT jsonb_set(CAST(CAST(:body AS text) AS jsonb), '{pending}', '[]'::jsonb)::text AS expected
            """.trimIndent(), mapOf("body" to snapshot)).single().string("expected")
            check(readRetirement(plan) == proof && pinnedRetention(plan) == reservation.retentionEnabled &&
                serialSagaPoolMatches(plan.scope, plan.capacityPool) == true && snapshot(plan, parts) == retired &&
                capacityReady(plan, retired = true)) {
                "Serial Saga retirement changed after export"
            }
            proof
        }
    }

    suspend fun retirement(plan: SerialSagaMigrationPlan): SerialSagaRetirement? =
        readBoundary(plan.source) { readRetirement(plan) }

    /** Read committed activation evidence on the pinned target, without running any migration work. */
    suspend fun activation(plan: SerialSagaMigrationPlan): SerialSagaActivation? =
        readBoundary(plan.target) { readSerialActivation(plan) }

    suspend fun activate(plan: SerialSagaMigrationPlan,
        trustedRetirement: suspend (SerialSagaMigrationPlan) -> SerialSagaRetirement?): SerialSagaActivation? =
        activateAfterDependencies(plan, trustedRetirement) { null }

    /**
     * A grouped coordinator opens last. Each callback reads a committed activation from the pinned,
     * authenticated target of that member. Activation is irreversible, so no transaction spans I/O.
     * Replaying a committed coordinator activation needs no remote reads.
     */
    suspend fun activateAfterDependencies(plan: SerialSagaMigrationPlan,
        trustedRetirement: suspend (SerialSagaMigrationPlan) -> SerialSagaRetirement?,
        trustedActivation: suspend (MigrationGroupMember) -> MigrationActivationReceipt?): SerialSagaActivation? =
        activateAfterDependencies(plan, trustedRetirement, trustedActivation) { null }

    /** Timer scopes supply their own activation evidence; a generic migration receipt cannot substitute for it. */
    suspend fun activateAfterDependencies(plan: SerialSagaMigrationPlan,
        trustedRetirement: suspend (SerialSagaMigrationPlan) -> SerialSagaRetirement?,
        trustedActivation: suspend (MigrationGroupMember) -> MigrationActivationReceipt?,
        trustedTimerActivation: suspend (TimerMove) -> TimerActivationReceipt?): SerialSagaActivation? {
        if (plan.businessTables != registered) return null
        activation(plan)?.let { return it }
        val standby = reservation(plan) ?: return activation(plan)
        val dependencies = plan.dependencies.toList()
        if (!matchesDependencyGroup(plan, dependencies)) return null
        val proof = withTimeoutOrNull(8_000) { trustedRetirement(plan) } ?: return activation(plan)
        if (proof.plan != plan || !uuid.matches(proof.receiptId) || !hash.matches(proof.digest) ||
            proof.snapshot.length > MAX_BYTES || proof.snapshot.encodeToByteArray().size > MAX_BYTES ||
            db.transferDigest(plan, proof.receiptId, proof.snapshot) != proof.digest) return null
        val (evidence, timerEvidence) = withTimeoutOrNull(8_000) {
            val receiptIds = mutableSetOf(proof.receiptId)
            val matched = mutableListOf<MigrationActivationReceipt>()
            for (member in dependencies) {
                val dependency = trustedActivation(member) ?: return@withTimeoutOrNull null
                if (!matchesDependency(member, dependency, plan.dependencyGroup) || !receiptIds.add(dependency.receiptId) ||
                    !receiptIds.add(dependency.retirementId)) {
                    return@withTimeoutOrNull null
                }
                matched.add(dependency)
            }
            val timers = mutableListOf<TimerActivationReceipt>()
            for (move in plan.timerDependencies) {
                val dependency = trustedTimerActivation(move) ?: return@withTimeoutOrNull null
                if (dependency.move != move || !hash.matches(dependency.digest) || !uuid.matches(dependency.receiptId) ||
                    !uuid.matches(dependency.retirementId) || !receiptIds.add(dependency.receiptId) ||
                    !receiptIds.add(dependency.retirementId)) return@withTimeoutOrNull null
                timers.add(dependency)
            }
            // A peer read can outlive an earlier member's authority. Recheck the
            // exact receipts within the same budget, before taking any local gate.
            if (matched.isNotEmpty() || timers.isNotEmpty()) {
                if (trustedRetirement(plan) != proof) return@withTimeoutOrNull null
                for ((index, member) in dependencies.withIndex()) {
                    if (trustedActivation(member) != matched[index]) return@withTimeoutOrNull null
                }
                for ((index, move) in plan.timerDependencies.withIndex()) {
                    if (trustedTimerActivation(move) != timers[index]) return@withTimeoutOrNull null
                }
            }
            matched.toList() to timers.toList()
        } ?: return activation(plan)
        return maintenance(plan, plan.target) {
            readSerialActivation(plan)?.let { return@maintenance it }
            if (reserved(plan) != standby || !emptyTarget(plan)) return@maintenance null
            val parts = snapshotParts(plan, standby.retentionEnabled)
            val ordered = businessInsertOrder() ?: return@maintenance null
            val imports = if (ordered == businessParts) parts else parts - businessParts.toSet() + ordered
            for (part in imports) {
                val records = "jsonb_populate_recordset(NULL::${part.table},CAST(CAST(:snapshot AS text) AS jsonb)->'${part.key}')"
                if (part == retention) {
                    // V014's checkpoint trigger may already have inserted a fresh terminal timestamp.
                    execute("""
                        INSERT INTO ns_serial_saga_retention(saga_id,terminal_at,archived_at,input_sha256,intent_payload_digests)
                        SELECT saga_id,terminal_at,archived_at,input_sha256,intent_payload_digests FROM $records
                        ON CONFLICT (saga_id) DO UPDATE SET terminal_at=EXCLUDED.terminal_at, archived_at=EXCLUDED.archived_at,
                            input_sha256=EXCLUDED.input_sha256,intent_payload_digests=EXCLUDED.intent_payload_digests
                        WHERE ns_serial_saga_retention.archived_at IS NULL
                    """.trimIndent(), mapOf("snapshot" to proof.snapshot))
                    continue
                }
                if (part == pending) {
                    val gate = checkNotNull(serialCapacityGate())
                    for (row in fetchAll("SELECT scope,invocation_id,lane FROM $records ORDER BY invocation_id COLLATE \"C\"",
                            mapOf("snapshot" to proof.snapshot))) {
                        check(row.string("scope") == plan.capacityPool)
                        gate.reservePending(row.string("invocation_id"), RecoveryQueueLane.valueOf(row.string("lane")))
                    }
                    continue
                }
                execute("""
                    INSERT INTO ${part.table} SELECT * FROM $records
                """.trimIndent(), mapOf("snapshot" to proof.snapshot))
            }
            // Every imported row must be visible in the scoped re-export; no extras or silent merges.
            if (!completeManagement(plan)) throw CommandEvidenceUnavailable()
            check(businessReady(plan) && capacityReady(plan) && !hasNonSerialStarts(plan) &&
                snapshot(plan, parts) == proof.snapshot) {
                "Serial Saga transfer does not round-trip in the reserved scope"
            }
            // Verify the original snapshot, but never activate a lease issued on the source clock.
            // Keep attempt and due time intact so a claimed invocation remains query-only.
            execute("""
                UPDATE ns_serial_saga_intent i SET lease_until_ms=NULL,
                    due_ms=CASE WHEN to_jsonb(i)->>'drain_result_json' IS NOT NULL THEN 0 ELSE i.due_ms END
                FROM ($starts) b WHERE i.saga_id=b.saga_id
                  AND (i.lease_until_ms IS NOT NULL OR to_jsonb(i)->>'drain_result_json' IS NOT NULL)
            """.trimIndent(), plan.scope.serialArgs)
            val row = fetchAll("""
                UPDATE ns_serial_saga_cutover SET phase='ACTIVE',receipt_id=gen_random_uuid(),
                    source_receipt_id=CAST(:retirement AS uuid),digest=:digest
                WHERE $SERIAL_SCOPE RETURNING receipt_id::text AS id
            """.trimIndent(), plan.scope.serialArgs + mapOf("retirement" to proof.receiptId, "digest" to proof.digest)).single()
            if (evidence.isNotEmpty()) check(execute("""
                UPDATE ns_serial_saga_cutover SET dependency_evidence=CAST(:evidence AS jsonb)
                WHERE $SERIAL_SCOPE AND phase='ACTIVE'
            """.trimIndent(), plan.scope.serialArgs + ("evidence" to Json.encodeToString(evidence))) == 1L)
            if (timerEvidence.isNotEmpty()) check(execute("""
                UPDATE ns_serial_saga_cutover SET timer_dependency_evidence=CAST(:evidence AS jsonb)
                WHERE $SERIAL_SCOPE AND phase='ACTIVE'
            """.trimIndent(), plan.scope.serialArgs + ("evidence" to Json.encodeToString(timerEvidence))) == 1L)
            val expected = SerialSagaActivation(plan, row.string("id"), proof.receiptId, proof.digest, evidence, timerEvidence)
            // Flush deferred writes before the last comparison. Only the two clock-local
            // changes above may differ from the authenticated source image.
            flushSagaWrites()
            // The exported image excludes local policy, pool bindings and worker permits.
            // Deferred cutover triggers run after the initial admission checks.
            check(readSerialActivation(plan) == expected && pinnedRetention(plan) == standby.retentionEnabled &&
                serialSagaPoolMatches(plan.scope, plan.capacityPool) == true && capacityReady(plan)) {
                "Serial Saga activation evidence changed during import"
            }
            check(snapshot(plan, parts) == activatedSnapshot(proof.snapshot)) {
                "Serial Saga data changed after transfer verification"
            }
            expected
        }
    }

    private suspend fun matchesDependencyGroup(plan: SerialSagaMigrationPlan, dependencies: List<MigrationGroupMember>): Boolean {
        val group = plan.dependencyGroup ?: return true
        return MultiResourceMigration(db, dependencies).groupDigest() == group
    }

    private suspend fun pin(plan: SerialSagaMigrationPlan, expected: SerialSagaMigrationEndpoint,
        initial: String, committed: String): Boolean {
        if (plan.businessTables != registered) return false
        if (plan.dependencyGroup != null) {
            boundary(expected)
            if (!matchesDependencyGroup(plan, plan.dependencies)) return false
        }
        return maintenance(plan, expected) {
            val row = serialSagaCutover(plan.scope)
            if (row != null) {
                if (row.string("plan") != canonical(plan) || row.long("writer_epoch") != endpoint.epoch)
                    return@maintenance false
                return@maintenance when (row.string("phase")) {
                    committed -> if (committed == "ACTIVE") readSerialActivation(plan) != null else readRetirement(plan) != null
                    "DRAINING" -> initial == "SOURCE"
                    initial -> row.boolean("retention_enabled") == retentionInstalled()
                    else -> false
                }
            }
            if (initial == "STANDBY" && !emptyTarget(plan)) return@maintenance false
            if (!businessReady(plan)) return@maintenance false
            if (serialSagaPoolMatches(plan.scope, plan.capacityPool, bind = true) != true) return@maintenance false
            execute("""
                INSERT INTO ns_serial_saga_cutover(namespace,tenant,caller_scope,plan,writer_epoch,phase,retention_enabled)
                VALUES(:ns,:tenant,:caller,:plan,:epoch,:phase,:retention)
            """.trimIndent(), plan.scope.serialArgs + mapOf("plan" to canonical(plan), "epoch" to endpoint.epoch,
                "phase" to initial, "retention" to retentionInstalled())) == 1L
        }
    }

    private suspend fun DbContext.reserved(plan: SerialSagaMigrationPlan): SerialSagaReservation? {
        val row = serialSagaCutover(plan.scope) ?: return null
        if (row.string("plan") != canonical(plan) || row.long("writer_epoch") != endpoint.epoch ||
            row.string("phase") != "STANDBY") return null
        val enabled = row.boolean("retention_enabled")
        return SerialSagaReservation(plan, enabled, hasCommandKind(), hasSerialCancelBinding()).takeIf {
            enabled == retentionInstalled() && plan.businessTables == registered && businessReady(plan)
        }
    }

    private suspend fun DbContext.pinnedRetention(plan: SerialSagaMigrationPlan): Boolean? =
        serialSagaCutover(plan.scope)?.boolean("retention_enabled")?.takeIf { it == retentionInstalled() }

    private suspend fun DbContext.phase(plan: SerialSagaMigrationPlan, expected: String): Boolean =
        serialSagaCutover(plan.scope)?.let { it.string("plan") == canonical(plan) &&
            it.long("writer_epoch") == endpoint.epoch && it.string("phase") == expected } == true

    private suspend fun DbContext.readRetirement(plan: SerialSagaMigrationPlan): SerialSagaRetirement? = fetchAll("""
        SELECT receipt_id::text AS receipt,digest,snapshot FROM ns_serial_saga_cutover
        WHERE $SERIAL_SCOPE AND plan=:plan AND writer_epoch=:epoch AND phase='RETIRED'
    """.trimIndent(), plan.scope.serialArgs + mapOf("plan" to canonical(plan), "epoch" to endpoint.epoch))
        .singleOrNull()?.let {
            val proof = SerialSagaRetirement(plan, it.string("receipt"), it.string("digest"), it.string("snapshot"))
            check(transferDigest(plan, proof.receiptId, proof.snapshot) == proof.digest) {
                "Serial Saga retirement snapshot no longer matches its pinned plan and receipt"
            }
            proof
        }

    private suspend fun <T> maintenance(plan: SerialSagaMigrationPlan, expected: SerialSagaMigrationEndpoint,
        work: suspend DbContext.() -> T): T {
        boundary(expected)
        require(plan.capacityPool == capacity?.poolKey) { "Serial Saga migration capacity configuration does not match the plan" }
        return writeDb.transaction {
            if (capacity == null) execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitSerialSagaWaits(5000, 10000)
            execute("SET LOCAL TIME ZONE 'UTC'")
            check(serialSagaScopeLock(plan.scope, exclusive = true)) { "Serial Saga migration requires Saga V013" }
            work().also { flushSagaWrites() }
        }
    }

    private suspend fun boundary(expected: SerialSagaMigrationEndpoint) {
        db.requireStandaloneSaga()
        check(endpoint == expected) { "Wrong Serial Saga migration endpoint" }
    }

    private suspend fun <T> readBoundary(expected: SerialSagaMigrationEndpoint, read: suspend DbContext.() -> T): T {
        boundary(expected)
        return db.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitSerialSagaWaits(5000, 5000)
            requireSerialSagaLiveRestoreBoundary()
            read()
        }
    }

    // The plan and the proof use canonical names, not deployment-specific FK order.
    // Each registered table is imported in one statement; only immediate inter-table
    // constraints need ordering. Never disable a constraint to break a cycle.
    private suspend fun DbContext.businessInsertOrder(): List<Part>? {
        if (registered.size < 2) return businessParts
        val parents = fetchAll("""
            WITH registered AS (
                SELECT name,to_regclass(format('public.%I',name)) AS relation
                FROM jsonb_array_elements_text(CAST(CAST(:names AS text) AS jsonb)) AS names(name)
            )
            SELECT DISTINCT c.name AS child,p.name AS parent FROM pg_constraint f
            JOIN registered c ON c.relation=f.conrelid
            JOIN registered p ON p.relation=f.confrelid
            WHERE f.contype='f' AND NOT f.condeferred AND f.conrelid<>f.confrelid
        """.trimIndent(), mapOf("names" to Json.encodeToString(registered)))
            .groupBy({ it.string("child") }, { it.string("parent") })
        val remaining = registered.zip(businessParts).toMap().toMutableMap()
        val ordered = mutableListOf<Part>()
        while (remaining.isNotEmpty()) {
            val ready = remaining.keys.firstOrNull { name ->
                parents[name].orEmpty().none { it in remaining }
            } ?: return null
            ordered.add(checkNotNull(remaining.remove(ready)))
        }
        return ordered
    }

    private suspend fun DbContext.businessReady(plan: SerialSagaMigrationPlan): Boolean {
        if (!serialBusinessSchemaReady(registered)) return false
        for (part in businessParts) {
            if (hasRows("""
                SELECT 1 FROM ($starts) s WHERE NOT EXISTS
                    (SELECT 1 FROM ${part.table} e WHERE e.saga_id=s.saga_id)
            """.trimIndent(), plan)) return false
        }
        return endpoint != plan.target || businessInsertOrder() != null
    }

    private suspend fun DbContext.emptyTarget(plan: SerialSagaMigrationPlan): Boolean {
        if (hasRows("SELECT 1 FROM ns_saga_start WHERE $SERIAL_SCOPE", plan) ||
            hasRows("SELECT 1 FROM ns_serial_saga_command_scope WHERE $SERIAL_SCOPE", plan)) return false
        return fetchAll("""
            SELECT 1 FROM nd_management_command
            WHERE scope IN (SELECT jsonb_object_keys(CAST(CAST(:domains AS text) AS jsonb))) LIMIT 1
        """.trimIndent(), mapOf("domains" to Json.encodeToString(legacyKinds(plan)))).isEmpty()
    }

    private suspend fun DbContext.hasNonSerialStarts(plan: SerialSagaMigrationPlan) = hasRows("""
        SELECT 1 FROM ($starts) b LEFT JOIN ns_serial_saga s USING(saga_id)
        WHERE s.saga_id IS NULL OR (${serialInputIntact(retentionInstalled())}) IS NOT TRUE
    """.trimIndent(), plan)

    private suspend fun DbContext.retentionInstalled(): Boolean = serialRetentionInstalled()

    private suspend fun DbContext.capacityReady(plan: SerialSagaMigrationPlan, retired: Boolean = false): Boolean {
        val installed = fetchAll("SELECT to_regclass('ns_serial_saga_pending_capacity') IS NOT NULL AS installed")
            .single().boolean("installed")
        if (!installed) return capacity == null
        if (hasRows("""
            SELECT 1 FROM ns_serial_saga_worker_capacity w JOIN ns_serial_saga_intent i USING(invocation_id)
            JOIN ($starts) b USING(saga_id) WHERE w.lease_until_ms>floor(extract(epoch FROM clock_timestamp())*1000)::bigint
        """.trimIndent(), plan)) return false
        // Worker permits are not exported. After retirement the source must also hold no pending slots.
        if (capacity == null || retired) return !hasRows(pending.rows, plan)
        return fetchAll("""
            WITH wanted AS (
                SELECT i.invocation_id, CASE WHEN i.direction='COMPENSATION' THEN 'COMPENSATION'
                    WHEN i.ordinal=0 THEN 'NORMAL' ELSE 'RESULT' END AS lane
                FROM ns_serial_saga s JOIN ($starts) b USING(saga_id)
                JOIN ns_serial_saga_intent i ON i.invocation_id=s.current_invocation
                WHERE s.state IN ('WAITING','COMPENSATING') AND i.attempt=0 AND i.result_json IS NULL AND NOT i.abandoned
            ), actual AS (${pending.rows})
            SELECT 1 FROM wanted w FULL JOIN actual a USING(invocation_id)
            WHERE w.invocation_id IS NULL OR a.invocation_id IS NULL OR a.scope<>:pool OR a.lane<>w.lane
            LIMIT 1
        """.trimIndent(), plan.scope.serialArgs + ("pool" to checkNotNull(plan.capacityPool))).isEmpty()
    }

    private suspend fun DbContext.hasLiveLease(plan: SerialSagaMigrationPlan) = hasRows("""
        SELECT 1 FROM ns_serial_saga_intent i JOIN ($starts) b USING (saga_id)
        WHERE i.lease_until_ms > floor(extract(epoch FROM clock_timestamp())*1000)::bigint
    """.trimIndent(), plan)

    private suspend fun DbContext.hasRows(sql: String, plan: SerialSagaMigrationPlan) =
        fetchAll("$sql LIMIT 1", plan.scope.serialArgs).isNotEmpty()

    private suspend fun DbContext.registerLegacyScopes(plan: SerialSagaMigrationPlan) {
        val typed = hasCommandKind()
        val columns = if (typed) ",command_kind" else ""
        val values = if (typed) ",value" else ""
        val conflict = if (typed) "DO UPDATE SET command_kind=EXCLUDED.command_kind WHERE ns_serial_saga_command_scope.command_kind IS NULL"
            else "DO NOTHING"
        execute("""
            INSERT INTO ns_serial_saga_command_scope(namespace,tenant,caller_scope,command_scope$columns)
            SELECT :ns,:tenant,:caller,key$values FROM jsonb_each_text(CAST(CAST(:domains AS text) AS jsonb))
            ON CONFLICT (namespace,tenant,caller_scope,command_scope) $conflict
        """.trimIndent(), plan.scope.serialArgs + ("domains" to Json.encodeToString(legacyKinds(plan))))
    }

    @OptIn(neton.core.annotations.InternalNetonApi::class)
    private suspend fun DbContext.completeManagement(plan: SerialSagaMigrationPlan, requireBindings: Boolean = false): Boolean {
        if (hasRows("""
            SELECT 1 FROM ($commands) c LEFT JOIN nd_management_audit a USING (receipt_id)
            WHERE ${neton.durable.managementEvidenceSql()} IS NOT TRUE
        """.trimIndent(), plan) || hasRows("""
            SELECT 1 FROM ns_serial_saga_recovery_evidence e JOIN ($starts) b USING (saga_id)
            WHERE NOT EXISTS (SELECT 1 FROM ($commands) c WHERE c.receipt_id=e.receipt_id AND c.outcome='APPLIED')
        """.trimIndent(), plan)) return false

        val domains = legacyKinds(plan)
        val rows = fetchAll("""
            SELECT c.receipt_id::text AS receipt,c.command_id,c.outcome,c.digest,c.scope,
                to_jsonb(m)->>'command_kind' AS kind,${recoveryColumns(retentionInstalled())}
            FROM ($commands) c $RECOVERY_JOINS
            JOIN ($registry) m ON m.command_scope=c.scope
            WHERE e.receipt_id IS NOT NULL OR c.outcome='APPLIED'
        """.trimIndent(), plan.scope.serialArgs)
        // Reconstruct the original Kotlin wire format, not a reordered jsonb representation.
        val archives = mutableListOf<List<String>>()
        val cancellations = mutableListOf<String>()
        val requests = rows.mapNotNull { row ->
            val declared = domains[row.string("scope")]?.name
            val kind = row.stringOrNull("kind") ?: declared ?: return false
            if (declared != null && declared != kind) return false
            if (kind == SerialCommandKind.RECOVERY.name) listOf(row.string("digest"), row.recoveryRequest())
            else {
                if (row.stringOrNull("evidence_id") != null) return false
                if (kind == SerialCommandKind.CANCEL.name) cancellations.add(row.string("receipt"))
                if (kind == SerialCommandKind.ARCHIVE.name) {
                    if (declared != kind) return false
                    archives.add(listOf(Json.encodeToString(row.string("command_id")), row.string("digest")))
                }
                null
            }
        }
        if (!completeArchives(plan, archives)) return false
        if (!completeCancellations(plan, cancellations, requireBindings)) return false
        if (requests.isEmpty()) return true
        return fetchAll("""
            SELECT 1 FROM jsonb_array_elements(CAST(CAST(:requests AS text) AS jsonb)) AS r(pair)
            WHERE (pair->>0) <> encode(sha256(convert_to(pair->>1,'UTF8')),'hex') LIMIT 1
        """.trimIndent(), mapOf("requests" to Json.encodeToString(requests))).isEmpty()
    }

    private suspend fun DbContext.completeCancellations(plan: SerialSagaMigrationPlan, ids: List<String>,
        requireBindings: Boolean): Boolean {
        if (!hasSerialCancelBinding()) return !requireBindings || ids.isEmpty()
        // A bijection: neither an orphan receipt nor an orphan stopped checkpoint can migrate.
        return fetchAll("""
            WITH stopped AS (
                SELECT s.* FROM ns_serial_saga s JOIN ($starts) b USING(saga_id)
                WHERE s.stop_reason='CANCELLED' OR s.cancel_binding IS NOT NULL
            ), matched AS (
                SELECT s.saga_id,c.receipt_id FROM stopped s JOIN nd_management_command c
                  ON s.cancel_binding->>'receiptId'=c.receipt_id::text
                WHERE c.receipt_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(CAST(:ids AS text) AS jsonb)))
                  AND s.stop_reason='CANCELLED' AND s.revision>0 AND s.cancel_binding=$SERIAL_CANCEL_BINDING
            )
            SELECT count(*)=(SELECT count(*) FROM stopped) AND count(DISTINCT receipt_id)=:size AS intact
            FROM matched
        """.trimIndent(), plan.scope.serialArgs + mapOf("ids" to Json.encodeToString(ids), "size" to ids.size))
            .single().boolean("intact")
    }

    // A valid redaction and a valid audit considered separately do not prove that the
    // original command still addresses this revision. Check both directions in one query.
    private suspend fun DbContext.completeArchives(plan: SerialSagaMigrationPlan, archives: List<List<String>>): Boolean {
        if (!retentionInstalled()) return archives.isEmpty()
        return fetchAll("""
            WITH archived AS (
                SELECT s.saga_id,s.revision,s.state FROM ($starts) b JOIN ns_serial_saga s USING(saga_id)
                JOIN ns_serial_saga_retention r USING(saga_id) WHERE r.archived_at IS NOT NULL
            ), decisions AS (
                SELECT pair->>0 AS quoted,pair->>1 AS digest,n
                FROM jsonb_array_elements(CAST(CAST(:archives AS text) AS jsonb)) WITH ORDINALITY AS x(pair,n)
            ), matches AS (
                SELECT s.saga_id,c.n FROM archived s JOIN decisions c
                    ON ${archiveCommandDigestSql("c.quoted")}=c.digest
                WHERE s.revision>0 AND s.state IN ('SUCCEEDED','COMPENSATED')
            )
            SELECT count(*)=count(DISTINCT saga_id) AND count(*)=count(DISTINCT n)
                AND count(*)=(SELECT count(*) FROM archived)
                AND count(*)=(SELECT count(*) FROM decisions) AS complete FROM matches
        """.trimIndent(), plan.scope.serialArgs + ("archives" to Json.encodeToString(archives))).single().boolean("complete")
    }

    private suspend fun DbContext.snapshot(plan: SerialSagaMigrationPlan, parts: List<Part>): String {
        val count = parts.joinToString(" + ") { "(SELECT count(*) FROM (${it.rows}) r)" }
        require(fetchAll("SELECT $count AS n", plan.scope.serialArgs).single().long("n") <= MAX_ROWS) {
            "Serial Saga migration exceeds row bound"
        }
        val fields = parts.joinToString(",") {
            "'${it.key}',COALESCE((SELECT jsonb_agg(${it.record} ORDER BY ${it.order}) FROM (${it.rows}) r),'[]'::jsonb)"
        }
        val row = fetchAll("""
            SELECT CASE WHEN octet_length(body)<=$MAX_BYTES THEN body END AS snapshot
            FROM (SELECT jsonb_build_object($fields)::text AS body) snapshot
        """.trimIndent(), plan.scope.serialArgs).single()
        return requireNotNull(row.stringOrNull("snapshot")) { "Serial Saga migration exceeds byte bound" }
    }

    private suspend fun DbContext.activatedSnapshot(source: String): String = fetchAll("""
        SELECT jsonb_set(body, '{intents}', COALESCE((
            SELECT jsonb_agg(item || jsonb_build_object('lease_until_ms', NULL) ||
                CASE WHEN item->>'drain_result_json' IS NOT NULL THEN jsonb_build_object('due_ms', 0)
                     ELSE '{}'::jsonb END ORDER BY ord)
            FROM jsonb_array_elements(body->'intents') WITH ORDINALITY AS intents(item, ord)
        ), '[]'::jsonb))::text AS expected
        FROM (SELECT CAST(CAST(:source AS text) AS jsonb) AS body) proof
    """.trimIndent(), mapOf("source" to source)).single().string("expected")

    private suspend fun DbContext.transferDigest(plan: SerialSagaMigrationPlan, receipt: String, snapshot: String) =
        serialSagaDigest("neton-serial-saga-move-v1:${canonical(plan)}:$receipt:$snapshot")

    private fun canonical(plan: SerialSagaMigrationPlan) = Json.encodeToString(plan)

    private fun snapshotParts(plan: SerialSagaMigrationPlan, retentionEnabled: Boolean) =
        parts + businessParts + listOfNotNull(retention.takeIf { retentionEnabled }, pending.takeIf { plan.capacityPool != null })

    private companion object {
        const val MAX_ROWS = 4096
        const val MAX_BYTES = 2_000_000
        const val starts = "SELECT * FROM ns_saga_start WHERE $SERIAL_SCOPE"
        const val registry = "SELECT * FROM ns_serial_saga_command_scope WHERE $SERIAL_SCOPE"
        const val commands = "SELECT c.* FROM nd_management_command c JOIN ($registry) b ON b.command_scope=c.scope"
        val parts = listOf(
            Part("starts", "ns_saga_start", starts, "r.saga_id"),
            Part("checkpoints", "ns_serial_saga", "SELECT s.* FROM ns_serial_saga s JOIN ($starts) b USING (saga_id)",
                "r.saga_id", """
                    (CASE WHEN to_jsonb(r)->>'trace_id' IS NULL
                    THEN to_jsonb(r)-ARRAY['trace_id','start_span_id'] ELSE to_jsonb(r) END)
                    - CASE WHEN to_jsonb(r)->>'cancel_binding' IS NULL THEN ARRAY['cancel_binding'] ELSE ARRAY[]::text[] END
                """.trimIndent()),
            Part("intents", "ns_serial_saga_intent", "SELECT i.* FROM ns_serial_saga_intent i JOIN ($starts) b USING (saga_id)",
                "r.invocation_id COLLATE \"C\"", """
                    CASE WHEN to_jsonb(r)->>'drain_result_json' IS NULL
                    THEN to_jsonb(r)-'drain_result_json' ELSE to_jsonb(r) END
                """.trimIndent()),
            Part("commandScopes", "ns_serial_saga_command_scope", registry, "r.command_scope COLLATE \"C\"",
                "jsonb_strip_nulls(to_jsonb(r))"),
            Part("commands", "nd_management_command", commands, "r.receipt_id"),
            Part("audit", "nd_management_audit", "SELECT a.* FROM nd_management_audit a JOIN ($commands) c USING (receipt_id)", "r.receipt_id"),
            Part("evidence", "ns_serial_saga_recovery_evidence",
                "SELECT e.* FROM ns_serial_saga_recovery_evidence e JOIN ($starts) b USING (saga_id)", "r.receipt_id"),
        )
        val retention = Part("retention", "ns_serial_saga_retention",
            "SELECT r.* FROM ns_serial_saga_retention r JOIN ($starts) b USING (saga_id)", "r.saga_id")
        val pending = Part("pending", "ns_serial_saga_pending_capacity", """
            SELECT p.* FROM ns_serial_saga_pending_capacity p JOIN ns_serial_saga_intent i USING(invocation_id)
            JOIN ($starts) b USING(saga_id)
        """.trimIndent(), "r.invocation_id COLLATE \"C\",r.scope COLLATE \"C\"")
    }
}

private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val hash = Regex("[0-9a-f]{64}")

private fun matchesDependency(member: MigrationGroupMember, evidence: MigrationActivationReceipt, group: String?): Boolean =
    evidence.plan == member.plan && evidence.manifestVersion == member.manifestVersion &&
        evidence.manifestDigest == member.manifestDigest && uuid.matches(evidence.receiptId) &&
        uuid.matches(evidence.retirementId) && evidence.activationGroup == group

// Replay must prove the same ordered roster as first activation, including ungrouped members.
private fun SerialSagaActivation.matchesPlan(): Boolean {
    val ids = mutableSetOf<String>()
    fun unique(id: String) = uuid.matches(id) && ids.add(id)
    if (!unique(receiptId) || !unique(retirementId) || !hash.matches(digest) ||
        dependencyEvidence.size != plan.dependencies.size || timerDependencyEvidence.size != plan.timerDependencies.size)
        return false
    for ((index, receipt) in dependencyEvidence.withIndex()) {
        if (!matchesDependency(plan.dependencies[index], receipt, plan.dependencyGroup) ||
            !unique(receipt.receiptId) || !unique(receipt.retirementId)) return false
    }
    for ((index, receipt) in timerDependencyEvidence.withIndex()) {
        if (receipt.move != plan.timerDependencies[index] || !hash.matches(receipt.digest) ||
            !unique(receipt.receiptId) || !unique(receipt.retirementId)) return false
    }
    return true
}

internal suspend fun DbContext.readSerialActivation(plan: SerialSagaMigrationPlan): SerialSagaActivation? {
    if (!serialBusinessSchemaReady(plan.businessTables)) return null
    val row = fetchAll("""
        SELECT receipt_id::text AS receipt,source_receipt_id::text AS source_receipt,digest,
            to_jsonb(c)->>'dependency_evidence' AS evidence,to_jsonb(c)->>'timer_dependency_evidence' AS timer_evidence
        FROM ns_serial_saga_cutover c
        WHERE $SERIAL_SCOPE AND plan=:plan AND writer_epoch=:epoch AND phase='ACTIVE'
    """.trimIndent(), plan.scope.serialArgs + mapOf("plan" to Json.encodeToString(plan), "epoch" to plan.target.epoch))
        .singleOrNull() ?: return null
    return row.checkedActivation(plan)
}

private fun Row.checkedActivation(plan: SerialSagaMigrationPlan): SerialSagaActivation {
    val evidence = stringOrNull("evidence")?.let { Json.decodeFromString<List<MigrationActivationReceipt>>(it) }
    val timers = stringOrNull("timer_evidence")?.let { Json.decodeFromString<List<TimerActivationReceipt>>(it) }
    val activation = SerialSagaActivation(plan, string("receipt"), string("source_receipt"),
        string("digest"), evidence.orEmpty(), timers.orEmpty())
    check(activation.matchesPlan()) { "Incomplete or inconsistent Serial Saga activation evidence" }
    return activation
}

internal fun Row.requireActiveRoster(scope: SagaStartScope) {
    if (string("phase") != "ACTIVE") return
    try {
        val plan = Json.decodeFromString<SerialSagaMigrationPlan>(string("plan"))
        check(plan.scope == scope && plan.target.epoch == long("writer_epoch"))
        checkedActivation(plan)
    } catch (_: IllegalArgumentException) {
        throw SerialSagaWriterFenced()
    } catch (_: IllegalStateException) {
        throw SerialSagaWriterFenced()
    }
}

// A surviving row alone does not prove that the application still owns a
// durable one-to-one binding. Check the entire registered set in one snapshot.
internal suspend fun DbContext.serialBusinessSchemaReady(names: List<String>): Boolean {
    if (names.isEmpty()) return true
    return fetchAll("""
        SELECT count(DISTINCT t.oid) AS ready
        FROM jsonb_array_elements_text(CAST(CAST(:names AS text) AS jsonb)) AS tables(name)
        JOIN pg_catalog.pg_class t ON t.oid=to_regclass(format('public.%I',tables.name))
        JOIN pg_catalog.pg_attribute a ON a.attrelid=t.oid AND a.attname='saga_id'
        JOIN pg_catalog.pg_constraint p ON p.conrelid=t.oid AND p.contype='p' AND p.conkey=ARRAY[a.attnum]
        JOIN pg_catalog.pg_constraint f ON f.conrelid=t.oid AND f.contype='f' AND f.conkey=p.conkey
        JOIN pg_catalog.pg_attribute b ON b.attrelid=f.confrelid AND f.confkey=ARRAY[b.attnum]
        WHERE t.relpersistence='p' AND b.attrelid='ns_saga_start'::regclass AND b.attname='saga_id'
          AND f.convalidated AND coalesce((to_jsonb(f)->>'conenforced')::boolean,true)
    """.trimIndent(), mapOf("names" to Json.encodeToString(names))).single().long("ready") == names.size.toLong()
}

// Correlated with the scoped start row b, never with a caller-supplied table name.
internal fun serialBusinessPredicate(names: List<String>): String {
    validateBusinessTables(names)
    return names.joinToString("") {
        " AND (SELECT count(*) FROM public.\"$it\" e WHERE e.saga_id=b.saga_id)=1"
    }
}

internal fun validateBusinessTables(names: List<String>) {
    require(names.size <= 8 && names == names.distinct().sorted())
    require(names.all { name ->
        name.matches(Regex("[a-z][a-z0-9_]{0,62}")) &&
            !name.startsWith("ns_") && !name.startsWith("nd_") && !name.startsWith("pg_")
    })
}

// Hash the exact same Kotlin inputs as live commands, without one database call per legacy name.
internal suspend fun DbContext.legacyKinds(plan: SerialSagaMigrationPlan): Map<String, SerialCommandKind> {
    val archive = serialSagaArchiveScope(plan.scope) to SerialCommandKind.ARCHIVE
    if (plan.legacyCommandScopes.isEmpty()) return mapOf(archive)
    val inputs = buildMap {
        for (name in plan.legacyCommandScopes) {
            put(commandDomainInput(plan.scope, "cancel", name), SerialCommandKind.CANCEL)
            put(commandDomainInput(plan.scope, "recovery", name), SerialCommandKind.RECOVERY)
        }
    }
    val rows = fetchAll("""
        SELECT encode(sha256(convert_to(key,'UTF8')),'hex') AS hash,value AS kind
        FROM jsonb_each_text(CAST(CAST(:inputs AS text) AS jsonb))
    """.trimIndent(), mapOf("inputs" to Json.encodeToString(inputs)))
    return rows.associate { it.string("hash") to SerialCommandKind.valueOf(it.string("kind")) } + archive
}

private data class Part(val key: String, val table: String, val rows: String, val order: String,
    val record: String = "to_jsonb(r)")

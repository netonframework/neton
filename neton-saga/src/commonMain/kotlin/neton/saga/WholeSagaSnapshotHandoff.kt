package neton.saga

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext

data class SagaCompensationMember(val commandId: String, val maxAttempts: Int)

/** Only accept a transfer read from the plan's configured source writer. Target names must identify an incarnation. */
@Serializable
data class SagaSnapshotTransfer(val id: String, val plan: String, val source: String, val target: String, val payload: String)

/**
 * One-way handoff of a fixed set of compensation commands and their application checkpoint.
 * The source freezes and the target activates in separate local transactions. Callbacks must use the
 * supplied DbContext, never external I/O. The application must serialize all its snapshot writers
 * with [retire]'s checkpoint lock and fence them after retirement.
 */
class WholeSagaSnapshotHandoff<T : Any>(
    private val db: DbContext, private val codec: KSerializer<T>, private val schemaVersion: Int,
) {
    private val store = CompensationStore(db)

    init { require(schemaVersion > 0) }

    /** Register all (and only) members when their immutable outbox intents are created. No append or replace. */
    suspend fun register(sagaId: String, members: List<SagaCompensationMember>) {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        require(validId(sagaId) && validMembers(members.map { it.commandId }) && members.all { it.maxAttempts > 0 })
        val expected = members.sortedBy { it.commandId }
        val keys = mapOf("id" to sagaId)
        db.joinSagaMutation({
            check(execute("INSERT INTO ns_saga_snapshot(saga_id) VALUES(:id)", keys) == 1L)
            for (member in expected) {
                store.insertMember(member.commandId, member.maxAttempts)
                link(sagaId, member.commandId)
            }
        }) {
            val stored = fetchAll("""
                SELECT c.id,c.max_attempts,c.generation,c.state,c.lease_until IS NULL AS unleased,c.retired
                FROM ns_saga_snapshot s JOIN ns_saga_compensation_member m USING (saga_id)
                JOIN ns_compensation c ON c.id=m.command_id
                WHERE s.saga_id=:id AND s.phase='OWNED'
            """.trimIndent(), keys).map {
                check(it.int("generation") == 0 && it.string("state") == "READY" &&
                    it.boolean("unleased") && !it.boolean("retired"))
                SagaCompensationMember(it.string("id"), it.int("max_attempts"))
            }
            check(stored.sortedBy { it.commandId } == expected)
        }
    }

    /** After acquiring the application checkpoint lock in this transaction, call before mutating it. */
    suspend fun isRetired(sagaId: String): Boolean {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        return db.fetchAll("SELECT 1 FROM ns_saga_snapshot WHERE saga_id=:id AND phase='RETIRED'",
            mapOf("id" to sagaId)).isNotEmpty()
    }

    /** Call under the application checkpoint lock before deciding a new command or authorizing a forward send. */
    suspend fun acceptsNewCommands(sagaId: String): Boolean {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        return db.fetchAll("SELECT 1 FROM ns_saga_snapshot WHERE saga_id=:id AND phase IN ('DRAINING','RETIRED')",
            mapOf("id" to sagaId)).isEmpty()
    }

    /**
     * Publish a shared deadline under every member lock. Until all live leases drain, no proof exists.
     * [lockCheckpoint] locks the application checkpoint after those member locks and checks eligibility.
     * An ineligible checkpoint must be left unchanged; after capture starts any failure must roll back.
     */
    suspend fun retire(plan: SagaHandoffPlan, lockCheckpoint: suspend DbContext.() -> Boolean,
        onAttention: suspend DbContext.(String) -> Unit, capture: suspend DbContext.() -> T): SagaSnapshotTransfer? {
        check(!db.inTransaction() && validId(plan.id))
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val args = plan.args()
            val row = fetchAll("SELECT phase,plan,source,target,payload,deadline::text AS cutoff FROM ns_saga_snapshot WHERE saga_id=:id FOR UPDATE",
                mapOf("id" to plan.id)).singleOrNull() ?: return@transaction null
            val phase = row.string("phase")
            if (phase == "ACTIVE") return@transaction null
            if (phase != "OWNED" && (row.string("plan") != plan.plan || row.string("source") != plan.source ||
                    row.string("target") != plan.target)) return@transaction null
            if (phase == "RETIRED") return@transaction verifiedRetirement(plan.proof(row.string("payload")))
            val ids = memberIds(plan.id)
            check(validMembers(ids))
            store.lockMembers(ids)
            val cutoff = if (phase == "OWNED") {
                if (!lockCheckpoint()) return@transaction null
                fetchAll("""
                    WITH proposed AS (SELECT clock_timestamp()+interval '30 seconds' AS cutoff)
                    UPDATE ns_saga_snapshot SET phase='DRAINING',plan=:plan,source=:source,target=:target,
                        deadline=proposed.cutoff FROM proposed WHERE saga_id=:id
                    RETURNING proposed.cutoff::text AS cutoff
                """.trimIndent(), args).single().string("cutoff")
            } else row.string("cutoff")
            val binding = args + ("cutoff" to cutoff)
            // Drain intent may commit on its own while a worker still owns a live claim.
            if (!store.membersDrained(ids)) {
                flushSagaWrites()
                check(fetchAll("""
                    SELECT 1 FROM ns_saga_snapshot WHERE saga_id=:id AND phase='DRAINING' AND plan=:plan
                      AND source=:source AND target=:target AND deadline=CAST(:cutoff AS timestamptz)
                """.trimIndent(), binding).size == 1)
                check(memberIds(plan.id) == ids)
                currentCoroutineContext().ensureActive()
                return@transaction null
            }
            if (phase == "DRAINING" && !lockCheckpoint()) return@transaction null
            val members = store.freezeMembers(ids, onAttention)
            val payload = Json.encodeToString(Wire(schemaVersion, members, Json.encodeToString(codec, capture())))
            require(bounded(payload)) { "Whole-Saga snapshot exceeds the transfer budget" }
            check(execute("UPDATE ns_saga_snapshot SET phase='RETIRED',payload=:payload WHERE saga_id=:id",
                mapOf("id" to plan.id, "payload" to payload)) == 1L)
            flushSagaWrites()
            check(fetchAll("""
                SELECT 1 FROM ns_saga_snapshot WHERE saga_id=:id AND phase='RETIRED' AND plan=:plan
                  AND source=:source AND target=:target AND payload=:payload AND deadline=CAST(:cutoff AS timestamptz)
            """.trimIndent(), binding + ("payload" to payload)).size == 1)
            verifyMembers(plan.id, members, retired = true)
            currentCoroutineContext().ensureActive()
            plan.proof(payload)
        }
    }

    suspend fun retirement(sagaId: String): SagaSnapshotTransfer? {
        check(!db.inTransaction())
        return db.transaction {
            execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val row = fetchAll("SELECT plan,source,target,payload FROM ns_saga_snapshot WHERE saga_id=:id AND phase='RETIRED'",
                mapOf("id" to sagaId)).singleOrNull() ?: return@transaction null
            verifiedRetirement(SagaSnapshotTransfer(sagaId, row.string("plan"), row.string("source"),
                row.string("target"), row.string("payload")))
        }
    }

    private suspend fun DbContext.verifiedRetirement(proof: SagaSnapshotTransfer): SagaSnapshotTransfer {
        check(bounded(proof.payload))
        val members = Json.decodeFromString<Wire>(proof.payload).members
        check(validMembers(members.map { it.id }) && members.all { it.valid() })
        verifyMembers(proof.id, members, retired = true)
        return proof
    }

    /** Verify the schema and application/member binding before opening the destination transaction. */
    suspend fun activate(plan: SagaHandoffPlan, trustedRetirement: suspend (SagaHandoffPlan) -> SagaSnapshotTransfer?,
        verify: suspend (T, List<String>) -> Boolean, apply: suspend DbContext.(T) -> Unit): String? =
        activateVerified(plan, trustedRetirement, verify, {}, apply)

    /** [verifyInstalled] checks local application evidence after deferred writes. No remote I/O or mutations. */
    suspend fun activateVerified(plan: SagaHandoffPlan, trustedRetirement: suspend (SagaHandoffPlan) -> SagaSnapshotTransfer?,
        verify: suspend (T, List<String>) -> Boolean, verifyInstalled: suspend DbContext.(T) -> Unit,
        apply: suspend DbContext.(T) -> Unit): String? {
        check(!db.inTransaction() && validId(plan.id))
        db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            activation(plan)
        }?.let { return it }
        val proof = withTimeoutOrNull(8_000) { trustedRetirement(plan) } ?: return null
        if (proof != plan.proof(proof.payload) || !bounded(proof.payload)) return null
        val (members, snapshot) = try {
            val wire = Json.decodeFromString<Wire>(proof.payload)
            if (wire.version != schemaVersion) return null
            wire.members to Json.decodeFromString(codec, wire.checkpoint)
        } catch (_: IllegalArgumentException) { return null }
        val ids = members.map { it.id }
        if (!validMembers(ids) || ids != ids.sorted() || !members.all { it.valid() } || !verify(snapshot, ids)) return null
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            execute("SAVEPOINT ns_snapshot_activation")
            val inserted = fetchAll("""
                INSERT INTO ns_saga_snapshot(saga_id,phase,plan,source,target,payload,activation_id)
                VALUES(:id,'ACTIVE',:plan,:source,:target,:payload,gen_random_uuid())
                ON CONFLICT DO NOTHING RETURNING activation_id::text AS activation
            """.trimIndent(), plan.args() + ("payload" to proof.payload)).singleOrNull()
            if (inserted == null) {
                // A losing INSERT can still run BEFORE triggers; never commit their effects.
                execute("ROLLBACK TO SAVEPOINT ns_snapshot_activation")
                return@transaction activation(plan, proof.payload)
            }
            for (member in members) {
                store.importMember(member)
                link(plan.id, member.id)
            }
            apply(snapshot)
            flushSagaWrites()
            verifyInstalled(snapshot)
            verifyMembers(plan.id, members, retired = false)
            check(activation(plan, proof.payload) == inserted.string("activation"))
            currentCoroutineContext().ensureActive()
            inserted.string("activation")
        }
    }

    private suspend fun DbContext.activation(plan: SagaHandoffPlan, payload: String? = null): String? =
        fetchAll("""
            SELECT activation_id::text AS activation,payload FROM ns_saga_snapshot
            WHERE saga_id=:id AND plan=:plan AND source=:source AND target=:target AND phase='ACTIVE'
        """.trimIndent(), plan.args()).singleOrNull()?.takeIf { payload == null || it.string("payload") == payload }
            ?.string("activation")

    private suspend fun DbContext.memberIds(sagaId: String) =
        fetchAll("SELECT command_id FROM ns_saga_compensation_member WHERE saga_id=:id",
            mapOf("id" to sagaId)).map { it.string("command_id") }.sorted()

    private suspend fun DbContext.verifyMembers(sagaId: String, members: List<FrozenCompensation>, retired: Boolean) {
        check(memberIds(sagaId) == members.map { it.id })
        for (member in members) store.verifyMember(member, retired)
    }

    private suspend fun DbContext.link(sagaId: String, commandId: String) {
        check(execute("INSERT INTO ns_saga_compensation_member(saga_id,command_id) VALUES(:saga,:command)",
            mapOf("saga" to sagaId, "command" to commandId)) == 1L)
    }

    private fun SagaHandoffPlan.args() = mapOf("id" to id, "plan" to plan, "source" to source, "target" to target)
    private fun SagaHandoffPlan.proof(payload: String) = SagaSnapshotTransfer(id, plan, source, target, payload)
    private fun validId(id: String) = id.isNotBlank() && id.length <= 256 && '\u0000' !in id
    private fun validMembers(ids: List<String>) = ids.size in 1..64 && ids.all(::validId) && ids.toSet().size == ids.size
    private fun bounded(payload: String) = payload.length <= 2_000_000 && payload.encodeToByteArray().size <= 2_000_000

    @Serializable
    private data class Wire(val version: Int, val members: List<FrozenCompensation>, val checkpoint: String)
}

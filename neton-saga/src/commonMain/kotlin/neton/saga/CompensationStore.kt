package neton.saga

import kotlinx.serialization.Serializable
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommittedDelivery
import neton.durable.DeliveryIdentity
import neton.durable.InboxScope
import neton.durable.transaction

sealed interface CompensationClaim {
    class Acquired internal constructor(val id: String, val generation: Int) : CompensationClaim
    enum class Unavailable : CompensationClaim { BUSY, HANDED_OFF, NEEDS_ATTENTION, BACKOFF, AT_CAPACITY, DRAINING, RETIRED }
}

enum class CompensationFinish { HANDED_OFF, RETRY_READY, NEEDS_ATTENTION, FENCED }
enum class CompensationRecovery { RESUMED, REPLAYED, CONFLICT, FORBIDDEN }
enum class CompensationResultAdmission { APPLY, EVIDENCE_ONLY, REJECT }

class CompensationBackoff(private val baseMillis: Int, private val capMillis: Int) {
    init { require(baseMillis > 0 && capMillis >= baseMillis) }

    // Equal jitter avoids a zero-delay retry while keeping the delay below the configured ceiling.
    fun delayMillis(attempt: Int, jitter: kotlin.random.Random = kotlin.random.Random.Default): Int {
        require(attempt > 0)
        val window = (baseMillis.toLong() shl (attempt - 1).coerceIn(0, 31)).coerceAtMost(capMillis.toLong())
        return jitter.nextLong((window + 1) / 2, window + 1).toInt()
    }
}

/**
 * PostgreSQL authority for a single durable compensation command. [id] parameters are stable,
 * scope-qualified command identities; the generation grants write authority, never a new wire identity.
 * Callbacks run inside the same database transaction and must not perform external I/O.
 */
class CompensationStore(private val db: DbContext) {
    private class FinishFenced : Exception()
    private class RecoveryRevoked : Exception()
    init { require(db.dialect is PostgresDialect) }

    /** Register in the transaction that enqueues the immutable compensation command. */
    suspend fun register(id: String, maxAttempts: Int) {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        require(id.isNotBlank() && maxAttempts > 0)
        db.joinSagaMutation({ insertMember(id, maxAttempts) }) {
            check(fetchAll("""
                SELECT 1 FROM ns_compensation WHERE id=:id AND max_attempts=:max
                  AND generation=0 AND state='READY' AND lease_until IS NULL AND NOT retired
            """.trimIndent(), mapOf("id" to id, "max" to maxAttempts)).size == 1)
        }
    }

    internal suspend fun insertMember(id: String, maxAttempts: Int) {
        check(db.execute("INSERT INTO ns_compensation(id,max_attempts) VALUES(:id,:max)",
            mapOf("id" to id, "max" to maxAttempts)) == 1L)
    }

    suspend fun claim(id: String, leaseMillis: Int, onAttention: suspend DbContext.() -> Unit): CompensationClaim {
        require(leaseMillis > 0)
        check(!db.inTransaction())
        return try { db.transaction {
            limitSerialSagaWaits(lockMillis = 3_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val capacity = admission()
            val row = lock(id)
            if (row.retired) return@transaction CompensationClaim.Unavailable.RETIRED
            if (draining(id)) return@transaction CompensationClaim.Unavailable.DRAINING
            when (row.state) {
                "HANDED_OFF" -> return@transaction CompensationClaim.Unavailable.HANDED_OFF
                "NEEDS_ATTENTION" -> return@transaction CompensationClaim.Unavailable.NEEDS_ATTENTION
                "LEASED" -> if (unexpired(id)) return@transaction CompensationClaim.Unavailable.BUSY
            }
            if (row.generation == row.max) {
                attention(id, row.generation, "LEASE_EXPIRED", onAttention)
                verifyWrite(id, row.copy(state = "NEEDS_ATTENTION", cutoff = null), "LEASE_EXPIRED")
                return@transaction CompensationClaim.Unavailable.NEEDS_ATTENTION
            }
            if (fetchAll("SELECT 1 FROM ns_compensation WHERE id=:id AND next_attempt_at > clock_timestamp()",
                    mapOf("id" to id)).isNotEmpty()) return@transaction CompensationClaim.Unavailable.BACKOFF
            if (fetchAll("SELECT count(*) AS n FROM ns_compensation WHERE state='LEASED' AND lease_until > clock_timestamp()")
                    .single().long("n") >= capacity) return@transaction CompensationClaim.Unavailable.AT_CAPACITY
            val cutoff = fetchAll("""
                UPDATE ns_compensation SET state='LEASED', generation=generation+1,
                    lease_until=clock_timestamp()+CAST(:ms AS bigint)*interval '1 millisecond' WHERE id=:id
                RETURNING extract(epoch FROM lease_until)::text AS cutoff
            """.trimIndent(), mapOf("id" to id, "ms" to leaseMillis)).single().string("cutoff")
            verifyWrite(id, row.copy(state = "LEASED", generation = row.generation + 1, cutoff = cutoff))
            if (!unexpired(id)) throw FinishFenced()
            CompensationClaim.Acquired(id, row.generation + 1)
        } } catch (_: FinishFenced) { CompensationClaim.Unavailable.BUSY }
    }

    suspend fun renew(claim: CompensationClaim.Acquired, leaseMillis: Int): Boolean {
        require(leaseMillis > 0)
        check(!db.inTransaction())
        return try { db.transaction {
            limitSerialSagaWaits(lockMillis = 3_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val row = lockForSettlement(claim.id, renewing = true)
            if (row.retired || draining(claim.id) || row.state != "LEASED" || row.generation != claim.generation) return@transaction false
            val cutoff = fetchAll("""
                UPDATE ns_compensation SET lease_until=GREATEST(lease_until,clock_timestamp()+CAST(:ms AS bigint)*interval '1 millisecond')
                WHERE id=:id AND lease_until > clock_timestamp()
                RETURNING extract(epoch FROM lease_until)::text AS cutoff
            """.trimIndent(), mapOf("id" to claim.id, "ms" to leaseMillis)).singleOrNull()?.string("cutoff")
                ?: return@transaction false
            verifyWrite(claim.id, row.copy(cutoff = cutoff))
            verifySettlement(claim.id, row, renewing = true)
            true
        } } catch (_: FinishFenced) { false }
    }

    /**
     * Authorize with a trusted application principal and a bounded, side-effect-free evidence policy.
     * Authorization is repeated after waits and before returning a decision.
     * A successful restore adds exactly one attempt to the same command. The workflow CAS callback
     * must make no changes on false; it and the audit commit with enabling dispatch.
     */
    suspend fun recover(id: String, requestId: String, generation: Int, version: Int, actor: String, evidence: String,
        authorize: suspend (String, String, String) -> Boolean,
        restoreCheckpoint: suspend DbContext.() -> Boolean,
    ): CompensationRecovery {
        check(!db.inTransaction())
        if (!authorize(actor, id, evidence)) return CompensationRecovery.FORBIDDEN
        require(requestId.length in 1..128 && actor.length in 1..128 && evidence.length in 1..1024)
        val result = try { db.transaction {
            limitSerialSagaWaits(lockMillis = 3_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val row = lockOrNull(id) ?: return@transaction CompensationRecovery.CONFLICT
            val key = mapOf("id" to id, "request" to requestId)
            val prior = recordedRecovery(key, generation, version, actor, evidence)
            if (!authorize(actor, id, evidence)) throw RecoveryRevoked()
            if (prior != null) return@transaction if (prior == CompensationRecovery.RESUMED) CompensationRecovery.REPLAYED else prior
            // A displaced writer cannot mint a new decision that the destination would not see.
            if (row.retired || draining(id)) return@transaction CompensationRecovery.CONFLICT
            val resume = row.state == "NEEDS_ATTENTION" && row.generation == generation && row.max < Int.MAX_VALUE &&
                restoreCheckpoint()
            val decision = if (resume) CompensationRecovery.RESUMED else CompensationRecovery.CONFLICT
            val expected = if (resume) {
                val due = fetchAll("""
                    WITH schedule AS (SELECT clock_timestamp() AS due)
                    UPDATE ns_compensation SET max_attempts=max_attempts+1,state='READY',next_attempt_at=schedule.due
                    FROM schedule WHERE id=:id RETURNING extract(epoch FROM schedule.due)::text AS due
                """.trimIndent(), mapOf("id" to id)).single().string("due")
                row.copy(state = "READY", max = row.max + 1, due = due)
            } else row
            check(execute("""
                INSERT INTO ns_compensation_recovery(id,request_id,generation,workflow_version,actor,evidence,outcome)
                VALUES (:id,:request,:gen,:version,:actor,:evidence,:outcome)
            """.trimIndent(), key + mapOf("gen" to generation, "version" to version, "actor" to actor, "evidence" to evidence,
                "outcome" to decision.name)) == 1L)
            verifyWrite(id, expected)
            if (recordedRecovery(key, generation, version, actor, evidence, exact = true) != decision)
                throw CommandEvidenceUnavailable()
            if (!authorize(actor, id, evidence)) throw RecoveryRevoked()
            decision
        } } catch (_: RecoveryRevoked) { return CompensationRecovery.FORBIDDEN }
        catch (_: FinishFenced) { throw CommandEvidenceUnavailable() }
        return if (authorize(actor, id, evidence)) result else CompensationRecovery.FORBIDDEN
    }

    /**
     * Look up an already decided recovery by the original command inputs on this store.
     * Null means no key was recorded here, not proof that recovery can be started.
     * Route to the authoritative writer separately; this call never evaluates the workflow CAS.
     */
    suspend fun findRecovery(id: String, requestId: String, generation: Int, version: Int, actor: String, evidence: String,
        authorize: suspend (String, String, String) -> Boolean): CompensationRecovery? {
        check(!db.inTransaction()) { "Recovery lookup must not observe uncommitted caller writes" }
        if (!authorize(actor, id, evidence)) return CompensationRecovery.FORBIDDEN
        require(requestId.length in 1..128 && actor.length in 1..128 && evidence.length in 1..1024)
        val result = db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 3_000)
            requireSerialSagaLiveRestoreBoundary()
            recordedRecovery(mapOf("id" to id, "request" to requestId), generation, version, actor, evidence)
        }
        return if (authorize(actor, id, evidence)) result else CompensationRecovery.FORBIDDEN
    }

    private suspend fun DbContext.recordedRecovery(key: Map<String, String>, generation: Int, version: Int,
        actor: String, evidence: String, exact: Boolean = false): CompensationRecovery? {
        val prior = fetchAll("""
            SELECT generation,workflow_version,actor,evidence,outcome FROM ns_compensation_recovery
            WHERE id=:id AND request_id=:request
        """.trimIndent(), key).singleOrNull() ?: return null
        return if (prior.int("generation") == generation && prior.int("workflow_version") == version &&
            prior.string("actor") == actor && prior.string("evidence") == evidence
        ) CompensationRecovery.valueOf(prior.string("outcome")) else if (exact) null else CompensationRecovery.CONFLICT
    }

    /** Record a matched durable receipt, or report uncertainty without inventing a business result. */
    suspend fun finish(
        claim: CompensationClaim.Acquired,
        confirmed: Boolean,
        onHandoff: suspend DbContext.() -> Unit,
        onAttention: suspend DbContext.() -> Unit,
        retryDelayMillis: Int = 0,
    ): CompensationFinish = settle(claim, confirmed, onHandoff, onAttention, retryDelayMillis) { work ->
        db.transaction { work() }
    }

    /** Prepare the synchronous result Inbox before locking the compensation or any business rows. */
    suspend fun finishWithDelivery(
        claim: CompensationClaim.Acquired,
        delivery: CommittedDelivery,
        id: DeliveryIdentity,
        expiresAt: Long,
        onHandoff: suspend DbContext.() -> Unit,
        effect: suspend DbContext.() -> Unit,
    ): CompensationFinish {
        val scope = InboxScope(id.namespace, id.tenant, id.source, id.target)
        return settle(claim, true, {
            onHandoff()
            delivery.applyInTransaction(id, expiresAt, effect)
        }, {}, 0) { work ->
            db.transaction(delivery, scope) { work() }
        }
    }

    private suspend fun settle(
        claim: CompensationClaim.Acquired,
        confirmed: Boolean,
        onHandoff: suspend DbContext.() -> Unit,
        onAttention: suspend DbContext.() -> Unit,
        retryDelayMillis: Int,
        transaction: suspend (suspend DbContext.() -> CompensationFinish) -> CompensationFinish,
    ): CompensationFinish {
        require(retryDelayMillis >= 0)
        check(!db.inTransaction())
        return try { transaction {
            limitSerialSagaWaits(lockMillis = 3_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val id = claim.id
            val row = lockForSettlement(id, renewing = false)
            if (row.retired || row.state != "LEASED" || row.generation != claim.generation || !unexpired(id) || drainExpired(id)) {
                return@transaction CompensationFinish.FENCED
            }
            var due = row.due
            val outcome = when {
                confirmed -> {
                    onHandoff()
                    finishOwned(claim, "HANDED_OFF")
                    CompensationFinish.HANDED_OFF
                }
                row.generation == row.max -> {
                    onAttention()
                    finishOwned(claim, "NEEDS_ATTENTION")
                    recordAttention(id, row.generation, "DELIVERY_UNCONFIRMED")
                    CompensationFinish.NEEDS_ATTENTION
                }
                else -> {
                    due = finishOwned(claim, "READY", retryDelayMillis)
                    CompensationFinish.RETRY_READY
                }
            }
            val state = when (outcome) {
                CompensationFinish.RETRY_READY -> "READY"
                else -> outcome.name
            }
            verifyWrite(id, row.copy(state = state, cutoff = null, due = due),
                if (outcome == CompensationFinish.NEEDS_ATTENTION) "DELIVERY_UNCONFIRMED" else null)
            verifySettlement(id, row, renewing = false)
            outcome
        } } catch (_: FinishFenced) { CompensationFinish.FENCED }
    }

    // Deferred effects must run before proving the command and its audit still agree.
    private suspend fun DbContext.verifyWrite(id: String, expected: Row, attention: String? = null) {
        flushSagaWrites()
        if (lockOrNull(id) != expected) throw FinishFenced()
        if (attention != null && fetchAll("""
            SELECT 1 FROM ns_compensation_audit WHERE id=:id AND generation=:gen
              AND event='NEEDS_ATTENTION' AND reason=:reason
        """.trimIndent(), mapOf("id" to id, "gen" to expected.generation, "reason" to attention)).size != 1)
            throw FinishFenced()
    }

    // The last UPDATE replaces the lease. Check the locked original after all callbacks and audit writes.
    private suspend fun DbContext.verifySettlement(id: String, original: Row, renewing: Boolean) {
        val cutoff = original.cutoff ?: throw FinishFenced()
        if (drainExists(id, expired = !renewing) || fetchAll("""
                SELECT 1 WHERE extract(epoch FROM clock_timestamp()) < CAST(:cutoff AS numeric)
            """.trimIndent(), mapOf("cutoff" to cutoff)).isEmpty()) throw FinishFenced()
    }

    private suspend fun DbContext.finishOwned(claim: CompensationClaim.Acquired, state: String, delay: Int = 0): String =
        fetchAll("""
            WITH schedule AS (SELECT clock_timestamp()+CAST(:ms AS bigint)*interval '1 millisecond' AS due)
            UPDATE ns_compensation SET state=:state,lease_until=NULL,
              next_attempt_at=CASE WHEN CAST(:state AS text)='READY' THEN schedule.due ELSE next_attempt_at END
            FROM schedule
            WHERE id=:id AND NOT retired AND state='LEASED' AND generation=:gen AND lease_until>clock_timestamp()
              AND NOT EXISTS(SELECT 1 FROM ns_compensation_drain WHERE id=:id AND deadline<=clock_timestamp())
              AND NOT EXISTS(SELECT 1 FROM ns_saga_compensation_member m JOIN ns_saga_snapshot s USING(saga_id)
                  WHERE m.command_id=:id AND s.phase='DRAINING' AND s.deadline<=clock_timestamp())
            RETURNING extract(epoch FROM schedule.due)::text AS due
        """.trimIndent(), mapOf("id" to claim.id, "gen" to claim.generation, "state" to state, "ms" to delay))
            .singleOrNull()?.string("due") ?: throw FinishFenced()

    /** Serialize a business-result writer with retirement, before writing the result Inbox. */
    suspend fun ownsResult(id: String): Boolean {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        return db.lockOrNull(id)?.retired == false
    }

    /** Before freezing, accept matching late facts without allowing the expired worker to advance the Saga. */
    suspend fun admitResult(id: String): CompensationResultAdmission {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        val row = db.lockOrNull(id) ?: return CompensationResultAdmission.REJECT
        return when {
            row.retired -> CompensationResultAdmission.REJECT
            db.drainExpired(id) -> CompensationResultAdmission.EVIDENCE_ONLY
            else -> CompensationResultAdmission.APPLY
        }
    }

    suspend fun retirement(id: String): CompensationTransfer? {
        check(!db.inTransaction())
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 3_000)
            requireSerialSagaLiveRestoreBoundary()
            if (lockOrNull(id)?.retired == true) transfer(id)?.also { verifyMember(it.member(), retired = true) } else null
        }
    }

    /** Persist the drain intent before waiting. Active workers may finish but cannot renew. */
    suspend fun retire(id: String, plan: String, source: String, target: String,
        onAttention: suspend DbContext.() -> Unit,
        snapshot: suspend DbContext.() -> String?,
    ): CompensationTransfer? {
        require(plan.isNotBlank() && source.isNotBlank() && target.isNotBlank() && source != target)
        check(!db.inTransaction())
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val row = lockOrNull(id) ?: return@transaction null
            if (fetchAll("SELECT 1 FROM ns_saga_compensation_member WHERE command_id=:id", mapOf("id" to id)).isNotEmpty())
                return@transaction null
            transfer(id)?.let {
                return@transaction it.takeIf { row.retired && it.plan == plan && it.source == source && it.target == target }
                    ?.also { proof -> verifyMember(proof.member(), retired = true) }
            }
            if (row.retired || row.generation == 0) return@transaction null
            val keys = mapOf("id" to id, "plan" to plan, "source" to source, "target" to target)
            // The command lock serializes this id, but another id can still race for the same plan.
            if (fetchAll("SELECT 1 FROM ns_compensation_drain WHERE id=:id OR plan=:plan",
                    mapOf("id" to id, "plan" to plan)).isEmpty()) {
                tryHandoffInsert("""
                    INSERT INTO ns_compensation_drain(id,plan,source,target)
                    VALUES(:id,:plan,:source,:target) ON CONFLICT DO NOTHING
                """.trimIndent(), keys)
            }
            suspend fun deadline() = fetchAll("""
                SELECT deadline::text AS cutoff FROM ns_compensation_drain
                WHERE id=:id AND plan=:plan AND source=:source AND target=:target
            """.trimIndent(), keys).singleOrNull()?.string("cutoff")
            val cutoff = deadline() ?: return@transaction null
            suspend fun verifyDrain(expected: Row) {
                flushSagaWrites()
                check(deadline() == cutoff && lock(id) == expected)
            }
            if (row.state == "LEASED") {
                if (unexpired(id) && !drainExpired(id)) {
                    verifyDrain(row)
                    return@transaction null
                }
                // An expired worker is fenced, and its attempt remains consumed.
                if (row.generation == row.max) attention(id, row.generation, "LEASE_EXPIRED", onAttention)
                else setState(id, "READY")
            }
            val frozen = if (row.state != "LEASED") row else row.copy(
                state = if (row.generation == row.max) "NEEDS_ATTENTION" else "READY", cutoff = null)
            val payload = snapshot() ?: run {
                verifyDrain(frozen)
                return@transaction null
            }
            val audit = history(id, "ns_compensation_audit")
            val recovery = history(id, "ns_compensation_recovery")
            insertHandoff(id, plan, source, target, payload, audit, recovery)
            check(execute("UPDATE ns_compensation SET retired=true WHERE id=:id", mapOf("id" to id)) == 1L)
            verifyDrain(frozen.copy(retired = true))
            val proof = checkNotNull(transfer(id))
            check(proof.plan == plan && proof.source == source && proof.target == target && proof.payload == payload &&
                proof.audit == audit && proof.recovery == recovery && proof.member().valid())
            verifyMember(proof.member(), retired = true)
            proof
        }
    }

    private fun CompensationTransfer.member() =
        FrozenCompensation(id, generation, budget, state, dueAt, audit, recovery)

    /** Call only with proof fetched from the preconfigured trusted source, never a client-supplied snapshot. */
    suspend fun activate(proof: CompensationTransfer, local: String, expectedSource: String,
        import: suspend DbContext.(String) -> Unit,
    ): String? {
        check(!db.inTransaction())
        if (proof.target != local || proof.source != expectedSource || local == expectedSource ||
            proof.generation < 1 || !proof.member().valid()) return null
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            val key = mapOf("id" to proof.id)
            val existing = lockOrNull(proof.id)
            val inserted = existing == null && tryHandoffInsert("""
                INSERT INTO ns_compensation(id,max_attempts,generation,next_attempt_at,state)
                VALUES(:id,:max,:gen,CAST(:due AS timestamptz),:state) ON CONFLICT(id) DO NOTHING
            """.trimIndent(), key + mapOf("max" to proof.budget, "gen" to proof.generation, "due" to proof.dueAt, "state" to proof.state))
            if (!inserted) {
                if ((existing ?: lock(proof.id)).retired) return@transaction null
                return@transaction matchingActivation(proof)
            }
            val receipt = insertHandoff(proof.id, proof.plan, proof.source, proof.target, proof.payload, proof.audit, proof.recovery)
            restoreHistory("ns_compensation_audit", proof.id, proof.audit)
            restoreHistory("ns_compensation_recovery", proof.id, proof.recovery)
            import(proof.payload)
            flushSagaWrites()
            verifyMember(proof.member(), retired = false)
            check(matchingActivation(proof) == receipt)
            receipt
        }
    }

    private suspend fun DbContext.matchingActivation(proof: CompensationTransfer): String? {
        val key = mapOf("id" to proof.id)
        val previous = fetchAll("""
            SELECT plan,source,target,payload,generation,budget,state,audit,recovery,activation_id::text AS activation,
                   due_at=CAST(:due AS timestamptz) AS due_matches
            FROM ns_compensation_handoff WHERE id=:id
        """.trimIndent(), key + ("due" to proof.dueAt)).singleOrNull()
        return previous?.takeIf {
            it.string("plan") == proof.plan && it.string("source") == proof.source &&
                it.string("target") == proof.target && it.string("payload") == proof.payload &&
                it.int("generation") == proof.generation && it.int("budget") == proof.budget && it.boolean("due_matches") &&
                it.string("state") == proof.state && it.string("audit") == proof.audit && it.string("recovery") == proof.recovery
        }?.string("activation")
    }

    // ON CONFLICT suppresses the row, not BEFORE INSERT writes. Discard those writes
    // before reading the winning transaction's evidence, keeping earlier locks intact.
    private suspend fun DbContext.tryHandoffInsert(sql: String, args: Map<String, Any?>): Boolean {
        execute("SAVEPOINT ns_compensation_insert")
        val changed = execute(sql, args)
        if (changed == 0L) execute("ROLLBACK TO SAVEPOINT ns_compensation_insert")
        execute("RELEASE SAVEPOINT ns_compensation_insert")
        return changed == 1L
    }

    suspend fun activation(id: String, plan: String, local: String, source: String): String? {
        if (db.inTransaction()) {
            db.requireSerialSagaLiveRestoreBoundary()
            return db.readActivation(id, plan, local, source)
        }
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 3_000)
            requireSerialSagaLiveRestoreBoundary()
            readActivation(id, plan, local, source)
        }
    }

    private suspend fun DbContext.readActivation(id: String, plan: String, local: String, source: String): String? =
        fetchAll("""
            SELECT h.activation_id::text AS activation FROM ns_compensation_handoff h JOIN ns_compensation c USING(id)
            WHERE h.id=:id AND h.plan=:plan AND h.target=:target AND h.source=:source AND NOT c.retired
        """.trimIndent(), mapOf("id" to id, "plan" to plan, "target" to local, "source" to source))
            .singleOrNull()?.string("activation")

    private suspend fun DbContext.draining(id: String): Boolean = drainExists(id, expired = false)

    private suspend fun DbContext.drainExpired(id: String): Boolean = drainExists(id, expired = true)

    private suspend fun DbContext.drainExists(id: String, expired: Boolean): Boolean {
        val deadline = if (expired) " AND deadline<=clock_timestamp()" else ""
        return fetchAll("""
            SELECT 1 FROM ns_compensation_drain WHERE id=:id $deadline
            UNION ALL SELECT 1 FROM ns_saga_compensation_member m JOIN ns_saga_snapshot s USING(saga_id)
                WHERE m.command_id=:id AND s.phase='DRAINING' $deadline
        """.trimIndent(), mapOf("id" to id)).isNotEmpty()
    }

    /** The caller supplies the persisted member IDs in a stable lock order. */
    internal suspend fun lockMembers(ids: List<String>) {
        check(db.inTransaction())
        for (id in ids) check(!db.lock(id).retired)
    }

    internal suspend fun membersDrained(ids: List<String>): Boolean = ids.none { id ->
        db.lock(id).state == "LEASED" && db.unexpired(id) && !db.drainExpired(id)
    }

    internal suspend fun freezeMembers(ids: List<String>, onAttention: suspend DbContext.(String) -> Unit): List<FrozenCompensation> {
        check(db.inTransaction())
        return ids.map { id ->
            val row = db.lock(id)
            if (row.state == "LEASED") {
                if (row.generation == row.max) db.attention(id, row.generation, "LEASE_EXPIRED") { onAttention(id) }
                else db.setState(id, "READY")
            }
            val fields = db.fetchAll("SELECT state,next_attempt_at::text AS due FROM ns_compensation WHERE id=:id",
                mapOf("id" to id)).single()
            check(db.execute("UPDATE ns_compensation SET retired=true WHERE id=:id", mapOf("id" to id)) == 1L)
            FrozenCompensation(id, row.generation, row.max, fields.string("state"), fields.string("due"),
                db.history(id, "ns_compensation_audit"), db.history(id, "ns_compensation_recovery"))
        }
    }

    internal suspend fun importMember(member: FrozenCompensation) {
        check(db.inTransaction() && member.valid())
        check(db.execute("""
            INSERT INTO ns_compensation(id,max_attempts,generation,next_attempt_at,state)
            VALUES(:id,:max,:gen,CAST(:due AS timestamptz),:state)
        """.trimIndent(), mapOf("id" to member.id, "max" to member.budget, "gen" to member.generation,
            "due" to member.dueAt, "state" to member.state)) == 1L)
        db.restoreHistory("ns_compensation_audit", member.id, member.audit)
        db.restoreHistory("ns_compensation_recovery", member.id, member.recovery)
    }

    private suspend fun DbContext.history(id: String, table: String): String =
        fetchAll("SELECT COALESCE(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)), '[]')::text AS data FROM $table t WHERE id=:id",
            mapOf("id" to id)).single().string("data")

    private suspend fun DbContext.restoreHistory(table: String, id: String, payload: String) {
        val key = mapOf("id" to id, "payload" to payload)
        val rows = "jsonb_populate_recordset(NULL::$table, CAST(:payload AS jsonb))"
        check(fetchAll("SELECT 1 FROM $rows r WHERE r.id IS DISTINCT FROM :id", key).isEmpty())
        if (table == "ns_compensation_recovery") {
            // Pre-V009 snapshots contain only accepted recovery entries.
            execute("""
                INSERT INTO ns_compensation_recovery(id,request_id,generation,workflow_version,actor,evidence,occurred_at,outcome)
                SELECT id,request_id,generation,workflow_version,actor,evidence,occurred_at,coalesce(outcome,'RESUMED')
                FROM $rows
            """.trimIndent(), mapOf("payload" to payload))
        } else {
            execute("INSERT INTO $table SELECT * FROM $rows", mapOf("payload" to payload))
        }
        verifyHistory(table, id, payload)
    }

    internal suspend fun verifyMember(member: FrozenCompensation, retired: Boolean) {
        check(db.inTransaction())
        check(db.fetchAll("""
            SELECT 1 FROM ns_compensation WHERE id=:id AND max_attempts=:budget AND generation=:gen
              AND state=:state AND retired=:retired AND lease_until IS NULL
              AND next_attempt_at=CAST(:due AS timestamptz)
        """.trimIndent(), mapOf("id" to member.id, "budget" to member.budget, "gen" to member.generation,
            "state" to member.state, "retired" to retired, "due" to member.dueAt)).size == 1)
        db.verifyHistory("ns_compensation_audit", member.id, member.audit)
        db.verifyHistory("ns_compensation_recovery", member.id, member.recovery)
    }

    private suspend fun DbContext.verifyHistory(table: String, id: String, payload: String) {
        val key = mapOf("id" to id, "payload" to payload)
        val rows = "jsonb_populate_recordset(NULL::$table, CAST(:payload AS jsonb))"
        // Normalize timestamps using the destination's column types. Pre-V009 rows have no outcome.
        val expected = if (table == "ns_compensation_recovery")
            "to_jsonb(r) || jsonb_build_object('outcome',coalesce(r.outcome,'RESUMED'))" else "to_jsonb(r)"
        check(fetchAll("""
            WITH expected AS (SELECT $expected AS entry FROM $rows r),
                 actual AS (SELECT to_jsonb(t) AS entry FROM $table t WHERE id=:id)
            (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
            UNION ALL
            (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
            LIMIT 1
        """.trimIndent(), key).isEmpty()) { "Incomplete compensation history import" }
    }

    private suspend fun DbContext.insertHandoff(id: String, plan: String, source: String, target: String, payload: String,
        audit: String, recovery: String): String =
        fetchAll("""
            INSERT INTO ns_compensation_handoff(id,plan,source,target,payload,generation,budget,due_at,state,audit,recovery)
            SELECT id,:plan,:source,:target,:payload,generation,max_attempts,next_attempt_at,state,:audit,:recovery
            FROM ns_compensation WHERE id=:id
            RETURNING activation_id::text AS receipt
        """.trimIndent(),
            mapOf("id" to id, "plan" to plan, "source" to source, "target" to target, "payload" to payload,
                "audit" to audit, "recovery" to recovery)).single().string("receipt")

    private suspend fun DbContext.transfer(id: String): CompensationTransfer? =
        fetchAll("""
            SELECT generation,budget,due_at::text AS due,plan,source,target,payload,state,audit,recovery
            FROM ns_compensation_handoff WHERE id=:id
        """.trimIndent(), mapOf("id" to id)).singleOrNull()?.let {
            CompensationTransfer(id, it.string("plan"), it.string("source"), it.string("target"),
                it.int("generation"), it.int("budget"), it.string("due"), it.string("payload"),
                it.string("state"), it.string("audit"), it.string("recovery"))
        }

    private data class Row(val state: String, val generation: Int, val max: Int, val retired: Boolean,
        val cutoff: String?, val due: String)

    private suspend fun DbContext.admission(): Int =
        fetchAll("SELECT capacity FROM ns_compensation_admission WHERE singleton FOR UPDATE").single().int("capacity")

    private suspend fun DbContext.lock(id: String): Row = checkNotNull(lockOrNull(id))

    // No permission to settle without the lease lock. Never translate a
    // business callback or a commit failure into a fenced response.
    @OptIn(InternalNetonApi::class)
    private suspend fun DbContext.lockForSettlement(id: String, renewing: Boolean): Row = try {
        if (renewing) admission()
        lock(id)
    } catch (failure: Exception) {
        if (failure.isPostgresLockUnavailable()) throw FinishFenced()
        throw failure
    }

    private suspend fun DbContext.lockOrNull(id: String): Row? =
        fetchAll("""
            SELECT state,generation,max_attempts,retired,extract(epoch FROM lease_until)::text AS cutoff,
                   extract(epoch FROM next_attempt_at)::text AS due
            FROM ns_compensation WHERE id=:id FOR UPDATE
        """.trimIndent(), mapOf("id" to id)).singleOrNull()?.let {
            Row(it.string("state"), it.int("generation"), it.int("max_attempts"), it.boolean("retired"),
                it.stringOrNull("cutoff"), it.string("due"))
        }

    // Evaluate the lease against database time only after acquiring the row lock.
    private suspend fun DbContext.unexpired(id: String): Boolean =
        fetchAll("SELECT 1 FROM ns_compensation WHERE id=:id AND lease_until > clock_timestamp()",
            mapOf("id" to id)).isNotEmpty()

    private suspend fun DbContext.setState(id: String, state: String) {
        check(execute("UPDATE ns_compensation SET state=:state,lease_until=NULL WHERE id=:id",
            mapOf("id" to id, "state" to state)) == 1L)
    }

    private suspend fun DbContext.attention(id: String, generation: Int, reason: String, effect: suspend DbContext.() -> Unit) {
        effect()
        setState(id, "NEEDS_ATTENTION")
        recordAttention(id, generation, reason)
    }

    private suspend fun DbContext.recordAttention(id: String, generation: Int, reason: String) {
        check(execute("INSERT INTO ns_compensation_audit(id,generation,event,reason) VALUES(:id,:gen,'NEEDS_ATTENTION',:reason)",
            mapOf("id" to id, "gen" to generation, "reason" to reason)) == 1L)
    }
}

@Serializable
internal data class FrozenCompensation(val id: String, val generation: Int, val budget: Int, val state: String,
    val dueAt: String, val audit: String, val recovery: String) {
    fun valid(): Boolean = generation in 0..budget && budget > 0 && when (state) {
        "READY" -> generation < budget
        "HANDED_OFF" -> generation > 0
        "NEEDS_ATTENTION" -> generation == budget
        else -> false
    }
}

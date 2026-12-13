package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

@Serializable
data class TimerOwner(val slot: String, val incarnation: String, val generation: Long)

@Serializable
data class TimerClaim(val owner: TimerOwner, val token: String, val version: Long)

/** A slot identifies one application owner and timer kind within a trusted scope. */
class DurableTimers internal constructor(
    private val db: DbContext,
    private val scope: String,
    private val proof: TimerRetirementReceipt?,
) {
    constructor(db: DbContext, scope: String) : this(db, scope, null)

    init { require(db.dialect is PostgresDialect && scope.length in 1..128) }
    private class TimerClaimExpired : Exception()
    private class TimerOwnerRejected : Exception()
    internal val database get() = db

    /** Apply the local application change before locking the timer owner, in the same transaction. No external I/O. */
    suspend fun recreate(slot: String, updateOwner: suspend DbContext.() -> Unit = {}): TimerOwner {
        validate(slot)
        return ownerMutation({ error("Timer scope is not writable") }, { false }) {
            updateOwner()
            val args = args(slot)
            execute("INSERT INTO nd_timer_owner(scope,slot) VALUES (:scope,:slot) ON CONFLICT DO NOTHING", args)
            val old = owner(slot) ?: error("Missing timer owner")
            cancelTimer(old)
            rotateOwner(slot)
        }
    }

    /**
     * Archive an eligible application owner and fence its timer in the same transaction. [canArchive]
     * locks and checks the application owner first; [archive] changes only local state already covered
     * by that lock. Neither callback may do external I/O. A stale timer identity never runs [archive].
     * The slot retains an unissued incarnation and old terminal history; only explicit [recreate] reopens it.
     */
    suspend fun retire(expected: TimerOwner, canArchive: suspend DbContext.() -> Boolean,
        archive: suspend DbContext.() -> Unit): Boolean {
        validate(expected.slot)
        return ownerMutation({ false }, { !it }) {
            if (!canArchive() || owner(expected.slot) != expected) return@ownerMutation false
            cancelTimer(expected)
            rotateOwner(expected.slot)
            archive()
            true
        }
    }

    private suspend fun DbContext.rotateOwner(slot: String): TimerOwner = readOwner(fetchAll("""
        UPDATE nd_timer_owner SET incarnation=gen_random_uuid(),generation=0 WHERE scope=:scope AND slot=:slot
        RETURNING slot,incarnation::text AS incarnation,generation
    """.trimIndent(), args(slot)).single())

    suspend fun schedule(expected: TimerOwner, dueMs: Long): TimerOwner? {
        require(dueMs >= 0)
        return change(expected) { next -> insertTimer(next, dueMs) }
    }

    private suspend fun DbContext.insertTimer(next: TimerOwner, dueMs: Long) {
        check(execute("""
            INSERT INTO nd_timer(scope,slot,incarnation,generation,due_ms,state)
            VALUES (:scope,:slot,CAST(:incarnation AS uuid),:generation,:due,'SCHEDULED')
        """.trimIndent(), identity(next) + ("due" to dueMs)) == 1L)
    }

    suspend fun cancel(expected: TimerOwner): TimerOwner? = change(expected) { }

    private suspend fun change(expected: TimerOwner, nextWork: suspend DbContext.(TimerOwner) -> Unit): TimerOwner? {
        validate(expected.slot)
        require(expected.generation in 0..<Long.MAX_VALUE)
        return ownerMutation({ null }, { it == null }) {
            if (owner(expected.slot) != expected) return@ownerMutation null
            cancelTimer(expected)
            val next = advanceOwner(expected)
            nextWork(next)
            next
        }
    }

    private suspend fun DbContext.advanceOwner(expected: TimerOwner): TimerOwner {
        val next = expected.copy(generation = expected.generation + 1)
        check(execute("UPDATE nd_timer_owner SET generation=:next WHERE $where",
            identity(expected) + ("next" to next.generation)) == 1L)
        return next
    }

    /** Claim only timer rows; never attempt to acquire an owner lock from this transaction. */
    suspend fun claim(leaseMillis: Long): TimerClaim? = claimInternal(leaseMillis, null)

    /** Claim a selected application slot without leasing work for an incompatible handler. */
    suspend fun claimSlot(slot: String, leaseMillis: Long): TimerClaim? {
        validate(slot)
        return claimInternal(leaseMillis, slot)
    }

    private suspend fun claimInternal(leaseMillis: Long, slot: String?): TimerClaim? {
        check(!db.inTransaction())
        require(leaseMillis in 1..60_000)
        val slotFilter = if (slot == null) "" else "AND slot=:slot"
        val args = mapOf("scope" to scope, "lease" to leaseMillis) + if (slot == null) emptyMap() else mapOf("slot" to slot)
        return db.transaction {
            if (!admitted()) return@transaction null
            fetchAll("""
            WITH candidate AS (
                SELECT scope,slot,incarnation,generation FROM nd_timer WHERE scope=:scope
                  $slotFilter
                  AND due_ms<=floor(extract(epoch FROM clock_timestamp())*1000)
                  AND (state='SCHEDULED' OR (state='LEASED' AND lease_until<=clock_timestamp()))
                ORDER BY due_ms,slot,incarnation,generation LIMIT 1 FOR UPDATE SKIP LOCKED
            ) UPDATE nd_timer t SET state='LEASED',token=gen_random_uuid(),version=t.version+1,
                lease_until=clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond'
              FROM candidate c WHERE (t.scope,t.slot,t.incarnation,t.generation)=(c.scope,c.slot,c.incarnation,c.generation)
              RETURNING t.slot,t.incarnation::text AS incarnation,t.generation,t.token::text AS token,t.version
            """.trimIndent(), args).singleOrNull()?.let(::readClaim)
        }
    }

    suspend fun renew(claim: TimerClaim, leaseMillis: Long): TimerClaim? {
        require(leaseMillis in 1..60_000)
        return owned(claim) {
            fetchAll("""
                UPDATE nd_timer SET version=version+1,
                  lease_until=GREATEST(lease_until,clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond')
                WHERE $where AND $liveClaim RETURNING slot,incarnation::text AS incarnation,generation,token::text AS token,version
            """.trimIndent(), claimArgs(claim) + ("lease" to leaseMillis)).singleOrNull()?.let(::readClaim)
        }
    }

    /** A worker may release only its own live claim; only the owner may cancel a generation. */
    suspend fun abandon(claim: TimerClaim): Boolean = owned(claim) { finish(claim, "SCHEDULED") } == true

    /** Commit the timer and the bounded local effect together. External I/O must be recorded as intent only. */
    suspend fun fire(claim: TimerClaim, effect: suspend DbContext.() -> Unit): Boolean = fireWhen(claim, { true }, effect)

    /** Commit a bounded local effect, FIRED history and the next generation together. Never performs a retry. */
    suspend fun fireAndSchedule(claim: TimerClaim, dueMs: Long, effect: suspend DbContext.() -> Unit): TimerOwner? {
        require(dueMs >= 0 && claim.owner.generation in 0..<Long.MAX_VALUE)
        return owned(claim) {
            effect()
            val next = advanceOwner(claim.owner)
            insertTimer(next, dueMs)
            if (!finish(claim, "FIRED")) throw TimerClaimExpired()
            next
        }
    }

    /** Acquire the application's checkpoint fence before locking the timer owner. No external I/O. */
    suspend fun fireWhen(claim: TimerClaim, before: suspend DbContext.() -> Boolean,
        effect: suspend DbContext.() -> Unit): Boolean =
        owned(claim, before) {
            effect()
            if (!finish(claim, "FIRED")) throw TimerClaimExpired()
            true
        } == true

    private suspend fun <T> owned(claim: TimerClaim, before: suspend DbContext.() -> Boolean = { true },
        work: suspend DbContext.() -> T): T? = try {
        check(!db.inTransaction())
        validate(claim.owner.slot)
        db.transaction {
            if (!admitted()) return@transaction null
            // The checkpoint callback may already have written local state. Reject by rollback.
            if (!before() || owner(claim.owner.slot) != claim.owner) throw TimerClaimExpired()
            val id = identity(claim.owner)
            if (fetchAll("SELECT 1 FROM nd_timer WHERE $where FOR UPDATE", id).isEmpty()) throw TimerClaimExpired()
            val original = fetchAll("""
                SELECT extract(epoch FROM lease_until)::text AS cutoff FROM nd_timer WHERE $where AND $liveClaim
                  AND due_ms<=floor(extract(epoch FROM clock_timestamp())*1000)
            """.trimIndent(), claimArgs(claim)).singleOrNull() ?: throw TimerClaimExpired()
            val result = work()
            if (!withinOriginalLease(original.string("cutoff"))) throw TimerClaimExpired()
            result
        }
    } catch (_: TimerClaimExpired) {
        null
    }

    internal suspend fun lookup(timer: TimerOwner): TimerStatus? = db.transaction {
        limitTimerWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
        routedTimerAdmission(checkNotNull(proof))
        fetchAll("SELECT due_ms,state FROM nd_timer WHERE $where", identity(timer)).singleOrNull()?.let {
            TimerStatus(timer, it.long("due_ms"), TimerState.valueOf(it.string("state")))
        }
    }

    private suspend fun DbContext.admitted(): Boolean {
        limitTimerWaits()
        if (proof == null) return timerAuthority(scope)
        routedTimerAdmission(proof)
        return true
    }

    internal suspend fun prepareOwnerWrites() {
        db.limitTimerWaits()
        if (proof != null) db.routedTimerAdmission(proof)
        else if (!db.tryTimerOwnerWrite(scope)) throw TimerTransactionPaused()
    }

    internal suspend fun lockExpectedOwner(expected: TimerOwner): Boolean {
        validate(expected.slot)
        val prepared = checkNotNull(currentCoroutineContext()[TimerTransaction])
        return prepared.mutate(this, { owner(expected.slot) == expected }, { false })
    }

    private suspend fun <R> ownerMutation(unavailable: () -> R, stale: (R) -> Boolean, work: suspend DbContext.() -> R): R {
        val prepared = currentCoroutineContext()[TimerTransaction]
        if (prepared != null) return prepared.mutate(this, work, stale)
        // A plain JOIN would acquire the migration gate after arbitrary application locks.
        check(!db.inTransaction()) { "Timer owner writes require db.transaction(timers) or a standalone call" }
        return try {
            db.transaction {
                if (!admitted()) return@transaction unavailable()
                work().also { if (stale(it)) throw TimerOwnerRejected() }
            }
        } catch (_: TimerOwnerRejected) {
            unavailable()
        }
    }

    private suspend fun DbContext.finish(claim: TimerClaim, state: String): Boolean =
        execute("UPDATE nd_timer SET state=:state,token=NULL,lease_until=NULL,version=version+1 WHERE $where AND $liveClaim",
            claimArgs(claim) + ("state" to state)) == 1L

    private fun claimArgs(claim: TimerClaim) = identity(claim.owner) + mapOf("token" to claim.token, "version" to claim.version)

    private suspend fun DbContext.cancelTimer(old: TimerOwner) {
        execute("""
            UPDATE nd_timer SET state='CANCELLED',token=NULL,lease_until=NULL,version=version+1
            WHERE $where AND state IN ('SCHEDULED','LEASED')
        """.trimIndent(), identity(old))
    }

    private suspend fun DbContext.owner(slot: String): TimerOwner? = fetchAll("""
        SELECT slot,incarnation::text AS incarnation,generation FROM nd_timer_owner WHERE scope=:scope AND slot=:slot FOR UPDATE
    """.trimIndent(), args(slot)).singleOrNull()?.let(::readOwner)

    private fun readOwner(row: Row) = TimerOwner(row.string("slot"), row.string("incarnation"), row.long("generation"))
    private fun readClaim(row: Row) = TimerClaim(readOwner(row), row.string("token"), row.long("version"))
    private fun args(slot: String) = mapOf("scope" to scope, "slot" to slot)
    private fun identity(owner: TimerOwner) = args(owner.slot) + mapOf("incarnation" to owner.incarnation, "generation" to owner.generation)
    private fun validate(slot: String) { require(slot.length in 1..128) }
    private val where = "scope=:scope AND slot=:slot AND incarnation=CAST(:incarnation AS uuid) AND generation=:generation"
    private val liveClaim = "state='LEASED' AND token=CAST(:token AS uuid) AND version=:version AND lease_until>clock_timestamp()"
}

package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@Serializable
data class TimerOwner(val slot: String, val incarnation: String, val generation: Long)

@Serializable
data class TimerClaim(val owner: TimerOwner, val token: String, val version: Long)

/** A slot identifies one application owner and timer kind within a trusted scope. */
class DurableTimers internal constructor(
    private val db: DbContext,
    private val scope: String,
    private val proof: TimerRetirementReceipt?,
    private val authority: TimerAuthority? = null,
) {
    constructor(db: DbContext, scope: String) : this(db, scope, null)

    init { require(db.dialect is PostgresDialect && scope.length in 1..128) }
    private class TimerClaimExpired : Exception()
    private class TimerOwnerRejected : Exception()
    internal val database get() = db
    // TimerAuthority creates a fresh routed instance for each operation, never for each nested JOIN.
    private var activationId: String? = null

    /** Apply the local application change before locking the timer owner, in the same transaction. No external I/O. */
    suspend fun recreate(slot: String, updateOwner: suspend DbContext.() -> Unit = {}): TimerOwner {
        return ownerMutation(slot, { error("Timer scope is not writable") }, { false }) {
            updateOwner()
            val old = owner(slot) ?: insertOrLockOwner(slot)
            cancelTimer(old)
            rotateOwner(slot)
        }
    }

    private suspend fun DbContext.insertOrLockOwner(slot: String): TimerOwner {
        // A concurrent creator can win after the miss. Discard only our empty INSERT's trigger writes.
        execute("SAVEPOINT nd_timer_owner_insert")
        val inserted = execute("INSERT INTO nd_timer_owner(scope,slot) VALUES (:scope,:slot) ON CONFLICT DO NOTHING", args(slot))
        if (inserted == 0L) execute("ROLLBACK TO SAVEPOINT nd_timer_owner_insert")
        execute("RELEASE SAVEPOINT nd_timer_owner_insert")
        return owner(slot) ?: error("Missing timer owner")
    }

    /**
     * Archive an eligible application owner and fence its timer in the same transaction. [canArchive]
     * locks and checks the application owner first; [archive] changes only local state already covered
     * by that lock. Neither callback may do external I/O. A stale timer identity never runs [archive].
     * The slot retains an unissued incarnation and old terminal history; only explicit [recreate] reopens it.
     */
    suspend fun retire(expected: TimerOwner, canArchive: suspend DbContext.() -> Boolean,
        archive: suspend DbContext.() -> Unit): Boolean {
        return ownerMutation(expected.slot, { false }, { !it }) {
            if (!canArchive() || owner(expected.slot) != expected) return@ownerMutation false
            cancelTimer(expected)
            rotateOwner(expected.slot)
            archive()
            true
        }
    }

    private suspend fun DbContext.rotateOwner(slot: String): TimerOwner {
        val next = readOwner(fetchAll("""
            WITH rotation AS (SELECT gen_random_uuid() AS fresh)
            UPDATE nd_timer_owner SET incarnation=rotation.fresh,generation=0 FROM rotation
            WHERE scope=:scope AND slot=:slot
            RETURNING slot,rotation.fresh::text AS incarnation,0::bigint AS generation
        """.trimIndent(), args(slot)).single())
        if (owner(slot) != next) throw TimerTransactionPaused()
        rememberOwner(next)
        rememberEmpty(next)
        return next
    }

    suspend fun schedule(expected: TimerOwner, dueMs: Long): TimerOwner? = change(expected, dueMs)

    private suspend fun DbContext.insertTimer(next: TimerOwner, dueMs: Long) {
        check(execute("""
            INSERT INTO nd_timer(scope,slot,incarnation,generation,due_ms,state)
            VALUES (:scope,:slot,CAST(:incarnation AS uuid),:generation,:due,'SCHEDULED')
        """.trimIndent(), identity(next) + ("due" to dueMs)) == 1L)
        verifyTimer(next, "SCHEDULED", 0, dueMs)
    }

    suspend fun cancel(expected: TimerOwner): TimerOwner? = change(expected, null)

    private suspend fun change(expected: TimerOwner, dueMs: Long?): TimerOwner? {
        return ownerMutation(expected.slot, { null }, { it == null }, validateChange = {
            require(dueMs == null || dueMs >= 0)
            require(expected.generation in 0..<Long.MAX_VALUE)
        }) {
            if (owner(expected.slot) != expected) return@ownerMutation null
            cancelTimer(expected)
            val next = advanceOwner(expected)
            if (dueMs != null) insertTimer(next, dueMs) else rememberEmpty(next)
            next
        }
    }

    private suspend fun DbContext.advanceOwner(expected: TimerOwner): TimerOwner {
        val next = expected.copy(generation = expected.generation + 1)
        check(execute("UPDATE nd_timer_owner SET generation=:next WHERE $where",
            identity(expected) + ("next" to next.generation)) == 1L)
        if (owner(expected.slot) != next) throw TimerTransactionPaused()
        rememberOwner(next)
        return next
    }

    private suspend fun DbContext.rememberOwner(next: TimerOwner) {
        checkNotNull(currentCoroutineContext()[TimerTransaction]).evidence.owners[next.slot] = {
            if (owner(next.slot) != next) throw TimerTransactionPaused()
        }
    }

    internal class ClaimPass(val after: TimerOwner? = null, val due: Long = 0)

    @OptIn(ExperimentalAtomicApi::class)
    private val claimPass = authority?.claimPass ?: AtomicReference<ClaimPass?>(null)

    /** Claim only timer rows; never attempt to acquire an owner lock from this transaction. */
    suspend fun claim(leaseMillis: Long): TimerClaim? = claimInternal(leaseMillis, null)

    /** Claim a selected application slot without leasing work for an incompatible handler. */
    suspend fun claimSlot(slot: String, leaseMillis: Long): TimerClaim? {
        validate(slot)
        return claimInternal(leaseMillis, slot)
    }

    @OptIn(ExperimentalAtomicApi::class)
    private suspend fun claimInternal(leaseMillis: Long, slot: String?): TimerClaim? {
        check(!db.inTransaction())
        require(leaseMillis in 1..60_000)
        val pass = if (slot == null) claimPass.load() else null
        var attempted = false
        var cursor: ClaimPass? = null
        return try {
            val result = db.timerWrite(worker = true) {
                if (!admitted()) return@timerWrite null
                currentCoroutineContext().ensureActive()
                var filter = if (slot == null) "" else "AND slot=:slot"
                var params: Map<String, Any> = mapOf("scope" to scope, "lease" to leaseMillis)
                if (slot != null) params = params + ("slot" to slot)
                if (pass != null) {
                    // Lock before UPDATE so even a statement error leaves a key to advance past.
                    // Wrap immediately: an empty suffix does not mean the queue is empty.
                    val locked = selectDue(pass) ?: if (pass.after != null) selectDue(ClaimPass()) else null
                    if (locked == null) return@timerWrite null
                    val owner = readOwner(locked)
                    cursor = ClaimPass(owner, locked.long("due_ms"))
                    filter = "AND $where"
                    params = params + identity(owner)
                }
                attempted = true
                fetchAll("""
                    WITH candidate AS (
                        SELECT scope,slot,incarnation,generation,due_ms,version+1 AS next_version,
                            gen_random_uuid() AS fresh,
                            clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond' AS cutoff
                        ${dueSelection(filter)}
                    ), installed AS (
                        UPDATE nd_timer t SET state='LEASED',token=c.fresh,version=c.next_version,lease_until=c.cutoff
                        FROM candidate c WHERE (t.scope,t.slot,t.incarnation,t.generation)=(c.scope,c.slot,c.incarnation,c.generation)
                        RETURNING 1
                    ) SELECT $claimColumns,EXISTS (SELECT FROM installed) AS written FROM candidate c
                """.trimIndent(), params).singleOrNull()?.let {
                    // A suppressed UPDATE is not an empty queue. Roll back any trigger writes.
                    if (!it.boolean("written")) throw TimerTransactionPaused()
                    verifiedClaim(it)
                }
            }
            if (pass != null) claimPass.compareAndSet(pass, null)
            result
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // A hint only: never replace a concurrent caller's newer pass or affect claimSlot.
            if (slot == null && attempted) claimPass.compareAndSet(pass, cursor ?: ClaimPass())
            if (failure is TimerClaimExpired) null else throw failure
        }
    }

    private fun dueSelection(filter: String) = """
        FROM nd_timer WHERE scope=:scope $filter
          AND due_ms<=floor(extract(epoch FROM clock_timestamp())*1000)
          AND (state='SCHEDULED' OR (state='LEASED' AND lease_until<=clock_timestamp()))
        ORDER BY due_ms,slot,nd_timer.incarnation,generation LIMIT 1 FOR UPDATE SKIP LOCKED
    """

    private suspend fun DbContext.selectDue(pass: ClaimPass): Row? {
        val after = pass.after
        val suffix = if (after == null) "" else """
            AND (due_ms,slot,incarnation,generation) > (CAST(:due AS bigint),:slot,CAST(:incarnation AS uuid),CAST(:generation AS bigint))
        """
        val params = if (after == null) mapOf("scope" to scope) else identity(after) + ("due" to pass.due)
        return fetchAll("""
            SELECT slot,incarnation::text AS incarnation,generation,due_ms
            ${dueSelection(suffix)}
        """.trimIndent(), params).singleOrNull()
    }

    suspend fun renew(claim: TimerClaim, leaseMillis: Long): TimerClaim? {
        require(leaseMillis in 1..60_000)
        return owned(claim) {
            fetchAll("""
                WITH candidate AS MATERIALIZED (
                    SELECT scope,slot,incarnation,generation,due_ms,version+1 AS next_version,token AS fresh,
                        GREATEST(lease_until,clock_timestamp()+CAST(:lease AS bigint)*interval '1 millisecond') AS cutoff
                    FROM nd_timer WHERE $where AND $liveClaim
                ) UPDATE nd_timer t SET version=c.next_version,lease_until=c.cutoff
                FROM candidate c WHERE (t.scope,t.slot,t.incarnation,t.generation)=(c.scope,c.slot,c.incarnation,c.generation)
                RETURNING $claimColumns
            """.trimIndent(), claimArgs(claim) + ("lease" to leaseMillis)).singleOrNull()?.let { verifiedClaim(it) }
                ?: throw TimerClaimExpired()
        }
    }

    /** A worker may release only its own live claim; only the owner may cancel a generation. */
    suspend fun abandon(claim: TimerClaim): Boolean = owned(claim) { due ->
        if (!finish(claim, "SCHEDULED", due)) throw TimerClaimExpired()
        true
    } == true

    /** Local effects can JOIN the same timer resource for other slots. Record external I/O as intent only. */
    suspend fun fire(claim: TimerClaim, effect: suspend DbContext.() -> Unit): Boolean = fireWhen(claim, { true }, effect)

    /** Commit a bounded local effect, FIRED history and the next generation together. Never performs a retry. */
    suspend fun fireAndSchedule(claim: TimerClaim, dueMs: Long, effect: suspend DbContext.() -> Unit): TimerOwner? {
        require(dueMs >= 0 && claim.owner.generation in 0..<Long.MAX_VALUE)
        return owned(claim) { due ->
            effect()
            currentCoroutineContext().ensureActive()
            val next = advanceOwner(claim.owner)
            insertTimer(next, dueMs)
            if (!finish(claim, "FIRED", due)) throw TimerClaimExpired()
            next
        }
    }

    /** Acquire the application's checkpoint fence before locking the timer owner. No external I/O. */
    suspend fun fireWhen(claim: TimerClaim, before: suspend DbContext.() -> Boolean,
        effect: suspend DbContext.() -> Unit): Boolean =
        owned(claim, before) { due ->
            effect()
            currentCoroutineContext().ensureActive()
            if (!finish(claim, "FIRED", due)) throw TimerClaimExpired()
            true
        } == true

    private suspend fun <T> owned(claim: TimerClaim, before: suspend DbContext.() -> Boolean = { true },
        work: suspend DbContext.(Long) -> T): T? = try {
        check(!db.inTransaction())
        validate(claim.owner.slot)
        db.timerWrite(worker = true) {
            if (!admitted()) return@timerWrite null
            // Pin the lease without taking a timer lock ahead of the application checkpoint.
            val original = liveLease(claim)
            val result = TimerTransaction.admitted(db, this@DurableTimers,
                authority ?: this@DurableTimers, claim.owner.slot) {
                // The checkpoint callback may already have written local state. Reject by rollback.
                if (!before()) throw TimerClaimExpired()
                currentCoroutineContext().ensureActive()
                if (owner(claim.owner.slot) != claim.owner) throw TimerClaimExpired()
                rememberOwner(claim.owner)
                val id = identity(claim.owner)
                if (fetchAll("SELECT 1 FROM nd_timer WHERE $where FOR UPDATE", id).isEmpty()) throw TimerClaimExpired()
                if (liveLease(claim) != original) throw TimerClaimExpired()
                currentCoroutineContext().ensureActive()
                work(original.due)
            }
            if (!withinOriginalLease(original.cutoff)) throw TimerClaimExpired()
            result
        }
    } catch (_: TimerClaimExpired) {
        null
    }

    private data class Lease(val due: Long, val cutoff: String)

    private suspend fun DbContext.liveLease(claim: TimerClaim): Lease = fetchAll("""
        SELECT due_ms,extract(epoch FROM lease_until)::text AS cutoff FROM nd_timer WHERE $where AND $liveClaim
          AND due_ms<=floor(extract(epoch FROM clock_timestamp())*1000)
    """.trimIndent(), claimArgs(claim)).singleOrNull()?.let { Lease(it.long("due_ms"), it.string("cutoff")) }
        ?: throw TimerClaimExpired()

    /** Read only on the local live writer. A closed or restored scope cannot establish absence. */
    suspend fun lookup(timer: TimerOwner, authorize: suspend () -> Boolean): AuthorityLookup<TimerStatus> {
        timer.validateLookup()
        check(!db.inTransaction()) { "Timer lookup must not join a caller transaction" }
        return authorizedAuthorityRead(authorize) { readGeneration(timer) }
    }

    suspend fun awaitTerminal(timer: TimerOwner, waitMillis: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<TimerStatus> =
        awaitTimerTerminal(waitMillis) { lookup(timer, authorize) }

    internal suspend fun readGeneration(timer: TimerOwner): AuthorityLookup<TimerStatus> = db.transaction {
        limitTimerWaits(lockMillis = 1_000, statementMillis = AUTHORITY_READ_MILLIS.toInt())
        if (proof != null) routedTimerAdmission(proof)
        else if (!timerAuthority(scope)) return@transaction AuthorityLookup.Unknown
        // A live generation detached from its owner cannot prove either a hit or a miss.
        // Historical terminal rows from a previous incarnation remain valid.
        val row = fetchAll("""
            SELECT t.due_ms,t.state,NOT EXISTS (
                SELECT FROM nd_timer h LEFT JOIN nd_timer_owner o USING(scope,slot)
                WHERE h.scope=:scope AND h.slot=:slot AND (o.slot IS NULL OR h.generation<=0 OR h.due_ms<0
                    OR (h.incarnation=o.incarnation AND h.generation>o.generation)
                    OR (h.state IN ('SCHEDULED','LEASED') AND
                        (h.incarnation,h.generation) IS DISTINCT FROM (o.incarnation,o.generation)))
            ) AS intact
            FROM (SELECT 1) anchor LEFT JOIN nd_timer t ON $where
        """.trimIndent(), identity(timer)).single()
        if (!row.boolean("intact")) throw TimerAuthorityUnavailable()
        val state = row.stringOrNull("state") ?: return@transaction AuthorityLookup.NotFound
        AuthorityLookup.Found(TimerStatus(timer, row.long("due_ms"), TimerState.valueOf(state)))
    }

    private suspend fun DbContext.admitted(): Boolean {
        limitTimerWaits()
        if (proof == null) return timerAuthority(scope)
        activationId = routedTimerAdmission(proof)
        return true
    }

    internal suspend fun prepareOwnerWrites() {
        db.limitTimerWaits()
        if (proof != null) activationId = db.routedTimerAdmission(proof)
        else if (!db.tryTimerOwnerWrite(scope)) throw TimerTransactionPaused()
    }

    internal suspend fun verifyWriteFence() {
        if (proof != null) {
            if (db.routedTimerAdmission(proof) != activationId) throw TimerAuthorityUnavailable()
        } else if (!db.tryTimerOwnerWrite(scope)) throw TimerTransactionPaused()
    }

    internal suspend fun lockExpectedOwner(expected: TimerOwner): Boolean {
        validate(expected.slot)
        val prepared = checkNotNull(currentCoroutineContext()[TimerTransaction])
        return prepared.mutate(this, null, { owner(expected.slot) == expected }, { false })
    }

    private suspend fun <R> ownerMutation(slot: String, unavailable: () -> R, stale: (R) -> Boolean,
        validateChange: () -> Unit = {}, work: suspend DbContext.() -> R): R {
        val prepared = currentCoroutineContext()[TimerTransaction]
        // Direct JOIN calls bypass EnlistedTimers.use; caught validation failures must poison the JOIN too.
        if (prepared != null) return prepared.mutate(this, slot, {
            validate(slot)
            validateChange()
            work()
        }, stale)
        validate(slot)
        validateChange()
        // A plain JOIN would acquire the migration gate after arbitrary application locks.
        check(!db.inTransaction()) { "Timer owner writes require db.transaction(timers) or a standalone call" }
        return try {
            db.timerWrite {
                if (!admitted()) return@timerWrite unavailable()
                TimerTransaction.admitted(db, this@DurableTimers, authority ?: this@DurableTimers) {
                    work().also { if (stale(it)) throw TimerOwnerRejected() }
                }
            }
        } catch (_: TimerOwnerRejected) {
            unavailable()
        }
    }

    // Compare the locked candidate with the installed lease after statement triggers, not UPDATE RETURNING alone.
    private val claimColumns = """c.slot,c.incarnation::text AS incarnation,c.generation,c.fresh::text AS token,
        c.next_version AS version,c.due_ms,c.cutoff::text AS cutoff"""

    private suspend fun DbContext.verifiedClaim(row: Row): TimerClaim {
        flushDurableWrites()
        verifyWriteFence()
        val claim = readClaim(row)
        val stored = fetchAll("""
            SELECT lease_until>clock_timestamp() AS live FROM nd_timer WHERE $where AND state='LEASED'
              AND EXISTS (SELECT 1 FROM nd_timer_owner WHERE $where)
              AND token=CAST(:token AS uuid) AND version=:version AND due_ms=:due
              AND lease_until=CAST(CAST(:cutoff AS text) AS timestamptz)
        """.trimIndent(), claimArgs(claim) + mapOf("due" to row.long("due_ms"), "cutoff" to row.string("cutoff")))
            .singleOrNull() ?: throw TimerTransactionPaused()
        if (!stored.boolean("live")) throw TimerClaimExpired()
        return claim
    }

    private suspend fun DbContext.verifyTimer(timer: TimerOwner, state: String, version: Long, due: Long) {
        checkTimer(timer, state, version, due)
        checkNotNull(currentCoroutineContext()[TimerTransaction]).evidence.generations[timer] = {
            checkTimer(timer, state, version, due)
        }
    }

    private suspend fun DbContext.checkTimer(timer: TimerOwner, state: String, version: Long, due: Long) {
        if (fetchAll("""
            SELECT 1 FROM nd_timer WHERE $where AND state=:state AND version=:version AND due_ms=:due
              AND token IS NULL AND lease_until IS NULL
        """.trimIndent(), identity(timer) + mapOf("state" to state, "version" to version, "due" to due)).size != 1)
            throw TimerTransactionPaused()
    }

    private suspend fun DbContext.finish(claim: TimerClaim, state: String, due: Long): Boolean {
        if (execute("""
            UPDATE nd_timer SET state=:state,token=NULL,lease_until=NULL,version=version+1
            WHERE $where AND $liveClaim
        """.trimIndent(), claimArgs(claim) + ("state" to state)) != 1L) return false
        verifyTimer(claim.owner, state, claim.version + 1, due)
        return true
    }

    private fun claimArgs(claim: TimerClaim) = identity(claim.owner) + mapOf("token" to claim.token, "version" to claim.version)

    // Rotation and cancellation issue a new identity without scheduling it. A later JOIN
    // can advance the owner again, but must never make this generation runnable.
    private suspend fun DbContext.rememberEmpty(timer: TimerOwner) {
        checkNotNull(currentCoroutineContext()[TimerTransaction]).evidence.generations[timer] = {
            if (fetchAll("SELECT 1 FROM nd_timer WHERE $where", identity(timer)).isNotEmpty())
                throw TimerTransactionPaused()
        }
    }

    private suspend fun DbContext.cancelTimer(old: TimerOwner) {
        val evidence = checkNotNull(currentCoroutineContext()[TimerTransaction]).evidence
        evidence.generations[old]?.invoke()
        val prior = fetchAll("""
            SELECT state,due_ms,version FROM nd_timer WHERE $where FOR UPDATE
        """.trimIndent(), identity(old)).singleOrNull() ?: return rememberEmpty(old)
        val state = prior.string("state")
        if (state == "FIRED" || state == "CANCELLED")
            return verifyTimer(old, state, prior.long("version"), prior.long("due_ms"))
        if (state != "SCHEDULED" && state != "LEASED") throw TimerTransactionPaused()
        if (execute("""
            UPDATE nd_timer SET state='CANCELLED',token=NULL,lease_until=NULL,version=version+1 WHERE $where
        """.trimIndent(), identity(old)) != 1L) throw TimerTransactionPaused()
        verifyTimer(old, "CANCELLED", prior.long("version") + 1, prior.long("due_ms"))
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

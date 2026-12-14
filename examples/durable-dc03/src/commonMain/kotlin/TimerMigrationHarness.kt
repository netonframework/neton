import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.durable.AuthorityLookup
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandIdentityConflict
import neton.durable.DurableCommands
import neton.durable.DurableTimers
import neton.durable.TimerAuthority
import neton.durable.TimerAuthorityUnavailable
import neton.durable.TimerClaim
import neton.durable.TimerMigration
import neton.durable.TimerMove
import neton.durable.TimerOwner
import neton.durable.TimerOwnerChanged
import neton.durable.TimerRetirementReceipt
import neton.durable.TimerState
import neton.durable.TimerStatus
import neton.durable.TimerTransactionPaused
import neton.durable.transaction
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@OptIn(InternalNetonApi::class)
internal suspend fun verifyTimerMigration(source: DbContext, target: DbContext) {
    val plan = TimerMove("transfer", getEnv("DC03_TIMER_MIGRATION_ID") ?: "timer-move-1",
        "timer-source-1", "timer-target-1", includeCommands = getEnv("DC03_TIMER_COMMANDS") == "1")
    val wrongMove = plan.copy(id = if (plan.id == "other") "wrong" else "other")
    val from = TimerMigration(source, plan.source)
    val to = TimerMigration(target, plan.target)
    val sourceTimers = DurableTimers(source, plan.scope)
    val targetTimers = DurableTimers(target, plan.scope)
    val routed = TimerAuthority(target, plan, from::retirementReceipt)
    suspend fun assertRetiredReplayClosed() {
        val commands = DurableCommands(source, plan.scope)
        for (id in listOf("applied", "conflict", "missing")) {
            check(runCatching { commands.lookupReceipt("timer-operator", id) { true } }
                .exceptionOrNull() is CommandEvidenceUnavailable)
        }
        for ((id, original) in listOf("applied" to "a", "conflict" to "b")) {
            for (digest in listOf(original, "c")) {
                val failure = runCatching {
                    commands.execute("timer-operator", id, digest.repeat(64), { true }) {
                        error("Retired writer entered decide")
                    }
                }.exceptionOrNull()
                check(failure is CommandEvidenceUnavailable) { "Retired command replay leaked a decision: $id ($failure)" }
                check(runCatching {
                    commands.execute("timer-operator", id, digest.repeat(64), sourceTimers, { true }) {
                        error("Retired timer writer entered decide")
                    }
                }.exceptionOrNull() is CommandEvidenceUnavailable)
            }
        }
    }
    fun claimFromEnv(slot: String): TimerClaim {
        val fields = checkNotNull(getEnv("DC03_TIMER_OLD")).split('|')
        return TimerClaim(TimerOwner(slot, fields[0], fields[1].toLong()), fields[2], fields[3].toLong())
    }
    suspend fun DbContext.record(claim: TimerClaim) {
        check(execute("INSERT INTO fixture_timer_effect(slot,token,outcome) VALUES(:slot,CAST(:token AS uuid),'FIRED')",
            mapOf("slot" to claim.owner.slot, "token" to claim.token)) == 1L)
    }
    suspend fun assertClosed(route: TimerAuthority, timer: TimerOwner) {
        check(route.lookup(timer) == AuthorityLookup.Unknown)
        if (plan.includeCommands) {
            check(runCatching { route.lookupCommand("timer-operator", "applied") { true } }
                .exceptionOrNull() is TimerAuthorityUnavailable)
        }
        check(runCatching { route.recreate(timer.slot) { error("unproven writer ran callback") } }
            .exceptionOrNull() is TimerAuthorityUnavailable)
        check(runCatching { route.claim(30_000) }.exceptionOrNull() is TimerAuthorityUnavailable)
    }
    suspend fun expectActive(timer: TimerOwner, due: Long, state: TimerState) {
        check(routed.lookup(timer) == AuthorityLookup.Found(TimerStatus(timer, due, state)))
    }
    suspend fun expectDeniedAfter(grants: Int, read: suspend (suspend () -> Boolean) -> AuthorityLookup<TimerStatus>) {
        var checks = 0
        val failure = runCatching { read { ++checks <= grants } }.exceptionOrNull()
        check(failure is CommandDenied && checks == grants + 1) { "Timer read denial after $checks checks: $failure" }
    }
    when (checkNotNull(getEnv("DC03_TIMER_STEP"))) {
        "routed-proof-http" -> routedTimerProofHttp(plan, from)
        "routed-write-http" -> routedTimerWriteHttp(target, plan)
        "caught-owner-input" -> verifyCaughtOwnerInput(source, sourceTimers)
        "reject-claim-owner-drift" -> {
            val failure = runCatching { routed.claimSlot("pending", 30_000) }.exceptionOrNull()
            check(failure is TimerTransactionPaused) { "Expected a paused timer claim, got $failure" }
        }
        "reject-checkpoint-owner", "reject-checkpoint-timer" -> {
            val saga = "a".repeat(32)
            val table = if (getEnv("DC03_TIMER_STEP") == "reject-checkpoint-owner") "nd_timer_owner" else "nd_timer"
            val failure = runCatching {
                source.transaction {
                    val key = mapOf("slot" to "$saga:reserve")
                    execute("INSERT INTO nd_timer_owner(scope,slot,generation) VALUES('checkout-reconcile',:slot,1)", key)
                    execute("""
                        INSERT INTO nd_timer(scope,slot,incarnation,generation,due_ms,state,token,lease_until)
                        SELECT scope,slot,incarnation,generation,0,'LEASED',gen_random_uuid(),clock_timestamp()
                        FROM nd_timer_owner WHERE scope='checkout-reconcile' AND slot=:slot
                    """.trimIndent(), key)
                    CheckoutForwardTimers.capture(this, saga)
                }
            }.exceptionOrNull()
            check(failure is IllegalStateException && failure.message == "Checkout relation changed during activation: $table")
        }
        "reject-reserve" -> {
            val failure = runCatching { to.reserve(plan) }.exceptionOrNull()
            check(failure is IllegalStateException && failure.message == "Timer reservation evidence changed")
            check(to.reservation(plan) == null)
        }
        "reject-freeze" -> {
            val failure = runCatching { from.freeze(plan, to::reservation) }.exceptionOrNull()
            check(failure is IllegalStateException && failure.message == "Timer retirement evidence changed")
            check(from.retirement(plan) == null)
        }
        "reject-activate" -> {
            val failure = runCatching { to.activate(plan, from::retirement) }.exceptionOrNull()
            check(failure is IllegalStateException && failure.message == "Timer activation evidence changed")
            check(to.activationReceipt(plan) == null && to.reservation(plan) == plan)
        }
        "prepare" -> {
            check(to.reserve(plan))
            check(!to.reserve(wrongMove))
            check(targetTimers.claim(30_000) == null)
            val scheduled = checkNotNull(sourceTimers.schedule(sourceTimers.recreate("finished"), 0))
            check(sourceTimers.lookup(scheduled) { true } == AuthorityLookup.Found(TimerStatus(scheduled, 0, TimerState.SCHEDULED)))
            check(sourceTimers.lookup(scheduled.copy(generation = scheduled.generation + 1)) { true } == AuthorityLookup.NotFound)
            val finished = checkNotNull(sourceTimers.claim(30_000))
            check(finished.owner == scheduled)
            val leased = AuthorityLookup.Found(TimerStatus(scheduled, 0, TimerState.LEASED))
            var checks = 0
            check(sourceTimers.awaitTerminal(scheduled, 0) { ++checks <= 2 } == leased && checks == 2)
            for (grants in 0..1) expectDeniedAfter(grants) { sourceTimers.lookup(scheduled, it) }
            expectDeniedAfter(2) { sourceTimers.awaitTerminal(scheduled, 5_000, it) }
            var future: TimerOwner? = null
            checks = 0
            // Commit between snapshots, without sleeping or relying on a notification.
            val fired = sourceTimers.awaitTerminal(scheduled, 5_000) {
                check(!source.inTransaction())
                if (++checks == 3) {
                    check(sourceTimers.fireWhen(finished, {
                        future = transaction(sourceTimers) { it.recreate("future") }
                        true
                    }) {
                        transaction(sourceTimers) { it.schedule(checkNotNull(future), Long.MAX_VALUE) }
                    })
                }
                true
            }
            check(checks == 4 && fired == AuthorityLookup.Found(TimerStatus(scheduled, 0, TimerState.FIRED)))
            check(sourceTimers.lookup(scheduled) { true } == fired)
            check(!sourceTimers.fire(finished) { error("Local wait replayed a fired timer") })
            val draining = sourceTimers.recreate("draining") {
                transaction(sourceTimers) { check(it.matchesOwner(finished.owner)) }
            }
            checkNotNull(sourceTimers.schedule(draining, 0))
            checkNotNull(sourceTimers.schedule(sourceTimers.recreate("pending"), 0))
            check(sourceTimers.claim(60_000)?.owner?.slot == "draining")
            check(sourceTimers.claim(60_000)?.owner?.slot == "pending")
            val key = checkNotNull(sourceTimers.schedule(sourceTimers.recreate("receipt-key"), Long.MAX_VALUE))
            if (plan.includeCommands) {
                val commands = DurableCommands(source, plan.scope)
                val actor = "timer-operator"
                val applied = commands.execute(actor, "applied", "a".repeat(64), sourceTimers, { true }) {
                    check(it.matchesOwner(key))
                    CommandDecision.APPLIED
                }
                val conflict = commands.execute(actor, "conflict", "b".repeat(64), sourceTimers, { true }) {
                    check(!it.matchesOwner(key.copy(generation = 0)))
                    CommandDecision.CONFLICT
                }
                check(applied.decision == CommandDecision.APPLIED && conflict.decision == CommandDecision.CONFLICT)
                check(commands.lookupAudit(actor, "applied") { true }?.receipt == applied)
                // Same identity, different scope and decision: never part of this move.
                DurableCommands(source, "other").execute(actor, "applied", "a".repeat(64), { true }) {
                    CommandDecision.CONFLICT
                }
            }
            expectNoUpgrade(source, from, plan, key)
            val leases = "SELECT token::text AS token FROM nd_timer WHERE state='LEASED' ORDER BY slot"
            val original = source.fetchAll(leases).map { it.string("token") }
            check(original.size == 2)
            check(source.execute("UPDATE nd_timer_owner SET generation=generation+1 WHERE slot='pending'") == 1L)
            try {
                check(from.freeze(plan, to::reservation) == null)
                check(from.retirementReceipt(plan) == null)
                check(source.fetchAll(leases).map { it.string("token") } == original)
            } finally {
                check(source.execute("UPDATE nd_timer_owner SET generation=generation-1 WHERE slot='pending'") == 1L)
            }
            assertClosed(routed, key)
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
        "blocked-freeze" -> {
            check(runCatching { from.freeze(plan, to::reservation) }.exceptionOrNull()
                ?.isPostgresLockUnavailable() == true)
            check(from.retirementReceipt(plan) == null)
        }
        "blocked-local-schedule", "blocked-default-schedule" -> {
            val key = TimerOwner("receipt-key", checkNotNull(getEnv("DC03_TIMER_WRITE_KEY")), 1)
            check(runCatching {
                if (getEnv("DC03_TIMER_STEP") == "blocked-local-schedule") {
                    check(source.fetchAll("SHOW lock_timeout").single().string("lock_timeout") == "150ms")
                }
                sourceTimers.schedule(key, 0)
            }.exceptionOrNull()?.isPostgresLockUnavailable() == true)
        }
        "standby" -> {
            if (plan.includeCommands) {
                assertRetiredReplayClosed()
                for (database in listOf(source, target)) {
                    val commands = DurableCommands(database, plan.scope)
                    for (id in listOf("applied", "new")) {
                        check(runCatching { commands.lookup("timer-operator", id, "a".repeat(64)) { true } }
                            .exceptionOrNull() is CommandEvidenceUnavailable)
                    }
                    val failure = runCatching {
                        DurableCommands(database, plan.scope).execute("timer-operator", "new", "d".repeat(64), { true }) {
                            error("Non-authoritative decision admitted")
                        }
                    }.exceptionOrNull()
                    check(failure is TimerTransactionPaused)
                }
            }
            val transfer = checkNotNull(from.retirement(plan))
            // Recompute a valid wire digest so rejection must come from owner/row consistency.
            val bad = source.fetchAll("""
                SELECT jsonb_set(CAST(:rows AS jsonb),ARRAY['owners',(ord-1)::text,'generation'],'2'::jsonb)::text AS snapshot
                FROM jsonb_array_elements(CAST(:rows AS jsonb)->'owners') WITH ORDINALITY AS o(item,ord)
                WHERE item->>'slot'='pending'
            """.trimIndent(), mapOf("rows" to transfer.snapshot)).single().string("snapshot")
            val digest = source.fetchAll("""
                SELECT encode(sha256(convert_to(:data,'UTF8')),'hex') AS digest
            """.trimIndent(), mapOf("data" to "neton-timer-move-v1:${Json.encodeToString(plan)}:$bad")).single().string("digest")
            val failure = runCatching { to.activate(plan) { transfer.copy(snapshot = bad, digest = digest) } }.exceptionOrNull()
            check(failure is IllegalStateException && failure.message == "Invalid timer transfer history")
            check(to.activationReceipt(plan) == null && to.reservation(plan) == plan)
            check(target.fetchAll("SELECT 1 FROM nd_timer_owner UNION ALL SELECT 1 FROM nd_timer").isEmpty())
            val old = claimFromEnv("pending").owner
            val proof = checkNotNull(from.retirementReceipt(plan))
            assertClosed(routed, old)
            assertClosed(TimerAuthority(source, plan, from::retirementReceipt), old)
            val unprovisioned = plan.copy(scope = "unprovisioned")
            assertClosed(TimerAuthority(target, unprovisioned) { proof.copy(move = it) }, old)
        }
        "late-matching", "late-retirement", "late-digest" -> {
            val stage = getEnv("DC03_TIMER_STEP")
            val result = to.activate(plan) {
                val proof = checkNotNull(from.retirement(it))
                val delayed = when (stage) {
                    "late-retirement" -> proof.copy(retirementId = "00000000-0000-0000-0000-000000000000")
                    "late-digest" -> {
                        val rows = proof.snapshot + " "
                        val digest = source.fetchAll("SELECT encode(sha256(convert_to(:data,'UTF8')),'hex') AS digest",
                            mapOf("data" to "neton-timer-move-v1:${Json.encodeToString(plan)}:$rows")).single().string("digest")
                        proof.copy(snapshot = rows, digest = digest)
                    }
                    else -> proof
                }
                source.fetchAll("SELECT id FROM timer_fire_gate WHERE id=1 FOR UPDATE")
                delayed
            }
            val winner = checkNotNull(to.activationReceipt(plan))
            check(result == if (stage == "late-matching") winner.receiptId else null)
        }
        "activate" -> {
            if (to.activationReceipt(plan) == null)
                check(to.activate(plan) { from.retirement(it)?.copy(digest = "0".repeat(64)) } == null)
            println(checkNotNull(to.activate(plan, from::retirement)))
        }
        "activation-proof" -> println(to.activationReceipt(plan)?.let { Json.encodeToString(it) } ?: "NOT_FOUND")
        "restore-target" -> {
            val original = claimFromEnv("pending").owner
            val sealed = TimerAuthority(target, plan) { error("sealed target polled source") }
            assertClosed(sealed, original)
            check(targetTimers.claimSlot(original.slot, 30_000) == null)
            check(to.activationReceipt(plan) == null && to.reservation(plan) == null && !to.reserve(plan))
            check(to.activate(plan) { error("sealed target polled source") } == null)
        }
        "restore-source" -> {
            check(from.retirementReceipt(plan) == null && from.retirement(plan) == null)
            check(from.freeze(plan) { error("sealed source polled target") } == null)
            check(sourceTimers.claim(30_000) == null)
        }
        "busy" -> assertClosed(routed, claimFromEnv("pending").owner)
        "command-blocked", "command-rollback", "command-without-ack", "reject-command", "reject-audit" -> {
            val stage = getEnv("DC03_TIMER_STEP")
            var reads = 0
            val authority = TimerAuthority(target, plan) {
                reads++
                check(!target.inTransaction() && reads == 1)
                from.retirementReceipt(it)
            }
            val failure = runCatching {
                authority.executeCommand("timer-operator", "new", "d".repeat(64), { true }) { enlisted ->
                    val owner = enlisted.recreate("command-after-move")
                    transaction<Unit>(authority) { joined ->
                        check(joined === enlisted)
                        joined.schedule(owner, Long.MAX_VALUE)
                        if (stage == "command-blocked") {
                            val limits = fetchAll("""
                                SELECT current_setting('lock_timeout') AS lock, current_setting('statement_timeout') AS statement
                            """.trimIndent()).single()
                            check(limits.string("lock") == "150ms" && limits.string("statement") == "900ms")
                            joined.recreate("receipt-key")
                        }
                    }
                    if (stage == "command-rollback") {
                        val stale = runCatching { transaction(authority) { it.cancel(owner) } }.exceptionOrNull()
                        check(stale is TimerOwnerChanged)
                    }
                    CommandDecision.APPLIED
                }
            }.exceptionOrNull()
            check(reads == 1)
            when (stage) {
                "command-blocked" -> check(failure?.isPostgresLockUnavailable() == true)
                "command-rollback" -> check(failure is TimerOwnerChanged)
                "reject-command" -> check(failure is TimerTransactionPaused)
                "reject-audit" -> check(failure is CommandEvidenceUnavailable)
                else -> if (failure != null) throw failure
            }
        }
        "command-after-restart" -> {
            assertRetiredReplayClosed()
            val retired = DurableCommands(source, plan.scope)
            for (id in listOf("applied", "new")) {
                check(runCatching { retired.lookupAudit("timer-operator", id) { true } }
                    .exceptionOrNull() is CommandEvidenceUnavailable)
                var checks = 0
                check(runCatching { routed.lookupCommandAudit("timer-operator", id) { ++checks < 3 } }
                    .exceptionOrNull() is CommandDenied && checks == 3)
            }
            check(runCatching { retired.lookup("timer-operator", "new", "d".repeat(64)) { true } }
                .exceptionOrNull() is CommandEvidenceUnavailable)
            val receipt = checkNotNull(routed.lookupCommand("timer-operator", "new") { true })
            check(routed.lookupCommandAudit("timer-operator", "new") { true }?.receipt == receipt)
            check(routed.lookupCommandAudit("another-operator", "new") { true } == null)
            check(routed.lookupCommand("timer-operator", "new", "d".repeat(64)) { true } == receipt)
            check(routed.lookupCommand("another-operator", "new") { true } == null)
            var polled = false
            val denied = TimerAuthority(target, plan) { polled = true; from.retirementReceipt(it) }
            check(runCatching { denied.lookupCommand("timer-operator", "new") { false } }
                .exceptionOrNull() is CommandDenied && !polled)
            check(receipt.decision == CommandDecision.APPLIED)
            check(routed.executeCommand("timer-operator", "new", "d".repeat(64), { true }) {
                error("Replayed new command after lost response")
            } == receipt)
        }
        "write-without-ack" -> {
            val previous = TimerOwner("receipt-key", checkNotNull(getEnv("DC03_TIMER_WRITE_KEY")), 1)
            // Deliberately discard the acknowledgement. A later process knows only the original key.
            routed.schedule(previous, Long.MAX_VALUE - 1)
        }
        "claim-fair" -> {
            val blocked = checkNotNull(routed.schedule(routed.recreate("fair-a"), 0))
            val healthy = checkNotNull(routed.schedule(routed.recreate("fair-b"), 0))
            var proofs = 0
            val worker = TimerAuthority(target, plan) {
                check(!target.inTransaction() && it == plan)
                proofs++
                from.retirementReceipt(it)
            }
            repeat(2) {
                check(runCatching { worker.claim(30_000) }.exceptionOrNull() is TimerTransactionPaused)
            }
            check(runCatching { worker.claimSlot(blocked.slot, 30_000) }.exceptionOrNull() is TimerTransactionPaused)
            val ticket = checkNotNull(worker.claim(30_000))
            check(ticket.owner == healthy && proofs == 4)
            check(worker.fire(ticket) { record(ticket) })
            target.execute("DROP TRIGGER skip_fair_claim ON nd_timer")
            val repaired = checkNotNull(worker.claim(30_000))
            check(repaired.owner == blocked && worker.fire(repaired) { record(repaired) })
            check(worker.claim(30_000) == null && proofs == 8)
        }
        "verify" -> {
            val receipt = checkNotNull(getEnv("DC03_TIMER_RECEIPT"))
            check(to.activate(plan) { error("original activation is already committed") } == receipt)
            check(!to.reserve(wrongMove))
            val stale = claimFromEnv("pending")
            val proof = checkNotNull(from.retirementReceipt(plan))
            check(sourceTimers.lookup(stale.owner) { true } == AuthorityLookup.Unknown)
            check(sourceTimers.awaitTerminal(stale.owner, 0) { true } == AuthorityLookup.Unknown)
            val wrongProof = TimerAuthority(target, plan) { proof.copy(digest = "0".repeat(64)) }
            check(wrongProof.lookup(stale.owner) { true } == AuthorityLookup.Unknown)
            check(wrongProof.awaitTerminal(stale.owner, 0) { true } == AuthorityLookup.Unknown)
            assertClosed(TimerAuthority(target, wrongMove) { proof.copy(move = it) }, stale.owner)
            assertClosed(TimerAuthority(target, plan) { proof.copy(move = wrongMove) }, stale.owner)
            assertClosed(TimerAuthority(target, plan) { proof.copy(retirementId = "00000000-0000-0000-0000-000000000000") }, stale.owner)
            assertClosed(TimerAuthority(target, plan) { proof.copy(digest = "0".repeat(64)) }, stale.owner)
            assertClosed(TimerAuthority(target, plan) { error("source unreachable") }, stale.owner)
            check(TimerAuthority(target, plan) { delay(60_000); proof }.lookup(stale.owner) == AuthorityLookup.Unknown)
            val cancelled = TimerAuthority(target, plan) { throw CancellationException("proof cancelled") }
            check(runCatching { cancelled.lookup(stale.owner) }.exceptionOrNull() is CancellationException)
            check(runCatching { cancelled.claim(30_000) }.exceptionOrNull() is CancellationException)
            target.transaction {
                var polled = false
                val nested = TimerAuthority(target, plan) { polled = true; proof }
                check(runCatching { nested.lookup(stale.owner) }.exceptionOrNull() is IllegalStateException)
                check(runCatching { nested.claim(30_000) }.exceptionOrNull() is IllegalStateException)
                check(!polled)
            }
            val written = TimerOwner("receipt-key", checkNotNull(getEnv("DC03_TIMER_WRITE_KEY")), 2)
            expectActive(written, Long.MAX_VALUE - 1, TimerState.SCHEDULED)
            expectActive(written.copy(generation = 1), Long.MAX_VALUE, TimerState.CANCELLED)
            check(routed.lookup(written.copy(generation = 3)) == AuthorityLookup.NotFound)
            check(routed.schedule(written.copy(generation = 1), Long.MAX_VALUE - 2) == null)
            expectActive(written, Long.MAX_VALUE - 1, TimerState.SCHEDULED)
            var proofs = 0
            val observed = TimerAuthority(target, plan) {
                check(!target.inTransaction() && it == plan)
                proofs++
                from.retirementReceipt(it)
            }
            val scheduled = AuthorityLookup.Found(TimerStatus(written, Long.MAX_VALUE - 1, TimerState.SCHEDULED))
            check(observed.lookup(written) { true } == scheduled)
            check(observed.lookup(written.copy(generation = 3)) { true } == AuthorityLookup.NotFound)
            proofs = 0
            check(observed.awaitTerminal(written, 0) { true } == scheduled && proofs == 1)
            for (grants in 0..2) {
                proofs = 0
                expectDeniedAfter(grants) { observed.lookup(written, it) }
                check(proofs == if (grants == 0) 0 else 1)
            }
            proofs = 0
            expectDeniedAfter(4) { observed.awaitTerminal(written, 5_000, it) }
            check(proofs == 2)
            // The second proof request is outside the read transaction. Cancel the exact
            // generation there and require the next snapshot to return its terminal history.
            proofs = 0
            val changing = TimerAuthority(target, plan) {
                check(!target.inTransaction() && it == plan)
                if (++proofs == 2) check(routed.cancel(written) == written.copy(generation = 3))
                from.retirementReceipt(it)
            }
            val terminal = changing.awaitTerminal(written, 5_000) { true }
            check(proofs == 2 && terminal == AuthorityLookup.Found(TimerStatus(written, Long.MAX_VALUE - 1, TimerState.CANCELLED)))
            expectActive(written, Long.MAX_VALUE - 1, TimerState.CANCELLED)
            check(!sourceTimers.fire(stale) { error("retired source") })
            expectActive(stale.owner, 0, TimerState.SCHEDULED)
            val live = checkNotNull(routed.claimSlot("pending", 30_000))
            check(live.owner == stale.owner && live.token != stale.token && live.version > stale.version)
            check(!routed.abandon(stale) && routed.renew(stale, 30_000) == null)
            check(!routed.fire(stale) { error("old token imported") })
            val refused = runCatching {
                routed.fire(live) {
                    record(live)
                    transaction(routed) { it.cancel(live.owner) }
                }
            }.exceptionOrNull()
            check(refused is IllegalStateException && refused.message == "Only lease settlement may change the firing timer")
            expectActive(live.owner, 0, TimerState.LEASED)
            check(target.fetchAll("SELECT 1 FROM fixture_timer_effect WHERE slot='pending'").isEmpty())
            var cycleOwner: TimerOwner? = null
            check(routed.fire(live) {
                record(live)
                cycleOwner = transaction(routed) { it.recreate("cycle") }
            })
            check(!routed.fire(live) { error("duplicate effect") } && routed.claim(30_000) == null)
            expectActive(live.owner, 0, TimerState.FIRED)
            val cycle = checkNotNull(routed.schedule(checkNotNull(cycleOwner), 0))
            val ticket = checkNotNull(routed.claimSlot("cycle", 30_000))
            check(ticket.owner == cycle)
            val next = checkNotNull(routed.fireAndSchedule(ticket, Long.MAX_VALUE) {})
            check(next == cycle.copy(generation = cycle.generation + 1))
            check(routed.fireAndSchedule(ticket, 0) { error("duplicate cycle") } == null)
            expectActive(cycle, 0, TimerState.FIRED)
            expectActive(next, Long.MAX_VALUE, TimerState.SCHEDULED)
            val replacement = checkNotNull(routed.schedule(routed.recreate("pending"), Long.MAX_VALUE))
            check(replacement.generation == live.owner.generation && replacement.incarnation != live.owner.incarnation)
            check(routed.cancel(live.owner) == null)
            expectActive(replacement, Long.MAX_VALUE, TimerState.SCHEDULED)
            expectActive(live.owner, 0, TimerState.FIRED)
            proofs = 0
            check(observed.awaitTerminal(live.owner, 5_000) { true } ==
                AuthorityLookup.Found(TimerStatus(live.owner, 0, TimerState.FIRED)) && proofs == 1)
            check(observed.lookup(replacement) { true } ==
                AuthorityLookup.Found(TimerStatus(replacement, Long.MAX_VALUE, TimerState.SCHEDULED)))
            check(target.fetchAll("SELECT token::text AS token FROM fixture_timer_effect WHERE slot='pending'")
                .single().string("token") == live.token)
        }
        else -> error("Unknown timer migration step")
    }
}

private fun routedTimerProofHttp(plan: TimerMove, from: TimerMigration) {
    val auth = "Bearer " + checkNotNull(getEnv("DC03_TIMER_HTTP_TOKEN"))
    val port = checkNotNull(getEnv("DC03_TIMER_HTTP_PORT")).toInt()
    Neton.run(emptyArray()) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text("timer-proof") }
            post("/timer-routed/retirement") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    return@post ctx.response.text("unauthorized")
                }
                val move = Json.decodeFromString<TimerMove>(ctx.request.text())
                val receipt = if (move == plan) from.retirementReceipt(move) else null
                if (receipt == null) {
                    ctx.response.status = HttpStatus.NOT_FOUND
                    ctx.response.text("NOT_FOUND")
                } else ctx.response.text(Json.encodeToString(receipt))
            }
        }
    }
}

@Serializable
private data class RoutedTimerWrite(val key: String, val expected: TimerOwner, val dueMs: Long, val rollback: Boolean = false)

@Serializable
private data class RoutedTimerView(val timer: TimerOwner, val dueMs: Long, val state: String)

@Serializable
private data class RoutedTimerCommand(val actor: String, val commandId: String, val digest: String? = null,
    val replay: Boolean, val audit: Boolean = false)

private class FixtureRoutedTimerRollback : Exception()

private suspend fun routedTimerWriteHttp(target: DbContext, plan: TimerMove) {
    val auth = "Bearer " + checkNotNull(getEnv("DC03_TIMER_HTTP_TOKEN"))
    val port = checkNotNull(getEnv("DC03_TIMER_HTTP_PORT")).toInt()
    val peer = checkNotNull(getEnv("DC03_TIMER_HTTP_PEER"))
    val client = HttpClient.create { }
    val authority = TimerAuthority(target, plan) { move ->
        check(!target.inTransaction()) { "Retirement proof requested from inside the business transaction" }
        val response = client.request(HttpClientRequest(HttpClientMethod.Post, "$peer/timer-routed/retirement",
            HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(Json.encodeToString(move))))
        when (response.statusCode) {
            200 -> Json.decodeFromString<TimerRetirementReceipt>(response.body)
            404 -> null
            else -> error("Pinned timer source unavailable")
        }
    }
    try {
        Neton.run(emptyArray()) {
            http { this.port = port }
            routing {
                get("/ready") { it.response.text("timer-write") }
                if (plan.includeCommands) post("/timer-routed/command") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    val input = Json.decodeFromString<RoutedTimerCommand>(ctx.request.text())
                    try {
                        if (input.audit) {
                            check(!input.replay && input.digest == null)
                            val audit = authority.lookupCommandAudit(input.actor, input.commandId) { true }
                            if (audit == null) {
                                ctx.response.status = HttpStatus.NOT_FOUND
                                return@post ctx.response.text("NOT_FOUND")
                            }
                            return@post ctx.response.text(Json.encodeToString(audit))
                        }
                        val receipt = if (input.replay) {
                            authority.executeCommand(input.actor, input.commandId, checkNotNull(input.digest), { true }) {
                                error("Migrated command replay entered decide")
                            }
                        } else if (input.digest == null) {
                            authority.lookupCommand(input.actor, input.commandId) { true }
                        } else {
                            authority.lookupCommand(input.actor, input.commandId, input.digest) { true }
                        }
                        if (receipt == null) {
                            ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text("NOT_FOUND")
                        } else ctx.response.text(Json.encodeToString(receipt))
                    } catch (_: CommandIdentityConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ID_CONFLICT")
                    } catch (_: CommandEvidenceUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    } catch (_: TimerAuthorityUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    }
                }
                post("/timer-routed/write") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    val input = Json.decodeFromString<RoutedTimerWrite>(ctx.request.text())
                    try {
                        val owner = target.transaction(authority) {
                            check(execute("INSERT INTO fixture_routed_timer_write(write_key,due_ms) VALUES (:key,:due)",
                                mapOf("key" to input.key, "due" to input.dueMs)) == 1L)
                            val scheduled = transaction(authority) { timers -> timers.schedule(input.expected, input.dueMs) }
                            if (input.rollback) throw FixtureRoutedTimerRollback()
                            scheduled
                        }
                        ctx.response.text(Json.encodeToString(owner))
                    } catch (_: FixtureRoutedTimerRollback) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ROLLED_BACK")
                    } catch (_: TimerOwnerChanged) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("STALE_OWNER")
                    } catch (_: TimerAuthorityUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    }
                }
                post("/timer-routed/lookup") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    when (val result = authority.lookup(Json.decodeFromString<TimerOwner>(ctx.request.text()))) {
                        is AuthorityLookup.Found -> {
                            val timer = result.value
                            ctx.response.text(Json.encodeToString(RoutedTimerView(timer.timer, timer.dueMs, timer.state.name)))
                        }
                        AuthorityLookup.NotFound -> {
                            ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text("NOT_FOUND")
                        }
                        AuthorityLookup.Unknown -> {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("UNKNOWN")
                        }
                    }
                }
            }
        }
    } finally {
        client.close()
    }
}

private suspend fun verifyCaughtOwnerInput(source: DbContext, timers: DurableTimers) {
    for (operation in listOf("schedule", "cancel", "recreate", "retire")) {
        var caught: IllegalArgumentException? = null
        val failure = runCatching {
            source.transaction(timers) { outer ->
                val slot = "invalid-$operation"
                check(execute("INSERT INTO fixture_timer_effect(slot,token,outcome) VALUES(:slot,gen_random_uuid(),'TEST')",
                    mapOf("slot" to slot)) == 1L)
                val owner = outer.recreate(slot)
                transaction(timers) { joined ->
                    check(joined === outer)
                    val scheduled = joined.schedule(owner, 0)
                    // Catch inside the JOIN so neither transaction block sees an escaping exception.
                    try {
                        when (operation) {
                            "schedule" -> timers.schedule(scheduled, -1)
                            "cancel" -> timers.cancel(scheduled.copy(generation = Long.MAX_VALUE))
                            "recreate" -> timers.recreate("")
                            "retire" -> timers.retire(scheduled.copy(slot = ""), { true }) { }
                        }
                    } catch (invalid: IllegalArgumentException) {
                        caught = invalid
                    }
                    Unit
                }
            }
        }.exceptionOrNull()
        check(caught != null && failure === caught) { "Caught $operation validation did not abort the outer transaction: $failure" }
    }
}

private suspend fun expectNoUpgrade(source: DbContext, migration: TimerMigration, plan: TimerMove, key: TimerOwner) {
    val timers = DurableTimers(source, plan.scope)
    check(timers.schedule(key.copy(generation = 0), 0) == null)
    source.transaction(timers) { enlisted ->
        check(!enlisted.matchesOwner(key.copy(generation = 0)))
        val settings = fetchAll("SELECT current_setting('lock_timeout') AS lock, current_setting('statement_timeout') AS statement").single()
        check(settings.string("lock") == "150ms" && settings.string("statement") == "900ms")
        var polled = false
        val failure = runCatching { migration.freeze(plan) { polled = true; plan } }
            .exceptionOrNull()
        check(failure is IllegalStateException && !polled)
    }
}

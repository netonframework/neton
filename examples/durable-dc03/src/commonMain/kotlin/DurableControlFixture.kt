import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.database.api.DbTransactionBridgeApi
import neton.database.api.markTransactionRollbackOnly
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandIdentityConflict
import neton.durable.DurableCommands
import neton.durable.DurableStoragePaused
import neton.durable.DurableTimers
import neton.durable.TimerClaim
import neton.durable.TimerOwner
import neton.durable.TimerOwnerChanged
import neton.durable.TimerTransactionPaused
import neton.durable.transaction
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
private data class ControlCommand(val id: String, val owner: TimerOwner, val reason: String, val action: String = "cancel")

@Serializable
private data class PreparedTimerProbe(val owner: TimerOwner, val mode: String = "commit")

@Serializable
private data class TimerBridgeSession(val pid: Int, val xid: String)

@Serializable
private data class PreparedTimerReply(val owner: TimerOwner, val outer: TimerBridgeSession, val joined: TimerBridgeSession)

private class PreparedTimerRollback : Exception()

private suspend fun DbContext.timerBridgeSession(): TimerBridgeSession {
    val row = fetchAll("SELECT pg_backend_pid() AS pid,txid_current()::text AS xid").single()
    return TimerBridgeSession(row.int("pid"), row.string("xid"))
}

@OptIn(DbTransactionBridgeApi::class)
internal fun durableControlFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val timers = DurableTimers(db, "fixture")
    val commands = DurableCommands(db, "fixture")
    suspend fun allowed(): Boolean = db.fetchAll("SELECT allowed FROM fixture_operator WHERE id='operator'").single().boolean("allowed")

    Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text("control") }
            post("/control/plain-command") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    return@post ctx.response.text("unauthorized")
                }
                val rejected = IllegalStateException("joined operation failed")
                val childAt = db.fetchAll("SELECT child_at FROM fixture_decision").single().string("child_at")
                var checks = 0
                var leftChild = false
                suspend fun authorize(): Boolean {
                    val granted = allowed()
                    // Skip preflight; the next check runs after reserving the command key.
                    if (granted && childAt == "authorize" && ++checks == 2) {
                        leftChild = true
                        leavePendingBridgeChild()
                    }
                    return granted
                }
                try {
                    val result = commands.execute("operator", ctx.request.text(), "b".repeat(64), ::authorize) {
                        val row = fetchAll("UPDATE fixture_decision SET effects=effects+1 RETURNING abort_join").single()
                        if (row.boolean("abort_join")) {
                            markTransactionRollbackOnly(rejected)
                            fetchAll("SELECT nextval('fixture_failed_join')")
                        }
                        if (childAt == "decide") {
                            fetchAll("SELECT nextval('fixture_child_decision')")
                            leftChild = true
                            leavePendingBridgeChild()
                        }
                        CommandDecision.APPLIED
                    }
                    ctx.response.text(Json.encodeToString(result))
                } catch (_: CommandEvidenceUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                } catch (failure: IllegalStateException) {
                    val reason = when {
                        failure === rejected -> "ROLLBACK_ONLY"
                        leftChild && failure.message == "Durable transaction has unfinished child jobs" -> "UNFINISHED_CHILD"
                        else -> throw failure
                    }
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text(reason)
                }
            }
            post("/control/prepared-timer") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    return@post ctx.response.text("unauthorized")
                }
                var mode = ""
                var caughtStale = false
                var caughtForeign = false
                var caughtEscaped = false
                try {
                    val probe = Json.decodeFromString<PreparedTimerProbe>(ctx.request.text())
                    mode = probe.mode
                    val direct = mode in setOf("plain-recreate", "plain-schedule", "plain-cancel", "plain-retire")
                    require(direct || mode in setOf("commit", "cancel", "recreate", "retire", "rollback", "catch-stale",
                        "unprepared", "escaped", "foreign", "child", "unfinished-child",
                        "catch-foreign-cancel", "catch-foreign-join", "catch-escaped"))
                    val expired = if (mode == "catch-escaped") db.transaction(timers) { it } else null
                    val result = when (mode) {
                        "plain-recreate", "plain-schedule", "plain-cancel", "plain-retire" -> db.transaction {
                            when (mode) {
                                "plain-recreate" -> timers.recreate(probe.owner.slot) {
                                    fetchAll("SELECT nextval('fixture_timer_bridge_entered')")
                                }
                                "plain-schedule" -> timers.schedule(probe.owner, 0)
                                "plain-cancel" -> timers.cancel(probe.owner)
                                else -> timers.retire(probe.owner, {
                                    fetchAll("SELECT nextval('fixture_timer_bridge_entered')")
                                    true
                                }, {})
                            }
                            throw AssertionError("Plain transaction admitted a timer owner write")
                        }
                        "unprepared" -> db.transaction {
                            db.transaction(timers) { throw AssertionError("Unprepared transaction reached its block") }
                        }
                        "escaped" -> {
                            val escaped = db.transaction(timers) { it }
                            escaped.cancel(probe.owner)
                            throw AssertionError("Escaped timer capability was accepted")
                        }
                        "foreign" -> db.transaction(timers) {
                            db.transaction(DurableTimers(db, "other")) { throw AssertionError("Foreign timer scope reached its block") }
                        }
                        "child" -> db.transaction(timers) { enlisted ->
                            supervisorScope { async { enlisted.cancel(probe.owner) }.await() }
                            throw AssertionError("Child coroutine used a timer capability")
                        }
                        else -> db.transaction(timers) { enlisted ->
                            // nextval survives a rollback and proves whether the business block was entered.
                            fetchAll("SELECT nextval('fixture_timer_bridge_entered')")
                            check(execute("UPDATE fixture_timer_bridge_owner SET writes=writes+1 WHERE slot=:slot",
                                mapOf("slot" to probe.owner.slot)) == 1L)
                            val outer = timerBridgeSession()
                            val joinedReply = db.transaction(timers) { joined ->
                                check(enlisted === joined) { "Nested timer bridge replaced its capability" }
                                val joinedSession = timerBridgeSession()
                                val next = when (mode) {
                                    "cancel" -> joined.cancel(probe.owner)
                                    "recreate" -> joined.recreate(probe.owner.slot)
                                    "retire" -> {
                                        joined.retire(probe.owner, canArchive = { true }) {
                                            check(execute("UPDATE fixture_timer_bridge_owner SET writes=writes+10 WHERE slot=:slot",
                                                mapOf("slot" to probe.owner.slot)) == 1L)
                                        }
                                        val owner = fetchAll("""
                                            SELECT incarnation::text AS incarnation,generation FROM nd_timer_owner
                                            WHERE scope='fixture' AND slot=:slot
                                        """.trimIndent(), mapOf("slot" to probe.owner.slot)).single()
                                        TimerOwner(probe.owner.slot, owner.string("incarnation"), owner.long("generation"))
                                    }
                                    else -> joined.schedule(probe.owner, Long.MAX_VALUE)
                                }
                                if (mode == "catch-stale") {
                                    try {
                                        joined.cancel(probe.owner)
                                        throw AssertionError("Stale timer owner was accepted")
                                    } catch (_: TimerOwnerChanged) {
                                        caughtStale = true
                                        fetchAll("SELECT nextval('fixture_timer_bridge_stale_caught')")
                                    }
                                }
                                PreparedTimerReply(next, outer, joinedSession)
                            }
                            if (mode == "rollback") throw PreparedTimerRollback()
                            if (expired != null) {
                                // The owner is current; only the capability belongs to a completed transaction.
                                check(expired !== enlisted)
                                try {
                                    expired.cancel(joinedReply.owner)
                                    throw AssertionError("Expired timer capability cancelled the new generation")
                                } catch (_: IllegalStateException) {
                                    caughtEscaped = true
                                    fetchAll("SELECT nextval('fixture_timer_escaped_caught')")
                                }
                            }
                            if (mode == "catch-foreign-cancel" || mode == "catch-foreign-join") {
                                // Same database and scope, but not the instance enlisted by the owner.
                                val other = DurableTimers(db, "fixture")
                                try {
                                    if (mode == "catch-foreign-cancel") {
                                        other.cancel(joinedReply.owner)
                                        throw AssertionError("Foreign timer cancel was accepted")
                                    } else {
                                        db.transaction(other) {
                                            throw AssertionError("Foreign timer JOIN entered its block")
                                        }
                                    }
                                } catch (_: IllegalStateException) {
                                    caughtForeign = true
                                    fetchAll("SELECT nextval('fixture_timer_foreign_caught')")
                                }
                            }
                            if (mode == "unfinished-child") leavePendingBridgeChild()
                            joinedReply
                        }
                    }
                    if (caughtStale) throw AssertionError("A caught timer mutation failure did not abort the transaction")
                    if (caughtForeign) throw AssertionError("A caught foreign timer failure did not abort the transaction")
                    if (caughtEscaped) throw AssertionError("A caught expired timer capability did not abort the transaction")
                    ctx.response.text(Json.encodeToString(result))
                } catch (_: TimerTransactionPaused) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("TIMER_PAUSED")
                } catch (_: PreparedTimerRollback) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ROLLBACK")
                } catch (failure: Exception) {
                    val reason = when {
                        mode == "unfinished-child" && failure is IllegalStateException &&
                            failure.message == "Durable transaction has unfinished child jobs" -> "UNFINISHED_CHILD"
                        caughtForeign && failure is IllegalStateException -> "ROLLBACK_ONLY"
                        caughtEscaped && failure is IllegalStateException -> "ROLLBACK_ONLY"
                        failure is IllegalStateException && failure.message?.startsWith("Timer owner writes require") == true -> "BAD_SCOPE"
                        caughtStale && (failure is TimerOwnerChanged || failure is IllegalStateException) -> "ROLLBACK_ONLY"
                        failure is IllegalStateException && mode in setOf("unprepared", "escaped", "foreign", "child") -> "BAD_SCOPE"
                        failure is IllegalArgumentException -> {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            return@post ctx.response.text("INVALID")
                        }
                        else -> throw failure
                    }
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text(reason)
                }
            }
            for (op in listOf("recreate", "restore-owner", "schedule", "claim", "renew", "abandon", "fire", "guarded-fire", "cycle", "archive", "command", "lookup", "receipt")) post("/control/$op") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val wire = ctx.request.text()
                    val response = when (op) {
                        "receipt" -> {
                            val receipt = commands.lookupReceipt("operator", wire, ::allowed)
                            if (receipt == null) ctx.response.status = HttpStatus.NOT_FOUND
                            else if (receipt.decision == CommandDecision.CONFLICT) ctx.response.status = HttpStatus.CONFLICT
                            receipt?.let { Json.encodeToString(it) } ?: "UNKNOWN"
                        }
                        "recreate" -> Json.encodeToString(timers.recreate(wire))
                        "restore-owner" -> Json.encodeToString(timers.recreate(wire) {
                            check(execute("UPDATE fixture_timer_lifecycle SET state='ACTIVE' WHERE slot=:slot AND state='ARCHIVED'",
                                mapOf("slot" to wire)) == 1L)
                        })
                        "schedule" -> timers.schedule(Json.decodeFromString(wire), 0)?.let { Json.encodeToString(it) }
                        "claim" -> timers.claim(45_000)?.let { Json.encodeToString(it) }
                        "renew" -> timers.renew(Json.decodeFromString(wire), 45_000)?.let { Json.encodeToString(it) }
                        "abandon" -> if (timers.abandon(Json.decodeFromString(wire))) "RELEASED" else null
                        "cycle" -> {
                            val claim = Json.decodeFromString<TimerClaim>(wire)
                            timers.fireAndSchedule(claim, Long.MAX_VALUE) {
                                check(execute("UPDATE fixture_timer_bridge_owner SET writes=writes+1 WHERE slot=:slot",
                                    mapOf("slot" to claim.owner.slot)) == 1L)
                            }?.let { Json.encodeToString(it) }
                        }
                        "archive" -> {
                            val expected = Json.decodeFromString<TimerOwner>(wire)
                            val key = mapOf("slot" to expected.slot)
                            if (timers.retire(expected, canArchive = {
                                    fetchAll("UPDATE fixture_timer_lifecycle SET archives=archives+1 WHERE slot=:slot RETURNING state", key)
                                        .singleOrNull()?.string("state") == "TERMINAL"
                                }) {
                                    check(execute("UPDATE fixture_timer_lifecycle SET state='ARCHIVED' WHERE slot=:slot", key) == 1L)
                                    fetchAll("SELECT id FROM command_commit_gate WHERE id=1 FOR UPDATE")
                                }) "ARCHIVED" else null
                        }
                        "fire", "guarded-fire" -> {
                            val claim = Json.decodeFromString<TimerClaim>(wire)
                            if (timers.fireWhen(claim, {
                                    op == "fire" || fetchAll(
                                        "UPDATE fixture_timer_lifecycle SET fires=fires+1 WHERE slot=:slot RETURNING state",
                                        mapOf("slot" to claim.owner.slot)
                                    ).single().string("state") == "TERMINAL"
                                }) {
                                    execute("INSERT INTO fixture_timer_effect(slot,token,outcome) VALUES (:slot,CAST(:token AS uuid),'QUERY_UNKNOWN')",
                                        mapOf("slot" to claim.owner.slot, "token" to claim.token))
                                    fetchAll("SELECT id FROM timer_fire_gate WHERE id=1 FOR UPDATE")
                                }) "FIRED" else null
                        }
                        else -> {
                            val command = Json.decodeFromString<ControlCommand>(wire)
                            require(command.reason.length in 1..256 && command.action in setOf("cancel", "recover"))
                            val canonical = Json.encodeToString(command.copy(id = ""))
                            val digest = db.fetchAll("SELECT encode(sha256(convert_to(:wire,'UTF8')),'hex') AS digest",
                                mapOf("wire" to canonical)).single().string("digest")
                            val receipt = if (op == "lookup") commands.lookup("operator", command.id, digest, ::allowed)
                            else commands.execute("operator", command.id, digest, timers, ::allowed) { enlisted ->
                                val decision = if (!enlisted.matchesOwner(command.owner)) CommandDecision.CONFLICT
                                else {
                                    if (command.action == "cancel") enlisted.cancel(command.owner)
                                    else enlisted.schedule(command.owner, 0)
                                    CommandDecision.APPLIED
                                }
                                fetchAll("SELECT id FROM command_commit_gate WHERE id=1 FOR UPDATE")
                                decision
                            }
                            if (receipt == null) ctx.response.status = HttpStatus.NOT_FOUND
                            else if (receipt.decision == CommandDecision.CONFLICT) ctx.response.status = HttpStatus.CONFLICT
                            receipt?.let { Json.encodeToString(it) } ?: "UNKNOWN"
                        }
                    }
                    if (response == null) ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text(response ?: "FENCED")
                } catch (_: DurableStoragePaused) {
                    println("CONTROL_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                } catch (_: TimerTransactionPaused) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("TIMER_PAUSED")
                } catch (_: CommandDenied) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    ctx.response.text("FORBIDDEN")
                } catch (_: CommandEvidenceUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("UNKNOWN")
                } catch (_: CommandIdentityConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ID_CONFLICT")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
            post("/control/caught-plain-join") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    return@post ctx.response.text("unauthorized")
                }
                val owner = Json.decodeFromString<TimerOwner>(ctx.request.text())
                var caught: IllegalStateException? = null
                try {
                    db.transaction(timers) { enlisted ->
                        try {
                            db.transaction<Unit> {
                                enlisted.schedule(owner, 0)
                                error("plain JOIN failed after schedule")
                            }
                        } catch (failure: IllegalStateException) {
                            if (failure.message != "plain JOIN failed after schedule") throw failure
                            caught = failure
                        }
                        check(execute("INSERT INTO fixture_plain_join(slot) VALUES (:slot)",
                            mapOf("slot" to owner.slot)) == 1L)
                        fetchAll("SELECT nextval('fixture_plain_caught')")
                    }
                    ctx.response.text("UNEXPECTED_COMMIT")
                } catch (failure: IllegalStateException) {
                    if (failure !== caught) throw failure
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ROLLBACK_ONLY")
                }
            }
        }
    }
}

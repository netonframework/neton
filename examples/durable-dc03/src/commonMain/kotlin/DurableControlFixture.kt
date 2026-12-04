import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandIdentityConflict
import neton.durable.DurableCommands
import neton.durable.DurableTimers
import neton.durable.TimerClaim
import neton.durable.TimerOwner
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
private data class ControlCommand(val id: String, val owner: TimerOwner, val reason: String, val action: String = "cancel")

internal fun durableControlFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val timers = DurableTimers(db, "fixture")
    val commands = DurableCommands(db, "fixture")
    suspend fun allowed(): Boolean = db.fetchAll("SELECT allowed FROM fixture_operator WHERE id='operator'").single().boolean("allowed")

    Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text("control") }
            for (op in listOf("recreate", "restore-owner", "schedule", "claim", "renew", "abandon", "fire", "archive", "command", "lookup")) post("/control/$op") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val wire = ctx.request.text()
                    val response = when (op) {
                        "recreate" -> Json.encodeToString(timers.recreate(wire))
                        "restore-owner" -> Json.encodeToString(timers.recreate(wire) {
                            check(execute("UPDATE fixture_timer_lifecycle SET state='ACTIVE' WHERE slot=:slot AND state='ARCHIVED'",
                                mapOf("slot" to wire)) == 1L)
                        })
                        "schedule" -> timers.schedule(Json.decodeFromString(wire), 0)?.let { Json.encodeToString(it) }
                        "claim" -> timers.claim(45_000)?.let { Json.encodeToString(it) }
                        "renew" -> timers.renew(Json.decodeFromString(wire), 45_000)?.let { Json.encodeToString(it) }
                        "abandon" -> if (timers.abandon(Json.decodeFromString(wire))) "RELEASED" else null
                        "archive" -> {
                            val expected = Json.decodeFromString<TimerOwner>(wire)
                            val key = mapOf("slot" to expected.slot)
                            if (timers.retire(expected, canArchive = {
                                    fetchAll("SELECT state FROM fixture_timer_lifecycle WHERE slot=:slot FOR UPDATE", key)
                                        .singleOrNull()?.string("state") == "TERMINAL"
                                }) {
                                    check(execute("UPDATE fixture_timer_lifecycle SET state='ARCHIVED' WHERE slot=:slot", key) == 1L)
                                    fetchAll("SELECT id FROM command_commit_gate WHERE id=1 FOR UPDATE")
                                }) "ARCHIVED" else null
                        }
                        "fire" -> {
                            val claim = Json.decodeFromString<TimerClaim>(wire)
                            if (timers.fire(claim) {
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
                            else commands.execute("operator", command.id, digest, ::allowed) {
                                val next = if (command.action == "cancel") timers.cancel(command.owner) else timers.schedule(command.owner, 0)
                                fetchAll("SELECT id FROM command_commit_gate WHERE id=1 FOR UPDATE")
                                if (next == null) CommandDecision.CONFLICT else CommandDecision.APPLIED
                            }
                            if (receipt == null) ctx.response.status = HttpStatus.NOT_FOUND
                            else if (receipt.decision == CommandDecision.CONFLICT) ctx.response.status = HttpStatus.CONFLICT
                            receipt?.let { Json.encodeToString(it) } ?: "UNKNOWN"
                        }
                    }
                    if (response == null) ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text(response ?: "FENCED")
                } catch (_: CommandDenied) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    ctx.response.text("FORBIDDEN")
                } catch (_: CommandIdentityConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ID_CONFLICT")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
        }
    }
}

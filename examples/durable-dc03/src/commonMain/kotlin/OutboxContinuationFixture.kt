import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.config.getEnv
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.database.api.DbContext
import neton.durable.DurableClient
import neton.durable.DeliveryIdentity
import neton.durable.InboxResultTarget
import neton.durable.OutboxAdmissionRejected
import neton.durable.OutboxAuthorityRead
import neton.durable.OutboxFanOut
import neton.durable.OutboxFanOutTarget
import neton.durable.OutboxScope
import neton.durable.OutboxWriter
import neton.durable.OutboxWriterUnavailable
import neton.durable.Submission
import neton.durable.SubmissionConflict
import neton.durable.SubmissionLookup
import neton.durable.SenderTargetResults
import neton.durable.transaction
import neton.http.http
import neton.http.diagnostics.httpTraceContext
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
private data class ContinuationInput(val key: String = "", val payload: String = "7", val deadline: Long = 0,
    val parent: String? = null)

private class ContinuationFixtureRollback : IllegalStateException()

private fun event(key: String, payload: String, deadline: Long, type: String) =
    Submission(key, "ledger", "ledger", 1, type, 1, payload, deadline, deadline,
        deadline + if (type == "workflow-recovery") 601 else 600)

private suspend fun DbContext.workflowChild(namespace: String, parent: String, changed: Boolean = false): Submission {
    val workflow = fetchAll("""
        SELECT child_key,body,deadline FROM fixture_continuation_workflow
        WHERE namespace=:namespace AND parent=CAST(CAST(:parent AS text) AS uuid)
    """.trimIndent(), mapOf("namespace" to namespace, "parent" to parent))
        .singleOrNull() ?: throw OutboxAdmissionRejected()
    val body = workflow.string("body") + if (changed) "-changed" else ""
    return event(workflow.string("child_key"), body, workflow.long("deadline"), "workflow-recovery")
}

internal fun RequestEngine.routedContinuationFixture(db: DbContext, authority: OutboxAuthorityRead, auth: String) {
    val scope = OutboxScope("beta", "local", "orders")
    for (op in listOf("begin", "redeem", "caught", "escape", "caught-escape", "find")) {
        post("/continuation/beta/$op") { ctx ->
            if (ctx.request.headers["Authorization"] != auth) {
                ctx.response.status = HttpStatus.UNAUTHORIZED
                return@post ctx.response.text("unauthorized")
            }
            val input = Json.decodeFromString<ContinuationInput>(ctx.request.text())
            var caughtExpired: IllegalStateException? = null
            try {
                if (op == "find") {
                    val result = authority.findSubmission(scope, input.key)
                    return@post ctx.response.text(when (result) {
                        is SubmissionLookup.Found -> result.receipt.operationId
                        is SubmissionLookup.NotFound -> "NOT_FOUND"
                        else -> "UNAVAILABLE"
                    })
                }
                val stale = if (op == "escape" || op == "caught-escape") db.transaction(authority, scope) { it } else null
                val result = db.transaction(authority, scope) { routed ->
                    if (op == "begin") return@transaction routed.enqueueWithContinuation(
                        event(input.key, input.payload, input.deadline, "workflow"),
                        event(input.key + ":next", input.payload, input.deadline, "workflow-recovery")).operationId
                    val parent = requireNotNull(input.parent)
                    val child = workflowChild("beta", parent)
                    if (stale != null) {
                        if (op == "caught-escape") {
                            routed.enqueueContinuation(parent, child) {
                                check(execute("INSERT INTO fixture_continuation_effect VALUES (CAST(CAST(:id AS text) AS uuid))",
                                    mapOf("id" to it.operationId)) == 1L)
                            }
                        }
                        try {
                            stale.enqueueContinuation(parent, child)
                        } catch (failure: IllegalStateException) {
                            caughtExpired = failure
                            return@transaction "EXPIRED"
                        }
                        error("Expired transaction admitted a continuation")
                    }
                    try {
                        routed.enqueueContinuation(parent, child) {
                            check(execute("INSERT INTO fixture_continuation_effect VALUES (CAST(CAST(:id AS text) AS uuid))",
                                mapOf("id" to it.operationId)) == 1L)
                            if (op == "caught") throw ContinuationFixtureRollback()
                        }.operationId
                    } catch (_: ContinuationFixtureRollback) {
                        "UNEXPECTED_COMMIT"
                    }
                }
                ctx.response.text(result)
            } catch (_: OutboxWriterUnavailable) {
                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                ctx.response.text("WRITER_UNAVAILABLE")
            } catch (_: OutboxAdmissionRejected) {
                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                ctx.response.text("ADMISSION_REJECTED")
            } catch (_: ContinuationFixtureRollback) {
                ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text("ROLLED_BACK")
            } catch (failure: IllegalStateException) {
                if (op != "caught-escape" || failure !== caughtExpired) throw failure
                ctx.response.status = HttpStatus.CONFLICT
                ctx.response.text("EXPIRED_ROLLBACK")
            }
        }
    }
}

internal fun outboxContinuationFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val writer = OutboxWriter(getEnv("DC03_OUTBOX_RESOURCE") ?: "outbox-fixture",
        getEnv("DC03_OUTBOX_GENERATION")?.toLong() ?: 1L)
    Neton.run(args) {
        http { this.port = port }
        if (getEnv("DC03_TRACE_PROPAGATE") == "1") httpTraceContext { it == "127.0.0.1" }
        routing {
            get("/ready") { it.response.text("outbox") }
            for (namespace in listOf("alpha", "beta")) {
                val scope = OutboxScope(namespace, "local", "orders")
                val outbox = DurableClient(db, scope, writer)
                val fanOut = OutboxFanOut(db, scope, writer)
                val results = SenderTargetResults(db, scope, writer)
                for (op in listOf("normal", "begin", "parent-rollback", "redeem", "child-rollback", "wrong-body", "find",
                    "fan-out", "register-result", "redeem-join")) {
                    post("/continuation/$namespace/$op") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            return@post ctx.response.text("unauthorized")
                        }
                        try {
                            val input = Json.decodeFromString<ContinuationInput>(ctx.request.text())
                            val result = when (op) {
                                "normal" -> outbox.submit(event(input.key, input.payload, input.deadline, "workflow")).operationId
                                "fan-out" -> fanOut.submit(input.key,
                                    listOf(OutboxFanOutTarget("a", "ledger"), OutboxFanOutTarget("b", "ledger")),
                                    "workflow", 1, input.payload, input.deadline, input.deadline, input.deadline + 600).invocationId
                                "register-result" -> results.register(input.key, listOf(InboxResultTarget(
                                    DeliveryIdentity(1, namespace, "local", "orders", "ledger", input.key, input.key, "d".repeat(64)),
                                    input.deadline)), input.deadline + 600).operationId
                                "find" -> when (val result = outbox.findSubmission(input.key)) {
                                    is SubmissionLookup.Found -> result.receipt.operationId
                                    is SubmissionLookup.NotFound -> "NOT_FOUND"
                                    else -> "UNAVAILABLE"
                                }
                                "begin", "parent-rollback" -> db.transaction(outbox) {
                                    val child = event(input.key + ":next", input.payload, input.deadline, "workflow-recovery")
                                    val parent = outbox.enqueueWithContinuation(event(input.key, input.payload, input.deadline, "workflow"), child)
                                    execute("""
                                        INSERT INTO fixture_continuation_workflow VALUES
                                            (:namespace,CAST(CAST(:parent AS text) AS uuid),:key,:body,:deadline)
                                        ON CONFLICT DO NOTHING
                                    """.trimIndent(), mapOf("namespace" to namespace, "parent" to parent.operationId,
                                        "key" to child.key, "body" to child.payload, "deadline" to child.acceptUntil))
                                    if (op == "parent-rollback") throw ContinuationFixtureRollback()
                                    parent.operationId
                                }
                                else -> db.transaction(outbox) {
                                    val parent = requireNotNull(input.parent)
                                    val redeem: suspend DbContext.() -> String = {
                                        outbox.enqueueContinuation(parent, workflowChild(namespace, parent, op == "wrong-body")) {
                                            check(execute("INSERT INTO fixture_continuation_effect VALUES (CAST(CAST(:id AS text) AS uuid))",
                                                mapOf("id" to it.operationId)) == 1L)
                                        }.operationId
                                    }
                                    val id = if (op == "redeem-join") {
                                        val joined = db.transaction(outbox, redeem)
                                        check(execute("""
                                            UPDATE fixture_continuation_workflow SET body=body
                                            WHERE namespace=:ns AND parent=CAST(CAST(:id AS text) AS uuid)
                                        """.trimIndent(), mapOf("ns" to namespace, "id" to parent)) == 1L)
                                        joined
                                    } else redeem()
                                    if (op == "child-rollback") throw ContinuationFixtureRollback()
                                    id
                                }
                            }
                            ctx.response.text(result)
                        } catch (_: OutboxAdmissionRejected) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("ADMISSION_REJECTED")
                        } catch (_: OutboxWriterUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("WRITER_UNAVAILABLE")
                        } catch (_: SubmissionConflict) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ID_CONFLICT")
                        } catch (_: ContinuationFixtureRollback) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ROLLED_BACK")
                        }
                    }
                }
            }
        }
    }
}

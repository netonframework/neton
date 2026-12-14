import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.config.getEnv
import neton.http.client.HttpClient
import neton.http.client.create
import neton.durable.InboxScope
import neton.durable.InboxTargetResult
import neton.durable.NetonHttpCommandTransport
import neton.durable.NetonHttpOutboxTransport
import neton.durable.OutboxHttpPeer
import neton.durable.OutboxHttpRoute
import neton.durable.SenderResultProofRequest
import neton.core.http.HttpStatus
import neton.core.interfaces.RequestEngine
import neton.database.api.DbContext
import neton.durable.EnlistedSenderCommands
import neton.durable.CommandDenied
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandHandoffObservation
import neton.durable.CommandIdentityConflict
import neton.durable.SenderResultPush
import neton.durable.SenderResultPushAck
import neton.durable.SenderResultReconciliation
import neton.durable.DurableCommand
import neton.durable.DurableQueryCommand
import neton.durable.OutboxAuthorityRead
import neton.durable.AuthorityLookup
import neton.durable.OutboxRecoveryCommand
import neton.durable.OutboxAdmissionRejected
import neton.durable.OutboxFanOutReceipt
import neton.durable.OutboxFanOutTarget
import neton.durable.OutboxOperationStatus
import neton.durable.OutboxReadAccess
import neton.durable.OutboxScope
import neton.durable.OutboxWriterUnavailable
import neton.durable.SenderResultPlanStatus
import neton.durable.Submission
import neton.durable.SubmissionConflict
import neton.durable.SubmissionExpired
import neton.durable.SubmissionLookup
import neton.durable.SubmissionReceipt
import neton.durable.transaction
import neton.routing.post
import kotlin.coroutines.cancellation.CancellationException

private val authorityOperationUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

@Serializable
private data class AuthoritySubmission(val key: String, val payload: String, val deadline: Long) {
    fun submission() = Submission(key, "notifications", "ledger", 1, "order-created", 1,
        payload, deadline, deadline, deadline)
}

@Serializable
private data class AuthoritySubmissionKey(val key: String, val revokeAt: Int? = null)

@Serializable
private data class AuthorityQueryEvidence(val operationId: String, val command: DurableQueryCommand)

@Serializable
private data class PreparedRegistration(val plan: FixtureResultRegistration,
    val commands: List<DurableCommand> = emptyList(), val rollBack: Boolean = false)

@Serializable
private data class AuthorityFanOutInput(val key: String, val payload: String, val deadline: Long,
    val prepared: Boolean = false, val rollBack: Boolean = false,
    val query: DurableQueryCommand? = null, val eventKey: String? = null, val failJoin: Boolean = false,
    val wrongScopeAfterWrite: Boolean = false)

private class AuthorityQueryRollback : Exception()

/** Fixture registration only; applications provide their own current scope and permission policy. */
internal fun RequestEngine.outboxAuthorityStatusRoute(db: DbContext, read: OutboxAuthorityRead, scope: OutboxScope, auth: String) {
    post("/outbox/authority-result-proof") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        val proof = Json.decodeFromString<SenderResultProofRequest>(ctx.request.text())
        val ack = read.proveObservedResult(scope, proof) { bound, _, identity ->
            identity.namespace == bound.namespace && identity.tenant == bound.tenant && identity.source == bound.caller &&
                identity.target in setOf("ledger", "audit")
        }
        if (ack == null) {
            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
            return@post ctx.response.text("UNKNOWN")
        }
        ctx.response.text(Json.encodeToString(ack), "application/json")
    }
    for (kind in listOf("handoff", "query")) post("/outbox/authority-reconcile/$kind") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        val raw = ctx.request.text()
        val access = OutboxReadAccess { _, _ -> ctx.request.headers["Authorization"] == auth }
        val client = HttpClient.create { }
        val outcome = try {
            if (kind == "handoff") {
                val url = requireNotNull(getEnv("DC03_MIGRATION_OUTBOX_LOOKUP"))
                val transport = NetonHttpOutboxTransport(client, mapOf(
                    OutboxHttpRoute("notifications", "ledger") to OutboxHttpPeer(url, auth, url)))
                read.reconcileHandoff(scope, raw, access, transport::query).name
            } else {
                val (id, command) = Json.decodeFromString<AuthorityQueryEvidence>(raw)
                val sender = OutboxScope("dc03-command", "local", "orders")
                val url = requireNotNull(getEnv("DC03_MIGRATION_QUERY_LOOKUP"))
                val token = requireNotNull(getEnv("DC03_MIGRATION_QUERY_TOKEN"))
                val transport = NetonHttpCommandTransport(client, mapOf(
                    InboxScope(sender.namespace, sender.tenant, sender.caller, "ledger") to
                        OutboxHttpPeer(url, "Bearer $token", url)))
                read.reconcileSenderResult(sender, id, "ledger", access, { true }) { expected ->
                    if (command.replyMode != "QUERY" || command.identity != expected.identity ||
                        command.acceptUntil != expected.acceptUntil) InboxTargetResult.Conflict
                    else transport.query(command)?.let { InboxTargetResult.Observed(it) } ?: InboxTargetResult.Unknown
                }.name
            }
        } finally {
            client.close()
        }
        ctx.response.status = when (outcome) {
            "APPLIED", "ALREADY_APPLIED" -> HttpStatus.OK
            "UNKNOWN" -> HttpStatus.SERVICE_UNAVAILABLE
            "FORBIDDEN" -> HttpStatus.FORBIDDEN
            else -> HttpStatus.CONFLICT
        }
        ctx.response.text(outcome)
    }
    post("/outbox/authority-command-handoff") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        val token = getEnv("DC03_MIGRATION_QUERY_TOKEN")
        if (token.isNullOrBlank() || ctx.request.headers["Authorization"] != "Bearer $token") {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        val push = Json.decodeFromString<SenderResultPush>(ctx.request.text())
        val sender = OutboxScope("dc03-command", "local", "orders")
        val outcome = read.observeCommandHandoff(sender, push, { true }) { bound, _, identity ->
            identity.namespace == bound.namespace && identity.tenant == bound.tenant &&
                identity.source == bound.caller && identity.target == "ledger"
        }
        ctx.response.status = when (outcome) {
            CommandHandoffObservation.APPLIED, CommandHandoffObservation.ALREADY_APPLIED -> HttpStatus.OK
            CommandHandoffObservation.UNKNOWN -> HttpStatus.SERVICE_UNAVAILABLE
            CommandHandoffObservation.FORBIDDEN -> HttpStatus.FORBIDDEN
            CommandHandoffObservation.EXPIRED -> HttpStatus.GONE
            CommandHandoffObservation.CONFLICT -> HttpStatus.CONFLICT
        }
        ctx.response.text(outcome.name)
    }
    post("/outbox/authority-observe") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        val push = Json.decodeFromString<SenderResultPush>(ctx.request.text())
        val result = read.observePushedResult(scope, push, { true }) { bound, _, identity ->
            identity.namespace == bound.namespace && identity.tenant == bound.tenant && identity.source == bound.caller &&
                identity.target in setOf("ledger", "audit")
        }
        when (result) {
            SenderResultReconciliation.APPLIED, SenderResultReconciliation.ALREADY_APPLIED ->
                return@post ctx.response.text(Json.encodeToString(SenderResultPushAck(1, push)), "application/json")
            SenderResultReconciliation.FORBIDDEN -> ctx.response.status = HttpStatus.FORBIDDEN
            SenderResultReconciliation.UNKNOWN -> ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
            else -> ctx.response.status = HttpStatus.CONFLICT
        }
        ctx.response.text(result.name)
    }
    for (op in listOf("authority-recovery", "authority-recovery-key", "authority-replay")) post("/outbox/$op") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        val bodyText = ctx.request.text()
        val command = if (op == "authority-recovery-key") null else {
            val input = Json.decodeFromString<OutboxReplayRequest>(bodyText)
            OutboxRecoveryCommand(input.operationId, input.commandId, input.expectedAttempts, "OPERATOR_RETRY")
        }
        if (op == "authority-replay") {
            val (code, body) = try {
                val receipt = read.replay(scope, checkNotNull(command), "fixture-operator") {
                    ctx.request.headers["Authorization"] == auth
                }
                HttpStatus.OK to Json.encodeToString(receipt)
            } catch (_: CommandDenied) {
                HttpStatus.FORBIDDEN to "DENIED"
            } catch (_: CommandIdentityConflict) {
                HttpStatus.CONFLICT to "ID_CONFLICT"
            } catch (_: CommandEvidenceUnavailable) {
                HttpStatus.SERVICE_UNAVAILABLE to "UNKNOWN"
            } catch (_: OutboxWriterUnavailable) {
                HttpStatus.SERVICE_UNAVAILABLE to "UNKNOWN"
            }
            ctx.response.status = code
            return@post ctx.response.text(body)
        }
        val authorize: suspend () -> Boolean = { ctx.request.headers["Authorization"] == auth }
        val audit = if (command == null) {
            if (bodyText.length !in 1..128 || '\u0000' in bodyText) {
                ctx.response.status = HttpStatus.BAD_REQUEST
                return@post ctx.response.text("invalid")
            }
            read.lookupRecoveryAudit(scope, bodyText, "fixture-operator", authorize)
        } else read.lookupRecoveryAudit(scope, command, "fixture-operator", authorize)
        when (audit) {
            is AuthorityLookup.Found -> ctx.response.text(Json.encodeToString(audit.value.receipt))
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
    require(auth.isNotBlank())
    post("/outbox/authority-fanout-status/{invocationId}") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            return@post ctx.response.text("unauthorized")
        }
        val id = ctx.request.pathParam("invocationId")
        if (id == null || !authorityOperationUuid.matches(id)) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            return@post ctx.response.text("invalid")
        }
        val mode = ctx.request.text()
        val revoke = mode == "revoke"
        val waitMillis = when (mode) {
            "revoke" -> 2000L
            "wait" -> 300L
            else -> 0L
        }
        var checks = 0
        val observation = read.awaitFanOutHandoff(scope, id, waitMillis) { observedScope, observedId ->
            checks++
            observedScope == scope && observedId == id && (!revoke || checks <= 3)
        }
        ctx.response.text(Json.encodeToString(observation), "application/json")
    }
    post("/outbox/authority-fanout") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
            return@post null
        }
        var rejectedScope: Throwable? = null
        val (status, body) = try {
            val input = Json.decodeFromString<AuthorityFanOutInput>(ctx.request.text())
            val targets = listOf("audit", "ledger").map { OutboxFanOutTarget(it, "notifications") }
            if (input.prepared) db.transaction {
                check(runCatching { transaction(read, scope) { } }.exceptionOrNull() is IllegalStateException)
            }
            val reference = db.transaction(read, scope) { enlisted ->
                try {
                    if (input.prepared) {
                        check(runCatching { transaction(read, scope.copy(tenant = "other")) { } }
                            .exceptionOrNull() is IllegalStateException)
                        coroutineScope {
                            check(async { runCatching { db.transaction(read, scope) { } }
                                .exceptionOrNull() is IllegalStateException }.await())
                        }
                    }
                    val group = read.fanOutTransaction(scope) { fanOut ->
                        check(fanOut === enlisted.fanOut)
                        fanOut.enqueue(input.key, targets, "order-created", 1, input.payload,
                            input.deadline, input.deadline, input.deadline) { id ->
                            check(execute("INSERT INTO fixture_fanout_effect VALUES (CAST(:id AS uuid))",
                                mapOf("id" to id)) == 1L)
                            if (input.rollBack) throw AuthorityQueryRollback()
                        }
                    }
                    transaction(read, scope) { joined ->
                        check(joined === enlisted)
                        input.query?.let { joined.commands.enqueue(input.key + "-query", listOf(it), input.deadline) }
                        input.eventKey?.let { joined.enqueueEvent(AuthoritySubmission(it, input.payload, input.deadline).submission()) }
                        if (input.failJoin) throw AuthorityQueryRollback()
                    }
                    if (input.wrongScopeAfterWrite) {
                        rejectedScope = runCatching {
                            transaction(read, scope.copy(tenant = "other")) {
                                throw AssertionError("Foreign routed JOIN entered its block")
                            }
                        }.exceptionOrNull()
                        check(rejectedScope is IllegalStateException)
                    }
                    group
                } catch (_: AuthorityQueryRollback) {
                    null
                } catch (_: SubmissionConflict) {
                    // An earlier enlisted mutation must not commit if application code catches this conflict.
                    null
                }
            }
            val receipt = checkNotNull(reference)
            HttpStatus.OK to Json.encodeToString(OutboxFanOutReceipt(receipt.invocationId, receipt.members))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutboxWriterUnavailable) {
            HttpStatus.SERVICE_UNAVAILABLE to "UNKNOWN"
        } catch (_: AuthorityQueryRollback) {
            HttpStatus.CONFLICT to "ROLLED_BACK"
        } catch (_: SubmissionConflict) {
            HttpStatus.CONFLICT to "CONFLICT"
        } catch (failure: IllegalStateException) {
            if (failure === rejectedScope) HttpStatus.CONFLICT to "ROLLBACK_ONLY"
            else HttpStatus.SERVICE_UNAVAILABLE to "COMMIT_UNKNOWN"
        } catch (_: Exception) {
            HttpStatus.SERVICE_UNAVAILABLE to "COMMIT_UNKNOWN"
        }
        ctx.response.status = status
        ctx.response.text(body)
    }
    for (kind in listOf("register", "register-transaction", "callback", "query", "query-transaction")) post("/outbox/authority-command/$kind") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
            return@post null
        }
        val (status, body) = try {
            val raw = ctx.request.text()
            val receipt = when (kind) {
                "register" -> Json.decodeFromString<FixtureResultRegistration>(raw).let {
                    read.registerCommandResults(scope, it.key, it.targets, it.retentionUntil)
                }
                "register-transaction" -> {
                    val (plan, commands, rollBack) = Json.decodeFromString<PreparedRegistration>(raw)
                    suspend fun reserve(sender: EnlistedSenderCommands) =
                        sender.register(plan.key, plan.targets, plan.retentionUntil).operationId
                    var escaped: EnlistedSenderCommands? = null
                    val id = db.transaction(read, scope) { outbox ->
                        val sender = outbox.commands
                        escaped = sender
                        coroutineScope {
                            check(async { runCatching { reserve(sender) }.exceptionOrNull() is IllegalStateException }.await())
                        }
                        transaction {
                            val operation = reserve(sender)
                            if (commands.isNotEmpty()) {
                                val bound = commands.map { it.copy(callbackOperationId = operation) }
                                sender.enqueueCallback(operation, bound) { key ->
                                    check(execute("INSERT INTO fixture_callback_effect VALUES (CAST(:id AS uuid))",
                                        mapOf("id" to key)) == 1L)
                                }
                            }
                            operation
                        }.also { if (rollBack) throw AuthorityQueryRollback() }
                    }
                    check(runCatching { reserve(checkNotNull(escaped)) }.exceptionOrNull() is IllegalStateException)
                    SubmissionReceipt(id)
                }
                "callback" -> Json.decodeFromString<CallbackCommandInput>(raw).let { input ->
                    if (!input.localEffect) read.enqueueCallbackCommands(scope, input.operationId, input.commands)
                    else {
                        val id = db.transaction(read, scope) { outbox ->
                            try {
                                outbox.commands.enqueueCallback(input.operationId, input.commands) { operation ->
                                    check(execute("INSERT INTO fixture_callback_effect VALUES (CAST(:id AS uuid))",
                                        mapOf("id" to operation)) == 1L)
                                    if (input.rollBack) throw AuthorityQueryRollback()
                                }.operationId
                            } catch (_: AuthorityQueryRollback) {
                                "uncommitted"
                            }
                        }
                        SubmissionReceipt(id)
                    }
                }
                "query-transaction" -> {
                    val input = Json.decodeFromString<QueryCommandInput>(raw)
                    var escaped: EnlistedSenderCommands? = null
                    val id = db.transaction(read, scope) { outbox ->
                        val enlisted = outbox.commands
                        escaped = enlisted
                        check(runCatching { read.findSubmission(scope, input.key) }.exceptionOrNull() is IllegalStateException)
                        coroutineScope {
                            check(async {
                                runCatching { enlisted.enqueue(input.key, input.commands, input.retentionUntil) }
                                    .exceptionOrNull() is IllegalStateException
                            }.await())
                        }
                        transaction {
                            try {
                                enlisted.enqueue(input.key, input.commands, input.retentionUntil) { id ->
                                    check(execute("INSERT INTO fixture_query_effect VALUES (CAST(:id AS uuid))",
                                        mapOf("id" to id)) == 1L)
                                    if (input.rollBack) throw AuthorityQueryRollback()
                                }.operationId
                            } catch (_: AuthorityQueryRollback) {
                                // The original exception was caught; the prepared outer transaction must still roll back.
                                "uncommitted"
                            }
                        }
                    }
                    check(runCatching { checkNotNull(escaped).enqueue(input.key, input.commands, input.retentionUntil) }
                        .exceptionOrNull() is IllegalStateException)
                    SubmissionReceipt(id)
                }
                else -> Json.decodeFromString<QueryCommandInput>(raw).let {
                    if (it.localEffect) read.enqueueQueryCommands(scope, it.key, it.commands, it.retentionUntil) { id ->
                        check(execute("INSERT INTO fixture_query_effect VALUES (CAST(:id AS uuid))",
                            mapOf("id" to id)) == 1L)
                        if (it.rollBack) throw AuthorityQueryRollback()
                    } else read.enqueueQueryCommands(scope, it.key, it.commands, it.retentionUntil)
                }
            }
            HttpStatus.OK to receipt.operationId
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutboxWriterUnavailable) {
            HttpStatus.SERVICE_UNAVAILABLE to "UNKNOWN"
        } catch (_: AuthorityQueryRollback) {
            HttpStatus.CONFLICT to "ROLLED_BACK"
        } catch (_: SubmissionConflict) {
            HttpStatus.CONFLICT to "CONFLICT"
        } catch (_: SubmissionExpired) {
            HttpStatus.GONE to "EXPIRED"
        } catch (_: OutboxAdmissionRejected) {
            HttpStatus.TOO_MANY_REQUESTS to "REJECTED"
        } catch (_: IllegalArgumentException) {
            HttpStatus.BAD_REQUEST to "INVALID"
        } catch (_: Exception) {
            HttpStatus.SERVICE_UNAVAILABLE to "COMMIT_UNKNOWN"
        }
        ctx.response.status = status
        ctx.response.text(body)
    }
    post("/outbox/authority-result-status/{operationId}") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
            return@post null
        }
        val id = ctx.request.pathParam("operationId")
        if (id == null || !authorityOperationUuid.matches(id)) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("invalid operation id")
            return@post null
        }
        val mode = ctx.request.text()
        var checks = 0
        val access = OutboxReadAccess { observedScope, observedId ->
            checks++
            observedScope == scope && observedId == id && ctx.request.headers["Authorization"] == auth &&
                (mode.substringBefore(':') != "revoke" || checks <= 3)
        }
        val observation = if (':' in mode) read.awaitSenderResult(scope, id, mode.substringAfter(':'), 2000L, access)
            else read.awaitSenderResults(scope, id, if (mode.isEmpty()) 0L else 2000L, access)
        ctx.response.status = when (observation) {
            is SenderResultPlanStatus.Found -> HttpStatus.OK
            SenderResultPlanStatus.Unknown -> HttpStatus.SERVICE_UNAVAILABLE
            SenderResultPlanStatus.NotFound -> HttpStatus.NOT_FOUND
            SenderResultPlanStatus.Expired -> HttpStatus.GONE
            SenderResultPlanStatus.Forbidden -> HttpStatus.FORBIDDEN
        }
        ctx.response.text(Json.encodeToString<SenderResultPlanStatus>(observation), "application/json; charset=utf-8")
    }
    post("/outbox/authority-status/{operationId}") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
            return@post null
        }
        val id = ctx.request.pathParam("operationId")
        if (id == null || !authorityOperationUuid.matches(id)) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("invalid operation id")
            return@post null
        }
        val mode = ctx.request.text()
        var checks = 0
        val observation = read.awaitHandoff(scope, id, if (mode.isEmpty()) 0L else 2000L, OutboxReadAccess { observedScope, observedId ->
            checks++
            observedScope == scope && observedId == id && ctx.request.headers["Authorization"] == auth &&
                (mode != "revoke" || checks <= 3)
        })
        if (observation == OutboxOperationStatus.Unknown) ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
        if (observation == OutboxOperationStatus.Forbidden) ctx.response.status = HttpStatus.FORBIDDEN
        ctx.response.text(Json.encodeToString<OutboxOperationStatus>(observation), "application/json; charset=utf-8")
    }
    post("/outbox/authority-submit") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
            return@post null
        }
        val submission = try {
            Json.decodeFromString<AuthoritySubmission>(ctx.request.text()).submission()
        } catch (_: IllegalArgumentException) {
            ctx.response.status = HttpStatus.BAD_REQUEST
            ctx.response.text("invalid submission")
            return@post null
        }
        val (status, body) = try {
            HttpStatus.OK to read.submit(scope, submission).operationId
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OutboxWriterUnavailable) {
            HttpStatus.SERVICE_UNAVAILABLE to "UNKNOWN"
        } catch (_: SubmissionConflict) {
            HttpStatus.CONFLICT to "CONFLICT"
        } catch (_: SubmissionExpired) {
            HttpStatus.GONE to "EXPIRED"
        } catch (_: OutboxAdmissionRejected) {
            HttpStatus.TOO_MANY_REQUESTS to "REJECTED"
        } catch (_: Exception) {
            // A failed response is not proof of rollback; look up this exact key without resubmitting.
            HttpStatus.SERVICE_UNAVAILABLE to "COMMIT_UNKNOWN"
        }
        ctx.response.status = status
        ctx.response.text(body)
    }
    post("/outbox/authority-find") { ctx ->
        ctx.response.header("Cache-Control", "no-store")
        if (ctx.request.headers["Authorization"] != auth) {
            ctx.response.status = HttpStatus.UNAUTHORIZED
            ctx.response.text("unauthorized")
            return@post null
        }
        val (status, body) = try {
            val input = Json.decodeFromString<AuthoritySubmissionKey>(ctx.request.text())
            var checks = 0
            when (val result = read.findSubmission(scope, input.key) {
                check(!db.inTransaction())
                ++checks != input.revokeAt
            }) {
                is SubmissionLookup.Found -> HttpStatus.OK to result.receipt.operationId
                is SubmissionLookup.NotFound -> HttpStatus.NOT_FOUND to "NOT_FOUND"
                SubmissionLookup.Expired -> HttpStatus.GONE to "EXPIRED"
                SubmissionLookup.Unknown -> HttpStatus.SERVICE_UNAVAILABLE to "UNKNOWN"
            }
        } catch (_: CommandDenied) {
            HttpStatus.FORBIDDEN to "FORBIDDEN"
        } catch (_: IllegalArgumentException) {
            HttpStatus.BAD_REQUEST to "invalid submission key"
        }
        ctx.response.status = status
        ctx.response.text(body)
    }
}

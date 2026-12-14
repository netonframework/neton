import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import neton.core.Neton
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.CommandDenied
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandIdentityConflict
import neton.durable.AuthorityLookup
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.http.diagnostics.currentHttpTrace
import neton.http.diagnostics.httpTraceContext
import neton.http.http
import neton.logging.Fields
import neton.logging.LogContext
import neton.logging.LogLevel
import neton.logging.Logger
import neton.logging.defaultLoggerFactory
import neton.routing.get
import neton.routing.post
import neton.routing.routing
import neton.saga.SagaInvocationRef
import neton.saga.NetonHttpSagaStepTransport
import neton.saga.SagaHttpPeer
import neton.saga.SagaHttpReceipt
import neton.saga.SagaCancelCommand
import neton.saga.SagaPayloadSchema
import neton.saga.SagaStartConflict
import neton.saga.SagaStartScope
import neton.saga.SagaStepIntent
import neton.saga.SagaStepPolicy
import neton.saga.SagaStepResult
import neton.saga.SagaStepTransport
import neton.saga.SagaWorkerOutcome
import neton.saga.SerialSagaAction
import neton.saga.SerialSagaArchiveCommand
import neton.saga.SerialSagaAuthorityRead
import neton.saga.SerialSagaActivation
import neton.saga.SerialSagaAuthorityStatus
import neton.saga.SerialSagaMigration
import neton.saga.SerialSagaMigrationEndpoint
import neton.saga.SerialSagaMigrationPlan
import neton.saga.SerialSagaReservation
import neton.saga.SerialSagaRetirement
import neton.saga.RecoveryQueueGateBusy
import neton.saga.SerialSagaCapacity
import neton.saga.SerialSagaCapacityLimits
import neton.saga.SerialSagaCommandKey
import neton.saga.SerialSagaDefinition
import neton.saga.SerialSagaPendingCapacityPaused
import neton.saga.SerialSagaRecoveryCommand
import neton.saga.SerialSagaRuntime
import neton.saga.transaction
import neton.saga.verifySerialSagaStartup
import neton.saga.SerialSagaStep
import neton.saga.SerialSagaWriterFenced
import neton.saga.SerialSagaMaintenanceBusy
import neton.saga.SagaResultDisposition
import neton.saga.authorityProof
import neton.saga.currentSagaDeliveryTrace
import neton.durable.DurableStoragePaused
import neton.durable.DurableCommitUnavailable
import neton.durable.MigrationActivationReceipt
import neton.durable.MigrationGroupMember
import neton.durable.TimerActivationReceipt
import neton.durable.TimerMove

@Serializable
private data class SerialNextMove(val plan: SerialSagaMigrationPlan, val previous: SerialSagaActivation)

private suspend fun <T> preservingSerialContext(block: suspend () -> T): T {
    val http = currentHttpTrace()
    val log = currentCoroutineContext()[LogContext]
    val delivery = currentSagaDeliveryTrace()
    try {
        return block()
    } finally {
        check(currentHttpTrace() === http && currentCoroutineContext()[LogContext] == log &&
            currentSagaDeliveryTrace() === delivery)
    }
}

private suspend fun checkSerialBoundaries(db: DbContext, runtime: SerialSagaRuntime, move: SerialSagaMigration,
    plan: SerialSagaMigrationPlan, source: Boolean): String = withTimeout(5_000L) {
    val standby = !source && move.activation(plan) == null
    val intent = if (standby) null else {
        val started = checkNotNull(runtime.findStart("checkout", "original"))
        checkNotNull(runtime.status(started.sagaId)?.current)
    }
    var callbacks = 0
    val probe = object : SagaStepTransport {
        override suspend fun dispatch(intent: SagaStepIntent): SagaStepResult? { callbacks++; return null }
        override suspend fun query(intent: SagaStepIntent): SagaStepResult? { callbacks++; return null }
    }
    suspend fun reject(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        if (failure !is IllegalStateException || failure.message != "Saga API requires its own transaction boundary")
            throw failure ?: error("Standalone Saga API joined the caller")
        check(callbacks == 0 && currentCoroutineContext().job.children.none())
    }
    suspend fun exercise() {
        if (intent != null) {
            reject { runtime.runOne(probe) }
            reject { runtime.runWorker(probe, onWorkerFailure = { callbacks++ }) }
            reject { runtime.recordResult(intent.ref, SagaStepResult(1, true, JsonPrimitive(intent.operation))) }
        }
        if (source) {
            reject { move.prepareSource(plan) }
            reject { move.retirement(plan) }
            reject { move.freeze(plan) { callbacks++; null } }
        } else {
            reject { move.reserve(plan) }
            reject { move.reservation(plan) }
            reject { move.activation(plan) }
            reject { move.activate(plan) { callbacks++; null } }
        }
    }
    db.transaction { exercise() }
    // Standby cannot admit a prepared writer. Repeat on the target after activation.
    if (!standby) db.transaction(runtime) { exercise() }
    if (standby) "PLAIN_REJECTED" else "BOTH_REJECTED"
}

@Serializable
private data class SerialStart(val key: String, val version: Int, val input: JsonElement)

@Serializable
private data class SerialEvidence(val ref: SagaInvocationRef, val result: SagaStepResult)

@Serializable
private data class SerialCancel(val sagaId: String, val commandId: String, val expectedVersion: Int, val reason: String)

@Serializable
private data class SerialWait(val sagaId: String? = null, val waitMillis: Long, val plan: SerialSagaMigrationPlan? = null,
    val startKey: String? = null)

@Serializable
private data class SerialAuditQuery(val plan: SerialSagaMigrationPlan? = null, val receiptId: String? = null,
    val kind: String? = null, val commandId: String? = null)

internal fun serialSagaFixture(args: Array<String>, role: String, port: Int, auth: String, db: DbContext) {
    require(role in setOf("coordinator", "stock", "payment"))
    val json = Json
    val operator = getEnv("DC03_SAGA_OPERATOR")?.let { "Bearer $it" }
    val schema = SagaPayloadSchema(1) { it is JsonPrimitive && it.isString }
    val policy = SagaStepPolicy(60_000, retryMillis = 1_000,
        leaseMillis = getEnv("DC03_TRACE_SERIAL_LEASE_MS")?.toInt() ?: 10_000)
    fun action(role: String, operation: String) = SerialSagaAction(role, operation, schema, schema, policy) { it.input }
    val steps = listOf(
        SerialSagaStep("reserve", action("stock", "reserve"), action("stock", "release")),
        SerialSagaStep("capture", action("payment", "capture"), action("payment", "refund")),
        SerialSagaStep("ship", action("stock", "reject-shipment"), null),
    )
    val scope = SagaStartScope("serial-fixture", "local", "checkout")
    val endpoint = getEnv("DC03_TRACE_MIGRATION_ENDPOINT")?.let { json.decodeFromString<SerialSagaMigrationEndpoint>(it) }
    val epoch = endpoint?.epoch ?: 0L
    val limits = SerialSagaCapacityLimits(3, 1, 1)
    val capacity = when (val pool = getEnv("DC03_TRACE_SERIAL_CAPACITY_POOL")) {
        "disabled" -> null
        else -> SerialSagaCapacity(pool ?: "serial-fixture", limits, limits)
    }
    val client = if (role == "coordinator") {
        runBlocking { db.verifySerialSagaStartup(capacity) }
        HttpClient.create {
            getEnv("DC03_TRACE_SERIAL_HTTP_TIMEOUT_MS")?.toLong()?.let { requestMillis = it }
        }
    } else null
    val businessTables = when (getEnv("DC03_TRACE_SERIAL_BUSINESS")) {
        "2" -> listOf("fixture_start_effect", "fixture_start_order")
        "1" -> listOf("fixture_start_effect")
        else -> emptyList()
    }
    fun newRuntime(): SerialSagaRuntime {
        val versions = getEnv("DC03_TRACE_SERIAL_VERSIONS") ?: "1"
        val v1 = SerialSagaDefinition("checkout", 1, schema, steps)
        val v2 = SerialSagaDefinition("checkout", 2, schema,
            listOf(SerialSagaStep("capture-v2", action("payment", "capture-v2"), null)))
        val definitions = when (versions) {
            "1" -> listOf(v1)
            "2" -> listOf(v2)
            "1,2" -> listOf(v1, v2)
            else -> error("Unsupported fixture version set")
        }
        return SerialSagaRuntime(db, scope, definitions, epoch, capacity, businessTables)
    }
    val saga = client?.let { newRuntime() }
    val otherRuntime by lazy { newRuntime() }
    val archive = saga?.archiveStore(60_000)
    val migration = endpoint?.let { SerialSagaMigration(db, it, capacity, businessTables) }
    val controlOrigin = getEnv("DC03_TRACE_MIGRATION_PEER")

    suspend fun controlRead(operation: String, body: String): String? = try {
        val response = checkNotNull(client).request(HttpClientRequest(HttpClientMethod.Post,
            "${checkNotNull(controlOrigin)}/serial/$operation", HttpHeaders.of("Authorization" to checkNotNull(operator)),
            HttpClientBody.Json(body)))
        response.body.takeIf { response.statusCode == 200 }
    } catch (_: HttpClientException) { null }
    suspend fun proof(operation: String, plan: SerialSagaMigrationPlan) =
        controlRead(operation, json.encodeToString(plan))
    suspend fun activationProof(member: MigrationGroupMember): MigrationActivationReceipt? =
        controlRead("move-dependency", json.encodeToString(member))?.let {
            json.decodeFromString<MigrationActivationReceipt>(it)
        }
    val checkContext = getEnv("DC03_TRACE_SERIAL_CHECK_CONTEXT") == "1"
    suspend fun tick(block: suspend () -> SagaWorkerOutcome): String {
        if (!checkContext) return block().name
        val ingress = checkNotNull(currentHttpTrace())
        check(currentSagaDeliveryTrace() == null)
        val ambient = LogContext(ingress.traceId, ingress.spanId, requestId = "tick-request", userId = "tick-user")
        val outcome = preservingSerialContext {
            withContext(ambient) { preservingSerialContext(block) }
        }
        println("SERIAL_HTTP_RESTORED ${ingress.traceId} ${ingress.spanId} ${ingress.parentSpanId}")
        return outcome.name
    }
    val transport = client?.let { httpClient ->
        val peers = mapOf("stock" to checkNotNull(getEnv("DC03_TRACE_STOCK")),
            "payment" to checkNotNull(getEnv("DC03_TRACE_PAYMENT")))
        val attemptLogger = if (getEnv("DC03_TRACE_SERIAL_ATTEMPTS") != "1") null else
            object : Logger by defaultLoggerFactory().get("dc03.serial.saga") {
                override fun isEnabled(level: LogLevel) = level == LogLevel.DEBUG
                override fun debug(msg: String, fields: Fields) {
                    check(msg in setOf("saga.http.dispatch", "saga.http.query"))
                    check(fields.keys.all { it in setOf("outcome", "durationMillis", "traceId", "spanId") })
                    println("SERIAL_HTTP_END ${msg.substringAfterLast('.')} ${fields["outcome"]} " +
                        "${fields["durationMillis"]} ${fields["traceId"]} ${fields["spanId"]}")
                    if (fields["outcome"] == "MATCHED") error("fixture Saga attempt logger failed")
                }
            }
        val borrowed = if (!checkContext) httpClient else object : HttpClient by httpClient {
            override fun stream(request: HttpClientRequest) = flow {
                val delivery = currentSagaDeliveryTrace()
                val http = currentHttpTrace()
                val log = currentCoroutineContext()[LogContext]
                if (delivery == null) {
                    check(http == null && (log == null || log == LogContext("")))
                    check(request.headers["traceparent"] == null)
                } else {
                    checkNotNull(http)
                    check(http.traceId == delivery.traceId && http.parentSpanId == delivery.startSpanId)
                    check(http.spanId != delivery.startSpanId && log == LogContext(http.traceId, http.spanId))
                    check(request.headers["traceparent"] == "00-${http.traceId}-${http.spanId}-00")
                }
                println("SERIAL_HTTP_CONTEXT ${request.url.substringAfterLast('/')} " +
                    "${http?.traceId} ${http?.spanId} ${http?.parentSpanId}")
                httpClient.stream(request).collect { emit(it) }
            }
        }
        NetonHttpSagaStepTransport(borrowed, peers.mapValues { (_, origin) ->
            SagaHttpPeer("$origin/serial/dispatch", "$origin/serial/query", auth,
                propagateDeliveryTrace = getEnv("DC03_TRACE_SERIAL_PROPAGATE") == "1")
        }, attemptLogger)
    }

    var worker: Job? = null
    try { Neton.run(args) {
        http { this.port = port }
        if (saga != null && getEnv("DC03_TRACE_SERIAL_PROPAGATE") == "1") httpTraceContext { it == "127.0.0.1" }
        if (saga != null && getEnv("DC03_TRACE_SERIAL_AUTO") == "1") onStart {
            worker = CoroutineScope(Dispatchers.Default).launch {
                saga.runWorker(checkNotNull(transport), onStoragePaused = {
                    println("SERIAL_SAGA_STORAGE_PAUSED reason=DISK_FULL")
                }, onWorkerFailure = { println("SERIAL_SAGA_WORKER_PAUSED") },
                    onDiscardedReply = { println("SERIAL_SAGA_REPLY_DISCARDED reason=${it.name}") })
            }
        }
        routing {
            get("/ready") { it.response.text(role) }
            val routes = if (saga != null) listOf("enqueue", "enqueue-rollback", "enqueue-caught", "enqueue-invalid", "enqueue-child",
                "enqueue-wrong-runtime", "enqueue-wrong-runtime-join", "enqueue-replay-write",
                "start", "start-status", "status", "tick", "result", "cancel", "cancel-status", "recover", "recover-status", "archive", "archive-status")
            else listOf("dispatch", "query")
            val cutoverRoutes = if (migration != null) listOf("move-prepare", "move-next", "move-reserve", "move-reservation", "move-freeze",
                "move-retirement", "move-activate", "move-activation", "move-boundaries") else emptyList()
            val auditRoutes = if (migration != null) listOf("management-audit", "local-management-audit", "await-terminal") else emptyList()
            val workerRoutes = if (saga != null && getEnv("DC03_TRACE_SERIAL_STOP_CONTROL") == "1")
                listOf("worker-stop", "nested-tick") else emptyList()
            for (operation in routes + cutoverRoutes + auditRoutes + workerRoutes) post("/serial/$operation") { ctx ->
                val managing = operation.startsWith("cancel") || operation.startsWith("recover") || operation.startsWith("archive") ||
                    operation.startsWith("move-") || operation in workerRoutes
                val expected = if (managing || operation in auditRoutes) operator else auth
                if (expected == null || ctx.request.headers["Authorization"] != expected) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    return@post ctx.response.text("UNAUTHORIZED")
                }
                val raw = ctx.request.text()
                if (operation in cutoverRoutes) {
                    val next = if (operation == "move-next") json.decodeFromString<SerialNextMove>(raw) else null
                    val plan = next?.plan ?: json.decodeFromString<SerialSagaMigrationPlan>(raw)
                    val move = checkNotNull(migration)
                    val reply = try { when (operation) {
                        "move-boundaries" -> checkSerialBoundaries(db, checkNotNull(saga), move, plan, endpoint == plan.source)
                        "move-prepare" -> "PREPARED".takeIf { move.prepareSource(plan) }
                        "move-next" -> "PREPARED".takeIf { move.prepareNextSource(plan, checkNotNull(next).previous) }
                        "move-reserve" -> "RESERVED".takeIf { move.reserve(plan) }
                        "move-reservation" -> move.reservation(plan)?.let { json.encodeToString(it) }
                        "move-freeze" -> move.freeze(plan) { proof("move-reservation", it)?.let { body -> json.decodeFromString<SerialSagaReservation>(body) } }
                            ?.let { json.encodeToString(it) }
                        "move-retirement" -> move.retirement(plan)?.let { json.encodeToString(it) }
                        "move-activate" -> move.activateAfterDependencies(plan,
                            trustedRetirement = { proof("move-retirement", it)?.let { body -> json.decodeFromString<SerialSagaRetirement>(body) } },
                            trustedActivation = ::activationProof,
                            trustedTimerActivation = { timer: TimerMove ->
                                controlRead("move-timer-dependency", json.encodeToString(timer))?.let {
                                    json.decodeFromString<TimerActivationReceipt>(it)
                                }
                            })?.let { json.encodeToString(it) }
                        else -> move.activation(plan)?.let { json.encodeToString(it) }
                    } } catch (_: CommandEvidenceUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        return@post ctx.response.text("UNKNOWN")
                    } catch (_: SerialSagaMaintenanceBusy) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        return@post ctx.response.text("MAINTENANCE_BUSY")
                    } catch (_: SerialSagaWriterFenced) { null }
                    if (reply == null) ctx.response.status = HttpStatus.CONFLICT
                    return@post ctx.response.text(reply ?: "FENCED", "application/json")
                }
                var caughtRuntimeFailure: IllegalStateException? = null
                val reply = try { when (operation) {
                    "enqueue", "enqueue-rollback", "enqueue-caught", "enqueue-invalid", "enqueue-child",
                    "enqueue-wrong-runtime", "enqueue-wrong-runtime-join", "enqueue-replay-write" -> {
                        val runtime = checkNotNull(saga)
                        val start = json.decodeFromString<SerialStart>(raw)
                        suspend fun enqueue() = runtime.enqueueStart("checkout", start.key, start.version, start.input)
                        if (operation == "enqueue-invalid") {
                            suspend fun reject(block: suspend () -> Unit) {
                                try { block() } catch (_: IllegalStateException) { return }
                                error("Unprepared Saga start accepted")
                            }
                            reject { enqueue() }
                            db.transaction {
                                reject { enqueue() }
                                reject { db.transaction(runtime) { enqueue() } }
                            }
                            db.transaction(runtime) {
                                coroutineScope { async { reject { enqueue() } }.await() }
                                reject { runtime.start("checkout", start.key, start.version, start.input) }
                            }
                            "REJECTED"
                        } else db.transaction(runtime) {
                            val pending = transaction(runtime) { enqueue() }
                            if (operation == "enqueue-replay-write") {
                                check(!pending.created)
                                execute("INSERT INTO replay_write VALUES (1)")
                            }
                            if (pending.created) {
                                val args = mapOf("id" to pending.sagaId)
                                if ("fixture_start_order" in businessTables)
                                    execute("INSERT INTO fixture_start_order VALUES (CAST(:id AS uuid))", args)
                                execute("INSERT INTO fixture_start_effect VALUES (CAST(:id AS uuid))", args)
                            }
                            when (operation) {
                                "enqueue-wrong-runtime", "enqueue-wrong-runtime-join" -> {
                                    check(pending.created)
                                    try {
                                        if (operation == "enqueue-wrong-runtime") {
                                            otherRuntime.enqueueStart("checkout", start.key, start.version, start.input)
                                        } else {
                                            db.transaction<Unit>(otherRuntime) {
                                                throw AssertionError("Another runtime entered the prepared JOIN")
                                            }
                                        }
                                    } catch (failure: IllegalStateException) {
                                        // Let the owner return normally; only rollback-only may reject its commit.
                                        caughtRuntimeFailure = failure
                                    }
                                }
                                "enqueue-child" -> leavePendingBridgeChild()
                                "enqueue-rollback" -> throw SagaStartConflict()
                                "enqueue-caught" -> try {
                                    runtime.enqueueStart("checkout", start.key, start.version, JsonPrimitive("changed"))
                                    error("Inconsistent replay accepted")
                                } catch (_: SagaStartConflict) {
                                    execute("INSERT INTO fixture_start_effect VALUES (gen_random_uuid())")
                                }
                            }
                            pending.sagaId
                        }
                    }
                    "start" -> {
                        val start = json.decodeFromString<SerialStart>(raw)
                        checkNotNull(saga).start("checkout", start.key, start.version, start.input).sagaId
                    }
                    "start-status" -> checkNotNull(saga).findStart("checkout", raw)?.sagaId
                    "status" -> checkNotNull(saga).status(raw)?.let { "${it.state}|${it.flowVersion}|${it.current?.operation.orEmpty()}" }
                    "worker-stop" -> {
                        worker?.cancelAndJoin()
                        "STOPPED"
                    }
                    "nested-tick" -> tick {
                        val runtime = checkNotNull(saga)
                        val http = checkNotNull(transport)
                        runtime.runOne(object : SagaStepTransport by http {
                            override suspend fun dispatch(intent: SagaStepIntent): SagaStepResult? {
                                val parent = checkNotNull(currentSagaDeliveryTrace())
                                val local = checkNotNull(currentHttpTrace())
                                check(local.traceId == parent.traceId && local.parentSpanId == parent.startSpanId)
                                check(currentCoroutineContext()[LogContext] == LogContext(local.traceId, local.spanId))
                                println("SERIAL_TRANSPORT_CONTEXT ${local.traceId} ${local.spanId} ${local.parentSpanId}")
                                check(preservingSerialContext { runtime.runOne(http) } == SagaWorkerOutcome.PROGRESSED)
                                return preservingSerialContext { http.dispatch(intent) }
                            }
                        })
                    }
                    "tick" -> tick {
                        checkNotNull(saga).runOne(checkNotNull(transport)) {
                            println("SERIAL_SAGA_REPLY_DISCARDED reason=${it.name}")
                        }
                    }
                    "result" -> json.decodeFromString<SerialEvidence>(raw).let {
                        val disposition = checkNotNull(saga).recordResult(it.ref, it.result)
                        ctx.response.status = when (disposition) {
                            SagaResultDisposition.APPLIED, SagaResultDisposition.DUPLICATE, SagaResultDisposition.RECORDED -> HttpStatus.OK
                            SagaResultDisposition.NOT_MATCHED, SagaResultDisposition.CONFLICT -> HttpStatus.CONFLICT
                            SagaResultDisposition.INVALID -> HttpStatus.BAD_REQUEST
                            SagaResultDisposition.RETRY_AUTHORITY, SagaResultDisposition.DEFINITION_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
                        }
                        disposition.name
                    }
                    "await-terminal" -> {
                        val query = json.decodeFromString<SerialWait>(raw)
                        val plan = query.plan
                        val allowed: suspend () -> Boolean = {
                            db.transaction {
                                fetchAll("""
                                    UPDATE serial_fixture_wait_access SET checks=checks+1
                                    WHERE lane=:lane RETURNING granted AND (grant_limit IS NULL OR checks<=grant_limit) AS allowed
                                """.trimIndent(), mapOf("lane" to if (plan == null) "local" else "authority"))
                                    .single().boolean("allowed")
                            }
                        }
                        val result = when {
                            plan == null && query.startKey != null -> checkNotNull(saga).awaitStartTerminal("checkout", query.startKey, query.waitMillis, allowed)
                            plan == null -> checkNotNull(saga).awaitTerminal(requireNotNull(query.sagaId), query.waitMillis, allowed)
                            plan.scope != scope || plan.target != endpoint -> SerialSagaAuthorityStatus.Unknown
                            else -> SerialSagaAuthorityRead(db, plan, businessTables) { pinned ->
                                proof("move-retirement", pinned)?.let { json.decodeFromString<SerialSagaRetirement>(it).authorityProof() }
                            }.let { reader ->
                                if (query.startKey != null) reader.awaitStartTerminal("checkout", query.startKey, query.waitMillis, allowed)
                                else reader.awaitTerminal(requireNotNull(query.sagaId), query.waitMillis, allowed)
                            }
                        }
                        when (result) {
                            is SerialSagaAuthorityStatus.Found -> "${result.view.sagaId}|${result.view.state}|${result.view.revision}"
                            SerialSagaAuthorityStatus.NotFound -> null
                            SerialSagaAuthorityStatus.Forbidden -> throw CommandDenied()
                            SerialSagaAuthorityStatus.Unknown -> {
                                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                                "UNKNOWN"
                            }
                        }
                    }
                    "management-audit", "local-management-audit" -> {
                        val query = json.decodeFromString<SerialAuditQuery>(raw)
                        require((operation == "local-management-audit") == (query.plan == null))
                        if (query.plan != null && (query.plan.scope != scope || query.plan.target != endpoint)) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            return@post ctx.response.text("UNKNOWN")
                        }
                        val reader = if (query.plan == null) null else SerialSagaAuthorityRead(db, query.plan, businessTables) { plan ->
                            proof("move-retirement", plan)?.let { json.decodeFromString<SerialSagaRetirement>(it).authorityProof() }
                        }
                        val allowed: suspend () -> Boolean = {
                            operator != null && ctx.request.headers["Authorization"] == operator
                        }
                        val audit = if (query.receiptId != null) {
                            require(query.kind == null && query.commandId == null)
                            if (reader == null) checkNotNull(saga).managementAudit(query.receiptId, "operator", allowed)
                            else reader.managementAudit(query.receiptId, "operator", allowed)
                        } else {
                            val id = requireNotNull(query.commandId)
                            val key = when (query.kind) {
                                "archive" -> SerialSagaCommandKey.Archive(id)
                                "cancel" -> SerialSagaCommandKey.Cancel("checkout", id)
                                "recover" -> SerialSagaCommandKey.Recovery("checkout", id)
                                else -> throw IllegalArgumentException()
                            }
                            if (reader == null) checkNotNull(saga).findManagementAudit(key, "operator", allowed)
                            else reader.findManagementAudit(key, "operator", allowed)
                        }
                        when (audit) {
                            is AuthorityLookup.Found -> "${audit.value.receipt.receiptId}|${audit.value.commandId}|${audit.value.receipt.decision}"
                            AuthorityLookup.NotFound -> null
                            AuthorityLookup.Unknown -> {
                                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                                return@post ctx.response.text("UNKNOWN")
                            }
                        }
                    }
                    "cancel", "cancel-status" -> {
                        val cancel = json.decodeFromString<SerialCancel>(raw)
                        val command = SagaCancelCommand(cancel.sagaId, cancel.commandId, cancel.expectedVersion, cancel.reason)
                        val allowed: suspend () -> Boolean = { operator != null && ctx.request.headers["Authorization"] == operator }
                        val runtime = checkNotNull(saga)
                        val receipt = if (operation == "cancel") runtime.cancel("checkout", command, "operator", allowed)
                        else runtime.findCancel("checkout", command, "operator", allowed)
                        receipt?.let { json.encodeToString(it) }
                    }
                    "recover", "recover-status" -> {
                        // Fixture operator is the trusted source of recorded participant evidence.
                        val command = json.decodeFromString<SerialSagaRecoveryCommand>(raw)
                        val allowed: suspend () -> Boolean = { operator != null && ctx.request.headers["Authorization"] == operator }
                        val runtime = checkNotNull(saga)
                        val receipt = if (operation == "recover") runtime.recoverWithEvidence("checkout", command, "operator", allowed)
                        else runtime.findEvidenceRecovery("checkout", command, "operator", allowed)
                        receipt?.let { json.encodeToString(it) }
                    }
                    "archive", "archive-status" -> {
                        val command = json.decodeFromString<SerialSagaArchiveCommand>(raw)
                        val allowed: suspend () -> Boolean = { operator != null && ctx.request.headers["Authorization"] == operator }
                        val archival = checkNotNull(archive)
                        val receipt = if (operation == "archive") archival.archive(command, "operator", allowed)
                        else archival.findArchive(command, "operator", allowed)
                        receipt?.let { json.encodeToString(it) }
                    }
                    else -> {
                        val intent = json.decodeFromString<SagaStepIntent>(raw)
                        require(intent.participant == role && intent.operation in
                            if (role == "stock") setOf("reserve", "release", "reject-shipment")
                            else setOf("capture", "capture-v2", "refund"))
                        val wire = json.encodeToString(intent)
                        val proposal = SagaStepResult(1, intent.operation != "reject-shipment", JsonPrimitive(intent.operation))
                        db.transaction {
                            val key = mapOf("id" to intent.ref.invocationId)
                            if (operation == "dispatch") execute("""
                                INSERT INTO serial_fixture_effect(invocation_id,saga_id,operation,wire,result)
                                SELECT :id,:saga,:operation,:wire,:result
                                WHERE :deadline>floor(extract(epoch FROM clock_timestamp())*1000)
                                ON CONFLICT(invocation_id) DO NOTHING
                            """.trimIndent(), key + mapOf("saga" to intent.ref.sagaId, "operation" to intent.operation,
                                "wire" to wire, "result" to json.encodeToString(proposal), "deadline" to intent.deadlineEpochMillis))
                            fetchAll("SELECT wire,result FROM serial_fixture_effect WHERE invocation_id=:id", key)
                                .singleOrNull()?.let {
                                    require(it.string("wire") == wire)
                                    json.encodeToString(SagaHttpReceipt(1, intent.ref, intent.participant, intent.operation,
                                        json.decodeFromString<SagaStepResult>(it.string("result"))))
                                }
                        }
                    }
                } } catch (_: DurableStoragePaused) {
                    println("SERIAL_SAGA_STORAGE_PAUSED reason=DISK_FULL")
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                } catch (_: DurableCommitUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("STORAGE_PAUSED:WAL")
                } catch (_: RecoveryQueueGateBusy) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("CAPACITY_BUSY")
                } catch (_: SerialSagaPendingCapacityPaused) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("CAPACITY")
                } catch (_: neton.saga.SerialSagaCapacityProfileMismatch) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("CAPACITY_PROFILE_MISMATCH")
                } catch (_: SerialSagaWriterFenced) {
                    ctx.response.status = HttpStatus.CONFLICT
                    return@post ctx.response.text("FENCED")
                } catch (_: CommandDenied) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    return@post ctx.response.text("FORBIDDEN")
                } catch (_: CommandEvidenceUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("UNKNOWN")
                } catch (_: CommandIdentityConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    return@post ctx.response.text("CONFLICT")
                } catch (_: SagaStartConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    return@post ctx.response.text("CONFLICT")
                } catch (failure: IllegalStateException) {
                    if (failure === caughtRuntimeFailure) {
                        ctx.response.status = HttpStatus.CONFLICT
                        return@post ctx.response.text("WRONG_RUNTIME_ROLLBACK")
                    }
                    if (operation != "enqueue-child" || failure.message != "Durable transaction has unfinished child jobs")
                        throw failure
                    ctx.response.status = HttpStatus.CONFLICT
                    return@post ctx.response.text("UNFINISHED_CHILD")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    return@post ctx.response.text("INVALID")
                }
                if (reply == null) ctx.response.status = HttpStatus.NOT_FOUND
                ctx.response.text(reply ?: "UNKNOWN")
            }
        }
    } } finally {
        if (client != null) runBlocking {
            worker?.cancelAndJoin()
            client.close()
        }
    }
}

// The child is already suspended when the owner returns. Only rollback should cancel it.
internal suspend fun leavePendingBridgeChild() {
    CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
        kotlinx.coroutines.awaitCancellation()
    }
}

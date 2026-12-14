import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.event.DeliveryMode
import neton.core.event.DomainEvent
import neton.core.event.DomainEventBus
import neton.core.event.DomainEventCodec
import neton.core.event.DomainEventListener
import neton.core.event.PendingEventRecord
import neton.core.config.getEnv
import neton.core.http.HttpStatus
import neton.core.http.HttpHeaders
import neton.database.api.DbContext
import neton.database.adapter.sqlx.SqlxDatabase
import neton.durable.DurableClient
import neton.durable.LegacyEventBridge
import neton.durable.DurableCommand
import neton.durable.DurableQueryCommand
import neton.durable.MigrationBatchConflict
import neton.durable.NetonHttpOutboxTransport
import neton.durable.NetonHttpQueryCommandTransport
import neton.durable.OutboxDispatcher
import neton.durable.OutboxFanOut
import neton.durable.OutboxFanOutReceipt
import neton.durable.OutboxFanOutTarget
import neton.durable.OutboxCompactionRejected
import neton.durable.OutboxHttpPeer
import neton.http.diagnostics.httpRouteDiagnostics
import neton.http.diagnostics.httpTraceContext
import neton.logging.Fields
import neton.logging.LogContext
import neton.logging.LogLevel
import neton.logging.Logger
import neton.logging.defaultLoggerFactory
import neton.durable.OutboxHttpRoute
import neton.durable.OutboxAdmissionRejected
import neton.durable.DurableStoragePaused
import neton.durable.OutboxMigrationGate
import neton.durable.OutboxContinuationMove
import neton.durable.OutboxContinuationOffer
import neton.durable.OutboxOperationStatus
import neton.durable.OutboxReadAccess
import neton.durable.OutboxRecovery
import neton.durable.CommandEvidenceUnavailable
import neton.durable.OutboxRecoveryCommand
import neton.durable.OutboxRetention
import neton.durable.CommandDenied
import neton.durable.CommandIdentityConflict
import neton.durable.OutboxResultStatus
import neton.durable.OutboxScope
import neton.durable.OutboxTransport
import neton.durable.OutboxWriter
import neton.durable.OutboxWriterUnavailable
import neton.durable.RestoredOutboxReconciliation
import neton.durable.SenderTargetResults
import neton.durable.InboxScope
import neton.durable.PostgresQueryCommandDispatcher
import neton.durable.Submission
import neton.durable.SubmissionConflict
import neton.durable.SubmissionExpired
import neton.durable.SubmissionLookup
import neton.durable.transaction
import neton.http.http
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
internal data class QueryCommandInput(val key: String, val commands: List<DurableQueryCommand>, val retentionUntil: Long,
    val localEffect: Boolean = false, val rollBack: Boolean = false, val prepared: Boolean = false,
    val lateMutation: Boolean = false)

@Serializable
internal data class CallbackCommandInput(val operationId: String, val commands: List<DurableCommand>,
    val localEffect: Boolean = false, val rollBack: Boolean = false)

@Serializable
private data class OutboxInput(
    val key: String, val payload: String = "", val deadline: Long = 0,
    val destination: String = "notifications", val target: String = "ledger",
    val subscriptionVersion: Int = 1, val schemaVersion: Int = 1,
    val retentionDeadline: Long? = null,
    val firstDeadline: Long? = null,
    val waitMillis: Long = 0,
    val grantLimit: Int? = null,
    val checkpoint: String? = null,
) {
    fun submission() = Submission(key, destination, target, subscriptionVersion, "order-created",
        schemaVersion, payload, deadline, deadline, retentionDeadline ?: deadline)
}

@Serializable
private data class OutboxExportRequest(val after: String? = null, val limit: Int)

@Serializable
private data class ContinuationDrainRequest(val move: OutboxContinuationMove, val graceMillis: Long)

@Serializable
internal data class FanOutInput(val key: String, val payload: String, val deadline: Long,
    val prepared: Boolean = false, val rollBack: Boolean = false, val lateMutation: Boolean = false)

@Serializable
private data class OutboxStatusRequest(
    val operationId: String, val waitMillis: Long = 0, val checkpoint: String? = null,
)

@Serializable
internal data class OutboxReplayRequest(val operationId: String, val commandId: String, val expectedAttempts: Int,
    val hold: Boolean = false)

private class OutboxStatusCheckpoint(val revoked: Boolean) {
    val reached = CompletableDeferred<Unit>()
    val resume = CompletableDeferred<Unit>()
}

private class FixtureOutboxRollback : RuntimeException()

private class InvoiceCreated(val amount: String) : DomainEvent

private fun invoiceListener(id: String) = object : DomainEventListener<InvoiceCreated> {
    override val eventType = InvoiceCreated::class
    override val listenerId = id
    override val mode = DeliveryMode.RETRYABLE
    override suspend fun onEvent(event: InvoiceCreated) = error("Retryable listener ran inline")
}

private fun invoiceBus(events: LegacyEventBridge, input: OutboxInput, mode: String): DomainEventBus {
    val retained: suspend DbContext.(PendingEventRecord) -> Unit = { record ->
        check(record.listenerId == "audit" && record.eventType == InvoiceCreated::class.qualifiedName)
        check(execute("""
            INSERT INTO fixture_retained_event(event_id,payload) VALUES (:id,:payload)
            ON CONFLICT(event_id) DO UPDATE SET payload=excluded.payload
            WHERE fixture_retained_event.payload=excluded.payload
        """.trimIndent(), mapOf("id" to input.key, "payload" to record.payload)) == 1L)
        if (mode == "legacy-bus-caught") throw FixtureOutboxRollback()
    }
    val routes = mutableMapOf("audit" to retained)
    if (mode == "legacy-bus-duplicate") routes["orders"] = retained
    val store = events.publisherStore(InvoiceCreated::class, "order-created", routes) { record ->
        check(record.eventType == InvoiceCreated::class.qualifiedName && record.listenerId == "orders")
        neton.durable.LegacyEventIdentity(input.key, input.deadline, input.deadline,
            input.retentionDeadline ?: input.deadline)
    }
    routes.clear()
    val listeners = listOf(invoiceListener("orders"), invoiceListener("audit"))
    return DomainEventBus(if (mode == "legacy-bus-reverse") listeners.reversed() else listeners).apply {
        attachStore(store, object : DomainEventCodec {
            override fun encode(event: DomainEvent) = (event as InvoiceCreated).amount
            override fun decode(eventType: String, payload: String) = InvoiceCreated(payload)
        })
        seal()
    }
}

private class OutboxRelayWitness(private val db: DbContext) : DbContext by db {
    val firstTurn = CompletableDeferred<Boolean>()
    val decodedReceipt = CompletableDeferred<String>()
    val nextTurn = CompletableDeferred<String>()
    private val settlement = CompletableDeferred<Unit>()
    private val schemaProbe = CompletableDeferred<Unit>()

    override suspend fun <R> transaction(block: suspend DbContext.() -> R): R {
        val result = db.transaction(block)
        // The bounded schema probe runs once before the first actual polling transaction.
        if (schemaProbe.complete(Unit)) return result
        firstTurn.complete(true)
        // After decoding proof, observe both the settlement and the next claim transaction return.
        if (decodedReceipt.isCompleted && !nextTurn.isCompleted && !settlement.complete(Unit)) {
            nextTurn.complete(decodedReceipt.await())
        }
        return result
    }
}

private suspend fun rejectOutboxMisuse(message: String, attempt: suspend () -> Unit) {
    try {
        attempt()
    } catch (error: IllegalStateException) {
        check(error.message?.contains(message) == true) { "Wrong rejection for: $message" }
        return
    }
    error("Outbox misuse was not rejected: $message")
}

@OptIn(neton.core.annotations.InternalNetonApi::class)
internal fun keyedOutboxFixture(args: Array<String>, port: Int, auth: String, db: DbContext) {
    val writer = OutboxWriter(getEnv("DC03_OUTBOX_RESOURCE") ?: "outbox-fixture",
        getEnv("DC03_OUTBOX_GENERATION")?.toLong() ?: 1L)
    val nextGeneration = if (writer.generation == Long.MAX_VALUE) 1L else writer.generation + 1
    fun client(caller: String = "orders", tenant: String = "local", generation: Long = writer.generation) =
        DurableClient(db, OutboxScope("dc03", tenant, caller), writer.copy(generation = generation))
    val outbox = client()
    val legacy = getEnv("DC03_LEGACY_PLAN")?.let {
        LegacyEventBridge(db, OutboxScope("dc03", "local", "orders"), writer, it,
            checkNotNull(getEnv("DC03_LEGACY_MANIFEST")), checkNotNull(getEnv("DC03_LEGACY_RECEIPT")))
    }
    val retention = OutboxRetention(db, writer)
    val sweepMillis = (getEnv("DC03_OUTBOX_RETENTION_MILLIS") ?: "0").toLong()
    require(sweepMillis == 0L || sweepMillis in 100..3_600_000)
    val alternateCaller = client(caller = "other")
    val alternateTenant = client(tenant = "other")
    val nextRoute = client(generation = nextGeneration)
    val statusCheckpoints = mapOf("handoff" to OutboxStatusCheckpoint(false), "revoked" to OutboxStatusCheckpoint(true),
        "recovery" to OutboxStatusCheckpoint(false), "recovery-read" to OutboxStatusCheckpoint(true),
        "reconcile-revoked" to OutboxStatusCheckpoint(true), "reconcile-read-revoked" to OutboxStatusCheckpoint(true))
    val peerUrl = getEnv("DC03_OUTBOX_PEER")
    val continuationPeer = getEnv("DC03_OUTBOX_CONTINUATION_PEER")
    val lookupUrl = getEnv("DC03_OUTBOX_LOOKUP")
    val propagateTrace = getEnv("DC03_TRACE_PROPAGATE") == "1"
    val exportResultTrace = getEnv("DC03_EXPORT_RESULT_TRACE") == "1"
    val resultTraceWitness = if (exportResultTrace) MutableStateFlow<List<List<String>>>(emptyList()) else null
    val fanOut = if (getEnv("DC03_OUTBOX_FANOUT") == "1") OutboxFanOut(db, OutboxScope("dc03", "local", "orders"), writer)
        else null
    val targets = (when {
        fanOut == null -> listOf("ledger")
        getEnv("DC03_FANOUT_THREE") == "1" -> listOf("ledger", "warehouse", "audit")
        else -> listOf("ledger", "audit")
    })
        .map { OutboxFanOutTarget(it, "notifications") }
    val drainFixture = getEnv("DC03_OUTBOX_DRAIN") == "1"
    val singleAttempt = getEnv("DC03_OUTBOX_STOP_ON_FAILURE") == "1"
    val eventStopAuth = getEnv("DC03_TRACE_EVENT_STOP_TOKEN")?.let { "Bearer $it" }
    val witness = if ((drainFixture || eventStopAuth != null) && peerUrl != null) OutboxRelayWitness(db) else null
    val resultPeers = listOf("ledger", "audit").mapNotNull { name ->
        getEnv("DC03_RESULT_PEER_${name.uppercase()}")?.let { name to it }
    }.toMap()
    val commandPeers = mapOf("ledger" to getEnv("DC03_QUERY_DISPATCH_URL"),
        "audit" to getEnv("DC03_QUERY_DISPATCH_URL_AUDIT")).mapNotNull { (target, url) ->
        url?.let { target to it }
    }.toMap()
    val commandNamespace = getEnv("DC03_COMMAND_SCOPE") ?: "dc03-command"
    val commandLog = getEnv("DC03_TRACE_COMMAND_LOG") == "1"
    val httpClient = if (peerUrl != null || continuationPeer != null || lookupUrl != null ||
        resultPeers.isNotEmpty() || commandPeers.isNotEmpty()) {
        HttpClient.create {
            getEnv("DC03_COMMAND_HTTP_TIMEOUT_MS")?.toLong()?.let { requestMillis = it }
        }
    } else null
    val lookupLogger = if (getEnv("DC03_TRACE_LOOKUP_LOG") != "1") null else
        object : Logger by defaultLoggerFactory().get("dc03.outbox.lookup.fixture") {
            override fun isEnabled(level: LogLevel) = level == LogLevel.DEBUG

            override fun debug(msg: String, fields: Fields) {
                check(msg == "durable.outbox.http.lookup")
                check(fields.keys == setOf("outcome", "durationMillis"))
                println("OUTBOX_LOOKUP_END ${fields["outcome"]} ${fields["durationMillis"]}")
                if (fields["outcome"] == "MISMATCHED") error("fixture lookup logger failed")
            }
        }
    val httpTransport = httpClient?.takeIf { peerUrl != null || lookupUrl != null }?.let {
        NetonHttpOutboxTransport(it, targets.associate { target ->
            OutboxHttpRoute(target.destination, target.targetId) to
                OutboxHttpPeer(checkNotNull(peerUrl ?: lookupUrl), auth, lookupUrl,
                    propagateDeliveryTrace = propagateTrace)
        }, lookupLogger)
    }
    var relay: Job? = null
    var sweeper: Job? = null
    var commandWorker: Job? = null
    val poolSampler = MutableStateFlow<Job?>(null)

    try { Neton.run(args) {
        http { this.port = port }
        if (exportResultTrace || (propagateTrace && (fanOut != null || commandPeers.isNotEmpty())) ||
            (commandLog && commandPeers.isNotEmpty())) {
            httpTraceContext { it == "127.0.0.1" }
        }
        if (resultTraceWitness != null) httpRouteDiagnostics(exporter = { event ->
            if (event.routePattern == "/outbox/results/observe" && event.httpStatus == 200) {
                val log = checkNotNull(currentCoroutineContext()[LogContext])
                check(log.traceId == event.traceId)
                // The exporter is serial. Three entries are enough to detect an extra observation.
                val observed = resultTraceWitness.value
                if (observed.size < 3) resultTraceWitness.value = observed + listOf(listOf(event.traceId, checkNotNull(log.requestId)))
            }
        })
        if (sweepMillis > 0) onStart {
            val sweepLimit = (getEnv("DC03_OUTBOX_RETENTION_LIMIT") ?: "1").toInt()
            require(sweepLimit in 1..64)
            sweeper = CoroutineScope(Dispatchers.Default).launch {
                retention.run(sweepMillis, limit = sweepLimit) {
                    println("OUTBOX_RETENTION_SWEEP_FAILED")
                    check(getEnv("DC03_OUTBOX_RETENTION_OBSERVER_FAILURE") != "1") { "fixture retention observer failed" }
                }
            }
        }
        if (peerUrl != null && httpTransport != null) onStart {
            val transport = if (witness == null) httpTransport else OutboxTransport { event ->
                httpTransport.deliver(event)?.also {
                    witness.decodedReceipt.complete(it.receiptId)
                    // Keep the actual peer receipt in flight until the renewal is cancelled.
                    if (eventStopAuth != null) awaitCancellation()
                }
            }
            relay = CoroutineScope(Dispatchers.Default).launch {
                OutboxDispatcher(witness ?: db, writer, transport, concurrency = (getEnv("DC03_OUTBOX_CONCURRENCY") ?: "1").toInt(),
                    maxAttempts = (getEnv("DC03_OUTBOX_MAX_ATTEMPTS") ?: "8").toInt(),
                    pollMillis = 25, sendMillis = if (drainFixture) 60_000 else 2_000,
                    leaseMillis = if (drainFixture) 120_000 else 10_000,
                    initialBackoffMillis = 750, maxBackoffMillis = 3_000,
                    onWorkerFailure = {
                        // Freeze the first failed turn before recovery can claim another row.
                        if (singleAttempt) coroutineContext[Job]!!.cancel()
                        witness?.firstTurn?.complete(false)
                        witness?.nextTurn?.complete("WORKER_FAILED")
                    }).run(onStoragePaused = {
                        println("OUTBOX_DISPATCH_STORAGE_PAUSED reason=DISK_FULL")
                        witness?.firstTurn?.complete(false)
                        witness?.nextTurn?.complete("WORKER_FAILED")
                    })
            }
        }
        if (commandPeers.isNotEmpty()) onStart {
            val token = "Bearer " + requireNotNull(getEnv("DC03_QUERY_COMMAND_TOKEN"))
            val peers = commandPeers.map { (target, url) ->
                val lookup = if (target == "ledger") getEnv("DC03_QUERY_DISPATCH_LOOKUP") else null
                InboxScope(commandNamespace, "local", "orders", target) to
                    OutboxHttpPeer(url, token, lookup, propagateDeliveryTrace = propagateTrace)
            }.toMap()
            val attemptLogger = if (!commandLog) null else
                object : Logger by defaultLoggerFactory().get("dc03.command.fixture") {
                    override fun isEnabled(level: LogLevel) = level == LogLevel.DEBUG

                    override fun debug(msg: String, fields: Fields) {
                        check(msg in setOf("durable.command.http.attempt", "durable.command.http.lookup"))
                        check(fields.keys.all { it in setOf("outcome", "durationMillis", "traceId", "spanId") })
                        println("COMMAND_HTTP_END ${msg.substringAfterLast('.')} ${fields["outcome"]} " +
                            "${fields["durationMillis"]} ${fields["traceId"]} ${fields["spanId"]}")
                        if (fields["outcome"] == "TERMINAL_RESPONSE") error("fixture command logger failed")
                    }
                }
            val transport = NetonHttpQueryCommandTransport(checkNotNull(httpClient), peers, attemptLogger)
            commandWorker = CoroutineScope(Dispatchers.Default).launch {
                PostgresQueryCommandDispatcher(db, OutboxScope(commandNamespace, "local", "orders"), writer, transport)
                    .run(onStoragePaused = { println("QUERY_COMMAND_STORAGE_PAUSED reason=DISK_FULL") },
                        onWorkerFailure = { println("QUERY_COMMAND_WORKER_PAUSED") })
            }
        }
        routing {
            get("/ready") { it.response.text("outbox") }
            if (getEnv("DC03_POOL_SAMPLE") == "1") {
                val totals = MutableStateFlow(Triple(0, 0, 0))
                post("/fixture/pool") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else when (ctx.request.text()) {
                        "begin" -> {
                            val job = CoroutineScope(Dispatchers.Default).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                                while (true) {
                                    SqlxDatabase.poolOccupancy()?.let { sample ->
                                        val (n, size, busy) = totals.value
                                        totals.value = Triple(n + 1, maxOf(size, sample.size), maxOf(busy, sample.busy))
                                    }
                                    delay(1)
                                }
                            }
                            check(poolSampler.compareAndSet(null, job))
                            job.start()
                            ctx.response.text("sampling")
                        }
                        "end" -> {
                            checkNotNull(poolSampler.value).cancelAndJoin()
                            val (n, size, busy) = totals.value
                            ctx.response.text("$n|$size|$busy")
                        }
                        else -> error("Unexpected pool sample command")
                    }
                }
            }
            if (eventStopAuth != null && witness != null) {
                for (op in listOf("cancel", "join")) post("/fixture/event-worker/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != eventStopAuth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        val worker = checkNotNull(relay)
                        if (op == "cancel") {
                            val receipt = withTimeout(5_000) { witness.decodedReceipt.await() }
                            check(worker.isActive)
                            worker.cancel()
                            ctx.response.text(receipt)
                        } else {
                            withTimeout(5_000) { worker.join() }
                            check(worker.isCancelled && !witness.nextTurn.isCompleted)
                            ctx.response.text("stopped")
                        }
                    }
                }
            }
            val commandStopAuth = getEnv("DC03_COMMAND_STOP_TOKEN")?.let { "Bearer $it" }
            if (commandStopAuth != null && commandPeers.isNotEmpty()) post("/fixture/command-worker/stop") { ctx ->
                if (ctx.request.headers["Authorization"] != commandStopAuth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else {
                    checkNotNull(commandWorker).cancelAndJoin()
                    ctx.response.text("stopped")
                }
            }
            if (resultTraceWitness != null) get("/fixture/result-route-exports") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else ctx.response.text(Json.encodeToString(resultTraceWitness.value), "application/json")
            }
            if (getEnv("DC03_CALLBACK_COMMAND_ENQUEUE") == "1") {
                val callbackCommands = SenderTargetResults(db, OutboxScope(commandNamespace, "local", "orders"), writer)
                post("/outbox/callback-commands") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val input = Json.decodeFromString<CallbackCommandInput>(ctx.request.text())
                        val id = if (input.localEffect) db.transaction(callbackCommands) { enlisted ->
                            enlisted.enqueueCallback(input.operationId, input.commands) { operation ->
                                check(execute("INSERT INTO fixture_callback_effect VALUES (CAST(:id AS uuid))",
                                    mapOf("id" to operation)) == 1L)
                                if (input.rollBack) throw FixtureOutboxRollback()
                            }.operationId
                        } else callbackCommands.enqueueCallbackCommands(input.operationId, input.commands).operationId
                        ctx.response.text(id)
                    } catch (_: FixtureOutboxRollback) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ROLLED_BACK")
                    } catch (_: SubmissionConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ID_CONFLICT")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    }
                }
            }
            if (getEnv("DC03_QUERY_COMMAND_ENQUEUE") == "1") {
                val queryCommands = SenderTargetResults(db, OutboxScope("dc03-command", "local", "orders"), writer)
                post("/outbox/query-commands") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val input = Json.decodeFromString<QueryCommandInput>(ctx.request.text())
                        val effect: suspend DbContext.(String) -> Unit = { id ->
                            check(execute("INSERT INTO fixture_query_effect VALUES (CAST(:id AS uuid))", mapOf("id" to id)) == 1L)
                            if (input.rollBack) throw FixtureOutboxRollback()
                        }
                        val operationId = if (input.prepared) {
                            db.transaction(queryCommands) {
                                val operation = transaction(queryCommands) { enlisted ->
                                    enlisted.enqueue(input.key, input.commands, input.retentionUntil,
                                        effect.takeIf { input.localEffect }).operationId
                                }
                                if (input.lateMutation) check(execute("""
                                    UPDATE nd_result_target SET query_wire='{}'
                                    WHERE operation_id=CAST(:id AS uuid) AND target_id='other'
                                """.trimIndent(), mapOf("id" to operation)) == 1L)
                                operation
                            }
                        } else if (input.localEffect) {
                            queryCommands.enqueueQueryCommands(input.key, input.commands, input.retentionUntil, effect).operationId
                        } else queryCommands.enqueueQueryCommands(input.key, input.commands, input.retentionUntil).operationId
                        ctx.response.text(operationId)
                    } catch (_: OutboxAdmissionRejected) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("ADMISSION_REJECTED")
                    } catch (_: FixtureOutboxRollback) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ROLLED_BACK")
                    } catch (_: SubmissionConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ID_CONFLICT")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    }
                }
            }
            if (resultPeers.isNotEmpty()) senderResultFixture(
                SenderTargetResults(db, OutboxScope(getEnv("DC03_RESULT_NAMESPACE") ?: "dc03", "local", "orders"), writer),
                checkNotNull(httpClient), auth, resultPeers,
                resultPeers.keys.mapNotNull { name ->
                    getEnv("DC03_RESULT_PUSH_TOKEN_${name.uppercase()}")?.let { name to "Bearer $it" }
                }.toMap(), resultPeers.keys.mapNotNull { name ->
                    getEnv("DC03_RESULT_PUSH_URL_${name.uppercase()}")?.let { name to it }
                }.toMap())
            if (fanOut != null) post("/outbox/submit-fanout") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val input = Json.decodeFromString<FanOutInput>(ctx.request.text())
                    val receipt = if (input.prepared) {
                        val result = db.transaction(fanOut) {
                            val group = transaction(fanOut) { enlisted ->
                                enlisted.enqueue(input.key, targets, "order-created", 1, input.payload,
                                    input.deadline, input.deadline, input.deadline) { id ->
                                    check(execute("INSERT INTO fixture_fanout_effect VALUES (CAST(:id AS uuid))",
                                        mapOf("id" to id)) == 1L)
                                    if (input.rollBack) throw FixtureOutboxRollback()
                                }
                            }
                            if (input.lateMutation) check(execute("""
                                UPDATE nd_outbox SET replay_limit=1
                                WHERE fanout_invocation_id=CAST(:id AS uuid) AND target_id='ledger'
                            """.trimIndent(), mapOf("id" to group.invocationId)) == 1L)
                            group
                        }
                        OutboxFanOutReceipt(result.invocationId, result.members)
                    } else fanOut.submit(input.key, targets, "order-created", 1, input.payload,
                        input.deadline, input.deadline, input.deadline)
                    ctx.response.text(Json.encodeToString(receipt), "application/json")
                } catch (_: FixtureOutboxRollback) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ROLLED_BACK")
                } catch (_: OutboxAdmissionRejected) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("ADMISSION_REJECTED")
                } catch (_: OutboxWriterUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                } catch (_: SubmissionConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("CONFLICT")
                }
            }
            if (fanOut != null) for (op in listOf("status-fanout", "status-fanout-other", "status-fanout-denied",
                "status-fanout-revoke", "status-fanout-wait")) {
                post("/outbox/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    val group = if (op.endsWith("-other")) OutboxFanOut(db, OutboxScope("dc03", "local", "other"), writer)
                        else fanOut
                    var checks = 0
                    val wait = op.endsWith("-revoke") || op.endsWith("-wait")
                    val status = group.awaitHandoff(ctx.request.text(), if (wait) 2000L else 0L) { _, _ ->
                        checks++
                        !op.endsWith("-denied") && (!op.endsWith("-revoke") || checks <= 2)
                    }
                    ctx.response.text(Json.encodeToString(status), "application/json")
                }
            }
            post("/outbox/compact") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    ctx.response.text(retention.compactAcknowledged(ctx.request.text().toInt()).toString())
                } catch (_: OutboxCompactionRejected) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                } catch (_: OutboxWriterUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
            for (op in listOf("recover", "recover-denied")) post("/outbox/$op") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val input = Json.decodeFromString<OutboxReplayRequest>(ctx.request.text())
                    val result = OutboxRecovery(db, OutboxScope("dc03", "local", "orders"), writer).replay(
                        OutboxRecoveryCommand(input.operationId, input.commandId, input.expectedAttempts, "OPERATOR_RETRY"),
                        "fixture-operator") {
                        if (input.hold && op == "recover") {
                            val checkpoint = statusCheckpoints.getValue("recovery")
                            checkpoint.reached.complete(Unit)
                            withTimeout(7_000) { checkpoint.resume.await() }
                        }
                        op == "recover"
                    }
                    ctx.response.text(Json.encodeToString(result))
                } catch (_: DurableStoragePaused) {
                    println("OUTBOX_RECOVERY_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                } catch (_: CommandEvidenceUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                } catch (_: CommandDenied) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    ctx.response.text("DENIED")
                } catch (_: CommandIdentityConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ID_CONFLICT")
                } catch (_: OutboxAdmissionRejected) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ADMISSION_REJECTED")
                } catch (_: OutboxWriterUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                }
            }
            post("/outbox/recover-status") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val input = Json.decodeFromString<OutboxReplayRequest>(ctx.request.text())
                    val receipt = OutboxRecovery(db, OutboxScope("dc03", "local", "orders"), writer).lookup(
                        OutboxRecoveryCommand(input.operationId, input.commandId, input.expectedAttempts, "OPERATOR_RETRY"),
                        "fixture-operator") {
                        !input.hold || !statusCheckpoints.getValue("recovery-read").resume.isCompleted
                    }
                    if (receipt == null) ctx.response.status = HttpStatus.NOT_FOUND
                    ctx.response.text(receipt?.let { Json.encodeToString(it) } ?: "UNKNOWN")
                } catch (_: CommandEvidenceUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                } catch (_: CommandDenied) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    ctx.response.text("DENIED")
                } catch (_: OutboxWriterUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                }
            }
            for (op in listOf("status", "status-other", "status-tenant", "status-next", "status-denied",
                "await-handoff", "await-result", "await-result-denied", "reconcile", "reconcile-restored")) post("/outbox/$op") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                    return@post null
                }
                val input = Json.decodeFromString<OutboxStatusRequest>(ctx.request.text())
                val (scoped, scope) = when (op) {
                    "status-other" -> alternateCaller to OutboxScope("dc03", "local", "other")
                    "status-tenant" -> alternateTenant to OutboxScope("dc03", "other", "orders")
                    "status-next" -> nextRoute to OutboxScope("dc03", "local", "orders")
                    else -> outbox to OutboxScope("dc03", "local", "orders")
                }
                val checkpoint = input.checkpoint?.let(statusCheckpoints::getValue)
                var checks = 0
                val access = OutboxReadAccess { observedScope, observedId ->
                    check(observedScope == scope && observedId == input.operationId)
                    if (input.checkpoint == "reconcile-revoked" || input.checkpoint == "reconcile-read-revoked") {
                        return@OutboxReadAccess !checkNotNull(checkpoint).resume.isCompleted
                    }
                    // Each read checks before storage and before delivery. Pause before the second read.
                    if (checkpoint != null && ++checks == 3) {
                        checkpoint.reached.complete(Unit)
                        withTimeout(7_000) { checkpoint.resume.await() }
                    }
                    !op.endsWith("-denied") && !(checkpoint?.revoked == true && checks > 3)
                }
                val result = try {
                    when (op) {
                        "await-handoff" -> Json.encodeToString<OutboxOperationStatus>(
                            scoped.awaitHandoff(input.operationId, input.waitMillis, access))
                        "await-result", "await-result-denied" -> Json.encodeToString<OutboxResultStatus>(
                            scoped.awaitResult(input.operationId, access))
                        "reconcile" -> scoped.reconcileHandoff(input.operationId, access) { event -> httpTransport?.query(event) }.name
                        "reconcile-restored" -> RestoredOutboxReconciliation(db, scope, writer)
                            .reconcile(input.operationId, access) { event -> httpTransport?.query(event) }.name
                        else -> Json.encodeToString<OutboxOperationStatus>(scoped.status(input.operationId, access))
                    }
                } catch (_: DurableStoragePaused) {
                    println("OUTBOX_RECONCILE_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    "STORAGE_PAUSED:DISK_FULL"
                }
                ctx.response.text(result)
            }
            for ((name, checkpoint) in statusCheckpoints) {
                post("/outbox/status-checkpoint/$name") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else if (withTimeoutOrNull(7_000) { checkpoint.reached.await(); true } == true) {
                        ctx.response.text("REACHED")
                    } else {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNOBSERVED")
                    }
                }
                post("/outbox/status-resume/$name") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        checkpoint.resume.complete(Unit)
                        ctx.response.text("RESUMED")
                    }
                }
            }
            if (drainFixture) {
                val gate = OutboxMigrationGate(db, writer)
                val nextGate = OutboxMigrationGate(db, writer.copy(generation = nextGeneration))
                for (op in listOf("drain", "freeze", "drain-next", "freeze-next", "await-relay", "await-poll",
                    "manifest", "export", "continuation-offer", "continuation-drain")) post("/outbox/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val selected = if (op.endsWith("-next")) nextGate else gate
                        val result = when (op) {
                            "drain", "drain-next" -> selected.beginDrain(Json.decodeFromString<Long>(ctx.request.text())).toString()
                            "freeze", "freeze-next" -> selected.freeze().toString()
                            "await-relay" -> withTimeoutOrNull(8_000) { witness?.nextTurn?.await() }
                            "await-poll" -> withTimeoutOrNull(8_000) { witness?.firstTurn?.await() }
                                ?.takeIf { it }?.let { "POLLED" }
                            "manifest" -> gate.manifestDigest()
                            "continuation-offer" -> Json.encodeToString(
                                gate.reserveContinuationTarget(Json.decodeFromString(ctx.request.text())))
                            "continuation-drain" -> {
                                val req = Json.decodeFromString<ContinuationDrainRequest>(ctx.request.text())
                                gate.beginContinuationDrain(req.move, req.graceMillis) { move ->
                                    val peer = continuationPeer ?: return@beginContinuationDrain null
                                    val response = try {
                                        checkNotNull(httpClient).request(HttpClientRequest(HttpClientMethod.Post,
                                            "$peer/outbox/continuation-offer", HttpHeaders.of("Authorization" to auth),
                                            HttpClientBody.Json(Json.encodeToString(move))))
                                    } catch (_: HttpClientException) { return@beginContinuationDrain null }
                                    if (response.statusCode == 200) Json.decodeFromString<OutboxContinuationOffer>(response.body)
                                    else null
                                }.toString()
                            }
                            else -> {
                                val req = Json.decodeFromString<OutboxExportRequest>(ctx.request.text())
                                gate.exportPage(req.after, req.limit)?.let { Json.encodeToString(it) }
                            }
                        }
                        if (result == null) ctx.response.status =
                            if (op == "export") HttpStatus.NOT_FOUND else HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text(result ?: if (op == "export") "NOT_FOUND" else "UNOBSERVED")
                    } catch (_: OutboxWriterUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    } catch (_: MigrationBatchConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("CONFLICT")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    }
                }
            }
            val legacyRoutes = if (legacy == null) emptyList() else listOf("legacy", "legacy-find", "legacy-rollback",
                "legacy-lookup", "legacy-status", "legacy-await",
                "legacy-store", "legacy-store-other", "legacy-store-caught", "legacy-store-rollback",
                "legacy-bus", "legacy-bus-caught", "legacy-bus-reverse", "legacy-bus-duplicate")
            for (op in legacyRoutes + listOf("plain", "batch", "batch-join", "submit", "submit-other", "find", "find-other", "find-tenant", "find-next", "find-command",
                "join", "late-id", "rollback", "unfinished-child", "caught-join", "caught-admission",
                "ddl-admission", "wrong-writer", "wrong-writer-join", "misuse")) post("/outbox/$op") { ctx ->
                if (ctx.request.headers["Authorization"] != auth) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    ctx.response.text("unauthorized")
                } else try {
                    val input = Json.decodeFromString<OutboxInput>(ctx.request.text())
                    val result = when (op) {
                        "legacy-find", "legacy-lookup", "legacy-status", "legacy-await" -> {
                            val events = checkNotNull(legacy)
                            val checkpoint = input.checkpoint?.let(statusCheckpoints::getValue)
                            var checks = 0
                            val allowed: suspend () -> Boolean = {
                                checks++
                                // Pause only after the initial pending read and its delivery check.
                                if (checks == 3 && checkpoint != null) {
                                    checkpoint.reached.complete(Unit)
                                    withTimeout(7_000) { checkpoint.resume.await() }
                                }
                                checks <= (input.grantLimit ?: Int.MAX_VALUE) && !(checkpoint?.revoked == true && checks > 3)
                            }
                            when (op) {
                                "legacy-status" -> Json.encodeToString<OutboxOperationStatus>(events.status(input.key, allowed))
                                "legacy-await" -> Json.encodeToString<OutboxOperationStatus>(
                                    events.awaitHandoff(input.key, input.waitMillis, allowed))
                                else -> {
                                    val found = if (op == "legacy-find") events.lookup(input.key) else try {
                                        events.lookup(input.key, allowed)
                                    } catch (_: CommandDenied) {
                                        ctx.response.status = HttpStatus.FORBIDDEN
                                        return@post ctx.response.text("FORBIDDEN")
                                    }
                                    when (found) {
                                        is SubmissionLookup.Found -> found.receipt.operationId
                                        is SubmissionLookup.NotFound -> "NOT_FOUND"
                                        SubmissionLookup.Expired -> "EXPIRED"
                                        SubmissionLookup.Unknown -> "UNKNOWN"
                                    }
                                }
                            }
                        }
                        "legacy-bus", "legacy-bus-caught", "legacy-bus-reverse", "legacy-bus-duplicate" -> {
                            val events = checkNotNull(legacy)
                            val bus = invoiceBus(events, input, op)
                            db.transaction(events) {
                                try {
                                    bus.publish(InvoiceCreated(input.payload))
                                } catch (_: FixtureOutboxRollback) {
                                    check(op == "legacy-bus-caught")
                                    execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                        mapOf("key" to input.key))
                                }
                            }
                            "PUBLISHED"
                        }
                        "legacy-store", "legacy-store-other", "legacy-store-caught", "legacy-store-rollback" -> {
                            val events = checkNotNull(legacy)
                            val store = events.publisherStore {
                                if (op == "legacy-store-caught") throw FixtureOutboxRollback()
                                neton.durable.LegacyEventIdentity(input.key, input.deadline, input.deadline,
                                    input.retentionDeadline ?: input.deadline)
                            }
                            db.transaction(events) {
                                val listener = if (op == "legacy-store-other") "other" else "orders"
                                try {
                                    transaction(events) {
                                        store.append(PendingEventRecord("order-created", listener, input.payload))
                                    }
                                } catch (_: FixtureOutboxRollback) {
                                    check(op == "legacy-store-caught")
                                }
                                if (op == "legacy-store-caught" || op == "legacy-store-rollback") {
                                    check(execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                        mapOf("key" to input.key)) == 1L)
                                    if (op == "legacy-store-rollback") throw FixtureOutboxRollback()
                                }
                            }
                            check(store.claimDue(1, 1, 0).isEmpty())
                            check(!store.markDelivered(1, "retired", 1))
                            check(!store.markFailed(1, "retired", 1, null, "retired"))
                            "APPENDED"
                        }
                        "legacy", "legacy-rollback" -> {
                            val events = checkNotNull(legacy)
                            db.transaction(events) {
                                val ref = transaction(events) {
                                    events.enqueue(input.key, PendingEventRecord("order-created", "orders", input.payload),
                                        input.deadline, input.deadline, input.retentionDeadline ?: input.deadline)
                                }
                                if (op == "legacy-rollback") {
                                    execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                        mapOf("key" to input.key))
                                    throw FixtureOutboxRollback()
                                }
                                ref.operationId
                            }
                        }
                        "plain" -> db.transaction {
                            check(execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                mapOf("key" to input.key)) == 1L)
                            input.key
                        }
                        "batch", "batch-join" -> db.transaction(outbox) {
                            check(execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                mapOf("key" to input.key)) == 1L)
                            val ids = List(8) { index ->
                                val event = input.copy(key = "${input.key}-$index",
                                    deadline = if (index == 0) input.firstDeadline ?: input.deadline else input.deadline).submission()
                                val receipt = if (op == "batch-join") transaction(outbox) { outbox.enqueue(event) }
                                    else outbox.enqueue(event)
                                receipt.operationId
                            }
                            Json.encodeToString(ids)
                        }
                        "submit", "submit-other" ->
                            (if (op == "submit") outbox else alternateCaller).submit(input.submission()).operationId
                        "find", "find-other", "find-tenant", "find-next", "find-command" -> {
                            val scoped = when (op) {
                                "find-other" -> alternateCaller
                                "find-command" -> DurableClient(db, OutboxScope(commandNamespace, "local", "orders"), writer)
                                "find-tenant" -> alternateTenant
                                "find-next" -> nextRoute
                                else -> outbox
                            }
                            when (val found = scoped.findSubmission(input.key)) {
                                is SubmissionLookup.Found -> found.receipt.operationId
                                is SubmissionLookup.NotFound -> "NOT_FOUND"
                                SubmissionLookup.Expired -> "EXPIRED"
                                SubmissionLookup.Unknown -> "UNKNOWN"
                            }
                        }
                        "ddl-admission" -> db.transaction(outbox) {
                            // Python installs the statement trigger after writer admission, before the INSERT.
                            check(fetchAll("SELECT 1 FROM pg_advisory_xact_lock(54077, 1)").size == 1)
                            val caught = try {
                                outbox.enqueue(input.submission())
                                error("Expired EVENT was accepted")
                            } catch (_: OutboxAdmissionRejected) {
                                "rejected"
                            } catch (_: OutboxWriterUnavailable) {
                                "unavailable"
                            }
                            execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                mapOf("key" to caught))
                            "UNEXPECTED_COMMIT"
                        }
                        "caught-admission" -> db.transaction(outbox) {
                            try {
                                outbox.enqueue(input.submission()).operationId
                            } catch (_: OutboxAdmissionRejected) {
                                execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                    mapOf("key" to input.key))
                                "CAUGHT"
                            } catch (_: SubmissionConflict) {
                                execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                    mapOf("key" to "conflict-${input.key}"))
                                "CAUGHT_CONFLICT"
                            }
                        }
                        "wrong-writer", "wrong-writer-join" -> {
                            var caught: IllegalStateException? = null
                            try {
                                db.transaction(outbox) {
                                    check(execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                        mapOf("key" to input.key)) == 1L)
                                    outbox.enqueue(input.submission())
                                    try {
                                        if (op == "wrong-writer") {
                                            nextRoute.enqueue(input.copy(key = "wrong-${input.key}").submission())
                                        } else {
                                            db.transaction(nextRoute) { throw AssertionError("Wrong writer entered JOIN") }
                                        }
                                    } catch (failure: IllegalStateException) {
                                        caught = failure
                                    }
                                    // Return normally: only the bridge may force the owner to roll back.
                                    "UNEXPECTED_COMMIT"
                                }
                            } catch (failure: IllegalStateException) {
                                if (failure !== caught) throw failure
                                ctx.response.status = HttpStatus.CONFLICT
                                "ROLLED_BACK"
                            }
                        }
                        "caught-join" -> db.transaction(outbox) {
                            try {
                                transaction(outbox) {
                                    outbox.enqueue(input.submission())
                                    throw FixtureOutboxRollback()
                                }
                            } catch (_: FixtureOutboxRollback) {
                                execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                    mapOf("key" to input.key))
                            }
                            "UNEXPECTED_COMMIT"
                        }
                        "join", "late-id", "rollback", "unfinished-child" -> db.transaction(outbox) {
                            execute("INSERT INTO outbox_fixture_business(submission_key) VALUES (:key)",
                                mapOf("key" to input.key))
                            val enlisted = transaction(outbox) { transaction { outbox.enqueue(input.submission()) } }
                            if (op == "late-id") check(execute("""
                                UPDATE nd_outbox SET message_id=gen_random_uuid() WHERE operation_id=CAST(:id AS uuid)
                            """.trimIndent(), mapOf("id" to enlisted.operationId)) == 1L)
                            if (op == "rollback") throw FixtureOutboxRollback()
                            if (op == "unfinished-child") leavePendingBridgeChild()
                            enlisted.operationId
                        }
                        else -> {
                            val submission = input.submission()
                            rejectOutboxMisuse("owning coroutine") { outbox.enqueue(submission) }
                            db.transaction {
                                rejectOutboxMisuse("owning coroutine") {
                                    transaction(outbox) { error("Unprepared scope entered business code") }
                                }
                                rejectOutboxMisuse("own transaction") { outbox.submit(submission) }
                                rejectOutboxMisuse("uncommitted transaction") { outbox.findSubmission(input.key) }
                            }
                            val alias = object : DbContext by db {}
                            rejectOutboxMisuse("exact bound DbContext") {
                                alias.transaction(outbox) { error("Another context entered business code") }
                            }
                            val escaped: suspend () -> Unit = db.transaction(outbox) {
                                rejectOutboxMisuse("owning coroutine") { nextRoute.enqueue(submission) }
                                coroutineScope {
                                    async {
                                        rejectOutboxMisuse("owning coroutine") { outbox.enqueue(submission) }
                                    }.await()
                                }
                                val delayed: suspend () -> Unit = { outbox.enqueue(submission) }
                                delayed
                            }
                            rejectOutboxMisuse("owning coroutine") { escaped() }
                            "REJECTED"
                        }
                    }
                    ctx.response.text(result)
                } catch (_: FixtureOutboxRollback) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ROLLED_BACK")
                } catch (_: SubmissionConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("CONFLICT")
                } catch (_: SubmissionExpired) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("EXPIRED")
                } catch (_: OutboxAdmissionRejected) {
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("ADMISSION_REJECTED")
                } catch (_: DurableStoragePaused) {
                    println("DURABLE_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                } catch (_: OutboxWriterUnavailable) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    ctx.response.text("UNKNOWN")
                } catch (failure: IllegalStateException) {
                    if (op != "unfinished-child" || failure.message != "Durable transaction has unfinished child jobs") throw failure
                    ctx.response.status = HttpStatus.CONFLICT
                    ctx.response.text("UNFINISHED_CHILD")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    ctx.response.text("INVALID")
                }
            }
        }
    } } finally { runBlocking {
        poolSampler.value?.cancelAndJoin()
        commandWorker?.cancelAndJoin()
        sweeper?.cancelAndJoin()
        relay?.cancelAndJoin()
        httpClient?.close()
    } }
}

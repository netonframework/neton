import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.annotations.InternalNetonApi
import neton.core.config.getEnv
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.DurableClient
import neton.durable.NetonHttpOutboxTransport
import neton.durable.OutboxDispatcher
import neton.durable.OutboxEvent
import neton.durable.OutboxEventReceiver
import neton.durable.OutboxHttpPeer
import neton.durable.OutboxHttpRoute
import neton.durable.OutboxScope
import neton.durable.OutboxTransport
import neton.durable.OutboxWriter
import neton.durable.Submission
import neton.durable.currentOutboxHttpAttempt
import neton.http.client.HttpClient
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.http.diagnostics.currentHttpTrace
import neton.http.diagnostics.durableHttpTrace
import neton.http.diagnostics.httpTraceContext
import neton.logging.Fields
import neton.logging.LogContext
import neton.logging.LogLevel
import neton.logging.Logger
import neton.logging.defaultLoggerFactory
import kotlinx.coroutines.currentCoroutineContext
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing

@Serializable
private data class TraceSubmission(val key: String, val deadline: Long)

@OptIn(InternalNetonApi::class)
internal fun outboxTraceFixture(args: Array<String>, role: String, port: Int, auth: String, db: DbContext) {
    require(role == "outbox" || role == "receiver")
    val peer = getEnv("DC03_TRACE_PEER")
    val allowWorkerStop = getEnv("DC03_TRACE_ALLOW_STOP") == "1"
    val client = if (role == "outbox") HttpClient.create {
        getEnv("DC03_TRACE_HTTP_TIMEOUT_MS")?.toLong()?.let { requestMillis = it }
    } else null
    val writer = OutboxWriter(getEnv("DC03_OUTBOX_RESOURCE") ?: "outbox-fixture",
        getEnv("DC03_OUTBOX_GENERATION")?.toLong() ?: 1L)
    val durable = DurableClient(db, OutboxScope("dc03", "local", "orders"), writer)
    var relay: Job? = null
    try {
        Neton.run(args) {
            http { this.port = port }
            // This fixture listens only on loopback. Production must check its own trusted transport peers.
            httpTraceContext { true }
            if (client != null && peer != null) onStart {
                val legacy = getEnv("DC03_TRACE_LEGACY") == "1"
                suspend fun checkUntraced() {
                    check(currentHttpTrace() == null && currentOutboxHttpAttempt() == null)
                    val log = currentCoroutineContext()[LogContext]
                    check(log == null || log == LogContext(""))
                }
                val instrumented = object : HttpClient by client {
                    override fun stream(request: HttpClientRequest) = flow {
                        if (legacy) {
                            checkUntraced()
                            check(request.headers["traceparent"] == null)
                            client.stream(request).collect { emit(it) }
                            return@flow
                        }
                        val attempt = checkNotNull(currentOutboxHttpAttempt())
                        val trace = checkNotNull(currentHttpTrace())
                        check(trace.traceId == attempt.traceId && trace.spanId == attempt.spanId &&
                            trace.parentSpanId == attempt.parentSpanId)
                        val log = checkNotNull(currentCoroutineContext()[LogContext])
                        check(log.traceId == attempt.traceId && log.spanId == attempt.spanId && log.userId == null)
                        db.execute("""
                            INSERT INTO trace_fixture_sender_attempt(trace_id,span_id,parent_span_id)
                            VALUES (:trace,:span,:parent)
                        """.trimIndent(), mapOf("trace" to attempt.traceId, "span" to attempt.spanId,
                            "parent" to attempt.parentSpanId))
                        client.stream(request).collect { emit(it) }
                    }
                }
                val attemptLogger = object : Logger by defaultLoggerFactory().get("dc03.outbox.fixture") {
                    override fun isEnabled(level: LogLevel) = level == LogLevel.DEBUG

                    override fun debug(msg: String, fields: Fields) {
                        check(msg == "durable.outbox.http.attempt")
                        if (legacy) {
                            check(fields.keys == setOf("outcome", "durationMillis"))
                            println("OUTBOX_LEGACY_END ${fields["outcome"]}")
                            return
                        }
                        check(fields.keys == setOf("outcome", "durationMillis", "traceId", "spanId"))
                        println("OUTBOX_ATTEMPT_END ${fields["outcome"]} ${fields["durationMillis"]} " +
                            "${fields["traceId"]} ${fields["spanId"]}")
                        if (fields["outcome"] == "MISMATCHED") error("fixture attempt logger failed")
                    }
                }
                val destination = getEnv("DC03_TRACE_DESTINATION") ?: "notifications"
                val httpTransport = NetonHttpOutboxTransport(instrumented, mapOf(OutboxHttpRoute(destination, "ledger") to
                    OutboxHttpPeer(peer, auth, propagateDeliveryTrace = getEnv("DC03_TRACE_PROPAGATE") == "1")), attemptLogger)
                val transport = OutboxTransport { event ->
                    val trace = currentHttpTrace()
                    val log = currentCoroutineContext()[LogContext]
                    check(currentOutboxHttpAttempt() == null)
                    if (legacy) {
                        checkUntraced()
                    } else {
                        checkNotNull(trace)
                        check(log == LogContext(trace.traceId, trace.spanId))
                        check(trace.spanId != trace.parentSpanId)
                    }
                    val span = trace?.spanId ?: "none"
                    println("OUTBOX_DELIVERY_BEGIN ${trace?.traceId} $span ${trace?.parentSpanId}")
                    try {
                        httpTransport.deliver(event)
                    } finally {
                        check(currentHttpTrace() === trace && currentCoroutineContext()[LogContext] == log)
                        check(currentOutboxHttpAttempt() == null)
                        println("OUTBOX_DELIVERY_RESTORED $span")
                    }
                }
                val ambient = LogContext("f".repeat(32), "e".repeat(16), "unrelated-request", "unrelated-user")
                val context = Dispatchers.Default + ambient + durableHttpTrace(ambient.traceId, ambient.spanId, "d".repeat(16))
                relay = CoroutineScope(context).launch {
                    val outer = currentHttpTrace()
                    val dispatcher = OutboxDispatcher(db, writer, transport, concurrency = 1, pollMillis = 25,
                        sendMillis = if (allowWorkerStop) 20_000 else 5_000,
                        leaseMillis = if (allowWorkerStop) 30_000 else 6_000, initialBackoffMillis = 100, maxBackoffMillis = 100,
                        onWorkerFailure = {
                            check(getEnv("DC03_TRACE_FAIL_OBSERVER") != "1") { "fixture observer failed" }
                        })
                    try {
                        dispatcher.run()
                    } finally {
                        check(currentHttpTrace() === outer && currentCoroutineContext()[LogContext] == ambient)
                        check(currentOutboxHttpAttempt() == null)
                        println("OUTBOX_WORKER_RESTORED")
                    }
                }
            }
            routing {
                get("/ready") { it.response.text(role) }
                if (role == "outbox" && allowWorkerStop) post("/trace-stop-worker") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("UNAUTHORIZED")
                    }
                    checkNotNull(relay).cancelAndJoin()
                    ctx.response.text("STOPPED")
                }
                if (role == "outbox") post("/trace-submit") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post null
                    }
                    val input = Json.decodeFromString<TraceSubmission>(ctx.request.text())
                    val receipt = durable.submit(Submission(input.key, "notifications", "ledger", 1, "order-created", 1,
                        "7", input.deadline, input.deadline, input.deadline))
                    ctx.response.text(receipt.operationId + "/" + checkNotNull(currentHttpTrace()).spanId)
                }
                if (role == "receiver") post("/trace-receive") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post null
                    }
                    check(ctx.request.headers["tracestate"] == null && ctx.request.headers["baggage"] == null)
                    val trace = checkNotNull(currentHttpTrace())
                    val event = Json.decodeFromString<OutboxEvent>(ctx.request.text())
                    val receipt = OutboxEventReceiver(db).receive(event) {
                        check(execute("UPDATE ledger SET balance=balance+7,applies=applies+1 WHERE id=1") == 1L)
                    }
                    db.execute("""
                        INSERT INTO trace_fixture_attempt(message_id,trace_id,parent_span_id,receipt_id)
                        VALUES (:message,:trace,CAST(:parent AS text),:receipt)
                    """.trimIndent(), mapOf("message" to event.identity.messageId, "trace" to trace.traceId,
                        "parent" to trace.parentSpanId, "receipt" to receipt.receiptId))
                    ctx.response.text(Json.encodeToString(receipt), "application/json")
                }
            }
        }
    } finally {
        runBlocking { relay?.cancelAndJoin(); client?.close() }
    }
}

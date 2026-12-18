import neton.durable.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.core.http.HttpContext
import neton.core.http.HttpStatus
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.durable.DurableStoragePaused
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.http.client.*
import neton.http.http
import neton.http.diagnostics.httpTraceContext
import neton.http.diagnostics.currentHttpTrace
import neton.http.diagnostics.durableHttpTrace
import neton.logging.LogContext
import neton.logging.Fields
import neton.logging.LogLevel
import neton.logging.Logger
import neton.logging.defaultLoggerFactory
import neton.routing.*
import neton.saga.SagaStartConflict
import neton.storage.SourceConfig
import neton.storage.StorageOperatorFactory

@Serializable
private data class Credit(val identity: DeliveryIdentity, val amount: Int, val expiresAt: Long)

@Serializable
private data class StartWireReceipt(val sagaId: String, val flowVersion: Int)

private const val CREDIT_PREFIX = "credit:v1:"

private fun Credit.canonicalPayload() = "$CREDIT_PREFIX$amount"

private class OuterRollback : Exception()

private class WrongTransaction : Exception()

private suspend fun HttpContext.recoveryQueuePaused(error: CheckoutRecoveryQueueUnavailable) {
    response.status = HttpStatus.SERVICE_UNAVAILABLE
    response.text("RECOVERY_QUEUE_PAUSED:${error.reason.name}")
}

private suspend fun validateCredit(db: DbContext, msg: Credit, target: String, tenant: String = "local",
    namespace: String = "dc03") {
    val id = msg.identity
    require(id.namespace == namespace && id.tenant == tenant && id.source == "orders" && id.target == target)
    require(msg.amount in 1..1000)
    val digest = db.fetchAll("SELECT encode(sha256(convert_to(:canonical, 'UTF8')), 'hex') AS digest",
        mapOf("canonical" to msg.canonicalPayload())).single().string("digest")
    require(id.requestDigest == digest)
}

// The fixture parks both scanners across copy and retirement. Keep the target's
// shorter SQL limits intact for every operation after this barrier.
private suspend fun DbContext.awaitReceiptGate(gate: Int) {
    transaction {
        execute("SET LOCAL lock_timeout = '12s'")
        execute("SET LOCAL statement_timeout = '15s'")
        fetchAll("SELECT id FROM receipt_gate WHERE id=:gate FOR UPDATE", mapOf("gate" to gate))
    }
}

private suspend fun DbContext.applyCredit(msg: Credit, tenant: String?) {
    if (tenant == null) return applyCredit(msg.amount)
    check(execute("UPDATE tenant_ledger SET balance=balance+:amount, applies=applies+1 WHERE tenant=:tenant",
        mapOf("amount" to msg.amount, "tenant" to tenant)) == 1L)
}

private suspend fun DbContext.applyCredit(amount: Int) {
    check(execute("UPDATE ledger SET balance=balance+:amount, applies=applies+1 WHERE id=1",
        mapOf("amount" to amount)) == 1L)
}

private suspend fun deliver(db: DbContext, client: HttpClient, url: String, auth: String, key: String): String {
    val row = db.fetchAll("SELECT wire, receipt FROM outbox WHERE message_id=:key", mapOf("key" to key)).single()
    row.stringOrNull("receipt")?.let { return "HANDED_OFF" }
    val wire = row.string("wire")
    val msg = Json.decodeFromString<Credit>(wire)
    check(msg.identity.messageId == key)
    // Commit this before any I/O. Process death at any later instruction leaves the original envelope recoverable.
    if (db.execute("UPDATE outbox SET state='UNKNOWN', attempts=attempts+1 WHERE message_id=:key AND receipt IS NULL",
            mapOf("key" to key)) == 0L) return "HANDED_OFF"
    val response = try {
        client.request(HttpClientRequest(HttpClientMethod.Post, url, HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(wire)))
    } catch (e: CancellationException) { throw e }
    catch (_: HttpClientException) { return "UNKNOWN" }
    if (response.statusCode != 200) return "UNKNOWN"
    val ack = try { Json.decodeFromString<DeliveryReceipt>(response.body) } catch (_: IllegalArgumentException) { return "UNKNOWN" }
    if (!ack.confirmsSuccess(msg.identity)) return "UNKNOWN"
    val params = mapOf("receipt" to ack.receiptId, "key" to key, "wire" to wire)
    if (db.execute("UPDATE outbox SET state='HANDED_OFF',receipt=:receipt WHERE message_id=:key AND wire=:wire AND receipt IS NULL",
            params) == 0L) {
        check(db.fetchAll("SELECT receipt FROM outbox WHERE message_id=:key", mapOf("key" to key)).single().string("receipt") == ack.receiptId)
    }
    return "HANDED_OFF"
}

@OptIn(neton.core.annotations.InternalNetonApi::class)
fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--verify-authority"))) {
        runBlocking { verifyAuthorityResolution() }
        return
    }
    if (args.singleOrNull() in setOf("--verify-inbox-migration", "--verify-migration-group", "--verify-saga-members",
            "--verify-restored-compensation",
            "--verify-timer-migration", "--verify-inbox-authority", "--verify-payload-authority",
            "--prepare-result-cutover", "--activate-result-cutover")) {
        runBlocking {
            val source = DatabaseConfig(DatabaseDriver.POSTGRESQL, checkNotNull(getEnv("DC03_INBOX_SOURCE")))
            val target = DatabaseConfig(DatabaseDriver.POSTGRESQL, checkNotNull(getEnv("DC03_INBOX_TARGET")))
            SqlxDatabase.withIsolatedContext(source) { from ->
                SqlxDatabase.withIsolatedContext(target) { to ->
                    when (args[0]) {
                        "--verify-migration-group" -> verifyMigrationGroup(from, to)
                        "--verify-saga-members" -> verifySagaMembers(from, to)
                        "--verify-restored-compensation" -> verifyRestoredCompensation(from, to)
                        "--verify-timer-migration" -> verifyTimerMigration(from, to)
                        "--verify-inbox-authority" -> verifyInboxAuthority(from, to)
                        "--prepare-result-cutover", "--activate-result-cutover" ->
                            resultInboxCutover(from, to, activate = args[0] == "--activate-result-cutover",
                                migrationId = getEnv("DC03_RESULT_MIGRATION_ID"))
                        "--verify-payload-authority" -> {
                            val storeClient = HttpClient.create { }
                            fun storage(prefix: String) = StorageOperatorFactory.create(
                                getEnv(prefix + "ENDPOINT")?.let { endpoint ->
                                    SourceConfig(type = "s3", endpoint = endpoint, region = "us-east-1",
                                        bucket = checkNotNull(getEnv(prefix + "BUCKET")),
                                        accessKey = checkNotNull(getEnv(prefix + "ACCESS")),
                                        secretKey = checkNotNull(getEnv(prefix + "SECRET")), pathStyle = true)
                                } ?: SourceConfig(basePath = checkNotNull(getEnv(prefix + "DIR"))), storeClient
                            )
                            try {
                                verifyExternalPayloadAuthority(from, to, storage("DC03_STORE_SOURCE_"), storage("DC03_STORE_TARGET_"))
                            } finally { storeClient.close() }
                        }
                        else -> inboxMigrationHarness(from, to)
                    }
                }
            }
        }
        println(when (args[0]) {
            "--verify-migration-group" -> "Grouped migration PASS: partial retirement fenced, original proof resumes, each target opens once"
            "--verify-saga-members" -> "Saga members PASS: all claims drained, failed apply rolled back, original plan opens once"
            "--verify-restored-compensation" -> "DC-21 compensation PASS: both archived stores fenced before replay"
            "--verify-timer-migration" -> "Timer migration step complete"
            "--verify-inbox-authority" -> "Inbox authority PASS: original receipt, no source fallback, no repeat effect"
            "--verify-payload-authority" -> "Payload authority PASS: original batch slot, target proof and lease, no fallback"
            "--prepare-result-cutover", "--activate-result-cutover" -> "RESULT Inbox cutover step complete"
            else -> "Inbox migration PASS: fenced profiles, stable aliases and receipts, pending work resumes once"
        })
        return
    }
    fun env(key: String) = requireNotNull(getEnv("DC03_" + key))
    val role = env("ROLE")
    require(role in setOf("sender", "receiver", "coordinator", "stock", "payment", "projection", "payload", "migration", "control", "outbox"))
    val auth = "Bearer " + env("TOKEN").also { require(it.length >= 32) }
    val db = SqlxDatabase.initialize(DatabaseConfig(DatabaseDriver.POSTGRESQL, env("DB")))
    runBlocking {
        val features = buildList {
            when (role) {
                "outbox" -> {
                    if (getEnv("DC03_COST_BASELINE") != "1") {
                        add(DurableStorageFeature.OUTBOX)
                        if (getEnv("DC03_OUTBOX_FANOUT") == "1") add(DurableStorageFeature.FAN_OUT)
                    } else check(getEnv("DC03_POOL_SAMPLE") == "1")
                }
                "receiver" -> {
                    if (getEnv("DC03_ASYNC_INBOX") == "1" || getEnv("DC03_CALLBACK_COMMAND") == "1" ||
                        getEnv("DC03_QUERY_COMMAND") == "1") add(DurableStorageFeature.ASYNC_INBOX)
                    else add(DurableStorageFeature.INBOX)
                    if (getEnv("DC03_ASYNC_RESULT_URL") != null) add(DurableStorageFeature.RESULT)
                }
                "migration" -> add(DurableStorageFeature.MIGRATION)
                "payload" -> add(DurableStorageFeature.PAYLOAD)
                "control" -> if (getEnv("DC03_RESULT_POOL_TARGET_DB") == null) {
                    add(DurableStorageFeature.TIMERS)
                    add(DurableStorageFeature.MANAGEMENT)
                }
            }
        }
        if (features.isEmpty()) db.verifyPostgresDurability() else db.verifyDurableStorage(*features.toTypedArray())
    }
    if (getEnv("DC03_TRACE_SERIAL_SAGA") == "1") {
        try { serialSagaFixture(args, role, env("PORT").toInt(), auth, db) }
        finally { runBlocking { SqlxDatabase.close() } }
        return
    }
    if (getEnv("DC03_TRACE_FIXTURE") == "1") {
        try { outboxTraceFixture(args, role, env("PORT").toInt(), auth, db) }
        finally { runBlocking { SqlxDatabase.close() } }
        return
    }
    if (role == "outbox") {
        try {
            if (getEnv("DC03_OUTBOX_CONTINUATION_FIXTURE") == "1") outboxContinuationFixture(args, env("PORT").toInt(), auth, db)
            else keyedOutboxFixture(args, env("PORT").toInt(), auth, db)
        }
        finally { runBlocking { SqlxDatabase.close() } }
        return
    }
    if (role == "control") {
        try {
            val poolTarget = getEnv("DC03_RESULT_POOL_TARGET_DB")
            if (poolTarget == null) durableControlFixture(args, env("PORT").toInt(), auth, db)
            else runBlocking {
                SqlxDatabase.withIsolatedContext(DatabaseConfig(DatabaseDriver.POSTGRESQL, poolTarget)) {
                    resultPoolFixture(args, env("PORT").toInt(), auth, db, it)
                }
            }
        }
        finally { runBlocking { SqlxDatabase.close() } }
        return
    }
    if (role == "migration") {
        try { migrationFixture(args, env("PORT").toInt(), auth, db,
            getEnv("DC03_MIGRATION_RESOURCE") ?: "target", getEnv("DC03_MIGRATION_PEER")) }
        finally { runBlocking { SqlxDatabase.close() } }
        return
    }
    if (role == "payload") {
        val autoPayload = getEnv("DC03_PAYLOAD_AUTO") == "1"
        fun servePayload(target: DbContext) = payloadFixture(args, env("PORT").toInt(), auth, db, autoPayload, target) { env("PAYLOAD_" + it) }
        try {
            val targetUri = getEnv("DC03_PAYLOAD_TARGET_DB")
            if (targetUri == null) servePayload(db)
            else runBlocking {
                SqlxDatabase.withIsolatedContext(DatabaseConfig(DatabaseDriver.POSTGRESQL, targetUri)) { servePayload(it) }
            }
        }
        finally { runBlocking { SqlxDatabase.close() } }
        return
    }
    if (role == "projection") {
        try { projectionFixture(args, env("PORT").toInt(), auth, db) }
        finally { runBlocking { SqlxDatabase.close() } }
        return
    }
    val resultUrl = getEnv("DC03_ASYNC_RESULT_URL")
    val resultProofUrl = getEnv("DC03_ASYNC_RESULT_PROOF_URL")
    val callbackCommand = getEnv("DC03_CALLBACK_COMMAND") == "1"
    val reserveAsyncResult = getEnv("DC03_ASYNC_RESERVE_RESULT") == "1"
    val asyncResultPool = getEnv("DC03_ASYNC_RESULT_POOL")
    val traceResult = (callbackCommand || reserveAsyncResult || asyncResultPool != null) &&
        getEnv("DC03_RECEIVER_RESULT_TRACE") == "1"
    val client = if (role != "receiver" || resultUrl != null) HttpClient.create {
        if (resultUrl != null) getEnv("DC03_RESULT_HTTP_TIMEOUT_MS")?.toLong()?.let { requestMillis = it }
    } else null
    val auto = getEnv("DC03_SAGA_AUTO") == "1"
    val asyncNamespace = getEnv("DC03_RESULT_NAMESPACE") ?: "dc03"
    val resultScope = resultUrl?.let { InboxScope(asyncNamespace, "local", "orders", env("TARGET")) }
    val resultQueue = resultScope?.takeUnless { callbackCommand }?.let { PostgresResultOutbox(db, it) }
    val resultStatusAuth = getEnv("DC03_ASYNC_RESULT_STATUS_TOKEN")?.let { "Bearer $it" }
    val resultPolicyAuth = getEnv("DC03_RESULT_POLICY_TOKEN")?.let { "Bearer $it" }
    val resultRecoveryAllowed = MutableStateFlow(true)
    val commandScope = InboxScope("dc03-command", "local", "orders", env("TARGET"))
    val callbackInbox = if (role == "receiver" && callbackCommand)
        PostgresCallbackCommandInbox(db, checkNotNull(resultScope), "credit", 1, env("CALLBACK_COMMAND_INVOCATION"),
            env("ASYNC_RESULT_OPERATION"), env("ASYNC_RESULT_DEADLINE").toLong()) {
            it.toIntOrNull()?.let { amount -> amount in 1..1000 } == true
        } else null
    val traceQuery = role == "receiver" && getEnv("DC03_QUERY_EFFECT_TRACE") == "1"
    val queryCommandInbox = if (role == "receiver" && !callbackCommand && getEnv("DC03_QUERY_COMMAND") == "1")
        PostgresQueryCommandInbox(db, commandScope, "credit", 1) { it.toIntOrNull()?.let { amount -> amount in 1..1000 } == true }
            .let { if (traceQuery) it.withEffectTracing() else it }
    else null
    val queryCommandTransport = getEnv("DC03_QUERY_COMMAND_URL")?.let {
        NetonHttpQueryCommandTransport(checkNotNull(client), mapOf(commandScope to OutboxHttpPeer(
            "$it/accept", "Bearer " + env("QUERY_COMMAND_TOKEN"), "$it/query")))
    }
    val resultTransport = resultScope?.let {
        val resultClient = checkNotNull(client)
        val instrumented = if (!traceResult) resultClient else object : HttpClient by resultClient {
            override fun stream(request: HttpClientRequest) = flow {
                if (request.url == resultProofUrl) {
                    check(currentOutboxHttpAttempt() == null)
                    return@flow resultClient.stream(request).collect { emit(it) }
                }
                val attempt = checkNotNull(currentOutboxHttpAttempt())
                val http = checkNotNull(currentHttpTrace())
                check(http.traceId == attempt.traceId && http.spanId == attempt.spanId && http.parentSpanId == attempt.parentSpanId)
                val log = checkNotNull(currentCoroutineContext()[LogContext])
                check(log.traceId == attempt.traceId && log.spanId == attempt.spanId && log.userId == null)
                println("RESULT_ATTEMPT_LOG ${log.traceId} ${log.spanId}")
                resultClient.stream(request).collect { emit(it) }
            }
        }
        val attemptLogger = if (getEnv("DC03_RESULT_ATTEMPT_DIAGNOSTICS") != "1") null else
            object : Logger by defaultLoggerFactory().get("dc03.result.fixture") {
                override fun isEnabled(level: LogLevel) = level == LogLevel.DEBUG

                override fun debug(msg: String, fields: Fields) {
                    if (msg == "durable.result.http.lookup") {
                        check(fields.keys == setOf("outcome", "durationMillis"))
                        println("RESULT_LOOKUP_END ${fields["outcome"]} ${fields["durationMillis"]}")
                        if (fields["outcome"] == "MATCHED") error("fixture lookup logger failed")
                        return
                    }
                    check(msg == "durable.result.http.attempt")
                    check(fields.keys.all { it in setOf("outcome", "durationMillis", "traceId", "spanId") })
                    println("RESULT_ATTEMPT_END ${fields["outcome"]} ${fields["durationMillis"]} " +
                        "${fields["traceId"] ?: "-"} ${fields["spanId"] ?: "-"}")
                    if (fields["outcome"] == "MISMATCHED") error("fixture logger failed")
                }
            }
        NetonHttpResultTransport(instrumented,
            mapOf(it to OutboxHttpPeer(checkNotNull(resultUrl), "Bearer " + env("ASYNC_RESULT_TOKEN"),
                lookupUrl = resultProofUrl,
                propagateDeliveryTrace = traceResult)), attemptLogger)
    }
    val childProbe = getEnv("DC03_SAGA_INBOX_CHILD")
    suspend fun DbContext.probeChild(phase: String) {
        if (childProbe == phase && fetchAll("SELECT nextval('child_seen') FROM fixture_child").isNotEmpty())
            leavePendingBridgeChild()
    }
    // Keep the codec in the route closure across database suspensions. On Linux Native
    // Release the Outbox receipt path crashed reading Json.Default.serializersModule.
    val inboxJson = Json {}
    val async = if (role == "receiver" && getEnv("DC03_ASYNC_INBOX") == "1") {
        val sink = if (resultQueue != null) {
            val operation = env("ASYNC_RESULT_OPERATION")
            val deadline = env("ASYNC_RESULT_DEADLINE").toLong()
            val catchFull = getEnv("DC03_CATCH_RESULT_FULL") == "1"
            if (asyncResultPool != null) resultQueue.pooledTerminalSink(operation, deadline, asyncResultPool)
            else if (reserveAsyncResult) resultQueue.reservedTerminalSink(operation, deadline)
            else AsyncInboxTerminalSink { transaction, receipt ->
                try {
                    resultQueue.enqueue(transaction, SenderResultPush(operation, receipt), deadline)
                } catch (failure: ResultOutboxUnavailable) {
                    if (!catchFull) throw failure
                    println("RESULT_FULL_CAUGHT")
                }
            }
        } else if (getEnv("DC03_ASYNC_TERMINAL_INTENT") == "1") AsyncInboxTerminalSink { transaction, receipt ->
            check(transaction.execute("""
                INSERT INTO fixture_result_intent(receipt_id,receipt) VALUES (CAST(:id AS uuid),CAST(:receipt AS jsonb))
            """.trimIndent(), mapOf("id" to receipt.receiptId, "receipt" to Json.encodeToString(receipt))) == 1L)
            transaction.probeChild("sink")
        } else null
        AsyncInbox(db, InboxScope(asyncNamespace, "local", "orders", env("TARGET")), sink)
            .let { if (traceResult) it.withEffectTracing() else it }
    } else null
    require(resultQueue == null || async != null)
    val receiptTenant = getEnv("DC03_RECEIPT_TENANT")
    require(receiptTenant == null || (role == "receiver" && async == null && receiptTenant.matches(Regex("[a-z]{1,32}"))))
    val rejectFixture = getEnv("DC03_ASYNC_REJECT") == "1"
    val fixtureRenew = getEnv("DC03_SAGA_RENEW") == "1"
    val operator = getEnv("DC03_SAGA_OPERATOR")?.let { "Bearer " + it }
    val resource = getEnv("DC03_SAGA_RESOURCE")
    require(operator == null || (operator != auth && operator.length >= 39))
    val groupAuth = getEnv("DC03_SAGA_GROUP_TOKEN")?.also { require(it.length >= 32) }?.let { "Bearer " + it }
    val participantPeer = getEnv("DC03_SAGA_PARTICIPANT_PEER")
    val groupStandby = getEnv("DC03_SAGA_GROUP_STANDBY") == "1"
    require(!groupStandby || (groupAuth != null && participantPeer != null))
    require(groupAuth == null || (groupAuth != auth && groupAuth != operator))
    val group = getEnv("DC03_SAGA_GROUP_PEERS")?.let {
        val config = Json.decodeFromString<CheckoutGroupConfig>(it)
        require(role == "coordinator" && resource in setOf(config.coordinatorSource, config.coordinatorTarget))
        CheckoutSamePlanMigration(checkNotNull(client), config, checkNotNull(groupAuth))
    }
    var worker: Job? = null
    suspend fun observeEffect() {
        val log = currentCoroutineContext()[LogContext]
        val http = currentHttpTrace()
        check(currentOutboxHttpAttempt() == null)
        if (http == null) {
            check(log == null || log == LogContext(""))
            println("INBOX_EFFECT_UNTRACED")
            return
        }
        check(log != null && log.traceId == http.traceId && log.spanId == http.spanId)
        check((traceResult || traceQuery) && log.requestId == null && log.userId == null)
        println("INBOX_EFFECT_PARENT ${http.traceId} ${http.spanId} ${http.parentSpanId}")
        println("INBOX_EFFECT_LOG ${log.traceId} ${log.spanId}")
    }
    val cancelInbox = getEnv("DC03_INBOX_CANCEL_FIXTURE") == "1"
    val effectWritten = if (cancelInbox) CompletableDeferred<Unit>() else null
    var returnWorker: Job? = null
    val saga = if (role in setOf("coordinator", "stock", "payment")) {
        val handlerVersions = (getEnv("DC03_SAGA_HANDLER_VERSIONS") ?: "1").split(',')
            .map { it.toInt().also { version -> require(version in 1..2) } }.toSet()
        HttpSaga(db, role, checkNotNull(client), auth, getEnv("DC03_SAGA_ATTEMPTS")?.toInt() ?: 8, auto,
            getEnv("DC03_SAGA_SCHEDULED") == "1", getEnv("DC03_SAGA_START_CALLER") ?: "orders", group,
            group != null && resource == group.config.coordinatorTarget,
            participantPeer != null, groupStandby, handlerVersions) {
            target -> group?.config?.businessOrigin(target, checkNotNull(resource)) ?: env("SAGA_" + target.uppercase())
        }
    } else null
    try {
        Neton.run(args) {
            http { port = env("PORT").toInt() }
            if (traceResult || traceQuery) httpTraceContext { it == "127.0.0.1" }
            if (saga != null && auto) onStart {
                worker = CoroutineScope(Dispatchers.Default).launch { saga.runDispatcher() }
            }
            if (async != null) onStart {
                worker = CoroutineScope(Dispatchers.Default).launch {
                    // Fixture barrier; never used by the Inbox implementation.
                    val gate = getEnv("DC03_ASYNC_RECEIPT_GATE")?.toInt() ?: 1
                    db.awaitReceiptGate(gate)
                    val handler: suspend DbContext.(DeliveryIdentity, String) -> String = { _, payload ->
                        observeEffect()
                        check(payload.startsWith(CREDIT_PREFIX))
                        val amount = payload.removePrefix(CREDIT_PREFIX).toInt()
                        check(amount in 1..1000)
                        applyCredit(amount)
                        probeChild("effect")
                        if (effectWritten != null) {
                            effectWritten.complete(Unit)
                            try {
                                awaitCancellation()
                            } catch (_: CancellationException) {
                                // Simulate a handler that converts shutdown into a business decision.
                                if (rejectFixture) throw AsyncInboxRejected("CREDIT_POLICY")
                            }
                        }
                        if (rejectFixture && amount == 13) throw AsyncInboxRejected("CREDIT_POLICY")
                        "credited:$amount"
                    }
                    val decisionLease = if (getEnv("DC03_SHORT_DECISION_LEASE") == "1") 1_000L else 30_000L
                    async.runWorker(rejectionLeaseMillis = if (rejectFixture) decisionLease else null,
                        onStoragePaused = { println("ASYNC_INBOX_STORAGE_PAUSED reason=DISK_FULL") },
                        onWorkerFailure = { println("ASYNC_INBOX_WORKER_PAUSED") }, effect = handler)
                }
                if (resultQueue != null && resultTransport != null) {
                    val context = if (getEnv("DC03_RESULT_AMBIENT_LOG") == "1")
                        Dispatchers.Default + LogContext("a".repeat(32), "b".repeat(16), "unrelated-request", "unrelated-user")
                    else Dispatchers.Default
                    returnWorker = CoroutineScope(context).launch {
                        // Keep the first RESULT scan out of deterministic admission tests.
                        getEnv("DC03_RESULT_SCAN_GATE")?.toInt()?.let { gate ->
                            db.awaitReceiptGate(gate)
                        }
                        val pauseRetry = getEnv("DC03_RESULT_RETRY_GATE") == "1"
                        val dispatcher = if (pauseRetry || getEnv("DC03_RESULT_PREFLIGHT_GATE") == "1") {
                            val witness = object : DbContext by db {
                                override suspend fun <R> transaction(block: suspend DbContext.() -> R): R {
                                    val result = try {
                                        db.transaction(block)
                                    } catch (closed: InboxUnavailable) {
                                        println("RESULT_DISPATCH_FENCED")
                                        throw closed
                                    }
                                    // Hold only the fixture worker, never the settlement transaction or its schedule.
                                    if (pauseRetry) {
                                        while (db.fetchAll("""
                                            SELECT id FROM receipt_gate WHERE id=3 AND EXISTS (
                                                SELECT 1 FROM nd_async_result_outbox WHERE state='PENDING' AND attempts=1
                                            )
                                        """.trimIndent()).isNotEmpty()) kotlinx.coroutines.delay(20)
                                    } else db.fetchAll("""
                                        SELECT id FROM receipt_gate WHERE id=2 AND EXISTS (
                                            SELECT 1 FROM nd_async_result_outbox WHERE state='LEASED'
                                        ) FOR UPDATE
                                    """.trimIndent())
                                    return result
                                }
                            }
                            PostgresResultOutbox(witness, checkNotNull(resultScope))
                        } else resultQueue
                        dispatcher.run(resultTransport,
                            onStoragePaused = { println("ASYNC_RESULT_STORAGE_PAUSED reason=DISK_FULL") },
                            onWorkerFailure = { println("ASYNC_RESULT_WORKER_ATTENTION") })
                    }
                }
            }
            if (queryCommandInbox != null && getEnv("DC03_QUERY_COMMAND_WORKER") == "1") onStart {
                check(worker == null)
                val context = if (getEnv("DC03_QUERY_AMBIENT_TRACE") == "1")
                    Dispatchers.Default + LogContext("f".repeat(32), "e".repeat(16), "unrelated-request", "unrelated-user") +
                        durableHttpTrace("f".repeat(32), "e".repeat(16), "d".repeat(16))
                else Dispatchers.Default
                worker = CoroutineScope(context).launch {
                    queryCommandInbox.run { _, payload ->
                        observeEffect()
                        val amount = payload.toInt()
                        check(amount in 1..1000)
                        applyCredit(amount)
                        "credited:$amount"
                    }
                }
            }
            if (callbackInbox != null) onStart {
                check(worker == null)
                worker = CoroutineScope(Dispatchers.Default).launch {
                    val handler: suspend DbContext.(DeliveryIdentity, String) -> String = { _, payload ->
                        observeEffect()
                        val amount = payload.toInt()
                        applyCredit(amount)
                        if (rejectFixture && amount == 13) throw AsyncInboxRejected("CREDIT_POLICY")
                        "credited:$amount"
                    }
                    val lease = if (rejectFixture) 30_000L else null
                    if (traceResult) callbackInbox.runWithEffectTracing(lease, handler)
                    else callbackInbox.run(lease, handler)
                }
                returnWorker = CoroutineScope(Dispatchers.Default).launch {
                    callbackInbox.dispatchResults(checkNotNull(resultTransport))
                }
            }
            routing {
                get("/ready") { ctx -> ctx.response.text(role) }
                if (async != null && effectWritten != null && resultStatusAuth != null)
                    post("/fixture/inbox-worker/stop") { ctx ->
                        if (ctx.request.headers["Authorization"] != resultStatusAuth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else {
                            effectWritten.await()
                            checkNotNull(worker).cancelAndJoin()
                            ctx.response.text("stopped")
                        }
                    }
                if (role == "receiver" && resultTransport != null && resultStatusAuth != null &&
                    getEnv("DC03_RESULT_CANCEL_FIXTURE") == "1") post("/fixture/result-worker/stop") { ctx ->
                    if (ctx.request.headers["Authorization"] != resultStatusAuth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        checkNotNull(returnWorker).cancelAndJoin()
                        ctx.response.text("stopped")
                    }
                }
                if (role == "receiver" && async == null && receiptTenant == null) for (op in listOf("receive", "lookup")) post("/outbox/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val event = inboxJson.decodeFromString<OutboxEvent>(ctx.request.text())
                        val id = event.identity
                        require(id.namespace == "dc03" && id.tenant == "local" && id.source == "orders" && id.target == env("TARGET"))
                        require(event.destination == "notifications" && event.operationType == "order-created" &&
                            event.schemaVersion == 1 && event.subscriptionVersion == 1)
                        val receiver = OutboxEventReceiver(db)
                        val receipt = if (op == "receive") receiver.receive(event) { applyCredit(it.payload.toInt()) }
                            else receiver.lookup(event)
                        if (receipt == null) {
                            ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text("UNKNOWN")
                        } else ctx.response.text(inboxJson.encodeToString(receipt), "application/json")
                    } catch (_: InboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    } catch (_: DeliveryConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ID_CONFLICT")
                    } catch (_: DeliveryExpired) {
                        ctx.response.status = HttpStatus.GONE
                        ctx.response.text("EXPIRED")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    }
                }
                if (async != null) for (operation in listOf("accept", "result", "wait")) post("/async/$operation") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val msg = inboxJson.decodeFromString<Credit>(ctx.request.text())
                        validateCredit(db, msg, env("TARGET"), namespace = asyncNamespace)
                        val receipt = if (operation == "accept")
                            async.accept(msg.identity, msg.expiresAt, msg.canonicalPayload())
                        else if (operation == "wait") when (val observed = async.awaitResult(msg.identity, msg.expiresAt, 500) {
                            ctx.request.headers["Authorization"] == auth
                        }) {
                            is AuthorityLookup.Found -> observed.value
                            AuthorityLookup.NotFound -> null
                            AuthorityLookup.Unknown -> throw InboxUnavailable()
                        } else async.lookup(msg.identity, msg.expiresAt)
                        if (receipt == null) {
                            ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text("UNKNOWN")
                        } else {
                            if (receipt.state == AsyncInboxState.RECEIVED) ctx.response.status = HttpStatus.ACCEPTED
                            ctx.response.text(inboxJson.encodeToString(receipt), "application/json")
                        }
                    } catch (_: DurableStoragePaused) {
                        println("ASYNC_ADMISSION_PAUSED reason=DISK_FULL")
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                    } catch (_: ResultOutboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("RESULT_CAPACITY")
                    } catch (_: InboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    } catch (_: DeliveryConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ID_CONFLICT")
                    } catch (_: DeliveryExpired) {
                        ctx.response.status = HttpStatus.GONE
                        ctx.response.text("EXPIRED")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    } catch (failure: Exception) {
                        if (failure is CancellationException || !failure.isPostgresLockUnavailable()) throw failure
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("INBOX_LOCK_TIMEOUT")
                    }
                }
                if (queryCommandInbox != null || callbackInbox != null || queryCommandTransport != null) for (op in listOf("accept", "query")) {
                    post("/command/$op") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else try {
                            val command = Json.decodeFromString<DurableQueryCommand>(ctx.request.text())
                            val receipt = if (callbackInbox != null) {
                                if (op == "accept") callbackInbox.accept(command) else callbackInbox.query(command)
                            } else if (queryCommandInbox != null) {
                                if (op == "accept") queryCommandInbox.accept(command) else queryCommandInbox.query(command)
                            } else {
                                val transport = checkNotNull(queryCommandTransport)
                                if (op == "accept") transport.deliver(command) else transport.query(command)
                            }
                            if (receipt == null) {
                                ctx.response.status = if (queryCommandInbox == null && callbackInbox == null)
                                    HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.NOT_FOUND
                                ctx.response.text("UNKNOWN")
                            } else {
                                if (receipt.state == AsyncInboxState.RECEIVED) ctx.response.status = HttpStatus.ACCEPTED
                                ctx.response.text(Json.encodeToString(receipt), "application/json")
                            }
                        } catch (_: DeliveryConflict) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ID_CONFLICT")
                        } catch (_: DeliveryExpired) {
                            ctx.response.status = HttpStatus.GONE
                            ctx.response.text("EXPIRED")
                        } catch (_: ResultOutboxUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("RESULT_CAPACITY")
                        } catch (_: InboxUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("UNKNOWN")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        }
                    }
                }
                if (resultQueue != null && resultStatusAuth != null) post("/async/delivery-status") { ctx ->
                    if (ctx.request.headers["Authorization"] != resultStatusAuth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val status = resultQueue.status(Json.decodeFromString<String>(ctx.request.text()))
                        if (status == null) {
                            ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text("UNKNOWN")
                        } else ctx.response.text(Json.encodeToString(status), "application/json")
                    } catch (_: InboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    }
                }
                if (resultTransport != null && resultProofUrl != null && resultStatusAuth != null) post("/async/delivery-proof") { ctx ->
                    if (ctx.request.headers["Authorization"] != resultStatusAuth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val proof = Json.decodeFromString<SenderResultProofRequest>(ctx.request.text())
                        val evidence = resultTransport.lookupProof(proof)
                        if (evidence == null) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("UNKNOWN")
                        } else ctx.response.text(Json.encodeToString(evidence), "application/json")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    }
                }
                if (resultProofUrl != null && resultPolicyAuth != null) post("/fixture/result-policy") { ctx ->
                    if (ctx.request.headers["Authorization"] != resultPolicyAuth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else when (val action = ctx.request.text()) {
                        "allow", "deny" -> {
                            resultRecoveryAllowed.value = action == "allow"
                            ctx.response.text(action)
                        }
                        else -> {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        }
                    }
                }
                if (resultQueue != null && resultTransport != null && resultProofUrl != null && resultStatusAuth != null)
                    post("/async/delivery-reconcile") { ctx ->
                        try {
                            val authorized = {
                                ctx.request.headers["Authorization"] == resultStatusAuth && resultRecoveryAllowed.value
                            }
                            if (!authorized()) throw CommandDenied()
                            val command = Json.decodeFromString<ResultEvidenceCommand>(ctx.request.text())
                            val outcome = resultQueue.reconcileEvidence(command, "fixture-result-operator",
                                authorize = authorized, readTrusted = resultTransport::lookupProof)
                            if (outcome == null) {
                                ctx.response.status = HttpStatus.CONFLICT
                                ctx.response.text("UNRESOLVED")
                            } else ctx.response.text(Json.encodeToString(outcome), "application/json")
                        } catch (_: CommandDenied) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } catch (_: InboxUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("UNKNOWN")
                        } catch (_: DurableStoragePaused) {
                            println("RESULT_RECONCILIATION_PAUSED reason=DISK_FULL")
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        }
                    }
                if (resultQueue != null && resultStatusAuth != null && resultProofUrl != null)
                    for (op in listOf("delivery-audit", "delivery-decision")) post("/async/$op") { ctx ->
                        try {
                            val authorized = {
                                ctx.request.headers["Authorization"] == resultStatusAuth && resultRecoveryAllowed.value
                            }
                            if (!authorized()) throw CommandDenied()
                            val input = ctx.request.text()
                            val result = if (op == "delivery-decision")
                                resultQueue.lookupEvidenceDecision(Json.decodeFromString<ResultEvidenceCommand>(input),
                                    "fixture-result-operator", authorized)
                            else resultQueue.lookupEvidenceAudit(input, authorized)
                            when (result) {
                                is AuthorityLookup.Found -> ctx.response.text(Json.encodeToString(result.value), "application/json")
                                AuthorityLookup.NotFound -> {
                                    ctx.response.status = HttpStatus.NOT_FOUND
                                    ctx.response.text("NOT_FOUND")
                                }
                                AuthorityLookup.Unknown -> {
                                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                                    ctx.response.text("UNKNOWN")
                                }
                            }
                        } catch (_: CommandIdentityConflict) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ID_CONFLICT")
                        } catch (_: CommandDenied) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        }
                    }
                if (resultQueue != null && resultStatusAuth != null) get("/async/delivery-summary") { ctx ->
                    if (ctx.request.headers["Authorization"] != resultStatusAuth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        ctx.response.text(Json.encodeToString(resultQueue.summary()), "application/json")
                    } catch (_: InboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    }
                }
                if (saga != null) {
                    if (participantPeer != null) {
                        val controlAuth = groupAuth ?: checkNotNull(operator)
                        checkoutParticipantMigrationRoutes(db, checkNotNull(client), role, checkNotNull(resource),
                            CheckoutParticipantPeer(participantPeer, env("SAGA_PARTICIPANT_PEER_URL"), controlAuth), controlAuth,
                            if (groupAuth == null) null else groupStandby)
                    }
                    if (role == "coordinator" && getEnv("DC03_SAGA_JOIN_FIXTURE") == "1") post("/saga/join-fixture") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else try {
                            ctx.response.text(saga.joinFixture(ctx.request.text()))
                        } catch (failure: IllegalStateException) {
                            if (failure is CancellationException) throw failure
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("ROLLED_BACK")
                        }
                    }
                    if (role == "coordinator") for (operation in listOf("start", "start-status")) post("/saga/$operation") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else try {
                            val wire = ctx.request.text()
                            val receipt = if (operation == "start-status") saga.findStart(wire) else {
                                val fields = wire.split('|')
                                require(fields.size == 3)
                                saga.start(fields[0], fields[1].toInt(), fields[2].toLong())
                            }
                            if (receipt == null) ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text(receipt?.let { Json.encodeToString(StartWireReceipt(it.sagaId, it.flowVersion)) } ?: "NOT_FOUND")
                        } catch (error: CheckoutRecoveryQueueUnavailable) {
                            ctx.recoveryQueuePaused(error)
                        } catch (_: neton.saga.RecoveryQueueProfileMismatch) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH")
                        } catch (_: CheckoutStartUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("START_AUTHORITY_UNKNOWN")
                        } catch (_: SagaStartConflict) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ID_CONFLICT")
                        } catch (_: DeliveryExpired) {
                            ctx.response.status = HttpStatus.GONE
                            ctx.response.text("EXPIRED")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        } catch (failure: Exception) {
                            if (failure is CancellationException || !failure.isPostgresLockUnavailable()) throw failure
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("START_AUTHORITY_UNKNOWN")
                        }
                    }
                    if (role == "coordinator") for (operation in listOf("cancel", "cancel-status", "reconcile")) post("/saga/$operation") { ctx ->
                        if (operator == null || ctx.request.headers["Authorization"] != operator) {
                            ctx.response.status = HttpStatus.FORBIDDEN
                            ctx.response.text("FORBIDDEN")
                        } else try {
                            if (operation == "reconcile") ctx.response.text(saga.reconcile())
                            else {
                                val fields = ctx.request.text().split('|', limit = 4)
                                require(fields.size == 4)
                                val receipt = saga.cancel(fields[0], fields[1], fields[2].toInt(), fields[3], operation == "cancel-status")
                                if (receipt == null) ctx.response.status = HttpStatus.NOT_FOUND
                                else if (receipt.decision == CommandDecision.CONFLICT) ctx.response.status = HttpStatus.CONFLICT
                                ctx.response.text(receipt?.let { Json.encodeToString(it) } ?: "UNKNOWN")
                            }
                        } catch (error: CheckoutRecoveryQueueUnavailable) {
                            ctx.recoveryQueuePaused(error)
                        } catch (_: neton.saga.RecoveryQueueProfileMismatch) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH")
                        } catch (_: TimerTransactionPaused) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("TIMER_PAUSED")
                        } catch (_: CommandIdentityConflict) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ID_CONFLICT")
                        } catch (_: CheckoutHandlerUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("HANDLER_UNAVAILABLE")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        }
                    }
                    if (role == "coordinator" && resource != null) {
                        for (operation in listOf("retire", "retirement", "activate")) post("/saga/$operation") { ctx ->
                            if (operator == null || ctx.request.headers["Authorization"] != operator) {
                                ctx.response.status = HttpStatus.FORBIDDEN
                                ctx.response.text("FORBIDDEN")
                            } else try {
                                val fields = ctx.request.text().split('|')
                                val id = fields[0]
                                val result = when (operation) {
                                    "retire" -> if (fields.size == 3) saga.retire(id, fields[1], resource, fields[2])
                                        ?.let { Json.encodeToString(it) } else null
                                    "retirement" -> saga.retirement(id)?.let { Json.encodeToString(it) }
                                    else -> if (fields.size == 2) saga.activate(id, fields[1], resource,
                                            env("SAGA_SOURCE"), env("SAGA_SOURCE_URL"), operator) else null
                                }
                                if (result == null) ctx.response.status = HttpStatus.CONFLICT
                                ctx.response.text(result ?: "CONFLICT")
                            } catch (error: CheckoutRecoveryQueueUnavailable) {
                                ctx.recoveryQueuePaused(error)
                            } catch (_: neton.saga.RecoveryQueueProfileMismatch) {
                                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                                ctx.response.text("RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH")
                            } catch (failure: Exception) {
                                if (!failure.isPostgresLockUnavailable()) throw failure
                                ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                                ctx.response.text("HANDOFF_BUSY")
                            }
                        }
                    }
                    if (role == "coordinator") for (op in listOf("recover", "recover-status")) post("/saga/$op") { ctx ->
                        if (operator == null || ctx.request.headers["Authorization"] != operator) {
                            ctx.response.status = HttpStatus.FORBIDDEN
                            ctx.response.text("FORBIDDEN")
                        } else try {
                            val fields = ctx.request.text().split('|', limit = 5)
                            require(fields.size == 5)
                            val result = if (op == "recover-status")
                                saga.findRecovery(fields[0], fields[1], fields[2].toInt(), fields[3].toInt(), fields[4])
                            else saga.recover(fields[0], fields[1], fields[2].toInt(), fields[3].toInt(), fields[4])
                            if (result == null) ctx.response.status = HttpStatus.NOT_FOUND
                            if (result?.name == "CONFLICT") ctx.response.status = HttpStatus.CONFLICT
                            if (result?.name == "FORBIDDEN") ctx.response.status = HttpStatus.FORBIDDEN
                            ctx.response.text(result?.name ?: "UNKNOWN")
                        } catch (_: CheckoutHandlerUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("HANDLER_UNAVAILABLE")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        } catch (failure: Exception) {
                            if (failure !is CommandEvidenceUnavailable && !failure.isPostgresLockUnavailable()) throw failure
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("RECOVERY_UNKNOWN")
                        }
                    }
                    if (fixtureRenew) post("/saga/renew") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else ctx.response.text(if (saga.renew(ctx.request.text())) "RENEWED" else "FENCED")
                    }
                    if (role == "coordinator") post("/saga/begin") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else try {
                            val (id, expiry) = ctx.request.text().split(':', limit = 2)
                            saga.begin(id, expiry.toLong())
                            ctx.response.text("READY")
                        } catch (error: CheckoutRecoveryQueueUnavailable) {
                            ctx.recoveryQueuePaused(error)
                        } catch (_: neton.saga.RecoveryQueueProfileMismatch) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH")
                        } catch (_: CheckoutHandlerUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("HANDLER_UNAVAILABLE")
                        } catch (_: CheckoutStartUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("START_AUTHORITY_UNKNOWN")
                        }
                    }
                    post("/saga/receive") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else try {
                            ctx.response.text(Json.encodeToString(saga.receive(ctx.request.text())), "application/json")
                        } catch (error: CheckoutRecoveryQueueUnavailable) {
                            ctx.recoveryQueuePaused(error)
                        } catch (_: neton.saga.RecoveryQueueProfileMismatch) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH")
                        } catch (_: CheckoutHandlerUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("HANDLER_UNAVAILABLE")
                        } catch (_: DeliveryConflict) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ID_CONFLICT")
                        } catch (_: DeliveryExpired) {
                            ctx.response.status = HttpStatus.GONE
                            ctx.response.text("EXPIRED")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        }
                    }
                    if (role == "stock" || role == "payment") post("/saga/outcome") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else try {
                            val outcome = saga.outcome(ctx.request.text())
                            if (outcome == null) {
                                ctx.response.status = HttpStatus.NOT_FOUND
                                ctx.response.text("UNKNOWN")
                            } else ctx.response.text(Json.encodeToString(outcome), "application/json")
                        } catch (_: CheckoutHandlerUnavailable) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("HANDLER_UNAVAILABLE")
                        } catch (_: DeliveryConflict) {
                            ctx.response.status = HttpStatus.CONFLICT
                            ctx.response.text("ID_CONFLICT")
                        } catch (_: IllegalArgumentException) {
                            ctx.response.status = HttpStatus.BAD_REQUEST
                            ctx.response.text("INVALID")
                        }
                    }
                    post("/saga/dispatch") { ctx ->
                        if (ctx.request.headers["Authorization"] != auth) {
                            ctx.response.status = HttpStatus.UNAUTHORIZED
                            ctx.response.text("unauthorized")
                        } else try {
                            ctx.response.text(saga.dispatch(ctx.request.text()))
                        } catch (_: neton.saga.SerialSagaWriterFenced) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("SAGA_WRITER_FENCED")
                        } catch (error: CheckoutRecoveryQueueUnavailable) {
                            ctx.recoveryQueuePaused(error)
                        } catch (_: neton.saga.RecoveryQueueProfileMismatch) {
                            ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                            ctx.response.text("RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH")
                        }
                    }
                }
                if (role == "receiver" && async == null) for (operation in listOf("receive", "lookup", "nested",
                    "nested-ack", "nested-expiry", "caught-effect", "caught-receipt", "unfinished-effect", "unfinished-owner", "unfinished-guard",
                    "no-transaction", "unprepared", "foreign-transaction", "different-session")) post("/$operation") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else try {
                        val msg = Json.decodeFromString<Credit>(ctx.request.text())
                        validateCredit(db, msg, env("TARGET"), receiptTenant ?: "local")
                        val delivery = CommittedDelivery(db)
                        val scope = with(msg.identity) { InboxScope(namespace, tenant, source, target) }
                        val receipt = when (operation) {
                            "lookup" -> delivery.lookup(msg.identity, msg.expiresAt)
                            "unfinished-guard" -> try {
                                delivery.receiveGuarded(msg.identity, msg.expiresAt, { leavePendingBridgeChild() }) {
                                    applyCredit(msg, receiptTenant)
                                }
                            } catch (failure: IllegalStateException) {
                                if (failure.message != "Durable transaction has unfinished child jobs") throw failure
                                ctx.response.status = HttpStatus.CONFLICT
                                return@post ctx.response.text("UNFINISHED_CHILD")
                            }
                            "unfinished-effect", "unfinished-owner" -> {
                                try {
                                    db.transaction(delivery, scope) {
                                        delivery.applyInTransaction(msg.identity, msg.expiresAt) {
                                            applyCredit(msg, receiptTenant)
                                            if (operation == "unfinished-effect") leavePendingBridgeChild()
                                        }
                                        execute("INSERT INTO receipt_outbox(message_id) VALUES (:id)",
                                            mapOf("id" to msg.identity.messageId))
                                        if (operation == "unfinished-owner") leavePendingBridgeChild()
                                    }
                                } catch (failure: IllegalStateException) {
                                    if (failure.message != "Durable transaction has unfinished child jobs") throw failure
                                    ctx.response.status = HttpStatus.CONFLICT
                                    return@post ctx.response.text("UNFINISHED_CHILD")
                                }
                                error("Unexpected commit")
                            }
                            "caught-effect", "caught-receipt" -> {
                                db.transaction(delivery, scope) {
                                    try {
                                        transaction {
                                            delivery.applyInTransaction(msg.identity, msg.expiresAt) {
                                                applyCredit(msg, receiptTenant)
                                                if (operation == "caught-effect") throw OuterRollback()
                                            }
                                        }
                                    } catch (_: InboxUnavailable) {
                                        execute("INSERT INTO receipt_outbox(message_id) VALUES (:id)",
                                            mapOf("id" to msg.identity.messageId))
                                    } catch (_: OuterRollback) {
                                        execute("INSERT INTO receipt_outbox(message_id) VALUES (:id)",
                                            mapOf("id" to msg.identity.messageId))
                                    }
                                }
                                error("Joined effect failure escaped rollback")
                            }
                            "nested" -> db.transaction(delivery, scope) {
                                transaction {
                                    delivery.applyInTransaction(msg.identity, msg.expiresAt) {
                                        applyCredit(msg, receiptTenant)
                                        execute("INSERT INTO receipt_outbox(message_id) VALUES (:id)",
                                            mapOf("id" to msg.identity.messageId))
                                    }
                                }
                                // The test holds this gate in another connection after the nested JOIN returns.
                                fetchAll("SELECT id FROM receipt_gate WHERE id=1 FOR UPDATE")
                                throw OuterRollback()
                            }
                            "nested-ack" -> db.transaction {
                                wrongTransaction { delivery.receive(msg.identity, msg.expiresAt) { applyCredit(msg, receiptTenant) } }
                            }
                            "nested-expiry" -> {
                                db.transaction(delivery, scope) {
                                    try {
                                        delivery.applyInTransaction(msg.identity, msg.expiresAt) { applyCredit(msg, receiptTenant) }
                                        error("Joined inbox unexpectedly admitted an expired message")
                                    } catch (_: DeliveryExpired) {
                                        execute("INSERT INTO fixture_inbox_expiry_commit(message_id) VALUES (:id)",
                                            mapOf("id" to msg.identity.messageId))
                                    }
                                }
                                throw DeliveryExpired()
                            }
                            "foreign-transaction", "different-session" -> {
                                val uri = if (operation == "foreign-transaction") env("RECEIPT_FOREIGN_DB") else env("DB")
                                SqlxDatabase.withIsolatedContext(DatabaseConfig(DatabaseDriver.POSTGRESQL, uri)) { other ->
                                    other.transaction {
                                        check(inTransaction())
                                        wrongTransaction {
                                            delivery.applyInTransaction(msg.identity, msg.expiresAt) { applyCredit(msg, receiptTenant) }
                                        }
                                    }
                                }
                                error("applyInTransaction accepted a different database session")
                            }
                            "unprepared" -> {
                                db.transaction {
                                    fetchAll("SELECT id FROM receipt_gate WHERE id=1 FOR UPDATE")
                                    wrongTransaction {
                                        delivery.applyInTransaction(msg.identity, msg.expiresAt) { applyCredit(msg, receiptTenant) }
                                    }
                                }
                                error("applyInTransaction accepted an unprepared caller")
                            }
                            "no-transaction" -> {
                                wrongTransaction { delivery.applyInTransaction(msg.identity, msg.expiresAt) { applyCredit(msg, receiptTenant) } }
                                error("applyInTransaction accepted a call without a transaction")
                            }
                            else -> delivery.receive(msg.identity, msg.expiresAt) { applyCredit(msg, receiptTenant) }
                        }
                        if (receipt == null) {
                            ctx.response.status = HttpStatus.NOT_FOUND
                            ctx.response.text("UNKNOWN")
                        } else ctx.response.text(Json.encodeToString(receipt), "application/json")
                    } catch (_: WrongTransaction) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("WRONG_TRANSACTION")
                    } catch (_: OuterRollback) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ROLLED_BACK")
                    } catch (_: InboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("UNKNOWN")
                    } catch (_: DeliveryConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ID_CONFLICT")
                    } catch (_: DeliveryExpired) {
                        ctx.response.status = HttpStatus.GONE
                        ctx.response.text("EXPIRED")
                    } catch (_: IllegalArgumentException) {
                        ctx.response.status = HttpStatus.BAD_REQUEST
                        ctx.response.text("INVALID")
                    } catch (_: DurableStoragePaused) {
                        println("DURABLE_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("STORAGE_PAUSED:DISK_FULL")
                    } catch (failure: Exception) {
                        if (failure is CancellationException || !failure.isPostgresLockUnavailable()) throw failure
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("INBOX_LOCK_TIMEOUT")
                    }
                }
                if (role == "sender") post("/produce") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        val wire = ctx.request.text()
                        val credit = Json.decodeFromString<Credit>(wire)
                        val key = credit.identity.messageId
                        db.transaction {
                            execute("INSERT INTO orders(message_id,amount) VALUES (:key,:amount)", mapOf("key" to key, "amount" to credit.amount))
                            execute("INSERT INTO outbox(message_id,wire) VALUES (:key,:wire)", mapOf("key" to key, "wire" to wire))
                        }
                        ctx.response.text("READY")
                    }
                }
                if (role == "sender") post("/recover") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        ctx.response.text("unauthorized")
                    } else {
                        val next = db.fetchAll("SELECT message_id FROM outbox WHERE state IN ('READY','UNKNOWN') ORDER BY message_id LIMIT 1")
                            .singleOrNull()
                        ctx.response.text(if (next == null) "IDLE" else deliver(db, checkNotNull(client), env("URL"), auth, next.string("message_id")))
                    }
                }
            }
        }
    } finally { runBlocking {
        worker?.cancelAndJoin()
        returnWorker?.cancelAndJoin()
        try { client?.close() } finally { SqlxDatabase.close() }
    } }
}

private suspend fun <T> wrongTransaction(call: suspend () -> T): T = try {
    call()
} catch (error: IllegalStateException) {
    if (error.message != "A receipt cannot escape an uncommitted outer transaction" &&
        error.message != "Inbox requires its exact owner transaction, scope and coroutine" &&
        error.message != "Cannot use another database resource inside an active transaction") throw error
    throw WrongTransaction()
}

import kotlinx.coroutines.runBlocking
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
import neton.durable.CommandIdentityConflict
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientException
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.create
import neton.http.http
import neton.routing.get
import neton.routing.post
import neton.routing.routing
import neton.saga.SagaInvocationRef
import neton.saga.SagaPayloadSchema
import neton.saga.SagaStartConflict
import neton.saga.SagaStartScope
import neton.saga.SagaStepIntent
import neton.saga.SagaStepPolicy
import neton.saga.SagaStepResult
import neton.saga.SagaStepTransport
import neton.saga.SerialSagaAction
import neton.saga.SerialSagaArchive
import neton.saga.SerialSagaArchiveCommand
import neton.saga.SerialSagaCapacity
import neton.saga.SerialSagaCapacityLimits
import neton.saga.SerialSagaDefinition
import neton.saga.SerialSagaPendingCapacityPaused
import neton.saga.SerialSagaRecoveryCommand
import neton.saga.SerialSagaRuntime
import neton.saga.SerialSagaStep

@Serializable
private data class SerialStart(val key: String, val version: Int, val input: JsonElement)

@Serializable
private data class SerialEvidence(val ref: SagaInvocationRef, val result: SagaStepResult)

internal fun serialSagaFixture(args: Array<String>, role: String, port: Int, auth: String, db: DbContext) {
    require(role in setOf("coordinator", "stock", "payment"))
    val json = Json
    val operator = getEnv("DC03_SAGA_OPERATOR")?.let { "Bearer $it" }
    val schema = SagaPayloadSchema(1) { it is JsonPrimitive && it.isString }
    val policy = SagaStepPolicy(60_000, retryMillis = 1_000)
    fun action(role: String, operation: String) = SerialSagaAction(role, operation, schema, schema, policy) { it.input }
    val steps = listOf(
        SerialSagaStep("reserve", action("stock", "reserve"), action("stock", "release")),
        SerialSagaStep("capture", action("payment", "capture"), action("payment", "refund")),
        SerialSagaStep("ship", action("stock", "reject-shipment"), null),
    )
    val client = if (role == "coordinator") HttpClient.create {} else null
    val scope = SagaStartScope("serial-fixture", "local", "checkout")
    val limits = SerialSagaCapacityLimits(3, 1, 1)
    val capacity = SerialSagaCapacity("serial-fixture", limits, limits)
    val saga = client?.let { SerialSagaRuntime(db, scope,
        listOf(SerialSagaDefinition("checkout", 1, schema, steps)), capacity) }
    val archive = client?.let { SerialSagaArchive(db, scope, 60_000) }
    val transport = client?.let { httpClient -> object : SagaStepTransport {
        private val peers = mapOf("stock" to checkNotNull(getEnv("DC03_TRACE_STOCK")),
            "payment" to checkNotNull(getEnv("DC03_TRACE_PAYMENT")))

        override suspend fun dispatch(intent: SagaStepIntent) = exchange(intent, "dispatch")
        override suspend fun query(intent: SagaStepIntent) = exchange(intent, "query")

        private suspend fun exchange(intent: SagaStepIntent, operation: String): SagaStepResult? = try {
            val response = httpClient.request(HttpClientRequest(HttpClientMethod.Post,
                "${peers.getValue(intent.participant)}/serial/$operation", HttpHeaders.of("Authorization" to auth),
                HttpClientBody.Json(json.encodeToString(intent))))
            if (response.statusCode == 200) json.decodeFromString<SagaStepResult>(response.body) else null
        } catch (_: HttpClientException) { null }
    } }

    try { Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text(role) }
            val routes = if (saga != null) listOf("start", "status", "tick", "result", "recover", "recover-status", "archive", "archive-status")
            else listOf("dispatch", "query")
            for (operation in routes) post("/serial/$operation") { ctx ->
                val managing = operation.startsWith("recover") || operation.startsWith("archive")
                val expected = if (managing) operator else auth
                if (expected == null || ctx.request.headers["Authorization"] != expected) {
                    ctx.response.status = HttpStatus.UNAUTHORIZED
                    return@post ctx.response.text("UNAUTHORIZED")
                }
                val raw = ctx.request.text()
                val reply = try { when (operation) {
                    "start" -> {
                        val start = json.decodeFromString<SerialStart>(raw)
                        checkNotNull(saga).start("checkout", start.key, start.version, start.input).sagaId
                    }
                    "status" -> checkNotNull(saga).status(raw)?.let { "${it.state}|${it.flowVersion}|${it.current?.operation.orEmpty()}" }
                    "tick" -> checkNotNull(saga).runOne(checkNotNull(transport)).name
                    "result" -> json.decodeFromString<SerialEvidence>(raw).let { checkNotNull(saga).recordResult(it.ref, it.result).name }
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
                            if (role == "stock") setOf("reserve", "release", "reject-shipment") else setOf("capture", "refund"))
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
                                    it.string("result")
                                }
                        }
                    }
                } } catch (_: SerialSagaPendingCapacityPaused) {
                    ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                    return@post ctx.response.text("CAPACITY")
                } catch (_: CommandDenied) {
                    ctx.response.status = HttpStatus.FORBIDDEN
                    return@post ctx.response.text("FORBIDDEN")
                } catch (_: CommandIdentityConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    return@post ctx.response.text("CONFLICT")
                } catch (_: SagaStartConflict) {
                    ctx.response.status = HttpStatus.CONFLICT
                    return@post ctx.response.text("CONFLICT")
                } catch (_: IllegalArgumentException) {
                    ctx.response.status = HttpStatus.BAD_REQUEST
                    return@post ctx.response.text("INVALID")
                }
                if (reply == null) ctx.response.status = HttpStatus.NOT_FOUND
                ctx.response.text(reply ?: "UNKNOWN")
            }
        }
    } } finally { if (client != null) runBlocking { client.close() } }
}

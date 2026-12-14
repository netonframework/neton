import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.core.Neton
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.core.http.HttpStatus
import neton.database.api.DbContext
import neton.durable.AsyncInbox
import neton.durable.AuthorityLookup
import neton.durable.CommandIdentityConflict
import neton.durable.DeliveryIdentity
import neton.durable.ResultEvidenceCommand
import neton.durable.InboxAuthorityRead
import neton.durable.InboxScope
import neton.durable.InboxUnavailable
import neton.durable.MigrationAuthority
import neton.durable.MigrationActivationReceipt
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationGroupMember
import neton.durable.MigrationRetirementReceipt
import neton.durable.MultiResourceMigration
import neton.durable.NetonHttpResultTransport
import neton.durable.OutboxHttpPeer
import neton.durable.ResultPoolMigration
import neton.durable.ResultPoolMigrationPlan
import neton.durable.ResultPoolMove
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

@Serializable
private data class PoolFixtureRequest(val plan: ResultPoolMigrationPlan, val version: Long = 0,
    val scope: InboxScope? = null, val receipt: String? = null,
    val command: ResultEvidenceCommand? = null, val commandId: String? = null,
    val identity: DeliveryIdentity? = null, val deadline: Long? = null, val payload: String? = null,
    val group: String? = null, val members: List<MigrationGroupMember> = emptyList())

@Serializable
internal data class CompletedPoolGroup(val members: List<MigrationGroupMember>,
    val retirements: List<MigrationRetirementReceipt>, val activations: List<MigrationActivationReceipt>) {
    suspend fun verify(db: DbContext, pin: String) = MultiResourceMigration(db, members).completion(pin,
        { plan -> retirements.singleOrNull { it.plan == plan } },
        { member -> activations.singleOrNull { it.plan == member.plan } })
}

internal fun resultPoolFixture(args: Array<String>, port: Int, auth: String, source: DbContext, target: DbContext) {
    val inbound = getEnv("DC03_POOL_PREVIOUS_ACTIVATION")?.let { Json.decodeFromString<MigrationActivationReceipt>(it) }
    val origin = if (inbound == null) ResultPoolMigration(source, "result-pool-source", 1)
        else runBlocking {
            val pool = ResultPoolMigration(source, "result-pool-target", 2, "8ccaab66-2096-4d8b-9e70-e4116257b588")
            val pin = inbound.activationGroup ?: return@runBlocking pool.successor(inbound)
            // Pinned fixture snapshots of authenticated control responses, never from the request.
            val evidence = getEnv("DC03_POOL_COMPLETION")?.let { Json.decodeFromString<CompletedPoolGroup>(it) }
                ?: return@runBlocking null
            val proof = evidence.verify(source, pin) ?: return@runBlocking null
            pool.successor(inbound, proof)
        }
    val to = if (inbound == null) ResultPoolMigration(target, "result-pool-target", 2, "8ccaab66-2096-4d8b-9e70-e4116257b588")
        else ResultPoolMigration(target, "result-pool-third", 3, "7817dc15-68e2-48b0-8a4b-340e18c501e3")
    val peers = listOf("PEER", "PAYLOAD").mapNotNull { key ->
        val plan = getEnv("DC03_POOL_${key}_PLAN")
        val origin = getEnv("DC03_POOL_${key}_ORIGIN")
        require((plan == null) == (origin == null))
        plan?.let { Json.decodeFromString<MigrationCutoverPlan>(it) to checkNotNull(origin) }
    }.toMap()
    val proofUrl = getEnv("DC03_ASYNC_RESULT_PROOF_URL")
    val proofToken = getEnv("DC03_ASYNC_RESULT_TOKEN")
    val proofPeer = if (proofUrl.isNullOrBlank() || proofToken.isNullOrBlank()) null
        else OutboxHttpPeer(proofUrl, "Bearer $proofToken", lookupUrl = proofUrl)
    val client = if (peers.isEmpty() && proofPeer == null) null else HttpClient.create {}
    fun group(input: PoolFixtureRequest): MultiResourceMigration {
        val plan = input.plan.cutover
        if (peers.isEmpty() || input.members.size != peers.size + 1 || input.members.map { it.plan }.toSet() != peers.keys + plan ||
            MigrationGroupMember(plan, input.version, plan.sourceSnapshotDigest) !in input.members)
            throw MigrationBatchConflict()
        return MultiResourceMigration(target, input.members)
    }
    suspend fun readRetirement(input: PoolFixtureRequest, plan: MigrationCutoverPlan): MigrationRetirementReceipt? {
        if (plan == input.plan.cutover) return origin?.retirement(input.plan)
        val peerOrigin = peers[plan] ?: return null
        val response = checkNotNull(client).request(HttpClientRequest(HttpClientMethod.Post,
            "$peerOrigin/migration/cutover/retirement", HttpHeaders.of("Authorization" to auth),
            HttpClientBody.Json(Json.encodeToString(CutoverRequest(plan)))))
        return if (response.statusCode == 200) Json.decodeFromString<MigrationRetirementReceipt>(response.body) else null
    }
    fun runFixture() = Neton.run(args) {
        http { this.port = port }
        routing {
            get("/ready") { it.response.text("control") }
            val groupOps = if (peers.isNotEmpty()) listOf("group-digest", "open-grouped") else emptyList()
            val proofOps = if (proofPeer != null) listOf("reconcile") else emptyList()
            for (op in listOf("reserve", "freeze", "copy", "retire", "retirement", "retire-plan-only", "open", "activation",
                "lookup", "audit", "decision", "decision-key", "enqueue") + groupOps + proofOps) {
                post("/pool/$op") { ctx ->
                    if (ctx.request.headers["Authorization"] != auth) {
                        ctx.response.status = HttpStatus.UNAUTHORIZED
                        return@post ctx.response.text("unauthorized")
                    }
                    try {
                        val body = ctx.request.text()
                        val from = origin ?: throw MigrationBatchConflict()
                        val result = when (op) {
                            "reserve" -> Json.encodeToString(to.reserveTarget(Json.decodeFromString<ResultPoolMove>(body)))
                            "freeze" -> Json.encodeToString(from.freeze(Json.decodeFromString<ResultPoolMove>(body),
                                "source-controller", 120_000, to::offer))
                            else -> {
                                val input = Json.decodeFromString<PoolFixtureRequest>(body)
                                val plan = input.plan
                                val sourceOwner = MigrationAuthority(plan.cutover.migration, plan.cutover.planDigest, "source-controller")
                                val targetOwner = sourceOwner.copy(controllerToken = "target-controller")
                                when (op) {
                                    "copy" -> {
                                        if (peers.isEmpty() != (input.group == null)) throw MigrationBatchConflict()
                                        if (input.group == null) to.bindTarget(plan, "target-controller", 120_000, from::frozen)
                                        else {
                                            if (group(input).groupDigest() != input.group) throw MigrationBatchConflict()
                                            to.bindGroupedTarget(plan, "target-controller", 120_000, input.group, from::frozen)
                                        }
                                        var cursor = 0L
                                        var version = 0L
                                        while (true) {
                                            val page = from.exportPage(plan, cursor, 1) ?: break
                                            val batch = MigrationBatch("pool-page-$cursor", page.digest, version, cursor,
                                                cursor + page.page.rowCount)
                                            val accepted = if (input.group == null) to.copy(targetOwner, plan, batch, page)
                                                else to.copy(targetOwner, plan, batch, page, input.group)
                                            check(accepted.cursor == batch.nextCursor && accepted.manifestVersion == version + 1)
                                            cursor = accepted.cursor
                                            version = accepted.manifestVersion
                                        }
                                        check(if (input.group == null) to.verify(targetOwner, plan, version)
                                            else to.verify(targetOwner, plan, version, input.group))
                                        if (input.group != null && input.version != version) throw MigrationBatchConflict()
                                        version.toString()
                                    }
                                    "group-digest" -> group(input).groupDigest()
                                    "retire-plan-only" -> Json.encodeToString(
                                        MigrationBatches(source, from.sourceResource).retire(sourceOwner, plan.cutover,
                                            MigrationBatches(target, plan.cutover.targetResource)::reservation))
                                    "retire" -> Json.encodeToString(from.retire(sourceOwner, plan) {
                                        if (input.group == null) to.reservation(it) else to.reservation(it, input.group)
                                    })
                                    "retirement" -> from.retirement(plan)?.let { Json.encodeToString(it) } ?: "UNKNOWN"
                                    "open" -> Json.encodeToString(to.activate(targetOwner, plan, input.version, from::retirement))
                                    "open-grouped" -> {
                                        val expected = input.group ?: throw MigrationBatchConflict()
                                        val barrier = group(input)
                                        if (barrier.groupDigest() != expected) throw MigrationBatchConflict()
                                        Json.encodeToString(to.activateGrouped(targetOwner, plan, input.version, expected) {
                                            barrier.authorize { readRetirement(input, it) }
                                        })
                                    }
                                    "activation" -> (if (input.group == null) to.activation(plan, input.version)
                                        else to.activation(plan, input.version, input.group))?.let { Json.encodeToString(it) } ?: "UNKNOWN"
                                    else -> {
                                        val scope = checkNotNull(input.scope)
                                        val lookup = InboxAuthorityRead(target, plan.inbox(scope), input.version, input.group) {
                                            from.retirement(plan)
                                        }
                                        val authorize = { ctx.request.headers["Authorization"] == auth }
                                        if (op == "enqueue") {
                                            val identity = checkNotNull(input.identity)
                                            val deadline = checkNotNull(input.deadline)
                                            val payload = checkNotNull(input.payload)
                                            val inbox = AsyncInbox(target, scope)
                                            target.transaction(lookup, inbox) { staged ->
                                                staged.enqueue(identity, deadline, payload)
                                            }
                                            val found = lookup.lookupAsync(identity, deadline)
                                            if (found !is AuthorityLookup.Found) throw InboxUnavailable()
                                            return@post ctx.response.text(found.value.receiptId)
                                        }
                                        if (op == "reconcile") {
                                            val transport = NetonHttpResultTransport(checkNotNull(client),
                                                mapOf(scope to checkNotNull(proofPeer)))
                                            val audit = lookup.reconcileResultEvidence(checkNotNull(input.command),
                                                "fixture-result-operator", authorize, transport::lookupProof)
                                            if (audit == null) {
                                                ctx.response.status = HttpStatus.CONFLICT
                                                return@post ctx.response.text("UNRESOLVED")
                                            }
                                            return@post ctx.response.text(Json.encodeToString(audit), "application/json")
                                        }
                                        if (op != "lookup") when (val row = when (op) {
                                            "decision-key" -> lookup.lookupResultDecision(checkNotNull(input.receipt),
                                                checkNotNull(input.commandId), "fixture-result-operator", authorize)
                                            "decision" -> lookup.lookupResultDecision(checkNotNull(input.command),
                                                "fixture-result-operator", authorize)
                                            else -> lookup.lookupResultAudit(checkNotNull(input.receipt), authorize)
                                        }) {
                                            is AuthorityLookup.Found -> Json.encodeToString(row.value)
                                            AuthorityLookup.NotFound -> "NOT_FOUND"
                                            AuthorityLookup.Unknown -> "UNKNOWN"
                                        } else when (val row = lookup.lookupResultDelivery(checkNotNull(input.receipt))) {
                                            is AuthorityLookup.Found -> row.value.state.name
                                            AuthorityLookup.NotFound -> "NOT_FOUND"
                                            AuthorityLookup.Unknown -> "UNKNOWN"
                                        }
                                    }
                                }
                            }
                        }
                        ctx.response.text(result)
                    } catch (_: CommandIdentityConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("ID_CONFLICT")
                    } catch (_: neton.durable.DurableCommitUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("WAL_UNAVAILABLE")
                    } catch (_: MigrationBatchConflict) {
                        ctx.response.status = HttpStatus.CONFLICT
                        ctx.response.text("REFUSED")
                    } catch (_: InboxUnavailable) {
                        ctx.response.status = HttpStatus.SERVICE_UNAVAILABLE
                        ctx.response.text("BUSY")
                    }
                }
            }
        }
    }
    try {
        runFixture()
    } finally {
        if (client != null) runBlocking { client.close() }
    }
}

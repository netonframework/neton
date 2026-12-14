import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import neton.core.config.getEnv
import neton.core.http.HttpHeaders
import neton.database.api.DbContext
import neton.durable.CommittedDelivery
import neton.durable.DeliveryConflict
import neton.durable.DeliveryExpired
import neton.durable.DeliveryIdentity
import neton.durable.DeliveryReceipt
import neton.durable.DurableTimers
import neton.durable.TimerClaim
import neton.durable.CommandDecision
import neton.durable.CommandIdentityConflict
import neton.durable.CommandReceipt
import neton.http.client.*
import neton.saga.CompensationClaim
import neton.saga.CompensationFinish
import neton.saga.CompensationStore
import neton.saga.CompensationRecovery
import neton.saga.CompensationBackoff
import neton.saga.CompensationResultAdmission
import neton.saga.ExternalOutcomeQuery
import neton.saga.ExternalReconciler
import neton.saga.SagaStartReceipt
import neton.saga.SagaStartScope
import neton.saga.SagaStarts
import neton.saga.SagaCancelCommand
import neton.saga.SagaCancellation
import neton.saga.SagaHandoffPlan
import neton.saga.SagaCompensationMember
import neton.saga.SagaSnapshotTransfer
import neton.saga.WholeSagaSnapshotHandoff
import neton.saga.RecoveryQueueLane
import neton.saga.RecoveryQueuePause
import neton.saga.RecoveryQueueUsage
import neton.saga.RecoveryQueueTurn
import neton.saga.PostgresRecoveryQueueGate
import neton.saga.RecoveryQueueGateBusy

@Serializable
private data class SagaWire(val saga: String, val action: String, val result: String,
    val expiry: Long, val identity: DeliveryIdentity, val flowVersion: Int = 1)

@Serializable
internal data class SagaOutcome(val receipt: DeliveryReceipt, val resultWire: String)

internal class CheckoutStartUnavailable : IllegalStateException()
internal class CheckoutHandlerUnavailable : IllegalStateException()
internal class CheckoutRecoveryQueueUnavailable(val reason: RecoveryQueuePause, val lane: RecoveryQueueLane) :
    IllegalStateException("RECOVERY_QUEUE_PAUSED:${reason.name}")

/** Fixed checkout example. Receipt acknowledgement is independent of Saga advancement. */
internal class HttpSaga(private val db: DbContext, private val role: String, private val client: HttpClient,
    private val auth: String, private val compensationAttempts: Int, private val auto: Boolean,
    private val scheduled: Boolean, startCaller: String, private val group: CheckoutSamePlanMigration? = null,
    private val migrationTarget: Boolean = false,
    private val participantCutover: Boolean = false,
    private val participantStandby: Boolean = false,
    private val handlerVersions: Set<Int>,
    private val endpoint: (String) -> String) {
    private val inbox = CommittedDelivery(db)
    private val compensation = CompensationStore(db)
    private val handoff = WholeSagaSnapshotHandoff(db, CheckoutSnapshot.serializer(), schemaVersion = 4)
    private val cancellation = SagaCancellation(db, CheckoutCancellationSnapshot.SCOPE)
    private val timerScope = "checkout-reconcile"
    private val timers = DurableTimers(db, timerScope)
    private val starts = SagaStarts(db, SagaStartScope("checkout", "local", startCaller))
    private val leases = mutableMapOf<String, CompensationClaim.Acquired>()
    private val leaseLock = Mutex()
    private val backoff = CompensationBackoff(2_000, 30_000)
    private val queueBound = getEnv("DC03_SAGA_QUEUE_BOUND")?.toInt() ?: 4096
    private val reserve = getEnv("DC03_SAGA_RECOVERY_RESERVE")?.toInt() ?: 128
    private val queueGate = PostgresRecoveryQueueGate("dc03:checkout", queueBound, reserve, reserve)
    private val queueTurn = RecoveryQueueTurn()
    private val acceptPayment = role == "payment" && getEnv("DC03_SAGA_ACCEPT_PAYMENT") == "1"

    private fun queueLane(id: String): RecoveryQueueLane = when {
        id.endsWith(":reserve:command") -> RecoveryQueueLane.NORMAL
        id.endsWith(":release:command") -> RecoveryQueueLane.COMPENSATION
        else -> RecoveryQueueLane.RESULT
    }

    // Same classification for capacity accounting, dispatch and migration restore.
    private val laneSql = """
        CASE WHEN q.message_id LIKE '%:reserve:command' THEN 'NORMAL'
             WHEN q.message_id LIKE '%:release:command' THEN 'COMPENSATION' ELSE 'RESULT' END
    """.trimIndent()

    // Keep the original wire and ACK separately from the checkpoint that determines runnable work.
    private val pendingCapacitySql = if (role != "coordinator") "q.receipt IS NULL" else """
        q.receipt IS NULL AND NOT EXISTS (
            SELECT 1 FROM saga_state s WHERE s.id=split_part(q.message_id,':',1) AND (
              (q.message_id=s.id||':reserve:command' AND (s.state<>'RESERVING' OR (s.cancel_requested AND NOT q.attempted))) OR
              (q.message_id=s.id||':charge:command' AND (s.state<>'CHARGING' OR (s.cancel_requested AND NOT q.attempted))) OR
              (q.message_id=s.id||':release:command' AND s.state='COMPENSATED'))
        )
    """.trimIndent()

    private suspend fun DbContext.writeQueue(lanes: List<RecoveryQueueLane>, write: suspend DbContext.() -> Unit) {
        // A historical snapshot may contain only settled rows and still needs restoring.
        if (lanes.isEmpty()) return write()
        val denial = try {
            queueGate.admitAndWrite(this, lanes, { bound ->
                val counts = IntArray(RecoveryQueueLane.entries.size)
                fetchAll("""
                    SELECT lane,CAST(count(*) AS integer) AS used
                    FROM (SELECT $laneSql AS lane FROM saga_queue q WHERE $pendingCapacitySql LIMIT :bound) q
                    GROUP BY lane
                """.trimIndent(), mapOf("bound" to bound)).forEach {
                    counts[RecoveryQueueLane.valueOf(it.string("lane")).ordinal] = it.int("used")
                }
                RecoveryQueueUsage(counts[RecoveryQueueLane.NORMAL.ordinal], counts[RecoveryQueueLane.COMPENSATION.ordinal],
                    counts[RecoveryQueueLane.RESULT.ordinal])
            }, write)
        } catch (_: RecoveryQueueGateBusy) {
            throw CheckoutRecoveryQueueUnavailable(RecoveryQueuePause.GATE_BUSY, lanes.first())
        }
        if (denial != null) {
            if (denial.reason == RecoveryQueuePause.PHYSICAL_BOUND) {
                println("DC18_QUEUE_PAUSED reason=PHYSICAL_BOUND role=$role lane=${denial.lane} maxPending=$queueBound")
            }
            throw CheckoutRecoveryQueueUnavailable(denial.reason, denial.lane)
        }
    }

    suspend fun renew(id: String): Boolean {
        val lease = leaseLock.withLock { leases[id] } ?: return false
        return compensation.renew(lease, 30_000)
    }

    suspend fun recover(saga: String, request: String, generation: Int, version: Int, evidence: String): CompensationRecovery {
        if (db.flowVersion(saga) !in handlerVersions) throw CheckoutHandlerUnavailable()
        return compensation.recover("$saga:release:command", request, generation, version, "checkout-operator", evidence,
            authorize = ::allowRecovery,
            restoreCheckpoint = {
                execute("UPDATE saga_state SET state='COMPENSATING',version=version+1 WHERE id=:id AND state='NEEDS_ATTENTION' AND version=:version",
                    mapOf("id" to saga, "version" to version)) == 1L
            })
    }

    suspend fun findRecovery(saga: String, request: String, generation: Int, version: Int, evidence: String): CompensationRecovery? =
        compensation.findRecovery("$saga:release:command", request, generation, version, "checkout-operator", evidence,
            authorize = ::allowRecovery)

    private val observeRecoveryAccess = getEnv("DC03_SAGA_RECOVERY_ACCESS") == "1"

    private suspend fun allowRecovery(actor: String, id: String, proof: String): Boolean =
        actor == "checkout-operator" && id.endsWith(":release:command") &&
            proof.startsWith("receiver-idempotency-verified:") && proof.substringAfter(':').isNotBlank() &&
            (!observeRecoveryAccess || db.fetchAll("SELECT allowed FROM fixture_recovery_access").single().boolean("allowed"))

    suspend fun runDispatcher(): Unit {
        var delayMillis = 200L
        while (true) {
            val report = delayMillis == 200L
            val reconciled = role != "coordinator" || pollStep("reconcile", report) { reconcile() }
            val dispatched = pollStep("dispatch", report) { dispatch("") }
            delayMillis = if (reconciled && dispatched) 200L else (delayMillis * 2).coerceAtMost(5_000L)
            delay(delayMillis)
        }
    }

    private suspend fun pollStep(stage: String, report: Boolean, work: suspend () -> Unit): Boolean = try {
        work()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: CheckoutRecoveryQueueUnavailable) {
        // A blocked result must not prevent dispatch from freeing capacity.
        true
    } catch (failure: Exception) {
        if (report) println("SAGA_WORKER_PAUSED role=$role stage=$stage error=${failure::class.simpleName}")
        false
    }

    suspend fun cancel(saga: String, id: String, version: Int, reason: String, lookup: Boolean): CommandReceipt? {
        require(role == "coordinator" && saga.length == 32 && saga.all { it in "0123456789abcdef" } && reason.length in 1..256)
        val command = SagaCancelCommand(saga, id, version, reason)
        val actor = CheckoutCancellationSnapshot.ACTOR
        if (lookup) return cancellation.findCancel(command, actor) { true }
        return cancellation.cancel(command, actor, timers, { true }) { _, enlistedTimers ->
            val params = mapOf("id" to saga)
            val row = fetchAll("SELECT state,version,cancel_requested FROM saga_state WHERE id=:id FOR UPDATE", params).singleOrNull()
                ?: throw CommandIdentityConflict()
            if (!handoff.acceptsNewCommands(saga)) throw CommandIdentityConflict()
            val flowVersion = flowVersion(saga)
            if (flowVersion !in handlerVersions) throw CheckoutHandlerUnavailable()
            CheckoutCancellationSnapshot.bind(this, saga, id)
            val state = row.string("state")
            if (row.int("version") != version || row.boolean("cancel_requested") || state !in setOf("RESERVING", "CHARGING"))
                return@cancel CommandDecision.CONFLICT
            val action = if (state == "RESERVING") "reserve" else "charge"
            val pending = fetchAll("SELECT wire,attempted FROM saga_queue WHERE message_id=:id", mapOf("id" to "$saga:$action:command")).single()
            val attempted = pending.boolean("attempted")
            val next = if (attempted) state else if (state == "RESERVING") "CANCELLED" else "COMPENSATING"
            check(execute("UPDATE saga_state SET state=:next,cancel_requested=true,version=version+1 WHERE id=:id", params + ("next" to next)) == 1L)
            if (attempted) {
                val owner = enlistedTimers.recreate("$saga:$action")
                enlistedTimers.schedule(owner, 0)
            } else if (next == "COMPENSATING") {
                val release = wire(saga, "release", "", Json.decodeFromString<SagaWire>(pending.string("wire")).expiry, flowVersion)
                enqueue(release)
                registerCheckout(saga)
            }
            CommandDecision.APPLIED
        }
    }

    /** A timeout creates query intent only. No probe can resend an unconfirmed side effect. */
    suspend fun reconcile(): String {
        check(role == "coordinator")
        claimReconcileTimer()?.let { claim ->
            val (saga, action) = claim.owner.slot.split(':', limit = 2)
            timers.fireWhen(claim, { lockWritableCheckout(saga) && flowVersion(saga) in handlerVersions }) {
                execute("""
                    INSERT INTO saga_probe(saga_id,action)
                    SELECT id,:action FROM saga_state WHERE id=:saga AND cancel_requested AND state IN ('RESERVING','CHARGING')
                    ON CONFLICT DO NOTHING
                """.trimIndent(),
                    mapOf("saga" to saga, "action" to action))
            }
        }
        val candidate = db.fetchAll("""
            SELECT p.saga_id FROM saga_probe p JOIN saga_state s ON s.id=p.saga_id
            WHERE p.next_query<=clock_timestamp() AND s.cancel_requested AND s.state IN ('RESERVING','CHARGING')
              AND NOT EXISTS (SELECT 1 FROM ns_saga_snapshot h WHERE h.saga_id=p.saga_id AND h.phase='RETIRED')
              AND $supportedCheckout
            ORDER BY p.next_query,p.saga_id LIMIT 1
        """.trimIndent(), handlerParameters).singleOrNull()?.string("saga_id") ?: return "IDLE"
        val row = db.transaction {
            if (!lockWritableCheckout(candidate)) return@transaction null
            fetchAll("""
                UPDATE saga_probe p SET next_query=clock_timestamp()+interval '2 seconds'
                FROM saga_state s,saga_queue q WHERE p.saga_id=:id AND s.id=p.saga_id AND s.cancel_requested
                  AND s.state IN ('RESERVING','CHARGING') AND p.next_query<=clock_timestamp()
                  AND q.message_id=p.saga_id||':'||p.action||':command' RETURNING q.wire
            """.trimIndent(), mapOf("id" to candidate)).singleOrNull()
        } ?: return "IDLE"
        val raw = row.string("wire")
        val cmd = Json.decodeFromString<SagaWire>(raw)
        return try {
            val response = post(raw, cmd, "/saga/outcome") ?: return "UNKNOWN"
            if (response.statusCode != 200) return "UNKNOWN"
            val reported = Json.decodeFromString<SagaOutcome>(response.body)
            val result = validated(reported.resultWire)
            if (!reported.receipt.confirmsSuccess(cmd.identity) || result.saga != cmd.saga || result.action != cmd.action ||
                result.expiry != cmd.expiry || result.result.isEmpty()) return "UNKNOWN"
            receive(reported.resultWire)
            "RECONCILED"
        } catch (_: IllegalArgumentException) { "UNKNOWN" }
        catch (_: CheckoutHandlerUnavailable) { "UNKNOWN" }
        catch (_: DeliveryConflict) { "UNKNOWN" }
        catch (_: DeliveryExpired) { "UNKNOWN" }
    }

    private suspend fun claimReconcileTimer(): TimerClaim? {
        val candidates = db.fetchAll("""
            SELECT t.slot FROM nd_timer t JOIN saga_state s ON s.id=split_part(t.slot,':',1)
            WHERE t.scope=:scope AND t.due_ms<=floor(extract(epoch FROM clock_timestamp())*1000)
              AND (t.state='SCHEDULED' OR (t.state='LEASED' AND t.lease_until<=clock_timestamp()))
              AND NOT EXISTS (SELECT 1 FROM ns_saga_snapshot h WHERE h.saga_id=s.id AND h.phase='RETIRED')
              AND $supportedCheckout
            ORDER BY t.due_ms,t.slot,t.incarnation,t.generation LIMIT 8
        """.trimIndent(), handlerParameters + ("scope" to timerScope))
        for (candidate in candidates) timers.claimSlot(candidate.string("slot"), 30_000)?.let { return it }
        return null
    }

    private suspend fun DbContext.wire(saga: String, action: String, result: String, expiry: Long,
        flowVersion: Int = 1): SagaWire {
        require(saga.length == 32 && saga.all { it in "0123456789abcdef" })
        val participant = when (action) {
            "reserve", "release" -> "stock"
            "charge" -> "payment"
            else -> throw IllegalArgumentException("Unknown checkout action")
        }
        require(result == "" || result == "ok" || result == "declined")
        val op = "$saga:$action"
        val src = if (result.isEmpty()) "coordinator" else participant
        val dst = if (result.isEmpty()) participant else "coordinator"
        val mid = if (result.isEmpty()) "$op:command" else "$op:result"
        val digest = fetchAll("SELECT encode(sha256(convert_to(:input, 'UTF8')), 'hex') AS digest",
            mapOf("input" to "checkout:v$flowVersion:$op:$result:$expiry")).single().string("digest")
        return SagaWire(saga, action, result, expiry, DeliveryIdentity(1, "checkout", "local", src, dst, mid, op, digest), flowVersion)
    }

    // The start binding is immutable; legacy /begin rows have no binding and are always v1.
    private suspend fun DbContext.flowVersion(saga: String): Int = fetchAll("""
        SELECT flow_version FROM ns_saga_start WHERE saga_id=CAST(:id AS uuid)
          AND namespace='checkout' AND tenant='local' AND flow_name='checkout'
    """.trimIndent(), mapOf("id" to saga)).singleOrNull()?.int("flow_version") ?: 1

    private val handlerParameters = mapOf("v1" to (1 in handlerVersions), "v2" to (2 in handlerVersions))
    private val supportedCheckout = """
        COALESCE((SELECT CASE b.flow_version WHEN 1 THEN :v1 WHEN 2 THEN :v2 ELSE false END
            FROM ns_saga_start b WHERE b.saga_id=CAST(s.id AS uuid) AND b.namespace='checkout'
                AND b.tenant='local' AND b.flow_name='checkout'),:v1)
    """.trimIndent()

    private suspend fun DbContext.enqueue(message: SagaWire) {
        writeQueue(listOf(queueLane(message.identity.messageId))) {
            check(execute("INSERT INTO saga_queue(message_id,wire) VALUES(:id,:wire)",
                mapOf("id" to message.identity.messageId, "wire" to Json.encodeToString(message))) == 1L)
        }
    }

    private suspend fun DbContext.registerCheckout(saga: String) {
        // Called under the checkout checkpoint, or immediately after inserting it.
        if (fetchAll("SELECT 1 FROM ns_saga_snapshot WHERE saga_id=:id", mapOf("id" to saga)).isEmpty())
            handoff.register(saga, listOf(SagaCompensationMember("$saga:release:command", compensationAttempts)))
    }

    suspend fun joinFixture(kind: String): String = db.transaction {
        check(execute("INSERT INTO fixture_join_marker(kind) VALUES(:kind)", mapOf("kind" to kind)) == 1L)
        try {
            when (kind) {
                "member" -> compensation.register("fixture-single", 3)
                "snapshot" -> handoff.register("fixture-group", listOf(
                    SagaCompensationMember("fixture-a", 3), SagaCompensationMember("fixture-b", 4)))
                "binding" -> starts.restoreBinding(neton.saga.SagaStartBinding(
                    SagaStartScope("checkout", "local", "orders"), "checkout", "fixture-start",
                    "a".repeat(32), 1, "b".repeat(64)))
                else -> error("Unknown fixture")
            }
            "OK"
        } catch (failure: IllegalStateException) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            "CAUGHT"
        }
    }

    suspend fun begin(saga: String, expiry: Long) {
        check(role == "coordinator")
        if (migrationTarget) throw CheckoutStartUnavailable()
        if (1 !in handlerVersions) throw CheckoutHandlerUnavailable()
        db.transaction {
            val command = wire(saga, "reserve", "", expiry)
            if (execute("INSERT INTO saga_state(id,state) VALUES(:id,'RESERVING') ON CONFLICT DO NOTHING",
                    mapOf("id" to saga)) == 1L) {
                registerCheckout(saga)
                enqueue(command)
            }
        }
    }

    suspend fun start(key: String, version: Int, expiry: Long): SagaStartReceipt {
        require(role == "coordinator")
        val digest = db.fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
            mapOf("input" to "checkout-start:v$version:$expiry")).single().string("digest")
        return starts.start("checkout", key, version, digest) { receipt ->
            if (migrationTarget) throw CheckoutStartUnavailable()
            require(version in handlerVersions)
            if (!fetchAll("SELECT :expiry > extract(epoch FROM clock_timestamp()) AS live",
                    mapOf("expiry" to expiry)).single().boolean("live")) throw DeliveryExpired()
            check(execute("INSERT INTO saga_state(id,state) VALUES (:saga,'RESERVING')", mapOf("saga" to receipt.sagaId)) == 1L)
            registerCheckout(receipt.sagaId)
            enqueue(wire(receipt.sagaId, "reserve", "", expiry, receipt.flowVersion))
        }
    }

    suspend fun findStart(key: String): SagaStartReceipt? = starts.findStart("checkout", key).also {
        if (it == null && migrationTarget) throw CheckoutStartUnavailable()
    }

    private suspend fun validated(raw: String): SagaWire {
        val msg = Json.decodeFromString<SagaWire>(raw)
        if (msg.flowVersion !in handlerVersions) throw CheckoutHandlerUnavailable()
        val expected = db.wire(msg.saga, msg.action, msg.result, msg.expiry, msg.flowVersion)
        if (msg != expected || msg.identity.target != role) throw DeliveryConflict()
        return msg
    }

    suspend fun receive(raw: String): DeliveryReceipt {
        val msg = validated(raw)
        var evidenceOnly = false
        return inbox.receiveGuarded(msg.identity, msg.expiry, before = {
            if (role == "coordinator" && flowVersion(msg.saga) != msg.flowVersion) throw DeliveryConflict()
            if (role == "coordinator" && msg.action == "release") {
                val admission = compensation.admitResult("${msg.saga}:release:command")
                if (admission == CompensationResultAdmission.REJECT) throw DeliveryConflict()
                evidenceOnly = admission == CompensationResultAdmission.EVIDENCE_ONLY
            } else if (role == "coordinator") {
                if (!lockWritableCheckout(msg.saga)) throw DeliveryConflict()
            } else if (participantCutover && !participantWritable(msg.saga)) {
                throw DeliveryConflict()
            }
        }) {
            if (evidenceOnly) {
                verifyCommand(msg)
                if (msg.result != "ok") throw DeliveryConflict()
                check(execute("INSERT INTO saga_late_result(saga_id,wire) VALUES (:id,:wire)",
                    mapOf("id" to msg.saga, "wire" to raw)) == 1L)
            } else applyMessage(msg)
        }
    }

    private suspend fun DbContext.lockWritableCheckout(saga: String): Boolean =
        fetchAll("SELECT 1 FROM saga_state WHERE id=:id FOR UPDATE", mapOf("id" to saga)).isNotEmpty() &&
            !handoff.isRetired(saga)

    private suspend fun DbContext.participantWritable(saga: String): Boolean {
        check(inTransaction())
        val args = mapOf("id" to saga)
        if (!fetchAll("""
                SELECT pg_try_advisory_xact_lock_shared(hashtextextended('checkout-participant-v1:'||:id,0)) AS held
            """.trimIndent(), args).single().boolean("held")) return false
        val phase = fetchAll("SELECT phase FROM checkout_participant_move WHERE saga_id=:id", args)
            .singleOrNull()?.string("phase")
        return phase == "ACTIVE" || (phase == null && !participantStandby)
    }

    suspend fun retire(saga: String, plan: String, local: String, target: String): SagaSnapshotTransfer? {
        val pinned = SagaHandoffPlan(saga, plan, local, target)
        if (group != null) {
            if (!group.accepts(pinned)) return null
            handoff.retirement(saga)?.let {
                return it.takeIf { it.plan == plan && it.source == local && it.target == target }
            }
            if (!group.reserve(pinned)) return null
        }
        val key = mapOf("id" to saga)
        // Upgrade older forward checkpoints that have not yet registered their compensation.
        if (db.fetchAll("SELECT 1 FROM ns_saga_snapshot WHERE saga_id=:id", key).isEmpty()) db.transaction {
            if (lockWritableCheckout(saga)) registerCheckout(saga)
        }
        return handoff.retire(pinned, lockCheckpoint = {
            lockWritableCheckout(saga) &&
                fetchAll("SELECT state FROM saga_state WHERE id=:id", key).single().string("state") in transferable
        }, onAttention = {
            execute("UPDATE saga_state SET state='NEEDS_ATTENTION',version=version+1 WHERE id=:id AND state='COMPENSATING'", key)
        }) {
            val timerSnapshot = CheckoutForwardTimers.capture(this, saga)
            val row = fetchAll("SELECT version,state,cancel_requested FROM saga_state WHERE id=:id", key).single()
            CheckoutSnapshot(saga, row.int("version"), row.string("state"), row.boolean("cancel_requested"),
                starts.snapshotBinding(saga), CheckoutSnapshotRows.OUTBOX.read(this, saga),
                CheckoutSnapshotRows.INBOX.read(this, saga), timerSnapshot.owners,
                timerSnapshot.timers, CheckoutSnapshotRows.PROBES.read(this, saga),
                CheckoutSnapshotRows.LATE_RESULTS.read(this, saga), CheckoutCancellationSnapshot.read(this, saga), group?.config)
        }
    }

    suspend fun retirement(saga: String): SagaSnapshotTransfer? = handoff.retirement(saga)

    suspend fun activate(saga: String, plan: String, local: String, source: String, sourceUrl: String, control: String): String? {
        val pinned = SagaHandoffPlan(saga, plan, source, local)
        if (group?.accepts(pinned) == false) return null
        return handoff.activateVerified(pinned, trustedRetirement = {
            val response = try {
                client.request(HttpClientRequest(HttpClientMethod.Post, "$sourceUrl/saga/retirement",
                    HttpHeaders.of("Authorization" to control), HttpClientBody.Json(saga)))
            } catch (_: HttpClientException) { null }
            try { response?.takeIf { it.statusCode == 200 }?.let { Json.decodeFromString<SagaSnapshotTransfer>(it.body) } }
            catch (_: IllegalArgumentException) { null }
        }, verify = { snapshot, members ->
            snapshot.saga == saga && snapshot.state in transferable && snapshot.version >= 0 &&
                members == listOf("$saga:release:command") &&
                (snapshot.start?.flowVersion ?: 1) in handlerVersions &&
                (snapshot.start?.let { starts.accepts(it, saga, "checkout") } ?: true) &&
                snapshot.group == group?.config && (group?.activateParticipants(pinned) ?: true)
        }, verifyInstalled = { snapshot ->
            val advanced = fetchAll("""
                SELECT 1 FROM jsonb_populate_recordset(NULL::saga_late_result, CAST(:data AS jsonb)) WHERE NOT consumed
            """.trimIndent(), mapOf("data" to snapshot.lateResults)).isNotEmpty()
            val row = fetchAll("SELECT version,state,cancel_requested FROM saga_state WHERE id=:id",
                mapOf("id" to saga)).single()
            check(row.int("version") == snapshot.version + (if (advanced) 1 else 0))
            check(row.string("state") == (if (advanced) "COMPENSATED" else snapshot.state))
            check(row.boolean("cancel_requested") == snapshot.cancelRequested)
            check(starts.snapshotBinding(saga) == snapshot.start)
            CheckoutSnapshotRows.OUTBOX.verify(this, saga, snapshot.outbox)
            CheckoutSnapshotRows.INBOX.verify(this, saga, snapshot.inbox)
            CheckoutSnapshotRows.TIMER_OWNERS.verify(this, saga, snapshot.timerOwners)
            CheckoutSnapshotRows.TIMERS.verify(this, saga, snapshot.timers)
            CheckoutSnapshotRows.PROBES.verify(this, saga, snapshot.probes)
            CheckoutSnapshotRows.LATE_RESULTS.verify(this, saga, snapshot.lateResults)
            CheckoutCancellationSnapshot.verify(this, saga, snapshot.cancellationAudit)
        }) { snapshot ->
            val key = mapOf("id" to saga)
            check(execute("INSERT INTO saga_state(id,state,version,cancel_requested) VALUES(:id,:state,:version,:cancel)",
                key + mapOf("state" to snapshot.state, "version" to snapshot.version, "cancel" to snapshot.cancelRequested)) == 1L)
            snapshot.start?.let { starts.restoreBinding(it) }
            CheckoutCancellationSnapshot.restore(this, saga, snapshot.cancellationAudit)
            val pendingLanes = Json.parseToJsonElement(snapshot.outbox).jsonArray.mapNotNull {
                val row = it.jsonObject
                val id = row.getValue("message_id").jsonPrimitive.content
                val cancelledUnsent = snapshot.cancelRequested && row["attempted"]?.jsonPrimitive?.content == "false"
                val resolved = when (id) {
                    "$saga:reserve:command" -> snapshot.state != "RESERVING" || cancelledUnsent
                    "$saga:charge:command" -> snapshot.state != "CHARGING" || cancelledUnsent
                    "$saga:release:command" -> snapshot.state == "COMPENSATED"
                    else -> false
                }
                if (row["receipt"] == JsonNull && !resolved) queueLane(id) else null
            }
            writeQueue(pendingLanes) {
                CheckoutSnapshotRows.OUTBOX.restore(this, saga, snapshot.outbox)
            }
            CheckoutSnapshotRows.INBOX.restore(this, saga, snapshot.inbox)
            CheckoutForwardTimers.restore(this, saga, CheckoutForwardTimers.Snapshot(snapshot.timerOwners, snapshot.timers))
            CheckoutSnapshotRows.PROBES.restore(this, saga, snapshot.probes)
            CheckoutSnapshotRows.LATE_RESULTS.restore(this, saga, snapshot.lateResults)
            val expected = when (snapshot.state) {
                "RESERVING" -> "reserve"
                "CHARGING" -> "charge"
                "NEEDS_ATTENTION" -> if (hasAppliedLateResult(saga, "charge")) "charge" else "release"
                else -> "release"
            }
            val command = fetchAll("SELECT wire FROM saga_queue WHERE message_id=:id", mapOf("id" to "$saga:$expected:command"))
                .single().string("wire").let { Json.decodeFromString<SagaWire>(it) }
            check(command == wire(saga, expected, "", command.expiry, snapshot.start?.flowVersion ?: 1))
            if (snapshot.state in forwardStates) check(fetchAll(
                "SELECT 1 FROM saga_queue WHERE message_id=:id", mapOf("id" to "$saga:release:command")).isEmpty())
            fetchAll("SELECT wire FROM saga_late_result WHERE saga_id=:id AND NOT consumed", key)
                .singleOrNull()?.string("wire")?.let { raw ->
                val result = validated(raw)
                if (result.saga != saga || result.action != "release" || result.result != "ok") throw DeliveryConflict()
                applyMessage(result, migratedEvidence = true)
                check(execute("UPDATE saga_late_result SET consumed=true WHERE saga_id=:id AND NOT consumed", key) == 1L)
            }
        }
    }

    private val forwardStates = setOf("RESERVING", "CHARGING")
    private val transferable = forwardStates + setOf("COMPENSATING", "COMPENSATED", "NEEDS_ATTENTION")

    suspend fun outcome(raw: String): SagaOutcome? {
        val cmd = validated(raw)
        if (role == "coordinator" || cmd.result.isNotEmpty()) throw DeliveryConflict()
        val receipt = inbox.lookup(cmd.identity, cmd.expiry) ?: return null
        val recorded = db.fetchAll("SELECT wire FROM saga_queue WHERE message_id=:id",
            mapOf("id" to "${cmd.saga}:${cmd.action}:result")).singleOrNull()?.string("wire") ?: throw DeliveryConflict()
        return SagaOutcome(receipt, recorded)
    }

    private suspend fun DbContext.verifyCommand(msg: SagaWire) {
        val command = wire(msg.saga, msg.action, "", msg.expiry, msg.flowVersion)
        val sent = fetchAll("SELECT wire FROM saga_queue WHERE message_id=:id",
            mapOf("id" to command.identity.messageId)).singleOrNull()?.string("wire")
        if (sent != Json.encodeToString(command)) throw DeliveryConflict()
    }

    private suspend fun DbContext.hasAppliedLateResult(saga: String, action: String): Boolean = fetchAll("""
        SELECT 1 FROM saga_late_result WHERE saga_id=:id AND consumed AND (wire::jsonb->>'action')=:action
    """.trimIndent(), mapOf("id" to saga, "action" to action)).isNotEmpty()

    private suspend fun DbContext.applyMessage(msg: SagaWire, migratedEvidence: Boolean = false) {
            val key = mapOf("id" to msg.saga)
            if (role == "coordinator") {
                verifyCommand(msg)
                val state = fetchAll("SELECT state,cancel_requested FROM saga_state WHERE id=:id FOR UPDATE", key).single()
                val cancelled = state.boolean("cancel_requested")
                val (before, after, next) = when (msg.action to msg.result) {
                    "reserve" to "ok" -> if (cancelled) Triple("RESERVING", "COMPENSATING", "release") else Triple("RESERVING", "CHARGING", "charge")
                    "charge" to "declined" -> Triple("CHARGING", "COMPENSATING", "release")
                    "charge" to "ok" -> Triple("CHARGING", if (cancelled) "NEEDS_ATTENTION" else "SUCCEEDED", null)
                    "release" to "ok" -> Triple(if (migratedEvidence && state.string("state") == "NEEDS_ATTENTION") "NEEDS_ATTENTION" else "COMPENSATING", "COMPENSATED", null)
                    else -> throw DeliveryConflict()
                }
                if (execute("UPDATE saga_state SET state=:after,version=version+1 WHERE id=:id AND state=:before",
                        key + mapOf("before" to before, "after" to after)) != 1L) throw DeliveryConflict()
                if (msg.action == "charge" && msg.result == "ok" && cancelled) {
                    // The payment committed independently. Keep its evidence with the Inbox ACK;
                    // attention is not authorization to refund or release stock.
                    check(execute("INSERT INTO saga_late_result(saga_id,wire,consumed) VALUES (:id,:wire,true)",
                        key + ("wire" to Json.encodeToString(msg))) == 1L)
                }
                if (msg.action != "release") execute("DELETE FROM saga_probe WHERE saga_id=:id", key)
                if (next != null) {
                    val commandToSend = wire(msg.saga, next, "", msg.expiry, msg.flowVersion)
                    if (next == "release") registerCheckout(msg.saga)
                    enqueue(commandToSend)
                }
            } else {
                check(msg.result.isEmpty())
                val result = when (msg.action) {
                    "reserve" -> {
                        execute("INSERT INTO reservation(saga_id,reserved) VALUES(:id,true)", key)
                        "ok"
                    }
                    "charge" -> {
                        // The fixed merchant declines by default. Its durable result wire records the decision.
                        execute("INSERT INTO payment_decision(saga_id) VALUES(:id)", key)
                        if (acceptPayment) "ok" else "declined"
                    }
                    "release" -> {
                        check(execute("UPDATE reservation SET reserved=false,releases=releases+1 WHERE saga_id=:id AND reserved", key) == 1L)
                        "ok"
                    }
                    else -> throw DeliveryConflict()
                }
                enqueue(wire(msg.saga, msg.action, result, msg.expiry, msg.flowVersion))
            }
    }

    suspend fun dispatch(id: String): String {
        queueGate.requireLiveDispatch(db)
        val pending = id.ifEmpty {
            val versionFilter = if (role == "coordinator") """
                AND EXISTS (SELECT 1 FROM saga_state s WHERE s.id=split_part(q.message_id,':',1) AND $supportedCheckout)
            """.trimIndent() else """
                AND CASE COALESCE(q.wire::jsonb->>'flowVersion','1') WHEN '1' THEN :v1 WHEN '2' THEN :v2 ELSE false END
            """.trimIndent()
            val skipInactive = if (participantStandby) """
                AND EXISTS (SELECT 1 FROM checkout_participant_move m
                    WHERE m.saga_id=split_part(q.message_id,':',1) AND m.phase='ACTIVE')
                """.trimIndent() else if (participantCutover) """
                AND NOT EXISTS (SELECT 1 FROM checkout_participant_move m
                    WHERE m.saga_id=split_part(q.message_id,':',1) AND m.phase<>'ACTIVE')
                """.trimIndent() else ""
            val forwardDrainFilter = if (role == "coordinator") """
                OR (h.phase='DRAINING' AND q.message_id IN (h.saga_id||':reserve:command', h.saga_id||':charge:command'))
            """.trimIndent() else ""
            queueTurn.select { lane, after -> db.fetchAll("""
                SELECT message_id FROM saga_queue q WHERE receipt IS NULL AND NOT EXISTS (
                    SELECT 1 FROM ns_compensation c WHERE c.id=q.message_id AND
                      (c.retired OR EXISTS(SELECT 1 FROM ns_compensation_drain d WHERE d.id=c.id) OR
                       EXISTS(SELECT 1 FROM ns_saga_compensation_member m JOIN ns_saga_snapshot h USING(saga_id)
                              WHERE m.command_id=c.id AND h.phase='DRAINING') OR
                       c.state='NEEDS_ATTENTION' OR c.next_attempt_at > clock_timestamp() OR
                       (c.state='LEASED' AND c.lease_until > clock_timestamp()))
                ) AND NOT EXISTS (SELECT 1 FROM saga_state s WHERE
                    (q.message_id=s.id||':reserve:command' AND (s.cancel_requested OR s.state<>'RESERVING')) OR
                    (q.message_id=s.id||':charge:command' AND (s.cancel_requested OR s.state<>'CHARGING')))
                  AND NOT EXISTS (SELECT 1 FROM saga_late_result r WHERE r.consumed
                    AND (r.wire::jsonb->>'action')='release' AND q.message_id=r.saga_id||':release:command')
                  AND NOT EXISTS (SELECT 1 FROM ns_saga_snapshot h WHERE h.saga_id=split_part(q.message_id,':',1)
                    AND (h.phase='RETIRED' $forwardDrainFilter))
                  $skipInactive
                  $versionFilter
                  AND ($laneSql)=:lane
                ORDER BY (q.message_id > :after) DESC, q.message_id LIMIT 1
            """.trimIndent(), handlerParameters + mapOf("lane" to lane.name, "after" to (after ?: "")))
                .singleOrNull()?.string("message_id") } ?: return "IDLE"
        }
        val key = mapOf("id" to pending)
        val row = db.fetchAll("SELECT wire,receipt FROM saga_queue WHERE message_id=:id", key).singleOrNull()
            ?: return "IDLE"
        if (row.stringOrNull("receipt") != null) return "HANDED_OFF"
        val raw = row.string("wire")
        val msg = Json.decodeFromString<SagaWire>(raw)
        if (role == "coordinator" && db.flowVersion(msg.saga) != msg.flowVersion) throw DeliveryConflict()
        if (msg.flowVersion !in handlerVersions) return "HANDLER_UNAVAILABLE"
        if (participantCutover && !db.transaction { participantWritable(msg.saga) }) return "RETIRED"
        val forward = role == "coordinator" && msg.result.isEmpty() && msg.action != "release"
        if (forward) {
            val blocked = db.transaction {
                if (!lockWritableCheckout(msg.saga)) return@transaction "RETIRED"
                if (!handoff.acceptsNewCommands(msg.saga)) return@transaction "DRAINING"
                val checkpoint = fetchAll("SELECT state,cancel_requested FROM saga_state WHERE id=:id",
                    mapOf("id" to msg.saga)).single()
                val expected = if (msg.action == "reserve") "RESERVING" else "CHARGING"
                if (checkpoint.boolean("cancel_requested") || checkpoint.string("state") != expected)
                    return@transaction "RECONCILE_ONLY"
                execute("UPDATE saga_queue SET attempted=true WHERE message_id=:id AND NOT attempted", key)
                null
            }
            if (blocked != null) return blocked
        }
        if (msg.action == "release" && msg.result.isEmpty()) {
            if (db.hasAppliedLateResult(msg.saga, "release"))
                return "RESULT_RECORDED"
            val onAttention: suspend DbContext.() -> Unit = {
                // An authoritative callback can beat the transport ACK. Never undo its completed result.
                execute("UPDATE saga_state SET state='NEEDS_ATTENTION',version=version+1 WHERE id=:id AND state='COMPENSATING'",
                    mapOf("id" to msg.saga))
            }
            return when (val lease = compensation.claim(pending, 30_000, onAttention)) {
                is CompensationClaim.Unavailable -> lease.name
                is CompensationClaim.Acquired -> {
                    val (receipt, resultWire) = sendClaimed(lease, raw, msg)
                    val recordHandoff: suspend DbContext.() -> Unit = {
                        check(execute("UPDATE saga_queue SET receipt=:receipt WHERE message_id=:id AND receipt IS NULL",
                            key + ("receipt" to checkNotNull(receipt).receiptId)) == 1L)
                    }
                    val result = if (resultWire != null) {
                        checkNotNull(receipt)
                        compensation.finishWithDelivery(lease, inbox, resultWire.identity, resultWire.expiry, recordHandoff) {
                            applyMessage(resultWire)
                        }
                    } else compensation.finish(lease, receipt != null, recordHandoff, onAttention,
                        if (scheduled || auto) backoff.delayMillis(lease.generation) else 0)
                    if (result == CompensationFinish.RETRY_READY) "UNKNOWN" else result.name
                }
            }
        }
        val receipt = send(raw, msg) ?: return "UNKNOWN"
        return db.transaction {
            if (forward && !lockWritableCheckout(msg.saga)) return@transaction "RETIRED"
            if (participantCutover && !participantWritable(msg.saga)) return@transaction "RETIRED"
            if (execute("UPDATE saga_queue SET receipt=:receipt WHERE message_id=:id AND receipt IS NULL",
                    key + ("receipt" to receipt.receiptId)) == 0L) {
                check(fetchAll("SELECT receipt FROM saga_queue WHERE message_id=:id", key).single().string("receipt") == receipt.receiptId)
            }
            "HANDED_OFF"
        }
    }

    private suspend fun sendClaimed(lease: CompensationClaim.Acquired, raw: String, msg: SagaWire):
        Pair<DeliveryReceipt?, SagaWire?> =
        coroutineScope {
            leaseLock.withLock { leases[lease.id] = lease }
            val renewer = if (auto) launch {
                while (true) {
                    delay(10_000)
                    if (!compensation.renew(lease, 30_000)) break
                }
            } else null
            try {
                if ((auto || scheduled) && lease.generation > 1) {
                    val query = ExternalOutcomeQuery<SagaWire, SagaOutcome> {
                        post(raw, it, "/saga/outcome")?.takeIf { r -> r.statusCode == 200 }
                            ?.let { r -> Json.decodeFromString<SagaOutcome>(r.body) }
                    }
                    val reconciler = ExternalReconciler(query) { expected, outcome ->
                        val reported = validated(outcome.resultWire)
                        if (outcome.receipt.confirmsSuccess(expected.identity) && reported.saga == expected.saga &&
                            reported.action == expected.action && reported.expiry == expected.expiry && reported.result == "ok"
                        ) outcome.receipt to reported else null
                    }
                    reconciler.resolve(msg) ?: (null to null)
                } else send(raw, msg) to null
            } catch (_: CheckoutHandlerUnavailable) {
                null to null
            } catch (_: IllegalArgumentException) {
                null to null
            } catch (_: DeliveryConflict) {
                null to null
            } finally {
                // No external work in this cleanup: only the local handle is removed.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    renewer?.cancelAndJoin()
                    leaseLock.withLock { if (leases[lease.id] === lease) leases.remove(lease.id) }
                }
            }
        }

    private suspend fun send(raw: String, msg: SagaWire): DeliveryReceipt? {
        val response = post(raw, msg, "/saga/receive") ?: return null
        if (response.statusCode != 200) return null
        val receipt = try { Json.decodeFromString<DeliveryReceipt>(response.body) }
        catch (_: IllegalArgumentException) { return null }
        return receipt.takeIf { it.confirmsSuccess(msg.identity) }
    }

    private suspend fun post(raw: String, msg: SagaWire, path: String): HttpClientResponse? =
        try {
            withTimeoutOrNull(8_000) {
                client.request(HttpClientRequest(HttpClientMethod.Post, endpoint(msg.identity.target) + path,
                    HttpHeaders.of("Authorization" to auth), HttpClientBody.Json(raw)))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: HttpClientException) { null }
}

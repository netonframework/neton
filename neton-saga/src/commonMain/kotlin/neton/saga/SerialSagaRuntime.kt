package neton.saga

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.durable.AuthorityLookup
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandReceipt
import neton.durable.DurableCommands
import neton.durable.DurableStoragePaused
import neton.durable.durableDeliveryContext
import neton.http.diagnostics.currentHttpTrace
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/** Trusted correlation of a durable worker attempt, not part of its wire intent. */
class SagaDeliveryTrace internal constructor(val traceId: String, val startSpanId: String) :
    AbstractCoroutineContextElement(Key) {
    internal companion object Key : CoroutineContext.Key<SagaDeliveryTrace>
}

// withContext merges keys: omitting the trace would inherit a nested dispatch's caller.
private val noDeliveryTrace = SagaDeliveryTrace("", "")

suspend fun currentSagaDeliveryTrace(): SagaDeliveryTrace? =
    currentCoroutineContext()[SagaDeliveryTrace]?.takeUnless { it === noDeliveryTrace }

/**
 * PostgreSQL serial runtime. Bind to an authoritative writer and a trusted scope; authorize public
 * calls in the host. Use READ COMMITTED. Participants must enforce deadlines and durable idempotency.
 * Migration requires Saga V013. Bind a new runtime to the activated writer epoch after cutover.
 */
class SerialSagaRuntime(db: DbContext, private val scope: SagaStartScope, definitions: List<SerialSagaDefinition>,
    private val writerEpoch: Long, capacity: SerialSagaCapacity?, businessTables: List<String>) {
    constructor(db: DbContext, scope: SagaStartScope, definitions: List<SerialSagaDefinition>, writerEpoch: Long,
        capacity: SerialSagaCapacity?) : this(db, scope, definitions, writerEpoch, capacity, emptyList())
    constructor(db: DbContext, scope: SagaStartScope, definitions: List<SerialSagaDefinition>) :
        this(db, scope, definitions, 0, null)
    constructor(db: DbContext, scope: SagaStartScope, definitions: List<SerialSagaDefinition>, writerEpoch: Long) :
        this(db, scope, definitions, writerEpoch, null)
    constructor(db: DbContext, scope: SagaStartScope, definitions: List<SerialSagaDefinition>, capacity: SerialSagaCapacity) :
        this(db, scope, definitions, 0, capacity)

    init { require(writerEpoch >= 0) }

    private val db = db
    private val capacityEnabled = capacity != null
    private val writeDb = SerialSagaCapacityDb(db, capacity, businessTables.toList())
    private val effects = serialBusinessPredicate(writeDb.businessTables)
    private val checkpointProjection = """
        SELECT replace(s.saga_id::text,'-','') AS id,b.flow_name,b.flow_version,s.input_json,s.revision,
               s.state,s.current_invocation,s.stop_reason,s.attention_reason,s.trace_id,s.start_span_id,
               (true $effects) AS business_ready
    """.trimIndent()
    private val checkpointFrom = "FROM ns_serial_saga s JOIN ns_saga_start b ON b.saga_id=s.saga_id"
    private val checkpointSql = "$checkpointProjection $checkpointFrom"
    private val startWriter = SerialSagaWriterDb(writeDb, scope, writerEpoch)
    private val starts = SagaStarts(startWriter, scope)
    private val scopeArgs = scope.serialArgs
    private val definitions = definitions.associateBy { it.flow to it.version }.also {
        require(it.size == definitions.size) { "Duplicate Saga flow/version" }
    }

    suspend fun start(flow: String, key: String, version: Int, input: JsonElement): SagaStartReceipt {
        boundary()
        val pending = db.transaction(this) { enqueueStart(flow, key, version, input) }
        val committed = findStart(flow, key) ?: throw SerialSagaWriterFenced()
        if (committed.sagaId != pending.sagaId || committed.flowVersion != pending.flowVersion)
            throw SerialSagaWriterFenced()
        return committed
    }

    internal suspend fun <T> prepareStart(context: DbContext, block: suspend DbContext.() -> T): T {
        check(context === db) { "Saga start requires its bound DbContext" }
        return prepareSagaStart(this, db, startWriter, verifyWriter = {
            // The shared fence blocks another writer, not our own deferred SQL. Never bind anew here.
            if (!serialSagaWriterAuthorized(scope, writerEpoch, runtime = writeDb)) throw SerialSagaWriterFenced()
        }, block = block)
    }

    /** Requires db.transaction(runtime). The returned handle is not a committed receipt. */
    suspend fun enqueueStart(flow: String, key: String, version: Int, input: JsonElement): EnlistedSaga =
        enlistedSagaStart(this, db) { persistStart(flow, key, version, input) }

    private suspend fun DbContext.persistStart(flow: String, key: String, version: Int, input: JsonElement): EnlistedSaga {
        require(serialKey(flow) && serialKey(key) && version > 0)
        val payload = jsonText(input)
        val trace = currentHttpTrace()
        var created = false
        val digest = serialSagaDigest("neton-serial-saga-start-v1:$payload")
        suspend fun DbContext.existingStart(): Row {
            val row = serialStartView(scope, writeDb.poolKey, effects, "b.flow_name=:flow AND b.start_key=:key",
                mapOf("flow" to flow, "key" to key), replayPayload = payload)
            if (row == null || !row.boolean("complete")) throw SerialSagaWriterFenced()
            return row
        }
        val receipt = starts.bind(this, flow, key, version, digest, readExisting = { existingStart() }) { receipt ->
            created = true
            val definition = requireNotNull(definitions[flow to version]) { "Unsupported Saga flow/version" }
            require(definition.inputSchema.accepts(input)) { "Saga input schema rejected payload" }
            val saga = Checkpoint(receipt.sagaId, flow, version, 0, SerialSagaState.WAITING, null, null, null, input)
            val first = prepare(saga, definition, 0, SagaStepDirection.FORWARD, emptyList(), now())
            check(execute("""
                INSERT INTO ns_serial_saga(saga_id,input_json,state,current_invocation,trace_id,start_span_id)
                VALUES (CAST(:id AS uuid),:input,'WAITING',:inv,:trace,:span)
            """.trimIndent(), saga.args + mapOf("input" to payload, "inv" to first.ref.invocationId,
                "trace" to trace?.traceId, "span" to trace?.spanId)) == 1L)
            val policy = definition.ordered.first().forward.policy
            insert(first, policy, 0)
            val expected = saga.copy(current = first.ref.invocationId, traceId = trace?.traceId, startSpanId = trace?.spanId)
            verifySagaStartBeforeCommit {
                val stored = fetchAll("""
                    $checkpointSql WHERE $SCOPE AND s.saga_id=CAST(:id AS uuid)
                        AND b.start_key=:key AND b.input_digest=:digest FOR UPDATE OF s
                """.trimIndent(), scopeArgs + saga.args + mapOf("key" to key, "digest" to digest)).singleOrNull()
                check(stored?.checkpoint() == expected && stored.string("input_json") == payload) {
                    "Serial Saga start binding or checkpoint changed before commit"
                }
                verifyPending(expected, first, policy, 0)
            }
        }
        if (!created) {
            val saved = lock(receipt.sagaId) ?: throw SerialSagaWriterFenced()
            val pending = saved.current?.let {
                findInvocation(saved, it, includeDrain = true) ?: throw SerialSagaWriterFenced()
            }
            verifySagaStartBeforeCommit {
                val row = existingStart()
                if (row.string("saga_id") != receipt.sagaId ||
                    row.int("flow_version") != version || row.string("input_digest") != digest)
                    throw SerialSagaWriterFenced()
                // A replay owns the checkpoint lock. A still-valid shape is not proof that
                // application SQL left the original checkpoint and dispatch evidence intact.
                if (lock(receipt.sagaId) != saved || (pending != null &&
                        findInvocation(saved, pending.intent.ref.invocationId, includeDrain = true) != pending))
                    throw SerialSagaWriterFenced()
            }
        }
        return EnlistedSaga(receipt.sagaId, receipt.flowVersion, created)
    }

    /** Use the same writer generation, capacity identity and business registration as this runtime. */
    fun archiveStore(minimumRetentionMillis: Long): SerialSagaArchive =
        SerialSagaArchive(db, scope, minimumRetentionMillis, writerEpoch, writeDb)

    suspend fun findStart(flow: String, key: String): SagaStartReceipt? {
        boundary()
        require(serialKey(flow) && serialKey(key))
        return db.transaction {
            val pool = requireSerialSagaLocalRead(scope, writerEpoch, writeDb)
            serialStartView(scope, pool, effects, "b.flow_name=:flow AND b.start_key=:key",
                mapOf("flow" to flow, "key" to key))?.let {
                if (!it.boolean("complete")) throw SerialSagaWriterFenced()
                SagaStartReceipt(it.string("saga_id"), it.int("flow_version"))
            }
        }
    }

    /** Recover a lost start receipt by its scoped key without disclosing a checkpoint after revocation. */
    suspend fun findStart(flow: String, key: String, authorize: suspend () -> Boolean): SerialSagaAuthorityStatus {
        boundary()
        require(serialKey(flow) && serialKey(key))
        return withTimeoutOrNull(5_000) {
            authorizedObservation(authorize) {
                db.transaction {
                    val pool = requireSerialSagaLocalRead(scope, writerEpoch, writeDb)
                    serialStartView(scope, pool, effects, "b.flow_name=:flow AND b.start_key=:key",
                        mapOf("flow" to flow, "key" to key)).serialAuthorityStatus(writerEpoch)
                }
            }
        } ?: SerialSagaAuthorityStatus.Unknown
    }

    suspend fun awaitStartTerminal(flow: String, originalKey: String, waitMillis: Long,
        authorize: suspend () -> Boolean): SerialSagaAuthorityStatus =
        awaitSerialStartTerminal(waitMillis) { findStart(flow, originalKey, authorize) }

    /** Original decision only. Never submit a command to recover a lost reply. */
    suspend fun managementAudit(receiptId: String, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<SerialSagaManagementAudit> {
        validateSerialReceipt(receiptId, actor)
        return localAudit(authorize) {
            readSerialAudit(scope, effects, actor, "c.receipt_id=CAST(:receipt AS uuid)", mapOf("receipt" to receiptId))
        }
    }

    suspend fun findManagementAudit(key: SerialSagaCommandKey, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<SerialSagaManagementAudit> {
        validateSerialCommand(key, actor)
        return localAudit(authorize) { readSerialCommand(scope, effects, actor, key) }
    }

    private suspend fun localAudit(authorize: suspend () -> Boolean,
        read: suspend DbContext.() -> AuthorityLookup<SerialSagaManagementAudit>): AuthorityLookup<SerialSagaManagementAudit> {
        boundary()
        return withTimeoutOrNull(5_000) {
            if (!authorize()) throw CommandDenied()
            val result = try {
                db.transaction {
                    requireSerialSagaLocalRead(scope, writerEpoch, writeDb)
                    read()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                AuthorityLookup.Unknown
            }
            if (!authorize()) throw CommandDenied()
            currentCoroutineContext().ensureActive()
            result
        } ?: AuthorityLookup.Unknown
    }

    suspend fun status(sagaId: String): SerialSagaStatus? {
        boundary()
        return db.transaction {
            val pool = requireSerialSagaLocalRead(scope, writerEpoch, writeDb)
            if (sagaId.length != 32 || sagaId.any { it !in '0'..'9' && it !in 'a'..'f' }) return@transaction null
            val row = serialStartView(scope, pool, effects, "b.saga_id=CAST(:id AS uuid)",
                mapOf("id" to sagaId), includeIntent = true) ?: return@transaction null
            if (!row.boolean("complete")) throw SerialSagaWriterFenced()
            val version = row.int("flow_version")
            SerialSagaStatus(sagaId, row.string("flow_name"), version, row.int("revision"),
                SerialSagaState.valueOf(row.string("state")), row.stringOrNull("current_invocation")?.let {
                    row.intent(sagaId, version)
                }, row.stringOrNull("stop_reason"), row.stringOrNull("attention_reason"))
        }
    }

    /** Zero reads once. Positive waits return Unknown on timeout; cancellation only stops the wait.
     * Each local checkpoint is read in its own writer-fenced transaction.
     */
    suspend fun awaitTerminal(sagaId: String, waitMillis: Long,
        authorize: suspend () -> Boolean): SerialSagaAuthorityStatus {
        boundary()
        require(sagaId.matches(Regex("[0-9a-f]{32}")))
        return awaitSerialSagaTerminal(waitMillis) {
            authorizedObservation(authorize) {
                status(sagaId)?.let {
                    SerialSagaAuthorityStatus.Found(SerialSagaAuthorityView(it.sagaId, it.flow, it.flowVersion,
                        it.revision, it.state, it.current?.ref?.invocationId, writerEpoch))
                } ?: SerialSagaAuthorityStatus.NotFound
            }
        }
    }

    private suspend fun authorizedObservation(authorize: suspend () -> Boolean,
        read: suspend () -> SerialSagaAuthorityStatus): SerialSagaAuthorityStatus {
        if (!authorize()) return SerialSagaAuthorityStatus.Forbidden
        val observation = try {
            read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            SerialSagaAuthorityStatus.Unknown
        }
        return if (authorize()) observation else SerialSagaAuthorityStatus.Forbidden
    }

    /** A bounded journal of original intent identities, attempts and accepted terminal evidence. */
    suspend fun history(sagaId: String): List<SerialSagaInvocation>? {
        boundary()
        return db.transaction {
            requireSerialSagaLocalRead(scope, writerEpoch, writeDb)
            val saga = lock(sagaId) ?: return@transaction null
            fetchAll("$INTENT WHERE saga_id=CAST(:id AS uuid) ORDER BY direction DESC, " +
                "CASE WHEN direction='FORWARD' THEN ordinal ELSE -ordinal END", saga.args).map {
                val row = it.invocation(saga)
                SerialSagaInvocation(row.intent, row.attempt, row.result, row.abandoned, it.boolean("conflicting_result_seen"))
            }
        }
    }

    /** Ingress must authenticate and bind evidence to the original participant and the whole [ref]. */
    suspend fun recordResult(ref: SagaInvocationRef, result: SagaStepResult): SagaResultDisposition =
        recordResult(ref, result, writerEpoch)

    /**
     * [routedEpoch] is trusted ingress authority, not part of the participant's invocation identity.
     * To accept late evidence after migration, route the original ref to the active destination epoch.
     */
    @OptIn(neton.core.annotations.InternalNetonApi::class)
    suspend fun recordResult(ref: SagaInvocationRef, result: SagaStepResult, routedEpoch: Long): SagaResultDisposition {
        boundary()
        if (routedEpoch != writerEpoch) return SagaResultDisposition.RETRY_AUTHORITY
        if (!serialKey(ref.invocationId)) return SagaResultDisposition.NOT_MATCHED
        return try {
            recordLocalResult(ref, result)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure !is DrainAuthorityChanged && !failure.isPostgresLockUnavailable()) throw failure
            SagaResultDisposition.RETRY_AUTHORITY
        }
    }

    private suspend fun recordLocalResult(ref: SagaInvocationRef, result: SagaStepResult): SagaResultDisposition {
        if (capacityEnabled) {
            // A shrinking drain needs neither a worker permit nor a continuation reservation.
            // Do not retain the capacity gate while holding the shared evidence fence.
            val settled = writeDb.evidenceTransaction {
                when (serialSagaResultAdmission(scope, writerEpoch, runtime = writeDb)) {
                    SerialSagaResultAdmission.EVIDENCE_ONLY -> settleDrainResult(ref, result)
                    SerialSagaResultAdmission.FENCED -> SagaResultDisposition.RETRY_AUTHORITY
                    SerialSagaResultAdmission.ACTIVE -> null
                }
            }
            if (settled != null) return settled
        }
        return writeDb.transaction {
            val admission = serialSagaResultAdmission(scope, writerEpoch, runtime = writeDb)
            if (admission == SerialSagaResultAdmission.FENCED) return@transaction SagaResultDisposition.RETRY_AUTHORITY
            if (admission == SerialSagaResultAdmission.EVIDENCE_ONLY) return@transaction (
                if (capacityEnabled) SagaResultDisposition.RETRY_AUTHORITY else settleDrainResult(ref, result))
            val saga = lock(ref.sagaId) ?: return@transaction SagaResultDisposition.NOT_MATCHED
            val invocation = findInvocation(saga, ref.invocationId, forUpdate = true)
                ?: return@transaction SagaResultDisposition.NOT_MATCHED
            if (invocation.intent.ref != ref) return@transaction SagaResultDisposition.NOT_MATCHED
            val disposition = applyResult(saga, invocation, result)
            // Authenticated ingress on the active writer may leave one bounded
            // diagnostic. A stale worker never enters this path.
            if (disposition == SagaResultDisposition.CONFLICT && !invocation.conflictSeen) {
                val archiveDomain = serialSagaArchiveScope(scope)
                val expected = serialDecisionProof(saga.id, mark = ref.invocationId, archiveDomain = archiveDomain)
                if (execute("""
                    UPDATE ns_serial_saga_intent SET conflicting_result_seen=true
                    WHERE saga_id=CAST(:id AS uuid) AND invocation_id=:inv AND NOT conflicting_result_seen
                """.trimIndent(), saga.args + ("inv" to ref.invocationId)) != 1L) throw SerialSagaWriterFenced()
                flushSagaWrites()
                if (serialDecisionProof(saga.id, archiveDomain = archiveDomain) != expected) throw SerialSagaWriterFenced()
            }
            disposition
        }
    }

    private class DrainAuthorityChanged : RuntimeException()

    private suspend fun DbContext.settleDrainResult(ref: SagaInvocationRef, result: SagaStepResult): SagaResultDisposition {
        // The shared gate excludes maintenance, not the evidence write's own triggers.
        // Bind the exact plan, predecessor and expired deadline without upgrading the lock.
        suspend fun fence() = fetchAll("""
            SELECT to_jsonb(c)::text AS binding FROM ns_serial_saga_cutover c
            WHERE $SERIAL_SCOPE AND phase='DRAINING' AND writer_epoch=:epoch AND drain_deadline<=clock_timestamp()
        """.trimIndent(), scopeArgs + ("epoch" to writerEpoch)).singleOrNull()?.string("binding")
        val original = fence() ?: return SagaResultDisposition.RETRY_AUTHORITY
        val saga = lock(ref.sagaId, skipLocked = true) ?: return SagaResultDisposition.RETRY_AUTHORITY
        val invocation = findInvocation(saga, ref.invocationId) ?: return SagaResultDisposition.NOT_MATCHED
        if (invocation.intent.ref != ref) return SagaResultDisposition.NOT_MATCHED
        val decision = recordDrainResult(saga, invocation, result)
        if (decision == SagaResultDisposition.RECORDED &&
            (fence() != original || serialSagaResultAdmission(scope, writerEpoch, writeDb) != SerialSagaResultAdmission.EVIDENCE_ONLY))
            throw DrainAuthorityChanged()
        return decision
    }

    private suspend fun DbContext.recordDrainResult(saga: Checkpoint, row: Invocation, result: SagaStepResult): SagaResultDisposition {
        if (row.result != null) return if (row.result == result) SagaResultDisposition.DUPLICATE else SagaResultDisposition.CONFLICT
        if (saga.current != row.intent.ref.invocationId || row.attempt == 0 || row.abandoned) return SagaResultDisposition.NOT_MATCHED
        if (saga.state == SerialSagaState.NEEDS_ATTENTION && saga.attention !in setOf("DEADLINE", "ATTEMPTS_EXHAUSTED"))
            return SagaResultDisposition.RETRY_AUTHORITY
        val body = boundedJson(SagaStepResult.serializer(), result) ?: return SagaResultDisposition.INVALID
        val action = action(definition(saga), row) ?: return SagaResultDisposition.DEFINITION_UNAVAILABLE
        if (result.schemaVersion != row.intent.resultSchemaVersion || planned { action.resultSchema.accepts(result.payload) } != true)
            return SagaResultDisposition.INVALID
        val stored = fetchAll("""
            SELECT jsonb_exists(to_jsonb(i),'drain_result_json') AS installed, to_jsonb(i)->>'drain_result_json' AS evidence
            FROM ns_serial_saga_intent i WHERE invocation_id=:inv AND attempt=:attempt FOR UPDATE SKIP LOCKED
        """.trimIndent(), row.args).singleOrNull() ?: return SagaResultDisposition.RETRY_AUTHORITY
        if (!stored.boolean("installed")) return SagaResultDisposition.RETRY_AUTHORITY
        stored.stringOrNull("evidence")?.let {
            return if (Json.decodeFromString<SagaStepResult>(it) == result) SagaResultDisposition.DUPLICATE else SagaResultDisposition.CONFLICT
        }
        check(execute("""
            UPDATE ns_serial_saga_intent SET drain_result_json=:evidence
            WHERE invocation_id=:inv AND attempt=:attempt AND drain_result_json IS NULL AND result_json IS NULL
        """.trimIndent(), row.args + ("evidence" to body)) == 1L)
        verifyDelivery(saga, row.copy(drainResult = result))
        return SagaResultDisposition.RECORDED
    }

    /** Poll from a host-owned worker. A fresh claim sends once; every subsequent claim only queries. */
    suspend fun runOne(transport: SagaStepTransport): SagaWorkerOutcome = runOne(transport) {}

    /** Notify only after the settlement transaction exits. Do not block in this observer. */
    suspend fun runOne(transport: SagaStepTransport,
        onDiscardedReply: (SagaDiscardedReplyReason) -> Unit): SagaWorkerOutcome =
        poll(transport, onDiscardedReply) ?: SagaWorkerOutcome.IDLE

    // A full worker pool is still IDLE to a manual tick. The lifecycle worker must
    // distinguish it from an empty queue, after the gate transaction has exited.
    @OptIn(neton.core.annotations.InternalNetonApi::class)
    private suspend fun poll(transport: SagaStepTransport,
        onDiscardedReply: (SagaDiscardedReplyReason) -> Unit, scan: ClaimScan = ClaimScan()): SagaWorkerOutcome? {
        currentCoroutineContext().ensureActive()
        boundary()
        val work = try {
            claimNext(scan)
        } catch (paused: SerialSagaPendingCapacityPaused) {
            // A blocked transition must not hide a first claim that releases a slot
            // or an already dispatched operation whose query can finish the Saga.
            claimNext(scan, recoverCapacity = true) ?: throw paused
        } ?: return SagaWorkerOutcome.IDLE
        if (work === Work.Paused) return null
        if (work is Work.Call) try {
            val intent = work.invocation.intent
            // The claim can wait in COMMIT. The persisted lease, not its original duration,
            // authorizes the transport; no database transaction is held during the call.
            val started = TimeSource.Monotonic.markNow()
            val transportState = transportState(work)
            val budget = (transportState?.long("millis") ?: 0L) - started.elapsedNow().inWholeMilliseconds
            val result = if (budget <= 0) null else withTimeoutOrNull(budget) {
                suspend fun exchange(): SagaStepResult? {
                    currentCoroutineContext().ensureActive()
                    return if (work.invocation.attempt == 1) transport.dispatch(intent) else transport.query(intent)
                }
                val state = checkNotNull(transportState)
                val traceId = state.stringOrNull("trace_id")
                val startSpan = state.stringOrNull("start_span_id")
                val local = durableDeliveryContext(traceId, startSpan)
                val parent = if (traceId == null) noDeliveryTrace else SagaDeliveryTrace(traceId, checkNotNull(startSpan))
                when {
                    local != null -> withContext(local + parent) { exchange() }
                    currentSagaDeliveryTrace() != null -> withContext(noDeliveryTrace) { exchange() }
                    else -> exchange()
                }
            }
            currentCoroutineContext().ensureActive()
            val discarded = try {
                writeDb.transaction {
                    if (serialSagaWriterAuthorized(scope, writerEpoch, runtime = writeDb, settling = true)) finish(work, result)
                    else {
                        work.permit?.let { releaseWithoutSettlement(work.saga, it) }
                        SagaDiscardedReplyReason.FENCED_WRITER.takeIf { result != null }
                    }
                }
            } catch (late: LateSettlement) {
                // Rollback restored the permit too. Only release this attempt's token.
                work.permit?.let { permit ->
                    writeDb.transaction { releaseWithoutSettlement(work.saga, permit) }
                }
                late.reason.takeIf { result != null }
            }
            if (discarded != null) {
                reportWorkerObservation { onDiscardedReply(discarded) }
            }
        } catch (cancelled: CancellationException) {
            work.permit?.let { releaseCancelledWorker(work.saga, it) }
            throw cancelled
        }
        return SagaWorkerOutcome.PROGRESSED
    }

    // The transport has unwound. Return only its physical slot, never shorten the
    // durable query-only lease or release a replacement worker's token.
    private suspend fun DbContext.releaseWithoutSettlement(saga: Checkpoint, permit: SerialSagaWorkerPermit) {
        limitSerialSagaWaits()
        requireSerialSagaLiveRestoreBoundary()
        val gate = checkNotNull(serialCapacityGate())
        // A callback may already have settled the invocation. Preserve its current state.
        val before = findInvocation(saga, permit.invocationId, forUpdate = true, includeDrain = true)
        val released = gate.releaseWorker(permit)
        flushSagaWrites()
        check(findInvocation(saga, permit.invocationId, includeDrain = true) == before) {
            "Serial Saga worker release changed delivery evidence"
        }
        if (released) check(fetchAll("""
            SELECT 1 FROM ns_serial_saga_worker_capacity WHERE scope=:pool AND invocation_id=:inv
        """.trimIndent(), mapOf("pool" to permit.scope, "inv" to permit.invocationId)).isEmpty()) {
            "Serial Saga worker slot was not released"
        }
    }

    private suspend fun releaseCancelledWorker(saga: Checkpoint, permit: SerialSagaWorkerPermit) = withContext(NonCancellable) {
        try {
            withTimeoutOrNull(1_000) {
                writeDb.transaction { releaseWithoutSettlement(saga, permit) }
            }
        } catch (_: Exception) {
            // Storage or the gate may already be unavailable. Lease expiry remains the fallback.
        }
    }

    // Per lifecycle worker, never durable authority. Keep the selected key only on rollback,
    // including a deferred failure at COMMIT. The pending-first fallback has its own order.
    private class ClaimScan {
        var normal: ClaimKey? = null
        var recovery: ClaimKey? = null
    }
    private data class ClaimKey(val due: Long, val invocation: String, val dispatched: Boolean)

    private suspend fun claimNext(scan: ClaimScan, recoverCapacity: Boolean = false): Work? {
        val work = writeDb.transaction {
            if (serialSagaWriterAuthorized(scope, writerEpoch, runtime = writeDb)) claim(scan, recoverCapacity) else null
        }
        if (recoverCapacity) scan.recovery = null else scan.normal = null
        return work
    }

    private suspend fun transportState(call: Work.Call): Row? = db.transaction {
        limitSerialSagaWaits()
        if (!serialSagaWriterAuthorized(scope, writerEpoch, runtime = writeDb)) return@transaction null
        val permit = call.permit
        val owned = if (permit == null) "" else
            "AND EXISTS (SELECT 1 FROM ns_serial_saga_worker_capacity WHERE $WORKER_BINDING)"
        fetchAll("""
            SELECT LEAST(i.lease_until_ms,i.deadline_ms)-floor(extract(epoch FROM clock_timestamp())*1000)::bigint AS millis,
                s.trace_id,s.start_span_id,i.*,to_jsonb(i)->>'drain_result_json' AS drain_result
            FROM ns_serial_saga_intent i JOIN ns_serial_saga s ON s.current_invocation=i.invocation_id
            JOIN ns_saga_start b ON b.saga_id=s.saga_id
            WHERE i.invocation_id=:inv AND i.attempt=:attempt AND i.lease_until_ms IS NOT NULL
              AND i.saga_id=s.saga_id AND s.saga_id=CAST(:id AS uuid) $owned $effects
              AND i.result_json IS NULL AND NOT i.abandoned AND s.state IN ('WAITING','COMPENSATING')
        """.trimIndent(), call.saga.args + (permit?.binding ?: call.invocation.args)).singleOrNull()?.takeIf {
            it.stringOrNull("trace_id") == call.saga.traceId && it.stringOrNull("start_span_id") == call.saga.startSpanId &&
                call.matches(it.invocation(call.saga, writerEpoch != 0L))
        }
    }

    /** Run in an application-owned lifecycle. Cancel and join before closing the transport or database.
     * PostgreSQL remains the scheduler: a restart does not reset due times or authorize a second dispatch.
     * [onWorkerFailure] must be non-blocking and should record only safe diagnostics.
     */
    suspend fun runWorker(transport: SagaStepTransport, pollMillis: Long = 50,
        onWorkerFailure: () -> Unit = {}) = runWorker(transport, pollMillis, onWorkerFailure, onWorkerFailure)

    /** Report physical storage pauses separately from ordinary worker failures. */
    suspend fun runWorker(transport: SagaStepTransport, pollMillis: Long = 50,
        onStoragePaused: () -> Unit, onWorkerFailure: () -> Unit) =
        runWorker(transport, pollMillis, onStoragePaused, onWorkerFailure) {}

    suspend fun runWorker(transport: SagaStepTransport, pollMillis: Long = 50,
        onStoragePaused: () -> Unit, onWorkerFailure: () -> Unit,
        onDiscardedReply: (SagaDiscardedReplyReason) -> Unit) {
        boundary()
        require(pollMillis in 10..5_000)
        var backoff = pollMillis
        val scan = ClaimScan()
        while (true) {
            var storagePaused = false
            val outcome = try {
                poll(transport, onDiscardedReply, scan)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                storagePaused = failure is DurableStoragePaused
                null
            }
            if (outcome == null) {
                currentCoroutineContext().ensureActive()
                reportWorkerObservation { if (storagePaused) onStoragePaused() else onWorkerFailure() }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(5_000L)
                continue
            }
            backoff = pollMillis
            if (outcome == SagaWorkerOutcome.IDLE) delay(pollMillis) else yield()
        }
    }

    private inline fun reportWorkerObservation(observe: () -> Unit) {
        try {
            observe()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Observation cannot change the durable schedule.
        }
    }

    suspend fun cancel(commandScope: String, command: SagaCancelCommand, actor: String,
        authorize: suspend () -> Boolean): CommandReceipt {
        var expected: String? = null
        val writer = cancellation(commandScope, command, write = true) {
            if (expected != null && serialDecisionProof(command.sagaId, cancellation = true) != expected)
                throw SerialSagaWriterFenced()
        }
        return writer.cancel(command, actor, authorize) decide@{
            val saga = lock(it.sagaId)
            if (saga == null || saga.revision != it.expectedVersion || saga.state != SerialSagaState.WAITING ||
                saga.stop != null) return@decide CommandDecision.CONFLICT
            val pending = invocation(saga, checkNotNull(saga.current))
            stopForward(saga, pending, "CANCELLED", now())
            bindSerialCancellation(saga.id, serialSagaCommandScope(scope, "cancel", commandScope), actor, command.commandId)
            expected = serialDecisionProof(saga.id, cancellation = true)
            CommandDecision.APPLIED
        }
    }

    suspend fun findCancel(commandScope: String, command: SagaCancelCommand, actor: String,
        authorize: suspend () -> Boolean): CommandReceipt? =
        cancellation(commandScope, command).findCancel(command, actor, authorize)

    /** Recover only from trusted terminal evidence for the original uncertain invocation. The host
     * verifies that evidence before calling; [authorize] checks both operator and evidence access.
     * This command does not enqueue a resend, extend the deadline or manually overwrite a result.
     */
    suspend fun recoverWithEvidence(commandScope: String, command: SerialSagaRecoveryCommand, actor: String,
        authorize: suspend () -> Boolean): CommandReceipt {
        val (scope, fingerprint) = recoveryBinding(commandScope, command, actor, authorize)
        var expected: String? = null
        val writer = SerialSagaWriterDb(writeDb, this.scope, writerEpoch, scope, SerialCommandKind.RECOVERY,
            commandSagaId = command.ref.sagaId, verifyBeforeCommit = {
            val receipt = checkNotNull(it)
            verifyRecoveryReceipt(this@SerialSagaRuntime.scope, receipt, fingerprint, effects)
            if (expected != null && serialDecisionProof(command.ref.sagaId, receipt = receipt.receiptId) != expected)
                throw SerialSagaWriterFenced()
        })
        return DurableCommands(writer, scope)
            .execute(actor, command.commandId, fingerprint, authorize) decide@{
            val saga = lock(command.ref.sagaId) ?: return@decide CommandDecision.CONFLICT
            if (!authorize()) throw CommandDenied()
            if (saga.state != SerialSagaState.NEEDS_ATTENTION || saga.revision != command.expectedRevision ||
                saga.current != command.ref.invocationId) return@decide CommandDecision.CONFLICT
            val row = invocation(saga, command.ref.invocationId)
            if (row.intent.ref != command.ref || action(definition(saga), row) == null) return@decide CommandDecision.CONFLICT
            if (applyResult(saga, row, command.result, managed = true) != SagaResultDisposition.APPLIED)
                return@decide CommandDecision.CONFLICT
            expected = serialDecisionProof(saga.id)
            check(execute("""
                INSERT INTO ns_serial_saga_recovery_evidence(receipt_id,saga_id,invocation_id,expected_revision,evidence_id)
                SELECT receipt_id,CAST(:saga AS uuid),:invocation,:revision,:evidence FROM nd_management_command
                WHERE scope=:scope AND actor=:actor AND command_id=:id
            """.trimIndent(), mapOf("saga" to saga.id, "invocation" to command.ref.invocationId,
                "revision" to command.expectedRevision, "evidence" to command.evidenceId, "scope" to scope,
                "actor" to actor, "id" to command.commandId)) == 1L)
            CommandDecision.APPLIED
        }
    }

    suspend fun findEvidenceRecovery(commandScope: String, command: SerialSagaRecoveryCommand, actor: String,
        authorize: suspend () -> Boolean): CommandReceipt? {
        val (scope, fingerprint) = recoveryBinding(commandScope, command, actor, authorize)
        val reader = SerialSagaWriterDb(db, this.scope, writerEpoch, kind = SerialCommandKind.RECOVERY,
            receiptRead = true, runtime = writeDb,
            verifyBeforeCommit = {
                if (it != null) verifyRecoveryReceipt(this@SerialSagaRuntime.scope, it, fingerprint, effects)
            })
        return DurableCommands(reader, scope)
            .lookup(actor, command.commandId, fingerprint, authorize)
    }

    private suspend fun recoveryBinding(commandScope: String, command: SerialSagaRecoveryCommand, actor: String,
        authorize: suspend () -> Boolean): Pair<String, String> {
        boundary()
        require(listOf(commandScope, command.commandId, command.evidenceId, actor).all(::serialKey) &&
            serialKey(command.ref.sagaId) && serialKey(command.ref.stepId) && serialKey(command.ref.invocationId) &&
            command.ref.flowVersion > 0 && command.expectedRevision >= 0)
        if (!authorize()) throw CommandDenied()
        requireNotNull(boundedJson(SagaStepResult.serializer(), command.result)) { "Oversized recovery evidence" }
        return db.serialSagaCommandScope(scope, "recovery", commandScope) to db.serialSagaDigest(command.digestInput())
    }

    private suspend fun cancellation(commandScope: String, command: SagaCancelCommand, write: Boolean = false,
        verify: suspend DbContext.() -> Unit = {}): SagaCancellation {
        boundary()
        require(serialKey(commandScope))
        val binding = db.serialSagaCommandScope(scope, "cancel", commandScope)
        return SagaCancellation(SerialSagaWriterDb(if (write) writeDb else db, scope, writerEpoch,
            if (write) binding else null, SerialCommandKind.CANCEL, receiptRead = !write, runtime = writeDb,
            commandSagaId = command.sagaId, verifyBeforeCommit = { receipt ->
                if (receipt?.decision == CommandDecision.APPLIED) {
                    verify()
                    if (!serialCancellationIntact(scope, receipt.receiptId, effects, command.sagaId))
                        throw SerialSagaWriterFenced()
                    if (fetchAll("""
                        SELECT 1 FROM ns_serial_saga s JOIN ns_saga_start b USING(saga_id)
                        WHERE $SCOPE AND s.saga_id=CAST(:id AS uuid) AND s.stop_reason='CANCELLED'
                          AND s.revision > :version $effects
                    """.trimIndent(), scopeArgs + mapOf("id" to command.sagaId, "version" to command.expectedVersion))
                        .size != 1) throw SerialSagaWriterFenced()
                }
            }), binding)
    }

    private suspend fun DbContext.claim(scan: ClaimScan, recoverCapacity: Boolean): Work? {
        val capacity = serialCapacityGate()
        val lanes = capacity?.availableWorkerLanes()
        val recordedEvidence = "i.attempt>0 AND to_jsonb(i)->>'drain_result_json' IS NOT NULL"
        val evidenceEligible = if (writerEpoch == 0L) "" else "OR ($recordedEvidence)"
        val attentionEligible = if (writerEpoch == 0L) "" else """
            OR (s.state='NEEDS_ATTENTION' AND s.attention_reason IN ('DEADLINE','ATTEMPTS_EXHAUSTED') AND $recordedEvidence)
        """.trimIndent()
        val eligibility = if (lanes == null) "" else """
            AND (i.deadline_ms <= floor(extract(epoch FROM statement_timestamp())*1000)::bigint OR i.attempt >= i.attempt_limit
                 OR CASE WHEN i.direction='COMPENSATION' THEN :compensationLane
                         WHEN i.attempt=0 AND i.ordinal=0 THEN :normalLane ELSE :resultLane END $evidenceEligible)
        """.trimIndent()
        // Never retry the same capacity-blocked expiry or staged evidence in this fallback.
        val recoveryFilter = if (!recoverCapacity) "" else """
            AND i.deadline_ms > floor(extract(epoch FROM statement_timestamp())*1000)::bigint
            AND NOT ($recordedEvidence)
        """.trimIndent()
        val pendingFirst = if (recoverCapacity) "(i.attempt<>0)," else ""
        val after = if (recoverCapacity) scan.recovery else scan.normal
        val prefix = if (recoverCapacity) ":dispatched," else ""
        val resume = if (after == null) "" else
            "AND (${pendingFirst}i.due_ms,i.invocation_id) > (${prefix}:afterDue,:afterId)"
        val args = if (lanes == null) scopeArgs else scopeArgs + mapOf(
            "resultLane" to (RecoveryQueueLane.RESULT in lanes), "normalLane" to (RecoveryQueueLane.NORMAL in lanes),
            "compensationLane" to (RecoveryQueueLane.COMPENSATION in lanes),
        )
        val due = """
            JOIN ns_serial_saga_intent i ON i.invocation_id=s.current_invocation
            WHERE $SCOPE AND (s.state IN ('WAITING','COMPENSATING') $attentionEligible)
              AND i.result_json IS NULL AND NOT i.abandoned
              AND i.due_ms <= floor(extract(epoch FROM statement_timestamp())*1000)::bigint
              AND (i.lease_until_ms IS NULL OR i.lease_until_ms <= floor(extract(epoch FROM statement_timestamp())*1000)::bigint)
              $recoveryFilter
        """.trimIndent()
        val selectionArgs = if (after == null) args else args +
            mapOf("afterDue" to after.due, "afterId" to after.invocation) +
            (if (recoverCapacity) mapOf("dispatched" to after.dispatched) else emptyMap())
        val saga = fetchAll("""
            $checkpointProjection,i.due_ms AS claim_due,i.invocation_id AS claim_id,i.attempt<>0 AS dispatched
            $checkpointFrom
            $due
              $eligibility
              $resume
            ORDER BY $pendingFirst i.due_ms,i.invocation_id
            LIMIT 1 FOR UPDATE OF s SKIP LOCKED
        """.trimIndent(), selectionArgs).singleOrNull()?.let { row ->
            val key = ClaimKey(row.long("claim_due"), row.string("claim_id"), row.boolean("dispatched"))
            if (recoverCapacity) scan.recovery = key else scan.normal = key
            row.checkpoint()
        }
        if (saga == null) {
            // Expiry and staged evidence above need no worker. Only report actual
            // due transport work, not a protected lane, a leased row or an empty scope.
            if (!recoverCapacity && lanes?.isEmpty() == true && fetchAll("""
                SELECT 1 FROM ns_serial_saga s JOIN ns_saga_start b USING(saga_id)
                $due
                  AND i.attempt<i.attempt_limit
                  AND i.deadline_ms>floor(extract(epoch FROM statement_timestamp())*1000)::bigint
                  AND NOT ($recordedEvidence)
                LIMIT 1
            """.trimIndent(), scopeArgs).isNotEmpty()) return Work.Paused
            return null
        }
        requireUnsealed(saga)
        val pending = invocation(saga, checkNotNull(saga.current))
        val time = now()
        if (time < pending.due || (pending.leaseUntil ?: 0) > time) return null
        if (recoverCapacity && time >= pending.intent.deadlineEpochMillis) return null
        pending.drainResult?.let {
            val applied = applyResult(saga, pending, it)
            check(applied == SagaResultDisposition.APPLIED || applied == SagaResultDisposition.DEFINITION_UNAVAILABLE)
            return Work.Advanced
        }
        if (saga.state == SerialSagaState.NEEDS_ATTENTION) return null
        val forward = pending.intent.ref.direction == SagaStepDirection.FORWARD
        if (action(definition(saga), pending) == null) {
            if (pending.attempt == 0) releasePending(pending)
            attention(saga, "MISSING_DEFINITION", if (forward) saga.stop ?: "MISSING_DEFINITION" else saga.stop)
            return Work.Advanced
        }
        if (time >= pending.intent.deadlineEpochMillis || pending.attempt >= pending.limit) {
            val reason = if (time >= pending.intent.deadlineEpochMillis) "DEADLINE" else "ATTEMPTS_EXHAUSTED"
            if (forward && pending.attempt == 0) stopForward(saga, pending, reason, time)
            else {
                if (pending.attempt == 0) releasePending(pending)
                attention(saga, reason, if (forward) saga.stop ?: reason else saga.stop)
            }
            return Work.Advanced
        }
        val lease = minOf(time + pending.leaseMillis, pending.intent.deadlineEpochMillis)
        val lane = initialLane(pending.intent, pending.ordinal)
        // Lost replies must not move a compensation out of its reserved worker lane.
        val workerLane = if (lane == RecoveryQueueLane.NORMAL && pending.attempt > 0) RecoveryQueueLane.RESULT else lane
        val permit = if (capacity == null) null else capacity.tryAcquireWorker(pending.intent.ref.invocationId,
            pending.attempt + 1, workerLane, lease) ?: return null
        if (pending.attempt == 0) releasePending(pending)
        check(execute("""
            UPDATE ns_serial_saga_intent SET attempt=attempt+1,lease_until_ms=:lease,due_ms=:lease
            WHERE invocation_id=:inv AND attempt=:attempt AND result_json IS NULL AND NOT abandoned
        """.trimIndent(), pending.args + ("lease" to lease)) == 1L)
        val claimed = pending.copy(attempt = pending.attempt + 1, leaseUntil = lease, due = lease)
        verifyDelivery(saga, claimed, permit)
        check(serialSagaWriterAuthorized(scope, writerEpoch, runtime = writeDb)) {
            "Serial Saga writer changed before commit"
        }
        return Work.Call(saga, claimed, permit)
    }

    // Re-read after all claim, retry or evidence writes. A successful row count
    // alone does not establish that a lost reply remains query-only.
    private suspend fun DbContext.verifyDelivery(saga: Checkpoint, expected: Invocation,
        permit: SerialSagaWorkerPermit? = null) {
        val ownership = when {
            permit != null -> "AND EXISTS (SELECT 1 FROM ns_serial_saga_worker_capacity WHERE $WORKER_BINDING)"
            serialCapacityGate() != null -> """
                AND NOT EXISTS (SELECT 1 FROM ns_serial_saga_worker_capacity WHERE scope=:pool AND invocation_id=:inv)
            """
            else -> ""
        }
        val released = if (serialCapacityGate() == null) "" else """
            AND NOT EXISTS (SELECT 1 FROM ns_serial_saga_pending_capacity WHERE scope=:pool AND invocation_id=:inv)
        """
        val args = scopeArgs + saga.args + expected.args + (permit?.binding
            ?: if (serialCapacityGate() != null) mapOf("pool" to writeDb.poolKey) else emptyMap())
        flushSagaWrites()
        val stored = fetchAll("""
            SELECT c.*,i.*,to_jsonb(i)->>'drain_result_json' AS drain_result
            FROM ($checkpointSql WHERE $SCOPE AND s.saga_id=CAST(:id AS uuid)) c
            JOIN ns_serial_saga_intent i ON i.invocation_id=c.current_invocation
            WHERE i.saga_id=CAST(:id AS uuid) AND i.invocation_id=:inv AND i.attempt=:attempt
              $ownership $released
        """.trimIndent(), args).singleOrNull()
        check(stored != null && stored.checkpoint() == saga && stored.invocation(saga, includeDrain = true) == expected) {
            "Serial Saga delivery binding changed before commit"
        }
    }

    private class LateSettlement(val reason: SagaDiscardedReplyReason) : RuntimeException()

    private suspend fun DbContext.finish(call: Work.Call, result: SagaStepResult?): SagaDiscardedReplyReason? {
        val ref = call.invocation.intent.ref
        val stale = SagaDiscardedReplyReason.STALE_CLAIM.takeIf { result != null }
        call.permit?.let { if (!checkNotNull(serialCapacityGate()).releaseWorker(it)) return stale }
        val saga = lock(ref.sagaId) ?: return stale
        val current = checkNotNull(findInvocation(saga, ref.invocationId, forUpdate = true))
        // The writer fence stabilizes the phase, not the clock. Either row lock may
        // have waited past the drain cutoff even though the worker lease is live.
        if (!serialSagaWriterAuthorized(scope, writerEpoch, runtime = writeDb, settling = true))
            return SagaDiscardedReplyReason.FENCED_WRITER.takeIf { result != null }
        val time = now()
        if (saga.current != ref.invocationId || !call.matches(current) ||
            saga.traceId != call.saga.traceId || saga.startSpanId != call.saga.startSpanId ||
            (current.leaseUntil ?: 0) <= time || saga.state == SerialSagaState.NEEDS_ATTENTION)
            return stale
        val applied = result?.let { applyResult(saga, current, it) }
        if (applied != SagaResultDisposition.APPLIED && applied != SagaResultDisposition.DEFINITION_UNAVAILABLE) {
            val due = minOf(time + current.retryMillis, current.intent.deadlineEpochMillis)
            check(execute("""
                UPDATE ns_serial_saga_intent SET lease_until_ms=NULL,due_ms=:due
                WHERE invocation_id=:inv AND attempt=:attempt
            """.trimIndent(), current.args + ("due" to due)) == 1L)
            verifyDelivery(saga, current.copy(leaseUntil = null, due = due))
        }
        // Deferred writes can also wait past the grant after both row locks were acquired.
        flushSagaWrites()
        currentCoroutineContext().ensureActive()
        if (!serialSagaWriterAuthorized(scope, writerEpoch, runtime = writeDb, settling = true))
            throw LateSettlement(SagaDiscardedReplyReason.FENCED_WRITER)
        if (now() >= checkNotNull(current.leaseUntil)) throw LateSettlement(SagaDiscardedReplyReason.STALE_CLAIM)
        return null
    }

    private suspend fun DbContext.applyResult(saga: Checkpoint, row: Invocation, result: SagaStepResult,
        managed: Boolean = false): SagaResultDisposition {
        val body = boundedJson(SagaStepResult.serializer(), result) ?: return SagaResultDisposition.INVALID
        if (row.result != null) return if (row.result == result) SagaResultDisposition.DUPLICATE else SagaResultDisposition.CONFLICT
        if (saga.current != row.intent.ref.invocationId || row.attempt == 0 || row.abandoned)
            return SagaResultDisposition.NOT_MATCHED
        val recorded = row.drainResult
        if (recorded != null && recorded != result) return SagaResultDisposition.CONFLICT
        val definition = definition(saga)
        val forward = row.intent.ref.direction == SagaStepDirection.FORWARD
        val action = action(definition, row)
        if (definition == null || action == null) {
            if (saga.attention != "MISSING_DEFINITION")
                attention(saga, "MISSING_DEFINITION", if (forward) saga.stop ?: "MISSING_DEFINITION" else saga.stop)
            return SagaResultDisposition.DEFINITION_UNAVAILABLE
        }
        if (result.schemaVersion != row.intent.resultSchemaVersion ||
            planned { action.resultSchema.accepts(result.payload) } != true)
            return SagaResultDisposition.INVALID

        val clearEvidence = if (recorded == null) "" else ",drain_result_json=NULL"
        check(execute("""
            UPDATE ns_serial_saga_intent SET result_json=:result,succeeded=:success,lease_until_ms=NULL $clearEvidence
            WHERE invocation_id=:inv AND attempt=:attempt AND result_json IS NULL
        """.trimIndent(), row.args + mapOf("result" to body, "success" to result.succeeded)) == 1L)

        // A result write can block across the replay deadline. Flush before choosing
        // the next step so later triggers also run before checkpoint and grant checks.
        // Managed recovery must first complete its V077 command/audit pair; its
        // transaction owner flushes and verifies the whole decision instead.
        if (!managed) flushSagaWrites()
        val time = now()
        val stop = saga.stop ?: when {
            !forward -> null
            time >= row.intent.deadlineEpochMillis -> "DEADLINE"
            !result.succeeded -> "FORWARD_FAILED"
            else -> null
        }
        when {
            !forward && !result.succeeded -> attention(saga, "COMPENSATION_FAILED", stop)
            !forward || stop != null -> unwind(saga.copy(stop = stop), definition, time)
            row.ordinal == definition.ordered.lastIndex -> save(saga, SerialSagaState.SUCCEEDED, null)
            else -> advance(saga, definition, row.ordinal + 1, SagaStepDirection.FORWARD, time)
        }
        // A successor or checkpoint write may have changed the result after its UPDATE.
        val settled = fetchAll("""
            SELECT $INTENT_COLUMNS,succeeded,to_jsonb(i)->>'drain_result_json' AS drain_result
            FROM ns_serial_saga_intent i WHERE saga_id=CAST(:id AS uuid) AND invocation_id=:inv
        """.trimIndent(), saga.args + ("inv" to row.intent.ref.invocationId)).single()
        check(settled.boolean("succeeded") == result.succeeded &&
            settled.invocation(saga, includeDrain = true) == row.copy(result = result, leaseUntil = null, drainResult = null)) {
            "Serial Saga settled result changed before commit"
        }
        return SagaResultDisposition.APPLIED
    }

    private fun action(definition: SerialSagaDefinition?, row: Invocation): SerialSagaAction? {
        val step = definition?.ordered?.getOrNull(row.ordinal) ?: return null
        val intent = row.intent
        if (step.id != intent.ref.stepId) return null
        val action = if (intent.ref.direction == SagaStepDirection.FORWARD) {
            if (intent.compensation != step.compensation?.contract()) return null
            step.forward
        } else step.compensation ?: return null
        return action.takeIf {
            intent.participant == it.participant && intent.operation == it.operation &&
                intent.inputSchemaVersion == it.inputSchema.version && intent.resultSchemaVersion == it.resultSchema.version &&
                row.limit == it.policy.maxAttempts && row.retryMillis == it.policy.retryMillis &&
                row.leaseMillis == it.policy.leaseMillis
        }
    }

    private suspend fun DbContext.stopForward(saga: Checkpoint, row: Invocation, reason: String, time: Long) {
        check(row.intent.ref.direction == SagaStepDirection.FORWARD)
        if (row.attempt != 0) {
            save(saga.copy(stop = reason), SerialSagaState.WAITING, saga.current)
            return
        }
        releasePending(row)
        check(execute("""
            UPDATE ns_serial_saga_intent SET abandoned=true
            WHERE invocation_id=:inv AND attempt=:attempt AND result_json IS NULL
        """.trimIndent(), row.args) == 1L)
        val stopped = saga.copy(stop = reason, current = null)
        definition(saga)?.let { unwind(stopped, it, time) }
            ?: attention(stopped, "MISSING_DEFINITION", reason)
    }

    private suspend fun DbContext.unwind(saga: Checkpoint, definition: SerialSagaDefinition, time: Long) {
        val pending = fetchAll("""
            SELECT f.ordinal,f.step_id,f.compensation_contract FROM ns_serial_saga_intent f
            WHERE f.saga_id=CAST(:id AS uuid) AND f.direction='FORWARD' AND f.succeeded
                AND NOT EXISTS (SELECT 1 FROM ns_serial_saga_intent c WHERE c.saga_id=f.saga_id
                    AND c.ordinal=f.ordinal AND c.direction='COMPENSATION' AND c.succeeded)
            ORDER BY f.ordinal DESC LIMIT 1
        """.trimIndent(), saga.args).singleOrNull()
        if (pending == null) {
            save(saga, SerialSagaState.COMPENSATED, null)
            return
        }
        val ordinal = pending.int("ordinal")
        val contract = pending.compensation()
        val step = definition.ordered.getOrNull(ordinal)
        when {
            step == null || step.id != pending.string("step_id") || step.compensation?.contract() != contract ->
                attention(saga, "MISSING_DEFINITION", saga.stop, null)
            contract == null -> attention(saga, "IRREVERSIBLE_STEP", saga.stop, null)
            else -> advance(saga, definition, ordinal, SagaStepDirection.COMPENSATION, time)
        }
    }

    private suspend fun DbContext.advance(saga: Checkpoint, definition: SerialSagaDefinition, ordinal: Int,
        direction: SagaStepDirection, time: Long) {
        val facts = fetchAll("""
            $INTENT WHERE saga_id=CAST(:id AS uuid) AND direction='FORWARD' AND succeeded ORDER BY ordinal
        """.trimIndent(), saga.args).map {
            val done = it.invocation(saga)
            SagaForwardFact(done.intent.ref, done.intent.payload, checkNotNull(done.result).payload)
        }
        val next = planned { prepare(saga, definition, ordinal, direction, facts, time) }
        if (next == null) {
            attention(saga, "PLANNING_FAILED", saga.stop, null)
            return
        }
        val step = definition.ordered[ordinal]
        val policy = if (direction == SagaStepDirection.FORWARD) step.forward.policy else checkNotNull(step.compensation).policy
        insert(next, policy, ordinal)
        save(saga, if (direction == SagaStepDirection.FORWARD) SerialSagaState.WAITING
            else SerialSagaState.COMPENSATING, next.ref.invocationId)
        verifyPending(saga, next, policy, ordinal)
    }

    private suspend fun DbContext.verifyPending(saga: Checkpoint, intent: SagaStepIntent, policy: SagaStepPolicy, ordinal: Int) {
        val expected = Invocation(intent, ordinal, 0, policy.maxAttempts, intent.deadlineEpochMillis - policy.timeoutMillis,
            policy.retryMillis, policy.leaseMillis, null, false, null, null)
        val row = fetchAll("""
            SELECT $INTENT_COLUMNS,to_jsonb(i)->>'drain_result_json' AS drain_result
            FROM ns_serial_saga_intent i WHERE saga_id=CAST(:id AS uuid) AND
                (:initial OR invocation_id=:inv)
        """.trimIndent(), saga.args + mapOf("initial" to (initialLane(intent, ordinal) == RecoveryQueueLane.NORMAL),
            "inv" to intent.ref.invocationId)).single()
        check(!row.boolean("conflicting_result_seen") && row.invocation(saga, includeDrain = true) == expected) {
            "Serial Saga pending intent changed before commit"
        }
        if (capacityEnabled) check(checkNotNull(serialCapacityGate()).pendingLane(intent.ref.invocationId) ==
            initialLane(intent, ordinal)) { "Serial Saga pending reservation changed before commit" }
    }

    private fun prepare(saga: Checkpoint, definition: SerialSagaDefinition, ordinal: Int,
        direction: SagaStepDirection, facts: List<SagaForwardFact>, now: Long): SagaStepIntent {
        val step = definition.ordered[ordinal]
        val action = if (direction == SagaStepDirection.FORWARD) step.forward else checkNotNull(step.compensation)
        val ref = SagaInvocationRef(saga.id, saga.version, step.id, direction, "${saga.id}:$ordinal:${direction.name}")
        val payload = action.payload(SagaStepFacts(saga.input, facts))
        require(action.inputSchema.accepts(payload)) { "Saga action input schema rejected payload" }
        jsonText(payload)
        return SagaStepIntent(ref, action.participant, action.operation, action.inputSchema.version,
            action.resultSchema.version, payload, now + action.policy.timeoutMillis,
            if (direction == SagaStepDirection.FORWARD) step.compensation?.contract() else null)
    }

    private suspend fun DbContext.insert(intent: SagaStepIntent, policy: SagaStepPolicy, ordinal: Int) {
        serialCapacityGate()?.reservePending(intent.ref.invocationId, initialLane(intent, ordinal))
        check(execute("""
            INSERT INTO ns_serial_saga_intent(invocation_id,saga_id,ordinal,step_id,direction,participant,operation,
                input_schema,result_schema,payload_json,compensation_contract,deadline_ms,due_ms,attempt_limit,retry_ms,lease_ms)
            VALUES (:inv,CAST(:id AS uuid),:ordinal,:step,:direction,:peer,:operation,:inputSchema,:resultSchema,
                :payload,CAST(:compensation AS text),:deadline,:due,:limit,:retry,:lease)
        """.trimIndent(), mapOf(
            "inv" to intent.ref.invocationId, "id" to intent.ref.sagaId, "ordinal" to ordinal,
            "step" to intent.ref.stepId, "direction" to intent.ref.direction.name, "peer" to intent.participant,
            "operation" to intent.operation, "inputSchema" to intent.inputSchemaVersion,
            "resultSchema" to intent.resultSchemaVersion, "payload" to intent.payload.toString(),
            "compensation" to intent.compensation?.let { Json.encodeToString(it) },
            "deadline" to intent.deadlineEpochMillis, "due" to (intent.deadlineEpochMillis - policy.timeoutMillis),
            "limit" to policy.maxAttempts, "retry" to policy.retryMillis, "lease" to policy.leaseMillis,
        )) == 1L)
    }

    // Match claim's SQL filter: only a Saga's first forward action is new work.
    private fun initialLane(intent: SagaStepIntent, ordinal: Int): RecoveryQueueLane = when {
        intent.ref.direction == SagaStepDirection.COMPENSATION -> RecoveryQueueLane.COMPENSATION
        ordinal == 0 -> RecoveryQueueLane.NORMAL
        else -> RecoveryQueueLane.RESULT
    }

    private suspend fun DbContext.releasePending(row: Invocation) {
        serialCapacityGate()?.let {
            check(it.releasePending(row.intent.ref.invocationId, initialLane(row.intent, row.ordinal))) {
                "Missing or mismatched Saga pending reservation"
            }
        }
    }

    private suspend fun DbContext.attention(saga: Checkpoint, reason: String, stop: String?, current: String? = saga.current) =
        save(saga.copy(stop = stop), SerialSagaState.NEEDS_ATTENTION, current, reason)

    // V014 preserves an existing terminal_at on conflict. An active checkpoint must
    // never inherit a retention clock started before the last effect settled.
    private suspend fun DbContext.requireUnsealed(saga: Checkpoint) {
        if (serialRetentionInstalled() && fetchAll("""
            SELECT 1 FROM ns_serial_saga_retention WHERE saga_id=CAST(:id AS uuid)
        """.trimIndent(), saga.args).isNotEmpty()) throw SerialSagaWriterFenced()
    }

    private suspend fun DbContext.save(saga: Checkpoint, state: SerialSagaState, current: String?, attention: String? = null) {
        if (state == SerialSagaState.SUCCEEDED || state == SerialSagaState.COMPENSATED) requireUnsealed(saga)
        check(execute("""
            UPDATE ns_serial_saga SET revision=revision+1,state=:state,
                current_invocation=CAST(:current AS text),stop_reason=CAST(:stop AS text),
                attention_reason=CAST(:attention AS text)
            WHERE saga_id=CAST(:id AS uuid) AND revision=:revision
        """.trimIndent(), saga.args + mapOf("revision" to saga.revision, "state" to state.name, "current" to current,
            "stop" to saga.stop, "attention" to attention)) == 1L)
        check(lock(saga.id) == saga.copy(revision = saga.revision + 1, state = state, current = current, attention = attention)) {
            "Serial Saga checkpoint changed before commit"
        }
    }

    private suspend fun DbContext.lock(id: String, skipLocked: Boolean = false): Checkpoint? {
        if (id.length != 32 || id.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val policy = if (skipLocked) " SKIP LOCKED" else ""
        val args = scopeArgs + ("id" to id)
        val saga = fetchAll("$checkpointSql WHERE $SCOPE AND s.saga_id=CAST(:id AS uuid) FOR UPDATE OF s$policy",
            args).singleOrNull()?.checkpoint() ?: return null
        if (saga.state == SerialSagaState.SUCCEEDED || saga.state == SerialSagaState.COMPENSATED) {
            if (fetchAll("""
                SELECT 1 FROM ns_serial_saga s JOIN ns_saga_start b USING(saga_id)
                WHERE $SCOPE AND s.saga_id=CAST(:id AS uuid) AND (${serialInputIntact(serialRetentionInstalled())})
            """.trimIndent(), args).isEmpty()) throw SerialSagaWriterFenced()
        }
        return saga
    }

    private suspend fun DbContext.findInvocation(saga: Checkpoint, id: String, forUpdate: Boolean = false,
        includeDrain: Boolean = writerEpoch != 0L): Invocation? {
        val drainColumn = if (includeDrain) ",to_jsonb(i)->>'drain_result_json' AS drain_result" else ""
        val lock = if (forUpdate) " FOR UPDATE" else ""
        return fetchAll("SELECT $INTENT_COLUMNS $drainColumn FROM ns_serial_saga_intent i WHERE saga_id=CAST(:id AS uuid) AND invocation_id=:inv$lock",
            saga.args + ("inv" to id)).singleOrNull()?.invocation(saga, includeDrain)
    }

    private suspend fun DbContext.invocation(saga: Checkpoint, id: String): Invocation =
        checkNotNull(findInvocation(saga, id))

    private fun Row.checkpoint(): Checkpoint {
        if (!boolean("business_ready")) throw SerialSagaWriterFenced()
        return Checkpoint(string("id"), string("flow_name"), int("flow_version"), int("revision"),
        SerialSagaState.valueOf(string("state")), stringOrNull("current_invocation"), stringOrNull("stop_reason"),
        stringOrNull("attention_reason"), Json.parseToJsonElement(string("input_json")),
        stringOrNull("trace_id"), stringOrNull("start_span_id"))
    }

    private fun Row.intent(id: String, version: Int): SagaStepIntent {
        val ref = SagaInvocationRef(id, version, string("step_id"),
            SagaStepDirection.valueOf(string("direction")), string("invocation_id"))
        return SagaStepIntent(ref, string("participant"), string("operation"), int("input_schema"),
            int("result_schema"), Json.parseToJsonElement(string("payload_json")), long("deadline_ms"), compensation())
    }

    private fun Row.invocation(saga: Checkpoint, includeDrain: Boolean = false): Invocation {
        return Invocation(
            intent(saga.id, saga.version),
            int("ordinal"), int("attempt"), int("attempt_limit"), long("due_ms"), int("retry_ms"),
            int("lease_ms"), longOrNull("lease_until_ms"), boolean("abandoned"),
            stringOrNull("result_json")?.let { Json.decodeFromString<SagaStepResult>(it) },
            if (includeDrain) stringOrNull("drain_result")?.let { Json.decodeFromString<SagaStepResult>(it) } else null,
            boolean("conflicting_result_seen"),
        )
    }

    private fun Row.compensation(): SagaCompensationContract? =
        stringOrNull("compensation_contract")?.let { Json.decodeFromString<SagaCompensationContract>(it) }

    private fun SerialSagaAction.contract() =
        SagaCompensationContract(participant, operation, inputSchema.version, resultSchema.version, policy)

    private suspend fun DbContext.now(): Long = fetchAll("SELECT $CLOCK AS now_ms").single().long("now_ms")
    private fun definition(saga: Checkpoint) = definitions[saga.flow to saga.version]
    private suspend fun boundary() = db.requireStandaloneSaga()

    private data class Checkpoint(val id: String, val flow: String, val version: Int, val revision: Int,
        val state: SerialSagaState, val current: String?, val stop: String?, val attention: String?, val input: JsonElement,
        val traceId: String? = null, val startSpanId: String? = null) {
        val args get() = mapOf("id" to id)
    }

    private data class Invocation(val intent: SagaStepIntent, val ordinal: Int, val attempt: Int, val limit: Int,
        val due: Long, val retryMillis: Int, val leaseMillis: Int, val leaseUntil: Long?, val abandoned: Boolean,
        val result: SagaStepResult?, val drainResult: SagaStepResult?, val conflictSeen: Boolean = false) {
        val args get() = mapOf("inv" to intent.ref.invocationId, "attempt" to attempt)
    }

    private sealed interface Work {
        data object Paused : Work
        data object Advanced : Work
        data class Call(val saga: Checkpoint, val invocation: Invocation, val permit: SerialSagaWorkerPermit?) : Work {
            // A scheduler can move due time or shorten a lease, never extend the original grant.
            fun matches(current: Invocation): Boolean = current.leaseUntil != null &&
                current.leaseUntil <= checkNotNull(invocation.leaseUntil) &&
                current == invocation.copy(due = current.due, leaseUntil = current.leaseUntil)
        }
    }
}

private const val CLOCK = "floor(extract(epoch FROM clock_timestamp())*1000)::bigint"
private const val SCOPE = "b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller"
private const val INTENT_COLUMNS = """
    invocation_id,ordinal,step_id,direction,participant,operation,input_schema,result_schema,payload_json,compensation_contract,
           deadline_ms,due_ms,attempt,attempt_limit,retry_ms,lease_ms,lease_until_ms,abandoned,result_json,conflicting_result_seen
"""
private const val INTENT = "SELECT $INTENT_COLUMNS FROM ns_serial_saga_intent"

private fun jsonText(payload: JsonElement) = payload.toString().also { require(validBody(it)) { "Invalid Saga payload" } }
private fun <T> boundedJson(serializer: KSerializer<T>, value: T): String? =
    planned { Json.encodeToString(serializer, value).takeIf(::validBody) }
private fun validBody(text: String): Boolean = text.length <= 16_384 && '\u0000' !in text &&
    text.encodeToByteArray(throwOnInvalidSequence = true).size <= 16_384
private inline fun <T> planned(block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

package neton.saga

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.durable.CommandEvidenceUnavailable
import neton.durable.CommandReceipt
import neton.durable.limitDurableMaintenanceWaits
import neton.durable.flushDurableMaintenanceWrites

@OptIn(neton.core.annotations.InternalNetonApi::class)
internal suspend fun DbContext.flushSagaWrites() = flushDurableMaintenanceWrites()

class SerialSagaWriterFenced : IllegalStateException("Serial Saga writer is not authoritative for this scope and epoch")
class SerialSagaMaintenanceBusy : IllegalStateException("Serial Saga maintenance did not acquire the scope lock")

internal val SagaStartScope.serialArgs
    get() = mapOf("ns" to namespace, "tenant" to tenant, "caller" to caller)

internal const val SERIAL_SCOPE = "namespace=:ns AND tenant=:tenant AND caller_scope=:caller"

internal suspend fun DbContext.serialSagaScopeLock(scope: SagaStartScope, exclusive: Boolean, tryShared: Boolean = false): Boolean {
    check(inTransaction())
    requireSerialSagaLiveRestoreBoundary()
    val function = when {
        exclusive -> "pg_try_advisory_xact_lock"
        tryShared -> "pg_try_advisory_xact_lock_shared"
        else -> "pg_advisory_xact_lock_shared"
    }
    val row = fetchAll("""
        SELECT $function(hashtextextended(:scope,1852404583))::text AS locked,
               current_setting('transaction_isolation') AS isolation
    """.trimIndent(), mapOf("scope" to Json.encodeToString(scope))).single()
    check(row.string("isolation") == "read committed") { "Serial Saga authority requires READ COMMITTED" }
    if ((exclusive || tryShared) && row.string("locked") != "true") throw SerialSagaMaintenanceBusy()
    // Read the catalog and authority after the scope lock, using a fresh READ COMMITTED snapshot.
    return fetchAll("SELECT to_regclass('ns_serial_saga_cutover') IS NOT NULL AS installed")
        .single().boolean("installed")
}

internal suspend fun DbContext.serialSagaRestoreQuarantined(): Boolean =
    fetchAll("""
        SELECT to_regclass('public.ns_serial_saga_restore_quarantine') IS NOT NULL
            OR to_regclass('public.ns_compensation_restore_quarantine') IS NOT NULL AS quarantined
    """.trimIndent())
        .single().boolean("quarantined")

/** Share the restore script's lock only with local transactions, never across peer I/O. */
internal suspend fun DbContext.requireSerialSagaLiveRestoreBoundary() {
    check(inTransaction())
    val acquired = fetchAll("""
        SELECT pg_try_advisory_xact_lock_shared(hashtextextended('neton:serial-saga:backup-restore',0)) AS acquired
    """.trimIndent()).single().boolean("acquired")
    if (!acquired || serialSagaRestoreQuarantined()) throw SerialSagaWriterFenced()
}

internal suspend fun DbContext.serialSagaCutover(scope: SagaStartScope) = fetchAll("""
    SELECT plan,plan::jsonb->>'capacityPool' AS capacity_pool,plan::jsonb->>'businessTables' AS business_tables,
           phase,writer_epoch,retention_enabled,
           receipt_id::text AS receipt,source_receipt_id::text AS source_receipt,
           CASE WHEN phase='ACTIVE' THEN to_jsonb(c)->>'dependency_evidence' END AS evidence,
           CASE WHEN phase='ACTIVE' THEN to_jsonb(c)->>'timer_dependency_evidence' END AS timer_evidence,
           digest,coalesce(drain_deadline>clock_timestamp(),false) AS drain_live
    FROM ns_serial_saga_cutover c WHERE $SERIAL_SCOPE
""".trimIndent(), scope.serialArgs).singleOrNull()?.also { it.requireActiveRoster(scope) }

/** Archive and runtime writers must take this lock before acquiring any checkpoint or intent locks. */
internal suspend fun DbContext.serialSagaWriterAuthorized(scope: SagaStartScope, writerEpoch: Long,
    settling: Boolean = false, runtime: SerialSagaCapacityDb? = null): Boolean {
    val installed = serialSagaScopeLock(scope, exclusive = false)
    return serialSagaWriterAuthorizedUnderLock(scope, writerEpoch, installed, settling, runtime)
}

private fun neton.database.api.Row.matchesTables(runtime: SerialSagaCapacityDb): Boolean =
    stringOrNull("business_tables")?.let { Json.decodeFromString<List<String>>(it) == runtime.businessTables }
        ?: runtime.businessTables.isEmpty()

internal suspend fun DbContext.hasSerialSagaScopeCapacity(): Boolean =
    fetchAll("SELECT to_regclass('ns_serial_saga_scope_capacity') IS NOT NULL AS installed").single().boolean("installed")

internal suspend fun DbContext.requireSerialSagaLocalRead(scope: SagaStartScope, epoch: Long, runtime: SerialSagaCapacityDb): String? {
    limitSerialSagaWaits()
    val installed = try {
        serialSagaScopeLock(scope, exclusive = false, tryShared = true)
    } catch (_: SerialSagaMaintenanceBusy) {
        throw SerialSagaWriterFenced()
    }
    val row = if (installed) serialSagaCutover(scope) else null
    val allowed = if (row == null) epoch == 0L
        else row.long("writer_epoch") == epoch && row.string("phase") in setOf("SOURCE", "DRAINING", "ACTIVE")
    if (!allowed || (row != null && !row.matchesTables(runtime)) ||
        !serialBusinessSchemaReady(runtime.businessTables)) throw SerialSagaWriterFenced()
    // Read-only clients need not own a worker pool. Use the writer's binding, not theirs.
    if (!hasSerialSagaScopeCapacity()) {
        if (row?.stringOrNull("capacity_pool") != null) throw SerialSagaWriterFenced()
        return null
    }
    if (row == null) return fetchAll("SELECT pool FROM ns_serial_saga_scope_capacity WHERE $SERIAL_SCOPE",
        scope.serialArgs).singleOrNull()?.stringOrNull("pool")
    val pool = row.stringOrNull("capacity_pool")
    if (serialSagaPoolMatches(scope, pool) != true) throw SerialSagaWriterFenced()
    return pool
}

@OptIn(neton.core.annotations.InternalNetonApi::class)
internal suspend fun DbContext.limitSerialSagaWaits(lockMillis: Int = 1000, statementMillis: Int = 1000) =
    limitDurableMaintenanceWaits(lockMillis, statementMillis)

internal enum class SerialSagaResultAdmission { ACTIVE, EVIDENCE_ONLY, FENCED }

// Registration races may resolve to a compatible winner. Keep its row, not the
// loser's speculative trigger writes, without flushing the caller's constraints.
private suspend fun DbContext.registerSerialBinding(sql: String, args: Map<String, Any?>) {
    execute("SAVEPOINT ns_serial_binding")
    if (execute(sql, args) == 0L) execute("ROLLBACK TO SAVEPOINT ns_serial_binding")
    execute("RELEASE SAVEPOINT ns_serial_binding")
}

// Under the scope lock. Only a first start or a pinned plan may choose a pool.
// A worker polling an empty scope must not fix the application's configuration.
internal suspend fun DbContext.serialSagaPoolMatches(
    scope: SagaStartScope, pool: String?, bind: Boolean = false,
): Boolean? {
    val args = scope.serialArgs + ("pool" to pool)
    suspend fun lookup() = fetchAll("""
        SELECT pool IS NOT DISTINCT FROM CAST(:pool AS text) AS matched
        FROM ns_serial_saga_scope_capacity WHERE $SERIAL_SCOPE
    """.trimIndent(), args).singleOrNull()?.boolean("matched")
    lookup()?.let { return it }
    // Historical starts cannot prove which pool was used after their permits were released.
    val existing = fetchAll("""
        SELECT 1 FROM ns_saga_start JOIN ns_serial_saga USING(saga_id) WHERE $SERIAL_SCOPE LIMIT 1
    """.trimIndent(), scope.serialArgs).isNotEmpty()
    if (existing) return lookup() == true
    if (!bind) return null
    registerSerialBinding("""
        INSERT INTO ns_serial_saga_scope_capacity(namespace,tenant,caller_scope,pool)
        VALUES (:ns,:tenant,:caller,:pool) ON CONFLICT DO NOTHING
    """.trimIndent(), args)
    // A competing INSERT can have committed while we waited; use a fresh snapshot.
    return lookup() == true
}

/** The shared lock orders evidence commit against the exclusive retirement snapshot. */
internal suspend fun DbContext.serialSagaResultAdmission(scope: SagaStartScope, writerEpoch: Long,
    runtime: SerialSagaCapacityDb): SerialSagaResultAdmission {
    // Bound authority and pool reads too: they already hold the shared retirement fence.
    limitSerialSagaWaits(500, 2000)
    val installed = try { serialSagaScopeLock(scope, exclusive = false, tryShared = true) }
    catch (_: SerialSagaMaintenanceBusy) { return SerialSagaResultAdmission.FENCED }
    val cutover = try {
        if (installed) serialSagaCutover(scope) else null
    } catch (_: SerialSagaWriterFenced) {
        return SerialSagaResultAdmission.FENCED
    }
    if (!serialBusinessSchemaReady(runtime.businessTables)) return SerialSagaResultAdmission.FENCED
    if (cutover == null) return if (writerEpoch == 0L && serialSagaPoolMatches(scope, runtime.poolKey) == true)
        SerialSagaResultAdmission.ACTIVE else SerialSagaResultAdmission.FENCED
    if (cutover.long("writer_epoch") != writerEpoch || !cutover.matchesTables(runtime) ||
        cutover.stringOrNull("capacity_pool") != runtime.poolKey ||
        serialSagaPoolMatches(scope, runtime.poolKey) != true)
        return SerialSagaResultAdmission.FENCED
    return when (cutover.string("phase")) {
        "SOURCE", "ACTIVE" -> SerialSagaResultAdmission.ACTIVE
        "DRAINING" -> if (cutover.boolean("drain_live")) SerialSagaResultAdmission.FENCED else SerialSagaResultAdmission.EVIDENCE_ONLY
        else -> SerialSagaResultAdmission.FENCED
    }
}

private suspend fun DbContext.serialSagaWriterAuthorizedUnderLock(
    scope: SagaStartScope, writerEpoch: Long, installed: Boolean, settling: Boolean = false,
    runtime: SerialSagaCapacityDb? = null,
    bind: Boolean = false,
): Boolean {
    val authority = if (installed) serialSagaCutover(scope) else null
    if (runtime != null && !serialBusinessSchemaReady(runtime.businessTables)) throw SerialSagaWriterFenced()
    if (authority == null) {
        if (writerEpoch != 0L) return false
        if (runtime != null) when (serialSagaPoolMatches(scope, runtime.poolKey, bind)) {
            null -> return false
            false -> throw SerialSagaWriterFenced()
            true -> Unit
        }
        return true
    }
    if (authority.long("writer_epoch") != writerEpoch) return false
    // Archive and receipt lookups do not schedule work. A runtime without a pool is still a binding.
    if (runtime != null && (!authority.matchesTables(runtime) || authority.stringOrNull("capacity_pool") != runtime.poolKey ||
        serialSagaPoolMatches(scope, runtime.poolKey) != true)) throw SerialSagaWriterFenced()
    return when (authority.string("phase")) {
        "SOURCE", "ACTIVE" -> true
        "DRAINING" -> settling && authority.boolean("drain_live")
        else -> false
    }
}

internal suspend fun DbContext.serialSagaDigest(text: String): String = fetchAll(
    "SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest", mapOf("input" to text)
).single().string("digest")

internal suspend fun DbContext.serialSagaCommandScope(scope: SagaStartScope, kind: String, commandScope: String): String =
    serialSagaDigest(commandDomainInput(scope, kind, commandScope))

internal fun commandDomainInput(scope: SagaStartScope, kind: String, commandScope: String): String =
    JsonArray(listOf("neton-serial-saga-$kind-v1", commandScope,
        scope.namespace, scope.tenant, scope.caller).map(::JsonPrimitive)).toString()

@Serializable
internal enum class SerialCommandKind { RECOVERY, CANCEL, ARCHIVE }

internal suspend fun DbContext.hasCommandKind(): Boolean = fetchAll("""
    SELECT EXISTS (SELECT FROM pg_attribute WHERE attrelid='ns_serial_saga_command_scope'::regclass
        AND attname='command_kind' AND NOT attisdropped) AS typed
""".trimIndent()).single().boolean("typed")

internal suspend fun DbContext.registerSerialCommand(scope: SagaStartScope, hash: String, kind: SerialCommandKind,
    typed: Boolean) {
    val args = scope.serialArgs + ("hash" to hash)
    // Only a new domain may be registered by a submission. Replaying an existing
    // command cannot supply the missing ownership evidence for its entire history.
    val where = "namespace=:ns AND tenant=:tenant AND caller_scope=:caller AND command_scope=:hash"
    val binding = fetchAll("""
        SELECT EXISTS (SELECT FROM nd_management_command WHERE scope=:hash) AS history,
            EXISTS (SELECT FROM ns_serial_saga_command_scope WHERE $where) AS registered
    """.trimIndent(), args).single()
    if (!binding.boolean("registered")) {
        if (binding.boolean("history")) throw CommandEvidenceUnavailable()
        val column = if (typed) ",command_kind" else ""
        val value = if (typed) ",:kind" else ""
        registerSerialBinding("""
            INSERT INTO ns_serial_saga_command_scope(namespace,tenant,caller_scope,command_scope$column)
            VALUES (:ns,:tenant,:caller,:hash$value) ON CONFLICT (namespace,tenant,caller_scope,command_scope) DO NOTHING
        """.trimIndent(), if (typed) args + ("kind" to kind.name) else args)
    }
    if (!typed) return
    val row = fetchAll("SELECT command_kind FROM ns_serial_saga_command_scope WHERE $where", args).singleOrNull()
        ?: throw SerialSagaWriterFenced()
    if (row.stringOrNull("command_kind") == null) {
        execute("UPDATE ns_serial_saga_command_scope SET command_kind=:kind WHERE $where AND command_kind IS NULL",
            args + ("kind" to kind.name))
        if (fetchAll("SELECT command_kind FROM ns_serial_saga_command_scope WHERE $where", args)
                .singleOrNull()?.stringOrNull("command_kind") != kind.name) throw SerialSagaWriterFenced()
    } else if (row.string("command_kind") != kind.name) throw SerialSagaWriterFenced()
}

// Preserve the existing SagaStarts/DurableCommands transaction and authorization contracts.
internal class SerialSagaWriterDb(
    private val db: DbContext,
    private val scope: SagaStartScope,
    private val epoch: Long,
    private val commandScope: String? = null,
    private val kind: SerialCommandKind? = null,
    private val receiptRead: Boolean = false,
    // Read-only receipts and archive commands need the binding, not a capacity reservation.
    private val runtime: SerialSagaCapacityDb? = db as? SerialSagaCapacityDb,
    private val commandSagaId: String? = null,
    private val verifyBeforeCommit: (suspend DbContext.(CommandReceipt?) -> Unit)? = null,
) : DbContext by db {
    // Include command registration and reservation triggers, not just the decision callback.
    private suspend fun DbContext.businessWitness(lock: Boolean): String? {
        val tables = runtime?.businessTables.orEmpty()
        val id = commandSagaId ?: return null
        if (receiptRead || tables.isEmpty() || !id.matches(Regex("[0-9a-f]{32}"))) return null
        val fields = tables.joinToString(",") { table ->
            """(SELECT $businessDigest FROM public."$table" e WHERE e.saga_id=b.saga_id ${if (lock) "FOR SHARE" else ""})"""
        }
        return fetchAll("""
            SELECT jsonb_build_array($fields)::text AS witness FROM ns_saga_start b
            WHERE b.saga_id=CAST(:id AS uuid) AND b.namespace=:ns AND b.tenant=:tenant AND b.caller_scope=:caller
        """.trimIndent(), scope.serialArgs + ("id" to id)).singleOrNull()?.string("witness")
    }

    @OptIn(neton.core.annotations.InternalNetonApi::class)
    override suspend fun <R> transaction(block: suspend DbContext.() -> R): R = db.transaction {
        if (receiptRead) {
            check(commandScope == null)
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY")
            limitSerialSagaWaits()
        } else if (commandScope != null) {
            // DurableCommands enters its transaction body only after this writer fence.
            limitSerialSagaWaits(5000, 8000)
        } else {
            // An unpooled start has no capacity gate to bound the first authority lock.
            limitSerialSagaWaits(lockMillis = 3_000, statementMillis = 8_000)
        }
        val installed = try {
            val present = serialSagaScopeLock(scope, exclusive = false, tryShared = receiptRead)
            if (!serialSagaWriterAuthorizedUnderLock(scope, epoch, present, runtime = runtime,
                    bind = commandScope == null && !receiptRead))
                throw SerialSagaWriterFenced()
            present
        } catch (_: SerialSagaMaintenanceBusy) {
            throw SerialSagaWriterFenced()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (!receiptRead && commandScope == null && failure.isPostgresLockUnavailable())
                throw RecoveryQueueGateBusy(failure)
            throw failure
        }
        // Legacy standalone archives have no registered business tables. Never let one
        // bypass an application-bound cutover, even for an already recorded decision.
        if (runtime == null && installed) serialSagaCutover(scope)?.let { plan ->
            val tables = plan.stringOrNull("business_tables")
            if ((tables != null && Json.decodeFromString<List<String>>(tables).isNotEmpty()) ||
                serialSagaPoolMatches(scope, plan.stringOrNull("capacity_pool")) != true)
                throw SerialSagaWriterFenced()
        }
        val registered = commandScope != null && installed
        val typed = registered && hasCommandKind()
        val previous = businessWitness(lock = false)
        if (registered) registerSerialCommand(scope, checkNotNull(commandScope), checkNotNull(kind), typed)
        val result = block()
        if (receiptRead && installed && result is CommandReceipt && kind != null) {
            if (fetchAll("""
                SELECT 1 FROM nd_management_command c JOIN ns_serial_saga_command_scope m ON m.command_scope=c.scope
                WHERE c.receipt_id=CAST(:receipt AS uuid) AND m.namespace=:ns AND m.tenant=:tenant AND m.caller_scope=:caller
                  AND (to_jsonb(m)->>'command_kind' IS NULL OR to_jsonb(m)->>'command_kind'=:kind)
            """.trimIndent(), scope.serialArgs + mapOf("receipt" to result.receiptId, "kind" to kind.name)).isEmpty())
                throw CommandEvidenceUnavailable()
        }
        // A receipt can own recovery evidence only in the recovery domain. Check
        // after deferred audits, including exact-key replays and read-only lookups.
        if (result is CommandReceipt && (kind == SerialCommandKind.CANCEL || kind == SerialCommandKind.ARCHIVE)) {
            // A local cancellation need not enable V012. A migrated history must prove its evidence.
            val evidence = fetchAll("SELECT to_regclass('ns_serial_saga_recovery_evidence') IS NOT NULL AS present")
                .single().boolean("present")
            if (!evidence && (!installed || !localWithoutRecovery(scope))) throw CommandEvidenceUnavailable()
            if (evidence && fetchAll("""
                SELECT 1 FROM ns_serial_saga_recovery_evidence WHERE receipt_id=CAST(:receipt AS uuid)
            """.trimIndent(), mapOf("receipt" to result.receiptId)).isNotEmpty()) throw CommandEvidenceUnavailable()
        }
        if (businessWitness(lock = true) != previous) throw SerialSagaWriterFenced()
        verifyBeforeCommit?.invoke(this, result as CommandReceipt?)
        if (registered) {
            // Audit triggers run in this transaction and can invalidate the migration index.
            val row = fetchAll("""
                SELECT to_jsonb(m)->>'command_kind' AS kind FROM ns_serial_saga_command_scope m
                WHERE $SERIAL_SCOPE AND command_scope=:hash FOR SHARE
            """.trimIndent(), scope.serialArgs + ("hash" to commandScope)).singleOrNull()
            if (row == null || (typed && row.stringOrNull("kind") != kind?.name)) throw SerialSagaWriterFenced()
        }
        result
    }
}

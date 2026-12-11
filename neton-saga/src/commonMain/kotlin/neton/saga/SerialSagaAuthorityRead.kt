package neton.saga

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
import neton.durable.AuthorityLookup
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandReceipt
import kotlin.coroutines.cancellation.CancellationException

/** Read over an authenticated, pinned control channel; never take this proof from an application client. */
@Serializable
data class SerialSagaRetirementProof(val plan: SerialSagaMigrationPlan, val receiptId: String, val digest: String)

fun SerialSagaRetirement.authorityProof() = SerialSagaRetirementProof(plan, receiptId, digest)

/** A bounded checkpoint view. Do not infer business success from a completed network handoff. */
@Serializable
data class SerialSagaAuthorityView(val sagaId: String, val flow: String, val flowVersion: Int, val revision: Int,
    val state: SerialSagaState, val currentInvocationId: String?, val writerEpoch: Long)

sealed interface SerialSagaAuthorityStatus {
    data class Found(val view: SerialSagaAuthorityView) : SerialSagaAuthorityStatus
    data object NotFound : SerialSagaAuthorityStatus
    data object Unknown : SerialSagaAuthorityStatus
    data object Forbidden : SerialSagaAuthorityStatus
}

/** The original recorded decision. It is not the outcome of a new management request. */
data class SerialSagaManagementAudit(val receipt: CommandReceipt, val commandId: String, val decidedAtEpochMillis: Long)

/** Resolve only a plan's activated destination. Read historical source data separately, never as fallback. */
class SerialSagaAuthorityRead(private val target: DbContext, private val plan: SerialSagaMigrationPlan,
    private val readTrustedProof: suspend (SerialSagaMigrationPlan) -> SerialSagaRetirementProof?) {
    init { require(target.dialect is PostgresDialect) }

    suspend fun status(sagaId: String, authorize: suspend () -> Boolean): SerialSagaAuthorityStatus {
        require(sagaId.matches(Regex("[0-9a-f]{32}")))
        return observe("s.saga_id=CAST(:id AS uuid)", mapOf("id" to sagaId), authorize)
    }

    suspend fun findStart(flow: String, originalKey: String, authorize: suspend () -> Boolean): SerialSagaAuthorityStatus {
        require(serialKey(flow) && serialKey(originalKey))
        return observe("b.flow_name=:flow AND b.start_key=:key", mapOf("flow" to flow, "key" to originalKey), authorize)
    }

    /** Read a known receipt for the authenticated actor, only on the proven target. A missing
     * proof is Unknown, not permission to retry a management command or read from the source.
     */
    suspend fun managementAudit(receiptId: String, actor: String, authorize: suspend () -> Boolean): AuthorityLookup<SerialSagaManagementAudit> {
        require(receiptId.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
        require(actor.length in 1..128 && '\u0000' !in actor)
        return atTarget({ throw CommandDenied() }, AuthorityLookup.Unknown, authorize) {
            val row = fetchAll("""
                SELECT c.command_id,c.outcome,a.outcome AS audit_outcome,
                       floor(extract(epoch FROM a.decided_at)*1000)::bigint AS decided
                FROM nd_management_command c LEFT JOIN nd_management_audit a USING (receipt_id)
                JOIN ns_serial_saga_command_scope m ON m.command_scope=c.scope
                WHERE m.namespace=:ns AND m.tenant=:tenant AND m.caller_scope=:caller
                  AND c.receipt_id=CAST(:receipt AS uuid) AND c.actor=:actor
            """.trimIndent(), plan.scope.serialArgs + mapOf("receipt" to receiptId, "actor" to actor)).singleOrNull()
                ?: return@atTarget AuthorityLookup.NotFound
            val outcome = row.string("outcome")
            check(row.stringOrNull("audit_outcome") == outcome) { "Incomplete Saga management audit" }
            AuthorityLookup.Found(SerialSagaManagementAudit(CommandReceipt(receiptId, CommandDecision.valueOf(outcome)),
                row.string("command_id"), row.long("decided")))
        }
    }

    private suspend fun observe(predicate: String, args: Map<String, String>,
        authorize: suspend () -> Boolean): SerialSagaAuthorityStatus =
        atTarget({ SerialSagaAuthorityStatus.Forbidden }, SerialSagaAuthorityStatus.Unknown, authorize) {
            val row = fetchAll("""
                SELECT replace(s.saga_id::text,'-','') AS saga_id,b.flow_name,b.flow_version,s.revision,s.state,s.current_invocation
                FROM ns_serial_saga s JOIN ns_saga_start b USING(saga_id)
                WHERE $SERIAL_SCOPE AND $predicate
            """.trimIndent(), plan.scope.serialArgs + args).singleOrNull() ?: return@atTarget SerialSagaAuthorityStatus.NotFound
            SerialSagaAuthorityStatus.Found(SerialSagaAuthorityView(row.string("saga_id"), row.string("flow_name"),
                row.int("flow_version"), row.int("revision"), SerialSagaState.valueOf(row.string("state")),
                row.stringOrNull("current_invocation"), plan.target.epoch))
        }

    private suspend fun <T> atTarget(denied: () -> T, unknown: T, authorize: suspend () -> Boolean,
        read: suspend DbContext.() -> T): T {
        check(!target.inTransaction()) { "Authoritative Saga reads require their own transaction" }
        return withTimeoutOrNull(5_000) {
            if (!authorize()) return@withTimeoutOrNull denied()
            val value = try {
                target.transaction {
                    execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                    requireSerialSagaLiveRestoreBoundary()
                }
                if (!authorize()) return@withTimeoutOrNull denied()
                val proof = readTrustedProof(plan)
                if (proof == null || proof.plan != plan) unknown else target.transaction {
                    execute("SET LOCAL lock_timeout='1s'")
                    execute("SET LOCAL statement_timeout='1s'")
                    requireSerialSagaLiveRestoreBoundary()
                    if (!serialSagaScopeLock(plan.scope, exclusive = false)) return@transaction unknown
                    val live = serialSagaCutover(plan.scope) ?: return@transaction unknown
                    if (live.string("phase") != "ACTIVE" || live.long("writer_epoch") != plan.target.epoch ||
                        live.string("plan") != Json.encodeToString(plan) || live.string("source_receipt") != proof.receiptId ||
                        live.string("digest") != proof.digest) return@transaction unknown
                    read()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                unknown
            }
            if (authorize()) value else denied()
        } ?: unknown
    }
}

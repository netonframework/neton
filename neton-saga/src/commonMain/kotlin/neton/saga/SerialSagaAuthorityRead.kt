package neton.saga

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import neton.database.sql.PostgresDialect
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

    private suspend fun observe(predicate: String, args: Map<String, String>,
        authorize: suspend () -> Boolean): SerialSagaAuthorityStatus {
        check(!target.inTransaction()) { "Authoritative Saga reads require their own transaction" }
        return withTimeoutOrNull(5_000) {
            if (!authorize()) return@withTimeoutOrNull SerialSagaAuthorityStatus.Forbidden
            val value = try {
                val proof = readTrustedProof(plan)
                if (proof == null || proof.plan != plan) SerialSagaAuthorityStatus.Unknown else target.transaction {
                    execute("SET LOCAL lock_timeout='1s'")
                    execute("SET LOCAL statement_timeout='1s'")
                    if (!serialSagaScopeLock(plan.scope, exclusive = false)) return@transaction SerialSagaAuthorityStatus.Unknown
                    val live = serialSagaCutover(plan.scope) ?: return@transaction SerialSagaAuthorityStatus.Unknown
                    if (live.string("phase") != "ACTIVE" || live.long("writer_epoch") != plan.target.epoch ||
                        live.string("plan") != Json.encodeToString(plan) || live.string("source_receipt") != proof.receiptId ||
                        live.string("digest") != proof.digest) return@transaction SerialSagaAuthorityStatus.Unknown
                    val row = fetchAll("""
                        SELECT replace(s.saga_id::text,'-','') AS saga_id,b.flow_name,b.flow_version,s.revision,s.state,s.current_invocation
                        FROM ns_serial_saga s JOIN ns_saga_start b USING(saga_id)
                        WHERE $SERIAL_SCOPE AND $predicate
                    """.trimIndent(), plan.scope.serialArgs + args).singleOrNull()
                        ?: return@transaction SerialSagaAuthorityStatus.NotFound
                    SerialSagaAuthorityStatus.Found(SerialSagaAuthorityView(row.string("saga_id"), row.string("flow_name"),
                        row.int("flow_version"), row.int("revision"), SerialSagaState.valueOf(row.string("state")),
                        row.stringOrNull("current_invocation"), plan.target.epoch))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                SerialSagaAuthorityStatus.Unknown
            }
            if (authorize()) value else SerialSagaAuthorityStatus.Forbidden
        } ?: SerialSagaAuthorityStatus.Unknown
    }
}

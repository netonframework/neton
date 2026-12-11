package neton.saga

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Keep behavior immutable for each published (flow, version). Functions are pure, bounded local planners. */
class SerialSagaDefinition(
    val flow: String,
    val version: Int,
    val inputSchema: SagaPayloadSchema,
    steps: List<SerialSagaStep>,
) {
    val steps: List<SerialSagaStep> get() = ordered.toList()
    internal val ordered = steps.toList()

    init {
        require(serialKey(flow) && version > 0 && ordered.size in 1..64)
        require(ordered.map { it.id }.distinct().size == ordered.size)
    }
}

class SagaPayloadSchema(val version: Int, val accepts: (JsonElement) -> Boolean) {
    init { require(version > 0) }
}

class SerialSagaStep(
    val id: String,
    val forward: SerialSagaAction,
    /** Null is an irreversible barrier if this step succeeds and the Saga later unwinds. */
    val compensation: SerialSagaAction?,
) {
    init { require(serialKey(id)) }
}

class SerialSagaAction(
    val participant: String,
    val operation: String,
    val inputSchema: SagaPayloadSchema,
    val resultSchema: SagaPayloadSchema,
    val policy: SagaStepPolicy,
    val payload: (SagaStepFacts) -> JsonElement,
) {
    init { require(serialKey(participant) && serialKey(operation)) }
}

@Serializable
data class SagaStepPolicy(
    val timeoutMillis: Int,
    val maxAttempts: Int = 5,
    val retryMillis: Int = 1_000,
    val leaseMillis: Int = 10_000,
) {
    init {
        require(timeoutMillis in 1..86_400_000 && maxAttempts in 1..100 &&
            retryMillis in 1..3_600_000 && leaseMillis in 1..60_000)
    }
}

data class SagaStepFacts(val input: JsonElement, val completed: List<SagaForwardFact>)
data class SagaForwardFact(val ref: SagaInvocationRef, val payload: JsonElement, val result: JsonElement)

@Serializable
enum class SagaStepDirection { FORWARD, COMPENSATION }

@Serializable
data class SagaInvocationRef(
    val sagaId: String,
    val flowVersion: Int,
    val stepId: String,
    val direction: SagaStepDirection,
    val invocationId: String,
)

@Serializable
data class SagaStepIntent(
    val ref: SagaInvocationRef,
    val participant: String,
    val operation: String,
    val inputSchemaVersion: Int,
    val resultSchemaVersion: Int,
    val payload: JsonElement,
    val deadlineEpochMillis: Long,
    val compensation: SagaCompensationContract? = null,
)

/** Persisted before a forward send; its payload is planned later using known forward facts. */
@Serializable
data class SagaCompensationContract(
    val participant: String,
    val operation: String,
    val inputSchemaVersion: Int,
    val resultSchemaVersion: Int,
    val policy: SagaStepPolicy,
)

/** A terminal result. Forward failure must establish that the action cannot take effect later. */
@Serializable
data class SagaStepResult(val schemaVersion: Int, val succeeded: Boolean, val payload: JsonElement)

/** evidenceId identifies an authoritative proof in the host's trusted evidence registry. */
@Serializable
data class SerialSagaRecoveryCommand(val commandId: String, val expectedRevision: Int,
    val ref: SagaInvocationRef, val result: SagaStepResult, val evidenceId: String)

/** Only return authenticated, authoritative evidence for this exact intent. Unknown is null, not failure. */
interface SagaStepTransport {
    suspend fun dispatch(intent: SagaStepIntent): SagaStepResult?
    suspend fun query(intent: SagaStepIntent): SagaStepResult?
}

@Serializable
enum class SerialSagaState { WAITING, COMPENSATING, SUCCEEDED, COMPENSATED, NEEDS_ATTENTION }
/** RECORDED acknowledges durable evidence only. RETRY_AUTHORITY never acknowledges the result. */
enum class SagaResultDisposition { APPLIED, DUPLICATE, CONFLICT, NOT_MATCHED, INVALID, DEFINITION_UNAVAILABLE, RECORDED, RETRY_AUTHORITY }
enum class SagaWorkerOutcome { IDLE, PROGRESSED }
enum class SagaDiscardedReplyReason { STALE_CLAIM, FENCED_WRITER }

data class SerialSagaStatus(
    val sagaId: String,
    val flow: String,
    val flowVersion: Int,
    val revision: Int,
    val state: SerialSagaState,
    val current: SagaStepIntent?,
    val stopReason: String?,
    val attentionReason: String?,
)

data class SerialSagaInvocation(
    val intent: SagaStepIntent,
    val attempts: Int,
    val result: SagaStepResult?,
    val abandoned: Boolean,
    /** Authenticated ingress reported a contradiction; the authoritative result was not modified. */
    val conflictingResultSeen: Boolean,
) {
    constructor(intent: SagaStepIntent, attempts: Int, result: SagaStepResult?, abandoned: Boolean) :
        this(intent, attempts, result, abandoned, false)
}

internal fun serialKey(value: String): Boolean = value.isNotBlank() && value.length <= 128 &&
    '\u0000' !in value && value.encodeToByteArray(throwOnInvalidSequence = true).size <= 128

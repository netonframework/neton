package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import neton.database.api.DbContext

/** NotFound requires both proven authority and a successful target lookup. */
sealed interface AuthorityLookup<out T> {
    data class Found<T>(val value: T) : AuthorityLookup<T>
    data object NotFound : AuthorityLookup<Nothing>
    data object Unknown : AuthorityLookup<Nothing>
}

/**
 * Receipt lookup and transaction routing for one pinned PostgreSQL Inbox scope and profile. Bind the plan and the
 * primary connections from trusted configuration, never a request. The caller must authenticate the
 * lookup and authorize this scope. Neither profile replays delivery, even if the receipt is missing.
 */
class InboxAuthorityRead(
    private val targetDb: DbContext,
    private val plan: InboxMigrationPlan,
    manifestVersion: Long,
    expectedGroup: String?,
    readSourceRetirement: suspend (InboxMigrationPlan) -> MigrationRetirementReceipt?,
) {
    constructor(targetDb: DbContext, plan: InboxMigrationPlan, manifestVersion: Long,
        readSourceRetirement: suspend (InboxMigrationPlan) -> MigrationRetirementReceipt?) :
        this(targetDb, plan, manifestVersion, null, readSourceRetirement)

    init {
        val (move, cutover) = plan
        require(!cutover.outboxManaged && move.migration == cutover.migration &&
            move.sourceResource == cutover.sourceResource && move.sourceEpoch == cutover.sourceEpoch &&
            move.targetResource == cutover.targetResource && move.targetEpoch == cutover.targetEpoch &&
            move.targetIncarnation == cutover.targetIncarnation)
    }

    private val resolver = MigrationAuthorityResolver(plan.cutover, manifestVersion, plan.cutover.sourceSnapshotDigest,
        {
            val retirement = readSourceRetirement(plan)
            currentCoroutineContext().ensureActive()
            retirement?.takeIf { it.outboxManifest == null }
        },
        MigrationBatches(targetDb, plan.move.targetResource).authorityReader(expectedGroup))

    internal fun writeScope(context: DbContext, profile: InboxProfile): InboxScope {
        check(context === targetDb && plan.move.profile == profile) { "Inbox route requires its pinned target and profile" }
        return plan.move.scope
    }

    internal suspend fun resolveWrite(): MigrationActivationReceipt =
        resolver.resolve() ?: throw InboxUnavailable()

    suspend fun lookupCommitted(id: DeliveryIdentity, expiresAt: Long): AuthorityLookup<DeliveryReceipt> =
        lookupCommitted(id, expiresAt) { true }

    suspend fun lookupCommitted(id: DeliveryIdentity, expiresAt: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<DeliveryReceipt> {
        validateLookup(id, InboxProfile.COMMITTED)
        return lookup(authorize) { CommittedDelivery(targetDb).lookupAt(id, expiresAt, it) }
    }

    /** A FOUND RECEIVED receipt is still in progress, not proof of success. */
    suspend fun lookupAsync(id: DeliveryIdentity, acceptUntil: Long): AuthorityLookup<AsyncInboxReceipt> =
        lookupAsync(id, acceptUntil) { true }

    suspend fun lookupAsync(id: DeliveryIdentity, acceptUntil: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<AsyncInboxReceipt> {
        validateLookup(id, InboxProfile.ASYNC)
        return lookup(authorize) { AsyncInbox(targetDb, plan.move.scope).lookupAt(id, acceptUntil, it) }
    }

    /** Look up delivery separately from the business receipt; absence requires proven target authority. */
    suspend fun lookupResultDelivery(receiptId: String): AuthorityLookup<ResultDeliveryStatus> =
        lookupResultDelivery(receiptId) { true }

    suspend fun lookupResultDelivery(receiptId: String,
        authorize: suspend () -> Boolean): AuthorityLookup<ResultDeliveryStatus> {
        require(plan.move.profile == InboxProfile.ASYNC && outboxUuid.matches(receiptId))
        return lookup(authorize) { PostgresResultOutbox(targetDb, plan.move.scope).statusAt(receiptId, it) }
    }

    /** Resolve the original V047 decision without resubmitting the command or consulting the sender. */
    suspend fun lookupResultAudit(receiptId: String, authorize: suspend () -> Boolean): AuthorityLookup<ResultEvidenceAudit> {
        require(plan.move.profile == InboxProfile.ASYNC && outboxUuid.matches(receiptId))
        return lookup(authorize) { PostgresResultOutbox(targetDb, plan.move.scope).evidenceAuditAt(receiptId, it) }
    }

    /** Only a proven target can establish that the original command key is absent. */
    suspend fun lookupResultDecision(receiptId: String, commandId: String, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<ResultEvidenceAudit> =
        lookupKeyedResultDecision(receiptId, commandId, actor) { lookupResultAudit(receiptId, authorize) }

    /** Read the original command on the proven target. Same key with changed actor or arguments conflicts. */
    suspend fun lookupResultDecision(command: ResultEvidenceCommand, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<ResultEvidenceAudit> =
        lookupExactResultDecision(command, actor) {
            lookupResultDecision(command.receiptId, command.commandId, actor, authorize)
        }

    /**
     * Settle only on the pinned writer, never via a source fallback. [readTrusted] is a read-only
     * sender lookup outside SQL. A lost response is resolved with [lookupResultDecision].
     * Missing authority throws [InboxUnavailable]; null means no matching settlement.
     */
    suspend fun reconcileResultEvidence(command: ResultEvidenceCommand, actor: String,
        authorize: suspend () -> Boolean,
        readTrusted: suspend (SenderResultProofRequest) -> SenderResultPushAck?): ResultEvidenceAudit? {
        require(plan.move.profile == InboxProfile.ASYNC)
        return PostgresResultOutbox(targetDb, plan.move.scope)
            .reconcileEvidenceAt(command, actor, authorize, readTrusted, resolver)
    }

    /** Missing authority is UNKNOWN, not an empty backlog. A proven scoped summary is always FOUND. */
    suspend fun lookupResultSummary(): AuthorityLookup<ResultDeliverySummary> = lookupResultSummary { true }

    suspend fun lookupResultSummary(authorize: suspend () -> Boolean): AuthorityLookup<ResultDeliverySummary> {
        require(plan.move.profile == InboxProfile.ASYNC)
        return lookup(authorize) { PostgresResultOutbox(targetDb, plan.move.scope).summaryAt(it) }
    }

    /** Resolve both writers again on every observation, including the last one. */
    suspend fun awaitAsync(id: DeliveryIdentity, acceptUntil: Long, waitMillis: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<AsyncInboxReceipt> =
        pollAsyncReceipt(waitMillis) { lookupAsync(id, acceptUntil, authorize) }

    suspend fun awaitResultDelivery(receiptId: String, waitMillis: Long,
        authorize: suspend () -> Boolean): AuthorityLookup<ResultDeliveryStatus> =
        pollResultDelivery(waitMillis) { lookupResultDelivery(receiptId, authorize) }

    private fun validateLookup(id: DeliveryIdentity, profile: InboxProfile) {
        val scope = plan.move.scope
        require(profile == plan.move.profile && id.protocolVersion == 1 &&
            id.namespace == scope.namespace && id.tenant == scope.tenant &&
            id.source == scope.source && id.target == scope.target)
        require(listOf(id.messageId, id.invocationId).all { it.length in 1..128 && '\u0000' !in it } &&
            inboxHash(id.requestDigest))
    }

    private suspend fun <T : Any> lookup(authorize: suspend () -> Boolean,
        read: suspend (MigrationActivationReceipt) -> T?): AuthorityLookup<T> {
        targetDb.requireStandaloneInbox("An authority lookup must not join a caller transaction")
        return authorizedAuthorityRead(authorize) {
            val proof = resolver.resolve() ?: return@authorizedAuthorityRead AuthorityLookup.Unknown
            // Resolving both writers can outlive access to the key. Do not start the
            // receipt lookup on stale permission; the outer check still guards its reply.
            if (!authorize()) throw CommandDenied()
            currentCoroutineContext().ensureActive()
            val value = try {
                read(proof)
            } catch (_: InboxUnavailable) {
                // Even an unavailable target must pass the final access check after a gate wait.
                return@authorizedAuthorityRead AuthorityLookup.Unknown
            }
            value?.let { AuthorityLookup.Found(it) } ?: AuthorityLookup.NotFound
        }
    }
}

internal suspend fun pollAsyncReceipt(waitMillis: Long, read: suspend () -> AuthorityLookup<AsyncInboxReceipt>) =
    pollBoundObservation(waitMillis, read, { it.receiptId }) { it.state == AsyncInboxState.RECEIVED }

internal suspend fun pollResultDelivery(waitMillis: Long, read: suspend () -> AuthorityLookup<ResultDeliveryStatus>) =
    pollBoundObservation(waitMillis, read, { it.sendUntil }) {
        it.state == ResultDeliveryState.PENDING || it.state == ResultDeliveryState.LEASED
    }

internal suspend fun <T : Any, K : Any> pollBoundObservation(waitMillis: Long, read: suspend () -> AuthorityLookup<T>,
    binding: (T) -> K, pending: (T) -> Boolean): AuthorityLookup<T> {
    // After observing a receipt, loss or replacement cannot establish absence or a new result.
    var original: K? = null
    return pollDurable<AuthorityLookup<T>>(waitMillis, AuthorityLookup.Unknown, {
        when (val current = read()) {
            is AuthorityLookup.Found -> {
                val key = binding(current.value)
                if (original == null) original = key
                if (original == key) current else AuthorityLookup.Unknown
            }
            AuthorityLookup.NotFound -> if (original == null) current else AuthorityLookup.Unknown
            AuthorityLookup.Unknown -> current
        }
    }) { it is AuthorityLookup.Found && pending(it.value) }
}

internal suspend fun authorizedAuditRead(authorize: suspend () -> Boolean,
    read: suspend () -> AuthorityLookup<ResultEvidenceAudit>): AuthorityLookup<ResultEvidenceAudit> =
    authorizedAuthorityRead(authorize, read)

internal suspend fun <T : Any> authorizedAuthorityRead(authorize: suspend () -> Boolean,
    read: suspend () -> AuthorityLookup<T>): AuthorityLookup<T> = authorityRead {
    if (!authorize()) throw CommandDenied()
    currentCoroutineContext().ensureActive()
    val result = try {
        read()
    } catch (conflict: DeliveryConflict) {
        if (!authorize()) throw CommandDenied()
        throw conflict
    }
    if (!authorize()) throw CommandDenied()
    currentCoroutineContext().ensureActive()
    result
}

internal suspend fun <T : Any> authorityRead(read: suspend () -> AuthorityLookup<T>): AuthorityLookup<T> = try {
    withTimeoutOrNull(AUTHORITY_READ_MILLIS) { read() } ?: AuthorityLookup.Unknown
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (conflict: DeliveryConflict) {
    throw conflict
} catch (denied: CommandDenied) {
    throw denied
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    AuthorityLookup.Unknown
}

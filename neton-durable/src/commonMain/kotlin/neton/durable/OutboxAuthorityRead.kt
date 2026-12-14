package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import neton.database.api.DbContext
import neton.database.api.Row

/**
 * Authoritative access at the original Outbox target. Construct from trusted deployment configuration
 * and bind [targetDb] to the target primary. Obtain the source receipt from an authenticated pinned source
 * lookup; the activation and Outbox are accessed locally on the same target. Do not bind from request data.
 * Authorize submission and submission-key lookup before calling, and derive the scope from that authorization.
 */
class OutboxAuthorityRead(
    private val targetDb: DbContext,
    plan: MigrationCutoverPlan,
    manifestVersion: Long,
    expectedGroup: String?,
    readSourceRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
) {
    constructor(targetDb: DbContext, plan: MigrationCutoverPlan, manifestVersion: Long,
        readSourceRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?) :
        this(targetDb, plan, manifestVersion, null, readSourceRetirement)

    init { require(plan.outboxManaged) }

    private val writer = OutboxWriter(plan.targetResource, plan.targetEpoch)
    private val boundedResolver = MigrationAuthorityResolver(plan, manifestVersion, plan.sourceSnapshotDigest,
        readSourceRetirement, MigrationBatches(BoundedActivationRead(targetDb), plan.targetResource).authorityReader(expectedGroup))

    /**
     * Submit once, only after proving authority. The proof deadline never wraps the write transaction.
     * A failed or cancelled submit may have committed. Resolve that uncertainty with [findSubmission]
     * using the original key, never by silently retrying or falling back to another writer.
     */
    suspend fun submit(scope: OutboxScope, submission: Submission): SubmissionReceipt {
        check(!targetDb.inTransaction()) { "Outbox authority submit requires its own transaction boundary" }
        val activation = boundedResolver.resolve() ?: throw OutboxWriterUnavailable()
        val target = MigrationBatches(targetDb, writer.resourceId)
        // Keep shared EVENT admission; using the composite writer here would serialize independent keys.
        val gate = DurableTransactionBridge(targetDb, writer, eventOnly = true)
        val message = gate.standalone(write = true) {
            target.requireCurrentActivation(activation)
            gate.verifyAtOwnerExit { target.requireCurrentActivation(activation) }
            DurableClient(targetDb, scope, writer).enqueueComposed(submission)
        }
        return SubmissionReceipt(message.operationId)
    }

    /** Observe the original key under the live target fence. Missing proof is Unknown, not NotFound. */
    suspend fun findSubmission(scope: OutboxScope, key: String): SubmissionLookup =
        findSubmission(scope, key) { true }

    /** Recheck current access after resolving the peer and before revealing either a hit or a miss. */
    suspend fun findSubmission(scope: OutboxScope, key: String, authorize: suspend () -> Boolean): SubmissionLookup {
        check(!targetDb.inTransaction()) { "Outbox authority lookup must not join a caller transaction" }
        return withTimeoutOrNull(AUTHORITY_READ_MILLIS) {
            if (!authorize()) throw CommandDenied()
            val activation = boundedResolver.resolve()
            if (!authorize()) throw CommandDenied()
            if (activation == null) return@withTimeoutOrNull SubmissionLookup.Unknown
            val result = OutboxReader(targetDb, DurableTransactionBridge(targetDb, writer), scope, writer).findSubmission(key, activation)
            if (!authorize()) throw CommandDenied()
            result
        } ?: SubmissionLookup.Unknown
    }

    /** [scope] and [access] come from current authorization. This never polls, redirects, or reads the source's rows. */
    suspend fun status(scope: OutboxScope, operationId: String, access: OutboxReadAccess): OutboxOperationStatus {
        require(operationId.matches(outboxUuid))
        check(!targetDb.inTransaction()) { "Outbox authority status must not join a caller transaction" }
        return withTimeoutOrNull(AUTHORITY_READ_MILLIS) {
            if (!access.allowed(scope, operationId)) return@withTimeoutOrNull OutboxOperationStatus.Forbidden
            val activation = boundedResolver.resolve() ?: return@withTimeoutOrNull OutboxOperationStatus.Unknown
            // The local reader checks current authorization and the live writer fence before serving status.
            OutboxReader(targetDb, DurableTransactionBridge(targetDb, writer), scope, writer)
                .status(operationId, access, activation)
        } ?: OutboxOperationStatus.Unknown
    }

    /** Resolve the current writer on every observation. A handoff is not a business result. */
    suspend fun awaitHandoff(scope: OutboxScope, operationId: String, waitMillis: Long,
        access: OutboxReadAccess): OutboxOperationStatus =
        pollHandoff(waitMillis) { status(scope, operationId, access) }

    /** Observe the whole invocation only at the proven target under its current writer fence. */
    suspend fun fanOutStatus(scope: OutboxScope, invocationId: String, access: OutboxReadAccess): OutboxFanOutStatus =
        OutboxFanOut(targetDb, scope, writer).status(invocationId, access) { boundedResolver.resolve() }

    /** Read the fixed COMMAND targets and their committed results at the verified target only. */
    suspend fun senderResultStatus(scope: OutboxScope, operationId: String, access: OutboxReadAccess): SenderResultPlanStatus =
        SenderTargetResults(targetDb, scope, writer).statusAt(operationId, access) { boundedResolver.resolve() }

    /** Re-prove authority on every read, including the final snapshot at the deadline. */
    suspend fun awaitSenderResults(scope: OutboxScope, operationId: String, waitMillis: Long,
        access: OutboxReadAccess): SenderResultPlanStatus =
        pollResults(waitMillis) { senderResultStatus(scope, operationId, access) }

    suspend fun awaitSenderResult(scope: OutboxScope, operationId: String, targetId: String, waitMillis: Long,
        access: OutboxReadAccess): SenderResultPlanStatus =
        pollTargetResult(targetId, waitMillis) { senderResultStatus(scope, operationId, access) }

    suspend fun awaitFanOutHandoff(scope: OutboxScope, invocationId: String, waitMillis: Long,
        access: OutboxReadAccess): OutboxFanOutStatus =
        pollFanOut(waitMillis) { fanOutStatus(scope, invocationId, access) }

    /** Register trusted COMMAND targets only at the proven writer. Recover uncertain commits by original key. */
    suspend fun registerCommandResults(scope: OutboxScope, key: String, targets: List<InboxResultTarget>,
        retentionUntil: Long): SubmissionReceipt = commandWrite(scope) { register(key, targets, retentionUntil) }

    /** Attach the original CALLBACK wires to the fixed operation without resending or changing the targets. */
    suspend fun enqueueCallbackCommands(scope: OutboxScope, operationId: String,
        commands: List<DurableCommand>): SubmissionReceipt = commandWrite(scope) {
        enqueueCallback(operationId, commands)
    }

    /** Commit QUERY wires and an optional local database effect once under the same writer transaction. */
    suspend fun enqueueQueryCommands(scope: OutboxScope, key: String, commands: List<DurableQueryCommand>,
        retentionUntil: Long, effect: (suspend DbContext.(operationId: String) -> Unit)? = null): SubmissionReceipt =
        commandWrite(scope) { enqueue(key, commands, retentionUntil, effect) }

    /** Query only the authenticated original receiver. Never send or replay from this callback. */
    suspend fun reconcileHandoff(scope: OutboxScope, operationId: String, access: OutboxReadAccess,
        readTrustedProof: suspend (OutboxEvent) -> DeliveryReceipt?): OutboxHandoffReconciliation =
        OutboxReader(targetDb, DurableTransactionBridge(targetDb, writer), scope, writer)
            .reconcileHandoff(operationId, access, readTrustedProof, authority = boundedResolver)

    /** Query the pinned Inbox using the stored identity and deadline. The local conflict check must not block. */
    suspend fun reconcileSenderResult(scope: OutboxScope, operationId: String, targetId: String,
        access: OutboxReadAccess, localConflictAccess: () -> Boolean,
        readTrusted: suspend (InboxResultTarget) -> InboxTargetResult): SenderResultReconciliation =
        SenderTargetResults(targetDb, scope, writer)
            .reconcileAt(operationId, targetId, access, localConflictAccess, readTrusted, boundedResolver)

    /** Return only an exact committed terminal at the proven target. Null never proves non-delivery. */
    suspend fun proveObservedResult(scope: OutboxScope, proof: SenderResultProofRequest,
        access: SenderResultPushAccess): SenderResultPushAck? =
        SenderTargetResults(targetDb, scope, writer).proveAt(proof, access) { boundedResolver.resolve() }

    /** A migrated command may acknowledge handoff only on its pinned active writer. */
    suspend fun observeCommandHandoff(scope: OutboxScope, push: SenderResultPush,
        stillAllowed: () -> Boolean, access: SenderResultPushAccess): CommandHandoffObservation {
        check(!targetDb.inTransaction())
        require(push.operationId.matches(outboxUuid))
        if (!access.allowed(scope, push.operationId, push.receipt.identity)) return CommandHandoffObservation.FORBIDDEN
        val activation = boundedResolver.resolve() ?: return CommandHandoffObservation.UNKNOWN
        return SenderTargetResults(targetDb, scope, writer)
            .handoffAt(push.operationId, push.receipt, stillAllowed, access, activation)
    }

    /** Accept late evidence only at the proven sender. UNKNOWN is never an acknowledgement. */
    suspend fun observePushedResult(scope: OutboxScope, push: SenderResultPush,
        localConflictAccess: () -> Boolean, access: SenderResultPushAccess): SenderResultReconciliation {
        check(!targetDb.inTransaction()) { "Resolve RESULT authority outside the writer transaction" }
        require(push.operationId.matches(outboxUuid))
        if (!access.allowed(scope, push.operationId, push.receipt.identity)) return SenderResultReconciliation.FORBIDDEN
        val activation = boundedResolver.resolve() ?: return SenderResultReconciliation.UNKNOWN
        return SenderTargetResults(targetDb, scope, writer)
            .observeAt(push.operationId, push.receipt, localConflictAccess, access, activation)
    }

    /** Resolve before running the command. A lost reply must be queried by the same key via [lookupRecoveryAudit]. */
    suspend fun replay(scope: OutboxScope, command: OutboxRecoveryCommand, actor: String,
        authorize: suspend () -> Boolean): CommandReceipt {
        val recovery = OutboxRecovery(targetDb, scope, writer)
        recovery.validateLookup(command, actor)
        if (!authorize()) throw CommandDenied()
        val activation = boundedResolver.resolve() ?: throw OutboxWriterUnavailable()
        val target = MigrationBatches(targetDb, writer.resourceId)
        return recovery.replayAt(command, actor, authorize) { target.requireCurrentActivation(activation) }
    }

    private suspend fun commandWrite(scope: OutboxScope,
        write: suspend EnlistedSenderCommands.() -> EnlistedMessage): SubmissionReceipt {
        check(!targetDb.inTransaction()) { "Outbox authority write requires its own transaction boundary" }
        val message = prepareOutbox(targetDb, scope) { it.commands.write() }
        return SubmissionReceipt(message.operationId)
    }

    internal suspend fun <R> prepareOutbox(context: DbContext, scope: OutboxScope,
        block: suspend DbContext.(EnlistedRoutedOutbox) -> R): R {
        val bridge = DurableTransactionBridge(targetDb, writer)
        return bridge.routed(context, this, scope, boundedResolver::resolve, {
            val lifetime = bridge.outboxLifetime()
            EnlistedRoutedOutbox(DurableClient(targetDb, scope, writer),
                EnlistedSenderCommands(SenderTargetResults(targetDb, scope, writer), lifetime),
                OutboxFanOutEnlistment(OutboxFanOut(targetDb, scope, writer), lifetime), lifetime)
        }, block)
    }

    /** Prove the fixed target before opening a fan-out transaction. Resolve an ambiguous commit by its original key. */
    suspend fun <R> fanOutTransaction(scope: OutboxScope, block: suspend DbContext.(OutboxFanOutEnlistment) -> R): R =
        prepareOutbox(targetDb, scope) { block(it.fanOut) }

    /**
     * Read an exact recovery audit only on the proven target. Supply the caller scope and actor from
     * trusted authentication; [authorize] must check current access to this command in that scope.
     * Denial throws [CommandDenied]. An unavailable proof or writer is [AuthorityLookup.Unknown],
     * never a miss or a reason to retry the command.
     */
    suspend fun lookupRecoveryAudit(scope: OutboxScope, command: OutboxRecoveryCommand, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<OutboxRecoveryAudit> {
        val recovery = OutboxRecovery(targetDb, scope, writer)
        recovery.validateLookup(command, actor)
        if (!authorize()) throw CommandDenied()
        val audit = authorityRead {
            val activation = boundedResolver.resolve() ?: return@authorityRead AuthorityLookup.Unknown
            recovery.auditAtWriter(command, actor, activation)?.let { AuthorityLookup.Found(it) } ?: AuthorityLookup.NotFound
        }
        if (!authorize()) throw CommandDenied()
        return audit
    }

    /** Authorize the actor's scoped audit, not just one operation. No command arguments are required. */
    suspend fun lookupRecoveryAudit(scope: OutboxScope, commandId: String, actor: String,
        authorize: suspend () -> Boolean): AuthorityLookup<OutboxRecoveryAudit> =
        OutboxRecovery(targetDb, scope, writer).lookupAuditAt(commandId, actor, authorize) {
            boundedResolver.resolve()
        }
}

/** Scoped enqueue capabilities, usable only by the owner of the prepared target transaction. */
class EnlistedRoutedOutbox internal constructor(private val events: DurableClient,
    val commands: EnlistedSenderCommands, val fanOut: OutboxFanOutEnlistment,
    private val checkLifetime: suspend () -> Unit) {
    suspend fun enqueueEvent(submission: Submission): EnlistedMessage {
        checkLifetime()
        return events.enqueueComposed(submission)
    }

    /** Reserve the exact trusted recovery envelope with its parent under the proven V055 writer. */
    suspend fun enqueueWithContinuation(parent: Submission, continuation: Submission): EnlistedMessage {
        checkLifetime()
        return events.enqueueWithContinuation(parent, continuation)
    }

    /** The host authorizes the transition. The local effect runs only on first redemption. */
    suspend fun enqueueContinuation(parentOperationId: String, submission: Submission,
        apply: suspend DbContext.(EnlistedMessage) -> Unit = {}): EnlistedMessage {
        checkLifetime()
        return events.enqueueContinuation(parentOperationId, submission, apply)
    }
}

/** Resolve once before opening the transaction. Only the owning job, exact route and scope may JOIN. */
suspend fun <R> DbContext.transaction(authority: OutboxAuthorityRead, scope: OutboxScope,
    block: suspend DbContext.(EnlistedRoutedOutbox) -> R): R = authority.prepareOutbox(this, scope, block)

/** Bound the activation query separately from any subsequent writer transaction. */
private class BoundedActivationRead(private val db: DbContext) : DbContext by db {
    override suspend fun fetchAll(sql: String, params: Map<String, Any?>): List<Row> {
        check(!db.inTransaction())
        return db.transaction {
            limitOutboxReadStatements()
            fetchAll(sql, params)
        }
    }
}

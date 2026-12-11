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
    readSourceRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
) {
    init { require(plan.outboxManaged) }

    private val writer = OutboxWriter(plan.targetResource, plan.targetEpoch)
    private val resolver = MigrationAuthorityResolver(plan, manifestVersion, plan.sourceSnapshotDigest,
        readSourceRetirement, MigrationBatches(targetDb, plan.targetResource)::activation)
    private val boundedResolver = MigrationAuthorityResolver(plan, manifestVersion, plan.sourceSnapshotDigest,
        readSourceRetirement, MigrationBatches(BoundedActivationRead(targetDb), plan.targetResource)::activation)

    /**
     * Submit once, only after proving authority. The proof deadline never wraps the write transaction.
     * A failed or cancelled submit may have committed. Resolve that uncertainty with [findSubmission]
     * using the original key, never by silently retrying or falling back to another writer.
     */
    suspend fun submit(scope: OutboxScope, submission: Submission): SubmissionReceipt {
        check(!targetDb.inTransaction()) { "Outbox authority submit requires its own transaction boundary" }
        if (resolver.resolve() == null) throw OutboxWriterUnavailable()
        return DurableClient(targetDb, scope, writer).submit(submission)
    }

    /** Observe the original key under the live target fence. Missing proof is Unknown, not NotFound. */
    suspend fun findSubmission(scope: OutboxScope, key: String): SubmissionLookup {
        check(!targetDb.inTransaction()) { "Outbox authority lookup must not join a caller transaction" }
        return withTimeoutOrNull(AUTHORITY_READ_MILLIS) {
            if (resolver.resolve() == null) return@withTimeoutOrNull SubmissionLookup.Unknown
            DurableClient(targetDb, scope, writer).findSubmission(key)
        } ?: SubmissionLookup.Unknown
    }

    /** [scope] and [access] come from current authorization. This never polls, redirects, or reads the source's rows. */
    suspend fun status(scope: OutboxScope, operationId: String, access: OutboxReadAccess): OutboxOperationStatus {
        require(operationId.matches(outboxUuid))
        check(!targetDb.inTransaction()) { "Outbox authority status must not join a caller transaction" }
        return withTimeoutOrNull(AUTHORITY_READ_MILLIS) {
            if (!access.allowed(scope, operationId)) return@withTimeoutOrNull OutboxOperationStatus.Forbidden
            if (resolver.resolve() == null) return@withTimeoutOrNull OutboxOperationStatus.Unknown
            // The local reader checks current authorization and the live writer fence before serving status.
            DurableClient(targetDb, scope, writer).status(operationId, access)
        } ?: OutboxOperationStatus.Unknown
    }

    /** Observe the whole invocation only at the proven target under its current writer fence. */
    suspend fun fanOutStatus(scope: OutboxScope, invocationId: String, access: OutboxReadAccess): OutboxFanOutStatus =
        OutboxFanOut(targetDb, scope, writer).status(invocationId, access) { boundedResolver.resolve() != null }

    /** Read the fixed COMMAND targets and their committed results at the verified target only. */
    suspend fun senderResultStatus(scope: OutboxScope, operationId: String, access: OutboxReadAccess): SenderResultPlanStatus =
        SenderTargetResults(targetDb, scope, writer).statusAt(operationId, access) { boundedResolver.resolve() != null }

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
            if (boundedResolver.resolve() == null) return@authorityRead AuthorityLookup.Unknown
            recovery.auditAtWriter(command, actor)?.let { AuthorityLookup.Found(it) } ?: AuthorityLookup.NotFound
        }
        if (!authorize()) throw CommandDenied()
        return audit
    }
}

/** Give the existing activation lookup a server-side deadline without changing other authority paths. */
private class BoundedActivationRead(private val db: DbContext) : DbContext by db {
    override suspend fun fetchAll(sql: String, params: Map<String, Any?>): List<Row> {
        check(!db.inTransaction())
        return db.transaction {
            limitOutboxReadStatements()
            fetchAll(sql, params)
        }
    }
}

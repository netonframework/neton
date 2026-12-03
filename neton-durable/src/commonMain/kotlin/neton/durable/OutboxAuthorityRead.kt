package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import neton.database.api.DbContext

/**
 * Short operational status at the original Outbox target. Construct from trusted deployment configuration
 * and bind [targetDb] to the target primary. Obtain the source receipt from an authenticated pinned source
 * lookup; the activation and status are read locally from the same target. Do not bind from request data.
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
}

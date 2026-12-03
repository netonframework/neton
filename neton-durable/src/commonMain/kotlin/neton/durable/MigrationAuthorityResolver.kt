package neton.durable

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * Resolve an original, deployment-pinned cutover, not a request-selected plan or endpoint. Both lookups
 * must read committed evidence from their respective authenticated, pinned primaries (for example,
 * [MigrationBatches.retirement] and [MigrationBatches.activation]), without following redirects or using
 * cached receipts. Receipt field checks do not authenticate a peer. Lookups must honor cancellation.
 */
class MigrationAuthorityResolver(
    private val plan: MigrationCutoverPlan,
    private val manifestVersion: Long,
    private val manifestDigest: String,
    private val readSourceRetirement: suspend (MigrationCutoverPlan) -> MigrationRetirementReceipt?,
    private val readTargetActivation: suspend (MigrationCutoverPlan, Long, String) -> MigrationActivationReceipt?,
) {
    init {
        require(listOf(plan.migration, plan.sourceResource, plan.targetResource).all { it.length in 1..128 })
        require(plan.sourceResource != plan.targetResource && plan.sourceEpoch >= 0 && plan.targetEpoch >= 0)
        require(receiptId.matches(plan.targetIncarnation) && digest.matches(plan.planDigest) &&
            digest.matches(plan.sourceSnapshotDigest) && digest.matches(manifestDigest) && manifestVersion >= 0)
        require(!plan.outboxManaged || manifestDigest == plan.sourceSnapshotDigest)
    }

    /**
     * Re-read both stores once under a shared deadline. Null means no verified target authority; it never
     * authorizes a fallback to the source. The returned evidence does not replace the target's current fence.
     */
    suspend fun resolve(): MigrationActivationReceipt? = try {
        withTimeoutOrNull(AUTHORITY_READ_MILLIS) {
            val retirement = readSourceRetirement(plan) ?: return@withTimeoutOrNull null
            if (retirement.plan != plan || !receiptId.matches(retirement.receiptId) ||
                (plan.outboxManaged && retirement.outboxManifest != manifestDigest)) return@withTimeoutOrNull null

            readTargetActivation(plan, manifestVersion, manifestDigest)?.takeIf {
                it.plan == plan && it.retirementId == retirement.receiptId && receiptId.matches(it.receiptId) &&
                    it.manifestVersion == manifestVersion && it.manifestDigest == manifestDigest
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private companion object {
        val digest = Regex("[0-9a-f]{64}")
        val receiptId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

internal const val AUTHORITY_READ_MILLIS = 3_000L

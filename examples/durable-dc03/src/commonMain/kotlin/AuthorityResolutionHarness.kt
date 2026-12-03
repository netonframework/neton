import neton.durable.MigrationActivationReceipt
import neton.durable.MigrationAuthorityResolver
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationRetirementReceipt
import kotlin.coroutines.cancellation.CancellationException

/** Invoke explicitly in the fixture or a standalone harness. No network, database, sleep or wall-clock assertions. */
internal suspend fun verifyAuthorityResolution() {
    val digest = "a".repeat(64)
    val plan = MigrationCutoverPlan("cutover", "b".repeat(64), "source", 1, "target",
        "00000000-0000-4000-8000-000000000001", 2, digest, outboxManaged = true)
    val retirement = MigrationRetirementReceipt(plan, "00000000-0000-4000-8000-000000000002", digest)
    val activation = MigrationActivationReceipt(plan, retirement.receiptId,
        "00000000-0000-4000-8000-000000000003", 2, digest)
    var source: MigrationRetirementReceipt? = null
    var target: MigrationActivationReceipt? = activation
    var targetReads = 0
    fun newResolver() = MigrationAuthorityResolver(plan, 2, digest, { source }, { _, _, _ ->
        targetReads++
        target
    })
    val resolver = newResolver()
    check(resolver.resolve() == null && targetReads == 0)
    source = retirement.copy(outboxManifest = null)
    check(resolver.resolve() == null && targetReads == 0)
    source = retirement.copy(plan = plan.copy(sourceEpoch = 0))
    check(resolver.resolve() == null && targetReads == 0)
    source = retirement
    target = null
    check(resolver.resolve() == null && targetReads == 1)
    val wrongReceipt = "00000000-0000-4000-8000-000000000004"
    for (invalid in listOf(
        activation.copy(plan = plan.copy(targetResource = "alternate")),
        activation.copy(plan = plan.copy(targetIncarnation = wrongReceipt)),
        activation.copy(plan = plan.copy(targetEpoch = 1)),
        activation.copy(plan = plan.copy(planDigest = "c".repeat(64))),
        activation.copy(manifestVersion = 1),
        activation.copy(manifestDigest = "c".repeat(64)),
        activation.copy(retirementId = wrongReceipt),
        activation.copy(receiptId = "invalid"),
    )) {
        target = invalid
        check(resolver.resolve() == null)
    }
    target = activation
    check(resolver.resolve() == activation)
    check(newResolver().resolve() == activation)
    target = null
    check(resolver.resolve() == null) // A previous success is not a cache or a fallback.

    val unreachable = MigrationAuthorityResolver(plan, 2, digest, { retirement }, { _, _, _ -> error("unreachable") })
    check(unreachable.resolve() == null)
    val cancelled = MigrationAuthorityResolver(plan, 2, digest, { throw CancellationException("cancelled") },
        { _, _, _ -> activation })
    check(runCatching { cancelled.resolve() }.exceptionOrNull() is CancellationException)
}

import kotlinx.serialization.json.Json
import neton.durable.CommandDenied
import neton.durable.ResultEvidenceAudit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import neton.database.api.DbContext
import neton.durable.AsyncInbox
import neton.durable.AsyncInboxRejected
import neton.durable.AsyncInboxState
import neton.durable.AsyncInboxTerminalSink
import neton.durable.AuthorityLookup
import neton.durable.CommittedDelivery
import neton.durable.DeliveryIdentity
import neton.durable.InboxMigration
import neton.durable.InboxAuthorityRead
import neton.durable.InboxMove
import neton.durable.InboxProfile
import neton.durable.InboxScope
import neton.durable.InboxUnavailable
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatchConflict
import neton.durable.MigrationBatches
import neton.durable.MigrationGroupMember
import neton.durable.MigrationRetirementReceipt
import neton.durable.MultiResourceMigration
import neton.durable.PostgresResultOutbox
import neton.durable.ResultDeliveryState
import neton.durable.ResultDeliverySummary
import neton.durable.SenderResultPush
import neton.durable.transaction

/** Control the real HTTP fixture's existing Inbox and queue; never rewrite its business data. */
internal suspend fun resultInboxCutover(source: DbContext, target: DbContext, activate: Boolean, migrationId: String? = null) {
    val scope = InboxScope("dc03", "local", "orders", "ledger")
    val incarnation = "e213037c-4599-4f31-9dae-1a1ec4a26d0c"
    val move = InboxMove(scope, InboxProfile.ASYNC, migrationId ?: "result-http-cutover", "result-source", 1,
        "result-target", 2, incarnation)
    val from = InboxMigration(source, move.sourceResource, move.sourceEpoch)
    val to = InboxMigration(target, move.targetResource, move.targetEpoch, incarnation)
    val plan = from.freeze(move, "source-controller", 120_000)
    to.reserve(plan, "target-controller", 120_000)
    suspend fun controller(db: DbContext, resource: String, originalToken: String): MigrationAuthority {
        val original = MigrationAuthority(move.migration, plan.cutover.planDigest, originalToken)
        if (!activate) return original
        val current = db.fetchAll("""
            SELECT controller_token,phase,controller_until>clock_timestamp() AS live
            FROM nd_migration_control WHERE resource_id=:resource AND migration_id=:migration AND plan_digest=:digest
        """.trimIndent(), mapOf("resource" to resource, "migration" to move.migration,
            "digest" to plan.cutover.planDigest)).single()
        val authority = original.copy(controllerToken = current.string("controller_token"))
        if (current.string("phase") != "FROZEN") return authority
        val batches = MigrationBatches(db, resource)
        return if (current.boolean("live")) {
            batches.renewController(authority, 120_000)
            authority
        } else {
            batches.takeover(authority, 120_000)
        }
    }
    val sourceOwner = controller(source, move.sourceResource, "source-controller")
    val targetOwner = controller(target, move.targetResource, "target-controller")
    val page = checkNotNull(from.exportPage(plan, 0, 1))
    check(page.rowCount == 1 && "\"result_delivery\"" in page.rows && from.exportPage(plan, 1, 1) == null)
    val batch = MigrationBatch("result-page", page.digest, 0, 0, 1)
    val copied = to.copy(targetOwner, plan, batch, page)
    check(copied.manifestVersion == 1L && copied.cursor == 1L && to.verify(targetOwner, plan, 1))
    if (activate) {
        val sourceResult = source.fetchAll("""
            SELECT receipt_id::text AS receipt_id,state,attempts,last_failure,to_jsonb(q)->>'recovery_audit' AS audit
            FROM nd_async_result_outbox q
        """.trimIndent()).single()
        val original = sourceResult.string("receipt_id")
        val expectedState = when (sourceResult.string("state")) {
            "NEEDS_ATTENTION" -> ResultDeliveryState.NEEDS_ATTENTION
            "CONFIRMED" -> ResultDeliveryState.CONFIRMED
            else -> ResultDeliveryState.PENDING
        }
        val expectedSummary = when (expectedState) {
            ResultDeliveryState.NEEDS_ATTENTION -> ResultDeliverySummary(0, 0, 0, 1)
            ResultDeliveryState.CONFIRMED -> ResultDeliverySummary(0, 0, 1, 0)
            else -> ResultDeliverySummary(1, 0, 0, 0)
        }
        val missing = "00000000-0000-4000-8000-000000000000"
        val routed = InboxAuthorityRead(target, plan, 1, from::retirement)
        val audit = sourceResult.stringOrNull("audit")?.let { Json.decodeFromString<ResultEvidenceAudit>(it) }
        check(routed.lookupResultAudit(original) { true } == AuthorityLookup.Unknown)
        suspend fun checkSummary() {
            val found = routed.lookupResultSummary()
            check(found is AuthorityLookup.Found)
            val summary = found.value
            if (expectedState == ResultDeliveryState.CONFIRMED) check(summary.oldestUnconfirmedAgeMillis == null)
            else check(checkNotNull(summary.oldestUnconfirmedAgeMillis) >= 0)
            check(summary.copy(oldestUnconfirmedAgeMillis = null) == expectedSummary)
        }
        check(routed.lookupResultDelivery(original) == AuthorityLookup.Unknown)
        check(routed.awaitResultDelivery(original, 0) { true } == AuthorityLookup.Unknown)
        check(routed.lookupResultSummary() == AuthorityLookup.Unknown)
        val retirement = from.retire(sourceOwner, plan, to::reservation)
        check(routed.lookupResultDelivery(missing) == AuthorityLookup.Unknown)
        check(routed.lookupResultSummary() == AuthorityLookup.Unknown)
        if (audit != null) {
            target.execute("CREATE SEQUENCE changed_after_activation")
            target.execute("""
                CREATE FUNCTION change_installed_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_async_inbox SET result='changed after opening' WHERE result IS NOT NULL;
                    IF NOT FOUND THEN RAISE EXCEPTION 'terminal missing'; END IF;
                    PERFORM nextval('changed_after_activation');
                    RETURN NEW;
                END $$
            """.trimIndent())
            target.execute("""
                CREATE TRIGGER change_installed_receipt AFTER UPDATE OF phase ON nd_migration_control
                FOR EACH ROW WHEN (NEW.phase='ACTIVATED') EXECUTE FUNCTION change_installed_receipt()
            """.trimIndent())
            try {
                to.activate(targetOwner, plan, 1, from::retirement)
                error("Changed terminal was activated")
            } catch (_: MigrationBatchConflict) {
                check(target.fetchAll("""
                    SELECT is_called AND NOT EXISTS (SELECT FROM nd_migration_activation)
                      AND NOT EXISTS (SELECT FROM nd_inbox_cutover WHERE opened)
                      AND NOT EXISTS (SELECT FROM nd_migration_control WHERE phase<>'FROZEN') AS rolled_back
                    FROM changed_after_activation
                """.trimIndent()).single().boolean("rolled_back"))
            }
            check(routed.lookupResultDelivery(original) == AuthorityLookup.Unknown)
            target.execute("DROP TRIGGER change_installed_receipt ON nd_migration_control")
            target.execute("DROP FUNCTION change_installed_receipt()")
            target.execute("DROP SEQUENCE changed_after_activation")
            println("DC-47 Inbox PASS: post-phase terminal drift leaves the verified target closed")
        }
        val receipt = to.activate(targetOwner, plan, 1, from::retirement)
        check(receipt.retirementId == retirement.receiptId && to.activate(targetOwner, plan, 1, from::retirement) == receipt)
        val result = routed.lookupResultDelivery(original)
        check(result is AuthorityLookup.Found && result.value.state == expectedState &&
            result.value.attempts == sourceResult.int("attempts") &&
            result.value.lastFailure?.name == sourceResult.stringOrNull("last_failure"))
        check(routed.lookupResultDelivery(missing) == AuthorityLookup.NotFound)
        check(routed.awaitResultDelivery(original, 0) { true } == result)
        if (expectedState == ResultDeliveryState.PENDING) {
            var checks = 0
            expectInboxFailure<CommandDenied> {
                routed.awaitResultDelivery(original, 5_000) { ++checks < 4 }
            }
            check(checks == 4)
        } else check(routed.awaitResultDelivery(original, 5_000) { true } == result)
        if (audit != null) {
            check(routed.lookupResultAudit(original) { true } == AuthorityLookup.Found(audit))
            check(routed.lookupResultAudit(missing) { true } == AuthorityLookup.NotFound)
            var allowed = true
            val revoking = InboxAuthorityRead(target, plan, 1) {
                allowed = false
                from.retirement(it)
            }
            expectInboxFailure<CommandDenied> { revoking.lookupResultAudit(original) { allowed } }
            check(InboxAuthorityRead(target, plan, 2, from::retirement).lookupResultAudit(original) { true } ==
                AuthorityLookup.Unknown)
        }
        checkSummary()
        check(InboxAuthorityRead(target, plan, 2, from::retirement).lookupResultSummary() == AuthorityLookup.Unknown)
        coroutineScope {
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val locker = async {
                target.transaction {
                    fetchAll("""
                        SELECT pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
                            'neton-inbox-v1','dc03','local','orders','ledger')::text,0))::text AS held
                    """.trimIndent())
                    held.complete(Unit)
                    release.await()
                }
            }
            try {
                held.await()
                check(MigrationBatches(target, move.targetResource).activation(plan.cutover, 1,
                    plan.cutover.sourceSnapshotDigest) == receipt)
                check(routed.lookupResultSummary() == AuthorityLookup.Unknown)
                check(routed.lookupResultDelivery(original) == AuthorityLookup.Unknown)
                if (audit != null) check(routed.lookupResultAudit(original) { true } == AuthorityLookup.Unknown)
            } finally {
                release.complete(Unit)
            }
            locker.await()
        }
        checkSummary()
        val unavailable = InboxAuthorityRead(target, plan, 1) { null }
        check(unavailable.lookupResultDelivery(original) == AuthorityLookup.Unknown)
        check(unavailable.lookupResultSummary() == AuthorityLookup.Unknown)
        println("RESULT authority summary PASS: active target preserves delivery state; missing or stale proof remains UNKNOWN")
        println("RESULT authority contention PASS: valid receipt cannot bypass exclusive Inbox gate; original backlog becomes visible again")
    }
}

/** Run against two fresh PostgreSQL databases with both Inbox schemas and V018 installed. */
internal suspend fun inboxMigrationHarness(source: DbContext, target: DbContext) {
    val incarnation = "bba77e48-701b-46b4-a039-923a06594785"
    val deadline = 4_000_000_000L
    val retired = mutableMapOf<MigrationGroupMember, MigrationRetirementReceipt>()
    for (profile in InboxProfile.entries) {
        val scope = InboxScope("fixture-inbox-${profile.name}", "tenant", "sender", "receiver")
        val move = InboxMove(scope, profile, "fixture-inbox", "source-${profile.name}", 1,
            "target-${profile.name}", 2, incarnation)
        val from = InboxMigration(source, move.sourceResource, move.sourceEpoch)
        val to = InboxMigration(target, move.targetResource, move.targetEpoch, incarnation)
        fun id(message: String, invocation: String) = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source,
            scope.target, message, invocation, "a".repeat(64))
        val canonical = id("z-canonical", "invocation")
        val alias = id("a-alias", "invocation")
        val pending = id("b-pending", "pending")
        val failed = id("c-failed", "failed")
        val queue = if (profile == InboxProfile.ASYNC &&
            source.fetchAll("SELECT to_regclass('nd_async_result_outbox') IS NOT NULL AS installed").single().boolean("installed"))
            PostgresResultOutbox(source, scope) else null
        val asyncFrom = AsyncInbox(source, scope, queue?.let {
            AsyncInboxTerminalSink { tx, receipt ->
                it.enqueue(tx, SenderResultPush("bba77e48-701b-46b4-a039-923a06594786", receipt), deadline)
            }
        })
        val asyncTo = AsyncInbox(target, scope)
        val syncFrom = CommittedDelivery(source)
        val syncTo = CommittedDelivery(target)
        var effects = 0
        if (profile == InboxProfile.ASYNC) {
            asyncFrom.accept(canonical, deadline, "original")
            asyncFrom.accept(alias, deadline, "original")
            check(asyncFrom.processNext { _, payload -> effects++; "$payload-result" })
            asyncFrom.accept(failed, deadline, "reject")
            check(asyncFrom.processNextDeciding(60_000) { _, _ -> throw AsyncInboxRejected("DECLINED") })
            asyncFrom.accept(pending, deadline, "resume")
        } else {
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val effect = async {
                    syncFrom.receive(canonical, deadline) { entered.complete(Unit); release.await(); effects++ }
                }
                entered.await()
                try {
                    expectInboxFailure<InboxUnavailable> { from.freeze(move, "source-token", 120_000) }
                } finally {
                    release.complete(Unit)
                }
                effect.await()
            }
            syncFrom.receive(alias, deadline) { error("alias repeated the effect") }
        }
        val identities = if (profile == InboxProfile.ASYNC) listOf(canonical, alias, failed, pending) else listOf(canonical, alias)
        val asyncReceipts = if (profile == InboxProfile.ASYNC) identities.map { asyncFrom.lookup(it, deadline) } else emptyList()
        val syncReceipts = if (profile == InboxProfile.COMMITTED) identities.map { syncFrom.lookup(it, deadline) } else emptyList()
        val returnIdentity = if (queue != null) {
            val receipt = checkNotNull(asyncReceipts.first()).receiptId
            val args = mapOf("id" to receipt)
            check(source.execute("""
                UPDATE nd_async_result_outbox SET state='LEASED',attempts=1,lease_token=gen_random_uuid(),
                  lease_until=clock_timestamp()+interval '1 minute' WHERE receipt_id=CAST(:id AS uuid)
            """.trimIndent(), args) == 1L)
            expectInboxFailure<MigrationBatchConflict> { from.freeze(move, "source-token", 120_000) }
            check(asyncFrom.lookup(canonical, deadline) == asyncReceipts.first())
            source.execute("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp() WHERE receipt_id=CAST(:id AS uuid)", args)
            args
        } else null
        val plan = from.freeze(move, "source-token", 120_000)
        check(from.freeze(move, "source-token", 120_000) == plan)
        to.reserve(plan, "target-token", 120_000)
        suspend fun unavailable() {
            if (profile == InboxProfile.ASYNC) {
                expectInboxFailure<InboxUnavailable> { asyncFrom.accept(pending, deadline, "resume") }
                expectInboxFailure<InboxUnavailable> { asyncTo.lookup(pending, deadline) }
                expectInboxFailure<InboxUnavailable> { asyncTo.processNextDeciding(100) { _, _ -> error("standby claimed") } }
            } else {
                expectInboxFailure<InboxUnavailable> { syncFrom.receive(canonical, deadline) { error("source wrote") } }
                expectInboxFailure<InboxUnavailable> { syncTo.lookup(canonical, deadline) }
            }
        }
        unavailable()
        val sourceAuthority = MigrationAuthority(move.migration, plan.cutover.planDigest, "source-token")
        val targetAuthority = sourceAuthority.copy(controllerToken = "target-token")
        expectInboxFailure<MigrationBatchConflict> { to.verify(targetAuthority, plan, 0) }
        suspend fun blockedRetirement() {
            expectInboxFailure<MigrationBatchConflict> { from.retire(sourceAuthority, plan, to::reservation) }
            check(from.retirement(plan) == null)
            unavailable()
        }
        blockedRetirement()
        var cursor = 0L
        var version = 0L
        var injected = false
        while (true) {
            val page = from.exportPage(plan, cursor, 1) ?: break
            val batch = MigrationBatch("page-$cursor", page.digest, version, cursor, cursor + page.rowCount)
            if (returnIdentity != null && !injected && "\"result_delivery\"" in page.rows) {
                val before = target.fetchAll("SELECT count(*) AS n FROM nd_async_result_outbox").single().long("n")
                target.execute("""
                    CREATE FUNCTION fail_result_copy() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'result copy fixture rollback'; END; $$
                """.trimIndent())
                target.execute("""
                    CREATE TRIGGER fail_result_copy BEFORE INSERT ON nd_async_result_outbox
                    FOR EACH ROW EXECUTE FUNCTION fail_result_copy()
                """.trimIndent())
                expectInboxFailure<Exception> { to.copy(targetAuthority, plan, batch, page) }
                check(target.fetchAll("SELECT count(*) AS n FROM nd_async_inbox").single().long("n") == cursor)
                check(target.fetchAll("SELECT cursor_pos FROM nd_migration_control").single().long("cursor_pos") == cursor)
                check(target.fetchAll("SELECT count(*) AS n FROM nd_migration_batch").single().long("n") == version)
                check(target.fetchAll("SELECT count(*) AS n FROM nd_async_result_outbox").single().long("n") == before)
                target.execute("DROP TRIGGER fail_result_copy ON nd_async_result_outbox")
                target.execute("DROP FUNCTION fail_result_copy()")
                injected = true
            }
            val receipt = to.copy(targetAuthority, plan, batch, page)
            check(to.copy(targetAuthority, plan, batch, page) == receipt)
            cursor = receipt.cursor
            version = receipt.manifestVersion
        }
        blockedRetirement()
        check(cursor == identities.size.toLong() && to.verify(targetAuthority, plan, version))
        expectInboxFailure<MigrationBatchConflict> {
            MigrationBatches(source, move.sourceResource).retire(sourceAuthority, plan.cutover,
                MigrationBatches(target, move.targetResource)::reservation)
        }
        expectInboxFailure<MigrationBatchConflict> { to.reservation(plan, "f".repeat(64)) }
        val resource = mapOf("resource" to move.targetResource)
        suspend fun changeControl(change: String) {
            check(target.execute("UPDATE nd_migration_control SET $change WHERE resource_id=:resource", resource) == 1L)
        }
        changeControl("verified_version=NULL,verified_digest=NULL")
        blockedRetirement()
        check(to.verify(targetAuthority, plan, version))
        changeControl("cursor_pos=cursor_pos+1")
        blockedRetirement()
        changeControl("cursor_pos=cursor_pos-1")
        val table = if (profile == InboxProfile.ASYNC) "nd_async_inbox" else "nd_dc03_inbox"
        for (store in listOf(target, source)) {
            suspend fun changeDigest(value: String) {
                check(store.execute("UPDATE $table SET digest=:digest WHERE namespace=:ns AND invocation_id=:id",
                    mapOf("digest" to value.repeat(64), "ns" to scope.namespace,
                        "id" to if (profile == InboxProfile.ASYNC) "pending" else "invocation")) ==
                    if (profile == InboxProfile.ASYNC) 1L else 2L)
            }
            changeDigest("b")
            blockedRetirement()
            changeDigest("a")
        }
        expectInboxFailure<MigrationBatchConflict> { to.activate(targetAuthority, plan, version, from::retirement) }
        val retirement = from.retire(sourceAuthority, plan, to::reservation)
        check(retirement == from.retirement(plan))
        expectInboxFailure<MigrationBatchConflict> {
            to.activate(targetAuthority, plan, version) { retirement.copy(outboxManifest = plan.cutover.sourceSnapshotDigest) }
        }
        check(target.fetchAll("SELECT 1 FROM nd_migration_activation WHERE resource_id=:resource", resource).isEmpty())
        val activation = to.activate(targetAuthority, plan, version, from::retirement)
        suspend fun replay() = to.activate(targetAuthority, plan, version) { error("replay polled retired source") }
        check(replay() == activation)
        retired[MigrationGroupMember(plan.cutover, version, plan.cutover.sourceSnapshotDigest)] = retirement
        if (retired.size == 2) {
            val group = MultiResourceMigration(target, retired.keys.toList())
            val barrier = checkNotNull(group.authorize { requested -> retired.values.single { it.plan == requested } })
            expectInboxFailure<MigrationBatchConflict> { to.activateGrouped(targetAuthority, plan, version, barrier) }
            check(replay() == activation)
        }
        check(from.retire(sourceAuthority, plan) { error("retirement replay consulted target") } == from.retirement(plan))
        val routed = InboxAuthorityRead(target, plan, version, from::retirement)
        suspend fun aliasStatus() = if (profile == InboxProfile.ASYNC) routed.lookupAsync(alias, deadline)
            else routed.lookupCommitted(alias, deadline)
        val originalAlias = aliasStatus()
        check(originalAlias == AuthorityLookup.Found(if (profile == InboxProfile.ASYNC) asyncReceipts[1] else syncReceipts[1]))
        suspend fun lookup(reader: InboxAuthorityRead, key: DeliveryIdentity, access: suspend () -> Boolean) =
            if (profile == InboxProfile.ASYNC) reader.lookupAsync(key, deadline, access)
            else reader.lookupCommitted(key, deadline, access)
        val missing = id("missing", "missing")
        val changed = alias.copy(requestDigest = "b".repeat(64))
        var reads = 0
        val counted = InboxAuthorityRead(target, plan, version) { reads++; from.retirement(it) }
        for (store in listOf(source, target)) {
            store.transaction {
                expectInboxFailure<IllegalStateException> { lookup(counted, alias) { true } }
                expectInboxFailure<IllegalStateException> { replay() }
            }
        }
        expectInboxFailure<IllegalArgumentException> { lookup(counted, alias.copy(tenant = "foreign")) { true } }
        expectInboxFailure<CommandDenied> { lookup(counted, alias) { false } }
        check(reads == 0)
        suspend fun revoked(key: DeliveryIdentity) {
            var checks = 0
            expectInboxFailure<CommandDenied> { lookup(counted, key) { ++checks < 3 } }
            check(checks == 3)
        }
        for (key in listOf(alias, missing, changed)) revoked(key)
        check(reads == 3)
        suspend fun rejectBeforeEntry(route: InboxAuthorityRead) {
            if (profile == InboxProfile.ASYNC) {
                target.transaction(route, asyncTo) { throw AssertionError("Unverified async JOIN entered") }
            } else {
                target.transaction(route, syncTo) { throw AssertionError("Unverified committed JOIN entered") }
            }
        }
        expectInboxFailure<InboxUnavailable> {
            rejectBeforeEntry(InboxAuthorityRead(target, plan, version + 1, from::retirement))
        }
        suspend fun incomplete() {
            expectInboxFailure<InboxUnavailable> { rejectBeforeEntry(routed) }
            for (key in listOf(canonical, alias, missing, changed))
                check(lookup(routed, key) { true } == AuthorityLookup.Unknown)
            revoked(alias)
            expectInboxFailure<MigrationBatchConflict> { replay() }
        }
        changeControl("cursor_pos=cursor_pos+1")
        incomplete()
        changeControl("cursor_pos=cursor_pos-1")
        suspend fun firstCursor(value: Long) {
            check(target.execute("""
                UPDATE nd_migration_batch SET cursor_before=:value
                WHERE resource_id=:resource AND manifest_version=1
            """.trimIndent(), resource + ("value" to value)) == 1L)
        }
        firstCursor(-1)
        incomplete()
        firstCursor(0)
        check(replay() == activation && aliasStatus() == originalAlias)
        val beforeJoin = reads
        if (profile == InboxProfile.ASYNC) {
            target.transaction(counted, asyncTo) { staged ->
                target.transaction(counted, asyncTo) { joined -> check(joined === staged) }
                staged.enqueue(alias, deadline, "original")
            }
        } else {
            target.transaction(counted, syncTo) { staged ->
                target.transaction(counted, syncTo) { joined -> check(joined === staged) }
                staged.apply(alias, deadline) { error("routed alias repeated the effect") }
            }
        }
        check(reads == beforeJoin + 1 && aliasStatus() == originalAlias)

        target.execute("CREATE TABLE fixture_routed_inbox_effect(message_id text PRIMARY KEY)")
        val fresh = id("routed-fresh", "routed-fresh")
        val keyArgs = mapOf("ns" to scope.namespace, "msg" to fresh.messageId)
        val stagedRow = "SELECT 1 FROM $table WHERE namespace=:ns AND message_id=:msg"
        suspend fun DbContext.markEffect() {
            check(execute("INSERT INTO fixture_routed_inbox_effect VALUES (:msg)", mapOf("msg" to fresh.messageId)) == 1L)
        }
        suspend fun stageFresh(after: suspend () -> Unit) {
            if (profile == InboxProfile.ASYNC) {
                target.transaction(routed, asyncTo) { staged ->
                    staged.enqueue(fresh, deadline, "original")
                    markEffect()
                    after()
                }
            } else {
                target.transaction(routed, syncTo) { staged ->
                    staged.apply(fresh, deadline) { markEffect() }
                    after()
                }
            }
        }
        suspend fun checkStaged(present: Boolean) {
            val expected = if (present) 1 else 0
            check(target.fetchAll(stagedRow, keyArgs).size == expected)
            check(target.fetchAll("SELECT 1 FROM fixture_routed_inbox_effect").size == expected)
        }
        // The same plan is not the same prepared route. Catch the rejection and return normally.
        val beforeForeign = reads
        var caught: IllegalStateException? = null
        val failure = runCatching {
            stageFresh {
                checkStaged(true)
                try {
                    rejectBeforeEntry(counted)
                } catch (problem: IllegalStateException) {
                    caught = problem
                }
            }
        }.exceptionOrNull()
        check(failure === checkNotNull(caught) && caught !is InboxUnavailable && reads == beforeForeign)
        checkStaged(false)

        var changedCursor = false
        expectInboxFailure<InboxUnavailable> {
            stageFresh {
                checkStaged(true)
                changeControl("cursor_pos=cursor_pos+1")
                changedCursor = true
            }
        }
        check(changedCursor)
        checkStaged(false)
        check(target.fetchAll("SELECT cursor_pos FROM nd_migration_control WHERE resource_id=:resource", resource)
            .single().long("cursor_pos") == cursor)
        target.execute("DROP TABLE fixture_routed_inbox_effect")
        check(lookup(routed, fresh) { true } == AuthorityLookup.NotFound)
        check(replay() == activation && aliasStatus() == originalAlias)
        println("DC-54 $profile routed JOIN PASS: single proof, alias replay and atomic route/cursor rejection")
        check(lookup(routed, missing) { true } == AuthorityLookup.NotFound)
        expectInboxFailure<neton.durable.DeliveryConflict> { lookup(routed, changed) { true } }
        println("DC-29/DC-35/DC-42 $profile PASS: standalone replay, page chain, transaction boundaries and revocation")
        suspend fun changeCanonical(field: String, value: String) {
            check(target.execute("UPDATE $table SET $field=$value WHERE namespace=:ns AND message_id=:msg",
                mapOf("ns" to scope.namespace, "msg" to canonical.messageId)) == 1L)
        }
        val expiry = if (profile == InboxProfile.ASYNC) "accept_until" else "expires_at"
        for ((field, changed, restored) in listOf(
            Triple("digest", "repeat('b',64)", "repeat('a',64)"),
            Triple(expiry, "$expiry+1", "$expiry-1"),
            Triple("invocation_id", "'different'", "'invocation'")
        )) {
            changeCanonical(field, changed)
            check(aliasStatus() == AuthorityLookup.Unknown)
            expectInboxFailure<InboxUnavailable> {
                if (profile == InboxProfile.ASYNC) asyncTo.accept(alias, deadline, "original")
                else syncTo.receive(alias, deadline) { error("invalid alias repeated effect") }
            }
            changeCanonical(field, restored)
            check(aliasStatus() == originalAlias)
        }
        println("DC-35 $profile alias PASS: changed canonical binding is UNKNOWN; original receipt restored")
        if (returnIdentity != null) {
            check(injected)
            val projection = """
                SELECT wire,send_until,next_attempt_at::text AS scheduled,state,attempts,
                  lease_token IS NULL AND lease_until IS NULL AS no_lease
                FROM nd_async_result_outbox WHERE receipt_id=CAST(:id AS uuid)
            """.trimIndent()
            val saved = source.fetchAll(projection, returnIdentity).single()
            val copied = target.fetchAll(projection, returnIdentity).single()
            check(saved.string("wire") == copied.string("wire") && saved.long("send_until") == copied.long("send_until") &&
                saved.string("scheduled") == copied.string("scheduled") && copied.string("state") == "PENDING" &&
                copied.int("attempts") == 1 && copied.boolean("no_lease"))
            check(target.fetchAll("SELECT count(*) AS n FROM nd_async_result_outbox").single().long("n") == 2L)
            println("RESULT queue migration PASS: live lease blocks freeze; expired lease loses ownership while original wire and schedule survive")
        }
        if (profile == InboxProfile.ASYNC) {
            check(identities.map { asyncTo.lookup(it, deadline) } == asyncReceipts)
            check(asyncReceipts.map { it?.state } == listOf(AsyncInboxState.SUCCEEDED, AsyncInboxState.SUCCEEDED,
                AsyncInboxState.FAILED, AsyncInboxState.RECEIVED))
            check(routed.awaitAsync(alias, deadline, 0) { true } == originalAlias)
            check(routed.awaitAsync(pending, deadline, 0) { true } == AuthorityLookup.Found(asyncReceipts.last()))
            var polls = 0
            val waiter = InboxAuthorityRead(target, plan, version) {
                if (++polls == 2) {
                    check(asyncTo.processNext { resumed, payload -> check(resumed == pending && payload == "resume"); "done" })
                }
                from.retirement(it)
            }
            val done = waiter.awaitAsync(pending, deadline, 5_000) { true }
            check(polls == 2 && done is AuthorityLookup.Found && done.value == checkNotNull(asyncReceipts.last())
                .copy(state = AsyncInboxState.SUCCEEDED, result = "done"))
            var access = 0
            expectInboxFailure<CommandDenied> { waiter.awaitAsync(pending, deadline, 5_000) { ++access < 3 } }
            check(access == 3 && polls == 3)
            check(!asyncTo.processNext { _, _ -> error("terminal row became claimable") })
            expectInboxFailure<InboxUnavailable> { asyncFrom.lookup(alias, deadline) }
        } else {
            check(identities.map { syncTo.lookup(it, deadline) } == syncReceipts)
            check(syncTo.receive(alias, deadline) { error("migrated alias repeated effect") } == syncReceipts[1])
            expectInboxFailure<InboxUnavailable> { syncFrom.lookup(alias, deadline) }
        }
        check(effects == 1)
        check(replay() == activation && aliasStatus() == originalAlias)
    }
    if (source.fetchAll("SELECT to_regclass('nd_async_result_outbox') IS NOT NULL AS installed").single().boolean("installed")) {
        verifyExpiredSuccessClaim(source, deadline, afterEnqueue = false)
        verifyExpiredSuccessClaim(source, deadline, afterEnqueue = true)
    }
}

private suspend fun verifyExpiredSuccessClaim(db: DbContext, deadline: Long, afterEnqueue: Boolean) {
    val scope = InboxScope(if (afterEnqueue) "expiry-after-result" else "expiry-after-effect", "tenant", "sender", "receiver")
    val identity = DeliveryIdentity(1, scope.namespace, scope.tenant, scope.source, scope.target,
        "expiry-message", "expiry-invocation", "a".repeat(64))
    val queue = PostgresResultOutbox(db, scope)
    var firstAttempt = true
    suspend fun DbContext.awaitExpiry(receiptId: String) {
        // Wait for the actual PostgreSQL claim expiry, not the test process clock.
        fetchAll("""
            SELECT pg_sleep_until(owner_until+interval '1 millisecond')::text AS waited
            FROM nd_async_inbox WHERE receipt_id=CAST(:receipt AS uuid)
        """.trimIndent(), mapOf("receipt" to receiptId)).single()
    }
    val inbox = AsyncInbox(db, scope, AsyncInboxTerminalSink { tx, receipt ->
        queue.enqueue(tx, SenderResultPush("bba77e48-701b-46b4-a039-923a06594786", receipt), deadline)
        if (firstAttempt && afterEnqueue) tx.awaitExpiry(receipt.receiptId)
    })
    val receipt = inbox.accept(identity, deadline, "credit")
    suspend fun applies() = db.fetchAll("SELECT applies FROM ledger WHERE id=1").single().int("applies")
    val before = applies()
    var executed = false
    check(!inbox.processNextDeciding(1_000) { id, payload ->
        check(id == identity && payload == "credit")
        check(execute("UPDATE ledger SET applies=applies+1 WHERE id=1") == 1L)
        executed = true
        if (!afterEnqueue) awaitExpiry(receipt.receiptId)
        "credited"
    })
    check(executed && inbox.lookup(identity, deadline) == receipt)
    var checks = 0
    expectInboxFailure<CommandDenied> { inbox.awaitResult(identity, deadline, 5_000) { ++checks < 3 } }
    check(checks == 3)
    check(queue.summary() == ResultDeliverySummary(0, 0, 0, 0, awaitingResult = 1))
    check(applies() == before)
    firstAttempt = false
    check(inbox.processNextDeciding(60_000) { _, _ ->
        check(execute("UPDATE ledger SET applies=applies+1 WHERE id=1") == 1L)
        "credited"
    })
    val recovered = checkNotNull(inbox.lookup(identity, deadline))
    check(recovered.receiptId == receipt.receiptId && recovered.state == AsyncInboxState.SUCCEEDED)
    check(inbox.awaitResult(identity, deadline, 5_000) { true } == AuthorityLookup.Found(recovered))
    checks = 0
    expectInboxFailure<CommandDenied> { queue.awaitDelivery(receipt.receiptId, 5_000) { ++checks < 3 } }
    check(checks == 3)
    val waiting = checkNotNull(queue.status(receipt.receiptId))
    check(waiting.state == ResultDeliveryState.PENDING && waiting.attempts == 0 && waiting.lastFailure == null)
    check(queue.awaitDelivery(receipt.receiptId, 0) { true } == AuthorityLookup.Found(waiting))
    val summary = queue.summary()
    check(checkNotNull(summary.oldestUnconfirmedAgeMillis) >= 0)
    check(summary.copy(oldestUnconfirmedAgeMillis = null) == ResultDeliverySummary(1, 0, 0, 0))
    check(applies() == before + 1)
    val point = if (afterEnqueue) "after RESULT enqueue" else "after business SQL"
    println("Async Inbox claim expiry PASS ($point): stale success rolls back; original receipt resumes once")
}

private suspend inline fun <reified T : Throwable> expectInboxFailure(crossinline block: suspend () -> Unit) {
    try {
        block()
    } catch (failure: Throwable) {
        if (failure is T) return
        throw failure
    }
    error("Expected ${T::class.simpleName}")
}

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import neton.database.api.DbContext
import neton.durable.AsyncInbox
import neton.durable.AsyncInboxReceipt
import neton.durable.AsyncInboxState
import neton.durable.AuthorityLookup
import neton.durable.CommandDenied
import neton.durable.CommittedDelivery
import neton.durable.DeliveryConflict
import neton.durable.DeliveryIdentity
import neton.durable.ExternalPayloadAuthorityRead
import neton.durable.ExternalPayloadMigration
import neton.durable.InboxAuthorityRead
import neton.durable.InboxMigration
import neton.durable.InboxMove
import neton.durable.InboxProfile
import neton.durable.InboxScope
import neton.durable.MigrationAuthority
import neton.durable.MigrationBatch
import neton.durable.MigrationBatches
import neton.durable.MigrationCutoverPlan
import neton.durable.MigrationPayloadSource
import neton.durable.PayloadCatalog
import neton.durable.transaction
import neton.storage.StorageOperator
import neton.storage.WriteOptions
import kotlin.coroutines.cancellation.CancellationException

/** Two isolated primary databases with the Inbox and cutover migrations installed. */
internal suspend fun verifyInboxAuthority(source: DbContext, target: DbContext) {
    val deadline = 4_000_000_000L
    for (profile in InboxProfile.entries) {
        val label = "authority-${profile.name}"
        val scope = InboxScope(label, "tenant", "producer", "consumer")
        val move = InboxMove(scope, profile, label, "source-$label", 1, "target-$label", 2, authorityIncarnation)
        val from = InboxMigration(source, move.sourceResource, move.sourceEpoch)
        val to = InboxMigration(target, move.targetResource, move.targetEpoch, authorityIncarnation)
        val original = DeliveryIdentity(1, label, scope.tenant, scope.source, scope.target, "original", "inv", authorityDigest)
        val missing = original.copy(messageId = "missing")
        val receipt = if (profile == InboxProfile.ASYNC) AsyncInbox(source, scope).accept(original, deadline, "body")
            else CommittedDelivery(source).receive(original, deadline) {}
        val plan = from.freeze(move, "original-controller", 120_000)
        to.reserve(plan, "original-controller", 120_000)
        val page = checkNotNull(from.exportPage(plan, 0, 1))
        val authority = MigrationAuthority(label, plan.cutover.planDigest, "original-controller")
        val batch = to.copy(authority, plan, MigrationBatch("page", page.digest, 0, 0, 1), page)
        check(to.verify(authority, plan, batch.manifestVersion))
        var sourceAvailable = true
        var reads = 0
        fun route() = InboxAuthorityRead(target, plan, batch.manifestVersion) {
            reads++
            if (sourceAvailable) from.retirement(it) else null
        }
        suspend fun InboxAuthorityRead.find(id: DeliveryIdentity, expiry: Long = deadline): AuthorityLookup<Any> =
            if (profile == InboxProfile.ASYNC) lookupAsync(id, expiry) else lookupCommitted(id, expiry)

        check(route().find(original) == AuthorityLookup.Unknown)
        check(route().find(missing) == AuthorityLookup.Unknown)
        from.retire(authority, plan, to::reservation)
        check(route().find(original) == AuthorityLookup.Unknown)
        val activation = to.activate(authority, plan, batch.manifestVersion, from::retirement)
        check(to.activate(authority, plan, batch.manifestVersion, from::retirement) == activation)
        val fresh = route()
        check(fresh.find(original) == AuthorityLookup.Found(receipt))
        check(fresh.find(missing) == AuthorityLookup.NotFound)
        check(runCatching { fresh.find(original, deadline - 1) }.exceptionOrNull() is DeliveryConflict)
        val earlierReads = reads
        check(runCatching { fresh.find(original.copy(tenant = "another-tenant")) }.exceptionOrNull() is IllegalArgumentException)
        check(reads == earlierReads)
        suspend fun guarded(id: DeliveryIdentity, authorize: suspend () -> Boolean) =
            if (profile == InboxProfile.ASYNC) fresh.lookupAsync(id, deadline, authorize)
            else fresh.lookupCommitted(id, deadline, authorize)
        check(runCatching { guarded(original) { false } }.exceptionOrNull() is CommandDenied)
        check(reads == earlierReads)
        val changed = original.copy(requestDigest = "b".repeat(64))
        for (id in listOf(original, missing, changed)) {
            // Revoke as the source proof is fetched; even a conflict would reveal the original key.
            val before = reads
            check(runCatching { guarded(id) { reads == before } }.exceptionOrNull() is CommandDenied)
            check(reads == before + 1)
        }
        check(guarded(original) { true } == AuthorityLookup.Found(receipt))
        check(guarded(missing) { true } == AuthorityLookup.NotFound)
        check(runCatching { guarded(changed) { true } }.exceptionOrNull() is DeliveryConflict)
        val cancelled = InboxAuthorityRead(target, plan, batch.manifestVersion) { throw CancellationException("lookup cancelled") }
        check(runCatching { cancelled.find(original) }.exceptionOrNull() is CancellationException)
        withAuthorityLock(target, """
            SELECT pg_try_advisory_xact_lock(hashtextextended(jsonb_build_array(
                'neton-inbox-v1',CAST(:ns AS text),'tenant','producer','consumer')::text,0)) AS held
        """.trimIndent(), mapOf("ns" to label)) {
            check(fresh.find(original) == AuthorityLookup.Unknown)
        }
        sourceAvailable = false
        check(fresh.find(original) == AuthorityLookup.Unknown)
        sourceAvailable = true
        if (profile == InboxProfile.ASYNC) {
            val inbox = AsyncInbox(target, scope)
            check(inbox.processNext { id, payload -> check(id == original && payload == "body"); "done" })
            check(!inbox.processNext { _, _ -> error("receipt lookup made a second execution possible") })
            val result = (fresh.lookupAsync(original, deadline) as AuthorityLookup.Found<AsyncInboxReceipt>).value
            check(result.state == AsyncInboxState.SUCCEEDED && result.result == "done")
        } else {
            check(CommittedDelivery(target).receive(original, deadline) { error("original effect repeated") } == receipt)
        }
    }
}

/** Uses the same catalog, migration and store operators as production. Use isolated stores or prefixes. */
internal suspend fun verifyExternalPayloadAuthority(source: DbContext, target: DbContext,
    sourceStore: StorageOperator, targetStore: StorageOperator) {
    val plan = MigrationCutoverPlan("payload-authority", authorityDigest, "payload-authority-source", 1,
        "payload-authority-target", authorityIncarnation, 2, authorityDigest)
    val tenant = "payload-authority-target"
    val sourceCatalog = PayloadCatalog(source, "payload-authority-source")
    val from = MigrationBatches(source, plan.sourceResource)
    val to = MigrationBatches(target, plan.targetResource)
    val authority = MigrationAuthority(plan.migration, plan.planDigest, "token")
    source.provisionPayloadAuthority(plan, plan.sourceResource)
    target.provisionPayloadAuthority(plan, plan.targetResource)
    check(from.recordVerified(authority, 0, authorityDigest))
    suspend fun hash(bytes: ByteArray) = target.fetchAll("SELECT encode(sha256(decode(:hex,'hex')),'hex') AS digest",
        mapOf("hex" to bytes.toHexString())).single().string("digest")

    val body = "original migrated object".encodeToByteArray()
    val digest = hash(body)
    val upload = sourceCatalog.begin(60_000, 60_000, managed = true)
    check(sourceCatalog.uploadOnce(upload) { sourceStore.write(it, body, WriteOptions(overwrite = false)) })
    check(sourceCatalog.stage(upload, digest))
    check(source.transaction(sourceCatalog) { sourceCatalog.attach(upload.key, "owner") })
    val copy = ExternalPayloadMigration(sourceCatalog, plan.sourceResource, target, plan.targetResource, tenant,
        readSource = { key, max, lease -> lease.checkLive(); check(sourceStore.stat(key).size == max.toLong()); sourceStore.read(key) },
        putTargetOnce = { key, bytes -> targetStore.write(key, bytes, WriteOptions(overwrite = false)) },
        readTarget = { key, max -> check(targetStore.stat(key).size == max.toLong()); targetStore.read(key) }, sha256 = ::hash)
    val prepared = copy.prepare(MigrationPayloadSource("body", upload.key, "owner", digest, body.size.toLong()), authorityReaderToken)
    val batch = MigrationBatch("original-batch", authorityDigest, 0, 0, 1)
    val committed = copy.commit(authority, batch, prepared) { _, _ -> }
    check(copy.commit(authority, batch, prepared) { _, _ -> error("batch repeated") } == committed)
    check(to.recordVerified(authority, committed.manifestVersion, authorityDigest))
    var gets = 0
    var corrupt = false
    var sourceAvailable = true
    var readBarrier: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null
    fun route() = ExternalPayloadAuthorityRead(target, plan, committed.manifestVersion, authorityDigest, tenant,
        { if (sourceAvailable) from.retirement(it) else null },
        { key, max, lease ->
            gets++
            check(key == committed.bindings.single().objectKey && max == body.size)
            readBarrier?.let { (entered, resume) -> entered.complete(Unit); resume.await() }
            lease.checkLive()
            val stored = targetStore.read(key)
            if (corrupt) stored.also { it[0] = (it[0].toInt() xor 1).toByte() } else stored
        }, ::hash)
    suspend fun ExternalPayloadAuthorityRead.originalSlot() = lookup(batch.id, "body", authorityReaderToken)

    check(route().originalSlot() == AuthorityLookup.Unknown && gets == 0)
    from.retire(authority, plan, to::reservation)
    check(route().originalSlot() == AuthorityLookup.Unknown && gets == 0)
    val open = to.activate(authority, plan, committed.manifestVersion, authorityDigest, from::retirement) {}
    check(to.activate(authority, plan, committed.manifestVersion, authorityDigest, from::retirement) { error("activated twice") } == open)
    val restarted = route()
    check(restarted.lookup(batch.id, "missing", authorityReaderToken) == AuthorityLookup.NotFound && gets == 0)
    check((restarted.originalSlot() as AuthorityLookup.Found<ByteArray>).value.contentEquals(body) && gets == 1)
    val gate = "SELECT pg_try_advisory_xact_lock(hashtextextended(:gate,0)) AS held"
    withAuthorityLock(target, gate,
        mapOf("gate" to "neton-durable:${plan.targetResource}")) {
        check(restarted.originalSlot() == AuthorityLookup.Unknown && gets == 1)
    }
    sourceAvailable = false
    check(restarted.originalSlot() == AuthorityLookup.Unknown && gets == 1)
    sourceAvailable = true
    coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        readBarrier = entered to resume
        val inFlight = async { restarted.originalSlot() }
        entered.await()
        try {
            withAuthorityLock(target, gate, mapOf("gate" to "neton-durable:${plan.targetResource}")) {
                resume.complete(Unit)
                check(inFlight.await() == AuthorityLookup.Unknown)
            }
        } finally {
            resume.complete(Unit)
            readBarrier = null
        }
    }
    check(gets == 2)
    val installed = PayloadCatalog(target, tenant)
    val objectKey = committed.bindings.single().objectKey
    val pin = "neton-migration:${committed.receiptId}"
    check(!target.transaction(installed) { installed.detach(objectKey, pin) })
    // Only the disposable fixture may simulate a lost internal pin. Test before digest quarantine.
    val identity = mapOf("tenant" to tenant, "key" to objectKey, "pin" to pin)
    check(target.fetchAll("""
        DELETE FROM nd_payload_ref WHERE tenant=:tenant AND object_key=CAST(:key AS uuid)
          AND owner=:pin RETURNING owner
    """.trimIndent(), identity).single().string("owner") == pin)
    check(restarted.originalSlot() == AuthorityLookup.Unknown && gets == 2)
    target.execute("""
        INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (:tenant,CAST(:key AS uuid),:pin)
    """.trimIndent(), identity)
    corrupt = true
    check(restarted.originalSlot() == AuthorityLookup.Unknown && gets == 3)
    corrupt = false
    check(route().originalSlot() == AuthorityLookup.Unknown && gets == 3)
    check(restarted.originalSlot() == AuthorityLookup.Unknown && gets == 3)
}

private suspend fun DbContext.provisionPayloadAuthority(plan: MigrationCutoverPlan, local: String) {
    val scoped = mapOf("local" to local, "id" to plan.migration)
    execute("""
        INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
        VALUES (:local,:id,:plan,'token',clock_timestamp()+interval '2 minutes','FROZEN')
    """.trimIndent(), scoped + ("plan" to plan.planDigest))
    execute("""
        INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
            target_incarnation,target_epoch,source_snapshot_digest)
        VALUES (:local,:id,:source,1,:target,CAST(:incarnation AS uuid),2,:digest)
    """.trimIndent(), scoped + mapOf("source" to plan.sourceResource, "target" to plan.targetResource,
        "incarnation" to plan.targetIncarnation, "digest" to plan.sourceSnapshotDigest))
}

private suspend fun withAuthorityLock(db: DbContext, sql: String, params: Map<String, String>, verify: suspend () -> Unit) {
    coroutineScope {
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val locker = async {
            db.transaction {
                check(fetchAll(sql, params).single().boolean("held"))
                held.complete(Unit)
                release.await()
            }
        }
        held.await()
        try { verify() } finally { release.complete(Unit) }
        locker.await()
    }
}

private const val authorityIncarnation = "9751eacd-07f0-406d-8cac-8a62a962ee8e"
private const val authorityReaderToken = "9751eacd-07f0-406d-8cac-8a62a962ee8f"
private val authorityDigest = "a".repeat(64)

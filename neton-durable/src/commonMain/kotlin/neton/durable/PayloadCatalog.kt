package neton.durable

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.core.annotations.InternalNetonApi
import neton.database.adapter.sqlx.isPostgresLockUnavailable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect
import neton.storage.s3.S3MultipartStorage
import neton.storage.s3.S3VersionedMultipartStorage
import neton.storage.s3.S3CompletedPart
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

data class PayloadUpload(val key: String, val token: String)

private const val MIGRATION_PIN = "neton-migration:"

internal fun String.isPayloadOwner(): Boolean =
    isNotBlank() && '\u0000' !in this && !startsWith(MIGRATION_PIN)

/** Trusted storage-side verifier, not an upload client's assertion. True means that all write
 * capabilities for this exact tenant/key/token are permanently fenced (including delayed issuance)
 * and every admitted write has finished or been drained. Expiry, HEAD, and DELETE are not proof.
 */
fun interface PayloadUploadClosureVerifier {
    suspend fun verifyClosed(tenant: String, upload: PayloadUpload): Boolean
}

private const val PAYLOAD_CLEANUP_BUDGET = 100
private const val EXTERNAL_PROOF_TIMEOUT_MILLIS = 10_000L
class PayloadUploadUnavailable : IllegalStateException("Payload upload admission paused")
class PayloadLeaseExpired : IllegalStateException("Payload read lease expired")
enum class PayloadIntegrityProblem { MISSING, DIGEST_MISMATCH }

/** Throw from a verified read only on definitive loss or corruption, not on ambiguous storage errors. */
class PayloadIntegrityFailure(val problem: PayloadIntegrityProblem) : IllegalStateException(problem.name)

/** Used only during the read callback, sequentially. Check again before I/O if the callback has suspended. */
class PayloadReadLease internal constructor(private val check: () -> Unit, private val extend: suspend () -> Unit) {
    fun checkLive() = check()
    suspend fun renew() = extend()
}

/** The catalog coordinates PostgreSQL metadata; callers still authenticate and scope each operation.
 * Set [ioDrainEnabled] only with V027 installed and every client of the dedicated tenant opted in.
 */
class PayloadCatalog private constructor(
    private val db: DbContext,
    internal val tenant: String,
    ioDrainEnabled: Boolean,
    private val externalClosureVerifier: PayloadUploadClosureVerifier?,
    private val closedExternal: Boolean = false,
) {
    constructor(db: DbContext, tenant: String, ioDrainEnabled: Boolean) : this(db, tenant, ioDrainEnabled, null)
    constructor(db: DbContext, tenant: String) : this(db, tenant, false)
    constructor(db: DbContext, tenant: String, verifier: PayloadUploadClosureVerifier) : this(db, tenant, false, verifier)

    companion object {
        /**
         * V052 opt-in for a dedicated tenant with every writer and reader using this profile.
         * Stop and fence legacy actors before enabling it. Unknown storage outcomes keep the cut closed.
         */
        fun closedExternalDrain(db: DbContext, tenant: String, verifier: PayloadUploadClosureVerifier? = null): PayloadCatalog =
            PayloadCatalog(db, tenant, true, verifier, closedExternal = true)
    }

    init {
        require(db.dialect is PostgresDialect)
        require(tenant.isNotBlank())
    }

    // PostgreSQL accepts alternate UUID spellings, but external I/O uses the literal object key.
    // Keep the indexed lookup and require the same canonical address before issuing any grant.
    private val predicate = "tenant=:tenant AND object_key=CAST(:key AS uuid) AND object_key::text=CAST(:key AS text)"
    private val ioDrain = if (ioDrainEnabled) PayloadIoDrain(db, tenant, closedExternal) else null
    private val references = PayloadReferenceTransaction(db, ::requireReferenceIsolation)
    // Old catalog profiles do not require V040.
    private val unboundUpload = "(to_jsonb(nd_payload)->>'multipart_owner') IS NULL"
    private val directOwner = "(to_jsonb(nd_payload)->>'direct_owner')"

    /** V040; the application authenticates the owner before calling the broker. */
    fun multipart(storage: S3MultipartStorage): ExternalMultipartPayloads {
        check(ioDrain == null || closedExternal) { "Managed-only I/O drain does not support external multipart" }
        return ExternalMultipartPayloads(this, storage)
    }

    /** V060; use a dedicated versioned namespace whose only upload issuer is this broker. */
    fun versionedMultipart(storage: S3VersionedMultipartStorage): ExternalMultipartPayloads {
        check(closedExternal) { "Versioned multipart requires the closed external drain profile" }
        return ExternalMultipartPayloads(this, storage, storage)
    }

    /** V061; host-owned exact deletion and positive recovery proof for versioned direct uploads. */
    fun recoverableVersionCollection(storage: PayloadVersionCollectionStorage,
        quiescence: PayloadDeleteQuiescenceVerifier): PayloadVersionCollection {
        check(closedExternal) { "Exact deletion recovery requires the closed external drain profile" }
        return PayloadVersionCollection(this, null, storage, quiescence)
    }

    /** V061 versioned multipart broker with the same immutable namespace for upload and cleanup. */
    fun versionedMultipart(storage: S3VersionedMultipartStorage, collection: PayloadVersionCollectionStorage,
        quiescence: PayloadDeleteQuiescenceVerifier): ExternalMultipartPayloads {
        check(closedExternal) { "Exact deletion recovery requires the closed external drain profile" }
        return ExternalMultipartPayloads(this, storage, storage,
            PayloadVersionCollection(this, storage.multipartNamespace, collection, quiescence))
    }

    /** V065; reconciliation needs independent proof for the original one-shot provider call. */
    fun recoverableMultipartLifecycle(storage: S3VersionedMultipartStorage, quiescence: PayloadMultipartQuiescenceVerifier): ExternalMultipartPayloads {
        check(closedExternal) { "Multipart lifecycle recovery requires the closed external drain profile" }
        return ExternalMultipartPayloads(this, storage, storage, lifecycleQuiescence = quiescence)
    }

    /** V065 lifecycle recovery combined with V061 exact DELETE recovery. */
    fun recoverableMultipartLifecycle(storage: S3VersionedMultipartStorage, quiescence: PayloadMultipartQuiescenceVerifier,
        collection: PayloadVersionCollectionStorage, deleteQuiescence: PayloadDeleteQuiescenceVerifier): ExternalMultipartPayloads {
        check(closedExternal) { "Multipart lifecycle recovery requires the closed external drain profile" }
        return ExternalMultipartPayloads(this, storage, storage,
            PayloadVersionCollection(this, storage.multipartNamespace, collection, deleteQuiescence), quiescence)
    }

    /** V068; never resume an expired upload with an unproved part outcome. */
    fun recoverableMultipartParts(storage: S3VersionedMultipartStorage, lifecycle: PayloadMultipartQuiescenceVerifier,
        parts: PayloadMultipartPartQuiescenceVerifier): ExternalMultipartPayloads {
        check(closedExternal) { "Multipart part recovery requires the closed external drain profile" }
        return ExternalMultipartPayloads(this, storage, storage, lifecycleQuiescence = lifecycle, partQuiescence = parts)
    }

    fun recoverableMultipartParts(storage: S3VersionedMultipartStorage, lifecycle: PayloadMultipartQuiescenceVerifier,
        parts: PayloadMultipartPartQuiescenceVerifier, collection: PayloadVersionCollectionStorage,
        deleteQuiescence: PayloadDeleteQuiescenceVerifier): ExternalMultipartPayloads {
        check(closedExternal) { "Multipart part recovery requires the closed external drain profile" }
        return ExternalMultipartPayloads(this, storage, storage,
            PayloadVersionCollection(this, storage.multipartNamespace, collection, deleteQuiescence), lifecycle, parts)
    }

    /** Requires V027 for managed catalogs, or V052 for the explicit closed external profile.
     * Reference changes are fenced in the owner transaction. Unknown managed PUTs and DELETEs
     * prevent quiescence. Legacy delete workers must be stopped before opting in.
     * Null means busy or a different plan; replay never extends the deadline. No automatic reopening.
     */
    suspend fun startIoDrain(id: String, timeoutMillis: Long): PayloadIoDrainStatus? {
        outsideTransaction()
        return checkNotNull(ioDrain).start(id, timeoutMillis)
    }

    /** Observational only: quiescence means no live catalog leases or unresolved PUTs, not migration authority. */
    suspend fun ioDrainStatus(id: String): PayloadIoDrainStatus? {
        outsideTransaction()
        return checkNotNull(ioDrain).status(id)
    }

    /**
     * Prove the local closed-external catalog is quiescent for this exact committed retirement.
     * This does not authorize target activation or prove independent object-store isolation.
     * Use only a deployment-pinned [plan].
     */
    suspend fun sealClosedExternalDrain(plan: MigrationCutoverPlan): Boolean {
        outsideTransaction()
        check(closedExternal) { "Closed external drain proof requires its configured profile" }
        val retirement = MigrationBatches(db, plan.sourceResource).retirement(plan) ?: return false
        return checkNotNull(ioDrain).seal(retirement)
    }

    /** Register before granting an upload capability. Throws [PayloadUploadUnavailable] when admission is busy or full. */
    suspend fun begin(uploadMillis: Long, retainMillis: Long, managed: Boolean = false): PayloadUpload =
        beginWithPhase(uploadMillis, retainMillis, if (managed) "UNCLAIMED" else "LEGACY")

    /** Reserve one slot before issuing any capability. Use a dedicated external tenant, not a managed drain tenant. */
    suspend fun beginExternal(uploadMillis: Long, retainMillis: Long): PayloadUpload {
        checkNotNull(externalClosureVerifier) { "External uploads require a deployment closure verifier" }
        return externalAdmission { beginWithPhase(uploadMillis, retainMillis, "EXTERNAL_RESERVED") }
    }

    /** V042. [owner] comes from the host's authenticated identity, never from the upload request. */
    suspend fun beginExternal(owner: String, uploadMillis: Long, retainMillis: Long): PayloadUpload {
        checkNotNull(externalClosureVerifier) { "External uploads require a deployment closure verifier" }
        require(owner.isPayloadOwner() && owner.length <= 512)
        return externalAdmission { beginWithPhase(uploadMillis, retainMillis, "EXTERNAL_RESERVED", owner) }
    }

    private suspend fun beginWithPhase(uploadMillis: Long, retainMillis: Long, phase: String, owner: String? = null): PayloadUpload {
        outsideTransaction()
        require(uploadMillis in 1..86_400_000 && retainMillis in uploadMillis..2_592_000_000)
        require(ioDrain == null || phase == "UNCLAIMED" ||
            (closedExternal && phase == "EXTERNAL_RESERVED" && owner != null)) {
            "Drained catalogs require managed or owner-bound uploads"
        }
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (ioDrain?.admit(this) == false) return@storageTransaction null
            if (!reserveCleanupCapacity()) return@storageTransaction null
            if (owner == null) insertUpload(uploadMillis, retainMillis, phase)
            else fetchAll("""
                INSERT INTO nd_payload(tenant,upload_until,retain_until,upload_phase,direct_owner)
                VALUES (:tenant,clock_timestamp()+CAST(:upload AS bigint)*interval '1 millisecond',
                    clock_timestamp()+CAST(:retain AS bigint)*interval '1 millisecond','EXTERNAL_RESERVED',:owner)
                RETURNING object_key::text AS key,upload_token::text AS token
            """.trimIndent(), mapOf("tenant" to tenant, "upload" to uploadMillis, "retain" to retainMillis,
                "owner" to owner)).single().let {
                val upload = PayloadUpload(it.string("key"), it.string("token"))
                verifyReservation(directParams(owner, upload), "${directScope(owner)} AND upload_phase='EXTERNAL_RESERVED'")
                upload
            }
        } ?: throw PayloadUploadUnavailable()
    }

    private suspend fun DbContext.verifyReservation(params: Map<String, String>, binding: String) {
        // RETURNING precedes deferred writes. Never issue a handle or start S3 CREATE on a changed grant.
        flushDurableWrites()
        if (fetchAll("""
            SELECT 1 FROM nd_payload WHERE $binding AND $migrationRestoreOpen AND state='UPLOADING'
              AND NOT cleanup_final AND integrity_problem IS NULL AND upload_until>clock_timestamp()
        """.trimIndent(), params).size != 1) throw PayloadUploadUnavailable()
    }

    private suspend fun DbContext.reserveCleanupCapacity(): Boolean {
        if (!fetchAll("""
                SELECT CASE WHEN $migrationRestoreOpen THEN pg_try_advisory_xact_lock(hashtextextended(:scope,0))
                            ELSE false END AS held
            """.trimIndent(),
                mapOf("scope" to "neton-payload-copy:$tenant")).single().boolean("held")) return false
        val pending = fetchAll("""
            SELECT count(*) AS pending FROM (
                SELECT 1 FROM nd_payload p WHERE p.tenant=:tenant AND NOT p.cleanup_final
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_ref r WHERE r.tenant=p.tenant AND r.object_key=p.object_key)
                LIMIT $PAYLOAD_CLEANUP_BUDGET
            ) AS pending
        """.trimIndent(), mapOf("tenant" to tenant)).single().long("pending")
        return pending < PAYLOAD_CLEANUP_BUDGET
    }

    private suspend fun DbContext.insertUpload(uploadMillis: Long, retainMillis: Long, phase: String): PayloadUpload =
        fetchAll("""
            INSERT INTO nd_payload(tenant,upload_until,retain_until,upload_phase)
            VALUES (:tenant,clock_timestamp()+CAST(:upload AS bigint)*interval '1 millisecond',
                clock_timestamp()+CAST(:retain AS bigint)*interval '1 millisecond',:phase)
            RETURNING object_key::text AS key,upload_token::text AS token
        """.trimIndent(), mapOf("tenant" to tenant, "upload" to uploadMillis, "retain" to retainMillis,
            "phase" to phase))
            .single().let { PayloadUpload(it.string("key"), it.string("token")) }

    /** Grant only after a known successful commit. Issue a create-only capability for this key, with
     * a lifetime bounded by the original reservation window. Never reissue after false or an unknown commit.
     */
    suspend fun claimExternalUpload(upload: PayloadUpload): Boolean = claimDirect(null, upload)

    suspend fun claimExternalUpload(owner: String, upload: PayloadUpload): Boolean = claimDirect(owner, upload)

    private fun directScope(owner: String?): String {
        val ownerScope = if (owner == null) "$directOwner IS NULL" else "direct_owner=:owner"
        return "$predicate AND upload_token=CAST(:token AS uuid) AND $unboundUpload AND $ownerScope"
    }

    private fun directParams(owner: String?, upload: PayloadUpload): Map<String, String> =
        (key(upload.key) + ("token" to upload.token)).let { if (owner == null) it else it + ("owner" to owner) }

    private suspend fun claimDirect(owner: String?, upload: PayloadUpload): Boolean {
        outsideTransaction()
        if (externalClosureVerifier == null || (closedExternal && owner == null)) return false
        val scope = directScope(owner)
        return updateCurrentUpload(directParams(owner, upload), """
            UPDATE nd_payload SET upload_phase='EXTERNAL_CLAIMED' WHERE $scope
              AND upload_phase='EXTERNAL_RESERVED'
              AND state='UPLOADING' AND upload_until>clock_timestamp()
        """.trimIndent(), lockPredicate = scope)
    }

    /** Record verified closure, even after expiry. Do not wire the verifier to client-supplied evidence.
     * A closed upload still needs its immutable bytes verified by [stage] before it can be attached.
     */
    suspend fun closeExternalUpload(upload: PayloadUpload): Boolean = closeDirect(null, upload)

    suspend fun closeExternalUpload(owner: String, upload: PayloadUpload): Boolean = closeDirect(owner, upload)

    private suspend fun closeDirect(owner: String?, upload: PayloadUpload, onVerifierFailure: (() -> Unit)? = null): Boolean {
        outsideTransaction()
        val verifier = externalClosureVerifier ?: return false
        val params = directParams(owner, upload)
        val scope = directScope(owner)
        suspend fun phase(): String? = metadata("""
            SELECT upload_phase FROM nd_payload WHERE $scope AND $migrationRestoreOpen
        """.trimIndent(), params).singleOrNull()?.string("upload_phase")
        when (phase()) {
            "EXTERNAL_CLOSED" -> return true
            "EXTERNAL_CLAIMED" -> Unit
            else -> return false
        }
        return externalProbe("DIRECT_CLOSE", params, "$scope AND upload_phase='EXTERNAL_CLAIMED'") { probe ->
            val proof = try {
                withTimeoutOrNull(EXTERNAL_PROOF_TIMEOUT_MILLIS) { verifier.verifyClosed(tenant, upload) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (onVerifierFailure == null) throw error
                reportWorkerFailure(onVerifierFailure)
                return@externalProbe null
            }
            if (proof == null && onVerifierFailure != null) reportWorkerFailure(onVerifierFailure)
            if (proof != true) return@externalProbe proof
            updateCurrentUpload(params, """
                UPDATE nd_payload SET upload_phase='EXTERNAL_CLOSED',next_cleanup_at=clock_timestamp()
                WHERE $scope AND upload_phase='EXTERNAL_CLAIMED'
            """.trimIndent(), lockPredicate = scope, probe = probe) || phase() == "EXTERNAL_CLOSED"
        } == true
    }

    /** Trusted janitor for this catalog's direct upload profile. Each probe must be safe to retry.
     * Reserve its next attempt before I/O; an unproved upload keeps its cleanup obligation.
     * Proven uploads become eligible for the ordinary [cleanupBatch] without a client callback.
     */
    suspend fun reconcileExpiredExternalUploads(limit: Int, retryMillis: Long, onVerifierFailure: () -> Unit = {}): Int {
        outsideTransaction()
        checkNotNull(externalClosureVerifier) { "External uploads require a deployment closure verifier" }
        require(limit in 1..100 && retryMillis in 100..60_000)
        var closed = 0
        repeat(limit) {
            val candidate = storageTransaction {
                if (closedExternal) execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                limitDurableWaits(statementMillis = 5_000)
                if (closedExternal) {
                    if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction null
                }
                fetchAll("""
                    WITH due AS (
                        SELECT object_key FROM nd_payload WHERE tenant=:tenant AND $migrationRestoreOpen
                          ${if (closedExternal) """AND NOT EXISTS (SELECT 1 FROM nd_payload_external_probe p
                             WHERE (p.tenant,p.object_key)=(nd_payload.tenant,nd_payload.object_key))""" else ""}
                          AND $unboundUpload AND upload_phase='EXTERNAL_CLAIMED' AND state='UPLOADING'
                          AND upload_until<=clock_timestamp() AND next_cleanup_at<=clock_timestamp()
                        ORDER BY next_cleanup_at,object_key LIMIT 1 FOR UPDATE SKIP LOCKED
                    ) UPDATE nd_payload SET next_cleanup_at=clock_timestamp()+CAST(:delay AS bigint)*interval '1 millisecond'
                    FROM due WHERE nd_payload.tenant=:tenant AND nd_payload.object_key=due.object_key
                    RETURNING nd_payload.object_key::text AS key,upload_token::text AS token,$directOwner AS owner
                """.trimIndent(), mapOf("tenant" to tenant, "delay" to retryMillis + EXTERNAL_PROOF_TIMEOUT_MILLIS)).singleOrNull()
            } ?: return closed
            val upload = PayloadUpload(candidate.string("key"), candidate.string("token"))
            val owner = candidate.stringOrNull("owner")
            if (closeDirect(owner, upload, onVerifierFailure)) closed++
        }
        return closed
    }

    /**
     * Exclusively issue one synchronous, non-retried PUT. Do not grant direct upload access for this key.
     * A storage pause before admission does not start the PUT. A pause after it does not prove that the
     * PUT failed. An unresolved IN_FLIGHT key must not be reissued or staged.
     */
    suspend fun uploadOnce(upload: PayloadUpload, put: suspend (String) -> Unit): Boolean {
        outsideTransaction()
        val params = key(upload.key) + ("token" to upload.token)
        if (!updateCurrentUpload(params, """
            UPDATE nd_payload SET upload_phase='IN_FLIGHT' WHERE $predicate AND upload_token=CAST(:token AS uuid)
              AND upload_phase='UNCLAIMED' AND state='UPLOADING' AND upload_until>clock_timestamp()
        """.trimIndent())) return false
        // A thrown/unknown result deliberately leaves IN_FLIGHT, including after process death.
        put(upload.key)
        ioTransaction {
            check(execute("""
                UPDATE nd_payload SET upload_phase='SETTLED',next_cleanup_at=clock_timestamp()
                WHERE $predicate AND upload_token=CAST(:token AS uuid) AND upload_phase='IN_FLIGHT'
            """.trimIndent(), params) == 1L)
        }
        return true
    }

    /** Call only after verifying the immutable stored bytes against the supplied digest. */
    suspend fun stage(upload: PayloadUpload, digest: String): Boolean {
        outsideTransaction()
        require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        return updateCurrentUpload(key(upload.key) + mapOf("token" to upload.token, "digest" to digest), """
            UPDATE nd_payload SET state='STAGED',digest=:digest WHERE $predicate
              AND upload_token=CAST(:token AS uuid) AND state='UPLOADING' AND upload_until>clock_timestamp()
              AND upload_phase IN ('LEGACY','SETTLED','EXTERNAL_CLOSED')
              AND $unboundUpload AND $directOwner IS NULL
        """.trimIndent())
    }

    /** Only the internal owner of a never-published reservation may abandon it before claiming I/O. */
    internal suspend fun discardUnclaimed(upload: PayloadUpload) {
        outsideTransaction()
        check(ioDrain == null)
        storageTransaction {
            limitDurableWaits(statementMillis = 5_000)
            execute("""
                DELETE FROM nd_payload WHERE $predicate AND upload_token=CAST(:token AS uuid)
                  AND upload_phase='UNCLAIMED' AND state='UPLOADING'
            """.trimIndent(), key(upload.key) + ("token" to upload.token))
        }
    }

    /** Call only after verifying the immutable stored bytes against the supplied digest. */
    suspend fun stageExternal(owner: String, upload: PayloadUpload, digest: String): Boolean {
        outsideTransaction()
        check(!closedExternal) { "Closed external drain requires witnessed storage verification" }
        return markExternalStaged(owner, upload, digest)
    }

    /** Verify the immutable object while durable admission protects this storage callback. */
    suspend fun stageExternal(owner: String, upload: PayloadUpload, verify: suspend (key: String) -> String?): Boolean {
        outsideTransaction()
        check(closedExternal) { "Witnessed verification requires the closed external drain profile" }
        if (externalClosureVerifier == null) return false
        val scope = directScope(owner)
        return externalProbe("DIRECT_VERIFY", directParams(owner, upload),
            "$scope AND state='UPLOADING' AND upload_phase='EXTERNAL_CLOSED' AND upload_until>clock_timestamp()") {
            val digest = verify(upload.key) ?: return@externalProbe false
            markExternalStaged(owner, upload, digest, probe = it)
        } == true
    }

    /** Verify the exact provider version from a trusted write receipt, never a latest-key lookup. */
    suspend fun stageExternalVersion(owner: String, upload: PayloadUpload, version: String,
        verify: suspend (key: String, version: String) -> String?): Boolean {
        outsideTransaction()
        check(closedExternal) { "Version binding requires the closed external drain profile" }
        require(validProviderVersion(version))
        if (externalClosureVerifier == null) return false
        val scope = directScope(owner)
        return externalProbe("DIRECT_VERIFY", directParams(owner, upload),
            "$scope AND state='UPLOADING' AND upload_phase='EXTERNAL_CLOSED' AND upload_until>clock_timestamp()") {
            val digest = verify(upload.key, version) ?: return@externalProbe false
            markExternalStaged(owner, upload, digest, version, it)
        } == true
    }

    private suspend fun markExternalStaged(owner: String, upload: PayloadUpload, digest: String,
        version: String? = null, probe: ExternalProbe? = null): Boolean {
        if (externalClosureVerifier == null) return false
        require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        val scope = directScope(owner)
        val args = directParams(owner, upload) + ("digest" to digest)
        return updateCurrentUpload(if (version == null) args else args + ("version" to version), """
            UPDATE nd_payload SET state='STAGED',digest=:digest ${if (version == null) "" else ",provider_version=:version"}
            WHERE $scope AND state='UPLOADING'
              AND upload_until>clock_timestamp() AND upload_phase='EXTERNAL_CLOSED'
        """.trimIndent(), lockPredicate = scope, probe = probe)
    }

    private suspend fun updateCurrentUpload(params: Map<String, String>, update: String,
        lockPredicate: String = "$predicate AND upload_token=CAST(:token AS uuid)", probe: ExternalProbe? = null): Boolean =
        storageTransaction {
            if (ioDrain != null) execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (ioDrain != null) {
                if (!ioDrain.admit(this)) return@storageTransaction false
            }
            // A lock-only blocker need not make UPDATE re-evaluate a predicate
            // it checked before waiting. Compare the deadline after acquiring the row.
            if (fetchAll("""
                SELECT 1 FROM nd_payload WHERE $lockPredicate AND $migrationRestoreOpen FOR UPDATE
            """.trimIndent(), params - "digest" - "version").isEmpty()) return@storageTransaction false
            if (execute(update, params) != 1L) return@storageTransaction false
            probe?.finish(this)
            true
        }

    internal suspend fun <R> referenceTransaction(context: DbContext, block: suspend DbContext.() -> R): R =
        references.transaction(context, block)

    internal suspend fun <R> routedReferenceTransaction(context: DbContext, verifyExit: suspend DbContext.() -> Unit,
        block: suspend DbContext.() -> R): R = references.transaction(context, block, verifyExit)

    internal fun multipartReferenceBridge() = PayloadReferenceTransaction(db, ::requireReferenceIsolation)

    private suspend fun requireReferenceIsolation(tx: DbContext): Boolean {
        if (ioDrain != null) return ioDrain.admitReferenceChange(tx)
        val state = tx.fetchAll("""
            SELECT current_setting('transaction_isolation') AS level, $migrationRestoreOpen AS writable,
                   to_regclass('public.nd_payload_io_drain') IS NOT NULL AS drain_installed
        """.trimIndent()).single()
        check(state.string("level") == "read committed") {
            "Payload references require READ COMMITTED"
        }
        // Even a non-draining client must respect a cut made by another instance of this tenant.
        return state.boolean("writable") &&
            (!state.boolean("drain_installed") || PayloadIoDrain(db, tenant).admit(tx))
    }

    /** Lock the authorized owner before touching the payload, inside `db.transaction(catalog)`. */
    suspend fun attach(objectKey: String, owner: String): Boolean {
        references.requireEnlisted()
        if (!owner.isPayloadOwner()) return false
        val original = attachUnbound(objectKey, owner) ?: return false
        return trackManagedReference(objectKey, owner, true, original)
    }

    private suspend fun trackManagedReference(objectKey: String, owner: String, attached: Boolean, original: Row): Boolean {
        val bound = original.stringOrNull("migration_bound_owner") != null
        val binding = if (bound) "=:owner" else "IS NULL"
        references.onExit(objectKey, owner, original.string("binding")) { expected ->
            verifyReference("""$predicate AND $unboundUpload AND $directOwner IS NULL
                AND (to_jsonb(nd_payload)->>'migration_bound_owner') $binding
                AND NOT coalesce((to_jsonb(nd_payload)->>'migration_owner_pending')::boolean,false)""",
                key(objectKey) + ("owner" to owner), attached, expected, bound)
        }
        return true
    }

    internal suspend fun verifyMultipartReference(params: Map<String, String>, versioned: Boolean, attached: Boolean, expected: String) =
        verifyReference("${versionedMultipartScope(versioned)} AND multipart_step='VERIFIED'", params, attached, expected, true)

    // Only state may change on promotion. Pin the provider version, digest and retention before DML.
    private val referenceBinding = "encode(sha256(convert_to((to_jsonb(nd_payload)-'state')::text,'UTF8')),'hex')"

    private suspend fun verifyReference(profile: String, params: Map<String, String>, attached: Boolean,
        expected: String, exclusive: Boolean) {
        if (db.fetchAll("""
            SELECT 1 FROM nd_payload WHERE $profile AND state='LIVE' AND NOT cleanup_final AND $migrationRestoreOpen
              AND $referenceBinding=:expected
              AND EXISTS (SELECT FROM nd_payload_ref WHERE $predicate AND owner=:owner)=:attached
              ${if (exclusive) "AND NOT EXISTS (SELECT FROM nd_payload_ref WHERE $predicate AND owner<>:owner)" else ""}
        """.trimIndent(), params + mapOf("attached" to attached, "expected" to expected)).isEmpty()) throw PayloadReferencePaused()
    }

    // MigrationBatches already owns the transfer gate and the staged payload row.
    internal suspend fun pinMigrationBatch(objectKey: String, receipt: String): Boolean {
        check(db.inTransaction())
        return attachUnbound(objectKey, "$MIGRATION_PIN$receipt") != null
    }

    private suspend fun attachUnbound(objectKey: String, owner: String): Row? {
        val row = lock(objectKey, ownershipChange = true, reference = true) ?: return null
        if (row.stringOrNull("multipart_owner") != null || row.stringOrNull("direct_owner") != null) return null
        if (row.stringOrNull("migration_bound_owner") != null) return null
        if (row.string("state") !in setOf("STAGED", "LIVE") || row.integrityProblem() != null) return null
        return row.takeIf { attachLocked(objectKey, owner, row) }
    }

    private suspend fun attachLocked(objectKey: String, owner: String, payload: Row): Boolean = db.joinedMutation {
        // Read after acquiring the payload lock. A replay must not fire reference or promotion triggers.
        val live = payload.string("state") == "LIVE"
        if (live && hasReference(objectKey, owner)) return@joinedMutation true
        val args = key(objectKey) + ("owner" to owner)
        if (execute("INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (:tenant,CAST(:key AS uuid),:owner) ON CONFLICT DO NOTHING",
                args) != 1L) throw PayloadReferencePaused()
        // Zero-row UPDATE still fires statement triggers. A LIVE object only needs a new reference.
        if (live) {
            if (!hasReference(objectKey, owner)) throw PayloadReferencePaused()
            return@joinedMutation true
        }
        val linked = fetchAll("""
            WITH promoted AS (
                UPDATE nd_payload SET state='LIVE' WHERE $predicate AND state='STAGED'
                RETURNING tenant,object_key,state
            )
            SELECT 1 FROM nd_payload_ref WHERE $predicate AND owner=:owner AND (
                EXISTS (SELECT 1 FROM promoted WHERE $predicate AND state='LIVE') OR
                EXISTS (SELECT 1 FROM nd_payload WHERE $predicate AND state='LIVE')
            )
        """.trimIndent(), args)
        if (linked.isEmpty()) throw PayloadReferencePaused()
        true
    }

    /** Enlist with `db.transaction(catalog)`, then lock the host's authenticated owner record. */
    suspend fun attachExternal(owner: String, upload: PayloadUpload): Boolean {
        val row = lockDirectReference(owner, upload) ?: return false
        if (row.integrityProblem() != null) return false
        if (!attachLocked(upload.key, owner, row)) return false
        return trackDirectReference(owner, upload, true, row.string("binding"))
    }

    /** The same owner, handle and transaction requirements apply to detaching. */
    suspend fun detachExternal(owner: String, upload: PayloadUpload): Boolean {
        val row = lockDirectReference(owner, upload) ?: return false
        if (!detachLocked(upload.key, owner)) return false
        return trackDirectReference(owner, upload, false, row.string("binding"))
    }

    private suspend fun trackDirectReference(owner: String, upload: PayloadUpload, attached: Boolean, binding: String): Boolean {
        references.onExit(upload.key, owner, binding) { expected ->
            verifyReference("${directScope(owner)} AND upload_phase='EXTERNAL_CLOSED'", directParams(owner, upload),
                attached, expected, true)
        }
        return true
    }

    private suspend fun lockDirectReference(owner: String, upload: PayloadUpload): Row? {
        checkNotNull(externalClosureVerifier)
        references.requireEnlisted()
        return db.fetchAll("""
            SELECT state,integrity_problem,$referenceBinding AS binding FROM nd_payload WHERE ${directScope(owner)}
              AND upload_phase='EXTERNAL_CLOSED' AND state IN ('STAGED','LIVE') AND $migrationRestoreOpen FOR UPDATE
        """.trimIndent(), directParams(owner, upload)).singleOrNull()
    }

    internal suspend fun reserveMultipart(owner: String, store: String, uploadMillis: Long, retainMillis: Long,
        versioned: Boolean, recoverableLifecycle: Boolean, recoverablePart: Boolean): MultipartReservation =
        externalAdmission { reserveMultipartRow(owner, store, uploadMillis, retainMillis, versioned, recoverableLifecycle, recoverablePart) }

    private suspend fun reserveMultipartRow(owner: String, store: String, uploadMillis: Long, retainMillis: Long,
        versioned: Boolean, recoverableLifecycle: Boolean, recoverablePart: Boolean): MultipartReservation {
        outsideTransaction()
        require(!recoverableLifecycle || versioned && closedExternal)
        require(!recoverablePart || recoverableLifecycle)
        require(uploadMillis in 1..86_400_000 && retainMillis in uploadMillis..2_592_000_000)
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (ioDrain?.admit(this) == false) return@storageTransaction null
            if (!reserveCleanupCapacity()) return@storageTransaction null
            fetchAll("""
                INSERT INTO nd_payload(tenant,upload_until,retain_until,upload_phase,multipart_owner,multipart_store,multipart_step
                    ${if (versioned) ",multipart_nonce" else ""}${if (recoverableLifecycle) ",multipart_lifecycle_recovery" else ""}
                    ${if (recoverablePart) ",multipart_part_recovery" else ""})
                VALUES (:tenant,clock_timestamp()+CAST(:upload AS bigint)*interval '1 millisecond',
                    clock_timestamp()+CAST(:retain AS bigint)*interval '1 millisecond','EXTERNAL_CLAIMED',:owner,:store,'CREATING'
                    ${if (versioned) ",gen_random_uuid()" else ""}${if (recoverableLifecycle) ",true" else ""}
                    ${if (recoverablePart) ",true" else ""})
                RETURNING object_key::text AS key,upload_token::text AS token,
                    ${if (versioned) "multipart_nonce::text" else "NULL::text"} AS nonce
            """.trimIndent(), mapOf("tenant" to tenant, "upload" to uploadMillis, "retain" to retainMillis,
                "owner" to owner, "store" to store)).single().let {
                    val upload = PayloadUpload(it.string("key"), it.string("token"))
                    val nonce = it.stringOrNull("nonce")
                    val params = directParams(owner, upload) + ("store" to store)
                    verifyReservation(if (versioned) params + ("nonce" to checkNotNull(nonce)) else params, """
                        ${versionedMultipartScope(versioned)} AND multipart_step='CREATING'
                        AND upload_phase='EXTERNAL_CLAIMED' AND $directOwner IS NULL
                        ${if (versioned) "AND multipart_nonce=CAST(:nonce AS uuid)" else ""}
                        AND coalesce((to_jsonb(nd_payload)->>'multipart_lifecycle_recovery')::boolean,false)=$recoverableLifecycle
                        AND coalesce((to_jsonb(nd_payload)->>'multipart_part_recovery')::boolean,false)=$recoverablePart
                    """.trimIndent())
                    MultipartReservation(upload, nonce)
                }
        } ?: throw PayloadUploadUnavailable()
    }

    private val multipartScope get() = "$predicate AND upload_token=CAST(:token AS uuid) AND multipart_owner=:owner AND multipart_store=:store"
    private fun versionedMultipartScope(versioned: Boolean) = "$multipartScope AND ${multipartMode(versioned)}"
    private fun multipartMode(versioned: Boolean) = "(to_jsonb(nd_payload)->>'multipart_nonce') IS ${if (versioned) "NOT " else ""}NULL"

    internal suspend fun admitMultipart(params: Map<String, String>, operation: MultipartOperation,
        manifest: List<S3CompletedPart> = emptyList(), versioned: Boolean = false, trackedPartNumber: Int? = null): MultipartAdmission? {
        outsideTransaction()
        check((operation == MultipartOperation.COMPLETING) == manifest.isNotEmpty())
        check(trackedPartNumber == null || (operation == MultipartOperation.PART && versioned && trackedPartNumber in 1..4))
        return storageTransaction {
            if (closedExternal) execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (closedExternal) {
                if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction null
            }
            val scope = versionedMultipartScope(versioned)
            if (fetchAll("SELECT 1 FROM nd_payload WHERE $scope AND $migrationRestoreOpen FOR UPDATE",
                    params).isEmpty()) return@storageTransaction null
            val live = if (operation == MultipartOperation.ABORTING) "" else "AND upload_until>clock_timestamp()"
            val manifestConditions = manifest.mapIndexed { index, part ->
                val receipt = "multipart_receipts->'${part.number}'"
                val size = if (index == manifest.lastIndex) "" else " AND ($receipt->>'size')::integer>=5242880"
                "AND $receipt->>'etag'=:etag$index$size"
            }.joinToString(" ")
            val etags = manifest.mapIndexed { index, part -> "etag$index" to part.etag }.toMap()
            val pin = if (versioned && operation == MultipartOperation.COMPLETING) manifest.indices.joinToString(",") {
                "jsonb_build_object('number',${manifest[it].number},'etag',CAST(:etag$it AS text))"
            } else null
            val tracking = if (trackedPartNumber == null) "" else """
                ,multipart_part_attempt=CASE WHEN multipart_part_recovery THEN gen_random_uuid() END,
                 multipart_part_number=CASE WHEN multipart_part_recovery THEN CAST(:part AS integer) END
            """.trimIndent()
            fetchAll("""
                UPDATE nd_payload SET multipart_step=:operation $tracking
                  ${if (pin == null) "" else ",multipart_completion_manifest=jsonb_build_array($pin)"} WHERE $scope
                  AND multipart_step='OPEN' AND state='UPLOADING' $live $manifestConditions
                RETURNING multipart_id,${if (trackedPartNumber != null) "multipart_part_attempt::text" else "NULL::text"} AS part_attempt
            """.trimIndent(), params + ("operation" to operation.name) + etags +
                (trackedPartNumber?.let { mapOf("part" to it) } ?: emptyMap())).singleOrNull()?.let {
                MultipartAdmission(it.string("multipart_id"), it.stringOrNull("part_attempt"))
            }
        }
    }

    internal suspend fun recordMultipartCreated(params: Map<String, String>, uploadId: String, versioned: Boolean) = ioTransaction {
        val scope = versionedMultipartScope(versioned)
        val args = params + ("id" to uploadId)
        val changed = execute("""
            UPDATE nd_payload SET multipart_id=:id,multipart_step='OPEN'
              WHERE $scope AND multipart_step='CREATING'
        """.trimIndent(), args)
        check(changed == 1L || (versioned && fetchAll("""
            SELECT 1 FROM nd_payload WHERE $scope AND multipart_id=:id AND $migrationRestoreOpen
        """.trimIndent(), args).isNotEmpty()))
    }

    internal suspend fun claimExpiredMultipartAbort(store: String, versioned: Boolean): ExpiredMultipartAbort? =
        storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (ioDrain?.admit(this) == false) return@storageTransaction null
            // Claim one at a time: a process loss must not strand a whole batch before I/O.
            fetchAll("""
                WITH candidate AS (
                    SELECT object_key FROM nd_payload
                    WHERE tenant=:tenant AND multipart_store=:store AND multipart_step='OPEN'
                      AND ${multipartMode(versioned)}
                      AND NOT cleanup_final AND state='UPLOADING' AND upload_until<=statement_timestamp()
                      AND $migrationRestoreOpen
                    ORDER BY upload_until,object_key LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE nd_payload p SET multipart_step='ABORTING'
                FROM candidate WHERE p.tenant=:tenant AND p.object_key=candidate.object_key
                RETURNING p.object_key::text AS key,p.upload_token::text AS token,p.multipart_owner,p.multipart_id
            """.trimIndent(), mapOf("tenant" to tenant, "store" to store)).singleOrNull()?.let {
                ExpiredMultipartAbort(it.string("multipart_owner"), PayloadUpload(it.string("key"), it.string("token")),
                    it.string("multipart_id"))
            }
        }

    internal suspend fun recordMultipartReceipt(params: Map<String, String>, uploadId: String, operation: MultipartOperation,
        part: S3CompletedPart? = null, byteCount: Int = 0, versioned: Boolean = false, partAttempt: String? = null): Boolean {
        check((operation == MultipartOperation.PART) == (part != null))
        check(!versioned || operation != MultipartOperation.COMPLETING)
        check(partAttempt == null || (versioned && part != null))
        val next = when (operation) {
            MultipartOperation.PART -> "OPEN"
            MultipartOperation.COMPLETING -> "COMPLETE"
            MultipartOperation.ABORTING -> "ABORTED"
        }
        val receipts = if (part == null) "'{}'::jsonb" else """
            jsonb_set(multipart_receipts, ARRAY[CAST(:number AS text)],
                jsonb_build_object('etag',CAST(:etag AS text),'size',CAST(:bytes AS integer)))
        """.trimIndent()
        val receiptParams = part?.let {
            mapOf("number" to it.number.toString(), "etag" to it.etag, "bytes" to byteCount.toString())
        }.orEmpty()
        return ioTransaction {
            val scope = versionedMultipartScope(versioned)
            val clearAttempt = if (partAttempt == null) "" else "multipart_part_attempt=NULL,multipart_part_number=NULL,"
            val tracked = if (partAttempt == null) "" else
                "AND multipart_part_attempt=CAST(:attempt AS uuid) AND multipart_part_number=CAST(:number AS integer) AND $migrationRestoreOpen"
            val attemptParams = partAttempt?.let { mapOf("attempt" to it) }.orEmpty()
            val changed = execute("""
                UPDATE nd_payload SET multipart_step=:next,
                  upload_phase=CASE WHEN :next='OPEN' THEN 'EXTERNAL_CLAIMED' ELSE 'EXTERNAL_CLOSED' END,
                  multipart_receipts=$receipts,
                  $clearAttempt
                  next_cleanup_at=clock_timestamp()
                WHERE $scope AND multipart_id=:id AND multipart_step=:operation $tracked
            """.trimIndent(), params + receiptParams + attemptParams +
                mapOf("id" to uploadId, "operation" to operation.name, "next" to next))
            if (partAttempt != null) return@ioTransaction changed == 1L
            check(changed == 1L || (versioned && operation == MultipartOperation.ABORTING && fetchAll("""
                SELECT 1 FROM nd_payload WHERE $scope AND multipart_id=:id AND multipart_step='ABORTED' AND $migrationRestoreOpen
            """.trimIndent(), params + ("id" to uploadId)).isNotEmpty()))
            true
        }
    }

    internal suspend fun recordMultipartVersion(params: Map<String, String>, uploadId: String, version: String): Boolean =
        recordMultipartVersion(params, uploadId, version, null)

    private suspend fun recordMultipartVersion(params: Map<String, String>, uploadId: String, version: String,
        probe: ExternalProbe?): Boolean {
        require(validProviderVersion(version))
        val scope = versionedMultipartScope(true)
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction false
            val args = params + ("id" to uploadId)
            val row = fetchAll("""
                SELECT multipart_step,multipart_completed_version FROM nd_payload
                WHERE $scope AND multipart_id=:id AND $migrationRestoreOpen FOR UPDATE
            """.trimIndent(), args).singleOrNull() ?: return@storageTransaction false
            row.stringOrNull("multipart_completed_version")?.let { return@storageTransaction it == version }
            val changed = execute("""
                UPDATE nd_payload SET multipart_step='COMPLETE',upload_phase='EXTERNAL_CLOSED',
                  multipart_completed_version=:version,multipart_receipts='{}'::jsonb,next_cleanup_at=clock_timestamp()
                WHERE $scope AND multipart_id=:id AND multipart_step='COMPLETING'
            """.trimIndent(), args + ("version" to version)) == 1L
            if (changed) probe?.finish(this)
            changed
        }
    }

    internal suspend fun recoverMultipartVersion(params: Map<String, String>, find: suspend (String) -> String?): Boolean {
        outsideTransaction()
        val scope = versionedMultipartScope(true)
        val row = metadata("""
            SELECT multipart_nonce::text AS nonce,multipart_id,multipart_step,multipart_completed_version
            FROM nd_payload WHERE $scope AND $migrationRestoreOpen
        """.trimIndent(), params).singleOrNull() ?: return false
        if (row.stringOrNull("multipart_completed_version") != null) return true
        if (row.string("multipart_step") != "COMPLETING") return false
        return externalProbe("MULTIPART_FIND_VERSION", params, "$scope AND multipart_step='COMPLETING'") {
            val version = find(row.string("nonce")) ?: return@externalProbe false
            recordMultipartVersion(params, row.string("multipart_id"), version, it)
        } == true
    }

    /** V083 operator job, never an upload callback. Only releases independently
     * witnessed lookups; closure and exact-version absence still require fresh proof. */
    suspend fun releaseDrainedDirectProbes(limit: Int): Int {
        outsideTransaction()
        check(closedExternal && externalClosureVerifier != null)
        require(limit in 1..100)
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction 0
            // Filter stale witnesses before LIMIT. V082 rechecks under the same lock
            // and commits each exact release receipt together with the probe removal.
            fetchAll("""
                WITH due AS MATERIALIZED (
                    SELECT a.* FROM nd_payload p
                    JOIN nd_payload_external_probe x USING (tenant,object_key)
                    JOIN nd_direct_probe_attestation a ON (a.tenant,a.object_key,a.token,a.kind,a.direct_owner)
                        =(p.tenant,p.object_key,x.token,x.kind,p.direct_owner)
                    WHERE p.tenant=:tenant AND p.multipart_owner IS NULL AND $migrationRestoreOpen
                      AND a.upload_digest=encode(sha256(convert_to(p.upload_token::text,'UTF8')),'hex')
                      AND CASE x.kind
                        WHEN 'DIRECT_CLOSE' THEN p.upload_phase='EXTERNAL_CLAIMED'
                        WHEN 'DIRECT_VERIFY' THEN p.upload_phase='EXTERNAL_CLOSED' AND p.state='UPLOADING'
                        WHEN 'VERSION_DELETE_PROOF' THEN p.state='RETIRING' AND NOT p.cleanup_final AND EXISTS (
                            SELECT FROM nd_payload_version_delete d WHERE (d.tenant,d.object_key)=(p.tenant,p.object_key)
                              AND d.attempt_id=a.delete_attempt AND d.version_id=p.provider_version AND d.settled_at IS NULL)
                        ELSE false END
                    ORDER BY a.witnessed_at,p.object_key LIMIT :limit FOR UPDATE OF p SKIP LOCKED
                )
                SELECT count(*) FILTER (WHERE nd_release_direct_probe(tenant,object_key,direct_owner,
                    upload_digest,kind,token,delete_attempt,evidence_id)) AS released FROM due
            """.trimIndent(), mapOf("tenant" to tenant, "limit" to limit)).single().long("released").toInt()
        }
    }

    internal suspend fun releaseDrainedMultipartProbes(store: String, limit: Int): Int {
        outsideTransaction()
        check(closedExternal)
        require(limit in 1..100)
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction 0
            // Match before LIMIT so stale attestations cannot starve a different live probe.
            fetchAll("""
                WITH candidates AS MATERIALIZED (
                    SELECT p.tenant,p.object_key,x.token FROM nd_payload p
                    JOIN nd_payload_external_probe x USING (tenant,object_key)
                    JOIN nd_multipart_probe_drain d ON (d.tenant,d.object_key,d.token,d.kind,d.store,d.nonce)
                        =(p.tenant,p.object_key,x.token,x.kind,p.multipart_store,p.multipart_nonce)
                    WHERE p.tenant=:tenant AND p.multipart_store=:store
                      AND CASE x.kind
                        WHEN 'MULTIPART_LIFECYCLE_INITIATE' THEN p.multipart_lifecycle_recovery
                        WHEN 'MULTIPART_LIFECYCLE_ABORT' THEN p.multipart_lifecycle_recovery
                        WHEN 'MULTIPART_EXPIRED_PART' THEN to_jsonb(p)->>'multipart_part_recovery'='true'
                        ELSE x.kind IN ('MULTIPART_FIND_VERSION','MULTIPART_VERIFY','VERSION_DELETE_PROOF')
                      END
                    ORDER BY d.witnessed_at,p.object_key LIMIT :limit FOR UPDATE OF p SKIP LOCKED
                )
                SELECT count(*) FILTER (WHERE nd_release_multipart_probe(tenant,object_key,token)) AS released
                FROM candidates
            """.trimIndent(), mapOf("tenant" to tenant, "store" to store, "limit" to limit)).single().long("released").toInt()
        }
    }

    internal suspend fun claimMultipartVersionLookup(store: String, retryMillis: Long): MultipartRecovery? =
        claimMultipartRecovery(store, retryMillis, "multipart_nonce IS NOT NULL AND multipart_step='COMPLETING'")

    internal suspend fun claimMultipartLifecycleLookup(store: String, retryMillis: Long): MultipartRecovery? =
        claimMultipartRecovery(store, retryMillis, "multipart_lifecycle_recovery AND multipart_step IN ('CREATING','ABORTING')")

    internal suspend fun claimExpiredMultipartPartLookup(store: String, retryMillis: Long): MultipartRecovery? =
        claimMultipartRecovery(store, retryMillis, expiredPart)

    private val expiredPart get() = "multipart_part_recovery AND multipart_step='PART' AND upload_until<=clock_timestamp()"

    private suspend fun claimMultipartRecovery(store: String, retryMillis: Long, eligible: String): MultipartRecovery? =
        sweepWhenOpen {
            fetchAll("""
                WITH due AS (
                    SELECT object_key FROM nd_payload WHERE tenant=:tenant AND multipart_store=:store
                      AND $eligible AND $migrationRestoreOpen
                      AND next_cleanup_at<=clock_timestamp()
                      AND NOT EXISTS (SELECT 1 FROM nd_payload_external_probe p
                          WHERE (p.tenant,p.object_key)=(nd_payload.tenant,nd_payload.object_key))
                    ORDER BY next_cleanup_at,object_key LIMIT 1 FOR UPDATE SKIP LOCKED
                ) UPDATE nd_payload p SET next_cleanup_at=clock_timestamp()+CAST(:retry AS bigint)*interval '1 millisecond'
                FROM due WHERE p.tenant=:tenant AND p.object_key=due.object_key
                RETURNING p.object_key::text AS key,p.upload_token::text AS token,p.multipart_owner,p.multipart_step
            """.trimIndent(), mapOf("tenant" to tenant, "store" to store, "retry" to retryMillis))
        }?.singleOrNull()?.let {
            MultipartRecovery(it.string("multipart_owner"), PayloadUpload(it.string("key"), it.string("token")), it.string("multipart_step"))
        }

    // A verifier can return normally after shutdown. Check both its timeout scope and the
    // owning worker before using evidence to admit another request or consume a probe.
    private suspend fun multipartEvidence(verify: suspend () -> String?): String? {
        val evidence = withTimeoutOrNull(EXTERNAL_PROOF_TIMEOUT_MILLIS) {
            currentCoroutineContext().ensureActive()
            val result = verify()
            currentCoroutineContext().ensureActive()
            result
        }
        currentCoroutineContext().ensureActive()
        return evidence?.takeIf { it.length in 1..128 && it.all { char -> char in '!'..'~' } }
    }

    /** Advance only the original expired PART after independent proof; no part receipt is inferred. */
    internal suspend fun beginExpiredMultipartPartAbort(params: Map<String, String>,
        verifier: PayloadMultipartPartQuiescenceVerifier): String? {
        currentCoroutineContext().ensureActive()
        outsideTransaction()
        val scope = "${versionedMultipartScope(true)} AND $expiredPart"
        val row = metadata("""
            SELECT multipart_nonce::text AS nonce,multipart_id,multipart_part_attempt::text AS attempt,multipart_part_number
            FROM nd_payload WHERE $scope AND $migrationRestoreOpen
        """.trimIndent(), params).singleOrNull() ?: return null
        val attempt = PayloadMultipartPartAttempt(tenant, params.getValue("key"), params.getValue("store"),
            row.string("nonce"), row.string("multipart_id"), row.string("attempt"), row.int("multipart_part_number"))
        val active = "$scope AND multipart_part_attempt=CAST(:attempt AS uuid)"
        val exact = params + ("attempt" to attempt.attemptId)
        return externalProbe("MULTIPART_EXPIRED_PART", exact, active) { probe ->
            val evidence = multipartEvidence { verifier.verify(attempt) } ?: return@externalProbe false
            storageTransaction {
                execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                limitDurableWaits(statementMillis = 5_000)
                if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction false
                if (fetchAll("SELECT 1 FROM nd_payload WHERE $active AND $migrationRestoreOpen FOR UPDATE",
                        exact).isEmpty()) return@storageTransaction false
                currentCoroutineContext().ensureActive()
                check(execute("""
                    INSERT INTO nd_payload_multipart_part_proof(tenant,object_key,multipart_nonce,multipart_store,upload_id,attempt_id,part_number,evidence_id)
                    VALUES (:tenant,CAST(:key AS uuid),CAST(:nonce AS uuid),:store,:id,CAST(:attempt AS uuid),:part,:evidence)
                """.trimIndent(), key(attempt.objectKey) + mapOf("nonce" to attempt.nonce, "store" to attempt.storageId,
                    "id" to attempt.uploadId, "attempt" to attempt.attemptId, "part" to attempt.partNumber, "evidence" to evidence)) == 1L)
                check(execute("""
                    UPDATE nd_payload SET multipart_step='ABORTING',multipart_part_attempt=NULL,multipart_part_number=NULL,
                        next_cleanup_at=clock_timestamp()
                    WHERE $active
                """.trimIndent(), exact) == 1L)
                checkNotNull(probe).finish(this)
                true
            }
        }.takeIf { it == true }?.let { attempt.uploadId }
    }

    internal suspend fun recoverMultipartLifecycle(params: Map<String, String>, mutation: PayloadMultipartMutation,
        quiescence: PayloadMultipartQuiescenceVerifier,
        observe: suspend (PayloadMultipartMutationAttempt) -> MultipartMutationObservation?): Boolean {
        currentCoroutineContext().ensureActive()
        outsideTransaction()
        val scope = "${versionedMultipartScope(true)} AND multipart_lifecycle_recovery"
        val step = if (mutation == PayloadMultipartMutation.INITIATE) "CREATING" else "ABORTING"
        val row = metadata("""
            SELECT multipart_nonce::text AS nonce,multipart_id,multipart_step,
                EXISTS (SELECT FROM nd_payload_multipart_lifecycle_proof p
                    WHERE (p.tenant,p.object_key)=(nd_payload.tenant,nd_payload.object_key) AND p.operation=:mutation) AS proved
            FROM nd_payload WHERE $scope AND $migrationRestoreOpen
        """.trimIndent(), params + ("mutation" to mutation.name)).singleOrNull() ?: return false
        if (row.boolean("proved")) return true
        if (row.string("multipart_step") != step) return false
        val attempt = PayloadMultipartMutationAttempt(tenant, params.getValue("key"), params.getValue("store"),
            row.string("nonce"), mutation, row.stringOrNull("multipart_id"))
        val token = acquireExternalProbe("MULTIPART_LIFECYCLE_${mutation.name}", params, "$scope AND multipart_step='$step'")
            ?: return false
        val settled = run {
            val evidence = multipartEvidence { quiescence.verify(attempt) } ?: return@run false
            val observed = observe(attempt)
            currentCoroutineContext().ensureActive()
            if (observed == null) return@run false
            if (mutation == PayloadMultipartMutation.ABORT && observed != MultipartMutationObservation.Absent) return@run false
            settleMultipartLifecycle(params, scope, step, attempt, evidence, observed, token)
        }
        if (!settled) releaseExternalProbe(params, token)
        return settled
    }

    private suspend fun settleMultipartLifecycle(params: Map<String, String>, scope: String, step: String,
        attempt: PayloadMultipartMutationAttempt, evidence: String, observed: MultipartMutationObservation,
        token: String): Boolean = storageTransaction {
        execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
        limitDurableWaits(statementMillis = 5_000)
        if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction false
        val row = fetchAll("""
            SELECT multipart_nonce::text AS nonce,multipart_id FROM nd_payload
            WHERE $scope AND multipart_step='$step' AND $migrationRestoreOpen FOR UPDATE
        """.trimIndent(), params).singleOrNull() ?: return@storageTransaction false
        if (row.string("nonce") != attempt.nonce || row.stringOrNull("multipart_id") != attempt.uploadId) return@storageTransaction false
        currentCoroutineContext().ensureActive()
        val id = (observed as? MultipartMutationObservation.Open)?.uploadId ?: attempt.uploadId
        require(id == null || id.length in 1..1024 && id.all { it in '!'..'~' })
        check(execute("""
            INSERT INTO nd_payload_multipart_lifecycle_proof(tenant,object_key,operation,upload_id,evidence_id)
            VALUES (:tenant,CAST(:key AS uuid),:op,NULLIF(:id,''),:evidence)
        """.trimIndent(), key(attempt.objectKey) + mapOf("op" to attempt.mutation.name, "id" to id.orEmpty(), "evidence" to evidence)) == 1L)
        val assignment = when {
            observed is MultipartMutationObservation.Open -> "multipart_step='OPEN',multipart_id=:id"
            attempt.mutation == PayloadMultipartMutation.INITIATE ->
                "multipart_step='CREATE_CLOSED', upload_phase='EXTERNAL_CLOSED', state='DELETED', cleanup_final=true"
            else -> "multipart_step='ABORTED', upload_phase='EXTERNAL_CLOSED', multipart_receipts='{}'::jsonb"
        }
        check(execute("""
            UPDATE nd_payload SET $assignment,next_cleanup_at=clock_timestamp() WHERE $scope AND multipart_step='$step'
        """.trimIndent(), if (observed is MultipartMutationObservation.Open) params + ("id" to observed.uploadId) else params) == 1L)
        // Publishing OPEN must not leave a prior INITIATE probe blocking a subsequent Abort.
        deleteExternalProbe(params, token)
        true
    }

    private suspend fun canVerifyMultipart(params: Map<String, String>): Boolean =
        metadata("""
            SELECT 1 FROM nd_payload WHERE ${versionedMultipartScope(false)} AND multipart_step='COMPLETE'
              AND state='UPLOADING' AND upload_until>clock_timestamp()
              AND $migrationRestoreOpen
        """.trimIndent(), params).isNotEmpty()

    internal suspend fun verifyAndStageMultipart(params: Map<String, String>, digest: String,
        verify: suspend () -> Boolean): Boolean {
        if (!closedExternal && !canVerifyMultipart(params)) return false
        return externalProbe("MULTIPART_VERIFY", params,
            "${versionedMultipartScope(false)} AND multipart_step='COMPLETE' AND state='UPLOADING' AND upload_until>clock_timestamp()") {
            verify() && stageMultipart(params, digest, it)
        } == true
    }

    private suspend fun stageMultipart(params: Map<String, String>, digest: String, probe: ExternalProbe?): Boolean =
        updateCurrentUpload(params + ("digest" to digest), """
            UPDATE nd_payload SET state='STAGED', multipart_step='VERIFIED', digest=:digest WHERE ${versionedMultipartScope(false)}
              AND multipart_step='COMPLETE' AND state='UPLOADING' AND upload_until>clock_timestamp()
        """.trimIndent(), lockPredicate = multipartScope, probe = probe)

    internal suspend fun verifyAndStageMultipartVersion(params: Map<String, String>, digest: String,
        verify: suspend (String) -> Boolean): Boolean {
        val scope = versionedMultipartScope(true)
        return externalProbe("MULTIPART_VERIFY", params,
            "$scope AND multipart_step='COMPLETE' AND state='UPLOADING' AND upload_until>clock_timestamp()") {
            val row = metadata("""
                SELECT multipart_completed_version FROM nd_payload
                  WHERE $scope AND multipart_step='COMPLETE' AND $migrationRestoreOpen
            """.trimIndent(), params).singleOrNull() ?: return@externalProbe false
            if (!verify(row.string("multipart_completed_version"))) return@externalProbe false
            updateCurrentUpload(params + ("digest" to digest), """
                UPDATE nd_payload SET state='STAGED', multipart_step='VERIFIED', digest=:digest,
                  provider_version=multipart_completed_version WHERE $scope
                  AND multipart_step='COMPLETE' AND state='UPLOADING' AND upload_until>clock_timestamp()
            """.trimIndent(), lockPredicate = scope, probe = it)
        } == true
    }

    internal suspend fun verifiedMultipartVersion(params: Map<String, String>): String? {
        outsideTransaction()
        return metadata("""
            SELECT p.provider_version FROM nd_payload p
            WHERE $multipartScope AND p.multipart_nonce IS NOT NULL AND p.multipart_step='VERIFIED'
              AND p.state='LIVE' AND p.integrity_problem IS NULL AND $migrationRestoreOpen
              AND EXISTS (SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key) AND r.owner=:owner)
        """.trimIndent(), params).singleOrNull()?.stringOrNull("provider_version")
    }

    internal suspend fun attachMultipart(params: Map<String, String>, versioned: Boolean): String? {
        check(db.inTransaction())
        val row = db.fetchAll("""
            SELECT state,integrity_problem,$referenceBinding AS binding FROM nd_payload
            WHERE ${versionedMultipartScope(versioned)} AND multipart_step='VERIFIED'
              AND $migrationRestoreOpen FOR UPDATE
        """.trimIndent(), params).singleOrNull() ?: return null
        if (row.string("state") !in setOf("STAGED", "LIVE") || row.integrityProblem() != null) return null
        return row.string("binding").takeIf { attachLocked(params.getValue("key"), params.getValue("owner"), row) }
    }

    internal suspend fun detachMultipart(params: Map<String, String>, versioned: Boolean): String? {
        check(db.inTransaction())
        val row = db.fetchAll("""
            SELECT $referenceBinding AS binding FROM nd_payload
            WHERE ${versionedMultipartScope(versioned)} AND multipart_step='VERIFIED' AND $migrationRestoreOpen FOR UPDATE
        """.trimIndent(), params).singleOrNull() ?: return null
        return row.string("binding").takeIf { detachLocked(params.getValue("key"), params.getValue("owner")) }
    }

    /** Join the locked owner transaction. False leaves the reference intact if the last-owner cleanup
     * budget is busy or full. Do not commit the corresponding owner removal on false.
     * A suppressed delete after admission throws [PayloadReferencePaused] and requires rollback.
     */
    suspend fun detach(objectKey: String, owner: String): Boolean {
        references.requireEnlisted()
        if (!owner.isPayloadOwner()) return false
        val row = lock(objectKey, ownershipChange = true, reference = true) ?: return false
        if (row.stringOrNull("multipart_owner") != null || row.stringOrNull("direct_owner") != null) return false
        row.stringOrNull("migration_bound_owner")?.let {
            if (it != owner || row.boolean("migration_owner_pending")) return false
        }
        if (!detachLocked(objectKey, owner)) return false
        return trackManagedReference(objectKey, owner, false, row)
    }

    private suspend fun detachLocked(objectKey: String, owner: String): Boolean {
        if (!db.hasReference(objectKey, owner)) return false
        if (db.fetchAll("SELECT 1 FROM nd_payload_ref WHERE $predicate AND owner<>:owner LIMIT 1",
                key(objectKey) + ("owner" to owner)).isEmpty() && !db.reserveCleanupCapacity()) return false
        return db.joinedMutation {
            if (execute("DELETE FROM nd_payload_ref WHERE $predicate AND owner=:owner",
                    key(objectKey) + ("owner" to owner)) != 1L) throw PayloadReferencePaused()
            true
        }
    }

    /** A fixed, non-renewable lease for a bounded, buffered read. */
    suspend fun <T : Any> read(objectKey: String, owner: String, readerToken: String, leaseMillis: Long,
        getVerified: suspend (key: String, digest: String) -> T): T? =
        readRenewing(objectKey, owner, readerToken, leaseMillis, leaseMillis) { key, digest, _ -> getVerified(key, digest) }

    /** A buffered read with sequential checkpoints. The callback must verify the returned bytes before delivery. */
    suspend fun <T : Any> readRenewing(objectKey: String, owner: String, readerToken: String, leaseMillis: Long,
        hardMillis: Long, getVerified: suspend (key: String, digest: String, renew: suspend () -> Unit) -> T): T? =
        readLeased(objectKey, owner, readerToken, leaseMillis, hardMillis) { key, digest, lease ->
            getVerified(key, digest, lease::renew)
        }

    /** A verified buffered read of one pinned provider version under the ordinary owner lease. */
    suspend fun <T : Any> readVersion(objectKey: String, owner: String, version: String, readerToken: String,
        leaseMillis: Long, hardMillis: Long, getVerified: suspend (String, String, String, PayloadReadLease) -> T): T? {
        require(validProviderVersion(version))
        return readLeased(objectKey, owner, readerToken, leaseMillis, hardMillis, providerVersion = version) { key, digest, lease ->
            getVerified(key, version, digest, lease)
        }
    }

    internal suspend fun <T : Any> readMigrationLeased(source: MigrationPayloadSource, readerToken: String,
        getVerified: suspend (key: String, digest: String, lease: PayloadReadLease) -> T): T? =
        readLeased(source.objectKey, source.owner, readerToken, 8_000, 8_000, migrationSource = source, getVerified = getVerified)

    internal suspend fun <T : Any> readLeased(objectKey: String, owner: String, readerToken: String, leaseMillis: Long,
        hardMillis: Long, migrationSource: MigrationPayloadSource? = null,
        providerVersion: String? = null, migrationReceipt: String? = null,
        getVerified: suspend (key: String, digest: String, lease: PayloadReadLease) -> T): T? {
        outsideTransaction()
        require(leaseMillis in 1..30_000 && hardMillis in leaseMillis..120_000)
        val started = TimeSource.Monotonic.markNow()
        val params = key(objectKey) + ("token" to readerToken)
        val admitted = ioTransaction {
            if (ioDrain?.admit(this) == false) return@ioTransaction null
            val row = lock(objectKey, migrationSource != null, ownershipChange = true) ?: return@ioTransaction null
            if (!row.canReadAs(owner, migrationReceipt)) return@ioTransaction null
            if (row.stringOrNull("provider_version") != providerVersion) return@ioTransaction null
            if (migrationSource != null && !row.matchesMigrationSource(migrationSource)) return@ioTransaction null
            if (!hasReference(objectKey, owner)) return@ioTransaction null
            row.requireHealthy()
            val reader = reserveReader(params, leaseMillis, hardMillis, null) ?: return@ioTransaction null
            row.string("digest") to reader
        } ?: return null
        return readWithLease(objectKey, params, admitted.first, leaseMillis, started, admitted.second, getVerified)
    }

    /** Reserve once with a fresh token. If the commit is unknown, use [readPrepared], not a new reservation. */
    suspend fun prepareRead(objectKey: String, owner: String, readerToken: String, leaseMillis: Long, hardMillis: Long): Boolean {
        outsideTransaction()
        require(leaseMillis in 1..30_000 && hardMillis in leaseMillis..120_000)
        return ioTransaction {
            if (ioDrain?.admit(this) == false) return@ioTransaction false
            val row = lock(objectKey, ownershipChange = true) ?: return@ioTransaction false
            if (!row.canReadAs(owner) || row.stringOrNull("provider_version") != null ||
                !hasReference(objectKey, owner)) return@ioTransaction false
            row.requireHealthy()
            reserveReader(key(objectKey) + ("token" to readerToken), leaseMillis, hardMillis, owner) != null
        }
    }

    private data class ReaderGrant(val version: Long, val deadline: String, val remaining: Long)

    // RETURNING precedes deferred triggers. The tuple location is only compared inside this
    // transaction; the immutable hard deadline fences token reuse across transactions.
    private suspend fun DbContext.installedReader(params: Map<String, String>, written: Row): ReaderGrant {
        flushDurableWrites()
        val row = fetchAll("""
            SELECT version,extract(epoch FROM hard_until)::text AS deadline,
                floor(extract(epoch FROM expires_at-clock_timestamp())*1000)::bigint AS remaining
            FROM nd_payload_reader WHERE $predicate AND token=CAST(:token AS uuid)
              AND ctid::text=:witness AND expires_at<=hard_until AND expires_at>clock_timestamp()
        """.trimIndent(), params + ("witness" to written.string("witness"))).singleOrNull() ?: throw PayloadLeaseExpired()
        return ReaderGrant(row.long("version"), row.string("deadline"), row.long("remaining"))
    }

    private suspend fun DbContext.reserveReader(params: Map<String, String>, leaseMillis: Long, hardMillis: Long,
        reservedOwner: String?): ReaderGrant? {
        if (!readerBudgetGate()) return null
        val written = fetchAll("""
            WITH now AS (SELECT clock_timestamp() AS ts)
            INSERT INTO nd_payload_reader(tenant,object_key,token,expires_at,hard_until,reserved_owner,available)
            SELECT :tenant,CAST(:key AS uuid),CAST(:token AS uuid),ts+CAST(:lease AS bigint)*interval '1 millisecond',
                ts+CAST(:hard AS bigint)*interval '1 millisecond',CAST(:owner AS text),CAST(:owner AS text) IS NOT NULL FROM now
            WHERE NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE $predicate AND expires_at>ts OFFSET 15 LIMIT 1)
              AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE tenant=:tenant AND expires_at>ts OFFSET 63 LIMIT 1)
              AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE expires_at>ts OFFSET 255 LIMIT 1)
            ON CONFLICT DO NOTHING RETURNING ctid::text AS witness
        """.trimIndent(), params + mapOf("lease" to leaseMillis, "hard" to hardMillis, "owner" to reservedOwner))
            .singleOrNull() ?: return null
        return installedReader(params, written)
    }

    // Admission and renewal both fence the active count: an uncommitted renewal could otherwise
    // be invisible while admission counts its previous expiry. Never wait while holding a payload row.
    private suspend fun DbContext.readerBudgetGate(): Boolean =
        fetchAll("SELECT pg_try_advisory_xact_lock(hashtextextended('neton-payload-reader-budget',0)) AS held")
            .single().boolean("held")

    /** Check and claim the reserved token before any I/O, including after an unknown prepare commit. */
    suspend fun <T : Any> readPrepared(objectKey: String, owner: String, readerToken: String, leaseMillis: Long,
        getVerified: suspend (key: String, digest: String, lease: PayloadReadLease) -> T): T? {
        outsideTransaction()
        require(leaseMillis in 1..30_000)
        val started = TimeSource.Monotonic.markNow()
        val params = key(objectKey) + ("token" to readerToken)
        val proven = ioTransaction {
            if (ioDrain?.admit(this) == false) return@ioTransaction null
            val row = lock(objectKey, ownershipChange = true) ?: return@ioTransaction null
            if (!row.canReadAs(owner) || row.stringOrNull("provider_version") != null ||
                !hasReference(objectKey, owner)) return@ioTransaction null
            row.requireHealthy()
            if (!lockReader(params)) return@ioTransaction null
            val claimed = fetchAll("""
                WITH now AS (SELECT clock_timestamp() AS ts)
                UPDATE nd_payload_reader SET available=false,version=version+1 FROM now
                WHERE $predicate AND token=CAST(:token AS uuid) AND reserved_owner=:owner AND available AND expires_at>ts
                RETURNING ctid::text AS witness
            """.trimIndent(), params + ("owner" to owner)).singleOrNull() ?: return@ioTransaction null
            row.string("digest") to installedReader(params, claimed)
        } ?: return null
        return readWithLease(objectKey, params, proven.first, leaseMillis, started, proven.second, getVerified)
    }

    // A stale reference cannot override the locked object's owner or an unpublished handoff.
    private fun Row.canReadAs(owner: String, migrationReceipt: String? = null): Boolean {
        if (string("state") != "LIVE" || boolean("migration_owner_pending")) return false
        if (migrationReceipt == null) {
            if (!owner.isPayloadOwner()) return false
        } else if (owner != "$MIGRATION_PIN$migrationReceipt") return false
        return listOf("direct_owner", "multipart_owner", "migration_bound_owner").all {
            val bound = stringOrNull(it)
            bound == null || bound == owner
        }
    }

    private suspend fun DbContext.hasReference(objectKey: String, owner: String): Boolean =
        fetchAll("SELECT 1 FROM nd_payload_ref WHERE $predicate AND owner=:owner", key(objectKey) + ("owner" to owner)).isNotEmpty()

    // Keep payload -> reader lock order and evaluate the deadline only after any reader wait.
    private suspend fun DbContext.lockReader(params: Map<String, String>): Boolean =
        fetchAll("SELECT 1 FROM nd_payload_reader WHERE $predicate AND token=CAST(:token AS uuid) FOR UPDATE", params).isNotEmpty()

    // A successful mutation consumes its witness in the same transaction. Negative
    // observations and idempotent reads have no mutation to join.
    private inner class ExternalProbe(val params: Map<String, String>, val token: String) {
        var consumed = false
            private set

        suspend fun finish(tx: DbContext) {
            tx.deleteExternalProbe(params, token)
            consumed = true
        }
    }

    private suspend fun <T : Any> externalProbe(kind: String, params: Map<String, String>, eligible: String,
        work: suspend (ExternalProbe?) -> T?): T? {
        if (!closedExternal) return work(null)
        val token = acquireExternalProbe(kind, params, eligible) ?: return null
        val probe = ExternalProbe(params, token)
        // A timeout, cancellation, process loss or ambiguous commit leaves its durable witness.
        val value = work(probe) ?: return null
        if (!probe.consumed) releaseExternalProbe(params, token)
        return value
    }

    private suspend fun acquireExternalProbe(kind: String, params: Map<String, String>, eligible: String): String? =
        storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction null
            if (fetchAll("SELECT 1 FROM nd_payload WHERE $eligible AND $migrationRestoreOpen FOR UPDATE", params).isEmpty())
                return@storageTransaction null
            fetchAll("""
                INSERT INTO nd_payload_external_probe(tenant,object_key,kind)
                VALUES (:tenant,CAST(:key AS uuid),:kind)
                ON CONFLICT DO NOTHING RETURNING token::text AS token
            """.trimIndent(), mapOf("tenant" to tenant, "key" to params.getValue("key"), "kind" to kind))
                .singleOrNull()?.string("token")
        }

    private suspend fun releaseExternalProbe(params: Map<String, String>, token: String) {
        storageTransaction {
            limitDurableWaits(statementMillis = 5_000)
            deleteExternalProbe(params, token)
        }
    }

    private suspend fun DbContext.deleteExternalProbe(params: Map<String, String>, token: String) {
        check(execute("""
            DELETE FROM nd_payload_external_probe WHERE $predicate AND token=CAST(:token AS uuid)
              AND $migrationRestoreOpen
        """.trimIndent(), mapOf("tenant" to tenant, "key" to params.getValue("key"), "token" to token)) == 1L)
    }

    private suspend fun <T : Any> readWithLease(objectKey: String, params: Map<String, String>, digest: String,
        leaseMillis: Long, start: TimeMark, initial: ReaderGrant,
        getVerified: suspend (key: String, digest: String, lease: PayloadReadLease) -> T): T {
        var started = start
        var budget = initial.remaining
        var version = initial.version
        val identity = params + ("deadline" to initial.deadline)
        val caller = currentCoroutineContext()
        var callbackActive = true
        var callbackStarted = false
        var callbackSettled = false
        var observed: PayloadIntegrityFailure? = null
        var quarantined: PayloadIntegrityProblem?
        var drainDeliveryDeadline: TimeMark? = null
        var deliveryClosed = false
        fun requireTime() { if (started.elapsedNow() >= budget.milliseconds) throw PayloadLeaseExpired() }
        fun requireLive() {
            caller.ensureActive()
            if (!callbackActive) throw PayloadLeaseExpired()
            requireTime()
        }
        val result = try {
            requireLive()
            callbackStarted = true
            getVerified(objectKey, digest, PayloadReadLease(::requireLive) {
                requireLive()
                outsideTransaction()
                started = TimeSource.Monotonic.markNow()
                budget = 0 // Unknown or rejected renewal cannot authorize delivery, even if the callback catches the failure.
                budget = ioTransaction {
                    if (ioDrain?.admit(this) == false) throw PayloadLeaseExpired()
                    (lock(objectKey) ?: throw PayloadLeaseExpired()).requireHealthy()
                    if (!lockReader(params)) throw PayloadLeaseExpired()
                    if (!readerBudgetGate()) throw PayloadLeaseExpired()
                    val written = fetchAll("""
                        WITH now AS (SELECT clock_timestamp() AS ts)
                        UPDATE nd_payload_reader SET version=version+1,
                          expires_at=LEAST(hard_until,GREATEST(expires_at,ts+CAST(:lease AS bigint)*interval '1 millisecond'))
                        FROM now WHERE $predicate AND token=CAST(:token AS uuid) AND version=:version AND expires_at>ts
                          AND NOT available AND extract(epoch FROM hard_until)::text=:deadline
                        RETURNING ctid::text AS witness
                    """.trimIndent(), identity + mapOf("lease" to leaseMillis, "version" to version))
                        .singleOrNull() ?: throw PayloadLeaseExpired()
                    val renewed = installedReader(params, written)
                    if (renewed.version != version + 1 || renewed.deadline != initial.deadline) throw PayloadLeaseExpired()
                    renewed.remaining
                }
                version++
                requireLive()
            }).also { callbackSettled = true }
        } catch (failure: PayloadIntegrityFailure) {
            callbackSettled = true
            observed = failure
            throw failure
        } finally {
            callbackActive = false
            // The external profile never treats the fixed expiry as evidence that storage I/O stopped.
            quarantined = readerCleanup {
                if (ioDrain != null) execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                limitDurableWaits()
                // A late failure still rejects the read, but cannot change the catalog after the cut.
                // Acquire the write admission before the payload/reader locks only on the failure path.
                val recordIntegrity = observed != null && ioDrain?.admit(this) != false
                val row = lock(objectKey)
                if (row == null) {
                    deliveryClosed = true
                    return@readerCleanup null
                }
                observed?.takeIf { recordIntegrity }?.let { failure ->
                    execute("UPDATE nd_payload SET integrity_problem=:problem WHERE $predicate AND state='LIVE' AND digest=:digest AND integrity_problem IS NULL",
                        key(objectKey) + mapOf("problem" to failure.problem.name, "digest" to digest))
                }
                if (!closedExternal || !callbackStarted || callbackSettled) {
                    val released = execute("""
                        DELETE FROM nd_payload_reader WHERE $predicate AND token=CAST(:token AS uuid)
                          AND version=:version AND NOT available AND extract(epoch FROM hard_until)::text=:deadline
                    """.trimIndent(), identity + ("version" to version))
                    flushDurableWrites()
                    // Delivery still has its original monotonic cutoff, independent of sweep eligibility.
                    if (released != 1L) deliveryClosed = true
                    else if (lockReader(params)) throw PayloadLeaseExpired()
                }
                if (ioDrain != null) {
                    // Start before reading the DB clock so query and commit latency cannot extend the cutoff.
                    val checked = TimeSource.Monotonic.markNow()
                    drainDeliveryDeadline = ioDrain.remainingDeliveryMillis(this)?.let { checked + it.milliseconds }
                }
                row.integrityProblem()
            }
        }
        caller.ensureActive()
        quarantined?.let { throw PayloadIntegrityFailure(it) }
        if (deliveryClosed || drainDeliveryDeadline?.hasPassedNow() == true) throw PayloadLeaseExpired()
        requireTime()
        return result
    }

    // Cancellation must not interrupt the bounded database cleanup of a settled reader.
    private suspend fun <T> readerCleanup(block: suspend DbContext.() -> T): T =
        withContext(NonCancellable) { storageTransaction(block) }

    /** Mark before external I/O. In the drain profile an unresolved DELETE must not be retried. */
    suspend fun collect(objectKey: String, delete: suspend (String) -> Unit): Boolean =
        collectScoped(objectKey, null, delete)

    private suspend fun <R> storageTransaction(block: suspend DbContext.() -> R): R =
        durableStorageBoundary { db.transaction(block) }

    // Bound each database phase separately. Never hold the transaction across provider I/O.
    private suspend fun <R> ioTransaction(block: suspend DbContext.() -> R): R {
        outsideTransaction()
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(lockMillis = 2_000, statementMillis = 5_000)
            block()
        }
    }

    private suspend fun metadata(sql: String, params: Map<String, Any?>): List<Row> =
        ioTransaction { fetchAll(sql, params) }

    @OptIn(InternalNetonApi::class)
    private suspend fun <R> externalAdmission(block: suspend () -> R): R = try {
        block()
    } catch (error: Exception) {
        if (error.isPostgresLockUnavailable()) throw PayloadUploadUnavailable()
        throw error
    }

    private data class CollectionClaim(val phase: String, val version: String?, val binding: String,
        val attempt: PayloadVersionDeleteAttempt? = null)

    private fun usesVersionedCollection(store: String?, versioned: Boolean): String = when {
        store != null -> multipartMode(versioned)
        versioned -> "(to_jsonb(nd_payload)->>'provider_version') IS NOT NULL"
        else -> "(to_jsonb(nd_payload)->>'provider_version') IS NULL"
    }

    // Pin identity across provider I/O without binding the sweep's mutable retry schedule.
    private val collectionBinding = """encode(sha256(convert_to(jsonb_build_array(
        nd_payload.upload_token,nd_payload.upload_phase,nd_payload.digest,$directOwner,
        to_jsonb(nd_payload)->>'multipart_owner',to_jsonb(nd_payload)->>'multipart_store',
        to_jsonb(nd_payload)->>'multipart_id',to_jsonb(nd_payload)->>'multipart_nonce',
        to_jsonb(nd_payload)->>'multipart_step',to_jsonb(nd_payload)->>'multipart_completed_version',
        to_jsonb(nd_payload)->>'provider_version')::text,'UTF8')),'hex')"""

    private val collectible get() = """
        $predicate AND $migrationRestoreOpen AND integrity_problem IS NULL
        AND retain_until<=clock_timestamp() AND upload_until<=clock_timestamp()
        AND NOT EXISTS (SELECT 1 FROM nd_payload_ref WHERE $predicate)
        AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE $predicate AND
            (expires_at>clock_timestamp() ${if (closedExternal) "OR NOT available" else ""}))
        ${if (closedExternal) "AND NOT EXISTS (SELECT 1 FROM nd_payload_external_probe WHERE $predicate)" else ""}
    """.trimIndent()

    private suspend fun claimCollection(objectKey: String, store: String?, versioned: Boolean,
        recoveryStore: String?): CollectionClaim? =
        ioTransaction {
            if (ioDrain?.admit(this) == false) return@ioTransaction null
            val row = lock(objectKey, collecting = true) ?: return@ioTransaction null
            if (row.stringOrNull("multipart_store") != store) return@ioTransaction null
            val version = if (store == null) row.stringOrNull("provider_version") else row.stringOrNull("multipart_completed_version")
            if ((if (store == null) version != null else row.stringOrNull("multipart_nonce") != null) != versioned)
                return@ioTransaction null
            if (versioned && store != null && version == null && row.stringOrNull("multipart_step") != "ABORTED")
                return@ioTransaction null
            if (row.integrityProblem() != null) return@ioTransaction null
            if (row.long("finalized") == 1L) {
                if (recoveryStore != null && version != null &&
                    !exactDeleteSettled(objectKey, recoveryStore, store, version)) return@ioTransaction null
                return@ioTransaction CollectionClaim("FINAL", version, row.string("binding"))
            }
            if (row.string("upload_phase") == "EXTERNAL_CLAIMED") return@ioTransaction null
            val state = row.string("state")
            if (ioDrain != null && state == "RETIRING") return@ioTransaction null
            val params = key(objectKey)
            if (execute("""
                UPDATE nd_payload SET state=CASE WHEN state='DELETED' THEN state ELSE 'RETIRING' END WHERE $collectible
            """.trimIndent(), params) != 1L) return@ioTransaction null
            val attempt = if (recoveryStore == null || version == null) null else fetchAll("""
                INSERT INTO nd_payload_version_delete(tenant,object_key,storage_id,version_id)
                VALUES (:tenant,CAST(:key AS uuid),:storage,:version) RETURNING attempt_id::text AS attempt
            """.trimIndent(), params + ("storage" to recoveryStore) + ("version" to version)).single().let {
                PayloadVersionDeleteAttempt(tenant, objectKey, recoveryStore, version, it.string("attempt"))
            }
            // A deferred write may have restored a reference or reader after the mark.
            flushDurableWrites()
            if (fetchAll("""
                SELECT 1 FROM nd_payload WHERE $collectible AND state=:marked AND upload_phase=:phase
                  AND NOT cleanup_final AND $collectionBinding=:binding
            """.trimIndent(), params + mapOf("marked" to if (state == "DELETED") "DELETED" else "RETIRING",
                "phase" to row.string("upload_phase"), "binding" to row.string("binding"))).isEmpty()) throw PayloadReferencePaused()
            if (attempt != null && fetchAll("""
                SELECT 1 FROM nd_payload_version_delete WHERE $deleteAttemptMatch AND settled_at IS NULL
            """.trimIndent(), attempt.params()).size != 1) throw PayloadReferencePaused()
            CollectionClaim(row.string("upload_phase"), version, row.string("binding"), attempt)
        }

    internal suspend fun collectScoped(objectKey: String, store: String?, delete: suspend (String) -> Unit): Boolean =
        collectScoped(objectKey, store, false) { key, _ -> delete(key) }

    /** Delete only the pinned version. The callback must prove that exact version is absent. */
    suspend fun collectVersion(objectKey: String, delete: suspend (key: String, version: String) -> Unit): Boolean =
        collectScoped(objectKey, null, true) { key, version -> delete(key, checkNotNull(version)) }

    internal suspend fun collectMultipartVersion(objectKey: String, store: String, delete: suspend (String, String) -> Unit): Boolean =
        collectScoped(objectKey, store, true) { key, version -> if (version != null) delete(key, version) }

    internal suspend fun collectRecoverableVersion(objectKey: String, store: String?, collection: PayloadVersionCollection): Boolean =
        collectScoped(objectKey, store, true, collection) { _, version -> check(version == null) }

    private suspend fun collectScoped(objectKey: String, store: String?, versioned: Boolean,
        recovery: PayloadVersionCollection? = null,
        delete: suspend (String, String?) -> Unit): Boolean {
        currentCoroutineContext().ensureActive()
        outsideTransaction()
        val proof = claimCollection(objectKey, store, versioned, recovery?.storageId) ?: return false
        if (proof.phase == "FINAL") return true
        currentCoroutineContext().ensureActive()
        proof.attempt?.let {
            val collection = checkNotNull(recovery)
            collection.storage.deleteOnce(it)
            if (!collection.confirmAbsence(it)) return false
            return settleExactDelete(it, store, proof.binding)
        }
        delete(objectKey, proof.version)
        currentCoroutineContext().ensureActive()
        // A late PUT may have settled during DELETE. Only a new claim can retire its bytes.
        return storageTransaction {
            execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            limitDurableWaits(statementMillis = 5_000)
            val final = proof.phase in setOf("UNCLAIMED", "SETTLED", "EXTERNAL_RESERVED", "EXTERNAL_CLOSED")
            val args = key(objectKey) + mapOf("binding" to proof.binding, "final" to final)
            val sameObject = "$collectible AND $collectionBinding=:binding"
            if (execute("""
                UPDATE nd_payload SET state='DELETED',cleanup_final=:final
                WHERE $sameObject AND state IN ('RETIRING','DELETED') AND NOT cleanup_final
            """.trimIndent(), args) != 1L) return@storageTransaction false
            flushDurableWrites()
            if (fetchAll("""
                SELECT 1 FROM nd_payload WHERE $sameObject AND state='DELETED' AND cleanup_final=:final
            """.trimIndent(), args).size != 1) throw PayloadReferencePaused()
            true
        }
    }

    /** Reclaim expired reader rows, then reserve a bounded sweep before doing I/O. Returns the object collection count. */
    suspend fun cleanupBatch(limit: Int, retryMillis: Long, delete: suspend (String) -> Unit): Int =
        cleanupScoped(limit, retryMillis, null, delete)

    internal suspend fun cleanupScoped(limit: Int, retryMillis: Long, store: String?, delete: suspend (String) -> Unit): Int {
        return cleanupScoped(limit, retryMillis, store, false) { key, _ -> delete(key) }
    }

    suspend fun cleanupVersions(limit: Int, retryMillis: Long, delete: suspend (key: String, version: String) -> Unit): Int =
        cleanupScoped(limit, retryMillis, null, true) { key, version -> delete(key, checkNotNull(version)) }

    internal suspend fun cleanupMultipartVersions(limit: Int, retryMillis: Long, store: String,
        delete: suspend (String, String) -> Unit): Int =
        cleanupScoped(limit, retryMillis, store, true) { key, version -> if (version != null) delete(key, version) }

    internal suspend fun cleanupRecoverableVersions(limit: Int, retryMillis: Long, store: String?, collection: PayloadVersionCollection): Int =
        cleanupScoped(limit, retryMillis, store, true, collection) { _, version -> check(version == null) }

    private suspend fun cleanupScoped(limit: Int, retryMillis: Long, store: String?, versioned: Boolean,
        recovery: PayloadVersionCollection? = null,
        delete: suspend (String, String?) -> Unit): Int {
        outsideTransaction()
        require(limit in 1..100 && retryMillis in 100..60_000)
        // Separate committed steps: never take a payload lock while holding a reader lock.
        sweepWhenOpen { execute("""
            WITH expired AS (
                SELECT object_key,token FROM nd_payload_reader WHERE tenant=:tenant AND expires_at<=statement_timestamp()
                  AND $migrationRestoreOpen
                  ${if (closedExternal) "AND available" else ""}
                ORDER BY expires_at,object_key,token LIMIT :limit FOR UPDATE SKIP LOCKED
            ) DELETE FROM nd_payload_reader r USING expired e
            WHERE r.tenant=:tenant AND r.object_key=e.object_key AND r.token=e.token
              AND r.expires_at<=statement_timestamp()
        """.trimIndent(), mapOf("tenant" to tenant, "limit" to limit)) } ?: return 0
        val readyToDelete = if (ioDrain == null) "" else "AND state<>'RETIRING'"
        val scope = if (store == null) unboundUpload else "multipart_store=:store"
        val params = mapOf("tenant" to tenant, "limit" to limit, "retry" to retryMillis)
        val batch = sweepWhenOpen { fetchAll("""
            WITH due AS (
                SELECT object_key FROM nd_payload WHERE tenant=:tenant AND NOT cleanup_final AND integrity_problem IS NULL
                  AND $migrationRestoreOpen
                  AND upload_phase<>'EXTERNAL_CLAIMED'
                  AND $scope
                  AND ${usesVersionedCollection(store, versioned)}
                  AND next_cleanup_at<=clock_timestamp() AND retain_until<=clock_timestamp() AND upload_until<=clock_timestamp()
                  $readyToDelete
                  AND NOT EXISTS (SELECT 1 FROM nd_payload_ref r WHERE r.tenant=:tenant AND r.object_key=nd_payload.object_key)
                ORDER BY next_cleanup_at, object_key LIMIT :limit FOR UPDATE SKIP LOCKED
            ) UPDATE nd_payload SET next_cleanup_at=clock_timestamp()+CAST(:retry AS bigint)*interval '1 millisecond'
            FROM due WHERE nd_payload.tenant=:tenant AND nd_payload.object_key=due.object_key
              RETURNING nd_payload.object_key::text AS key
        """.trimIndent(), if (store == null) params else params + ("store" to store)) } ?: return 0
        return settleBatch(batch) { collectScoped(it, store, versioned, recovery, delete) }
    }

    // All keys already have a retry deadline. A rejected settlement must not starve its peers.
    private suspend fun settleBatch(batch: List<Row>, settle: suspend (String) -> Boolean): Int {
        var rejected: PayloadReferencePaused? = null
        var count = 0
        for (row in batch) {
            currentCoroutineContext().ensureActive()
            try {
                if (settle(row.string("key"))) count++
            } catch (failure: PayloadReferencePaused) {
                if (rejected == null) rejected = failure
            }
        }
        currentCoroutineContext().ensureActive()
        rejected?.let { throw it }
        return count
    }

    private fun PayloadVersionDeleteAttempt.params() = key(objectKey) +
        mapOf("attempt" to attemptId, "storage" to storageId, "version" to versionId)

    private val deleteAttemptMatch get() = "$predicate AND attempt_id=CAST(:attempt AS uuid) AND storage_id=:storage AND version_id=:version"

    // Replay requires both the original deletion receipt and a matching, unreferenced tombstone.
    private suspend fun DbContext.exactDeleteSettled(objectKey: String, storage: String, store: String?,
        version: String, attempt: String? = null): Boolean {
        val bound = if (store == null) "p.multipart_store IS NULL AND p.provider_version=d.version_id"
            else "p.multipart_store=d.storage_id AND p.multipart_completed_version=d.version_id"
        val original = if (attempt == null) "" else "AND d.attempt_id=CAST(:attempt AS uuid)"
        return fetchAll("""
            SELECT 1 FROM nd_payload p JOIN nd_payload_version_delete d USING (tenant,object_key)
            WHERE p.tenant=:tenant AND p.object_key=CAST(:key AS uuid) AND $migrationRestoreOpen
              AND d.storage_id=:storage AND d.version_id=:version AND d.settled_at IS NOT NULL $original
              AND $bound AND p.state='DELETED' AND p.cleanup_final AND p.upload_phase='EXTERNAL_CLOSED'
              AND p.integrity_problem IS NULL AND p.retain_until<=clock_timestamp() AND p.upload_until<=clock_timestamp()
              AND NOT EXISTS (SELECT FROM nd_payload_ref WHERE $predicate)
              AND NOT EXISTS (SELECT FROM nd_payload_reader WHERE $predicate AND (expires_at>clock_timestamp() OR NOT available))
        """.trimIndent(), key(objectKey) + mapOf("storage" to storage, "version" to version) +
            attempt?.let { mapOf("attempt" to it) }.orEmpty()).isNotEmpty()
    }

    private suspend fun settleExactDelete(attempt: PayloadVersionDeleteAttempt, store: String?, binding: String,
        probe: ExternalProbe? = null): Boolean = storageTransaction {
        execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
        limitDurableWaits(statementMillis = 5_000)
        if (!checkNotNull(ioDrain).admit(this)) return@storageTransaction false
        val row = lock(attempt.objectKey, collecting = true) ?: return@storageTransaction false
        if (row.string("binding") != binding || row.stringOrNull("multipart_store") != store || row.integrityProblem() != null ||
            row.string("upload_phase") != "EXTERNAL_CLOSED" ||
            (row.stringOrNull("multipart_completed_version") ?: row.stringOrNull("provider_version")) != attempt.versionId)
            return@storageTransaction false
        val args = attempt.params()
        val original = fetchAll("""
            SELECT settled_at IS NOT NULL AS settled FROM nd_payload_version_delete WHERE $deleteAttemptMatch FOR UPDATE
        """.trimIndent(), args).singleOrNull() ?: return@storageTransaction false
        if (original.boolean("settled")) return@storageTransaction exactDeleteSettled(attempt.objectKey,
            attempt.storageId, store, attempt.versionId, attempt.attemptId)
        if (execute("""
            UPDATE nd_payload SET state='DELETED',cleanup_final=true WHERE $predicate AND state='RETIRING'
              AND NOT cleanup_final AND retain_until<=clock_timestamp() AND upload_until<=clock_timestamp()
              AND NOT EXISTS (SELECT 1 FROM nd_payload_ref WHERE $predicate)
              AND NOT EXISTS (SELECT 1 FROM nd_payload_reader WHERE $predicate AND (expires_at>clock_timestamp() OR NOT available))
        """.trimIndent(), key(attempt.objectKey)) != 1L) return@storageTransaction false
        check(execute("""
            UPDATE nd_payload_version_delete SET settled_at=clock_timestamp() WHERE $deleteAttemptMatch AND settled_at IS NULL
        """.trimIndent(), args) == 1L)
        probe?.finish(this)
        // Flush deferred changes before accepting the receipt. On failure the original RETIRING
        // obligation and any already committed proof probe survive together.
        flushDurableWrites()
        if (fetchAll("SELECT 1 FROM nd_payload WHERE $predicate AND $collectionBinding=:binding",
                key(attempt.objectKey) + ("binding" to binding)).isEmpty() ||
            !exactDeleteSettled(attempt.objectKey, attempt.storageId, store, attempt.versionId, attempt.attemptId) ||
            (probe != null && fetchAll("SELECT 1 FROM nd_payload_external_probe WHERE $predicate",
                key(attempt.objectKey)).isNotEmpty())) throw PayloadReferencePaused()
        true
    }

    internal suspend fun recoverExactDelete(objectKey: String, store: String?, collection: PayloadVersionCollection): Boolean {
        currentCoroutineContext().ensureActive()
        outsideTransaction()
        val scope = if (store == null) unboundUpload else "multipart_store=:storage"
        val args = key(objectKey) + ("storage" to collection.storageId)
        val attempt = metadata("""
            SELECT d.attempt_id::text AS attempt,d.version_id,d.settled_at IS NOT NULL AS settled,$collectionBinding AS binding
            FROM nd_payload JOIN nd_payload_version_delete d USING (tenant,object_key)
            WHERE $predicate AND d.storage_id=:storage AND $scope AND $migrationRestoreOpen
        """.trimIndent(), args).singleOrNull() ?: return false
        val identity = PayloadVersionDeleteAttempt(tenant, objectKey, collection.storageId, attempt.string("version_id"), attempt.string("attempt"))
        if (attempt.boolean("settled")) return ioTransaction {
            exactDeleteSettled(objectKey, identity.storageId, store, identity.versionId, identity.attemptId)
        }
        return externalProbe("VERSION_DELETE_PROOF", key(objectKey), "$predicate AND state='RETIRING' AND NOT cleanup_final") {
            currentCoroutineContext().ensureActive()
            val drained = collection.quiescence.verify(identity)
            currentCoroutineContext().ensureActive()
            if (!drained || !collection.confirmAbsence(identity)) return@externalProbe false
            settleExactDelete(identity, store, attempt.string("binding"), it)
        } == true
    }

    internal suspend fun reconcileExactDeletes(limit: Int, retryMillis: Long, store: String?, collection: PayloadVersionCollection): Int {
        outsideTransaction()
        require(limit in 1..100 && retryMillis in 100..60_000)
        val scope = if (store == null) unboundUpload else "multipart_store=:storage"
        val keys = sweepWhenOpen { fetchAll("""
            WITH due AS (
                SELECT object_key FROM nd_payload JOIN nd_payload_version_delete d USING (tenant,object_key)
                WHERE tenant=:tenant AND d.storage_id=:storage AND $scope AND d.settled_at IS NULL
                  AND state='RETIRING' AND next_cleanup_at<=clock_timestamp() AND $migrationRestoreOpen
                ORDER BY next_cleanup_at,object_key LIMIT :limit FOR UPDATE OF nd_payload SKIP LOCKED
            ) UPDATE nd_payload p SET next_cleanup_at=clock_timestamp()+CAST(:retry AS bigint)*interval '1 millisecond'
            FROM due WHERE p.tenant=:tenant AND p.object_key=due.object_key RETURNING p.object_key::text AS key
        """.trimIndent(), mapOf("tenant" to tenant, "storage" to collection.storageId, "limit" to limit, "retry" to retryMillis)) }
            ?: return 0
        return settleBatch(keys) { recoverExactDelete(it, store, collection) }
    }

    private suspend fun <T : Any> sweepWhenOpen(work: suspend DbContext.() -> T): T? =
        ioTransaction { if (ioDrain?.admit(this) == false) null else work(this) }

    private fun key(objectKey: String) = mapOf("tenant" to tenant, "key" to objectKey)

    private suspend fun lock(objectKey: String, migrationRead: Boolean = false, ownershipChange: Boolean = false,
        collecting: Boolean = false, reference: Boolean = false): Row? = db.fetchAll(
        """SELECT state,digest,upload_phase,integrity_problem,cleanup_final::int::bigint AS finalized,
            to_jsonb(nd_payload)->>'provider_version' AS provider_version,
            to_jsonb(nd_payload)->>'multipart_nonce' AS multipart_nonce,
            to_jsonb(nd_payload)->>'multipart_completed_version' AS multipart_completed_version,
            to_jsonb(nd_payload)->>'multipart_step' AS multipart_step,
            to_jsonb(nd_payload)->>'multipart_owner' AS multipart_owner,
            $directOwner AS direct_owner,
            to_jsonb(nd_payload)->>'multipart_store' AS multipart_store
            ${if (collecting) ",$collectionBinding AS binding" else ""}
            ${if (reference) ",$referenceBinding AS binding" else ""}
            ${if (migrationRead) """,CASE WHEN isfinite(retain_until) THEN ceil(extract(epoch FROM retain_until)*1000)::bigint
                    END AS retain_ms""" else ""}
            ${if (ownershipChange) """,to_jsonb(nd_payload)->>'migration_bound_owner' AS migration_bound_owner,
                coalesce((to_jsonb(nd_payload)->>'migration_owner_pending')::boolean,false) AS migration_owner_pending""" else ""}
            FROM nd_payload
            WHERE $predicate AND $migrationRestoreOpen FOR UPDATE""",
        key(objectKey)).singleOrNull()

    private fun Row.matchesMigrationSource(source: MigrationPayloadSource): Boolean {
        if (string("digest") != source.digest) return false
        val phase = string("upload_phase")
        val directOwner = stringOrNull("direct_owner")
        val multipartOwner = stringOrNull("multipart_owner")
        val proof = source.external ?: return phase == "SETTLED" && directOwner == null && multipartOwner == null
        if (phase != "EXTERNAL_CLOSED" || longOrNull("retain_ms") != proof.retainUntilEpochMillis) return false
        return when (proof.profile) {
            MigrationExternalProfile.OWNER_DIRECT -> directOwner == source.owner && multipartOwner == null
            MigrationExternalProfile.BROKER_MULTIPART -> directOwner == null && multipartOwner == source.owner &&
                stringOrNull("multipart_store") == proof.multipartStore && stringOrNull("multipart_step") == "VERIFIED"
            MigrationExternalProfile.MANAGED_IMMUTABLE -> false
        }
    }

    private fun Row.integrityProblem(): PayloadIntegrityProblem? = stringOrNull("integrity_problem")?.let(PayloadIntegrityProblem::valueOf)

    private fun Row.requireHealthy() {
        integrityProblem()?.let { throw PayloadIntegrityFailure(it) }
    }

    internal suspend fun outsideTransaction() {
        check(!db.inTransaction()) { "Payload I/O requires its own transaction boundary" }
    }
}

private fun validProviderVersion(version: String): Boolean =
    version.length in 1..1024 && version != "null" && version.all { it.code in 0x21..0x7e }

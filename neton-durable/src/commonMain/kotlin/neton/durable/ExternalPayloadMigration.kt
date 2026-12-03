package neton.durable

import neton.database.api.DbContext

/** Authorized source identity and immutable byte metadata from the migration manifest. */
data class MigrationPayloadSource(
    val slot: String, val objectKey: String, val owner: String, val digest: String, val sizeBytes: Long,
)

class MigrationPayloadCopyRejected internal constructor(reason: String) : IllegalStateException(reason)

/**
 * Copies one buffered payload per batch, using trusted, preconfigured source and target namespaces.
 * Readers must enforce the supplied byte limit while reading and use bounded I/O. The source reader must
 * check the lease after suspending and before starting further I/O. The target writer must issue one
 * synchronous create-only PUT (no implicit retries, multipart, or direct upload capability). The backing
 * stores must prevent mutation of verified objects; this helper cannot establish those guarantees itself.
 * Use a dedicated target catalog tenant and run its ordinary payload cleanup against only the target store.
 */
class ExternalPayloadMigration(
    private val source: PayloadCatalog,
    private val sourceResource: String,
    targetDb: DbContext,
    targetResource: String,
    private val targetTenant: String,
    private val readSource: suspend (key: String, maxBytes: Int, lease: PayloadReadLease) -> ByteArray,
    private val putTargetOnce: suspend (key: String, bytes: ByteArray) -> Unit,
    private val readTarget: suspend (key: String, maxBytes: Int) -> ByteArray,
    private val sha256: suspend (ByteArray) -> String,
) {
    private val target = PayloadCatalog(targetDb, targetTenant)
    private val batches = MigrationBatches(targetDb, targetResource)

    init { require(sourceResource.length in 1..128 && targetTenant.length in 1..128) }

    class Prepared internal constructor(
        internal val scope: ExternalPayloadMigration,
        internal val source: MigrationPayloadSource,
        val binding: MigrationPayloadBinding,
    )

    /** Stage outside any transaction. Failure leaves no target reference; never reissue a PUT to the attempt key. */
    suspend fun prepare(payload: MigrationPayloadSource, readerToken: String): Prepared {
        require(payload.slot.length in 1..128 && payload.owner.length in 1..256 &&
            uuid.matches(payload.objectKey) && uuid.matches(readerToken) && hash(payload.digest) &&
            payload.sizeBytes in 0..1_048_576L)
        target.outsideTransaction()
        val size = payload.sizeBytes.toInt()
        val bytes = source.readLeased(payload.objectKey, payload.owner, readerToken, 8_000, 8_000) { key, digest, lease ->
            if (digest != payload.digest) throw MigrationPayloadCopyRejected("Source catalog digest mismatch")
            lease.checkLive()
            readSource(key, size, lease).also {
                lease.checkLive()
                if (it.size != size || sha256(it) != digest)
                    throw MigrationPayloadCopyRejected("Source byte verification failed")
            }
        } ?: throw MigrationPayloadCopyRejected("Source read lease unavailable")

        val upload = target.beginManagedCopy(60_000, 60_000)
            ?: throw MigrationPayloadCopyRejected("Target copy admission unavailable")
        if (upload.key == payload.objectKey) throw MigrationPayloadCopyRejected("Target key is not independent")
        if (!target.uploadOnce(upload) { key -> putTargetOnce(key, bytes) })
            throw MigrationPayloadCopyRejected("Target upload unavailable")
        val stored = readTarget(upload.key, size)
        if (stored.size != size || sha256(stored) != payload.digest)
            throw MigrationPayloadCopyRejected("Target byte verification failed")
        if (!target.stage(upload, payload.digest)) throw MigrationPayloadCopyRejected("Target staging unavailable")
        return Prepared(this, payload, MigrationPayloadBinding(payload.slot, targetTenant, upload.key, payload.digest, payload.sizeBytes))
    }

    /**
     * The caller's request digest covers other logical work. The persisted digest also covers the source,
     * slot, byte metadata and mappings, not the attempt key. Retry at the same target with the original
     * logical batch and either the same preparation or a fresh one. [apply] runs only for the winning commit
     * and must use local DB operations only; the returned receipt is authoritative even with another key.
     */
    suspend fun commit(authority: MigrationAuthority, batch: MigrationBatch, prepared: Prepared,
        records: List<MigrationSourceRecord> = emptyList(),
        apply: suspend DbContext.(MigrationPayloadBinding, List<MigrationRecordMapping>) -> Unit,
    ): MigrationBatchReceipt {
        require(prepared.scope === this && hash(batch.requestDigest) && records.size <= 1000)
        target.outsideTransaction()
        val snapshot = records.toList()
        val source = prepared.source
        val digest = sha256(buildString {
            fun field(value: String) { append(value.length).append(':').append(value) }
            field("neton-external-payload-batch-v1")
            field(batch.requestDigest)
            field(targetTenant)
            field(sourceResource)
            field(this@ExternalPayloadMigration.source.tenant)
            field(source.slot)
            field(source.objectKey)
            field(source.owner)
            field(source.digest)
            field(source.sizeBytes.toString())
            for (record in snapshot) {
                val id = record.identity
                for (value in listOf(id.resource, id.table, id.key, id.consumer, record.externalIdempotencyKey)) {
                    require(value.length in 1..256)
                    field(value)
                }
                require(hash(record.digest))
                field(record.digest)
            }
        }.encodeToByteArray())
        return batches.commit(authority, batch.copy(requestDigest = digest), listOf(prepared.binding), snapshot) { mappings ->
            apply(prepared.binding, mappings)
        }
    }

    private fun hash(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
}

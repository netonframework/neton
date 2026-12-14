package neton.saga

import kotlinx.serialization.Serializable
import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

@Serializable
data class SagaStartScope(val namespace: String, val tenant: String, val caller: String) {
    init { require(listOf(namespace, tenant, caller).all(::validKey)) }
}

data class SagaStartReceipt(val sagaId: String, val flowVersion: Int)

@Serializable
data class SagaStartBinding(val scope: SagaStartScope, val flow: String, val key: String,
    val sagaId: String, val flowVersion: Int, val inputDigest: String)

class SagaStartConflict : Exception("Start key is already bound to different inputs or a different flow version")

/** Use an authenticated scope; a start key is not itself an authorization credential. */
class SagaStarts(private val db: DbContext, private val scope: SagaStartScope) {
    init { require(db.dialect is PostgresDialect) }

    /** Persist the start key, initial state and first outbox intent together. [create] must use only this transaction. */
    suspend fun start(flow: String, key: String, version: Int, digest: String,
        create: suspend DbContext.(SagaStartReceipt) -> Unit): SagaStartReceipt {
        check(!db.inTransaction()) { "A Saga start receipt requires its own transaction boundary" }
        require(version > 0 && digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 3_000, statementMillis = 8_000)
            requireSerialSagaLiveRestoreBoundary()
            bind(this, flow, key, version, digest) { receipt ->
                create(receipt)
                // Only standalone starts own the flush before bind re-reads the receipt.
                flushSagaWrites()
            }
        }
    }

    internal suspend fun bind(tx: DbContext, flow: String, key: String, version: Int, digest: String,
        readExisting: (suspend DbContext.() -> Row)? = null,
        create: suspend DbContext.(SagaStartReceipt) -> Unit): SagaStartReceipt =
        with(tx) {
            val params = args(flow, key)
            suspend fun replay(binding: Row): SagaStartReceipt {
                val prior = readExisting?.invoke(tx) ?: binding
                if (receipt(prior) != receipt(binding) || prior.string("input_digest") != binding.string("input_digest"))
                    throw SerialSagaWriterFenced()
                if (prior.int("flow_version") != version || prior.string("input_digest") != digest) throw SagaStartConflict()
                return receipt(prior)
            }
            // Never run INSERT triggers for a known binding. Concurrent first writers can still race.
            read(params)?.let { return@with replay(it) }
            execute("SAVEPOINT ns_start_attempt")
            val inserted = fetchAll("""
                INSERT INTO ns_saga_start(namespace,tenant,caller_scope,flow_name,start_key,flow_version,input_digest)
                VALUES (:ns,:tenant,:caller,:flow,:key,:version,:digest)
                ON CONFLICT DO NOTHING RETURNING replace(saga_id::text,'-','') AS saga_id,flow_version
            """.trimIndent(), params + mapOf("version" to version, "digest" to digest)).singleOrNull()
            if (inserted == null) execute("ROLLBACK TO SAVEPOINT ns_start_attempt")
            execute("RELEASE SAVEPOINT ns_start_attempt")
            if (inserted != null) {
                receipt(inserted).also {
                    create(it)
                    val stored = checkNotNull(read(params))
                    check(receipt(stored) == it && it.flowVersion == version && stored.string("input_digest") == digest)
                }
            } else {
                replay(read(params) ?: throw SerialSagaWriterFenced())
            }
        }

    /** An empty authoritative read is different from a storage error. Errors propagate. */
    suspend fun findStart(flow: String, key: String): SagaStartReceipt? {
        check(!db.inTransaction()) { "Start lookup must not observe uncommitted writes" }
        val params = args(flow, key)
        return db.transaction {
            limitSerialSagaWaits(lockMillis = 1_000, statementMillis = 3_000)
            requireSerialSagaLiveRestoreBoundary()
            read(params)?.let(::receipt)
        }
    }

    /** Export the original binding under the caller's checkpoint lock, not a newly generated ID. */
    suspend fun snapshotBinding(sagaId: String): SagaStartBinding? {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        return db.fetchAll("""
            SELECT namespace,tenant,caller_scope,flow_name,start_key,flow_version,input_digest
            FROM ns_saga_start WHERE saga_id=CAST(:id AS uuid)
        """.trimIndent(), mapOf("id" to sagaId)).singleOrNull()?.let {
            SagaStartBinding(SagaStartScope(it.string("namespace"), it.string("tenant"), it.string("caller_scope")),
                it.string("flow_name"), it.string("start_key"), sagaId, it.int("flow_version"), it.string("input_digest"))
        }
    }

    fun accepts(binding: SagaStartBinding, sagaId: String, flow: String): Boolean =
        binding.scope == scope && binding.sagaId == sagaId && binding.flow == flow && validKey(binding.key) &&
            binding.flowVersion > 0 && binding.inputDigest.length == 64 &&
            binding.inputDigest.all { it in '0'..'9' || it in 'a'..'f' }

    /** An existing key or Saga ID is a destination conflict, never an overwrite. */
    suspend fun restoreBinding(binding: SagaStartBinding) {
        check(db.inTransaction())
        db.requireSerialSagaLiveRestoreBoundary()
        require(accepts(binding, binding.sagaId, binding.flow))
        val params = args(binding.flow, binding.key) + mapOf("version" to binding.flowVersion,
            "digest" to binding.inputDigest, "id" to binding.sagaId)
        db.joinSagaMutation({
            check(execute("""
                INSERT INTO ns_saga_start(namespace,tenant,caller_scope,flow_name,start_key,flow_version,input_digest,saga_id)
                VALUES(:ns,:tenant,:caller,:flow,:key,:version,:digest,CAST(:id AS uuid))
            """.trimIndent(), params) == 1L)
        }) {
            check(fetchAll("""
                SELECT 1 FROM ns_saga_start WHERE namespace=:ns AND tenant=:tenant AND caller_scope=:caller
                  AND flow_name=:flow AND start_key=:key AND flow_version=:version
                  AND input_digest=:digest AND saga_id=CAST(:id AS uuid)
            """.trimIndent(), params).size == 1)
        }
    }

    private suspend fun read(params: Map<String, String>): Row? = db.fetchAll("""
        SELECT replace(saga_id::text,'-','') AS saga_id,flow_version,input_digest FROM ns_saga_start
        WHERE namespace=:ns AND tenant=:tenant AND caller_scope=:caller AND flow_name=:flow AND start_key=:key
    """.trimIndent(), params).singleOrNull()

    private fun receipt(row: Row) = SagaStartReceipt(row.string("saga_id"), row.int("flow_version"))

    private fun args(flow: String, key: String): Map<String, String> {
        require(validKey(flow) && validKey(key))
        return mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller, "flow" to flow, "key" to key)
    }
}

private fun validKey(value: String) = value.length in 1..128 && '\u0000' !in value

package neton.saga

import neton.database.api.DbContext
import neton.database.api.Row
import neton.database.sql.PostgresDialect

data class SagaStartScope(val namespace: String, val tenant: String, val caller: String) {
    init { require(listOf(namespace, tenant, caller).all(::validKey)) }
}

data class SagaStartReceipt(val sagaId: String, val flowVersion: Int)

class SagaStartConflict : Exception("Start key is already bound to different inputs or a different flow version")

/** Use an authenticated scope; a start key is not itself an authorization credential. */
class SagaStarts(private val db: DbContext, private val scope: SagaStartScope) {
    init { require(db.dialect is PostgresDialect) }

    /** Persist the start key, initial state and first outbox intent together. [create] must use only this transaction. */
    suspend fun start(flow: String, key: String, version: Int, digest: String,
        create: suspend DbContext.(SagaStartReceipt) -> Unit): SagaStartReceipt {
        check(!db.inTransaction()) { "A Saga start receipt requires its own transaction boundary" }
        require(version > 0 && digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        val params = args(flow, key)
        return db.transaction {
            val inserted = fetchAll("""
                INSERT INTO ns_saga_start(namespace,tenant,caller_scope,flow_name,start_key,flow_version,input_digest)
                VALUES (:ns,:tenant,:caller,:flow,:key,:version,:digest)
                ON CONFLICT DO NOTHING RETURNING replace(saga_id::text,'-','') AS saga_id,flow_version
            """.trimIndent(), params + mapOf("version" to version, "digest" to digest)).singleOrNull()
            if (inserted != null) {
                receipt(inserted).also { create(it) }
            } else {
                val prior = checkNotNull(read(params))
                if (prior.int("flow_version") != version || prior.string("input_digest") != digest) throw SagaStartConflict()
                receipt(prior)
            }
        }
    }

    /** An empty authoritative read is different from a storage error. Errors propagate. */
    suspend fun findStart(flow: String, key: String): SagaStartReceipt? {
        check(!db.inTransaction()) { "Start lookup must not observe uncommitted writes" }
        return read(args(flow, key))?.let(::receipt)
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

package neton.durable

import neton.database.api.DbContext
import neton.database.sql.PostgresDialect

/** Local WAL guarantees only. Configured synchronous standbys do not prove replica availability or RPO. */
data class PostgresDurability(val synchronousCommit: String, val synchronousStandbysConfigured: Boolean)

class DurableCommitUnavailable internal constructor() : IllegalStateException("Durable requires local WAL durability")

private const val localWal = """
    pg_catalog.current_setting('fsync')='on'
    AND pg_catalog.current_setting('full_page_writes')='on'
    AND pg_catalog.current_setting('synchronous_commit') IN ('local','remote_write','on','remote_apply')
    AND NOT pg_catalog.pg_is_in_recovery()
"""

/** Probe the configured primary after explicit migrations, before accepting work. Never changes server policy. */
suspend fun DbContext.verifyPostgresDurability(): PostgresDurability {
    require(dialect is PostgresDialect)
    check(!inTransaction()) { "Durable startup must not join a business transaction" }
    val policy = fetchAll("""
        SELECT pg_catalog.current_setting('synchronous_commit') AS mode,
            pg_catalog.current_setting('synchronous_standby_names')<>'' AS standbys
        WHERE $localWal AND pg_catalog.current_setting('transaction_read_only')='off'
          AND NOT EXISTS (
              SELECT FROM pg_catalog.pg_class c
              WHERE c.relpersistence<>'p' AND c.relkind IN ('r','p','S')
                AND left(c.relname,3) IN ('nd_','ns_') AND pg_catalog.pg_table_is_visible(c.oid)
          )
    """.trimIndent()).singleOrNull()
    checkNotNull(policy) { "Durable requires local WAL durability" }
    return PostgresDurability(policy.string("mode"), policy.boolean("standbys"))
}

/** Verify the actual transaction, not a startup connection: even a deferred trigger can change SET LOCAL. */
@neton.core.annotations.InternalNetonApi
suspend fun DbContext.flushDurableMaintenanceWrites() = flushDurableWrites()

// For standalone migration boundaries only: never force an application's deferred constraints early.
internal suspend fun <T> DbContext.finishMigrationWork(work: suspend DbContext.() -> T): T {
    val result = work()
    requireDurableCommit()
    flushDurableWrites()
    requireDurableCommit()
    return result
}

internal suspend fun DbContext.flushDurableWrites(reject: () -> Nothing = { throw DurableCommitUnavailable() }) {
    execute("SET CONSTRAINTS ALL IMMEDIATE")
    if (fetchAll("SELECT 1 WHERE $localWal").size != 1) reject()
}

/** A fresh statement after settlement triggers, using the original lease (epoch seconds, no rounding). */
internal suspend fun DbContext.withinOriginalLease(cutoff: String): Boolean =
    fetchAll("SELECT 1 WHERE extract(epoch FROM clock_timestamp()) < CAST(:cutoff AS numeric)",
        mapOf("cutoff" to cutoff)).isNotEmpty()

@neton.core.annotations.InternalNetonApi
suspend fun DbContext.limitDurableMaintenanceWaits(lockMillis: Int, statementMillis: Int) =
    limitDurableWaits(lockMillis, statementMillis)

/** Apply after SET TRANSACTION, before the first lock. PostgreSQL reports these limits in ms; zero is unlimited. */
internal suspend fun DbContext.limitDurableWaits(
    lockMillis: Int = 5_000,
    statementMillis: Int = 8_000,
    requireReadCommitted: Boolean = false,
) {
    require(lockMillis > 0 && statementMillis > 0)
    val settings = fetchAll("""
        SELECT current_setting('transaction_isolation') AS isolation,
            CASE WHEN setting::integer NOT BETWEEN 1 AND limits.millis
                THEN set_config(name, limits.millis::text, true) END AS applied
        FROM pg_catalog.pg_settings JOIN (VALUES ('lock_timeout', CAST(:lock_ms AS integer)),
            ('statement_timeout', CAST(:stmt_ms AS integer)),
            ('idle_in_transaction_session_timeout', 15000)) AS limits(name, millis) USING (name)
    """.trimIndent(), mapOf("lock_ms" to lockMillis, "stmt_ms" to statementMillis))
    check(settings.size == 3) { "Durable requires transaction-local timeout settings" }
    if (requireReadCommitted) check(settings.all { it.string("isolation") == "read committed" }) {
        "Durable admission requires READ COMMITTED"
    }
}

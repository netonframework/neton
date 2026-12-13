package neton.durable

import neton.database.api.DbContext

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

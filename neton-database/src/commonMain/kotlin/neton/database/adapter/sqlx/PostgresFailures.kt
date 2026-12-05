package neton.database.adapter.sqlx

import io.github.smyrgeorge.sqlx4k.SQLError

/** Recognizes PostgreSQL disk_full without exposing driver details or parsing error text. */
@neton.core.annotations.InternalNetonApi
fun Throwable.isPostgresDiskFull(): Boolean = this is SQLError && sqlState == "53100"

/** PostgreSQL lock_not_available, including the expiry of a server-side lock timeout. */
@neton.core.annotations.InternalNetonApi
fun Throwable.isPostgresLockUnavailable(): Boolean = this is SQLError && sqlState == "55P03"

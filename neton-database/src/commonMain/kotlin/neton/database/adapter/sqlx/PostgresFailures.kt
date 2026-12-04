package neton.database.adapter.sqlx

import io.github.smyrgeorge.sqlx4k.SQLError

/** Recognizes PostgreSQL disk_full without exposing driver details or parsing error text. */
@neton.core.annotations.InternalNetonApi
fun Throwable.isPostgresDiskFull(): Boolean = this is SQLError && sqlState == "53100"

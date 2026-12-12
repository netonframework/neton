package neton.database.adapter.sqlx

import io.github.smyrgeorge.sqlx4k.SQLError
import neton.core.annotations.InternalNetonApi

/** The V057 coordinator refused admission to a PostgreSQL RESULT pool. */
@InternalNetonApi
fun Throwable.isPostgresResultPoolRejected(): Boolean = this is SQLError && sqlState == "P0057"

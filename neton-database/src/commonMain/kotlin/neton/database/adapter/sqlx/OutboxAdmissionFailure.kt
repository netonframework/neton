package neton.database.adapter.sqlx

import io.github.smyrgeorge.sqlx4k.SQLError
import neton.core.annotations.InternalNetonApi

/** The V055 writer rejected a fresh Outbox key or continuation reservation. */
@InternalNetonApi
fun Throwable.isPostgresOutboxAdmissionRejected(): Boolean = this is SQLError && sqlState == "P0055"

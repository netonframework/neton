package neton.database.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import neton.database.api.DbContext
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds

/** A physical session must span multiple independent transactions. */
internal interface MigrationSession {
    suspend fun <T> withPinnedSession(block: suspend (DbContext) -> T): T
}

internal class MigrationLock(private val config: MigrationConfig) {
    suspend fun run(db: DbContext, block: suspend (DbContext) -> MigrationResult): MigrationResult {
        val session = db as? MigrationSession ?: return lost()
        return try {
            session.withPinnedSession { pinned ->
                // Advisory locks are database-local. Keep the key even if a script changes search_path.
                val name = SchemaHistoryRepository.validateTableName(config.historyTable)
                val key = pinned.fetchAll(
                    "SELECT hashtextextended('neton-migration:' || current_schema() || ':$name', 0) AS lock_key"
                ).single().long("lock_key")
                val start = TimeSource.Monotonic.markNow()
                val timeout = config.lockTimeoutSeconds.seconds
                var held = false
                try {
                    do {
                        currentCoroutineContext().ensureActive()
                        held = withContext(NonCancellable) {
                            pinned.fetchAll("SELECT pg_try_advisory_lock($key)::text AS held").single().boolean("held")
                        }
                        if (held) break
                        val remaining = timeout - start.elapsedNow()
                        if (!remaining.isPositive()) break
                        delay(remaining.inWholeMilliseconds.coerceIn(1, 100))
                    } while (start.elapsedNow() < timeout)
                    if (!held) return@withPinnedSession MigrationResult.Aborted(
                        "migration lock timeout after ${config.lockTimeoutSeconds}s",
                        code = MigrationError.MIGRATION_LOCK_TIMEOUT,
                    )
                    currentCoroutineContext().ensureActive()
                    try {
                        block(pinned)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        // A failed query does not imply session loss. Unlock below verifies ownership.
                        MigrationResult.Aborted("migration failed: ${e.message}", code = MigrationError.MIGRATION_FAILED)
                    }
                } finally {
                    if (held) withContext(NonCancellable) {
                        check(pinned.fetchAll("SELECT pg_advisory_unlock($key)::text AS released").single().boolean("released"))
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            lost()
        }
    }

    private fun lost() = MigrationResult.Aborted(
        "migration lock session unavailable", code = MigrationError.MIGRATION_LOCK_LOST,
    )
}

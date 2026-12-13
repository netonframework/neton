package neton.database.migration

enum class MigrationError {
    PREVIOUS_FAILURE, CHECKSUM_MISMATCH, SCRIPT_MISSING, HISTORY_MISSING, SCRIPT_FAILED,
    MIGRATION_LOCK_TIMEOUT, MIGRATION_LOCK_LOST, MIGRATION_FAILED,
}

/** The position in pending is the actual execution order, after module and version sorting. */
data class MigrationPlan(
    val status: MigrationResult.Status,
    val pending: List<MigrationResult.ScriptView>,
    val blocker: MigrationResult.Aborted?,
)

internal object MigrationPlanner {
    fun plan(status: MigrationResult.Status): MigrationPlan {
        fun issue(state: MigrationResult.ScriptState, code: MigrationError, message: String): MigrationResult.Aborted? {
            val rows = status.scripts.filter { it.state == state }
            if (rows.isEmpty()) return null
            val items = rows.joinToString(", ") { "[${it.moduleId}]V${it.version}" }
            return MigrationResult.Aborted("$message: $items", status.warnings, code, status)
        }
        val blocker = issue(MigrationResult.ScriptState.FAILED, MigrationError.PREVIOUS_FAILURE,
            "previously failed migrations require manual intervention")
            ?: issue(MigrationResult.ScriptState.CHECKSUM_MISMATCH, MigrationError.CHECKSUM_MISMATCH,
                "checksum mismatch detected for applied migrations")
            ?: issue(MigrationResult.ScriptState.MISSING_ON_DISK, MigrationError.SCRIPT_MISSING,
                "previously applied scripts missing on disk")
        return MigrationPlan(status, status.scripts.filter { it.state == MigrationResult.ScriptState.PENDING }, blocker)
    }
}

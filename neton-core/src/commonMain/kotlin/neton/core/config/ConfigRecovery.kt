package neton.core.config

import kotlinx.coroutines.flow.Flow

/** Only an authoritative pointer lookup may signal temporary unavailability. */
class ConfigUnavailable : IllegalStateException("Configuration temporarily unavailable")
class ConfigAccessDenied : IllegalStateException("Configuration access denied")

/** A cache stores only the remote documents, never effective values or CLI inputs. */
interface ConfigReleaseCache {
    fun restore(): Pair<String, Map<String, String>>
    fun store(release: String, files: Map<String, String>)
}

/** Without this opt-in, startup always requires a live read. */
class ConfigSourcePolicy(
    internal val delegate: ExternalConfigSource,
    internal val cache: ConfigReleaseCache? = null,
    defaults: Map<String, String>? = null,
    internal val changes: Flow<Unit>? = null,
) : ExternalConfigSource by delegate {
    internal val defaults = defaults?.toMap()
    init {
        require(delegate !is ConfigSourcePolicy)
        require(cache == null || defaults == null)
        require(defaults == null || defaults.isNotEmpty())
    }
}

enum class ConfigOrigin { REMOTE, CACHE, DEFAULTS }
enum class ConfigHealth { CURRENT, DEGRADED, REJECTED, DENIED, PENDING_RESTART }
enum class ConfigDrift { DIFFERENT_GROUP, UNKNOWN, DEGRADED, RELEASE, OVERRIDES, NONE }

/** Never include document contents, exceptions or local override values. */
data class ConfigStatus(
    val origin: ConfigOrigin,
    val active: String,
    val observed: String?,
    val health: ConfigHealth,
    val confirmedMillis: Long?,
    val retryMillis: Long?,
    val cacheWriteFailed: Boolean,
) {
    /** Compare only an explicitly selected, non-sensitive projection within one rollout group. */
    fun compare(other: ConfigStatus, sameGroup: Boolean, samePublicValues: Boolean?): ConfigDrift = when {
        !sameGroup -> ConfigDrift.DIFFERENT_GROUP
        health != ConfigHealth.CURRENT || other.health != ConfigHealth.CURRENT -> ConfigDrift.DEGRADED
        active != other.active -> ConfigDrift.RELEASE
        samePublicValues == null -> ConfigDrift.UNKNOWN
        !samePublicValues -> ConfigDrift.OVERRIDES
        else -> ConfigDrift.NONE
    }
}

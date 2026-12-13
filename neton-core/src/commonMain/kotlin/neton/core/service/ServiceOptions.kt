package neton.core.service

import neton.core.config.ConfigLoader

internal enum class Restart { NEVER, ON_FAILURE, ALWAYS }

internal data class ServiceOptions(
    val enabled: Boolean = true,
    val startupTimeoutMs: Long = 30_000,
    val restart: Restart = Restart.NEVER,
    val delayMs: Long = 3000,
    val maxDelayMs: Long = 60_000,
    val maxAttempts: Int = 5,
    val resetAfterMs: Long = 300_000,
    val parallelism: Int? = null,
    val maxInFlight: Int? = null,
) {
    companion object {
        fun read(name: String, config: Map<String, Any?>): ServiceOptions {
            fun int(key: String, default: Int, min: Int = 1): Int {
                val path = "$name.$key"
                if (!ConfigLoader.hasConfig(config, path)) return default
                return ConfigLoader.getInt(config, path).also { require(it >= min) { "Invalid service.$path" } }
            }
            fun optional(key: String): Int? =
                if (ConfigLoader.hasConfig(config, "$name.$key")) int(key, 1) else null
            val policy = when (ConfigLoader.getString(config, "$name.restart.policy")) {
                null, "never" -> Restart.NEVER
                "on-failure" -> Restart.ON_FAILURE
                "always" -> Restart.ALWAYS
                else -> error("Invalid service.$name.restart.policy")
            }
            val delay = int("restart.delayMs", 3000)
            return ServiceOptions(
                !ConfigLoader.hasConfig(config, "$name.enabled") || ConfigLoader.getBoolean(config, "$name.enabled"),
                int("startupTimeoutMs", 30_000).toLong(), policy, delay.toLong(),
                int("restart.maxDelayMs", 60_000, delay).toLong(),
                int("restart.maxAttempts", 5, 0), int("restart.resetAfterMs", 300_000).toLong(),
                optional("parallelism"), optional("maxInFlight"),
            )
        }
    }
}

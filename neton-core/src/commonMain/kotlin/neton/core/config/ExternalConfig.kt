package neton.core.config

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlin.time.Clock
import kotlinx.coroutines.withTimeoutOrNull
import neton.core.CoreLog
import kotlin.concurrent.AtomicReference

/** Immutable group view: capture once, then keep it for the whole operation. */
class ExternalConfigSnapshot internal constructor(
    val release: String,
    private val values: Map<String, Map<String, Any?>>,
) {
    // Populated only during candidate validation, sealed before the pointer is published.
    private val typed = mutableMapOf<kotlin.reflect.KClass<*>, Any>()
    private var sealed = false

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(type: kotlin.reflect.KClass<T>): T =
        checkNotNull(typed[type]) { "Configuration not registered for ${type.simpleName}" } as T

    inline fun <reified T : Any> get(): T = get(T::class)

    internal fun <T : Any> record(type: kotlin.reflect.KClass<T>, value: T) {
        check(!sealed && type !in typed)
        typed[type] = value
    }

    internal fun seal() { sealed = true }

    fun module(name: String): Map<String, Any?> = copyTable(values[name].orEmpty())
}

private fun copyTable(table: Map<String, Any?>): Map<String, Any?> = table.mapValues { copyValue(it.value) }

private fun copyValue(value: Any?): Any? = when (value) {
    is Map<*, *> -> value.entries.associate { it.key to copyValue(it.value) }
    is List<*> -> value.map(::copyValue)
    else -> value
}

class ExternalConfig internal constructor(
    private val source: ExternalConfigSource,
    args: Array<String>,
    private val hotFiles: Set<String>,
    private val validate: (ExternalConfigSnapshot) -> Unit,
    private val pollMillis: Long,
    private val retryMillis: Long,
) {
    internal var typedValidation: ((ExternalConfigSnapshot) -> Unit)? = null
    private val env = ConfigLoader.resolveEnvironment(args)
    private val args = args.copyOf()
    private val environment = getEnvMap().toMap()
    private data class Published(val snapshot: ExternalConfigSnapshot, val status: ConfigStatus)
    private val state = AtomicReference<Published?>(null)
    private var worker: Job? = null
    private lateinit var startupFiles: Map<String, String>
    private lateinit var localFiles: Map<String, String?>
    private var activeFiles: Map<String, String> = emptyMap()
    private var attempt = 0L
    private val policy = source as? ConfigSourcePolicy
    private var observed: String? = null

    fun status(): ConfigStatus = checkNotNull(state.value).status

    // The lifecycle worker is the only writer. Readers never see a new version with old health.
    private fun updateStatus(next: ConfigStatus) {
        state.value = Published(snapshot(), next)
    }

    private fun confirm(candidate: Candidate) {
        val now = Clock.System.now().toEpochMilliseconds()
        val status = ConfigStatus(ConfigOrigin.REMOTE, candidate.snapshot.release, candidate.snapshot.release,
            ConfigHealth.CURRENT, now, null, false)
        state.value = Published(candidate.snapshot, status)
        if (policy?.cache == null) return
        try {
            policy.cache.store(candidate.snapshot.release, candidate.files.toMap())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            event("cache_failed", attempt, candidate.snapshot.release)
            updateStatus(status.copy(cacheWriteFailed = true))
        }
    }

    fun snapshot(): ExternalConfigSnapshot = checkNotNull(state.value).snapshot

    internal suspend fun initialize(): Map<String, String?> {
        var origin = ConfigOrigin.REMOTE
        val initial = try {
            try {
                load("startup")
            } catch (unavailable: PointerUnavailable) {
                val (id, files) = when {
                    policy?.cache != null -> {
                        origin = ConfigOrigin.CACHE
                        policy.cache.restore()
                    }
                    policy?.defaults != null -> {
                        origin = ConfigOrigin.DEFAULTS
                        "defaults" to policy.defaults
                    }
                    else -> throw unavailable
                }
                prepareCandidate(id, files.toMap())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: error("Required external configuration unavailable or invalid")
        startupFiles = initial.files
        activeFiles = initial.files
        if (origin == ConfigOrigin.REMOTE) confirm(initial)
        else {
            state.value = Published(initial.snapshot, ConfigStatus(origin, initial.snapshot.release,
                null, ConfigHealth.DEGRADED, null, null, false))
            event("degraded", attempt, initial.snapshot.release)
        }
        return localFiles + startupFiles
    }

    internal fun start(scope: CoroutineScope) {
        check(worker == null)
        worker = scope.launch {
            val hints = Channel<Unit>(Channel.CONFLATED)
            policy?.changes?.let { changes ->
                launch {
                    while (true) {
                        try {
                            changes.collect { hints.trySend(Unit) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            event("watch_failed", 0)
                        }
                        delay(pollMillis)
                        hints.trySend(Unit)
                    }
                }
            }
            var retry = false
            var backoff = retryMillis
            // A single owner awaits reads, cleanup and delay. There is no detached timer callback.
            while (true) {
                if (retry) event("retry.scheduled", attempt + 1)
                if (retry || policy?.changes == null) delay(if (retry) backoff else pollMillis)
                else withTimeoutOrNull(pollMillis) { hints.receive() }
                currentCoroutineContext().ensureActive()
                val trigger = if (retry) "retry" else "poll"
                val id = attempt + 1
                try {
                    val candidate = load(trigger)
                    currentCoroutineContext().ensureActive()
                    if (candidate != null) {
                        if (candidate.files.any { (key, value) -> key !in hotFiles && activeFiles[key] != value }) {
                            event("pending_restart", attempt, candidate.snapshot.release)
                            updateStatus(status().copy(observed = candidate.snapshot.release,
                                health = ConfigHealth.PENDING_RESTART, retryMillis = null))
                        } else {
                            activeFiles = candidate.files
                            confirm(candidate)
                            event("applied", attempt, candidate.snapshot.release)
                        }
                    } else updateStatus(status().copy(observed = snapshot().release, health = ConfigHealth.CURRENT,
                        confirmedMillis = Clock.System.now().toEpochMilliseconds(), retryMillis = null))
                    if (retry) event("retry.recovered", attempt, snapshot().release)
                    retry = false
                    backoff = retryMillis
                } catch (e: CancellationException) {
                    throw e
                } catch (failure: Exception) {
                    event("rejected", attempt, snapshot().release)
                    if (retry) backoff = minOf(backoff * 2, 30_000)
                    updateStatus(status().copy(observed = observed, retryMillis = backoff, health = when (failure) {
                        is PointerUnavailable, is ConfigUnavailable -> ConfigHealth.DEGRADED
                        is ConfigAccessDenied -> ConfigHealth.DENIED
                        else -> ConfigHealth.REJECTED
                    }))
                    retry = true
                } finally {
                    event("attempt.done", id)
                }
            }
        }
    }

    internal suspend fun stop() {
        worker?.cancelAndJoin()
    }

    private suspend fun load(trigger: String): Candidate? = withTimeoutOrNull(15_000) {
        val id = ++attempt
        event("read.$trigger", id)
        observed = null
        var release = try {
            source.currentRelease()
        } catch (_: ConfigUnavailable) {
            throw PointerUnavailable()
        }
        // Bound consecutive supersessions without waiting for a new publication notification.
        repeat(8) {
            require(RELEASE.matches(release))
            observed = release
            if (release == state.value?.snapshot?.release && state.value?.status?.origin == ConfigOrigin.REMOTE)
                return@withTimeoutOrNull LoadResult(null)
            event("observed", id, release)
            val files = source.readRelease(release).toMap()
            val candidate = prepareCandidate(release, files)
            event("recheck", id, release)
            val confirmed = source.currentRelease()
            if (confirmed == release) return@withTimeoutOrNull LoadResult(candidate)
            release = confirmed
        }
        error("External configuration pointer changed repeatedly")
    }.let { result -> (result ?: error("External configuration read timed out")).candidate }

    private class PointerUnavailable : Exception()

    private fun prepareCandidate(release: String, files: Map<String, String>): Candidate {
        require(RELEASE.matches(release))
        require(files.isNotEmpty() && files.keys.all { FILE.matches(it) })
        require(files.keys.containsAll(hotFiles)) { "Hot files must belong to the managed release" }
        if (::startupFiles.isInitialized) require(files.keys == startupFiles.keys)
        if (!::localFiles.isInitialized || !::startupFiles.isInitialized) {
            localFiles = captureLocal(files.keys)
        }
        val snapshot = prepare(release, files)
        typedValidation?.invoke(snapshot)
        validate(snapshot)
        snapshot.seal()
        return Candidate(files, snapshot)
    }

    private fun captureLocal(files: Set<String>): Map<String, String?> =
        files.map { it.substringBefore('.') }.distinct().flatMap { name ->
            listOf("$name.conf", "$name.$env.conf")
        }.filterNot(files::contains).associateWith { readConfigFile("config/$it") }

    private fun prepare(release: String, files: Map<String, String>): ExternalConfigSnapshot {
        val parsed = (localFiles + files).mapValues { (name, text) -> text?.let { TomlParser.parse(it, name) } }
        val values = files.keys.map { it.substringBefore('.') }.distinct().associateWith { name ->
            val base = parsed["$name.conf"].orEmpty()
            val merged = ConfigMerge.merge(base, parsed["$name.$env.conf"].orEmpty()).toMutableMap()
            if (name == "application") ConfigOverrides.applyOverrides(merged, environment, args)
            else ConfigOverrides.applyModuleOverrides(name, merged, environment, args)
        }
        return ExternalConfigSnapshot(release, values)
    }

    private fun event(kind: String, id: Long, release: String? = null) {
        val log = CoreLog.logOrBootstrap()
        val message = "neton.config.external.$kind"
        val fields = mapOf("attempt" to id, "release" to release)
        when (kind) {
            "read.poll", "observed", "recheck", "attempt.done" -> log.debug(message, fields)
            "rejected" -> log.warn(message, fields)
            "cache_failed", "degraded", "watch_failed" -> log.warn(message, fields)
            else -> log.info(message, fields)
        }
    }

    private data class Candidate(val files: Map<String, String>, val snapshot: ExternalConfigSnapshot)
    private data class LoadResult(val candidate: Candidate?)

    private companion object {
        val FILE = Regex("[A-Za-z0-9_-]{1,64}(?:\\.[A-Za-z0-9_-]{1,32})?\\.conf")
        val RELEASE = Regex("[A-Za-z0-9_-]{1,96}")
    }
}

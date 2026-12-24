package neton.http.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A source serves one administratively configured service host, not an incoming request URL. */
fun interface ServiceAddressSource {
    suspend fun resolve(): List<IpAddress>
}

fun staticServiceAddresses(vararg addresses: IpAddress): ServiceAddressSource {
    val configured = addresses.toList()
    return ServiceAddressSource { configured }
}

/** The system resolver does not expose DNS TTLs. The caller sets the cache lifetime. */
fun dnsServiceAddresses(host: String, resolver: HostResolver = systemHostResolver()): ServiceAddressSource {
    require(host.isNotBlank())
    return ServiceAddressSource { resolver.resolve(host) }
}

class ServiceAddressSnapshot internal constructor(
    val generation: Long,
    val stale: Boolean,
    addresses: List<IpAddress>,
) {
    private val values = addresses.toList()
    /** A caller cannot mutate the cached addresses, even by casting its copy to a mutable list. */
    val addresses: List<IpAddress> get() = values.toList()
}

class ServiceAddressesUnavailable internal constructor() : IllegalStateException("Service addresses are unavailable")

/** Explicit denial invalidates stale eligibility, even during a subsequent outage. */
class ServiceDiscoveryDenied : IllegalStateException("Service discovery denied")

data class DirectoryStatus(
    val generation: Long, val ageMillis: Long?, val usableCount: Int,
    val stale: Boolean, val denied: Boolean, val expired: Boolean,
)

/**
 * One service's bounded-age directory. A confirmed empty answer supersedes all older addresses.
 * [retryDelay] also applies to failed initial reads, to coalesce failure bursts.
 */
class ServiceAddressDirectory internal constructor(
    private val source: ServiceAddressSource,
    private val freshness: Duration,
    private val maxStale: Duration,
    private val retryDelay: Duration,
    private val refreshTimeout: Duration,
    private val clock: TimeSource,
) {
    constructor(
        source: ServiceAddressSource,
        freshness: Duration,
        maxStale: Duration = Duration.ZERO,
        retryDelay: Duration = 1.seconds,
        refreshTimeout: Duration = 5.seconds,
    ) : this(source, freshness, maxStale, retryDelay, refreshTimeout, TimeSource.Monotonic)

    init {
        require(freshness.isFinite() && freshness > Duration.ZERO)
        require(maxStale.isFinite() && maxStale >= Duration.ZERO && (freshness + maxStale).isFinite())
        require(retryDelay.isFinite() && retryDelay > Duration.ZERO)
        require(refreshTimeout.isFinite() && refreshTimeout > Duration.ZERO)
    }

    private class Entry(val value: ServiceAddressSnapshot, val observedFrom: TimeMark)
    private val mutex = Mutex()
    private var current: Entry? = null
    private var lastFailure: TimeMark? = null
    private var generation = 0L
    private var denied = false

    /** Read cached diagnostics without causing a refresh or exposing addresses. */
    suspend fun status(): DirectoryStatus = mutex.withLock {
        val age = current?.observedFrom?.elapsedNow()
        val expired = age != null && age >= freshness + maxStale
        DirectoryStatus(generation, age?.inWholeMilliseconds,
            if (expired) 0 else current?.value?.addresses?.size ?: 0,
            age != null && age >= freshness, denied, expired)
    }

    /**
     * Use with an existing client's hostResolver. The URL, Host and TLS peer name stay unchanged.
     * This governs new dials; it does not retire connections already in the client's pool.
     */
    fun resolverFor(serviceHost: String): HostResolver {
        require(serviceHost.isNotBlank() && IpAddress.parse(serviceHost) == null)
        return HostResolver { host ->
            if (!host.equals(serviceHost, ignoreCase = true)) {
                throw HttpClientException(HttpClientError.TargetRejected(TargetRejection.RESOLVE, "Unexpected service host"))
            }
            snapshot().addresses
        }
    }

    suspend fun snapshot(): ServiceAddressSnapshot = mutex.withLock {
        val currentEntry = current
        if (currentEntry != null && currentEntry.observedFrom.elapsedNow() < freshness) return@withLock currentEntry.value
        if (lastFailure?.elapsedNow()?.let { it < retryDelay } == true) return@withLock fallback()

        val started = clock.markNow()
        val addresses = try {
            withTimeoutOrNull(refreshTimeout) {
                source.resolve().also { require(it.size <= 1_024) }.distinct()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ServiceDiscoveryDenied) {
            current = null
            denied = true
            lastFailure = clock.markNow()
            throw failure
        } catch (_: Exception) {
            null
        }
        if (addresses == null) {
            lastFailure = clock.markNow()
            return@withLock fallback()
        }
        denied = false
        val next = Entry(ServiceAddressSnapshot(++generation, stale = false, addresses), started)
        current = next
        if (started.elapsedNow() >= freshness) {
            lastFailure = clock.markNow()
            return@withLock fallback()
        }
        lastFailure = null
        next.value
    }

    private fun fallback(): ServiceAddressSnapshot {
        if (denied) throw ServiceDiscoveryDenied()
        val entry = current ?: throw ServiceAddressesUnavailable()
        if (entry.observedFrom.elapsedNow() >= freshness + maxStale) throw ServiceAddressesUnavailable()
        return ServiceAddressSnapshot(entry.value.generation, stale = true, entry.value.addresses)
    }
}

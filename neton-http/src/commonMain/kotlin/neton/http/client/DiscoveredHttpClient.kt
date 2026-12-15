@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package neton.http.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * An application-owned client for a single configured origin. Each published address owns a
 * separate underlying pool. Removed pools accept no new requests; leased response bodies keep
 * their pool until completion or the drain deadline. Proxy configuration is not supported.
 */
class DiscoveredHttpClient(
    internal val origin: String,
    private val directory: ServiceAddressDirectory,
    private val provider: HttpClientProvider,
    private val addressPolicy: OutboundAddressPolicy,
    private val drainMillis: Long = 10_000,
    private val maxPools: Int = 64,
) : HttpClient {
    private val host: String

    init {
        val match = requireNotNull(ORIGIN.matchEntire(origin)) { "Expected a configured HTTP(S) service origin" }
        host = match.groupValues[1]
        require(IpAddress.parse(host) == null) { "Expected a logical service hostname" }
        val port = match.groupValues[2]
        require(port.isEmpty() || port.toInt() in 1..65_535)
        require(drainMillis in 1..20_000 && maxPools in 1..1_024)
    }

    // Only advertise adapter capabilities the wrapper requires from every pool.
    override val capabilities: Set<HttpClientCapability> = setOf(HttpClientCapability.ADDRESS_POLICY)

    private class Pool(val client: HttpClient) {
        var users = 0
        val drained = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Boolean>()
    }

    private val lock = Mutex()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val active = mutableMapOf<IpAddress, Pool>()
    private val retiring = mutableSetOf<Pool>()
    private var generation = 0L
    private var addresses = emptyList<IpAddress>()
    private var cursor = 0
    private val stopped = AtomicBoolean(false)
    private var closeFailed = false

    override suspend fun request(request: HttpClientRequest): HttpClientResponse =
        usePool(request) { it.request(request) }

    override fun stream(request: HttpClientRequest): Flow<HttpClientStreamChunk> = flow {
        usePool(request) { emitAll(it.stream(request)) }
    }

    /** Adopt a due snapshot without sending a request, e.g. from an owned periodic task. */
    suspend fun refresh() {
        ensureRunning()
        val snapshot = directory.snapshot()
        lock.withLock {
            ensureRunning()
            adopt(snapshot)
        }
    }

    private suspend fun <T> usePool(request: HttpClientRequest, action: suspend (HttpClient) -> T): T {
        require(request.url.startsWith("$origin/")) { "Request does not target the configured service origin" }
        ensureRunning()
        val snapshot = directory.snapshot()
        val pool = lock.withLock {
            ensureRunning()
            check(!closeFailed) { "A retired service pool could not be closed" }
            adopt(snapshot)
            if (snapshot.generation != generation || addresses.isEmpty()) throw ServiceAddressesUnavailable()
            val address = addresses[cursor]
            cursor = (cursor + 1) % addresses.size
            val selected = active[address] ?: run {
                if (active.size + retiring.size >= maxPools) throw HttpCallOverloaded()
                val client = provider.create {
                    this.addressPolicy = this@DiscoveredHttpClient.addressPolicy
                    hostResolver = HostResolver { requested ->
                        if (!requested.equals(host, ignoreCase = true)) {
                            throw HttpClientException(HttpClientError.TargetRejected(TargetRejection.RESOLVE, "Unexpected service host"))
                        }
                        listOf(address)
                    }
                }
                Pool(client).also {
                    if (HttpClientCapability.ADDRESS_POLICY !in client.capabilities) {
                        retire(it)
                        error("Discovered service pools require address policy support")
                    }
                    active[address] = it
                }
            }
            selected.users++
            selected
        }
        try {
            return action(pool.client)
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (--pool.users == 0 && pool in retiring) pool.drained.complete(Unit)
                }
            }
        }
    }

    private fun ensureRunning() = check(!stopped.load()) { "Discovered client is closed" }

    private fun adopt(snapshot: ServiceAddressSnapshot) {
        if (snapshot.generation <= generation) return
        generation = snapshot.generation
        addresses = snapshot.addresses
        val retained = addresses.toHashSet()
        cursor = 0
        val entries = active.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (entry.key !in retained) {
                val pool = entry.value
                entries.remove()
                retire(pool)
            }
        }
    }

    // Call only under lock; the worker never holds the lock during I/O.
    private fun retire(pool: Pool) {
        retiring += pool
        if (pool.users == 0) pool.drained.complete(Unit)
        cleanup.launch {
            withTimeoutOrNull(drainMillis) { pool.drained.await() }
            var success = false
            try {
                success = withTimeoutOrNull(CLOSE_MILLIS) { pool.client.close(); true } ?: false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep a failed slot accounted for and reject further admission.
            } finally {
                withContext(NonCancellable) {
                    lock.withLock {
                        if (success) retiring.remove(pool) else closeFailed = true
                        pool.closed.complete(success)
                    }
                }
            }
        }
    }

    override suspend fun close() {
        val pools = lock.withLock {
            if (!stopped.exchange(true)) {
                active.values.forEach(::retire)
                active.clear()
            }
            retiring.map { it.closed }
        }
        val closed = withTimeoutOrNull(drainMillis + CLOSE_MILLIS + 500) { pools.awaitAll().all { it } }
        if (closed != null) cleanup.cancel()
        check(closed == true) { "One or more service pools did not close by the deadline" }
    }

    private companion object {
        val ORIGIN = Regex("https?://([A-Za-z0-9.-]+)(?::([0-9]{1,5}))?")
        const val CLOSE_MILLIS = 5_000L
    }
}

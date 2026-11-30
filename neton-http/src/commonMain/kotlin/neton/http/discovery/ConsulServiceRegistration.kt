package neton.http.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import neton.core.component.NetonServingLifecycle
import neton.http.client.HttpClient
import neton.http.client.HttpClientBody
import neton.http.client.HttpClientMethod
import neton.http.client.HttpClientRequest
import neton.http.client.HttpClientTimeouts
import neton.http.client.IpAddress
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

enum class ConsulRegistrationStatus { INACTIVE, STARTING, PASSING, UNAVAILABLE, DRAINING, STOPPED, WITHDRAWAL_UNCONFIRMED }

/**
 * Opt-in registration with a single Consul agent. Register with ctx.lifecycle before freeze.
 * The client and its TLS configuration belong to the caller. A new object gets a new instance ID.
 */
@OptIn(ExperimentalUuidApi::class)
class ConsulServiceRegistration(
    endpoint: String,
    service: String,
    instanceName: String,
    address: IpAddress,
    port: Int,
    private val client: HttpClient,
    token: String? = null,
    ttlSeconds: Int = 15,
) : NetonServingLifecycle {
    private val origin = validatedConsulOrigin(endpoint, token)
    val instanceId = "$instanceName-${Uuid.random()}"
    private val checkId = "service:$instanceId"
    private val headers = consulHeaders(token)
    private val state = MutableStateFlow(ConsulRegistrationStatus.INACTIVE)
    /** Local observation of the last authority result, not a substitute for catalog health. */
    val status: StateFlow<ConsulRegistrationStatus> = state.asStateFlow()

    init {
        require(CONSUL_NAME.matches(service) && CONSUL_NAME.matches(instanceName))
        require(port in 1..65535 && ttlSeconds in 3..300)
    }

    private val registration = HttpClientBody.Json(buildJsonObject {
        put("ID", instanceId)
        put("Name", service)
        put("Address", address.toString())
        put("Port", port)
        putJsonObject("Check") {
            put("CheckID", checkId)
            put("TTL", "${ttlSeconds}s")
            put("Status", "critical")
            put("DeregisterCriticalServiceAfter", "1m")
        }
    }.toString())
    private val budget = minOf(1_500L, ttlSeconds * 200L)
    private val interval = ttlSeconds * 1_000L / 3
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycle = Mutex()
    private val stopping = CompletableDeferred<Unit>()
    private var worker: Job? = null

    override suspend fun start() = Unit

    override suspend fun onServing() = lifecycle.withLock {
        if (!stopping.isCompleted && worker == null) {
            state.value = ConsulRegistrationStatus.STARTING
            worker = scope.launch { renew() }
        }
    }

    private suspend fun renew() {
        var registered = false
        while (!stopping.isCompleted) {
            if (!registered) registered = put("service/register?replace-existing-checks=true", registration)
            val healthy = registered && !stopping.isCompleted && put("check/pass/$checkId")
            state.update { previous ->
                if (previous == ConsulRegistrationStatus.DRAINING) previous
                else if (healthy) ConsulRegistrationStatus.PASSING else ConsulRegistrationStatus.UNAVAILABLE
            }
            registered = healthy
            withTimeoutOrNull(interval) { stopping.await() }
        }
    }

    override suspend fun beforeDrain() = lifecycle.withLock {
        if (state.value == ConsulRegistrationStatus.STOPPED) return@withLock
        state.value = ConsulRegistrationStatus.DRAINING
        stopping.complete(Unit)
        val previous = worker
        // Join before deregistering; a timed-out register can only have created a critical check.
        val joined = previous == null || withTimeoutOrNull(2 * budget + 250) { previous.join(); true } == true
        if (!joined) previous.cancel()
        val removed = previous == null || put("service/deregister/$instanceId")
        state.value = if (joined && removed) ConsulRegistrationStatus.STOPPED
        else ConsulRegistrationStatus.WITHDRAWAL_UNCONFIRMED
    }

    override suspend fun stop() {
        try {
            beforeDrain()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun put(path: String, body: HttpClientBody? = null): Boolean = try {
        withTimeoutOrNull(budget) {
            client.request(HttpClientRequest(
                HttpClientMethod.Put, "$origin/v1/agent/$path", headers, body,
                HttpClientTimeouts(budget, budget, budget),
            )).statusCode in 200..299
        } ?: false
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

}

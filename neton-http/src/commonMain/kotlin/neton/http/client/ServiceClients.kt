package neton.http.client

import kotlin.time.Duration.Companion.seconds
import neton.core.Neton
import neton.core.component.NetonComponent
import neton.core.component.NetonContext

class ServiceClients internal constructor() {
    private val endpoints = mutableMapOf<String, ServiceEndpoint>()
    private val clients = mutableListOf<DiscoveredHttpClient>()
    private val bindings = mutableMapOf<kotlin.reflect.KClass<*>, (NetonContext) -> Unit>()
    private var sealed = false

    inline fun <reified T : Any> bind(instance: T) = bind(T::class, instance)

    fun <T : Any> bind(type: kotlin.reflect.KClass<T>, instance: T) {
        check(!sealed && type !in bindings) { "Duplicate or late client binding" }
        bindings[type] = { it.bindIfAbsent(type, instance) }
    }

    internal fun install(ctx: NetonContext) {
        sealed = true
        check(ctx.bindIfAbsent(ServiceClients::class, this)) { "Use one serviceClients block" }
        bindings.values.forEach { it(ctx) }
        bindings.clear()
    }

    fun service(
        name: String, origin: String, addresses: ServiceAddressSource = dnsServiceAddresses(
            origin.substringAfter("://").substringBefore(':')),
        addressPolicy: OutboundAddressPolicy = OutboundAddressPolicy(),
        totalMillis: Long = 3000, attemptMillis: Long = 1000, maxInFlight: Int = 32, maxAttempts: Int = 1,
        identity: (() -> String)? = null,
        provider: HttpClientProvider = HttpClientProvider { HttpClient.create(it) },
        directory: ServiceAddressDirectory = ServiceAddressDirectory(addresses, 5.seconds),
    ): ServiceEndpoint {
        check(!sealed && name.isNotBlank() && name !in endpoints) { "Duplicate or invalid service binding: $name" }
        val client = DiscoveredHttpClient(origin, directory, provider, addressPolicy)
        clients.add(client)
        return ServiceEndpoint(name, client, totalMillis, attemptMillis, maxInFlight, maxAttempts, identity)
            .also { endpoints[name] = it }
    }

    fun endpoint(name: String): ServiceEndpoint = checkNotNull(endpoints[name]) { "Missing service: $name" }

    internal suspend fun close() {
        var failure: Throwable? = null
        for (client in clients.asReversed()) {
            try { client.close() } catch (t: Throwable) { if (failure == null) failure = t }
        }
        failure?.let { throw it }
    }
}

private object ClientComponent : NetonComponent<ServiceClients> {
    override fun defaultConfig() = ServiceClients()
    override suspend fun init(ctx: NetonContext, config: ServiceClients) {
        config.install(ctx)
    }
    override suspend fun stop(ctx: NetonContext) = ctx.get<ServiceClients>().close()
}

fun Neton.LaunchBuilder.serviceClients(block: ServiceClients.() -> Unit) = install(ClientComponent, block)

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neton.core.Neton
import neton.core.config.getEnv
import neton.http.client.HttpClient
import neton.http.client.IpAddress
import neton.http.client.create
import neton.http.discovery.ConsulServiceRegistration
import neton.http.discovery.ConsulServiceCatalog
import neton.http.http
import neton.routing.get
import neton.routing.routing

internal fun registryFixture(args: Array<String>) {
    val port = getEnv("FIXTURE_PORT")!!.toInt()
    val client = HttpClient.create {}
    val registration = getEnv("FIXTURE_INSTANCE")?.let { instance -> ConsulServiceRegistration(
        getEnv("FIXTURE_CONSUL")!!, "orders", instance,
        IpAddress.parse("127.0.0.1")!!, port, client, getEnv("FIXTURE_TOKEN"), ttlSeconds = 6,
    ) }
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val catalog = getEnv("FIXTURE_CATALOG")?.let {
        ConsulServiceCatalog(it, "orders", client, getEnv("FIXTURE_READ_TOKEN"))
    }
    try {
        Neton.run(args) {
            http { this.port = port }
            if (registration != null) onStart {
                get<neton.core.component.NetonContext>().lifecycle.register("consul", registration)
            }
            routing {
                get("/state") { ctx ->
                    ctx.response.text(registration?.let { "${it.instanceId}|${it.status.value}" } ?: "reader|DISABLED")
                }
                if (catalog != null) get("/catalog") { ctx ->
                    ctx.response.text(catalog.passingInstances().map { it.instanceId }.sorted().joinToString(","))
                }
                get("/hold") { ctx ->
                    entered.complete(Unit)
                    withTimeout(15_000) { release.await() }
                    ctx.response.text("drained")
                }
                get("/entered") { ctx -> ctx.response.text(entered.isCompleted.toString()) }
                get("/release") { ctx -> release.complete(Unit); ctx.response.text("released") }
            }
        }
    } finally {
        runBlocking { client.close() }
    }
}

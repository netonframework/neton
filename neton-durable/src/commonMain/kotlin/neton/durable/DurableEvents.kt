package neton.durable

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import neton.database.api.DbContext
import kotlin.reflect.KClass

class EventType<T : Any>(val type: KClass<T>, val name: String, val version: Int,
    internal val serializer: KSerializer<T>) {
    init { requireOutboxKeys(name); require(version > 0) }
}

class EventRoute<T : Any>(
    val event: EventType<T>, targets: List<OutboxFanOutTarget>,
    internal val acceptSeconds: Long = 300, internal val retentionSeconds: Long = 86400,
) {
    internal val targets = targets.toList()
    init {
        require(acceptSeconds in 1..retentionSeconds && retentionSeconds <= 2592000L)
        require(targets.size in 1..MAX_OUTBOX_FANOUT_TARGETS && targets.distinctBy { it.targetId }.size == targets.size)
        targets.forEach { requireOutboxKeys(it.targetId, it.destination); require(it.subscriptionVersion > 0) }
    }
}

/** One writer and trusted caller scope. Only the owning business transaction may publish. */
class DurableEvents(
    private val db: DbContext, private val scope: OutboxScope, writer: OutboxWriter, vararg routes: EventRoute<*>,
    private val maxActive: Int = MAX_OUTBOX_SUBMISSIONS.toInt(),
) {
    private val bridge = DurableTransactionBridge(db, writer)
    private val single = DurableClient(db, scope, writer)
    private val group = OutboxFanOut(db, scope, writer)
    private val bindings = routes.associateBy { it.event.type }

    init {
        require(maxActive in 1..MAX_OUTBOX_SUBMISSIONS.toInt())
        require(routes.isNotEmpty() && bindings.size == routes.size &&
            routes.distinctBy { it.event.name to it.event.version }.size == routes.size) { "Duplicate or missing event route" }
    }

    internal suspend fun <R> transaction(context: DbContext, block: suspend DbContext.() -> R): R =
        bridge.transaction(context, block)

    /** The returned operation ID is provisional until the outer commit. */
    suspend fun <T : Any> publish(key: String, event: T): String = bridge.enlistedMutation {
        requireOutboxKeys(key)
        @Suppress("UNCHECKED_CAST")
        val route = checkNotNull(bindings[event::class]) { "No route for event type" } as EventRoute<T>
        val type = route.event
        val payload = Json.encodeToString(type.serializer, event)
        // The existing writer fence serializes first admission. Replay the exact accepted plan,
        // then let the original enqueue path verify digest, group integrity and expiry.
        val prior = db.fetchAll("""
            SELECT o.target_id, o.destination, o.subscription_version, o.accept_until, o.execute_until,
                   s.retention_until, root.operation_id=o.operation_id AS primary_member
            FROM nd_submission root
            JOIN nd_outbox o ON coalesce(o.fanout_invocation_id,o.operation_id)=root.operation_id
            JOIN nd_submission s ON s.operation_id=o.operation_id
            WHERE root.namespace=:ns AND root.tenant=:tenant AND root.caller_scope=:caller AND root.submission_key=:key
            LIMIT ${MAX_OUTBOX_FANOUT_TARGETS + 1}
        """.trimIndent(), mapOf("ns" to scope.namespace, "tenant" to scope.tenant, "caller" to scope.caller, "key" to key))
        val first = prior.firstOrNull { it.boolean("primary_member") }
        check(prior.isEmpty() || first != null)
        // Budget active payloads independently of the hard, permanent identity limit.
        // The outer writer fence is exclusive. Replays never consume a second admission.
        val now = if (first == null) {
            val admission = db.fetchAll("""
                SELECT floor(extract(epoch FROM clock_timestamp()))::bigint AS ts,
                       count(*) FILTER (WHERE NOT details_compacted) AS active FROM nd_submission
            """.trimIndent()).single()
            if (admission.long("active") + route.targets.size > maxActive) throw OutboxAdmissionRejected()
            admission.long("ts")
        } else 0L
        val accept = first?.long("accept_until") ?: (now + route.acceptSeconds)
        val execute = first?.long("execute_until") ?: accept
        val retain = first?.long("retention_until") ?: (now + route.retentionSeconds)
        val targets = if (first == null) route.targets else prior.map {
            OutboxFanOutTarget(it.string("target_id"), it.string("destination"), it.int("subscription_version"))
        }
        if (targets.size == 1) {
            val target = targets.single()
            single.enqueueComposed(Submission(key, target.destination, target.targetId, target.subscriptionVersion,
                type.name, type.version, payload, accept, execute, retain)).operationId
        } else {
            group.enqueuePrepared(key, targets, type.name, type.version, payload, accept, execute, retain, null).invocationId
        }
    }
}

suspend fun <R> DbContext.transaction(events: DurableEvents, block: suspend DbContext.() -> R): R =
    events.transaction(this, block)

private typealias WireEvent = Pair<String, Int>
internal class EventMethod(val type: KClass<*>, val invoke: suspend (DbContext, String) -> Unit)

/** One subscriber can consume several event contracts. Only the selected method decodes the payload. */
class EventSubscription internal constructor() {
    internal val methods = mutableMapOf<WireEvent, EventMethod>()

    fun <T : Any> on(type: EventType<T>, handler: suspend (DbContext, T) -> Unit) {
        val key = type.name to type.version
        check(key !in methods) { "Duplicate event route: ${type.name} v${type.version}" }
        methods[key] = EventMethod(type.type) { db, payload ->
            handler(db, Json.decodeFromString(type.serializer, payload))
        }
    }
}

/** Trusted receiver binding. Authenticate remote peers before passing a message to the transport. */
class EventHandlers(private val source: OutboxScope, private val destination: String,
    private val subscriptionVersion: Int = 1) {
    private val handlers = mutableMapOf<String, Map<WireEvent, EventMethod>>()
    private val types = mutableMapOf<WireEvent, KClass<*>>()
    private var frozen = false

    init { requireOutboxKeys(destination); require(subscriptionVersion > 0) }

    fun register(subscription: String, configure: EventSubscription.() -> Unit) {
        requireOutboxKeys(subscription)
        check(!frozen && subscription !in handlers) { "Duplicate or late subscription: $subscription" }
        val methods = EventSubscription().apply(configure).methods.toMap()
        require(methods.isNotEmpty()) { "Empty event subscription: $subscription" }
        for ((wire, method) in methods) {
            check(types[wire]?.let { it == method.type } != false) { "Conflicting event types for $wire" }
        }
        methods.forEach { (wire, method) -> types[wire] = method.type }
        handlers[subscription] = methods
    }

    fun transport(receiver: OutboxEventReceiver): OutboxTransport {
        check(handlers.isNotEmpty())
        frozen = true
        return OutboxTransport { event ->
            val id = event.identity
            require(id.namespace == source.namespace && id.tenant == source.tenant && id.source == source.caller &&
                event.destination == destination && event.subscriptionVersion == subscriptionVersion) {
                "Event does not match receiver binding"
            }
            val methods = requireNotNull(handlers[id.target]) { "Unknown subscription" }
            val method = requireNotNull(methods[event.operationType to event.schemaVersion]) { "Unknown event contract" }
            receiver.receive(event) { method.invoke(this, it.payload) }
        }
    }
}

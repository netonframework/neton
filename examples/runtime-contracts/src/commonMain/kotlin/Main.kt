package sample

import kotlinx.coroutines.*
import msgtrans.transport.*
import neton.actor.*
import neton.core.messaging.*
import neton.core.service.WorkDeadline
import neton.io.core.Admission
import neton.io.net.runReactor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private class Claims(private val rpc: Connection, private val io: Admission) : Actor<ByteArray, Byte> {
    override suspend fun receive(message: ByteArray): Byte =
        io.withPermit(checkNotNull(ActorDeadline.remainingOrNull())) {
            // Taking the permit also spent time. Re-read the budget before starting RPC.
            rpc.requestWithin(message, checkNotNull(ActorDeadline.remainingOrNull())).single()
        }
}

fun main() = runReactor {
    val seen = mutableSetOf<Byte>()
    val server = Transport.bind(this, "127.0.0.1", 21762) { connection ->
        connection.onRequest { payload, _ ->
            // The demo keeps operation IDs in memory. Durable writes need a transactional ledger.
            byteArrayOf(if (seen.add(payload.single())) 1 else 0)
        }
    }
    val accepting = launch { server.acceptLoop() }
    try {
        val rpc = Transport.connect(this, "127.0.0.1", 21762, ConnectionConfig(
            maxInFlightRequests = 2, maxWaitingRequests = 1, maxCallBytes = 16,
            observeCall = { println("rpc ${it.phase} ${it.result}") },
        ))
        try {
            val io = Admission(1, 500, maxWaiters = 1)
            val bytes = MessageBudget<ByteArray>(16) { it.size.toLong() }
            withActorSystem {
                val claims = actors(sizeOf = { data: ByteArray -> data.size.toLong() }) { _: Int -> Claims(rpc, io) }
                val counters = MessageCounters()
                val pipeline = MessagePipeline(
                    MessageDispatcher<Int, ByteArray, Outcome<Byte>> { key, data ->
                        claims.ask(key, data, WorkDeadline.remainingOr(claims.defaultTimeout))
                    }, Dispatchers.Default, maxInFlight = 2, queueCapacity = 1,
                    policy = MessagePolicy(totalTimeout = 2.seconds, observe = counters), budget = bytes,
                )
                suspend fun claim() = pipeline.dispatch(7, byteArrayOf(42)).fold(
                    { it.toInt() }, { error("Rejected $it") }, { error("Not started $it") },
                    { error("Reconcile operation 42 before retrying $it") },
                )
                // Repeated rejections must release every admission slot before the next valid call.
                repeat(4) {
                    try {
                        val outcome = pipeline.dispatch(7, ByteArray(17))
                        error("oversized message reached actor: ${outcome::class.simpleName}")
                    } catch (_: MessageOverloadedException) {
                        check(bytes.inUse == 0L && usage().messages == 0 && usage().asks == 0)
                        check(io.inUse == 0 && io.waiting == 0L && rpc.callUsage() == CallUsage())
                    }
                }
                check(seen.isEmpty())
                check(claim() == 1)
                check(claim() == 0)
                check(counters[MessageOutcome.OVERLOADED] == 4L)
                check(counters[MessageOutcome.SUCCESS] == 2L)
                check(counters.rejectionRate == 4.0 / 6)
                check(usage().messages == 0 && usage().asks == 0)
            }
            try {
                val reply = rpc.requestWithin(byteArrayOf(43), Duration.ZERO)
                error("expired call returned ${reply.size} bytes")
            } catch (_: RequestTimeoutException) {
                check(seen.size == 1)
            }
            check(io.inUse == 0 && io.waiting == 0L && bytes.inUse == 0L && rpc.callUsage() == CallUsage())
            println("One grant, duplicate suppressed, expired call rejected, budgets released")
        } finally { rpc.close() }
    } finally {
        accepting.cancelAndJoin()
        server.close()
    }
}

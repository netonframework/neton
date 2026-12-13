package sample

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import neton.actor.CoroutineActorScheduler
import neton.actor.Outcome
import neton.actor.withActorSystem
import neton.application.Neton
import neton.core.annotations.*
import neton.core.messaging.MessageDispatcher
import neton.core.messaging.MessageHandler
import neton.core.messaging.MessagePipeline
import neton.core.messaging.MessageBudget
import neton.core.messaging.MessagePolicy
import kotlin.time.Duration.Companion.seconds
import neton.core.service.*

fun main() = Neton.run()

// Only the finite demo needs a signal to exit without an external shutdown request.
@Logic
class DemoRun {
    val finished = CompletableDeferred<Unit>()
}

@Service("players")
class PlayerService(
    private val context: ServiceContext,
    private val readiness: ServiceReadiness,
    private val logic: PlayerLogic,
    private val demo: DemoRun,
) : DrainableService {
    override suspend fun run() {
        withActorSystem(scheduler = CoroutineActorScheduler(context.worker)) {
            val players = actors { _: PlayerKey -> PlayerActor() }
            val directory = PlayerDirectory(players, context.accepting)
            logic.publish(directory)
            try {
                readiness.ready()
                demo.finished.await()
            } finally {
                logic.withdraw(directory)
                withdraw()
            }
        }
        println("Player actors drained")
    }

    override suspend fun beforeDrain() { demo.finished.complete(Unit) }
}

@Handler
class ClaimHandler(private val logic: PlayerLogic) : MessageHandler<ServiceContext, PlayerKey, Outcome<Claim>> {
    override suspend fun handle(context: ServiceContext, message: PlayerKey): Outcome<Claim> =
        logic.claim(message)
}

@Dispatcher
class ClaimDispatcher(private val handler: ClaimHandler) : MessageDispatcher<ServiceContext, PlayerKey, Outcome<Claim>> {
    override suspend fun dispatch(context: ServiceContext, message: PlayerKey): Outcome<Claim> =
        handler.handle(context, message)
}

@Service(dependsOn = ["players"])
class DemoService(
    private val context: ServiceContext,
    private val demo: DemoRun,
    dispatcher: ClaimDispatcher,
) : NetonService {
    private val pipeline = MessagePipeline(
        dispatcher, context.worker, maxInFlight = 8, queueCapacity = 8,
        policy = MessagePolicy(totalTimeout = 2.seconds), budget = MessageBudget(1024) { 64L },
    )

    override suspend fun run() {
        try {
            context.accepting.first { it }
            val first = PlayerKey(realmId = 1, roleId = 7)
            val second = PlayerKey(realmId = 2, roleId = 7)
            val results = coroutineScope {
                listOf(first, first, second).map { key ->
                    async { claim(key) }
                }.awaitAll()
            }
            check(results.take(2).toSet() == setOf(Claim.Granted, Claim.AlreadyClaimed))
            check(results.last() == Claim.Granted)
            println("Realm 1 / role 7: one grant, one duplicate")
            println("Realm 2 / role 7: independent grant")
        } finally {
            demo.finished.complete(Unit)
        }
    }

    private suspend fun claim(key: PlayerKey): Claim = when (val result = pipeline.dispatch(context, key)) {
        is Outcome.Completed -> result.value
        is Outcome.Rejected -> error("Not admitted: ${result.reason}")
        is Outcome.NotStarted -> error("Not executed: ${result.reason}")
        is Outcome.Unknown -> error("Reconcile before retrying: ${result.reason}")
    }
}

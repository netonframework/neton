package sample

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.yield
import neton.actor.Actor
import neton.actor.ActorDirectory
import neton.actor.Outcome
import neton.core.annotations.Logic
import neton.core.service.ServiceUnavailableException
import neton.core.service.WorkDeadline

data class PlayerKey(val realmId: Int, val roleId: Int)
enum class Claim { Granted, AlreadyClaimed }

// One reward per player for this in-memory demo. The actor alone owns this flag.
class PlayerActor : Actor<Unit, Claim> {
    private var claimed = false

    override suspend fun receive(message: Unit): Claim {
        if (claimed) return Claim.AlreadyClaimed
        yield() // Deliberately suspend between the read and write.
        claimed = true
        return Claim.Granted
    }
}

class PlayerDirectory(
    val players: ActorDirectory<PlayerKey, Unit, Claim>,
    val accepting: StateFlow<Boolean>,
)

// Application-scoped logic only exposes the current service generation.
@Logic
class PlayerLogic {
    private val current = MutableStateFlow<PlayerDirectory?>(null)

    fun publish(directory: PlayerDirectory) {
        check(current.compareAndSet(null, directory))
    }

    fun withdraw(directory: PlayerDirectory) {
        current.compareAndSet(directory, null)
    }

    suspend fun claim(key: PlayerKey): Outcome<Claim> {
        val directory = current.value?.takeIf { it.accepting.value }
            ?: throw ServiceUnavailableException("players")
        val players = directory.players
        val remaining = WorkDeadline.remainingOrNull() ?: players.defaultTimeout
        return players.ask(key, Unit, minOf(remaining, players.defaultTimeout))
    }
}

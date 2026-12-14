package neton.saga

import neton.database.api.DbContext
import neton.durable.CommandDecision
import neton.durable.CommandDenied
import neton.durable.CommandReceipt
import neton.durable.DurableCommands
import neton.durable.DurableTimers
import neton.durable.EnlistedTimers

data class SagaCancelCommand(val sagaId: String, val commandId: String, val expectedVersion: Int, val reason: String)

/** Persist a cancellation decision and its audit, not a claim that compensation has completed. */
class SagaCancellation(private val db: DbContext, commandScope: String) {
    @OptIn(neton.core.annotations.InternalNetonApi::class)
    private val commands = DurableCommands(db, commandScope) { requireSerialSagaLiveRestoreBoundary() }

    /**
     * Use a trusted actor and side-effect-free authorization. [decide] owns the local checkpoint
     * CAS and next durable intent in this transaction. It must not perform network I/O.
     */
    suspend fun cancel(command: SagaCancelCommand, actor: String, authorize: suspend () -> Boolean,
        decide: suspend DbContext.(SagaCancelCommand) -> CommandDecision): CommandReceipt {
        val digest = authorizedDigest(command, actor, authorize)
        return commands.execute(actor, command.commandId, digest, authorize) { decide(command) }
    }

    /** Use when the cancellation owns timer changes in the same transaction as its checkpoint. */
    suspend fun cancel(command: SagaCancelCommand, actor: String, timers: DurableTimers, authorize: suspend () -> Boolean,
        decide: suspend DbContext.(SagaCancelCommand, EnlistedTimers) -> CommandDecision): CommandReceipt {
        val digest = authorizedDigest(command, actor, authorize)
        return commands.execute(actor, command.commandId, digest, timers, authorize) { decide(command, it) }
    }

    /** Resolve a missing reply by the exact command inputs, independently of current Saga state. */
    suspend fun findCancel(command: SagaCancelCommand, actor: String, authorize: suspend () -> Boolean): CommandReceipt? =
        commands.lookup(actor, command.commandId, authorizedDigest(command, actor, authorize), authorize)

    private suspend fun authorizedDigest(command: SagaCancelCommand, actor: String, authorize: suspend () -> Boolean): String {
        check(!db.inTransaction()) { "Saga cancellation requires its own transaction boundary" }
        require(actor.length in 1..128 && '\u0000' !in actor && command.commandId.length in 1..128 &&
            '\u0000' !in command.commandId && command.sagaId.length in 1..128 && command.sagaId.isNotBlank() &&
            ':' !in command.sagaId && '\u0000' !in command.sagaId && command.expectedVersion >= 0 &&
            command.reason.length in 1..256 && '\u0000' !in command.reason)
        if (!authorize()) throw CommandDenied()
        // Keep cancel:v1 compatible with previously persisted receipts. The first three
        // fields cannot embed the separator; the final reason can.
        val input = "cancel:v1:${command.sagaId}:${command.expectedVersion}:${command.reason}"
        return db.fetchAll("SELECT encode(sha256(convert_to(:input,'UTF8')),'hex') AS digest",
            mapOf("input" to input)).single().string("digest")
    }
}

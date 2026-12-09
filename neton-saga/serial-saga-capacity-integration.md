# Serial Saga capacity integration (V015)

This is the capacity component's handoff contract, not a claim that the runtime
already uses it. Apply `sql/postgresql/V015__serial_saga_capacity.sql` explicitly.
Construct `SerialSagaCapacity(poolKey, pendingLimits, workerLimits)` with the
same trusted pool key and both sets of limits on every replica. The pool key
must not vary by tenant, caller, workflow, or instance if they share a bound.
The first committed use pins both profiles; mismatched replicas fail closed.

The two physical bounds cover different resources: unclaimed runnable intent
reservations and unexpired transport permits. Neither bounds retained history,
bytes, or remote effects. Every producer and worker must participate. Do not
mix enabled and bypassing replicas. For an existing pool, stop old producers
and drain or reconcile unclaimed runnable intents and in-flight leases before
enabling. No implicit backfill or online resizing is provided.

## Transaction hooks

1. **Lock order.** In a READ COMMITTED transaction call
   `capacity.withGate(tx) { ... }` before locking or modifying keyed start
   bindings, Saga checkpoints, intents or migration rows shared by these
   paths. The SQL lock lasts through commit or rollback, not just the Kotlin
   block. Pass the resulting `Gate` to mutation helpers. Do not hold the gate
   during transport or cross-writer I/O. Read-only API paths need no capacity
   gate. Keep command receipt/audit writes in the same owner transaction, with
   consistent lock ordering across commands and migration.
2. **Start.** Use `gate.reservePending(invocationId, NORMAL)` only for a new
   keyed start, in the same transaction as its receipt, checkpoint, and
   first intent. Acquire the gate before the start-key insert/upsert. The
   current `SagaStarts.start` callback runs **after** that insert, so the parent
   needs an outer transaction hook inside `SagaStarts.start` (or an equivalent
   keyed-start transaction owned by the runtime); gating only the existing
   create callback inverts the order against gated destination restore.
   Exact keyed replays consume no new reservation.
3. **Claim.** Call `gate.availableWorkerLanes()` before selecting the due
   candidate. Eligible transport lanes are `NORMAL` for first forward dispatch,
   `COMPENSATION` for first compensation dispatch, and `RESULT` for every
   query (including compensation queries). Skip capacity-blocked transport
   candidates rather than having one normal candidate hide runnable recovery.
   Deadline, exhausted-attempt, or missing-definition transitions that do not
   call transport do not need a worker permit. For a call, use
   `gate.tryAcquireWorker(invocationId, nextAttempt, lane, leaseUntilMillis)`.
   Compute the lease on the writer clock and persist the attempt and same
   deadline in the invocation transaction. Null does not advance an attempt.
   On first claim, call `gate.releasePending(invocationId)` in that transaction
   and require a reservation. Carry the returned permit in the in-memory
   work item; dispatch only after commit.
4. **Result, cancellation and unwind.** Gate all paths that can enqueue or
   abandon work, including direct ingress, audited evidence, and worker
   finish. Reserve `RESULT` for a forward continuation and `COMPENSATION` for
   an unwind intent, immediately before inserting it. On abandonment or
   moving an unclaimed intent out of the runnable states, release its pending
   reservation in the same transaction. Release before reserving a replacement
   so the operation can reuse freed capacity. If admission fails, let
   `SerialSagaPendingCapacityPaused` escape the transaction: no receipt,
   evidence, or checkpoint change may commit. Retry using the original key or
   evidence identity, not a new dispatch.
5. **Finish and crash.** After transport returns, call
   `gate.releaseWorker(permit)` in the gated finish transaction, including
   if the Saga's finish is stale. Still check the runtime's own attempt/lease
   fence before mutating Saga state. Do not release live transport on direct
   result or cancel: only its owner knows the call ended. If a finish rolls
   back or a process disappears, the permit expires by writer time and the
   next admission reaps it; the invocation's durable attempt still prevents
   a resend. A late release matches the original token, not a replacement.
   This bounds unexpired permits, not noncooperative transport that keeps
   running past its lease; transport must honor its time budget.

`RecoveryQueueGateBusy` means the owner transaction must roll back before retry.
An empty worker-eligible set or unavailable permit is idle/backpressure,
not a Saga failure. Profile mismatch requires configuration correction.

## Migration

Capacity is global across cooperating instances sharing one writer/pool, not
across independent PostgreSQL writers. The migration's ownership fence remains
authoritative. Take the local gate before migration/Saga locks on each writer.
Fence the source before activating the destination. Use
`gate.hasLiveWorker(invocationId)` alongside the runtime lease check across
all the Saga's invocation IDs, not just the current one: direct ingress can
advance the checkpoint while the old transport is still returning. Do not
export or import worker permits or reset a durable attempt. Export the exact
`gate.pendingLane(invocationId)` for each
still-unclaimed runnable intent; a missing required reservation is drift.
On destination, reserve that lane in the activation/import transaction
before the intent can be claimed. Destination refusal must not activate or
partially publish work. Release the source reservation only when its intent
is durably non-runnable under the migration fence. A source reopen, if the
migration supports it, must reacquire the original reservation before making
that intent runnable. An idempotent restore can
retry reserving the same invocation and lane; it must not recreate a released
reservation for an already-activated and claimed intent.

For the native PostgreSQL tests, apply V015 to the disposable
`neton_serial_saga_test` database described in the module README.

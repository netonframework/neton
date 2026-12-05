# Neton Saga compensation authority (unpublished)

`CompensationStore` uses the PostgreSQL migration under `sql/postgresql`. Register a
scope-qualified operation ID in the transaction that writes its immutable outbox
command. A top-level claim consumes one persisted attempt and returns a generation.
Send outside the database transaction with the original wire identity. Only the
current, unexpired generation may record a matching receipt or an uncertain delivery.

An expired generation is never resurrected. Exhausting the attempt limit atomically
records `NEEDS_ATTENTION` and an audit row; the application can update the workflow
checkpoint in that transaction. Keep the pending command and its identity for
reconciliation. `recover` checks application-provided authorization/evidence,
the expected lease generation and the workflow version (via a checkpoint CAS).
It grants one additional attempt for the existing identity; the audit also serves
as the idempotency record for an identical management request. `renew` and takeover
serialize on the same row, using database time after acquiring its lock.

V009 makes definitive conflicts for an existing, writable command durable as well.
Apply V009 and update both handoff participants before issuing new decisions.
Finish any in-flight plan with its original binaries before upgrading, then bump
the application's snapshot version (Checkout uses version 4) so an older target
cannot interpret rejected commands as accepted. Older snapshots contain only
accepted recoveries. A missing command or displaced writer does not create an
outcome; authorization failures do not create audit rows.

`findRecovery` reads the stored decision by the exact original command inputs,
with authorization and no checkpoint change. Use the bound authoritative store
after a cutover. A missing row is not proof that retrying is safe. Changing the
operands after a recorded conflict requires a different command key.

A handoff receipt is not the asynchronous business result, and
local fencing does not stop HTTP already sent by the old worker. The receiving
service still needs durable idempotency.

This is a reusable persistence primitive, not the complete 1.2.0 Saga module.
Migration V003 adds a shared PostgreSQL admission limit (default 2) and a persisted
next-attempt time. Claims and renewals serialize through the admission row; release,
completion and exhaustion do not acquire it. This limits **valid leases**, not
old HTTP requests that a paused process or network may still deliver. Use bounded
transport deadlines and retain receiver-side deduplication. Equal jitter is
computed once per failed attempt and scheduled against PostgreSQL time.

The three-service example uses a writer-backed outcome endpoint. After an
unconfirmed delivery, the scheduled path queries the original operation rather
than POSTing compensation again. A missing or invalid outcome stays unknown and
consumes the persisted reconciliation budget. A matched receipt and the authoritative
business result are committed with the lease-fenced finish. The same result Inbox
deduplicates any later callback.

External participants can supply an `ExternalOutcomeQuery` and an operation/evidence
binder. A missing or mismatched result cannot authorize execution. Authority
authentication and evidence validation are part of the adapter contract.

`SagaCancellation` uses Durable's management-command tables; apply Durable V006
before enabling it. Use a stable command scope for the authorized workflow domain
and pass the actor from trusted authentication. The application callback checks
the expected checkpoint version and persists the cancellation intent in the supplied
transaction. It must not call a remote participant. `findCancel` re-authorizes and
uses the original command inputs to recover the receipt without rerunning the callback.
The receipt confirms the local decision, not compensation or workflow completion.

V004/V005 support an explicitly operated, one-way handoff to a uniquely named target.
The persisted drain intent disallows new claims and renewal. A current worker can
finish within its original lease. An expired worker is fenced and its attempt remains
consumed. Retrying retirement uses the same plan; there is no reopen operation.
Retirement stores the frozen snapshot and the audit/recovery history together.

The target verifies proof fetched from its configured source, then commits the
snapshot, application checkpoint and activation receipt in a single local
transaction. A retry of the same plan can read that original receipt even if
the source process is unavailable. Deployments must use unique, non-cloned
resource identities and an authenticated control channel.

V008 and `WholeSagaSnapshotHandoff` add a Saga-scoped handoff. Apply V008 before
starting upgraded compensation workers. Register the complete fixed set of fresh
commands (1 to 64) in the transaction that writes their outbox intents. A command
can belong to only one Saga and cannot use single-command retirement after it joins.
The source locks all members in a stable order. A shared drain deadline blocks new
claims and renewal; no retirement proof is visible until every member has finished
or been fenced. Never copy a live lease. The typed checkpoint, generations,
budgets, due times, attention and recovery audit become one bounded retirement
proof. Activation restores them with one stable Saga-level receipt. Duplicate
activation can retrieve the local receipt without contacting the source.

Application callbacks must fence all their writers under a checkpoint lock after
member locks, and use the supplied local transaction to capture or restore rows.
Checkout covers the original scoped start-key binding (when started by key),
workflow state/version, scoped Inbox and Outbox, forward reconciliation history,
and late release results. Obsolete forward timers are cancelled before capture;
their owner identity and terminal history are preserved. Checkout actually has one
business compensation. The module supports multiple members without pretending
checkout has another business action. Checkout does not migrate participant
databases or its unlinked cancellation control receipts/audit.

This is a bounded, one-way handoff, not general cross-database atomicity, an
automatically inferred workflow snapshot, or a multi-resource coordinator.
The destination resource name must identify a unique incarnation and proof must
come from the configured source writer. There is no reopen, chained transfer,
live timer portability, arbitrary application schema support, or automatic
enrollment of pre-V008 checkout rows.

## Shared recovery queue capacity

PostgreSQL V010 adds a capacity profile per application queue. Apply it before
starting updated producers, and replace all older producers together. Use the
same stable scope and limits on every replica that writes to a queue. The first
committed use pins the profile; it can also be provisioned before traffic.
Conflicting configuration is refused rather than weakening a recovery reserve.

Call `PostgresRecoveryQueueGate.enter` before counting or inserting pending rows
in the same READ COMMITTED transaction. `RecoveryQueueProfile` implements lane
admission; the application still owns its queue table and takes no external I/O
under the admission gate. The PostgreSQL gate waits for at most two seconds
(or the transaction's existing shorter lock timeout). `RecoveryQueueGateBusy`
requires rolling back the owner transaction; retry with the original key.
There is no live profile resize. Changing bounds
requires all producers to be stopped and pending capacity reconciled first.

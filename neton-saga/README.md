# Neton Saga (unpublished)

## Versioned serial runtime

Apply Saga V007 and V011 through V021 in order before constructing
`SerialSagaRuntime` (including the V021 scope binding even without a pool).
Only local flows with typed command domains (V023), no historical untyped
commands, no audited recovery and no migration may omit V012.
Cancellation also uses Durable `V006__timers_and_commands.sql`.
This is a separate PostgreSQL profile, not a
migration of legacy Checkout state or an extension of its snapshot handoff.
Use a trusted `SagaStartScope`, an authoritative writer, and READ COMMITTED.

Register explicit `SerialSagaDefinition` values for the versions still in use.
Definitions have 1 to 64 ordered steps. Keep validators and planners pure,
bounded and immutable per version; planners take the original JSON input and
persisted successful forward facts, not a database session, clock or random
generator. A null compensation is an explicit irreversible barrier. JSON
input, command payloads and result envelopes are each limited to 16 KiB.

- `start` commits the scoped key, version, input, checkpoint and first intent
  together. Retry with the same key, version and exact serialized JSON input,
  or call `findStart` after an ambiguous commit. `status` and `history` show
  the checkpoint revision, stable invocation identities and accepted results.
- To include local business writes in that commit, import `neton.saga.transaction`
  and prepare the same database and runtime before taking business locks:

  ```kotlin
  val id = db.transaction(runtime) {
      val pending = runtime.enqueueStart("checkout", key, 1, input)
      if (pending.created) {
          execute("INSERT INTO orders(saga_id) VALUES (CAST(:id AS uuid))",
              mapOf("id" to pending.sagaId))
      }
      pending.sagaId
  }
  ```

  `EnlistedSaga` is a local handle, not a commit receipt. Use the same start
  key to recover an uncertain commit. A nested prepared transaction joins the
  same writer and capacity gate. An ordinary outer transaction, another runtime
  or a child coroutine cannot enlist. A failed enqueue marks the transaction
  rollback-only even if caught. Never perform remote work inside the block.
- Run `runWorker(transport)` in an application-owned lifecycle coroutine and
  cancel and join it before closing the client or database. It polls persisted
  due times, backs off on infrastructure exceptions, and exposes a non-blocking
  failure observer. Use `runOne` for a custom scheduler; `IDLE` means no due
  work was claimed. The first committed claim allows
  one dispatch call; later claims only query the same intent. The transport
  returns null for an acknowledgement, 404, timeout or unknown outcome.
  Transport exceptions leave the claim for lease expiry. There is no blind
  resend even if the process died before making its dispatch call. The adapter
  must ensure peers durably deduplicate by invocation, enforce the transmitted
  deadline, and never return a terminal forward failure unless future execution
  of that invocation is fenced. A plain absence check is not that guarantee.
- `recordResult` accepts an exact Saga ID, pinned version, step ID, direction
  and invocation ID. The host must authenticate and bind evidence to the
  original participant and scope before calling it; knowing an ID is not
  authority. Identical terminal results are idempotent; mismatched, malformed
  and conflicting results do not replace accepted evidence. A late authoritative
  result can resolve an uncertain invocation while it remains the current one.
- `cancel` is a scoped, audited command using the expected checkpoint
  revision; `findCancel` retrieves its original decision. For a claimed forward,
  cancellation stops new forward intents but waits for an authoritative result.
  Compensation starts with the last known successful forward, including a
  late success, and proceeds backward one confirmed action at a time.
  A failed, unknown or irreversible compensation barrier never releases
  earlier compensation. A cancelled Saga with no completed effect can reach
  `COMPENSATED` without dispatching a compensation.

Wait deadlines and attempt budgets are per invocation. Polling persists expiry
and exhaustion; without a poller, status alone does not expire a Saga.
`NEEDS_ATTENTION` is retained for investigation. An operator can relay trusted
terminal evidence through the same result ingress. For an audited operator
action, apply Saga `V012__serial_saga_evidence_recovery.sql` (requires Durable
V006). `recoverWithEvidence` binds the original invocation, expected checkpoint
revision, terminal result and evidence ID to one command. Supply trusted evidence
and an authorization check with no I/O or side effects. After a lost reply,
`findEvidenceRecovery` reads the original receipt by the exact command inputs.
This profile has no override, force-resend, or general resume command for
definitive failure, missing definitions or planning errors. A missing version
is never substituted with a newer one. Keep original versions deployed until
their work drains.

Apply Saga V014 to use `SerialSagaArchive`. Archive only terminal checkpoints
after the administrative retention floor and every recorded operation deadline.
The original start key, intent IDs, accepted results and command audits are
retained. Once eligible, the original input and intent payloads are replaced by
JSON null, with their digests and the original archive receipt still available.
This is compaction, not deletion of Saga identity or of result evidence.

The host owns authentication, transport and the worker coroutine. With V015, pass a
`SerialSagaCapacity` using the same pool key and limits in every replica on one
writer. Pending intents and worker permits have separate limits and reserved
recovery lanes. Stop or drain old unmetered work before opting in.

Apply V021 with all old writers stopped before using this runtime. The first
committed start or migration plan pins the pool (including explicit SQL NULL for
unmetered scopes) per namespace, tenant and caller. Idle polls cannot pin it.
V021 imports existing cutover bindings. For older scopes without a plan, verify
the original pool and outstanding reservations against deployment records and
populate `ns_serial_saga_scope_capacity` before restarting writers. Never infer
an unmetered scope from an empty queue. Missing historical bindings fence writes.

Apply Saga V016 before starting the current serial runtime. Authenticated result
ingress records at most one conflict marker per invocation on the active writer.
History exposes the marker without storing the contradictory body or changing the
original result. Fenced workers cannot record it. Install V016 on both sides before
starting a scope move; the marker is part of the transferred intent snapshot.
For worker replies rejected after a claim expires, is superseded, or loses writer
authority, route `onDiscardedReply` to the host's diagnostic sink. It runs outside
the settlement transaction and reports only a reason, not the reply or any Saga or
participant identifiers. It does not authorize a write from a stale worker.

Apply V017 to the writer before starting this runtime and to both databases
before moving a traced scope. A traced start stores only the first committed
trace ID and local start span, not request headers or identity. A duplicate start
cannot replace them. A worker exposes this metadata only during the transport
call via `currentSagaDeliveryTrace()`. For a trusted HTTP peer the host may
call the explicit persisted-trace overload of `requestWithTraceToTrustedPeer`
to generate a fresh attempt span. There is no automatic header propagation
or trace-derived authorization. Metadata is not part of the immutable
invocation or result, and pre-V017 rows with no trace remain untraced.
If a transport runs another Saga worker inline, the inner exchange uses only
its own persisted trace, even when that means no trace. Returning to the outer
transport restores the original correlation.
During a built-in HTTP dispatch or query, client instrumentation sees the same
fresh span in `currentHttpTrace()` and `LogContext`, with the committed start
span as its parent. This local correlation does not enable peer propagation.

V013 supports moving a dedicated scope once between fenced writer epochs.
Install the same retention schema on both databases, reserve the pinned
target, then freeze the source. The first eligible freeze publishes the drain
deadline. Use the original plan to retry activation, and route status and known
management receipt audits through `SerialSagaAuthorityRead`. If the reply
was lost, use `findManagementAudit` with the original `SerialSagaCommandKey`
(`Cancel`, `Recovery` or `Archive`). Bind the command scope in the host, just
as for writes. This returns the stored decision, not proof that a new command
body matches it. Use the full command APIs to check request identity. Derive the actor
and lookup permission from trusted authentication. An unknown audit is not a
missing receipt or authorization to retry a command. With V015, bind both
migration instances to the same pool key from the plan; the target must reserve imported pending slots
before it opens. Live source leases must drain; old lease timestamps are removed
on activation, without changing attempts, ordinary due times or invocation identities.
The move admits up to 4,096 records and 2 MB per scope.

Install Saga V023 on the target before the source. It adds an immutable action
kind to the existing command-domain registry; it does not change command keys
or persist cleartext domain names. A typed source refuses to start draining
against an untyped reservation. Upgrade the standby and retry the same plan.
For V013-V022 history, include all previously used names in
`legacyCommandScopes` before pinning the plan. The old hashes alone cannot
identify recovery commands. An unclassified applied command blocks transfer
instead of silently dropping its evidence. After activation, a missing recovery
record makes the corresponding audit unavailable, even by receipt UUID.

For cancellation audit by receipt or command key with registered business
tables, install V024 on the standby before the source, with upgraded writers.
It binds each newly applied cancellation to its checkpoint and command digest
without storing the reason. A V024 source refuses to drain into an older target.
Before upgrading a populated scope, reconcile legacy cancellations against
trusted original requests: the opaque digest alone cannot establish the binding.
Missing bindings block transfer to V024 and cannot be recreated from timestamps.
Legacy scopes without business tables can still read historical command audits
on the original schema.

For an offline upgrade, stop writers and workers, verify the authoritative
database independently, install V023 and V024, then run from this module:

```sh
psql -X -v ON_ERROR_STOP=1 --single-transaction -d "$DATABASE" -f /private/requests.sql -f sql/postgresql/maintenance/reconcile_serial_cancellations.sql
```

Use this input format, placing up to 4096 trusted original requests as
tab-separated PostgreSQL COPY rows before the terminator:

```sql
CREATE TEMP TABLE cancel_requests (
    saga_id uuid PRIMARY KEY, receipt_id uuid UNIQUE NOT NULL,
    actor text NOT NULL, command_id text NOT NULL, command_scope text NOT NULL,
    expected_version integer NOT NULL, reason text NOT NULL
) ON COMMIT DROP;
COPY cancel_requests FROM STDIN;
\.
```

Supply the original command scope name, not its hash. Protect the input and
logs as sensitive data. A mismatch rejects the entire batch. Exact replay is
safe; the script never replaces an existing binding or authorizes a restored
database. Keep writers stopped until all batches and audit checks succeed.
V024 restore quarantine rejects inconsistent checkpoint/receipt pairs before
committing the restored image.

For same-database business effects, pass the same sorted `businessTables`
list to `SerialSagaRuntime`, `SerialSagaAuthorityRead`, both
`SerialSagaMigration` instances and the plan. Configure identifiers locally,
not from inbound requests. Keep the list unchanged on successor moves.
Register at most eight ordinary public tables with
lowercase identifiers outside the `ns_`, `nd_` and `pg_` prefixes. Each
must have `saga_id uuid PRIMARY KEY REFERENCES ns_saga_start(saga_id)`.
Create exactly one immutable row per scoped start in `db.transaction(runtime)`
when `enqueueStart` returns `created=true`. Do not mix in standalone new starts
without these rows. Install matching schemas before reserving the target.
Rows count toward the same snapshot limits and are checked by re-export
before activation. Missing effects fence checkpoint access and prevent a new
start from committing. On an activated target, both original-key and ID
lookups return `Unknown` for incomplete checkpoints, missing registered rows
or inconsistent pending reservations. A missing key is distinct from an
incomplete record. This checks row presence, not arbitrary business values,
and does not replicate mutable application tables.

Apply V020 on both databases before allowing late RESULT intake during cutover.
Once the pinned drain deadline has elapsed, authenticated `recordResult` can
return `RECORDED` for an already dispatched invocation: only the evidence was
committed, not the Saga step or business completion. `RETRY_AUTHORITY` means
no acknowledgement; an HTTP adapter should return a retryable non-success status
(for example, 503), not a 2xx. Retry through trusted authority routing; do
not redispatch the business operation. Retirement includes committed evidence in
the snapshot. Activation makes that local evidence eligible for the target worker
without authorizing another network attempt. A target that cannot retain the
evidence does not activate.

For standalone compensation and whole-snapshot stores (V001 through V010),
use the same isolated restore procedure below with
`sql/postgresql/backup/prepare_compensation_restore.sql`, the archive SQL and
`sql/postgresql/backup/quarantine_restored_compensation.sql`, in that order.
Keep workers offline throughout. The seal preserves compensation, handoff,
start and management history for reconciliation; it does not seal arbitrary
application tables or authorize a new writer. Queue dispatchers must call
`PostgresRecoveryQueueGate.requireLiveDispatch(db)` before selecting or
resending existing work, including work that needs no new admission.
Do not drop a quarantine marker to resume delivery.

For mixed archives containing both serial Saga and compensation tables, use
the serial procedure only. Keep the backup scripts together: psql includes
the compensation seal relative to the serial script. Both seals must commit
with the same reserved epoch or the entire restore rolls back.

For serial Saga disaster recovery, restore only to an isolated PostgreSQL database under
a maintenance role. In one `psql --single-transaction -v ON_ERROR_STOP=1` call,
apply `sql/postgresql/backup/prepare_serial_saga_restore.sql`, the archive SQL,
then `sql/postgresql/backup/quarantine_restored_serial_saga.sql`. Pass
`restored_database` and `restored_epoch` from an independent reservation.
The epoch must exceed both existing target and archived writer and restore
epochs, including when restoring an older quarantined archive. The application
role must not own the restored tables, quarantine marker or schema. Do not allow
application traffic during restore. No epoch or normal migration operation
reopens this archive; reconcile it with independent participant evidence. The
seal does not fence any separate database or restore participant effects.

The restore seals all public tables matching the above primary/foreign key
convention, even before a plan is pinned. For pinned plans it also checks
table membership and row coverage. With V021 it verifies pool bindings and
the pending invocation inventory (including lane and retirement) before
commit. A mismatch aborts the entire restore. These checks do not establish
that the archived business values are current.

There is no built-in application HTTP adapter, cross-writer global quota,
flow-wide deadline, parallel/DAG execution or arbitrary code replay. This is
not the roadmap's full distributed acceptance gate and does not provide
isolation or exactly-once external execution.

The macOS arm64 PostgreSQL tests require a disposable loopback database named
`neton_serial_saga_test` with the serial Saga migrations through V021 applied. Set
`NETON_SERIAL_SAGA_TEST_DB=postgresql://USER:PASSWORD@127.0.0.1:PORT/neton_serial_saga_test`
and run `./gradlew :neton-saga:macosArm64Test` (use the checkout's configured
Netonstream source path). The tests create isolated scope IDs and leave their
rows in that disposable database. Without the environment variable the DB
tests do not connect.

## Compensation authority

`CompensationStore` uses the PostgreSQL migration under `sql/postgresql`. Register a
scope-qualified operation ID in the transaction that writes its immutable outbox
command. A top-level claim consumes one persisted attempt and returns a generation.
Send outside the database transaction with the original wire identity. Only the
current, unexpired generation may record a matching receipt or an uncertain delivery.

When reconciliation also returns a validated result message, use
`finishWithDelivery` instead of opening an Inbox inside a `finish` callback.
It prepares the result's Inbox gate before acquiring the compensation row,
then commits the handoff, deduplicated local effect and lease settlement together.
Outside compensation, use `db.transaction(delivery, scope) { staged -> ... }`
and `staged.apply(id, expiresAt, effect)`. Direct `applyInTransaction` calls
require that same prepared delivery, scope and owning coroutine; an ordinary
`db.transaction { ... }` no longer suffices. Neither staged operation returns
a committed acknowledgement.

If the admission or lease lock times out before settlement, renewal returns
`false` and finish returns `FENCED`. Stop using that claim. This does not
prove that the remote effect failed or authorize resending the command.
Errors in the business callback or at commit are not translated into lock loss.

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

Prefer `PostgresRecoveryQueueGate.admitAndWrite` for queue inserts. Supply a
read-only count of pending rows by lane, bounded by the given limit. It runs
again before commit, scanning up to one extra row to detect overflow. Deferred
writes that consume protected slots roll back the transaction. At an
`Int.MAX_VALUE` physical limit a saturated count cannot prove absence of
overflow, so it is rejected. Lower-level callers that own the equivalent
final inventory check must call `PostgresRecoveryQueueGate.enter` before counting or inserting pending rows
in the same READ COMMITTED transaction. `RecoveryQueueProfile` implements lane
admission; the application still owns its queue table and takes no external I/O
under the admission gate. The PostgreSQL gate waits for at most two seconds
(or the transaction's existing shorter lock timeout). `RecoveryQueueGateBusy`
requires rolling back the owner transaction; retry with the original key.
There is no live profile resize. Changing bounds
requires all producers to be stopped and pending capacity reconciled first.
## Neton HTTP participants

Use `NetonHttpSagaStepTransport` with a borrowed client and a fixed
`SagaHttpPeer` per participant. Supply separate dispatch and query URLs,
authenticate the peer, and disable client retries and redirects. Return a
`SagaHttpReceipt` with protocol version 1 only after the exact invocation's
terminal result is authoritative. The query route must never execute business
work. The client checks the invocation, participant, operation and result
schema; missing, malformed, oversized or mismatched replies are unknown.
Opt into trace propagation only for trusted peers. The Saga runtime, not the
HTTP client, decides when to query the original invocation.

An optional non-blocking logger reports one dispatch or query outcome per HTTP
attempt. It includes only the transport outcome, duration, and when available
the persisted trace ID and fresh attempt span. These logs are not confirmation
of settlement. Trace headers remain opt-in per peer, and logger exceptions
do not change the outcome or cancel the workflow.

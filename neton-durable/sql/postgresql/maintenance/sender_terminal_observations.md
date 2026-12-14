# Sender terminal observations

V030 adds a bounded sender observation profile for commands managed by the
application. Register the exact original Async Inbox v1 identities **before**
the application dispatches them. The same submission scope, key, target set,
and deadlines return the same local operation ID. Each target is resolved to
its authoritative authenticated query endpoint by the application. Never
let a callback or a result body supply the URI or the scope.

`SenderTargetResults.status` returns the fixed target list with independent
terminal observations and observation times. A missing terminal is not a
failure or permission to resend. `reconcile` never sends a command, never
interprets an Outbox handoff as a business result, and does not record Async
Inbox `RECEIVED`. The first matching terminal for a target wins; the same
terminal is idempotent and a changed receipt, state, result, or rejection
does not overwrite it. The current accepted proof profile is immutable
Async Inbox v1; it does not implement a result-version upgrade protocol.

For the automatic QUERY and CALLBACK command dispatcher, an outbound handoff
claim is bounded by the original command's acceptance deadline. A matching
ACK that waits past that deadline does not settle that claim, even if the
receiver already committed its receipt. This does not undo the receiver's
acceptance or prohibit independent terminal evidence before retention expires.
The QUERY lookup lease and its next poll are bounded by the retained evidence
window, not by the earlier acceptance deadline. A live lookup may hold the
drain briefly, but neither an expired delivery nor an expired lookup can
keep the source from freezing. A late lookup cannot reopen it.

For a push endpoint, authenticate the receiver independently. Use
`observePushedResult` with an access check binding the authenticated peer to
the original scope, operation and receiver identity. Do not derive authorization
from the receipt body or accept credentials intended for another receiver.
Push and query observations use the same terminal write. Acknowledge a push
only on `APPLIED` or `ALREADY_APPLIED`; `UNKNOWN` does not confirm a write or
authorize resending the command.
For Neton HTTP, return `SenderResultPushAck(1, originalPush)` only after
committed settlement. `NetonHttpResultTransport` accepts one complete, bounded
HTTP 200 response matching the operation and immutable receipt exactly. An
ACK is transport evidence, not another RESULT or a trigger for another push.

On the receiver, an optional `AsyncInboxTerminalSink` can enqueue the canonical
receipt in a bounded local store using the Inbox's owner transaction. A success
commits the business effect, terminal and intent together. A definitive rejection
rolls back the effect first, then commits the rejection and intent under its
valid claim. Aliases never enqueue extra terminal receipts. The sink must not
send HTTP.

For a custom terminal sink, call `PostgresResultOutbox.enqueue` with its exact
owner transaction and terminal receipt. After these checks pass, an enqueue
failure marks the transaction rollback-only. Catching the exception or trying
another enqueue inside the callback cannot commit the business change without
the intended RESULT. Let the worker resume the original receipt after capacity
returns; never substitute a new message key.

For automatic receiver delivery, apply V032, V033 and V037 and enlist `PostgresResultOutbox`
from the terminal sink. Its lifecycle-owned worker sends the original RESULT
only to the configured peer, using one live lease per scope. Unknown replies
retain the original wire identity; retries back off and stop at eight attempts
or the configured absolute send deadline, leaving `NEEDS_ATTENTION`. No
claim extends past that deadline: a matching ACK that cannot settle under its
original lease does not mark the local queue confirmed. The peer's durable
outcome is independent of that local state. A scope
can keep 4096 rows, at most 256 unconfirmed; unavailable capacity rolls back the
terminal transaction rather than dropping the intent. The host still owns
admission, alerting and retention. The latest failure classification is saved
with the dispatch state and cleared on matching confirmation. Existing rows
without evidence stay unclassified. An authorized operator can read the
per-scope state counts via `summary()` on its chosen writer. These are stored
states, not lease liveness; a fenced writer is unavailable, not an empty queue.

The built-in PostgreSQL CALLBACK ingress reserves capacity with the first
canonical Inbox receipt. A nonterminal canonical receipt represents one
reserved future RESULT. It is counted against both limits, then converts
atomically into the real RESULT intent with the business outcome. This
requires the documented dedicated CALLBACK scope; do not bypass its ingress
with a generic Async Inbox or share the scope with a different reply profile.
A capacity pause rolls back the new receipt and can be retried with the same
envelope. Existing canonical receipts and aliases do not consume another
slot. The lower-level Async Inbox with a custom terminal sink still leaves
ingress policy to its host.
An enqueue that contends with the RESULT dispatcher waits for the local queue
gate for at most one second (or the configured shorter lock timeout). A timeout
aborts the owner transaction; it never turns a rejected effect into an accepted
result or authorizes a new message ID.
When reads follow a pinned Inbox cutover, use `InboxAuthorityRead.lookupResultSummary()`.
It requires the source retirement and exact target activation proof; a pending,
unavailable or mismatched cutover returns `Unknown`, never zero counts.

With V047 installed, use `PostgresResultOutbox.lookupEvidenceAudit` on the
configured writer or `InboxAuthorityRead.lookupResultAudit` across a pinned
cutover. Pass the original RESULT receipt ID and a bounded, side-effect-free
authorization check for audit access to this scope. Access is checked before
and after the lookup; denial raises `CommandDenied`. Neither read sends a
request to the sender or changes delivery state. `NotFound` means there is no
recorded management decision on the proven writer, not that delivery failed.
Missing authority, unavailable audit schema or inconsistent decision evidence
returns `Unknown`; do not infer a retry decision from it.

After losing a settlement response, pass the original command and the
authenticated operator to `PostgresResultOutbox.lookupEvidenceDecision` or
`InboxAuthorityRead.lookupResultDecision`. The key is scoped to the original
receipt and command ID. Another ID is not a match; reusing the key with a
different operator, attempt count or reason raises `CommandIdentityConflict`
only after authorization. No sender proof or new delivery is requested.

Apply V076 after V047 on every writer before migrating. It freezes confirmed
rows, including ordinary confirmations without an audit, and rejects table
truncation. It permits inserting complete snapshots; it does not validate
historical imports or grant a restored database authority.

With V047, `reconcileEvidence` accepts an intact exhausted delivery or an
already attempted RESULT in backoff or under lease. Use the exact observed
attempt count and the original sender's independent proof. A new claim while
the proof is in flight invalidates the old command. Settlement clears the
lease and records the audit atomically; it does not cancel an HTTP request
already sent. Apply V075 after V057 on each pooled writer so that confirmation
also requires release of the exact charge in that transaction. Retry a lost
response with the same command, not a second business operation.

Finish in-progress cutovers and stop old
RESULT workers before enabling upgraded writers. Apply the migrations and use the
updated controllers on both sides for new Inbox migrations. A live RESULT lease
blocks freezing; an expired lease is copied as pending with its original
wire, attempts, schedule, deadline and known failure, never with the old token. The Inbox
manifest binds these records and commits them with their canonical receipt.
Scopes without a RESULT record keep the same snapshot format.

For a single COMMITTED or ASYNC scope, finish copying and call
`InboxMigration.verify` before retiring the source. Use `InboxMigration.retire`
with the trusted target's `reservation(plan)` or, for a grouped target,
`reservation(plan, expectedActivationGroup)` pinned by the deployment.
Neither an empty standby reservation nor generic batch retirement suffices.
The target checks the verified manifest and copied row count under its gate;
the source independently rechecks its frozen snapshot before recording retirement.
After an ambiguous commit, query `retirement(plan)` on the original source.

V037 also lets the CALLBACK Inbox retain the HTTP trace ID and receiver span ID
on first acceptance of the canonical message. Deploy V037 on both writers before
migrating a traced Inbox. Only explicitly configured result peers receive a new
attempt span under that trace; no baggage or tracestate is stored or forwarded.
An old or untraced receipt remains untraced, including after retry or migration.

For local effect logs, opt in with `AsyncInbox.withEffectTracing()` or
`PostgresQueryCommandInbox.withEffectTracing()` and use the returned instance
for both acceptance and processing. For CALLBACK, use
`PostgresCallbackCommandInbox.runWithEffectTracing()`. These workers require
V037. Enable Neton HTTP trace context at ingress. Inside the transactional
effect, `logger.withCurrentContext()` and `currentHttpTrace()` share the
canonical trace ID and a fresh span per execution, including attempts that
roll back. The parent is the original receiver span, not the span of a
duplicate delivery or the coroutine that started the worker. For an untraced
effect, `currentHttpTrace()` returns null even if the worker inherited an
unrelated request. The effect context ends
before terminal publication. It does not enable propagation to a peer, copy
request or user IDs, or authorize network I/O inside the transaction.

During a streamed EVENT, COMMAND or RESULT attempt, `currentHttpTrace()`
matches `currentOutboxHttpAttempt()`. A nested untraced exchange does not
borrow that span. This local correlation does not change the peer's
`propagateDeliveryTrace` setting.

The default RESULT transport does not emit attempt logs. To opt in, pass a
nonblocking Neton `Logger` as `attemptLogger` to `NetonHttpResultTransport`.
Both debug events contain only elapsed milliseconds and a response outcome,
except that `durable.result.http.attempt` also includes the current delivery
trace/span if the canonical receipt was traced. Neither event inherits worker
request or user fields. The read-only `durable.result.http.lookup` neither
logs trace identifiers nor forwards the delivery or operator trace to the
proof endpoint. Its MATCHED outcome describes a matching proof identity;
reconciliation still checks the full original RESULT. A matching response is not proof
that the local `CONFIRMED` update committed. Logs are best effort; a worker
crash can leave an attempt without an end event. Never use logs as recovery
evidence or as a source of message identity.

The PostgreSQL profile allows up to 64 reserved plans per writer and at most
16 targets per plan, with result bodies up to 8192 UTF-8 bytes. Reads respect
the registered retention deadline. This slice does not compact result
bodies or recycle keys; reaching the cap rejects admission rather than
forgetting identity. It also does not add a result-requesting wire, automatic
dispatch or an aggregate wait policy. Existing
`EVENT/NONE` continues to return `ResultNotRequested`.

The separate `COMMAND/QUERY` profile uses `DurableQueryCommand` on a dedicated
authenticated Inbox scope. The v1 digest is SHA-256 of the UTF-8 PostgreSQL
`jsonb_build_array('neton-command-query-v1', operationType, schemaVersion, payload)::text`.
Use the same operation, schema and payload on retries and lookups. The receiver
validates the digest and the application's payload contract before admission.
The HTTP transport sends one request to a deployment-pinned endpoint, accepts
only a matching durable receipt, and does not enqueue, retry or send callbacks.
Configure the borrowed HTTP client without redirect forwarding or implicit replays.

For `COMMAND/CALLBACK`, reserve sender result identities first and provision
the resulting operation ID and invocation in a dedicated authenticated
`PostgresCallbackCommandInbox` scope. The callback command digest uses
`neton-command-callback-v1` in place of the QUERY tag; the operation ID is
checked against the pre-registration and pinned in the accepted payload.
Never rebind an outstanding invocation. Run its local Inbox and V032/V033
result dispatcher under application ownership. The command names an operation,
never an address or credential. After provisioning the receiver binding, use
`enqueueCallbackCommands` to save all fixed wires in a single update of the
registered plan. Repeats must match exactly. The V035 dispatcher sends the
commands; it only polls targets that have a configured lookup endpoint.

For a prepared local writer use `db.transaction(sender) { commands -> ... }`;
for cutover use `db.transaction(read, scope) { outbox -> ... }` with
`outbox.commands`. Both support `register(key, targets, retentionUntil)`.
Its operation ID is provisional until outer commit. After an uncertain commit
retry the original key and identical plan. Registration does not run or
deduplicate arbitrary host SQL. For a once-only local effect use the V049
`enqueueCallback` effect on the same capability. Only attach in that same
transaction if the receiver binding is independently guaranteed before
dispatch; otherwise commit registration first, provision outside the database
transaction and attach in a second transaction. Never send from inside JOIN.

Apply V034 before using `SenderTargetResults.enqueueQueryCommands`. It saves
the original wires and result plan in one transaction, including for multiple
fixed targets, but does not start a delivery worker. It cannot turn a prior
registration-only key into a queued submission. Use the same V034 migration
and upgraded copy controller on both sides before moving these plans. Do not
start mixed-version cutovers after enabling queued submissions.
The overload accepting a local effect owns the transaction, runs the effect
only on first acceptance, and does not accept retries through the no-effect
overload. Scope the key to the full trusted business operation; effects must
use the provided database context and never perform external I/O.

V035 adds opt-in `PostgresQueryCommandDispatcher`. Apply V036 before starting
the current worker. When trusted inbound trace context exists, enqueue stores
only the trace ID and producer span ID; it does not alter the command wire or
idempotency digest. Each attempt has a fresh span, and headers are propagated
only to peers that opt in. Apply V036 on both sides before moving traced plans.
Give the worker an owned coroutine
and a pinned transport; cancel and join before closing the client or pool.
It keeps at most one live lease per configured scope across processes, retries
only the original command within the acceptance window, and records handoff
only from a matching durable receipt. Handoff is not a business terminal.
Configure the pinned lookup endpoints as well: the dispatcher polls after
handoff until the retention deadline, with a durable schedule and lease.
It settles only an exact terminal for the original receipt. Missing or
mismatched query responses never trigger a resend. Use V035 and the upgraded
controller on both sides before moving a dispatched plan. The shared drain
stops new claims and fences old settlements; expired leases migrate without
their tokens. Do not use older freeze/copy controllers with active V035 writers.

If the original send lost its response, an independently authenticated receiver
can provide its original `RECEIVED` receipt to `SenderTargetResults.observeCommandHandoff`.
Bind access to the operation and the exact peer, not to possession of the receipt.
Pass a nonblocking local revocation check for the wait on the target row.
The command must already have a dispatch attempt and an intact, unexpired plan.
The acceptance deadline stops new sends but does not invalidate an existing
handoff. A successful observation supersedes a live send token. It cannot cancel
an HTTP request already sent; the receiver must still deduplicate the original key.

`APPLIED` and `ALREADY_APPLIED` confirm handoff only. Never issue a terminal
RESULT acknowledgement for them. A conflicting receipt cannot replace the
original; the dispatcher retains the first conflict digest in `handoffConflict`.
Use the normal result lookup or callback to establish completion. After a move,
use `OutboxAuthorityRead.observeCommandHandoff` with the pinned activation.
On `UNKNOWN`, retry the same evidence against the authority, not the command.

If an authenticated terminal arrives before the send reply, settlement also
retires the outstanding dispatch lease in the same transaction. It preserves
the attempt count and binds the original receipt so a late worker cannot
schedule a resend. Targets without a dispatch record stay that way. Settlement
rechecks local permission after lock waits, including on terminal replay.
Before commit, handoff verifies the original submission key and plan. A
contradictory terminal for the same receipt may add only the first conflict
digest and its database timestamp. Changes to the original observation,
dispatch or submission during this write roll back the diagnostic as well.

Apply V030 before using this profile or the updated copy controller. Both
ends must use the updated controller when a writer contains result plans.
A plan, all its fixed targets and the saved immutable terminals form one
copy item. Page commits and cursor replay use the original Outbox migration
plan. Do not pre-open the target or downgrade it to a controller that cannot
verify these records. Observation settlement is blocked once the source is
frozen; unresolved terminals can be queried from the activated target.

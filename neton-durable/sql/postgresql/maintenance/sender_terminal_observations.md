# Sender terminal observations

V030 adds a bounded, query-only sender profile for commands managed by the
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

The PostgreSQL profile allows up to 64 reserved plans per writer and at most
16 targets per plan, with result bodies up to 8192 UTF-8 bytes. Reads respect
the registered retention deadline. This slice does not compact result
bodies or recycle keys; reaching the cap rejects admission rather than
forgetting identity. It also does not add a result-requesting wire, automatic
dispatch, a push callback endpoint, or an aggregate wait policy. Existing
`EVENT/NONE` continues to return `ResultNotRequested`.

Apply V030 before using this profile or the updated copy controller. Both
ends must use the updated controller when a writer contains result plans.
A plan, all its fixed targets and the saved immutable terminals form one
copy item. Page commits and cursor replay use the original Outbox migration
plan. Do not pre-open the target or downgrade it to a controller that cannot
verify these records. Observation settlement is blocked once the source is
frozen; unresolved terminals can be queried from the activated target.

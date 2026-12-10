# Bounded Outbox fan-out

`OutboxFanOut.submit` takes a trusted, fixed set of 2–16 distinct targets.
It commits the submission key, all target rows, and a shared wire invocation in
one transaction. A retry with the same scope, key and content returns the
original members, regardless of input ordering. Supply the same key and
payload/deadlines after an ambiguous commit. A different target set or input
under that key is a conflict.

Each target uses its own message ID, local operation ID, lease, retry count,
handoff receipt and compaction state. The invocation ID is also the local
operation ID of the first target in canonical target order; use the returned
member operation IDs for per-target status and recovery. The shared invocation
does not make receipt or state changes atomic across targets. This is
`EVENT/NONE`: handoff is not a business result, and the sender does not wait
for one. `SenderTargetResults` is a separate, query-only profile.

Each EVENT lease is bounded by the original acceptance deadline. If an ACK
cannot settle under that lease, the worker does not mark delivery confirmed.
Within retention, independent evidence from the original authenticated
recipient can still reconcile the original receipt without another send.

Apply V029 before deploying binaries that use the updated Outbox dispatcher or
copy code. Before enabling fan-out, upgrade all dispatchers and maintenance
controllers; do not use downgrade or mixed-version migration for a database
containing fan-out rows. V029 also rejects leases from dispatchers that do not
know the shared wire ID, rather than letting them send the wrong envelope.
Do not set the dispatch version flag manually in application sessions.

The existing cap counts **target rows** against the 4096 reserved keys.
Outbox recovery has a separate limit of 4096 fixed command receipts per writer
database, including definitive conflicts. A new command at this limit rolls back
its key and returns `OutboxAdmissionRejected`; an exact retry or authorized lookup
can still return its original receipt. Normal submissions do not consume recovery
slots, and a full submission ledger can still be frozen and copied with its recovery
history. This is a bounded profile, not a reclaimable audit quota.

Upgrade all Outbox recovery writers and cutover controllers together before
depending on these limits. Check the existing count of `outbox-recovery-v1`
commands in `nd_management_command` before upgrading an existing database. If it
already exceeds the bound, keep the history intact and reconcile with the operator;
this profile cannot migrate that database and does not discard receipts to make it fit.

Retention compacts eligible acknowledged targets independently, keeping keys
and wire IDs reserved like single-target Outbox. Cross-database copy retains
the shared ID in the frozen manifest; both sides must use V029-aware binaries
and the original authenticated plan. A target with only part of the group is
not eligible to activate. Retain the existing drain, retirement, and backup
quarantine prerequisites; this schema does not fence external transport on
its own or migrate the separate sender-result tables.

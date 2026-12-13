# Management decision history

Install V077 after V006 on every command writer and migration destination.
Schedule a maintenance window: validation reads all commands and holds a
write-excluding lock on both management tables until installation commits.
Use deployment lock and statement timeouts appropriate for the database.
An incomplete reservation or a missing or conflicting audit aborts installation.
Reconcile against authoritative history before retrying; do not manufacture a
receipt or reissue the action under a different key.

The application can reserve a key and finalize its outcome in one transaction.
Snapshot imports must insert the original decision and matching audit in the
same transaction. Keep the completeness constraint deferred until both rows
are written. Final decisions and audits cannot be changed, deleted or truncated.
V077 does not establish writer authority or replace domain-specific evidence.

`DurableCommands.lookup` checks the decision and audit together. A missing
key returns null. Inconsistent evidence or a PostgreSQL lock timeout raises
`CommandEvidenceUnavailable`; retain the original command and retry lookup
on the authoritative writer. Do not interpret a storage error as a rejection.

If only the command ID survived, use `DurableCommands.lookupReceipt` on the
authoritative local store, or the digest-free `TimerAuthority.lookupCommand`
for a migrated timer scope that includes commands. Bind the scope and actor
from trusted configuration and authentication. Authorize the whole command
scope before and after the read, including misses. This lookup proves the
original decision, not the arguments of a proposed retry or a remote effect.
Use the full digest on retry and the domain audit for operation details.

The command transaction discards speculative reservation writes on a key
collision before checking the winner's evidence. It flushes deferred checks
after writing the decision and audit and before verifying their final shape.
Decision callbacks must complete local writes in this transaction; neither
SQL savepoints nor a transaction rollback undo external effects.

For Outbox recovery, apply V078 after V017 and V077 on both sides of a
cutover. Keep V019 installed for history reads. V078 validates existing
bindings under a write-excluding lock, then requires the domain audit in the
same transaction as the decision. The digest covers namespace, tenant,
caller, operation ID, attempt count and reason, encoded as six JSON strings.
Conflicts for nonexistent operations still require this binding.

After a lost response, use `OutboxRecovery.lookup` on the current writer or
`OutboxAuthorityRead.lookupRecoveryAudit` on a pinned migration target.
The exact request returns the original decision; a different caller scope
or different arguments do not match. A missing or inconsistent domain audit
for a stored command raises `CommandEvidenceUnavailable` locally or yields
`Unknown` on the routed read. Replaying the command cannot repair that audit.

Outbox migration recomputes each recovery digest, including history created
before V078. Each APPLIED decision must identify an envelope in the same
scope and authorize exactly one additional attempt. The envelope may have
spent that attempt already. CONFLICT decisions grant no attempts.
Messages can precede their decisions on separate pages, so the importer
checks each arriving grant against the copied messages and the complete
manifest also checks the reverse direction. Reject a bad page without
advancing the batch receipt, cursor or manifest version. If evidence drifts
after verification, keep the target closed and repair the original data
before retrying activation under the same plan.

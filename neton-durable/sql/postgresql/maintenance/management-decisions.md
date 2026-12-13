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

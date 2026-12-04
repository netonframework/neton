# Restoring a PostgreSQL Outbox backup

A restored sender database does not prove which envelopes were already accepted by its peers.
Keep the restore target unreachable by workers. Convert a trusted PostgreSQL archive to SQL
without creating or reconnecting to a database, and execute that SQL and
`quarantine_restored_outbox.sql` in the same `psql --single-transaction -v ON_ERROR_STOP=1`
invocation against the offline target. Do not use the quarantine script on a live primary.

The script increments the writer generation, marks it not writable and prevents normal
writer changes. Both old and new worker generations must refuse claims. The application
role must not own the table, have DDL privileges, or be able to bypass its triggers.
If restore or quarantine fails, do not route application traffic to the target.

Reconcile unresolved envelopes against independent authenticated recipient receipts using
the original scope, message and invocation identities and request digest. A missing
receipt does not authorize replay. This profile intentionally offers no automatic
unlock or replay command. Quarantine does not isolate an old primary or protect a raw
clone made outside this restore procedure.

The integration entry point is `tools/ci/durable_outbox_backup.py <native-fixture>`.

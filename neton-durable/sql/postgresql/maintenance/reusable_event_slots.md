# Reusable event slots (V084, opt-in)

Use only on an independent PostgreSQL EVENT / NONE store with V026, V029, recovery history and V079. The schema accepts an empty V030 result plan table and blocks future plans. Keep mixed result, continuation, Saga and managed cutover stores on their existing profile. Never apply this migration as a blanket upgrade.

## Before changing the writer

1. Back up the database. Stop producers, dispatchers and retention. Drain leases and reconcile unknown outcomes. Remove all legacy writers from service. Reserve the next generation and a sole destination in the external authority.
2. Fence the authoritative writer by setting writable to false on the exact resource and generation, after checking the drain deadline is clear. Confirm one affected row. Keep other application writes stopped through the snapshot.
3. Install V079 if needed, then V084 with psql ON_ERROR_STOP enabled. The migration locks the tables and charges all old identities, including compacted ones. It preserves the original keys and receipts. A partial upgrade must remain offline.
4. On the authoritative, fenced source only, run `SELECT nd_event_seal();` and keep the result, resource and generation independently. Treat this like a release manifest. A digest stored only in the backup cannot prove freshness.

## Planned handoff or initial activation

For a move, export a full custom-format pg_dump from the sealed source. Verify the archive against its external checksum. Restore with pg_restore --single-transaction --exit-on-error into an isolated empty database with the same PostgreSQL major version. This preserves the hot slot assignment and every cold receipt. The bounded OutboxCopy protocol is deliberately refused. For in-place activation, keep the original fenced database.

With the old primary fenced, run the following from the schema directory on the sole reserved target. The destination must have the same resource ID and the next generation must be exactly one greater.

```sh
psql -X -d "$TARGET_DATABASE" -v target_database="$TARGET_DATABASE" \
  -v source_seal="$SOURCE_SEAL" -v resource="$RESOURCE" \
  -v next_generation="$NEXT_GENERATION" -f maintenance/activate_event_writer.sql
```

Only after success publish the new binding. The trigger checks the source seal again before activation. The digest covers Durable submissions, envelopes, writer and recovery history. Verify application data separately. A restored clone cannot provide external fencing. Never authorize two targets with one manifest. Exclude application roles from maintenance, direct schema changes and TRUNCATE.

For an arbitrary backup or lost primary, use the existing backup/prepare_outbox_restore.sql and backup/quarantine_restored_outbox.sql in the same restore transaction. Quarantine never reopens the writer. Reconcile against independent current evidence and complete logs before a new planned handoff. A stale seal, missing evidence or unknown primary requires staying offline. After the first retirement, do not downgrade to a pre-V084 writer.

## Operation

Run the existing OutboxRetention.run loop or call compactAcknowledged followed by retireAcknowledged. The latter limits groups per transaction and returns released target slots. Complete groups only. Audit references conservatively pin slots. Investigate them before capacity exhaustion. No history TTL is implied.

```sql
SELECT * FROM nd_event_capacity;
```

Use this aggregate for periodic diagnostics. identities counts permanent rows. active counts uncompressed payloads. occupied counts pending retirement and active slots together. retired rows remain searchable. available counts free slots. The latter two slot counts must total 4096. Monitor relation size, backup time and writer contention. Size the hot set for the entire retention interval and peak fan-out, including retries and delayed cleanup.

# Restoring a PostgreSQL Outbox backup

A restored sender database does not prove which envelopes were already accepted by its peers.
Keep the restore target unreachable by workers. Convert a trusted PostgreSQL archive to SQL
without creating or reconnecting to a database. Execute
`prepare_outbox_restore.sql`, the archive SQL, then `quarantine_restored_outbox.sql` in the same
`psql --single-transaction -v ON_ERROR_STOP=1 -v restored_database=DATABASE -v restored_resource=RESOURCE -v restored_generation=VALUE`
invocation against the offline target. Do not use the quarantine script on a live primary.
The script stops on errors, including a missing transaction, but the command-line
flag is still required to stop on errors in the archive SQL.

Keep the Inbox, Outbox and payload quarantine scripts alongside `check_restored_migration.sql`.
Run each script by filename (`psql -f`), not through stdin: the relative include checks batch
continuity, the final cursor and local cutover receipts before committing the restore.
These checks cannot detect a consistent but stale snapshot or authorize a writer.
Preparation rejects a competing restore or a conflicting writer-table lock immediately. Keep the
target offline, investigate the conflicting access, and restart from the archive;
do not retry the seal independently of the restore. The archive SQL itself may
acquire other locks before the quarantine step.

Reserve `VALUE` for `RESOURCE` and the offline target `DATABASE` from an authority
outside the backup. Pass all three values from that reservation independently of the
connection URI. Preparation rejects a name mismatch before applying the archive.
The resource must match the archive writer. The database name check does not
distinguish clusters with the same database name; independently verify the connection target.
The generation must be newer than every
previously issued generation for this resource, not just newer than the archive.
Record the reservation durably and never reuse it for another restore. The script
requires a value greater than both the existing target and the archive generation,
refuses an existing target bound to another resource, marks the writer not writable,
and prevents normal writer changes. Both old and new worker generations must refuse claims. The application
role must be a separate login that cannot assume the owner or maintenance role, alter
the table or trigger function, or bypass the trigger. The restore transaction is
all-or-nothing: a failed quarantine must roll back the restored data as well. If any
step fails, keep the target offline even if it still contains its prior contents.

An archive made from an already-quarantined database is also supported. The
restore transaction replaces its seal under the writer table lock, applies the
reserved generation, and preserves the previously recorded evidence.
This local generation is not proof that another database is fenced.

For V017 and later, include the management command, management audit and
Outbox recovery audit tables in the same archive. The restore checks each
recovery decision against its original scope, operation, attempts and reason,
including backups made before V077/V078. An applied decision must account
for exactly one extra attempt on the original operation. A conflict may
refer to an operation that never existed and grants no attempts. Missing
or inconsistent history aborts the restore before the generation changes.
The seal makes all three history tables read-only, including other command
scopes sharing those tables. It also freezes the original Outbox envelope,
attempt count and retry allowance. Use a dedicated offline restore target,
not a database serving live management commands.

For V030 and later, include `nd_result_plan`, `nd_result_target` and
`nd_remote_result` together. Each submission must have exactly one EVENT
or sender plan. The seal checks the ordered target digest, attached command
identities and CALLBACK payload binding, then freezes all three tables.
The EVENT reconciliation role needs `SELECT (operation_id)` on
`public.nd_result_plan` to exclude competing plans, not permission to
read the command bodies or write results. Without that proof the lookup
returns Unknown before contacting the peer. A restored sender plan remains
offline evidence, not permission to resend, poll or accept a late result.

For V079, restore the local submission slots together with the keys. The seal
checks the charging trigger, both foreign keys, all 4096 slots and the charged
operation set. It freezes even the free slots. Do not backfill or release slots
on a restored writer. Pre-V079 archives do not acquire a new pool on restore.

For a provisioned V055 continuation pool the seal checks the archived
submissions, parent envelopes and reserved child identities before advancing
the generation. A spent slot counts once only when the scoped key, operation
ID and digest agree. For an activated V056 target the immutable imported
claims and original capacity profile must still match; later local claims
are allowed. A mismatch aborts the entire restore. Investigate the archive
against independent records rather than increasing limits or dropping claims.
These checks establish internal consistency, not freshness or permission to send.

For an authorized operator, `RestoredOutboxReconciliation` can record handoff evidence
for an envelope still within its evidence retention window. Use the restored writer's
resource and generation, and query only the original, independently authenticated
recipient using the original scope, message and invocation identities and request
digest. The operation checks quarantine before querying the recipient and again before
recording evidence. Each local check holds a shared writer-table lock until its
transaction ends, so writer changes and trigger maintenance cannot interleave with
settlement. The seal must be enabled ALWAYS and cover all INSERT, UPDATE,
DELETE and TRUNCATE statements without a column restriction. A partial seal
cannot authorize lookup or settlement. Authorization is rechecked after loading the event, before the remote
lookup, and after acquiring the delivery row lock, before applying evidence.
The host must supply a fast, cancellable local authorization check;
do not call another Outbox operation or the network from the check. No database lock is
held during the HTTP lookup. A missing, mismatched
or expired receipt does not authorize replay.
This profile intentionally offers no automatic unlock or replay command. Quarantine does
not isolate an old primary or protect a raw clone made outside this restore procedure.
Authoritative cutover proof reads and control writes are also rejected on the
sealed database. A historic retirement or activation receipt remains inspectable
in the archive but cannot authorize another controller to continue a migration.
Updated payload janitors also reject batch and single-key deletion claims on a
database carrying an Inbox, Outbox, or payload restore seal. A snapshot can show a staged object as
unreferenced even though the original database later bound it. Keep old
janitors and their object-store credentials away from restored databases;
the database seal cannot stop an older process from sending an external DELETE.
Updated catalogs refuse upload admission on any of those seals. Old handles cannot
claim a managed PUT or direct grant, and the multipart broker cannot mutate
parts, complete an upload, or issue an explicit or scheduled abort. The seal
does not revoke credentials or outstanding grants held outside the database.
Old payload references and prepared read tokens are not authority either.
Updated catalogs reject new or prepared reads and reference changes on a
sealed database. Use the original authoritative catalog to recheck current
ownership before serving object contents.

## Restoring a payload catalog

For a database with an external payload catalog, including a standalone catalog
without Inbox or Outbox tables, use `prepare_payload_restore.sql`, the trusted archive
SQL, then `quarantine_restored_payload.sql` in the same
`psql --single-transaction -v ON_ERROR_STOP=1 -v restored_database=DATABASE`
invocation against an offline target. Apply the other restore profiles as well
when their resources are present; the payload seal does not seal other workers'
tables. Keep the target out of authority routing and do not grant the runtime
role ownership of the sealed relations. The snapshot remains readable for
reconciliation, but the sealed catalog cannot authorize object I/O, drain, or
migration. Workers must also be isolated at the object store: an already issued
direct grant is not revoked by a PostgreSQL seal.

## Integration tests

The Outbox integration entry point is `tools/ci/durable_outbox_backup.py <native-fixture>`.
Use a disposable PostgreSQL instance whose fixture administrator can create databases
and the temporary runtime login; the fixture drops both after the test.
The payload profile is also required by `tools/ci/run-durable-object-contracts.sh`,
which exercises the sealed catalog against disposable PostgreSQL and MinIO.

## Restoring an Inbox database

The sender seal above does not seal a receiver. To restore a PostgreSQL Inbox
database, use the same offline and trusted-archive procedure, but execute
`prepare_inbox_restore.sql`, the archive SQL, and `quarantine_restored_inbox.sql`
in one `psql --single-transaction -v ON_ERROR_STOP=1` invocation. Supply
`-v restored_database=DATABASE -v restored_generation=VALUE` from an independent
reservation and verify the connection target, including the cluster. The
generation must exceed previously issued recovery generations. Preparation
rejects conflicting restores and generations that would replace a newer
target seal; quarantine also checks the generation embedded in a sealed archive.
Databases containing both profiles require both preparation and seal steps in
that same transaction. Neither profile fences an independent primary.

The restored Inbox is not a receiver authority. Keep it out of normal routing
and retain the original authority for receipt and result reconciliation.
Updated committed and async Inbox APIs fail closed, including lookups for
known keys. The generic cutover API also rejects proof reads and control writes
on the sealed database, including successful receipt replays from the archive.
Pending Inbox and RESULT work cannot run or acknowledge; the
archive's original receipt and RESULT rows remain available for maintenance
inspection. For V057/V059 the same seal covers pool limits, membership,
receipt charges, transfer plans, scope rosters and transaction work markers.
Restore the complete pool together. Before commit the receiver seal checks every
RESULT envelope against its canonical Inbox identity and terminal payload. For
V044 bindings it also verifies the operation and deadline, requires a queue row
for each bound terminal, and counts pending reservations against both per-scope
limits (4096 retained and 256 outstanding), including unpooled scopes. It checks
V047 decision bindings, enrolled canonical receipts against live charges,
and V059 transfer limits and rosters. A verified standby or frozen source
must match its original charge snapshot. After activation the live set can
change; a V069 successor pins the new set at refreeze. Inconsistent evidence
aborts the entire restore, including the generation update. Keep the database
offline and retry with an intact archive; do not invent missing permits.
These local checks cannot establish freshness. Verify the archived manifest and charges
against independent evidence; neither an activation receipt nor a free slot
in the restored database authorizes dispatch or a new acceptance.
Older applications may still return stale reads; do not expose
them on a restored database. The database seal blocks writes to the internal
Inbox, cutover and RESULT tables even from old writers; use a non-owner
runtime role that cannot alter the schema, bypass triggers or assume the
maintenance role. It does not fence unrelated business tables, other
databases or old credentials. No automatic unlock or replay is provided.

Run `tools/ci/durable_inbox_backup.py <native-fixture>` against a disposable
PostgreSQL instance to verify the restore boundary.

## Restoring timers

Keep the target isolated and independently verify its cluster and database.
Include `prepare_timer_restore.sql` before the archive and
`quarantine_restored_timer.sql` after it in the same
`psql --single-transaction -v ON_ERROR_STOP=1 -v restored_database=DATABASE` invocation.
Use this pair in addition to the preparation and seal steps for any other
profiles in the archive. Timer preparation rejects a concurrent restore.
Restore the V006 management command and audit tables together with the timers.
The seal checks paired decisions, live owner generations and frozen retirement
snapshots before protecting these tables against further writes. Active targets
can advance after import, so their current rows are not a replacement for an
independently verified source retirement. Keep command readers offline too:
sealed history is not proof that a decision was the latest one.
A restored timer database is never a new timer authority. The seal preserves
historical owner, timer and migration rows for inspection but does not
authorize claims, migration or proof reads. Use a non-owner runtime role and
do not expose old proof readers, which do not recognize the marker. This
procedure cannot stop a timer transaction on the independent original primary.
There is no automatic unseal or replay.

Run `tools/ci/durable_timer_migration.py <native-fixture>` against disposable
PostgreSQL to verify restoration of both retired and activated timer archives.

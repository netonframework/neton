# Retiring a legacy payload writer

Use this procedure for the PostgreSQL payload catalog in the `public` schema when upgrading to V023. It is an explicit deployment step, not an application startup hook or part of the versioned DDL.

1. Stop old ingress, dequeueing and background cleanup. Use a dedicated non-owner legacy database role distinct from the new writer and the migration operator. Audit indirect mutation through functions, views and role switching before cutover; the procedure only fences direct privileges on the catalog and explicitly listed tables. Do not hand the new credentials to an old binary.
2. Against the intended database run `psql -X -v ON_ERROR_STOP=1 -v legacy_payload_role=OLD_ROLE -f fence_legacy_payload_role.sql` as the catalog owner. The transaction waits for existing catalog writes, then revokes the legacy role and checks remaining direct and column privileges. A failure (including a lock timeout or write permission inherited from `PUBLIC`) rolls back the fence. Keep the new writer stopped until this step is confirmed; rerunning the same operation is safe.
3. Drain or revoke the legacy object-store credentials and account for outstanding PUTs and DELETEs separately. PostgreSQL permissions cannot cancel external I/O or make an old process forget an already-authorized request.
4. Apply V023 in a committed migration transaction. Start only updated components using the new role. If the DDL fails after a successful fence, keep the old role fenced and retry the migration. Do not automatically re-grant privileges or roll back to a binary that ignores quarantine.

When the same legacy role writes owner records, include the complete inventory
in step 2, for example `-v 'legacy_payload_tables=["legacy_orders","order_lines"]'`.
Use unqualified names of distinct ordinary tables in `public` (at most 128);
inheritance and partitions are unsupported. The script locks these tables before
revoking any grants. Missing tables, remaining write grants or lock failure
abort the whole transaction. Without an inventory only the catalog is fenced.
Keep application DDL separate from that committed fence: rename or convert
the owner tables atomically with V023, preserving owner IDs and payload keys.

## Draining managed payload I/O

This V027 profile is opt-in and one-way. Use a dedicated managed-only tenant.
Stop legacy ingress, external upload grants and legacy delete workers before
enabling this profile. Enable `ioDrainEnabled` on every surviving catalog instance
for the tenant; clients without that option do not participate in the gate.

Start with a fixed drain ID and duration. An exact retry observes the original
deadline rather than extending it. New reader claims, renewals, uploads, staging,
collections, and catalog reference changes are refused. Use `db.transaction(catalog)`
with this managed catalog to enlist the gate before locking the application
owner. `attach` and `detach` reuse that proof under READ COMMITTED. A drain attempt
while that transaction is active fails without allocating a drain ID; retry the
original plan after the admitted transaction finishes. If admission is paused,
the business block does not run. If a reference change returns false, do not
commit business state that depends on it. Existing buffered
reads may deliver before the deadline, while previous PUTs may record their result
for cleanup; an unknown PUT keeps the drain from reporting quiescence. New sweep
passes cannot remove expired readers or move cleanup deadlines after the gate
closes. Once the deadline passes, the source stays closed even if later local
cleanup completes.

Quiescence covers live reader leases and tracked PUTs and DELETEs, not other
business writers or transport operations outside the catalog. A managed DELETE
claims `RETIRING` before I/O and records `DELETED` only after success. Another
worker cannot take the same claim, and a crash or uncertain failure leaves it
unsettled. Do not reset `RETIRING` based on object absence: first establish that
the previous DELETE cannot still execute using independent operational evidence.
The default, non-draining catalog retains its original same-key cleanup retries.
Do not use this status as a proof of migration authority or to open a target.

Treat `DurableStoragePaused` from drain start or source sealing as an
operational pause, not as a successful cutover or proof that an uncertain
transaction rolled back. Resolve capacity, then check or retry the original
drain ID, duration and activation plan. A committed drain keeps its original
deadline; nothing authorizes source reopening or target activation just
because the database was restarted.
The target uses the same pause classification for its local migration
transaction. Recheck the original target and verification manifest before
retrying activation. A missing response is not permission to switch targets.

Use `ExternalPayloadMigration.copyOrRecover` when submitting or retrying a
copy. It checks the original target for a matching committed receipt before
reading objects. Concurrent misses can create separate staged attempts;
only the first committed batch binds an object. A quarantined restore cannot
serve an authoritative receipt or start a copy through this entry point.
New attempts reserve target cleanup capacity before acquiring a source
read lease. A rejected source read releases only the internal, unclaimed
reservation; a process loss leaves it eligible for the ordinary janitor.
After PUT admission, preserve the existing unknown-outcome cleanup contract.

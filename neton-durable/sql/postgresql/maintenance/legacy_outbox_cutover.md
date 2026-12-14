# Legacy Outbox cutover (DC-13)

Legacy RETRYABLE delivery remains the default for existing listeners. A new
integration may use Durable separately, but the application must select **one**
publisher/consumer route per effect. Do not register both the old listener and a
Durable subscriber for the same effect. SYNC and BEST_EFFORT are unchanged.

This opt-in PostgreSQL procedure moves one explicitly selected subscription into
a fresh, dedicated Durable writer **in the same database**. It supports a single
plan and at most 128 normalized legacy entries. It is not a schema discovery
tool, a worker implementation, or a generic adapter for DomainEventStore. It
does not provide downgrade after the committed fence. Stop and reconcile rather
than restoring credentials or reopening the old route.

1. Apply normal Durable migrations, then apply
   `legacy_outbox_cutover.sql` once through the application's versioned
   migration process. Use a trusted operator and stop any process that could
   provision the target concurrently. Write the one plan and provision its
   `nd_outbox_writer` with the same resource and epoch, `writable=false`.
   Give the dedicated legacy role schema USAGE and only the needed source
   table permissions. No legacy credentials may own the tables, use a
   privileged role, or write the Durable target.
   When V030 is installed, the activation operator and the replacement
   publisher/reader need SELECT on `nd_result_plan.operation_id` to exclude
   competing sender plans. Do not grant this to the retired role. Imported
   events cannot belong to a fan-out group or double as a command plan;
   either mismatch rolls back activation. V030 itself is not required.
2. Point the chosen legacy store at the explicit `source_event` shape, or
   materialize the rows there after draining the actual application source.
   In the latter case the operator **must separately fence the actual legacy
   store**; the SQL only protects the named normalized relation. Map from
   authoritative identities, including the original remote message and
   invocation UUIDs, original submission key, listener, tenant, schema,
   deadlines and dedupe horizon. Do not synthesize missing external keys.
   Stage disputed records without inventing fields. The operator must verify
   that the preserved identifiers, complete envelope and fixed target are
   interpreted consistently by the peer. The SQL cannot probe peer retention.
3. Stop publishing to this legacy subscription and stop claiming. Drain or
   reconcile external work and revoke the legacy transport credential. This
   happens **outside** SQL; an evidence reference must identify the operational
   record, and is not proof of external revocation by itself. Keep publishing
   paused until activation. SQL only revokes direct relation privileges and
   prevents further direct mutations of the normalized source. Audit owned
   roles, other grants, SECURITY DEFINER functions, views and credentials
   separately before cutover. Keep the old binaries on old credentials.
4. As the trusted operator, in separate short READ COMMITTED transactions with
   an outer statement timeout, call `nd_legacy_outbox.freeze(plan_id, evidence)`,
   `copy_batch(plan_id)`, `verify(plan_id, digest)`, then
   `activate(plan_id, digest)`. A contended gate fails instead of waiting.
   Inspect `entry` before verification: only known, unattempted READY events
   with live deadlines and unique compatible identity are imported to Durable.
   Unknown, unmapped, conflicting, expired, attempted and terminal rows remain
   in read-only history with their original state, attempts and available
   receipt. This slice does not resolve or release quarantined rows.
5. The verified copy itself is not claimable. Activation commits the same
   message ID, invocation ID, submission key and pending data along with one
   activation receipt and the epoch increment. Configure the trusted publisher
   and dispatcher for that next epoch; never run a publisher that targets both
   stores. If a response is lost, retry the same plan and digest, or query
   `plan` by ID. If activation rolled back, the target is still closed and the
   source remains fenced. If a verified dispatch window expires before
   activation, the target stays closed for manual reconciliation.

Do not delete the old data, mapping, or terminal receipts as a rollback step.
Before the committed freeze, the old binary can still operate on its original
route. After freeze, this procedure only supports forward recovery of the
original plan. Normal deployments should keep the existing legacy route until
they can finish or explicitly reconcile the maintenance window.

After activation, replace only the retired RETRYABLE publisher for this listener.
Do not register the bridge alongside the old route or change SYNC/BEST_EFFORT.
Use a dedicated writer scope and reserve the `event-v1:` prefix for new events;
legacy rows using that prefix are quarantined. The application must persist and
reuse the same event ID, payload and deadlines across retries.

```kotlin
val events = LegacyEventBridge(db, scope, writer, planId, manifest, activationReceipt)
db.transaction(events) {
    events.enqueue(stableId, record, acceptUntil, executeUntil, retentionUntil)
}
val decision = events.lookup(stableId)
```

Bind the plan, digest and committed receipt from trusted deployment configuration.
Enlistment is not confirmation. On ambiguous commit, query by the same ID;
Unknown is not permission to publish under a different key. The activated plan
and mapping are sealed. In addition to normal Durable permissions, grant the
publisher only schema USAGE, SELECT on plan and entry, and EXECUTE on
nd_legacy_outbox.manifest(uuid). Keep maintenance functions and DML private.

For a bus with exactly one RETRYABLE listener, attach
`events.publisherStore { record -> ... }` with the application codec before
sealing the bus. Publish inside `db.transaction(events)`. Resolve a
`LegacyEventIdentity` from immutable business data, never a random ID, a
payload hash or the current time. The plan's event type must match the
fully qualified event type emitted by the bus. Other listeners or types
fail the transaction; there is no fallback to the retired table. The port
returns no claims and rejects legacy acknowledgements. Drain and revoke
old workers before activation and run the Durable relay instead.

On a mixed bus use `events.publisherStore(InvoiceCreated::class, "order-created",
mapOf("audit" to appendAudit)) { record -> ... }`. The exact Kotlin type is
bound to the activated wire type for the migrated listener only. The identity
resolver and retained appenders see original records. Each retained appender
must use the supplied transaction for its own idempotent local SQL, never an
independent connection or a remote side effect. Run its worker on its own
store, not this publisher port. Do not reuse the frozen migration source.
The binding snapshots the map and rejects overlap with the migrated listener.
Do not catch codec or listener errors inside the publishing transaction.

Focused acceptance:

```sh
python3 -Bu tools/ci/durable_legacy_outbox.py <durable-dc03.kexe>
```

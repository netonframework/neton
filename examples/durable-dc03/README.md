# Durable HTTP commit/receipt gate (DC-03)

Build and run from the framework root on macOS ARM64:

```sh
./gradlew :examples:durable-dc03:linkDebugExecutableMacosArm64
python3 tools/ci/durable_dc03.py examples/durable-dc03/build/bin/macosArm64/debugExecutable/durable-dc03.kexe
python3 tools/ci/durable_saga.py examples/durable-dc03/build/bin/macosArm64/debugExecutable/durable-dc03.kexe
```

Requires local PostgreSQL, psql/createdb/dropdb and a role allowed to create disposable databases.
Set PGUSER, PGPORT and PGPASSWORD as needed. The runner uses loopback and two fresh databases.
Sender and receiver are separate native Neton processes. The Python relay is a fault injector, not an ACK authority.

1. A sender is killed while its Outbox INSERT is blocked after the order INSERT (neither survives), then after
   the transaction commits (both survive). A restarted sender persists UNKNOWN before sending the stored envelope.
   The receiver commits its scoped Inbox receipt
   and ledger mutation together. An independent SQL connection verifies both before the relay drops the response.
2. Both services restart. A successful HTTP status with an unrelated invocation in the receipt cannot complete recovery.
3. The sender retries the original bytes, validates the matching receipt and persists HANDED_OFF. A subsequent scan is idle.
4. Concurrent delivery and a second subscriber check duplicate suppression and isolation of the receipt namespace.

The second script starts three real Neton services (checkout coordinator, stock and payment), each with its
own database. A fixed checkout workflow reserves stock, receives an asynchronous payment decline, then releases
stock in compensation. The stock effect and its result Outbox commit with the command Inbox; the coordinator's
state change and next command commit with the result Inbox. The driver separately dispatches persisted requests
and callbacks so it can select crash boundaries deterministically without depending on timer scheduling.

It verifies rollback of a failed release, loss of both the compensation command receipt and result receipt
after commit, and process restarts. Recovery scans persisted queues, resends identical command/result bytes
and gets the original receipts; stock is released once, the coordinator advances once per result, and delivering
a result does not enqueue another result. This is a fixed workflow, not the production Saga API: bounded retry,
worker fencing and the exhaustion audit use the reusable `neton-saga` store. The same script also checks that
an exhausted command stays pending with one audit after restart, and holds a real HTTP receipt while a second
coordinator takes over. After the lease is made expired in PostgreSQL, the second coordinator can write and
the old one cannot. If the final attempt expires, takeover instead records an audit without a new delivery.
The recovery case uses a separate operator credential, a versioned checkpoint,
and a concurrent repeated operation ID. After restart a lifecycle-owned worker
scans pending rows and drains the queues without manual dispatch. The example's
operator evidence is an attestation, not an independent reconciliation backend.
The scheduled checkout profile persists equal-jitter backoff and shares a database
lease limit across coordinator processes. It queries the participant's committed
outcome on an uncertain retry; a 404 is not proof that compensation can run again.
An additional checkout scenario retires a command in one coordinator database,
rejects activation on a different target identity, restarts both coordinators and
finishes through the selected target using an operation-matched outcome. The source
remains fenced. A second migration scenario drains a live lease, migrates the
checkout checkpoint and existing receipts, and compares audit history on both
databases. It drops the target HTTP activation acknowledgement after commit
and recovers the original activation from the target while the source is offline.
Workflow definition versioning, general external evidence providers and cleanup
remain outside this example.
Loopback credentials are not a production transport security configuration. No broker or release publication
is required.

## External Payload Integrity

Apply Durable PostgreSQL migration `V023__payload_quarantine.sql` before starting payload readers or collectors. Drain older payload workers before enabling quarantine; they do not recognize its marker. A read callback should report `PayloadIntegrityFailure` only for a definitive missing immutable object or verified digest mismatch. Timeouts and unknown storage responses are not proof of corruption.

Quarantine preserves the catalog key and existing references and blocks new reads, attachments and automatic collection. An object reappearing at the same key does not clear quarantine. This fixture deliberately provides no automatic unquarantine operation.

Apply `V024__payload_reader_sweep.sql` before enabling automatic cleanup on large catalogs. Each sweep removes at most its configured batch limit of expired reader rows independently of object collection. It never removes a live reference. Use a fresh token for each `prepareRead` acquisition and use `readPrepared` to query an uncertain acquisition rather than reissuing it.

Ordinary uploads and migration copies use the same per-tenant admission check. When admission is busy or the tenant has 100 unresolved, unreferenced catalog entries, the fixture returns 503 without creating another upload key. A deleted object with an unknown outstanding PUT continues to count until storage quiescence is proven. Detaching an existing live object can add cleanup work; admission does not evict references or claim a global resource limit.

External reader admission allows 16 live leases per object, 64 per tenant, and 256 across the PostgreSQL catalog. Apply `V025__payload_reader_catalog_budget.sql` to index the catalog-wide expiry check and drain older reader processes before relying on the shared limits. A busy catalog gate refuses new reads without issuing object-store I/O; a busy renewal fails closed. The gate is never held while streaming, calling storage, or releasing a reader.

## Outbox Retention

Apply V026 and update all Outbox readers and migration participants before running `OutboxRetention.compactAcknowledged`. Complete in-flight migrations with their original build before enabling compaction. A page without a compaction marker remains readable; a page with the marker requires an updated target. Compaction is explicit maintenance on the open writer, is bounded per call, and removes only the inline payload of expired, confirmed deliveries without conflicting evidence. The operation key, digest, receipt and audit remain, so this does not reclaim the submission-key budget. Unknown or disputed deliveries are not compacted.

To automate maintenance, launch `OutboxRetention.run` from an owned service scope and provide a failure observer. The worker pauses between bounded batches, does not write from standby/draining writers, and must be cancelled and joined before closing the database. The example leaves it disabled unless `DC03_OUTBOX_RETENTION_MILLIS` is set to a positive interval.

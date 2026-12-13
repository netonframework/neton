# Owner-bound direct payloads

## Reference transaction upgrade

All catalog reference writes now require `db.transaction(catalog)`, including
ordinary catalogs without I/O drain and installed migration targets. Replace
plain `db.transaction { ... }` at the **outermost** owner write. Enlist the
exact catalog instance, lock and authorize the business owner, then call
`attach` or `detach` for ordinary objects. Abort the owner write on refusal.
Nested calls on that instance join the transaction; do not switch catalogs,
use a child coroutine, or treat a nested return as a durable commit.
Multipart references instead require `db.transaction(broker)`.

If V027 is present, ordinary reference writers also honor the tenant's drain
before entering the owner block. This does not enable drain for other I/O:
all readers, uploaders and collectors still need the configured drain profile.

## Direct uploads

Before enabling this profile, apply V038, V040 and V042 in order and stop all
older catalog binaries for the dedicated tenant. V042 does not guess or backfill
an owner for existing handles; drain those handles with their original profile.
Do not use the owner-less API for new application-facing uploads.

The host authenticates the owner and tenant. Use `beginExternal(owner, ...)`
and issue a create-only capability only after `claimExternalUpload(owner, upload)`
commits successfully. A false or unknown result does not permit grant issuance.
The host controls capability issuance, revocation and drain for the exact
tenant, key and token. Pass only trusted storage-side evidence to the closure
verifier. Expiry, HEAD and DELETE are not evidence of closure.

Use `closeExternalUpload(owner, upload)` to record closure, then verify immutable
bytes before `stageExternal(owner, upload, digest)`. Enlist with
`db.transaction(catalog)` before locking the authenticated owner in the application.
Use `attachExternal` and `detachExternal` with the original owner and upload
handle; do not commit the associated application change if either returns false.
The catalog's readers and trusted janitor are unchanged. The owner-less APIs
cannot claim, close, stage, attach or detach an owner-bound upload.

## Abandoned direct probes

V082 is optional after V052 and V061. Do not grant application workers access
to the release function or audit table. An independent maintenance operator
must first isolate the old executor and establish that its exact probe and
any in-flight provider requests have drained. A restart, timeout, object
listing or missing response is not that evidence.

In a bounded READ COMMITTED transaction, use a maintenance role with the
underlying table privileges to call `nd_release_direct_probe` with the tenant,
object key, bound owner, lowercase SHA-256 hex of the canonical upload UUID
text, operation kind, probe UUID, deletion attempt UUID and independent
evidence ID. Supply SQL NULL for the deletion attempt for `DIRECT_CLOSE` and
`DIRECT_VERIFY`; for `VERSION_DELETE_PROOF` match the original V061 attempt.

True means the exact witness was removed and the audit inserted together.
On an unknown commit, read `nd_direct_probe_drain` by tenant, key and probe
UUID. False means no release, including on replay. Never infer closure,
verified bytes or a successful DELETE from release. The original broker
must still obtain those proofs. Restored archives cannot perform release.

For a separate maintenance loop, apply V083 after V082. The independent
operator inserts the same eight identifiers into `nd_direct_probe_attestation`
using columns `tenant, object_key, direct_owner, upload_digest, kind, token,
delete_attempt, evidence_id`. Leave the witness identity and time at their
database defaults. Only attest after checking the exact live probe: decisions
are append-only. Do not grant the loop INSERT on the attestation table.

Run `PayloadCatalog.releaseDrainedDirectProbes(limit)` outside a transaction
under the trusted V082 maintenance role with SELECT on the attestation table,
not as an application worker. Poll with a bounded batch (1–100). The count
is newly released probes, not collected objects. An attestation without a
V082 receipt is not proof of release. Keep both records; after restart retry
the same batch without issuing new provider mutations.

This profile does not implement a provider's capability issuance/revocation
adapter or claim support for copying live direct uploads between stores.

Install V043 after V027 and V042 before allowing managed-drain and external
catalog roles to access the same database. A tenant cannot start managed drain
with unfinished direct or multipart records, even if their deadlines expired.
While a managed drain is established, no external reservation can enter that
tenant. Retire existing profiles explicitly; this fence is not an external
payload migration or a storage-side closure proof.

## Exact provider versions

Apply V058 after V052 to opt in to exact-version staging in a closed-external
catalog. Capture the concrete version ID from the trusted, original write
receipt. If the receipt is unknown, do not substitute a HEAD or latest-key GET.
After proving closure, `stageExternalVersion` verifies the exact version and
stores the version and digest in one staging commit. An S3 deployment can use
`VersionedStorageOperator` and must have versioning enabled. Keep the pinned
version retained until catalog collection; a version ID does not prevent an
administrator or provider lifecycle policy from deleting it.

Use `readVersion` for owner-authorized reads and verify the digest within the
lease. `collectVersion` and `cleanupVersions` must remove and verify absence of
the exact pinned version. A key-only delete in a versioned bucket can merely
create a delete marker and is not collection proof. Legacy read and collection
entry points refuse pinned rows. Neither the catalog nor exact-version cleanup
automatically owns other versions of the same key. An interrupted collection
remains fenced under the closed-external procedure; do not start a key-only
delete to recover it. To opt into V061 recovery for new deletion attempts, see
[Recovering exact-version deletion](payload-version-delete.md). V058 itself
does not enable versioned multipart staging or cross-store migration of pinned versions.

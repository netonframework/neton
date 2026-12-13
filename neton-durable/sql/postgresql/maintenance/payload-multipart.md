# Brokered external multipart payloads

Apply V038, V040 and V041 before using this profile. Use a dedicated tenant, a private,
unversioned MinIO bucket with no lifecycle or other writers, and a borrowed HTTP
client and network path that do not replay mutations or follow redirects. Stop
older catalog workers for that tenant before enabling the broker. Keep the
endpoint/bucket mapping stable until its rows and objects have been retired.
Do not wire legacy presigning, upload grants, deletion, or migration drain into
this profile.

Create the broker with `PayloadCatalog.multipart` and the S3 operator's
`S3MultipartStorage` interface. Authenticate the owner and authorize the tenant
in the application before passing the owner to the broker. Return only the
catalog key/token to the client, not credentials, signed URLs, or the MinIO
upload ID. Parts go through the broker (up to four 8 MiB parts). Completion
requires the latest persisted ETag for each selected part and at least 5 MiB
for every selected part except the last. Invalid manifests leave the upload
open without calling MinIO. Stop old writers before applying V041. It does
not reconstruct receipts for existing OPEN uploads: re-upload the selected
parts through the updated broker before expiry, or abort the upload. Never
re-upload parts for an unresolved operation. Stage the completed object with
the expected SHA-256. Call
`attach` and `detach` on the broker inside `db.transaction(broker)`, after
locking the authenticated owner record. Both require the original upload handle
and storage namespace. Do not commit the owner change if either returns false.
Reads still use the catalog; its generic reference methods cannot attach or
detach brokered objects.

Launch `runCleanup` in a trusted, host-owned coroutine for each broker tenant
and namespace, including after restart. Cancel and join it before closing its
database or storage. Custom schedulers can call `abortExpiredBatch` and
`cleanupBatch` directly. Do not expose these methods to upload clients.
The hosted loop runs phases sequentially. A failed phase backs off independently
up to 60 seconds, so repeated lookup failures do not delay every other phase
by the same backoff. Restart resets scheduling delays, not the durable claims:
an uncertain Abort still needs proof, not another Abort.
The abort pass claims expired `OPEN` sessions with
no unresolved mutations, one at a time, then sends MinIO Abort for the recorded
upload ID. It does not need the original owner or broker process to return.
Expiry only authorizes this attempt; it does not close the session or shorten
retention. The separate collection pass respects retention and active references
and readers. A positively acknowledged completion or abort
allows eventual collection because earlier operations have settled and the
broker cannot admit another mutation. An ambiguous create, part, complete, or
abort, including process loss after an abort claim but before a durable receipt,
can keep a slot occupied. A failed abort pass reports the error without skipping
unrelated collection; later passes process other eligible rows, not that claim.
Investigate those rows out of band; never reset a pending step or synthesize a
receipt from elapsed time, HEAD, missing upload IDs, listings, or object DELETE.
This profile does not provide an operator repair or a direct-upload grant.

PostgreSQL disk exhaustion surfaces as `DurableStoragePaused(DISK_FULL)`.
If reservation or operation admission cannot commit, the broker does not send
the corresponding MinIO request. If disk exhaustion prevents recording a
MinIO receipt, the previous operation claim remains unresolved. Freeing disk
space or restarting the broker does not authorize replay, abort, or collection
of that unresolved upload.

Run the disposable integration test with
`python3 tools/ci/durable_payload_multipart.py` (local PostgreSQL, MinIO and AWS
CLI required). It also kills a broker process after a MinIO abort reply and
verifies that the replacement reclaims an expired `OPEN` session without
replaying the unresolved `ABORTING` session.

## Versioned completion recovery

For a dedicated MinIO bucket with versioning enabled, install V060 after V058
and provision `PayloadCatalog.closedExternalDrain(...).versionedMultipart(...)`.
Stop older catalog workers for the tenant. Allow only this trusted broker to
initiate and complete uploads or write the broker's reserved nonce metadata.
Do not share the bucket with a copier that can reproduce that metadata or with
an independent lifecycle rule that can remove a referenced version.

The broker persists a random nonce before initiation and pins the ordered part
manifest before sending Complete once. Until it has the exact provider receipt,
the row remains `COMPLETING`. `recoverCompletion` and the hosted `runCleanup`
can settle it only when one bounded, complete authenticated scan finds exactly
one version of that key with the original nonce. No match, ambiguity, or an
incomplete scan is not abort or deletion evidence. Never retry Complete or
use the latest object as a substitute for the original receipt.

Stage verifies the pinned version's SHA-256 before publishing a reference. Pass
the original owner and handle to `verifiedVersion`, then use the catalog's
owner-fenced `readVersion`. Collection removes and proves
absence of the exact version; an aborted upload without a version does not issue
a key-only DELETE. For optional V061 recovery of an exact DELETE, see
[Recovering exact-version deletion](payload-version-delete.md).

## Recovering an unresolved initiation or abort

Apply V065 and create the versioned broker with
`PayloadCatalog.recoverableMultipartLifecycle` to opt in for new reservations.
Supply an independent `PayloadMultipartQuiescenceVerifier`. It must prove that
the original executor and request can no longer produce a provider effect for
the exact tenant, store, key, nonce, operation and, for Abort, upload ID.
Lease expiry, elapsed time and process restart alone are not proof. Keep the
private bucket and catalog-generated keys exclusive to this broker.

After attestation, initiation recovery adopts one upload ID from a complete
authenticated exact-key scan. Multiple IDs or incomplete evidence leave the
row unresolved. A complete empty scan closes the reservation without creating
an upload ID. Abort recovery requires a provider-confirmed absence for the exact
upload ID on the existing ABORTING fence; a bare 404 does not count. The broker
commits the evidence, state transition and probe removal together and never
replays Create or Abort. Without V068 an unresolved part remains fail-closed.

For a crash during lifecycle proof collection, optionally install V080 after
V065. Keep application workers off the attestation table and release function.
An independent operator must isolate the old executor and verify its requests
have drained. Record the exact tenant, key, store, nonce, probe kind, token and
external evidence ID in `nd_multipart_probe_drain`. Never derive this evidence
from age or a restart. In a bounded READ COMMITTED maintenance transaction call
`nd_release_multipart_probe(tenant, object_key, token)` as a maintenance role
with the underlying table privileges. False means no witness was removed.
Retain the immutable local audit with the source catalog. A successful release
only permits a fresh lookup; it cannot certify the mutation or bypass MinIO.

Apply V081 after V080 to use that same procedure for a versioned multipart
completion lookup, stage verification, expired Part proof (V068), or exact
version deletion proof (V061). Match the original probe kind and token, not
just the upload ID. Direct uploads are not eligible. A failed attestation or
missing independent proof must leave the witness in place.

The object contract suite runs `tools/ci/durable_multipart_lifecycle.py`
against real Neton HTTP, PostgreSQL and MinIO.

## Disposing of an expired unresolved part

Apply V068 and opt in for new reservations with
`PayloadCatalog.recoverableMultipartParts`. Keep the V065 verifier configured,
and supply a separate `PayloadMultipartPartQuiescenceVerifier`. It must attest
the exact part attempt ID, part number, tenant, key, nonce, store and upload ID.
Expiry or assuming a killed client stopped the provider is not evidence.

After expiry and independent proof, the janitor persists the proof and claims
Abort in one transaction. It discards the whole upload rather than synthesizing
a part receipt or overwriting an uncertain part. A late response from the old
attempt cannot reopen the upload. If Abort loses its response, V065 may reconcile
the original upload ID after independently verifying Abort quiescence. Old
reservations without a part attempt are not eligible for this procedure.

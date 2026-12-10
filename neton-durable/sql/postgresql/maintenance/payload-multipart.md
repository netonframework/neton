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

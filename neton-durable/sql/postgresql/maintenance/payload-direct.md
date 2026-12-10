# Owner-bound direct payloads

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

This profile does not implement a provider's capability issuance/revocation
adapter or claim support for copying live direct uploads between stores.

Install V043 after V027 and V042 before allowing managed-drain and external
catalog roles to access the same database. A tenant cannot start managed drain
with unfinished direct or multipart records, even if their deadlines expired.
While a managed drain is established, no external reservation can enter that
tenant. Retire existing profiles explicitly; this fence is not an external
payload migration or a storage-side closure proof.

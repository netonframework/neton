# Brokered external multipart payloads

Apply V038 and V040 before using this profile. Use a dedicated tenant, a private,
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
upload ID. Parts go through the broker (up to four 8 MiB parts). Use the
returned ETags when completing, then stage with the expected SHA-256. Call
`attach` on the broker in the same transaction as the locked owner record
update; a failed attach must not commit the owner change. Reads and detaches
continue to use the catalog.

Use the broker's namespace-scoped collector. An expired open session still
needs an authorized abort. A positively acknowledged completion or abort
allows eventual collection because earlier operations have settled and the
broker cannot admit another mutation. An ambiguous create, part, complete, or
abort, including an unknown settlement commit, can keep a slot occupied.
Investigate those rows out of band; never reset a pending step or synthesize a
receipt from elapsed time, HEAD, missing upload IDs, listings, or object DELETE.
This profile does not provide an operator repair or a direct-upload grant.

Run the disposable integration test with
`python3 tools/ci/durable_payload_multipart.py` (local PostgreSQL, MinIO and AWS
CLI required).

# Recovering exact-version deletion

Apply V061 after V060. For V058 direct uploads, use `recoverableVersionCollection`
with a trusted, immutable storage ID for the catalog's original bucket. For
versioned multipart uploads, use the `versionedMultipart` overload that receives
the collection storage and quiescence verifier. Its collection namespace must
match the multipart upload namespace. Stop older janitors for the tenant before
switching profiles.

Before sending a single exact DELETE, the catalog commits `RETIRING` and the
original attempt ID, key, storage ID, and version. The host's `deleteOnce`
adapter must not retry or follow redirects. If the result is lost, use `recover`
or the bounded `reconcile` pass, or run the versioned multipart broker's
`runCleanup`. These paths never send another DELETE. Do not adopt old retiring
rows that predate the durable attempt record.

The quiescence verifier must independently prove that this attempt's original
executor cannot send, continue or finish the request. Process death, lease
expiry, and elapsed time are not sufficient. A positive transport/provider
completion record or verified executor and request drain can provide such
evidence. Once quiescent, use the original storage adapter's signed exact-version
absence probe. Only `CONFIRMED_ABSENT` from `probeVersionAbsence` qualifies;
present, ambiguous 404, missing bucket, delete marker, and timeout do not.

The app must keep unresolved attempts fenced and surface them operationally.
A crash during the proof itself can leave an I/O witness for explicit maintenance;
never delete that witness merely because its original worker stopped. The final
tombstone and settlement timestamp commit together. The old version cannot be
substituted by a newer version at the same key, even when the bytes match.

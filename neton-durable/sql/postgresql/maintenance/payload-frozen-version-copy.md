# Freeze-before-copy for exact object versions

Install V062 with the closed external source catalog and V058/V060. The target
requires the V062 digest contract and the V063 target tables in addition to the
existing owner-handoff and closed-external binding migrations. Use independent
primary databases and separate, trusted source and target object namespaces.
Use a maintenance role for this protocol. Do not grant app writers access to
its proof tables or maintenance functions.

Provision a single `FrozenVersionScope` and the target's `profileDigest()`.
Call `pinSource` before exposing retirement operations. On the source, start a
`CLOSED_EXTERNAL` drain for the original migration ID, resolve outstanding I/O
and independently fence the original store writers and deletes. Publish the
immutable source inventory while the source controller is still current and
`FROZEN`, not after retirement. The storage isolation verifier must keep the
fence in effect throughout copy and handoff. A drain status alone is not proof
of storage isolation.

Pin the published inventory at the deployment-pinned target. Copy each planned
key with `copyOrRecover`, using the same batch identity on retry. Source reads
are bounded, exact-version maintenance GETs; they do not reopen ordinary
readers. Use a create-only target writer and verify the bounded target bytes
before recording the batch. Do not retry an ambiguous PUT for the same attempt
key. Ownership links and checkpoints are target transaction facts, not facts
from object-store responses.

`verifyAndSeal` requires every frozen entry exactly once and closes the target
copy phase. Retire only against that authenticated, committed readiness proof.
Activate the pinned target against the exact source retirement and readiness;
the target application installs its owner links in the same transaction that
opens the target. Recover a lost response at the same target. Keep the source
inactive and look up the original batch and slot through the activated owner
route, never through a latest-source-key fallback.

This profile supports 1 to 100 fully versioned live external entries, including
owner-bound direct and verified broker multipart objects, up to 1 MiB per copy.
It is not the older unversioned V053/V054 path, a mixed managed/versioned catalog
transfer, or a new member of a Saga activation group.

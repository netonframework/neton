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
It is not the older unversioned V053/V054 path. The mixed profile below is a
separate opt-in; existing reservations keep their original digest and scope.

## Grouped Versioned Targets

Apply V064 to opt in when provisioning the frozen-version target. Persist the
immutable roster digest before copying; a standalone target is not implicitly
converted. `sealGrouped` reports the local checkpoint without publishing
retirement readiness. `pinGrouped` accepts only the exact sealed member and
original roster. Publish `groupedReady` only against its committed group digest.

`activateGrouped` requires the original frozen-version retirement proof and the
`MultiResourceMigration` barrier for the same group. Before any first activation,
every group source must be retired. Each target opens in its own database
transaction. A dependent Saga can open only after checking both committed
dependency activations. This is not a cross-database atomic open. Retry at the
original target with the same member and group; an already committed activation
does not need to acquire peer evidence again.

## Mixed Immutable Inventory

Install V066 at source and target, and V067 at the target. The mixed source
also needs V051 owner handoff and V061 delete recovery facts before provisioning.
Set
`FrozenVersionScope.managedStore` to the deployment-pinned identity of the
source namespace for managed objects. Reserve the target with this scope's
`profileDigest()` and the same `frozen_version_mixed_managed_store`. Do not
change an existing reservation into this profile.

The source seal covers the entire non-final catalog inventory. Managed objects
must have one live owner and a settled, verified digest; they do not acquire
an invented provider version. Their dedicated namespace must prevent
overwrites and deletes, and the independent verifier must attest the same
fence for managed keys and pinned external versions before publication.
Decline the move if the complete inventory cannot be proved.

Configure a bounded read-only source reader for the exact managed namespace.
External entries still use the original provider version, never that reader
or the latest key. The ordinary batch and owner transaction bind both entry
kinds to the same manifest. A lost reply uses the original batch receipt,
without reading or staging another object.

## Moving a Grouped Target Again

Install V073 and V074 on the intermediate database before preparing a
successor. Keep the inbound activation, batch bindings and group receipts.
Use `prepareSuccessor` with the completed group and the original activation,
then drain the tenant and fence its old storage credentials before publication.
Resume an interrupted operation with that same plan and activation, not a
fresh reservation. The new inventory is over the managed copies, not the
original provider versions.

V074 permits omission only for a matching final `DELETED` tombstone with
settled upload, original digest and bound owner, no pending handoff, integrity
fault, remaining reference or active reader. Retain these rows for lineage;
neither a missing key nor a detached owner proves collection. The original
batch remains auditable on the intermediate database and is not copied as a
live batch. V066 still requires at least one eligible live entry.

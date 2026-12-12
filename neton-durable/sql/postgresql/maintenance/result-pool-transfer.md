# PostgreSQL RESULT pool transfer

Apply V059 on both primary databases after V057 and the Inbox cutover
migrations. Use `ResultPoolMigration` with a separate maintenance role; do not
grant application writers access to migration metadata or work markers. This
protocol transfers one explicitly enrolled RESULT pool, not business tables or
sender databases. The original sender operation and wire remain authoritative.

Reserve the empty target with a stable offer ID, target incarnation, exact
capacity and complete scope roster, including scopes with no messages. Use an
authenticated control channel to read that offer during source freeze. Stop
retrying with new offers: an unknown outcome requires recovery of the original
offer or plan. A busy scope or active RESULT lease keeps the entire source open;
retry the same offer after it drains.

Copy the frozen pages in cursor order through the bound standby plan. A retry
uses the same batch ID and page digest. Verify the aggregate manifest, then
retire the source against the authenticated target reservation. Activate only
against authenticated source retirement. One target transaction installs the
original capacity, all members and receipt-keyed charges, opens all Inbox
fences and commits the activation receipt. Recover a lost activation response
with `activation` or the same `activate` request on the original target.

Use `ResultPoolMigration.retire` with a trusted lookup of the target's
`ResultPoolMigration.reservation`, not a plan-only `MigrationBatches.retire`.
The standby takes the exclusive migration gate, checks the current verified
version and recomputes each scope manifest and required charge set. The source
then rechecks the frozen roster, limits, manifests and actual charges under
its own gate before recording retirement. No network call holds either gate.
A busy gate, stale verification or changed snapshot is not authorization to
retire. Keep both writers closed, investigate the discrepancy and retry the
original plan. If the retirement response was lost, the original receipt can
still be read after activation without requesting a new standby reservation.
This preflight does not replace the target's activation checks.

For a coordinated move, include the entire pool as one group member with
the final manifest version and source snapshot digest. Pin the complete
group digest before `bindGroupedTarget` and pass it unchanged to `copy`,
`verify`, `reservation` and `activation`. Use `activateGrouped` with a lazy
`MultiResourceMigration.authorize` callback reading all pinned source
retirements. Missing evidence blocks opening. A committed retry reads local
evidence before contacting peers. Never retry as a standalone move. Keep the
Saga coordinator closed until every member has supplied its activation receipt.

For a mixed payload, event Outbox and RESULT pool move, assign the same Saga
migration ID before freezing any member. Pin all three plans in the payload
roster before sealing. Once the three final manifest versions and digests are
known, compare the group digest on each target before retiring any source.
Pin each source's authenticated retirement reader independently. A partial
activation is not a rollback point: resume the original group, never a
smaller roster. Exercise this path with `durable_result_pool_group.py
<native-fixture> --mixed` against isolated PostgreSQL and MinIO instances.

Keep the source retired. Confirmed RESULT history and invocation aliases do
not consume a slot; a canonical RECEIVED row or outstanding RESULT retains its original
permit. The target resumes that original wire, not a recreated delivery.
Use the plan's `inbox(scope)` with `InboxAuthorityRead` for original receipt
queries. Partial moves and promotion of a quarantined backup are not supported.

### Moving an activated standalone pool again

Apply V069 after V059 on the intermediate primary. Retain the original
activation receipt outside the database. On that same target controller call
`val outbound = target.successor(receipt)`. Use `outbound.sourceResource` as
the next source ID and the inbound target epoch as the source epoch. Provision
a fresh empty target with a different incarnation, higher epoch, new offer and
the exact current roster and limit. Freeze with `outbound` and follow the
normal copy, retirement and activation protocol. After interruption reconstruct
`outbound` using the same receipt and reuse the same offer.

The intermediate database retains the inbound activation and immutable
outbound snapshot. Once frozen it is no longer a read or write authority.
Use the new plan for routed reads. A grouped inbound activation alone cannot
prove that every dependency opened; it is not eligible for standalone refreeze.

If the pool carries RESULT recovery decisions, install V047 on every target
before copying. Construct `InboxAuthorityRead` from the latest plan's
`inbox(scope)`, verified version and trusted retirement reader. Call
`lookupResultAudit` with the original receipt ID and a scope-specific audit
authorization check. Never fall back to an earlier activation or a restored
archive. The decision does not reserve another slot or require a resend.

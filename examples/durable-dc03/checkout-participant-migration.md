# Checkout participant handoff

This is the example's application-owned snapshot for **one Saga and one participant role**. A stock move preserves the reservation and release count; a payment move preserves the merchant decision. Both preserve the original committed Inbox receipts and result Outbox rows, including their receipt and attempted fields. The coordinator checkpoint and the other participant are unaffected. Resource names are deployment-pinned database incarnations, not user-supplied URLs.

## Integration

1. On both participant databases apply `sql/checkout_participant_move.sql` after `sql/saga.sql` and committed Inbox V009. The checkout connection must use PostgreSQL `READ COMMITTED`. The database role consuming business requests must not have DDL privileges, permission to truncate these relations, or direct write access to the plan ledger. Restrict the migration functions and ledger to the trusted control plane before sharing a database between roles; this example script uses the fixture owner for both.
2. Instantiate `CheckoutParticipantMigration` with the configured role and database incarnation. Persist the same `CheckoutParticipantPlan` in the controller's plan inventory before doing external work. Reserve the standby **before** it accepts any participant traffic. The default lifecycle for a Saga with no row remains unchanged, so an unreserved target must not be published.
3. Retire the source using the original plan and expose `retirement(plan)` only on the authenticated control path. The exclusive fence waits for admitted writes. The original committed receipt and frozen snapshot are rediscoverable on the old database. The proof digest binds the checkpoint but is not authentication. Do not accept the proof from caller-supplied data, arbitrary URLs, or an untrusted replica.
4. If grouped, wait for all planned resources to retire before calling `activate`. Call `activate(plan, readCommittedSource)` against the configured target. The target checks its own committed activation receipt before the source callback runs. A valid new activation needs authenticated source evidence; a missing proof leaves the standby unopened. After a lost response, the original plan returns the same target receipt even with the source offline. A mismatched plan, role or version is rejected locally. This slice cannot enforce a group barrier on its own.
5. Publish the target as the sole authority for `receive`, `outcome`, and dispatch after committed activation. Stop routing outcome lookups and background dispatch to the old writer. The database rejects old writes, but cannot prevent a source worker that already loaded an envelope from sending it. The original message identity is preserved for receiver deduplication; transport is not exactly once. Do not route a failed write or unknown outcome back to the source.

The fixture HTTP registration, called on the `RequestEngine` inside the stock or payment setup, is:

```kotlin
checkoutParticipantMigrationRoutes(
    db, checkNotNull(client), role, localIncarnation,
    CheckoutParticipantPeer(peerIncarnation, peerOrigin, outboundPeerAuthorization),
    operatorAuthorization,
)
```

Pin both incarnations, the peer origin and its operator credential in deployment configuration. Use distinct business and operator credentials. HTTPS or explicit loopback HTTP is accepted; do not use a client that follows redirects. The routes are `POST /saga/participant-migration/{reserve,reserved,retire,retirement,activate}` with the same `CheckoutParticipantPlan` JSON. Only the operator credential can access them. The source calls the configured target's `reserved` route before the first retirement; target reservation is durable, immutable and matched against the whole plan. The target calls the configured source's `retirement` route only if the matching activation receipt is absent locally. There is no URL, credential, or external proof field in the request contract. A non-200 control result is not proof that a state transition rolled back.

`python3 -Bu tools/ci/checkout_participant_move.py` provisions independent disposable PostgreSQL databases through the existing fixture helper. It checks retirement against an in-flight write, blocks writes to standby and retired scopes, kills the activation backend before commit, verifies replay after a committed activation and compares the original keys, receipts and effects. This is SQL integration evidence; it does not start Neton or verify the HTTP routing switch.

## Grouped forward Checkout

Both coordinator deployments use the same `DC03_SAGA_GROUP_PEERS` manifest: `coordinatorSource`,
`coordinatorTarget`, and `stockSource`, `stockTarget`, `paymentSource`, `paymentTarget` peers
(each with its own incarnation and pinned HTTP origin). Set `DC03_SAGA_GROUP_TOKEN` on all
members, distinct from both the business and operator credentials. Grouped participant targets set
`DC03_SAGA_GROUP_STANDBY=1`; they do not accept any business writes until that Saga is activated.
The participant control endpoints use the group credential, not the ordinary operator credential.
Keep the group credential with the coordinator and its configured participant control services.

The coordinator freezes its checkpoint and pins this manifest in a v3 snapshot. Activation verifies
the original manifest before touching a participant. Both source participants must produce committed
retirement receipts before either target opens. The coordinator opens last and routes business calls
to the target peers. Local transactions may commit at different times; an interrupted pass resumes
the same plan and cannot reopen a source. A migration-only coordinator target cannot create a new
Saga or claim a missing start key; imported keys still return the original receipt.

An already started external call can finish arriving after its source was fenced. SQL commits and
new work are fenced, and the original Inbox identity deduplicates a late envelope; the transport
does not guarantee exactly-once delivery. Only the fixed Checkout profiles are covered here.
Do not mix independent timer-scope migration with a Checkout group on the same timer scope.
Finish any v2 snapshot already in flight with the original build.

`python3 -Bu tools/ci/saga_forward_cutover.py <fixture-binary>` exercises the group over real
Neton HTTP with six independent PostgreSQL databases.

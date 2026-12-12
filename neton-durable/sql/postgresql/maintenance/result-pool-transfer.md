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

Keep the source retired. Confirmed RESULT history and invocation aliases do
not consume a slot; a canonical RECEIVED row or outstanding RESULT retains its original
permit. The target resumes that original wire, not a recreated delivery.
Use the plan's `inbox(scope)` with `InboxAuthorityRead` for original receipt
queries. This protocol does not support partial pool moves, rehoming the same
already activated pool a second time, or promotion of a quarantined backup.

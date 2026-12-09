# Durable transaction and authority checks

Run `bash neton-durable/tests/transaction-authority/run.sh` from the repository root.
The runner needs PostgreSQL tools (`initdb`, `pg_ctl`, `createdb`, `psql`), Python 3
and the native Gradle toolchain. It starts and removes its own loopback PostgreSQL
cluster; it never uses the shared Durable HTTP fixture.

- The maintenance check exercises exact context and transaction boundaries, stale
  writer rejection, drain, and atomic rollback of lease revocation and writer freeze.
- The audit check uses separate source and target databases. It writes real recovery
  decisions, freezes and copies the Outbox, retires the source and activates the target.
  It verifies the original applied and conflict receipts, scope and actor isolation,
  reauthorization, and an unknown result when proof, the writer or audit is unavailable.

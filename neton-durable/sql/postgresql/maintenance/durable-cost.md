# DC-45 local diagnostics

Run as a non-root user with Python 3.11+, PostgreSQL 16 server and client
binaries on PATH, pg_stat_statements installed, MinIO and the AWS CLI:

```sh
python3 -B tools/ci/durable_cost.py examples/durable-dc03/build/bin/linuxX64/debugExecutable/durable-dc03.kexe
```

The runner creates a temporary cluster and a new database for each profile.
It never resets a shared server's statistics. Each profile runs 128 HTTP
requests at concurrency 16. The no-schema control uses the same binary with
no Durable tables, not a build without the module. The installed profiles
start with one submission. Plain business writes must touch no Durable SQL.
Status, single enqueue, eight enqueues and eight nested JOINs must each
observe one writer control statement per transaction and no reader SQL.
The runner matches every returned operation ID to its original key. The
denied write and same-key retry are outside the timing window.

SQL calls and WAL bytes are top-level statement deltas, not network trips
or physical disk writes. Gate execution time is cumulative across concurrent
sessions and includes waits; it does not prove shared locking. A separate
database samples client connections, transactions and lock waiters at
roughly 5 ms intervals. These are observed peaks, not pool checkout counts;
lockWaitSamples sums waiting sessions across observations, not milliseconds.
The client reports nearest-rank p99 and completed requests per wall second.
The opt-in fixture sampler separately reports the peak sqlx4k pool size and
busy count (size minus idle, rejecting unstable samples). The largest
sampled pg_locks.waitstart age is a lower bound, not total wait time.
A separate blocked status request verifies the wait probe outside timing.

After timing, a separate loopback observer counts client bursts followed
by server data on each PostgreSQL connection, excluding startup through
the first ReadyForQuery. It checks those turns against completed protocol
cycles (ReadyForQuery) for this synchronous driver. It does not count TCP
packets, inspect SQL text or log frame bodies. This check is not suitable
for pipelining or TLS; it runs only on the disposable local cluster.

`serialTurnAndReadyCounts` contains four pairs after warmup. Plain writes
must match the no-schema control; nested JOIN must match the equivalent
eight-event batch. The separate 32-request, concurrency-16 observations
include statement preparation on new connections and report the number
of new sessions. They do not feed the latency or throughput measurements.

## Optional V079 shared EVENT admission

With writers stopped, apply V079 to the keyed Outbox database using a
maintenance connection and the application schema search path. It takes
NOWAIT locks and backfills all keys, including compacted identities. On
contention or overflow roll back; do not delete keys to make it fit.
The trigger runs as the writer: grant writers and importers SELECT and
UPDATE(operation_id) on nd_submission_slot. Include this table, both
foreign keys and the trigger in full backups. Do not truncate it, restore
it separately or admit writers until constraints and authority are verified.
Logical imports charge destination slots, never copy physical slot numbers.

Plain EVENT transactions can then share the writer fence. Legacy writers,
V055 reservations and mixed command/fan-out transactions retain exclusive
admission. Start a mixed transaction through its composite entry point:
upgrading an already shared EVENT transaction is rejected. A temporarily
locked final slot can reject admission; resolve by the original key before
retrying. The cap is 4096 permanent identities, not a disk-space guarantee.
The three extra profiles check top-level SQL parity, not equal WAL or
equal wire trips: slot updates and deferred foreign keys have real costs.

Four fixture processes share a real MinIO object. The read barrier holds
16 independent leases through overflow refusal, owner detach and GC refusal.
Reader SQL totals include refusal and collection. Barrier times are not
representative of normal storage latency.

Do not derive release thresholds from this run. Freeze hardware, workload
and budgets before comparing equivalent correctness baselines and the same
signed release candidate, including actual pool use, trips and wait times.

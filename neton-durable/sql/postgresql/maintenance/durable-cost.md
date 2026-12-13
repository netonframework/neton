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

Four fixture processes share a real MinIO object. The read barrier holds
16 independent leases through overflow refusal, owner detach and GC refusal.
Reader SQL totals include refusal and collection. Barrier times are not
representative of normal storage latency.

Do not derive release thresholds from this run. Freeze hardware, workload
and budgets before comparing equivalent correctness baselines and the same
signed release candidate, including actual pool use, trips and wait times.

"""DC-45 local correctness and cost diagnostics. Not a release benchmark."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import hashlib
import json
import math
import os
from pathlib import Path
import secrets
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start
from durable_disk_full import scratch_postgres
from durable_db_turns import compare_turns
from durable_payload_read_cost import run as payload_reads


def sample_sessions(db_oid, done, ready, saw_wait=None):
    # Keep observation on a separate database so it cannot inflate the fixture's SQL totals.
    samples = []
    with subprocess.Popen(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-d", "postgres"],
                          env=dict(os.environ, PGOPTIONS="-c statement_timeout=2000"),
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as observer:
        try:
            while not done.is_set():
                observer.stdin.write(
                    "SELECT count(*), count(*) FILTER (WHERE xact_start IS NOT NULL), "
                    "count(*) FILTER (WHERE wait_event_type='Lock'), "
                    "coalesce(max(floor(extract(epoch FROM clock_timestamp()-waiting.since)*1000000)),0) "
                    "FROM pg_stat_activity a LEFT JOIN "
                    "(SELECT pid,min(waitstart) AS since FROM pg_locks WHERE NOT granted GROUP BY pid) waiting "
                    "ON a.pid=waiting.pid "
                    f"WHERE datid={db_oid} AND backend_type='client backend';\n")
                observer.stdin.flush()
                sessions, active, waiting, age_us = map(int, observer.stdout.readline().split("|"))
                samples.append((sessions, active, waiting, age_us))
                if saw_wait is not None and waiting and age_us > 0:
                    saw_wait.set()
                ready.set()
                done.wait(.005)
        finally:
            observer.stdin.close()
    expect(observer.returncode, 0)
    return dict(samples=len(samples), peakSessions=max(s[0] for s in samples),
                peakTransactions=max(s[1] for s in samples), peakLockWaiters=max(s[2] for s in samples),
                lockWaitSamples=sum(s[2] for s in samples),
                maxObservedLockWaitUs=max(s[3] for s in samples))


def contention_probe(sql, port, auth, operation):
    # Keep the injected wait out of the timed profiles and their SQL/WAL deltas.
    done, ready, saw_wait = threading.Event(), threading.Event(), threading.Event()
    oid = int(sql("SELECT oid FROM pg_database WHERE datname=current_database();"))
    with ThreadPoolExecutor(2) as pool:
        monitor = pool.submit(sample_sessions, oid, done, ready, saw_wait)
        try:
            expect(ready.wait(5), True)
            with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM nd_outbox_writer FOR UPDATE;",
                                    "status writer gate") as blocked:
                pending = pool.submit(request, port, "/outbox/status", json.dumps(dict(operationId=operation)), auth)
                blocked(1)
                expect(saw_wait.wait(1), True)
            code, raw = pending.result(timeout=5)
            expect(code, 200)
            expect(json.loads(raw)["view"]["operationId"], operation)
        finally:
            done.set()
            observed = monitor.result(timeout=5)
    print(json.dumps(dict(profile="status-lock-witness", **observed)), flush=True)


def statements(sql):
    rows = sql("""
        SELECT json_build_array(queryid,lower(query),calls,wal_bytes,total_exec_time)
        FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
          AND toplevel AND query NOT ILIKE '%pg_stat_statements%';
    """)
    return {key: (query, calls, wal, elapsed) for key, query, calls, wal, elapsed
            in map(json.loads, rows.splitlines())}


def measure(sql, port, auth, profile, count, concurrency, deadline, operation=None):
    oid = int(sql("SELECT oid FROM pg_database WHERE datname=current_database();"))
    width = {"batch": 8, "batch-join": 8, "join": 1}.get(profile, 0)
    route = "plain" if profile == "no-schema" else profile
    prefix = profile + "-"

    def invoke(index):
        key = prefix + str(index)
        data = dict(operationId=operation) if operation else dict(key=key, payload="7", deadline=deadline)
        body = json.dumps(data)
        started = time.monotonic_ns()
        try:
            code, raw = request(port, "/outbox/" + route, body, auth)
        except OSError as failure:
            failure.add_note(f"DC-45 profile={profile} request={index} concurrency={concurrency}")
            raise
        elapsed = time.monotonic_ns() - started
        expect(code, 200)
        receipts = {}
        if operation:
            view = json.loads(raw)["view"]
            expect((view["operationId"], view["deliveryState"], view["attempts"]), (operation, "READY", 0))
        elif not width:
            expect(raw.decode(), key)
        else:
            ids = [raw.decode()] if width == 1 else json.loads(raw)
            expect(len(ids), width)
            expect(len(set(ids)), width)
            for i, value in enumerate(ids):
                expect(str(uuid.UUID(value)), value)
                receipts[key if width == 1 else f"{key}-{i}"] = value
        return elapsed, receipts

    before = statements(sql)
    done, ready = threading.Event(), threading.Event()
    with ThreadPoolExecutor(max_workers=concurrency + 1) as pool:
        monitor = pool.submit(sample_sessions, oid, done, ready)
        try:
            if not ready.wait(5):
                raise AssertionError("PostgreSQL session sampler failed to start")
            expect(request(port, "/fixture/pool", "begin", auth), (200, b"sampling"))
            start_ns = time.monotonic_ns()
            responses = list(pool.map(invoke, range(count)))
            wall = time.monotonic_ns() - start_ns
        finally:
            done.set()
            observed = monitor.result(timeout=10)
    code, raw = request(port, "/fixture/pool", "end", auth)
    expect(code, 200)
    samples, peak_size, peak_busy = map(int, raw.split(b"|"))
    if samples < 1 or not 0 < peak_busy <= peak_size:
        raise AssertionError(f"invalid pool occupancy samples: {samples}, {peak_size}, {peak_busy}")
    observed.update(poolSamples=samples, peakPoolSize=peak_size, peakPoolBusy=peak_busy)
    durations = [elapsed for elapsed, _ in responses]
    calls = wal = gates = readers = business = 0
    gate_ms = 0.0
    after = statements(sql)
    if not before.keys() <= after.keys():
        raise AssertionError("statement statistics were evicted during the run")
    for key, (query, total, size, elapsed) in after.items():
        _, old, old_size, old_elapsed = before.get(key, (None, 0, 0, 0))
        delta = total - old
        if delta < 0 or size < old_size:
            raise AssertionError("statement counters reset")
        calls += delta
        if route == "plain" and "nd_" in query:
            expect(delta, 0)
        wal += size - old_size
        if "nd_outbox_writer" in query or "pg_advisory" in query or "pg_try_advisory" in query:
            gates += delta
            gate_ms += elapsed - old_elapsed
        if "nd_payload_reader" in query:
            readers += delta
        if "insert into outbox_fixture_business" in query:
            business += delta
    expect(gates, 0 if route == "plain" else count)
    expect(readers, 0)
    expect(business, 0 if operation else count)
    if width:
        expected = {key: value for _, receipts in responses for key, value in receipts.items()}
        expect(len(set(expected.values())), count * width)
        rows = sql("""
            SELECT s.submission_key, o.operation_id FROM nd_submission s
            JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
            WHERE starts_with(s.submission_key, :'prefix') AND o.payload='7' AND o.delivery_state='READY';
        """, prefix=prefix)
        expect(dict(row.split("|") for row in rows.splitlines()), expected)
    return dict(profile=profile, requests=count, concurrency=concurrency, eventsPerTransaction=width,
                sqlCalls=calls, statementWalBytes=wal, gateCalls=gates, gateExecutionMs=gate_ms,
                readerCalls=readers, p99Ms=sorted(durations)[math.ceil(.99 * count) - 1] / 1e6,
                requestsPerSecond=count * 1e9 / wall, **observed)


def linux_transport_counts(proc):
    descriptors = list((proc / "fd").iterdir())
    counts = dict(openDescriptors=len(descriptors), threads=len(list((proc / "task").iterdir())),
                  ioUring=0, epoll=0, sockets=0)
    for fd in descriptors:
        try:
            target = os.readlink(fd)
        except FileNotFoundError:
            continue  # A connection closed since the directory snapshot.
        if target in ("anon_inode:[io_uring]", "anon_inode:io_uring"):
            counts["ioUring"] += 1
        elif target == "anon_inode:[eventpoll]":
            counts["epoll"] += 1
        elif target.startswith("socket:"):
            counts["sockets"] += 1
    # Never include arbitrary exception messages, descriptor paths or request headers.
    counts["connectionFaults"] = (proc / "cwd" / "process.log").read_bytes().count(
        b"neton-io: connection closed after error:")
    return counts


def install_slots(sql):
    sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())


def shared_admission(binary):
    with ExitStack() as stack, ThreadPoolExecutor(2) as pool:
        uri, sql = stack.enter_context(database("outbox"))
        auth = secrets.token_hex(32)
        ports = [start(stack, binary, "outbox", uri, auth)[1] for _ in range(2)]
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint + 600;"))

        def call(index, op, key, payload="7"):
            return request(ports[index], "/outbox/" + op,
                           json.dumps(dict(key=key, payload=payload, deadline=deadline)), auth)

        seed = call(0, "submit", "seed")
        expect(seed[0], 200)
        install_slots(sql)
        expect(call(1, "find", "seed"), seed)
        expect(sql("SELECT operation_id FROM nd_submission_slot WHERE operation_id IS NOT NULL;"), seed[1].decode())
        # A valid, identically named FK on a nullable column does not charge a submission.
        sql("""
            ALTER TABLE nd_submission DROP CONSTRAINT nd_submission_has_slot,
                ADD COLUMN unrelated_slot uuid;
            ALTER TABLE nd_submission ADD CONSTRAINT nd_submission_has_slot
                FOREIGN KEY (unrelated_slot) REFERENCES nd_submission_slot(operation_id)
                DEFERRABLE INITIALLY DEFERRED;
        """)
        expect(call(0, "join", "accepted"), (503, b"UNKNOWN"))
        expect(call(1, "find", "seed"), seed)
        expect(call(1, "find", "accepted"), (200, b"NOT_FOUND"))
        expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
        expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "1")
        sql("""
            ALTER TABLE nd_submission DROP COLUMN unrelated_slot;
            ALTER TABLE nd_submission ADD CONSTRAINT nd_submission_has_slot
                FOREIGN KEY (operation_id) REFERENCES nd_submission_slot(operation_id)
                DEFERRABLE INITIALLY DEFERRED;
        """)
        with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM nd_outbox_writer FOR SHARE;",
                                "compatible writer"):
            expect(call(0, "rollback", "abort"), (409, b"ROLLED_BACK"))
            expect(call(1, "join", "accepted")[0], 200)
        expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "2")
        # Even a skipped charge must fail at commit. The client cannot observe success.
        sql("ALTER TABLE nd_submission DISABLE TRIGGER nd_charge_submission_slot;")
        try:
            code, _ = call(0, "join", "missing-charge")
            expect(code, 500)
        finally:
            sql("ALTER TABLE nd_submission ENABLE TRIGGER nd_charge_submission_slot;")
        expect(call(1, "find", "missing-charge"), (200, b"NOT_FOUND"))
        expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "1")

        def race(op, keys, payloads):
            with hold_table(sql, "nd_outbox") as waiting:
                requests = [pool.submit(call, i, op, keys[i], payloads[i]) for i in range(2)]
                waiting(2)
                # Both writers must reach the publication statement before either commits.
                expect(sql("""
                    SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                      AND wait_event_type='Lock' AND query ILIKE '%WITH eligible AS%admitted AS%INSERT INTO nd_submission(%';
                """), "2")
            return [r.result(timeout=6) for r in requests]

        first, second = race("submit", ["same"] * 2, ["7"] * 2)
        expect(first[0], 200)
        expect(second, first)
        replies = race("submit", ["different"] * 2, ["7", "8"])
        expect(sorted(status for status, _ in replies), [200, 409])
        expect(next(raw for status, raw in replies if status == 409), b"CONFLICT")
        expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "4")
        with _hold_fixture_lock(sql, """
            UPDATE nd_outbox_writer SET writable=false RETURNING pg_backend_pid();
        """, "writer retirement", commit_on_release=True) as waiting:
            blocked = pool.submit(call, 1, "join", "retired")
            waiting(1)
        expect(blocked.result(timeout=6), (503, b"UNKNOWN"))
        sql("""
            UPDATE nd_outbox_writer SET writable=true;
            INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
            SELECT 'fixture','capacity','fixture',n::text,'v1:sha256:' || repeat('a',64),1
            FROM generate_series(1,4091) n;
        """)
        expect(call(0, "batch-join", "partial"), (409, b"ADMISSION_REJECTED"))
        expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "4095")
        replies = race("join", ["last-a", "last-b"], ["7"] * 2)
        expect(sorted(status for status, _ in replies), [200, 409])
        for key, (status, raw) in zip(["last-a", "last-b"], replies):
            if status == 409:
                expect(raw, b"ADMISSION_REJECTED")
            expect(call(0, "find", key), (200, raw if status == 200 else b"NOT_FOUND"))
        expect(sql("""
            SELECT count(operation_id), (SELECT count(*) FROM nd_submission),
                (SELECT count(*) FROM nd_outbox), (SELECT count(*) FROM outbox_fixture_business)
            FROM nd_submission_slot;
        """), "4096|4096|5|2")
        expect(call(1, "submit", "same"), first)
        print("DC-18/45/54 shared admission PASS: backfill, concurrent replay, retirement and final slot")


def profile_run(binary, profile, count=128, concurrency=16, *, shared=False):
    # Do not charge a later variant for scanning an earlier variant's retained history.
    with ExitStack() as stack:
        installed = profile != "no-schema"
        uri, sql = stack.enter_context(database("outbox" if installed else "empty_restore"))
        if shared:
            install_slots(sql)
        if not installed:
            sql("CREATE TABLE outbox_fixture_business (submission_key text PRIMARY KEY);")
            expect(sql("SELECT to_regclass('public.nd_outbox_writer') IS NULL;"), "t")
        auth = secrets.token_hex(32)
        with patch.dict(os.environ, DC03_POOL_SAMPLE="1", DC03_COST_BASELINE="0" if installed else "1"):
            server, port = start(stack, binary, "outbox", uri, auth)
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint + 600;"))
        operation = None
        if installed:
            status, raw = request(port, "/outbox/submit",
                                  json.dumps(dict(key="seed", deadline=deadline, payload="7")), auth)
            expect(status, 200)
            if profile == "status":
                operation = raw.decode()
        try:
            result = measure(sql, port, auth, profile, count, concurrency, deadline, operation)
        except Exception:
            # Diagnose connection resets without retrying requests or exposing fixture credentials.
            metrics = dict(profile=profile, serverExit=server.poll())
            try:
                metrics["businessRows"] = int(sql("SELECT count(*) FROM outbox_fixture_business;"))
                metrics["sqlCalls"] = sum(row[1] for row in statements(sql).values())
                proc = Path(f"/proc/{server.pid}")
                if proc.exists():
                    metrics.update(linux_transport_counts(proc))
            except Exception as probe_error:
                metrics["probeFailure"] = type(probe_error).__name__
            print(json.dumps(metrics), file=sys.stderr, flush=True)
            raise
        expect(sql("SELECT count(*) FROM outbox_fixture_business;"), str(0 if operation else count))
        if installed:
            expected = str(1 + count * result["eventsPerTransaction"])
            for table in ("nd_submission", "nd_outbox"):
                expect(sql(f"SELECT count(*) FROM {table};"), expected)
        if profile == "status":
            contention_probe(sql, port, auth, operation)
        if profile == "batch-join":
            body = json.dumps(dict(key="retry", deadline=deadline, payload="7"))
            sql("UPDATE nd_outbox_writer SET writable=false;")
            expect(request(port, "/outbox/batch-join", body, auth), (503, b"UNKNOWN"))
            expect(sql("SELECT count(*) FROM outbox_fixture_business WHERE submission_key='retry';"), "0")
            expect(sql("SELECT count(*) FROM nd_outbox;"), expected)
            sql("UPDATE nd_outbox_writer SET writable=true;")
            status, ids = request(port, "/outbox/batch-join", body, auth)
            expect(status, 200)
            expect(len(set(json.loads(ids))), 8)
            expect(sql("SELECT count(*) FROM nd_outbox;"), str(int(expected) + 8))
            result.update(injectedGateDenials=1, explicitSameKeyRetries=1)
        result["slotAdmission"] = shared
        print(json.dumps(result, sort_keys=True), flush=True)
        return result


def paired_postgres(binary):
    """Alternate independent databases and process order. Keep raw samples as well as medians."""
    variants = [(profile, False) for profile in ("no-schema", "plain", "status")]
    for profile in ("join", "batch", "batch-join"):
        variants.extend([(profile, False), (profile, True)])
    samples = {variant: [] for variant in variants}
    for index in range(4):
        print(json.dumps(dict(round=index + 1)), flush=True)
        for profile, shared in (variants if index % 2 == 0 else reversed(variants)):
            samples[profile, shared].append(profile_run(binary, profile, shared=shared))

        def calls(profile, shared=False):
            return samples[profile, shared][-1]["sqlCalls"]

        expect(calls("plain"), calls("no-schema"))
        expect(calls("batch"), calls("batch-join"))
        for profile in ("join", "batch", "batch-join"):
            expect(calls(profile, True), calls(profile))

    for (profile, shared), runs in samples.items():
        metrics = ("sqlCalls", "gateCalls", "readerCalls", "statementWalBytes",
                   "gateExecutionMs", "p99Ms", "requestsPerSecond")
        print(json.dumps(dict(profile=profile, slotAdmission=shared, rounds=len(runs),
                              median={key: statistics.median(r[key] for r in runs) for key in metrics})))
    compare_turns(binary)


def run(binary):
    profiles = ("no-schema", "plain", "status", "join", "batch", "batch-join")
    results = {profile: profile_run(binary, profile) for profile in profiles}
    expect(results["plain"]["sqlCalls"], results["no-schema"]["sqlCalls"])
    expect(results["batch"]["sqlCalls"], results["batch-join"]["sqlCalls"])
    payload_reads(binary)
    shared_admission(binary)
    for profile in ("join", "batch", "batch-join"):
        measured = profile_run(binary, profile, shared=True)
        expect(measured["sqlCalls"], results[profile]["sqlCalls"])
    # Do not route any timed profiles through the diagnostic observer.
    compare_turns(binary)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--minio-only", action="store_true", help="Measure payload readers on isolated PostgreSQL and MinIO")
    mode.add_argument("--paired-postgres", action="store_true",
                        help="Four alternating PostgreSQL rounds only, excluding object storage")
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    with binary.open("rb") as source:
        print(json.dumps(dict(localOnly=True, binarySha256=hashlib.file_digest(source, "sha256").hexdigest())))
    with tempfile.TemporaryDirectory() as directory, scratch_postgres(Path(directory), statement_stats=True):
        if args.paired_postgres:
            paired_postgres(binary)
        elif args.minio_only:
            payload_reads(binary)
        else:
            run(binary)

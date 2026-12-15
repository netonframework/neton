"""Exercise an application-defined Saga against three real HTTP processes and databases."""

import argparse
import json
import os
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start, stop
from durable_dc03 import install_target_timeout_checks
from durable_outbox_copy import wait_for
from saga_recovery_capacity import process_log, process_log_path
from saga_forward_cutover import kill, unread_post


def install(sql, typed_commands=False, *, recovery=True):
    for migration in ("V011__serial_saga_runtime.sql", "V012__serial_saga_evidence_recovery.sql",
                      "V013__serial_saga_migration.sql", "V014__serial_saga_retention.sql",
                      "V015__serial_saga_capacity.sql", "V016__serial_saga_result_conflict.sql",
                      "V017__serial_saga_trace.sql", "V018__serial_saga_dependency_evidence.sql",
                      "V019__serial_saga_timer_dependency_evidence.sql", "V020__serial_saga_drain_result.sql",
                      "V021__serial_saga_scope_capacity.sql"):
        if recovery or migration != "V012__serial_saga_evidence_recovery.sql":
            sql((ROOT / "neton-saga/sql/postgresql" / migration).read_text())
    if typed_commands:
        sql((ROOT / "neton-saga/sql/postgresql/V023__serial_saga_command_kind.sql").read_text())


def verify_startup(binary):
    token = secrets.token_hex(32)
    trace = {"SERIAL_SAGA": "1", "STOCK": "http://127.0.0.1:1", "PAYMENT": "http://127.0.0.1:2"}
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("coordinator"))
        install(sql)
        sql("ALTER TABLE ns_serial_saga_intent DROP CONSTRAINT ns_serial_saga_intent_saga_id_ordinal_direction_key;")
        start(stack, binary, "coordinator", uri, token, trace=trace,
              expected_start_failure="Durable schema mismatch: ns_serial_saga_intent")
        sql("ALTER TABLE ns_serial_saga_intent ADD UNIQUE (saga_id,ordinal,direction);")
        start(stack, binary, "coordinator", uri, token, trace=trace)

    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("coordinator"))
        for migration in ("V011__serial_saga_runtime.sql", "V016__serial_saga_result_conflict.sql",
                          "V017__serial_saga_trace.sql", "V020__serial_saga_drain_result.sql"):
            sql((ROOT / "neton-saga/sql/postgresql" / migration).read_text())
        start(stack, binary, "coordinator", uri, token, trace=trace,
              expected_start_failure="Durable schema mismatch: ns_serial_saga_capacity_profile")
        start(stack, binary, "coordinator", uri, token, trace=dict(trace, SERIAL_CAPACITY_POOL="disabled"))
    print("Serial Saga startup PASS: required intent uniqueness, migrated and core-only coordinators")


CANCEL_AUDIT_DAMAGE = (
    "UPDATE public.nd_management_audit SET decided_at='10000-01-01 00:00:00+00'",
    "UPDATE public.nd_management_audit SET decided_at='0001-01-01 00:00:00+00 BC'",
    "UPDATE public.nd_management_audit SET decided_at='infinity'",
    "UPDATE public.nd_management_command SET digest=repeat('z',64)",
)


def reconcile_cancel(uri, sql, command, rid, query):
    script = ROOT / "neton-saga/sql/postgresql/maintenance/reconcile_serial_cancellations.sql"
    row = [command["sagaId"], rid, "operator", command["commandId"], "checkout",
           str(command["expectedVersion"]), command["reason"]]

    def apply(rows, failure=None, damage=None):
        source = """CREATE TEMP TABLE cancel_requests(saga_id uuid PRIMARY KEY, receipt_id uuid UNIQUE NOT NULL,
            actor text NOT NULL, command_id text NOT NULL, command_scope text NOT NULL,
            expected_version integer NOT NULL, reason text NOT NULL) ON COMMIT DROP;
            COPY cancel_requests FROM STDIN;
"""
        source += "".join("\t".join(values) + "\n" for values in rows) + "\\.\n"
        if damage:
            source += damage + ";\n"
        result = subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction",
                                 "-d", uri, "-f", "-", "-f", script], input=source, text=True, capture_output=True)
        if failure:
            assert result.returncode and failure in result.stderr, result.stderr
        else:
            assert not result.returncode, result.stderr

    for index in range(2, len(row)):
        wrong = row.copy()
        wrong[index] += "1"
        apply([wrong], "Unverified cancellation")
    apply([row, [secrets.token_hex(16), secrets.token_hex(16), *row[2:]]], "Unverified cancellation")
    for damage in CANCEL_AUDIT_DAMAGE:
        apply([row], "Unverified cancellation", damage)
        expect(sql(query), "")
    sql("""
        CREATE FUNCTION drift_cancel() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            UPDATE ns_serial_saga SET revision=revision+1 WHERE saga_id=NEW.saga_id;
            RETURN NULL;
        END $$;
        CREATE CONSTRAINT TRIGGER drift_cancel AFTER UPDATE OF cancel_binding ON ns_serial_saga
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION drift_cancel();
    """)
    apply([row], "Unexpected cancellation")
    sql("DROP TRIGGER drift_cancel ON ns_serial_saga; DROP FUNCTION drift_cancel();")
    expect(sql(query), "")
    apply([row])
    binding = sql(query)
    apply([row])
    expect(sql(query), binding)
    return binding


def restore_cancel(stack, uri, query, binding):
    replica_uri, sql = stack.enter_context(database("coordinator"))
    work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
    dump, script = work / "cancel.dump", work / "cancel.sql"
    subprocess.run(["pg_dump", "--format=custom", "--file", dump, uri], check=True)
    subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                    "--file", script, dump], check=True)
    scripts = ROOT / "neton-saga/sql/postgresql/backup"
    name = sql("SELECT current_database();")
    for damage in (None, "UPDATE public.ns_serial_saga SET cancel_binding=NULL",
                   "UPDATE public.ns_serial_saga SET stop_reason=NULL,cancel_binding=NULL",
                   "UPDATE public.ns_serial_saga SET cancel_binding=jsonb_set(cancel_binding,'{proof}',to_jsonb(repeat('0',64)))",
                   *(fault + " WHERE outcome='APPLIED'" for fault in CANCEL_AUDIT_DAMAGE),
                   *(fault + " WHERE outcome='CONFLICT'" for fault in CANCEL_AUDIT_DAMAGE),
                   "DELETE FROM public.nd_management_audit", "DELETE FROM public.ns_serial_saga_command_scope"):
        result = subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", replica_uri,
                                 "-v", f"restored_database={name}", "-v", f"restored_epoch={3 if damage else 2}",
                                 "-f", scripts / "prepare_serial_saga_restore.sql", "-f", script,
                                 "-c", damage or "SELECT 1", "-f", scripts / "quarantine_restored_serial_saga.sql"],
                                capture_output=True, text=True)
        if damage:
            reason = "cancellation"
            if damage.endswith("WHERE outcome='CONFLICT'") or "SET decided_at=" in damage:
                reason = "management audit missing or inconsistent"
            assert result.returncode and reason in result.stderr, (damage, result.stderr)
        else:
            assert not result.returncode, result.stderr
        expect(sql("SELECT restore_epoch FROM ns_serial_saga_restore_quarantine;"), "2")
        expect(sql(query), binding)
        expect(sql("SELECT count(*) FROM nd_management_audit WHERE outcome='APPLIED';"), "1")
        expect(sql("SELECT count(*) FROM nd_management_audit WHERE outcome='CONFLICT';"), "1")
        verify_restore_seals(sql)
    return replica_uri


def verify_restore_seals(sql):
    sql("""
        DO $$
        DECLARE tbl regclass;
        BEGIN
            IF NOT EXISTS (
                SELECT FROM public.ns_compensation_restore_quarantine c
                JOIN public.ns_serial_saga_restore_quarantine s USING(singleton,restore_epoch)
                WHERE c.singleton
            ) THEN
                RAISE EXCEPTION 'Compensation and Serial Saga restore epochs differ or are missing';
            END IF;
            FOREACH tbl IN ARRAY ARRAY['public.ns_compensation_restore_quarantine',
                'public.ns_compensation','public.ns_compensation_audit','public.ns_compensation_recovery',
                'public.ns_saga_snapshot']::regclass[] LOOP
                IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=tbl AND tgname='ns_restored_compensation_seal'
                               AND tgenabled='A' AND tgtype=62) THEN
                    RAISE EXCEPTION 'Missing ALWAYS compensation statement seal on %', tbl;
                END IF;
                BEGIN
                    EXECUTE format('DELETE FROM %s', tbl);
                    RAISE EXCEPTION 'Writable restored compensation table %', tbl;
                EXCEPTION WHEN SQLSTATE '55000' THEN
                    IF SQLERRM NOT LIKE 'Restored compensation is quarantined%' THEN RAISE; END IF;
                END;
            END LOOP;
            FOREACH tbl IN ARRAY ARRAY['public.ns_serial_saga_restore_quarantine',
                'public.ns_saga_start','public.ns_serial_saga','public.ns_serial_saga_intent',
                'public.ns_serial_saga_cutover','public.ns_serial_saga_command_scope','public.ns_serial_saga_recovery_evidence',
                'public.nd_management_command','public.nd_management_audit','public.ns_serial_saga_retention',
                'public.ns_serial_saga_capacity_profile','public.ns_serial_saga_pending_capacity',
                'public.ns_serial_saga_scope_capacity','public.ns_serial_saga_worker_capacity']::regclass[] LOOP
                IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid=tbl AND tgname='ns_restored_saga_seal'
                               AND tgenabled='A' AND tgtype=62) THEN
                    RAISE EXCEPTION 'Missing ALWAYS statement seal on %', tbl;
                END IF;
                BEGIN
                    EXECUTE format('DELETE FROM %s', tbl);
                    RAISE EXCEPTION 'Writable restored table %', tbl;
                EXCEPTION WHEN SQLSTATE '55000' THEN
                    IF SQLERRM NOT LIKE 'Restored Serial Saga is quarantined%' THEN RAISE; END IF;
                END;
            END LOOP;
        END $$;
    """)


def install_wait_access(sql):
    sql("""
        CREATE TABLE serial_fixture_wait_access(lane text PRIMARY KEY, granted boolean NOT NULL,
                                                checks int NOT NULL, grant_limit int);
        INSERT INTO serial_fixture_wait_access(lane,granted,checks) VALUES ('local',true,0),('authority',true,0);
    """)


def verify_terminal_wait(sql, call, operator, saga, plan, control_reads, progress):
    install_wait_access(sql)
    lanes = ("local", "authority")

    def observe(lane, millis, key=None):
        query = dict(waitMillis=millis)
        query["sagaId" if key is None else "startKey"] = saga if key is None else key
        if lane == "authority":
            query["plan"] = json.loads(plan)
        return call("await-terminal", json.dumps(query), operator)

    def revision():
        return sql("SELECT revision FROM ns_serial_saga;")

    before = revision()
    for lane in lanes:
        expect(observe(lane, 0, "original"), (200, f"{saga}|COMPENSATING|{before}".encode()))
        expect(observe(lane, 0, "missing"), (404, b"UNKNOWN"))
        expect(observe(lane, 60001), (400, b"INVALID"))
        expect(observe(lane, 60001, "original"), (400, b"INVALID"))
        expect(observe(lane, 350, "original"), (503, b"UNKNOWN"))
        expect(observe(lane, 0), (200, f"{saga}|COMPENSATING|{before}".encode()))
        expect(observe(lane, 350), (503, b"UNKNOWN"))
    expect(revision(), before)

    # Each authorization is independently committed. Wait for a second
    # observation on both paths, without relying on a sleep or a notification.
    with ThreadPoolExecutor(2) as pool:
        for revoke, key in ((True, None), (True, "original"), (False, None)):
            sql("UPDATE serial_fixture_wait_access SET granted=true,checks=0;")
            proofs = control_reads["/serial/move-retirement"]
            pending = [pool.submit(observe, lane, 5000, key) for lane in lanes]
            wait_for(lambda: int(sql("SELECT min(checks) FROM serial_fixture_wait_access;")),
                     lambda n: n >= 5, "local and authoritative Saga rereads")
            if revoke:
                sql("UPDATE serial_fixture_wait_access SET granted=false;")
                expected = (403, b"FORBIDDEN")
            else:
                progress()
                expected = (200, f"{saga}|COMPENSATED|{revision()}".encode())
            for future in pending:
                expect(future.result(timeout=6), expected)
            if revoke:
                expect(revision(), before)
            else:
                expect(control_reads["/serial/move-retirement"] - proofs >= 2, True)
                for lane in lanes:
                    expect(observe(lane, 5000, "original"), expected)
    # Permit the pre-read checks only. The terminal snapshot must not escape on the final check.
    for grant in (0, 1):
        sql("UPDATE serial_fixture_wait_access SET checks=0,grant_limit=:'n' WHERE lane='local';", n=str(grant))
        expect(observe("local", 0, "original"), (403, b"FORBIDDEN"))
        expect(sql("SELECT checks FROM serial_fixture_wait_access WHERE lane='local';"), str(grant + 1))
    sql("UPDATE serial_fixture_wait_access SET checks=0,grant_limit=CASE lane WHEN 'local' THEN 1 ELSE 2 END;")
    for lane in lanes:
        expect(observe(lane, 3000), (403, b"FORBIDDEN"))
    sql("UPDATE serial_fixture_wait_access SET checks=0,grant_limit=3 WHERE lane='authority';")
    expect(observe("authority", 3000), (403, b"FORBIDDEN"))
    print("DC-35 Serial Saga terminal wait PASS: timeout without cache, revocation, fresh proof and committed compensation")


def run(binary, manual=False, migrate=False, takeover=False, automatic=False, claim_expiry=False, capacity_pressure=False,
        capacity_expiry=False, result_race=None, backup=False, interruption=None, dependencies=(), timer_dependency=None,
        late_drain=None, version_rollout=False, compensation_query_reserve=False, dependency_group=None,
        first_dependency_status=409, settlement_lock=None, sustained_seconds=0, pool_race=False, nested_trace=False,
        terminal_wait=False, next_hop=False, prepare_successor=None, worker_fencing=False, enlisted_start=False,
        business_start=False, transition_integrity=False, retry_integrity=False, dynamic_commands=False,
        late_after_stop=False, late_reconciliation=False, recovery_race=None, cancellation_drift=None,
        linked_business=False, legacy_cancel=False, claim_fairness=False, transaction_boundaries=False):
    assert not transaction_boundaries or migrate
    assert not linked_business or business_start
    assert cancellation_drift in (None, "deferred", "suppressed")
    assert not cancellation_drift or interruption == "CANCELLED"
    assert not late_after_stop or interruption == "CANCELLED"
    assert not dynamic_commands or manual
    cancel_migration = automatic and migrate and linked_business
    assert not business_start or manual or cancel_migration or (migrate and (dependencies or next_hop))
    assert not terminal_wait or migrate
    assert not next_hop or migrate
    assert not settlement_lock or (migrate and settlement_lock in ("checkpoint", "intent", "live", "write", "lease", "deferred-lease"))
    assert not dependencies or migrate
    assert not timer_dependency or dependencies
    assert not dependency_group or len(dependencies) >= 2
    assert not late_drain or (migrate and not dependencies)
    assert late_drain in (None, "evidence-first", "freeze-first", "attention-evidence", "attention-freeze-first",
                          "exhausted-evidence", "exhausted-freeze-first")
    evidence_first = late_drain in ("evidence-first", "attention-evidence", "exhausted-evidence")
    exhausted = late_drain in ("exhausted-evidence", "exhausted-freeze-first")
    attention_evidence = exhausted or late_drain in ("attention-evidence", "attention-freeze-first")
    members = sorted(dependencies, key=lambda entry: entry[0]["plan"]["sourceResource"])
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        operator = secrets.token_hex(32)
        uri, coordinator = stack.enter_context(database("coordinator"))
        install(coordinator, dynamic_commands or cancel_migration)
        ports = {}
        source_endpoint = {"resource": "source", "incarnation": "source-db", "epoch": 0}
        target_endpoint = {"resource": "target", "incarnation": "target-db", "epoch": 1}
        if members:
            target_endpoint["resource"] = "saga-target"
        dependency_reads = []
        change_group_once = False
        recheck_fault = None
        recheck_reads = 0
        control_reads = Counter()
        stale_retirement = threading.Event()
        hold_retirement, retirement_ready, release_retirement = (threading.Event() for _ in range(3))
        control = {}
        if migrate or manual:
            target_uri, target = stack.enter_context(database("coordinator"))
            install(target, cancel_migration)
            if cancel_migration:
                binding_sql = (ROOT / "neton-saga/sql/postgresql/V024__serial_saga_cancel_binding.sql").read_text()
                target(binding_sql)
                if not legacy_cancel:
                    coordinator(binding_sql)
            if business_start:
                tables_in_plan = ["fixture_start_effect"]
                effect_schema = """CREATE TABLE fixture_start_effect(
                        saga_id uuid PRIMARY KEY REFERENCES ns_saga_start(saga_id), amount integer NOT NULL DEFAULT 7);
                    """
                if linked_business:
                    tables_in_plan.append("fixture_start_order")
                    effect_schema += """
                        CREATE TABLE fixture_start_order(
                            saga_id uuid PRIMARY KEY REFERENCES ns_saga_start(saga_id), order_code text NOT NULL DEFAULT 'order-7');
                        ALTER TABLE fixture_start_effect ADD CONSTRAINT order_fk
                            FOREIGN KEY(saga_id) REFERENCES fixture_start_order(saga_id);
                    """
                    orders = "SELECT replace(saga_id::text,'-',''),order_code FROM fixture_start_order;"
                for store in (coordinator, target):
                    store(effect_schema)
                effects = "SELECT replace(saga_id::text,'-',''),amount FROM fixture_start_effect;"
            if next_hop:
                integrity = (ROOT / "neton-durable/sql/postgresql/V077__management_decision_integrity.sql").read_text()
                for store in (coordinator, target):
                    store("BEGIN;\n" + integrity + "\nCOMMIT;")
            if dependency_group:
                install_target_timeout_checks(target, "ns_serial_saga_cutover")

            class ControllerPeer(BaseHTTPRequestHandler):
                def log_message(self, *args):
                    pass

                def do_POST(self):
                    nonlocal change_group_once, recheck_reads
                    expect(self.headers["Authorization"], "Bearer " + operator)
                    control_reads[self.path] += 1
                    wire = self.rfile.read(int(self.headers["Content-Length"]))
                    if self.path == "/serial/move-dependency" and members:
                        candidate = json.loads(wire)
                        member, lookup, _ = next(item for item in members if item[0] == candidate)
                        status, reply = lookup(wire)
                        if recheck_fault and candidate == members[0][0]:
                            expect(status, 200)
                            recheck_reads += 1
                            if recheck_reads == 2:
                                if recheck_fault == "missing":
                                    status, reply = 404, b"UNKNOWN"
                                else:
                                    # Same member, manifest and group, but not the original activation.
                                    changed = json.loads(reply)
                                    changed["receiptId"] = str(uuid.uuid4())
                                    reply = json.dumps(changed).encode()
                        if change_group_once and candidate == members[-1][0] and status == 200:
                            evidence = json.loads(reply)
                            expect(evidence["activationGroup"], dependency_group)
                            evidence["activationGroup"] = "0" * 64
                            reply = json.dumps(evidence).encode()
                            change_group_once = False
                        dependency_reads.append((member["plan"]["sourceResource"], status))
                    elif self.path == "/serial/move-timer-dependency" and timer_dependency:
                        expect(json.loads(wire), timer_dependency[0])
                        status, reply = timer_dependency[1](wire)
                        dependency_reads.append((timer_dependency[0]["source"], status))
                    else:
                        destination = {"/serial/move-reservation": "target", "/serial/move-retirement": "source"}[self.path]
                        if json.loads(wire)["migrationId"] == "serial-next":
                            if destination == "source" and stale_retirement.is_set():
                                wire = plan
                                stale_retirement.clear()
                            else:
                                destination = "third" if destination == "target" else "target"
                        status, reply = request(ports[destination], self.path, wire, operator)
                        if self.path == "/serial/move-retirement" and hold_retirement.is_set():
                            expect(status, 200)
                            retirement_ready.set()
                            assert release_retirement.wait(5), "retirement proof was not released"
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(reply)))
                    self.end_headers()
                    self.wfile.write(reply)

            relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), ControllerPeer))
            thread = threading.Thread(target=relay.serve_forever, daemon=True)
            thread.start()
            stack.callback(thread.join)
            stack.callback(relay.shutdown)
            control = {"MIGRATION_PEER": f"http://127.0.0.1:{relay.server_port}"}
        traffic, wires, evidence = Counter(), {}, {}
        delivery_traces = []
        attempt_logs = []
        trace_id = "a" * 32
        order = []
        permit_requests = []
        lock = threading.Lock()
        refund_committed = threading.Event()
        release_old_reply = threading.Event()
        normal_committed = threading.Event()
        release_normal_reply = threading.Event()
        capture_committed, query_replied = threading.Event(), threading.Event()
        release_capture, release_query = threading.Event(), threading.Event()
        capture_lanes = []
        lost_release = None
        reserve_holds = {
            path: (threading.Event(), threading.Event())
            for path in ("normal-dispatch", "forward-query", "compensation-query")
        } if compensation_query_reserve else {}

        def peer(role):
            peer_uri, sql = stack.enter_context(database(role))
            sql("""
                CREATE TABLE serial_fixture_effect (
                    invocation_id text PRIMARY KEY, saga_id text NOT NULL, operation text NOT NULL,
                    wire text NOT NULL, result text NOT NULL
                );
            """)
            _, port = start(stack, binary, role, peer_uri, token, trace={"SERIAL_SAGA": "1"})

            class Relay(BaseHTTPRequestHandler):
                def log_message(self, *_args):
                    pass

                def do_POST(self):
                    if worker_fencing:
                        permit_requests.append((role, self.path))
                    expect(self.headers["Authorization"], "Bearer " + token)
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    intent = json.loads(raw)
                    operation = intent["operation"]
                    status, result = request(port, self.path, raw, token)
                    expect(status, 404 if claim_expiry and self.path == "/serial/query" else 200)
                    if capacity_pressure and intent["payload"] == "normal-blocker":
                        expect((self.path, operation), ("/serial/dispatch", "reserve"))
                        normal_committed.set()
                        expect(release_normal_reply.wait(timeout=8), True)
                        self.send_response(status)
                        self.send_header("Content-Length", str(len(result)))
                        self.end_headers()
                        self.wfile.write(result)
                        return
                    if capacity_pressure and operation == "capture":
                        capture_lanes.append(coordinator("SELECT lane FROM ns_serial_saga_worker_capacity ORDER BY lane;"))
                    with lock:
                        if migrate or interruption or nested_trace or enlisted_start or transition_integrity or retry_integrity:
                            delivery_traces.append((self.path, operation, dict(self.headers)))
                        key = (self.path, operation)
                        traffic[key] += 1
                        by_invocation = capacity_expiry or compensation_query_reserve or sustained_seconds or nested_trace or claim_fairness
                        identity = intent["ref"]["invocationId"] if by_invocation else operation
                        expect(wires.setdefault(identity, raw), raw)
                        if status == 200:
                            evidence[operation] = {"ref": intent["ref"], "result": json.loads(result)["result"]}
                        order.append(key)
                    if transition_integrity and self.path == "/serial/dispatch":
                        self.send_error(503)
                        return
                    if retry_integrity and operation == "capture" and drop_receipt.is_set():
                        self.send_error(503)
                        return
                    if (settlement_lock or worker_fencing) and key == ("/serial/dispatch", "reserve"):
                        normal_committed.set()
                        expect(release_normal_reply.wait(timeout=8), True)
                    if (lost_release is not None and intent["ref"]["sagaId"] == lost_release
                            and key == ("/serial/dispatch", "release")):
                        self.send_error(503)
                        return
                    if compensation_query_reserve:
                        if key == ("/serial/dispatch", "release"):
                            # The business effect is committed. Keep the original intent query-only.
                            self.send_error(503)
                            return
                        hold = None
                        if key == ("/serial/dispatch", "reserve") and intent["payload"] == "normal-blocker":
                            hold = "normal-dispatch"
                        elif key == ("/serial/query", "capture"):
                            hold = "forward-query"
                        elif key == ("/serial/query", "release"):
                            hold = "compensation-query"
                        if hold:
                            entered, release = reserve_holds[hold]
                            entered.set()
                            expect(release.wait(timeout=8), True)
                    if late_after_stop and key == ("/serial/query", "capture"):
                        # The payment committed, but the participant's read path temporarily misses it.
                        self.send_response(404)
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                    if interruption and operation == "capture" and self.path == "/serial/dispatch":
                        capture_committed.set()
                        expect(release_capture.wait(timeout=8), True)
                        return
                    if result_race and operation == "capture":
                        if self.path == "/serial/dispatch":
                            capture_committed.set()
                            expect(release_capture.wait(timeout=8), True)
                            receipt = json.loads(result)
                            receipt["result"]["succeeded"] = False
                            result = json.dumps(receipt).encode()
                        else:
                            expect(self.path, "/serial/query")
                            query_replied.set()
                            expect(release_query.wait(timeout=8), True)
                    elif takeover and self.path == "/serial/dispatch" and operation == "refund":
                        refund_committed.set()
                        expect(release_old_reply.wait(timeout=8), True)
                        receipt = json.loads(result)
                        receipt["result"]["succeeded"] = False
                        result = json.dumps(receipt).encode()
                    elif (automatic or late_after_stop) and self.path == "/serial/dispatch" and operation == "refund":
                        refund_committed.set()
                        expect(release_old_reply.wait(timeout=8), True)
                        return
                    elif self.path == "/serial/dispatch" and operation == "capture":
                        # A valid terminal payload for a different invocation cannot settle this one.
                        receipt = json.loads(result)
                        receipt["ref"]["invocationId"] = str(uuid.uuid4())
                        result = json.dumps(receipt).encode()
                    elif exhausted and self.path == "/serial/query" and operation == "capture":
                        # The real participant has the result, but its evidence relay is unavailable.
                        self.send_error(503)
                        return
                    elif self.path == "/serial/dispatch" and operation == "refund":
                        # The participant already committed, but the caller receives no proof.
                        self.send_error(503)
                        return
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(result)))
                    self.end_headers()
                    self.wfile.write(result)

            relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
            thread = threading.Thread(target=relay.serve_forever, daemon=True)
            thread.start()
            stack.callback(thread.join)
            stack.callback(relay.shutdown)
            stack.callback(release_capture.set)
            stack.callback(release_query.set)
            for _, release in reserve_holds.values():
                stack.callback(release.set)
            return f"http://127.0.0.1:{relay.server_port}", sql

        stock_url, stock = peer("stock")
        payment_url, payment = peer("payment")

        def boot(database_uri=uri, endpoint=source_endpoint, auto=False, versions=None, capacity_pool=None,
                 registered=business_start):
            proc, started_port = start(stack, binary, "coordinator", database_uri, token, operator=operator, trace={
                "SERIAL_SAGA": "1", "STOCK": stock_url, "PAYMENT": payment_url,
                **({"SERIAL_BUSINESS": "2" if linked_business else "1"} if registered else {}),
                **({"SERIAL_VERSIONS": versions} if versions else {}),
                **({"SERIAL_PROPAGATE": "1", "SERIAL_ATTEMPTS": "1", "SERIAL_STOP_CONTROL": "1"}
                   if nested_trace and versions else {}),
                **({"SERIAL_CHECK_CONTEXT": "1"} if interruption or (nested_trace and versions) else {}),
                **({"SERIAL_CAPACITY_POOL": capacity_pool} if capacity_pool else {}),
                **({"SERIAL_AUTO": "1"} if auto else {}),
                **({"SERIAL_PROPAGATE": "1", "SERIAL_ATTEMPTS": "1"}
                   if migrate or interruption or enlisted_start or transition_integrity or retry_integrity else {}),
                **({"SERIAL_LEASE_MS": "2000" if interruption == "TIMEOUT" else "30000",
                    "SERIAL_STOP_CONTROL": "1"} if interruption else {}),
                **({"SERIAL_HTTP_TIMEOUT_MS": "2000"} if interruption == "CLIENT_TIMEOUT" else {}),
                **({"SERIAL_LEASE_MS": "1000"} if claim_expiry else {}),
                **({"SERIAL_LEASE_MS": "30000", "SERIAL_HTTP_TIMEOUT_MS": "10000"}
                   if compensation_query_reserve or worker_fencing or retry_integrity else {}),
                **(dict(control, MIGRATION_ENDPOINT=json.dumps(endpoint)) if migrate or manual or backup else {}),
            })
            if (migrate or manual) and capacity_pool is None:
                ports["target" if endpoint == target_endpoint else "source" if endpoint == source_endpoint else "third"] = started_port
                attempt_logs.append(process_log_path(proc.pid))
            return proc, started_port

        # The fixture's reserved pool admits only one normal intent. Stage three
        # independent one-step Sagas without capacity gating for the generic worker.
        claim_config = dict(versions="2", capacity_pool="disabled") if claim_fairness else {}
        proc, port = boot(**claim_config)

        def call(operation, body="", auth=token, **headers):
            return request(port, f"/serial/{operation}", body, auth, **headers)

        def progress(**headers):
            expect(call("tick", **headers), (200, b"PROGRESSED"))

        tick_parent = f"00-{'e' * 32}-{'f' * 16}-01"

        def client_contexts():
            return [line.split()[1:] for line in process_log(proc.pid).splitlines()
                    if line.startswith("SERIAL_HTTP_CONTEXT ")]

        def restored_tick():
            restored = [line.split()[1:] for line in process_log(proc.pid).splitlines()
                        if line.startswith("SERIAL_HTTP_RESTORED ")]
            trace, span, parent = restored[-1]
            expect((trace, parent), ("e" * 32, "f" * 16))
            expect(len(span), 16)
            expect(span != parent, True)

        def make_due():
            coordinator("""
                UPDATE ns_serial_saga_intent i SET due_ms=0 FROM ns_serial_saga s
                WHERE s.current_invocation=i.invocation_id;
            """)

        if transaction_boundaries:
            plan = json.dumps(dict(migrationId="serial-boundaries", source=source_endpoint, target=target_endpoint,
                                   scope=dict(namespace="serial-fixture", tenant="local", caller="checkout"),
                                   legacyCommandScopes=["checkout"], capacityPool="serial-fixture"))
            _, target_port = boot(target_uri, target_endpoint)
            status, saga = call("start", json.dumps(dict(key="original", version=1, input="order-7")))
            expect(status, 200)
            expect(call("move-prepare", plan, operator), (200, b"PREPARED"))
            expect(request(target_port, "/serial/move-reserve", plan, operator), (200, b"RESERVED"))
            snapshot = """SELECT (SELECT jsonb_agg(b) FROM ns_saga_start b),
                (SELECT jsonb_agg(s) FROM ns_serial_saga s),
                (SELECT jsonb_agg(i) FROM ns_serial_saga_intent i),
                (SELECT jsonb_agg(p) FROM ns_serial_saga_pending_capacity p),
                (SELECT jsonb_agg(w) FROM ns_serial_saga_worker_capacity w),
                (SELECT jsonb_agg(c) FROM ns_serial_saga_scope_capacity c),
                (SELECT jsonb_agg(m) FROM ns_serial_saga_cutover m);"""

            def probe(at, expected):
                before = coordinator(snapshot), target(snapshot), control_reads.copy()
                expect(request(at, "/serial/move-boundaries", plan, operator), (200, expected))
                expect((coordinator(snapshot), target(snapshot), control_reads), before)
                expect(traffic, Counter())
                for participant in (stock, payment):
                    expect(participant("SELECT count(*) FROM serial_fixture_effect;"), "0")

            pending = """SELECT invocation_id FROM ns_serial_saga_intent WHERE operation='reserve'
                         AND attempt=0 AND lease_until_ms IS NULL AND result_json IS NULL;"""
            invocation = coordinator(pending)
            assert invocation
            probe(port, b"BOTH_REJECTED")
            probe(target_port, b"PLAIN_REJECTED")
            expect(call("move-freeze", plan, operator)[0], 200)
            port = target_port
            expect(call("move-activate", plan, operator)[0], 200)
            expect(target(pending), invocation)
            probe(port, b"BOTH_REJECTED")
            progress()
            expect(call("result", json.dumps(evidence["reserve"])), (200, b"DUPLICATE"))
            expect(call("status", saga), (200, b"WAITING|1|capture"))
            expect(order, [("/serial/dispatch", "reserve")])
            expect(stock("SELECT invocation_id FROM serial_fixture_effect;"), invocation)
            expect(target("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            print("DC-42/DC-54 Serial Saga PASS: standalone APIs reject JOIN before callbacks; original intent moves and runs once")
            return

        if claim_fairness:
            for key in ("first", "second", "healthy"):
                expect(call("start", json.dumps(dict(key=key, version=2, input=key)))[0], 200)
            tied = claim_fairness == "deferred"
            coordinator("""
                UPDATE ns_serial_saga_intent i SET due_ms=CASE
                    WHEN :'tied'='yes' OR b.start_key='first' THEN 0 WHEN b.start_key='second' THEN 1 ELSE 2 END
                FROM ns_saga_start b WHERE b.saga_id=i.saga_id;
                CREATE TABLE claim_rank AS SELECT invocation_id,
                    row_number() OVER (ORDER BY due_ms,invocation_id) AS position FROM ns_serial_saga_intent;
                CREATE SEQUENCE first_failed;
                CREATE SEQUENCE second_failed;
                CREATE TABLE claim_order(first_seen boolean, second_seen boolean);
                CREATE FUNCTION fail_serial_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE rank_no bigint;
                BEGIN
                    SELECT position INTO STRICT rank_no FROM claim_rank WHERE invocation_id=OLD.invocation_id;
                    IF rank_no=1 THEN
                        PERFORM nextval('first_failed');
                        RAISE EXCEPTION 'first persistent claim failure';
                    ELSIF rank_no=2 THEN
                        PERFORM nextval('second_failed');
                        RAISE EXCEPTION 'second persistent claim failure';
                    END IF;
                    INSERT INTO claim_order SELECT a.is_called,b.is_called FROM first_failed a,second_failed b;
                    RETURN NEW;
                END $$;
            """, tied="yes" if tied else "no")
            trigger = ("CONSTRAINT TRIGGER fail_serial_claim AFTER UPDATE ON ns_serial_saga_intent "
                       "DEFERRABLE INITIALLY DEFERRED" if tied else
                       "TRIGGER fail_serial_claim BEFORE UPDATE OF attempt ON ns_serial_saga_intent")
            coordinator(f"""
                CREATE {trigger}
                    FOR EACH ROW WHEN (NEW.attempt>OLD.attempt) EXECUTE FUNCTION fail_serial_claim();
            """)
            first, second, healthy = coordinator("""
                SELECT invocation_id FROM ns_serial_saga_intent ORDER BY due_ms,invocation_id;
            """).splitlines()
            pending = """SELECT to_jsonb(s),to_jsonb(i) FROM ns_serial_saga s
                         JOIN ns_serial_saga_intent i USING(saga_id)
                         WHERE i.invocation_id<>:'healthy' ORDER BY invocation_id;"""
            original = coordinator(pending, healthy=healthy)
            completed = """SELECT i.invocation_id FROM ns_serial_saga s JOIN ns_serial_saga_intent i USING(saga_id)
                           WHERE s.state='SUCCEEDED' AND i.attempt=1 AND i.succeeded AND i.lease_until_ms IS NULL;"""
            effects = "SELECT invocation_id FROM serial_fixture_effect WHERE operation='capture-v2';"
            worker, _ = boot(auto=True, **claim_config)
            wait_for(lambda: coordinator("SELECT a.is_called,b.is_called FROM first_failed a,second_failed b;"),
                     lambda seen: seen == "t|t", "continuous Saga worker reaches both failing claim UPDATEs")
            wait_for(lambda: coordinator(completed), lambda rows: rows == healthy,
                     "third Saga completes while both earlier claims still fail")
            expect(coordinator("SELECT * FROM claim_order;"), "t|t")
            expect(coordinator(pending, healthy=healthy), original)
            expect(payment(effects), healthy)
            expect(order, [("/serial/dispatch", "capture-v2")])

            coordinator("DROP TRIGGER fail_serial_claim ON ns_serial_saga_intent;")
            expected = sorted([first, second, healthy])
            wait_for(lambda: sorted(coordinator(completed).splitlines()), lambda rows: rows == expected,
                     "same Saga worker completes both repaired invocations")
            expect(worker.poll(), None)
            expect(sorted(payment(effects).splitlines()), expected)
            expect(order, [("/serial/dispatch", "capture-v2")] * 3)
            expect(sorted(wires), expected)
            print(f"Serial Saga claim fairness PASS (deferred={tied}): two failures bypassed, three dispatched once")
            return

        if nested_trace:
            old = json.dumps(dict(key="without-trace", version=1, input="order-7"))
            status, original = call("start", old)
            expect(status, 200)
            progress()
            expect(coordinator("SELECT trace_id IS NULL FROM ns_serial_saga;"), "t")
            stop(proc)
            proc, port = boot(versions="1,2")
            for i, method in enumerate(("dispatch", "query")):
                parent = str(i + 1) * 32
                wire = json.dumps(dict(key=f"outer-{i}", version=2, input="other-order"))
                expect(call("start", wire, traceparent=f"00-{parent}-{'b' * 16}-01")[0], 200)
                start_span = coordinator("SELECT start_span_id FROM ns_serial_saga WHERE trace_id=:'id';", id=parent)
                expect(len(start_span), 16)
                coordinator("""UPDATE ns_serial_saga_intent SET due_ms=CASE WHEN operation='capture-v2' THEN 0 ELSE 1 END
                               WHERE result_json IS NULL;""")
                expect(call("nested-tick", "", operator, traceparent=tick_parent), (200, b"PROGRESSED"))
                inner, outer = delivery_traces[-2:]
                expect(inner[:2], ("/serial/" + method, "capture"))
                expect(outer[:2], ("/serial/dispatch", "capture-v2"))
                expect("traceparent" in {k.lower() for k in inner[2]}, False)
                headers = {k.lower(): v for k, v in outer[2].items()}
                expect(headers["traceparent"].split("-")[1], parent)
                logical = [line.split()[1:] for line in process_log(proc.pid).splitlines()
                           if line.startswith("SERIAL_TRANSPORT_CONTEXT ")]
                expect(len(logical), i + 1)
                trace, local_span, root = logical[-1]
                expect(trace, parent)
                expect(root, coordinator("SELECT start_span_id FROM ns_serial_saga WHERE trace_id=:'trace';", trace=trace))
                expect(len({local_span, root, headers["traceparent"].split("-")[2]}), 3)
                logs = [line.split() for line in process_log(proc.pid).splitlines() if line.startswith("SERIAL_HTTP_END ")]
                expect(logs[-2][-2:], ["null", "null"])
                expect(logs[-1][-2:], [parent, headers["traceparent"].split("-")[2]])
                contexts = client_contexts()
                expect(len(contexts), 2 * (i + 1))
                expect(contexts[-2:], [[method, "null", "null", "null"],
                                       ["dispatch", parent, logs[-1][-1], start_span]])
                restored_tick()
            expect(call("start", old), (200, original))
            expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
            expect(coordinator("SELECT attempt,succeeded FROM ns_serial_saga_intent WHERE operation='capture';"), "2|t")
            print("N12-05 nested Saga PASS: untraced dispatch and query isolated; outer trace restored")
            return

        if pool_race:
            binding = "SELECT coalesce(pool,'disabled') FROM ns_serial_saga_scope_capacity;"
            expect(call("tick"), (200, b"IDLE"))
            expect(coordinator(binding), "")
            peer_proc, peer_port = boot(capacity_pool="disabled")
            candidates = {"serial-fixture": port, "disabled": peer_port}
            barrier = threading.Barrier(2)

            def launch(pool):
                wire = json.dumps(dict(key=pool, version=1, input="order-7"))
                barrier.wait(timeout=5)
                return request(candidates[pool], "/serial/start", wire, token)

            with ThreadPoolExecutor(2) as batch:
                replies = dict(zip(candidates, batch.map(launch, candidates)))
            winner = coordinator(binding)
            loser, = candidates.keys() - {winner}
            expect(replies[winner][0], 200)
            expect(replies[loser], (409, b"FENCED"))
            expect(coordinator("SELECT start_key FROM ns_saga_start;"), winner)
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_pending_capacity;"),
                   "0" if winner == "disabled" else "1")
            expect(request(candidates[loser], "/serial/tick", "", token), (409, b"FENCED"))
            kill(proc)
            kill(peer_proc)
            proc, port = boot(capacity_pool=winner)
            expect(call("start-status", winner), replies[winner])
            coordinator("DELETE FROM ns_serial_saga_scope_capacity;")
            expect(call("tick"), (409, b"FENCED"))
            expect(coordinator(binding), "")
            expect(traffic, Counter())
            coordinator("INSERT INTO ns_serial_saga_scope_capacity VALUES ('serial-fixture','local','checkout',"
                        + ("NULL" if winner == "disabled" else "'serial-fixture'") + ");")
            progress()
            expect(traffic[("/serial/dispatch", "reserve")], 1)
            print("DC-18 scope PASS: one first writer, no implicit legacy rebinding, original permit after restart")

            race_uri, race_sql = stack.enter_context(database("coordinator"))
            install(race_sql)
            race_sql("""
                CREATE TABLE fixture_scope_gate(id integer PRIMARY KEY);
                INSERT INTO fixture_scope_gate VALUES (1);
                CREATE SEQUENCE scope_insert_attempt;
                CREATE TABLE fixture_scope_effect(attempt bigint NOT NULL);
                CREATE FUNCTION witness_scope_insert() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_scope_effect VALUES (nextval('scope_insert_attempt'));
                    PERFORM id FROM fixture_scope_gate;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER witness_scope_insert BEFORE INSERT ON ns_serial_saga_scope_capacity
                    FOR EACH ROW EXECUTE FUNCTION witness_scope_insert();
            """)
            writers = [boot(race_uri, capacity_pool="disabled")[1] for _ in range(2)]
            expect(race_sql(binding), "")
            keys = ("scope-left", "scope-right")
            starts = [json.dumps(dict(key=key, version=1, input="order-7")) for key in keys]
            with ThreadPoolExecutor(2) as batch:
                with _hold_fixture_lock(race_sql, """
                    LOCK TABLE fixture_scope_gate IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
                """.strip(), "first unpooled scope inserts") as blocked:
                    pending = [batch.submit(request, at, "/serial/start", wire, token)
                               for at, wire in zip(writers, starts)]
                    blocked(2)
                    # The helper counts transitive blockers too. Both backends must be inside the trigger.
                    expect(race_sql("""
                        SELECT count(DISTINCT pid) FROM pg_locks
                        WHERE database=(SELECT oid FROM pg_database WHERE datname=current_database())
                          AND relation='fixture_scope_gate'::regclass AND mode='AccessShareLock' AND NOT granted;
                    """), "2")
                results = [future.result(timeout=10) for future in pending]
            expect([status for status, _ in results], [200, 200])
            expect(len({body for _, body in results}), 2)

            def check_scope_race():
                expect(race_sql("SELECT last_value,is_called FROM scope_insert_attempt;"), "2|t")
                expect(race_sql("SELECT count(*) FROM fixture_scope_effect;"), "1")
                expect(race_sql(binding), "disabled")
                expect(race_sql("""
                    SELECT start_key,replace(saga_id::text,'-','') FROM ns_saga_start ORDER BY start_key;
                """), "\n".join(f"{key}|{body.decode()}" for key, (_, body) in zip(keys, results)))
                expect(race_sql("""
                    SELECT (SELECT count(*) FROM ns_serial_saga), (SELECT count(*) FROM ns_serial_saga_intent),
                           (SELECT count(*) FROM ns_serial_saga_pending_capacity);
                """), "2|2|0")

            check_scope_race()
            for at, wire, result in zip(reversed(writers), starts, results):
                expect(request(at, "/serial/start", wire, token), result)
            check_scope_race()
            print("DC-18 scope PASS: two unpooled starts, one committed binding effect, stable cross-instance replay")
            return
        if version_rollout:
            v1 = json.dumps(dict(key="original-v1", version=1, input="order-v1"))
            v2 = json.dumps(dict(key="new-v2", version=2, input="order-v2"))
            status, old_key = call("start", v1)
            expect(status, 200)
            progress()
            progress()  # Capture commits; the relay's mismatched reply cannot settle it.
            original_result = json.dumps(evidence["capture"])
            pending = "SELECT invocation_id,attempt,result_json IS NULL FROM ns_serial_saga_intent WHERE operation='capture';"
            original = evidence["capture"]["ref"]["invocationId"]
            expect(coordinator(pending), f"{original}|1|t")
            stop(proc)

            proc, port = boot(versions="2")
            expect(call("start", v1), (200, old_key))
            expect(call("start", v1.replace('"version": 1', '"version": 2')), (409, b"CONFLICT"))
            make_due()
            prior_traffic = traffic.copy()
            progress()
            expect(call("status", old_key), (200, b"NEEDS_ATTENTION|1|capture"))
            expect(call("result", original_result), (503, b"DEFINITION_UNAVAILABLE"))
            expect(coordinator(pending), f"{original}|1|t")
            expect(traffic, prior_traffic)

            status, new_key = call("start", v2)
            expect(status, 200)
            progress()
            expect(call("status", new_key), (200, b"SUCCEEDED|2|"))
            expect(traffic, prior_traffic + Counter({("/serial/dispatch", "capture-v2"): 1}))
            stop(proc)

            proc, port = boot(versions="1,2")
            expect(call("start", v1), (200, old_key))
            expect(call("start", v2), (200, new_key))
            before_settle = traffic.copy()
            expect(call("result", original_result), (200, b"APPLIED"))
            expect(traffic, before_settle)
            expect(call("status", old_key), (200, b"COMPENSATING|1|refund"))
            for _ in range(3):
                make_due()
                progress()
            expect(call("result", original_result), (200, b"DUPLICATE"))
            expect(call("status", old_key), (200, b"COMPENSATED|1|"))
            expect(order[-3:], [("/serial/dispatch", "refund"), ("/serial/query", "refund"),
                                ("/serial/dispatch", "release")])
            expect(payment("SELECT operation,count(*) FROM serial_fixture_effect GROUP BY operation ORDER BY operation;"),
                   "capture|1\ncapture-v2|1\nrefund|1")
            expect(stock("SELECT operation,count(*) FROM serial_fixture_effect GROUP BY operation ORDER BY operation;"),
                   "release|1\nreserve|1")
            print("DC-10 serial Saga version rollout PASS: missing v1 fences transport; v2 completes; restored v1 settles original capture")
            return

        if interruption:
            status, saga = call("start", json.dumps(dict(key="transport-interruption", version=1, input="order-7")),
                                traceparent=f"00-{trace_id}-{'b' * 16}-01")
            expect(status, 200)
            start_span = coordinator("SELECT start_span_id FROM ns_serial_saga;")
            expect(len(start_span), 16)
            progress()  # Complete inventory before starting the capture exchange.
            if cancellation_drift:
                coordinator("""
                    CREATE SEQUENCE changed_cancelled_lease;
                    CREATE FUNCTION shorten_cancelled_lease() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE ns_serial_saga_intent SET lease_until_ms=1,due_ms=1
                        WHERE invocation_id=OLD.invocation_id AND attempt=OLD.attempt AND operation='capture';
                        IF FOUND THEN PERFORM nextval('changed_cancelled_lease'); END IF;
                        RETURN NULL;
                    END $$;
                    CREATE :kind TRIGGER shorten_cancelled_lease :phase DELETE ON ns_serial_saga_worker_capacity
                        :timing FOR EACH ROW EXECUTE FUNCTION shorten_cancelled_lease();
                """, kind="CONSTRAINT" if cancellation_drift == "deferred" else "",
                    phase="AFTER" if cancellation_drift == "deferred" else "BEFORE",
                    timing="DEFERRABLE INITIALLY DEFERRED" if cancellation_drift == "deferred" else "")
            if interruption == "CANCELLED":
                stop(proc)
                proc, port = boot(auto=True)

            def diagnostics(pid, method, outcome):
                prefix = f"SERIAL_HTTP_END {method} {outcome} "
                rows = [line.split() for line in process_log(pid).splitlines() if line.startswith(prefix)]
                return rows[-1] if rows else None

            invocation = """SELECT invocation_id,attempt,due_ms,lease_until_ms,result_json IS NULL
                            FROM ns_serial_saga_intent WHERE operation='capture';"""
            with ThreadPoolExecutor(max_workers=1) as pool:
                tick = pool.submit(progress) if interruption != "CANCELLED" else None
                try:
                    expect(capture_committed.wait(timeout=6), True)
                    before = coordinator(invocation)
                    expect(before.split("|")[-1], "t")
                    expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
                    if interruption == "CANCELLED":
                        expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "1")
                        expect(call("worker-stop"), (401, b"UNAUTHORIZED"))
                        expect(call("worker-stop", auth=operator), (200, b"STOPPED"))
                        if cancellation_drift:
                            # The sequence survives rollback. The permit must survive until expiry.
                            expect(coordinator("SELECT last_value,is_called FROM changed_cancelled_lease;"), "1|t")
                            expect(coordinator(invocation), before)
                            expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "1")
                            coordinator("DROP TRIGGER shorten_cancelled_lease ON ns_serial_saga_worker_capacity;")
                        else:
                            expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
                    expected = "TIMEOUT" if interruption == "CLIENT_TIMEOUT" else interruption
                    event = wait_for(lambda: diagnostics(proc.pid, "dispatch", expected), bool,
                                     f"Saga HTTP reports {interruption}")
                    if tick is not None:
                        tick.result(timeout=8)
                    if interruption == "CANCELLED":
                        expect(coordinator(invocation), before)
                finally:
                    release_capture.set()
            _, _, _, duration, observed, first_span = event
            assert int(duration) >= 0
            expect(observed, trace_id)
            expect(client_contexts()[-1], ["dispatch", trace_id, first_span, start_span])
            expect(call("status", saga), (200, b"WAITING|1|capture"))
            expect(coordinator(invocation).split("|")[-1], "t")
            if interruption == "CLIENT_TIMEOUT":
                now = int(coordinator("SELECT (extract(epoch FROM clock_timestamp()) * 1000)::bigint;"))
                assert now < int(before.split("|")[3]), "Saga lease expired before the client-local timeout"
            expect(order.count(("/serial/dispatch", "capture")), 1)
            expect(order.count(("/serial/query", "capture")), 0)
            stop(proc)
            proc, port = boot()
            if interruption == "CANCELLED":
                expect(call("tick"), (200, b"IDLE"))
                expect(coordinator(invocation), before)
            coordinator("""UPDATE ns_serial_saga_intent SET due_ms=1,lease_until_ms=1 WHERE operation='capture';
                           UPDATE ns_serial_saga_worker_capacity SET lease_until_ms=1;""")
            progress(traceparent=tick_parent)
            restored_tick()
            query_headers = {k.lower(): v for k, v in delivery_traces[-1][2].items()}
            expect(delivery_traces[-1][:2], ("/serial/query", "capture"))
            query_span = query_headers["traceparent"].split("-")[2]
            expect(query_span != first_span, True)
            expect(client_contexts(), [["query", trace_id, query_span, start_span]])
            expect(coordinator("SELECT trace_id,start_span_id FROM ns_serial_saga;"), f"{trace_id}|{start_span}")
            if late_after_stop:
                expect(call("status", saga), (200, b"WAITING|1|capture"))
                expect(coordinator(invocation).split("|")[:2], [before.split("|")[0], "2"])
                coordinator("UPDATE ns_serial_saga_intent SET due_ms=0,deadline_ms=1 WHERE operation='capture';")
                progress()
                expect(call("status", saga), (200, b"NEEDS_ATTENTION|1|capture"))
                expect(call("tick"), (200, b"IDLE"))
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_intent WHERE direction='COMPENSATION';"), "0")
                late = json.dumps(evidence["capture"])
                expect(call("result", late), (200, b"APPLIED"))
                expect(call("result", late), (200, b"DUPLICATE"))
                expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_intent WHERE operation='refund';"), "1")
                expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "COMPENSATION")
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
                expect(order, [("/serial/dispatch", "reserve"), ("/serial/dispatch", "capture"),
                               ("/serial/query", "capture")])
                expect(payment("SELECT operation,count(*) FROM serial_fixture_effect GROUP BY operation;"), "capture|1")
                print("DC-05/DC-17 PASS: stopped worker released slot; query miss reconciled by one late capture")
                # Other owners hold all physical slots. The refund is due but must not
                # consume its pending reservation or attempt until a slot is available.
                coordinator("""
                    INSERT INTO ns_serial_saga_worker_capacity(scope,invocation_id,lane,attempt,lease_until_ms)
                    SELECT 'serial-fixture','other-'||lane,lane,1,253402300799000
                    FROM unnest(ARRAY['NORMAL','RESULT','COMPENSATION']) AS lanes(lane);
                """)
                owners = """SELECT invocation_id,token,lease_until_ms FROM ns_serial_saga_worker_capacity
                            WHERE invocation_id IN ('other-NORMAL','other-RESULT') ORDER BY invocation_id;"""
                foreign = coordinator(owners)
                expect(len(foreign.splitlines()), 2)
                refund_pending = """
                    SELECT i.invocation_id,i.attempt,i.lease_until_ms IS NULL,p.lane
                    FROM ns_serial_saga_intent i JOIN ns_serial_saga_pending_capacity p USING(invocation_id)
                    WHERE i.operation='refund';
                """
                pending = coordinator(refund_pending)
                expect(pending.split("|")[1:], ["0", "t", "COMPENSATION"])
                expect(call("tick"), (200, b"IDLE"))
                before_pause = traffic.copy()
                for restart in range(2):
                    stop(proc)
                    proc, port = boot(auto=True)
                    log = process_log_path(proc.pid)
                    wait_for(lambda: log.read_text().splitlines(), lambda lines: "SERIAL_SAGA_WORKER_PAUSED" in lines,
                             "due refund reports physical worker exhaustion")
                    expect("SERIAL_SAGA_STORAGE_PAUSED" in log.read_text(), False)
                    expect(call("result", late), (200, b"DUPLICATE"))
                    expect(coordinator(refund_pending), pending)
                    expect(coordinator(owners), foreign)
                    expect(traffic, before_pause)
                    if restart == 0:
                        expect(call("worker-stop", auth=operator), (200, b"STOPPED"))
                try:
                    expect(coordinator("""DELETE FROM ns_serial_saga_worker_capacity
                                          WHERE invocation_id='other-COMPENSATION' RETURNING lane;"""), "COMPENSATION")
                    expect(refund_committed.wait(timeout=6), True)
                    expect(coordinator("""SELECT lane,attempt FROM ns_serial_saga_worker_capacity
                                          WHERE invocation_id=:'id';""", id=pending.split("|")[0]), "COMPENSATION|1")
                    # The callback settles the original invocation while its HTTP reply is still held.
                    refund = json.dumps(evidence["refund"])
                    expect(call("result", refund), (200, b"APPLIED"))
                    expect(call("result", refund), (200, b"DUPLICATE"))
                    refund_sql = """SELECT invocation_id,attempt,succeeded,result_json FROM ns_serial_saga_intent
                                    WHERE operation='refund';"""
                    settled = coordinator(refund_sql)
                    expect(settled.split("|", 3)[:3], [pending.split("|")[0], "1", "t"])
                    expect(call("worker-stop", auth=operator), (200, b"STOPPED"))
                    wait_for(lambda: diagnostics(proc.pid, "dispatch", "CANCELLED"), bool,
                             "refund HTTP cancelled after callback settlement")
                    expect(coordinator(owners), foreign)
                    expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "2")
                finally:
                    release_old_reply.set()
                stop(proc)
                proc, port = boot()
                expect(call("status", saga), (200, b"COMPENSATING|1|release"))
                contrary = json.loads(refund)
                contrary["result"]["succeeded"] = False
                expect(call("result", json.dumps(contrary)), (409, b"CONFLICT"))
                expect(call("result", refund), (200, b"DUPLICATE"))
                expect(coordinator(refund_sql), settled)
                progress()
                expect(call("status", saga), (200, b"COMPENSATED|1|"))
                expect(call("result", late), (200, b"DUPLICATE"))
                expect(call("tick"), (200, b"IDLE"))
                expect(coordinator(owners), foreign)
                expect(coordinator(refund_sql), settled)
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "2")
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_pending_capacity;"), "0")
                expect(traffic, before_pause + Counter({("/serial/dispatch", "refund"): 1,
                                                        ("/serial/dispatch", "release"): 1}))
                expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
                expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "1")
                print("DC-18/DC-05/DC-39 PASS: saturated worker alerted, late refund survived cancellation and restart")
                return
            after = diagnostics(proc.pid, "query", "MATCHED")
            assert after is not None
            expect(after[-2], trace_id)
            assert after[-1] != first_span
            for index, (_, operation, headers) in enumerate(item for item in delivery_traces if item[1] == "capture"):
                expect(operation, "capture")
                expect({name.lower(): value for name, value in headers.items()}["traceparent"].split("-")[2],
                       first_span if index == 0 else after[-1])
            expect(order.count(("/serial/dispatch", "capture")), 1)
            expect(order.count(("/serial/query", "capture")), 1)
            expect(coordinator("SELECT attempt,succeeded FROM ns_serial_saga_intent WHERE operation='capture';"), "2|t")
            expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            print(f"DC-05/N12-05 Saga HTTP {interruption} PASS: original capture queried once after restart")
            return

        if late_reconciliation or recovery_race:
            start_wire = json.dumps(dict(key="late-reconciliation", version=1, input="order-7"))
            started = call("start", start_wire)
            expect(started[0], 200)
            saga = started[1].decode()
            progress()
            progress()  # Capture committed remotely; the relay mismatched its reply.
            capture = json.dumps(evidence["capture"])
            expect(call("status", saga), (200, b"WAITING|1|capture"))
            # Arm a short deadline on the locked row. The callback must wait for the
            # new version, then cross its deadline inside the deferred result write.
            coordinator("""
                CREATE SEQUENCE crossed_deadline;
                CREATE FUNCTION stall_capture() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE cutoff timestamptz := to_timestamp(NEW.deadline_ms/1000.0);
                BEGIN
                    IF clock_timestamp()<cutoff THEN
                        PERFORM pg_sleep_until(cutoff+interval '1 millisecond');
                        PERFORM nextval('crossed_deadline');
                    END IF;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER stall_capture AFTER UPDATE OF result_json ON ns_serial_saga_intent
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (NEW.operation='capture') EXECUTE FUNCTION stall_capture();
            """)
            if recovery_race:
                # Exhaust the original policy without changing its definition. Both
                # writers must preserve this stop even if the deferred UPDATE expires.
                coordinator("""
                    UPDATE ns_serial_saga_intent SET attempt=attempt_limit,due_ms=0
                    WHERE operation='capture' AND attempt=1 AND result_json IS NULL;
                """)
                progress()
                expect(call("status", saga), (200, b"NEEDS_ATTENTION|1|capture"))
                revision = int(coordinator("SELECT revision FROM ns_serial_saga WHERE stop_reason='ATTEMPTS_EXHAUSTED';"))
                wire = json.dumps(dict(evidence["capture"], commandId="recover-capture",
                                       expectedRevision=revision, evidenceId="capture-proof"))
                _, other = boot()
                managed_first = recovery_race == "recovery-first"
                writers = [(port, "/serial/recover", wire, operator), (other, "/serial/result", capture, token)]
                if not managed_first:
                    writers.reverse()
                with ThreadPoolExecutor(2) as pool:
                    with _hold_fixture_lock(coordinator, """
                        UPDATE ns_serial_saga_intent SET deadline_ms=
                            floor(extract(epoch FROM clock_timestamp())*1000)::bigint+2000
                        WHERE operation='capture' AND result_json IS NULL;
                        SELECT pg_backend_pid() FROM ns_serial_saga FOR UPDATE;
                    """.strip(), recovery_race, commit_on_release=True) as blocked:
                        first = pool.submit(request, *writers[0])
                        blocked(1)
                        second = pool.submit(request, *writers[1])
                        blocked(2)
                    replies = first.result(timeout=6), second.result(timeout=6)
                receipt, callback = replies if managed_first else replies[::-1]
                expect(callback, (200, b"DUPLICATE" if managed_first else b"APPLIED"))
                expect(receipt[0], 200)
                expect(json.loads(receipt[1])["decision"], "APPLIED" if managed_first else "CONFLICT")
                expect(coordinator("SELECT last_value,is_called FROM crossed_deadline;"), "1|t")
                expect(call("recover-status", wire, operator), receipt)
                expect(call("recover", wire, operator), receipt)
                expect(call("result", capture), (200, b"DUPLICATE"))
                expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
                expect(coordinator("""
                    SELECT revision,stop_reason,
                        (SELECT count(*) FROM ns_serial_saga_recovery_evidence),
                        (SELECT count(*) FROM nd_management_command JOIN nd_management_audit USING(receipt_id)
                         WHERE nd_management_command.command_id='recover-capture'),
                        (SELECT count(*) FROM ns_serial_saga_intent WHERE operation='refund' AND attempt=0),
                        (SELECT count(*) FROM ns_serial_saga_pending_capacity WHERE lane='COMPENSATION')
                    FROM ns_serial_saga;
                """), f"{revision+1}|ATTEMPTS_EXHAUSTED|{int(managed_first)}|1|1|1")
                print(f"DC-39 {recovery_race} PASS: deferred expiry preserves original stop and one refund")
                return
            with ThreadPoolExecutor(1) as pool:
                with _hold_fixture_lock(coordinator, """
                    UPDATE ns_serial_saga_intent SET due_ms=0,
                        deadline_ms=floor(extract(epoch FROM clock_timestamp())*1000)::bigint+1000
                    WHERE operation='capture' AND attempt=1 AND result_json IS NULL;
                    SELECT pg_backend_pid();
                """.strip(), "capture deadline handoff", commit_on_release=True) as blocked:
                    callback = pool.submit(call, "result", capture)
                    blocked(1)
                expect(callback.result(timeout=5), (200, b"APPLIED"))
            expect(coordinator("SELECT last_value,is_called FROM crossed_deadline;"), "1|t")
            expect(coordinator("SELECT stop_reason FROM ns_serial_saga;"), "DEADLINE")
            expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
            expect(call("result", capture), (200, b"DUPLICATE"))
            progress()  # Lose the refund reply too. Expiry is not proof of failure.
            refund = json.dumps(evidence["refund"])
            coordinator("UPDATE ns_serial_saga_intent SET due_ms=0,deadline_ms=1 WHERE operation='refund';")
            progress()
            expect(call("status", saga), (200, b"NEEDS_ATTENTION|1|refund"))
            expect(call("tick"), (200, b"IDLE"))
            expect(coordinator("""
                SELECT i.attempt,i.result_json IS NULL,s.attention_reason,
                    (SELECT count(*) FROM ns_serial_saga_intent WHERE operation='release')
                FROM ns_serial_saga s JOIN ns_serial_saga_intent i ON i.invocation_id=s.current_invocation;
            """), "1|t|DEADLINE|0")
            snapshot = """
                SELECT to_jsonb(s),(SELECT jsonb_agg(i ORDER BY invocation_id) FROM ns_serial_saga_intent i),
                       (SELECT count(*) FROM ns_serial_saga_pending_capacity)
                FROM ns_serial_saga s;
            """
            waiting = coordinator(snapshot)
            coordinator("""
                CREATE SEQUENCE changed_release;
                CREATE FUNCTION corrupt_release() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga_intent SET attempt=1 WHERE operation='release';
                    IF FOUND THEN PERFORM nextval('changed_release'); END IF;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER corrupt_release AFTER UPDATE OF revision ON ns_serial_saga
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION corrupt_release();
            """)
            expect(call("result", refund)[0], 500)
            expect(coordinator("SELECT last_value,is_called FROM changed_release;"), "1|t")
            expect(coordinator(snapshot), waiting)
            coordinator("DROP TRIGGER corrupt_release ON ns_serial_saga; DROP FUNCTION corrupt_release();")
            kill(proc)
            proc, port = boot()
            _, other = boot()
            with ThreadPoolExecutor(2) as pool:
                with _hold_fixture_lock(coordinator, "SELECT pg_backend_pid() FROM ns_serial_saga FOR UPDATE;",
                                        "late refund reconciliation") as blocked:
                    replies = [pool.submit(request, at, "/serial/result", refund, token) for at in (port, other)]
                    blocked(2)
                expect(sorted(job.result(timeout=5) for job in replies), [(200, b"APPLIED"), (200, b"DUPLICATE")])
            expect(call("status", saga), (200, b"COMPENSATING|1|release"))
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "COMPENSATION")
            progress()
            expect(call("status", saga), (200, b"COMPENSATED|1|"))
            final = coordinator(snapshot)
            for wire in (capture, refund):
                expect(call("result", wire), (200, b"DUPLICATE"))
            expect(call("start", start_wire), started)
            expect(call("tick"), (200, b"IDLE"))
            expect(coordinator(snapshot), final)
            expect(coordinator("""
                SELECT (SELECT count(*) FROM ns_serial_saga_pending_capacity),
                       (SELECT count(*) FROM ns_serial_saga_worker_capacity),
                       (SELECT count(*) FROM ns_serial_saga_intent
                        WHERE direction='COMPENSATION' AND succeeded AND attempt=1);
            """), "0|0|2")
            expect(order, [("/serial/dispatch", op) for op in ("reserve", "capture", "refund", "release")])
            expect(payment("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"), "capture,refund")
            expect(stock("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"), "release,reserve")
            print("DC-17/DC-05/DC-39 PASS: expiry during capture, late refund replay, one reverse compensation chain")
            return

        if result_race:
            start_wire = json.dumps(dict(key="four-way-result-race", version=1, input="order-7"))
            status, saga_ref = call("start", start_wire)
            expect(status, 200)
            saga = saga_ref.decode()
            progress()  # The next step is capture.
            query_worker, second_port = boot()

            def second(operation, body="", auth=token):
                return request(second_port, f"/serial/{operation}", body, auth)

            with ThreadPoolExecutor(4) as pool:
                old = pool.submit(call, "tick")
                try:
                    expect(capture_committed.wait(timeout=6), True)
                    capture = json.dumps(evidence["capture"])
                    coordinator("""
                        BEGIN;
                        UPDATE ns_serial_saga_worker_capacity SET lease_until_ms=1
                        WHERE invocation_id=(SELECT invocation_id FROM ns_serial_saga_intent WHERE operation='capture');
                        UPDATE ns_serial_saga_intent SET lease_until_ms=1,due_ms=0
                        WHERE operation='capture' AND attempt=1 AND result_json IS NULL;
                        COMMIT;
                    """)
                    query = pool.submit(second, "tick")
                    expect(query_replied.wait(timeout=6), True)
                    revision = int(coordinator("SELECT revision FROM ns_serial_saga;"))
                    cancel = json.dumps(dict(sagaId=saga, commandId="race-cancel", expectedVersion=revision,
                                             reason="customer cancelled"))

                    def cancellation():
                        return call("cancel", cancel, operator)

                    def callback():
                        return second("result", capture)

                    choices = (cancellation, callback) if result_race == "cancel-first" else (callback, cancellation)
                    with _hold_fixture_lock(coordinator, "SELECT pg_backend_pid() FROM ns_serial_saga FOR UPDATE;",
                                            "serial Saga result checkpoint") as waiting:
                        first = pool.submit(choices[0])
                        waiting(1)
                        later = pool.submit(choices[1])
                        waiting(2)
                        release_query.set()
                        waiting(3)
                        release_capture.set()
                        waiting(4)
                    replies = first.result(timeout=8), later.result(timeout=8)
                    cancel_reply, push_reply = replies if result_race == "cancel-first" else replies[::-1]
                    expect(push_reply, (200, b"APPLIED"))
                    expect(cancel_reply[0], 200)
                    expect(json.loads(cancel_reply[1])["decision"], "APPLIED" if result_race == "cancel-first" else "CONFLICT")
                    expect(query.result(timeout=8), (200, b"PROGRESSED"))
                    expect(old.result(timeout=8), (200, b"PROGRESSED"))
                finally:
                    release_capture.set()
                    release_query.set()
            cancelled = result_race == "cancel-first"
            for worker in (proc, query_worker):
                observed = [line for line in process_log(worker.pid).splitlines() if line.startswith("SERIAL_SAGA_REPLY_DISCARDED")]
                expect(observed, ["SERIAL_SAGA_REPLY_DISCARDED reason=STALE_CLAIM"])
            expect(coordinator("SELECT revision FROM ns_serial_saga;"), str(revision + (2 if cancelled else 1)))
            expect(coordinator("SELECT attempt,succeeded FROM ns_serial_saga_intent WHERE operation='capture';"), "2|t")
            expect(coordinator("SELECT conflicting_result_seen FROM ns_serial_saga_intent WHERE operation='capture';"), "f")
            expect(call("status", saga), (200, b"COMPENSATING|1|refund" if cancelled else b"WAITING|1|reject-shipment"))
            expect(call("cancel-status", cancel, operator), cancel_reply)
            expect(call("result", capture), (200, b"DUPLICATE"))
            expect(call("start", start_wire), (200, saga_ref))
            if not cancelled:
                progress()  # The uncancelled workflow rejects shipping before compensating.
            progress()  # Refund commits, but this fixture drops the reply.
            make_due()
            progress()  # Read back the original refund.
            progress()  # Release inventory.
            expect(call("status", saga), (200, b"COMPENSATED|1|"))
            expect(traffic[("/serial/dispatch", "capture")], 1)
            expect(traffic[("/serial/query", "capture")], 1)
            expect(payment("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"), "capture,refund")
            expect(stock("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"),
                   "release,reserve" if cancelled else "reject-shipment,release,reserve")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            print(f"DC-16 serial Saga {result_race} PASS: exactly one capture result despite four concurrent paths")
            return

        if compensation_query_reserve:
            def begin(key):
                status, body = call("start", json.dumps(dict(key=key, version=1, input=key)))
                expect(status, 200)
                return body.decode()

            def intent(saga, operation):
                return coordinator("""
                    SELECT invocation_id FROM ns_serial_saga_intent
                    WHERE saga_id=CAST(:'saga' AS uuid) AND operation=:'operation';
                """, saga=saga, operation=operation)

            def schedule(invocation, due):
                # Move only the original unsettled intent's due time, never synthesize a lease.
                expect(coordinator("""
                    UPDATE ns_serial_saga_intent
                    SET due_ms=CASE WHEN :'due'='now' THEN 0 ELSE deadline_ms END
                    WHERE invocation_id=:'invocation' AND attempt=1
                      AND lease_until_ms IS NULL AND result_json IS NULL AND NOT abandoned
                      AND deadline_ms > floor(extract(epoch FROM clock_timestamp())*1000)::bigint
                    RETURNING invocation_id;
                """, invocation=invocation, due=due), invocation)

            def permits():
                snapshot = coordinator("""
                    SELECT lane,invocation_id,attempt,token,lease_until_ms,
                           lease_until_ms > floor(extract(epoch FROM statement_timestamp())*1000)::bigint
                    FROM ns_serial_saga_worker_capacity WHERE scope='serial-fixture' ORDER BY lane;
                """)
                return {values[0]: values[1:] for values in (line.split("|") for line in snapshot.splitlines())}

            def revision():
                return int(coordinator("SELECT revision FROM ns_serial_saga WHERE saga_id=CAST(:'id' AS uuid);",
                                       id=compensation))

            _, normal_port = boot()
            _, forward_port = boot()
            compensation = begin("compensation-original")
            progress()  # Reserve succeeds; capture has not been dispatched.
            cancellation = json.dumps(dict(sagaId=compensation, commandId="cancel-before-capture",
                                           expectedVersion=1, reason="reserve only"))
            status, receipt = call("cancel", cancellation, operator)
            expect(status, 200)
            expect(json.loads(receipt)["decision"], "APPLIED")
            expect(call("status", compensation), (200, b"COMPENSATING|1|release"))
            progress()  # Release commits on the participant; the relay drops the result.
            undo = intent(compensation, "release")
            expect(json.loads(wires[undo])["ref"]["invocationId"], undo)
            schedule(undo, "parked")

            forward = begin("forward-blocker")
            progress()  # Reserve.
            progress()  # Capture commits, but the default mismatched response is not accepted.
            capture = intent(forward, "capture")
            schedule(capture, "parked")
            normal = begin("normal-blocker")
            reserve = intent(normal, "reserve")

            with ThreadPoolExecutor(3) as pool:
                def tick(at):
                    return pool.submit(request, at, "/serial/tick", "", token)

                def barrier(name):
                    expect(reserve_holds[name][0].wait(timeout=6), True)

                try:
                    normal_call = tick(normal_port)
                    barrier("normal-dispatch")
                    # An earlier due timestamp is not permission to reclaim an in-flight lease.
                    live = permits()
                    expect(set(live), {"NORMAL"})
                    expect(coordinator("""
                        UPDATE ns_serial_saga_intent SET due_ms=0
                        WHERE invocation_id=:'id' AND attempt=1
                          AND lease_until_ms>floor(extract(epoch FROM clock_timestamp())*1000)::bigint
                        RETURNING invocation_id;
                    """, id=reserve), reserve)
                    expect(coordinator("""
                        UPDATE ns_serial_saga_intent SET due_ms=1
                        WHERE invocation_id=:'id' AND attempt=1 AND lease_until_ms IS NULL AND result_json IS NULL
                          AND deadline_ms>floor(extract(epoch FROM clock_timestamp())*1000)::bigint
                        RETURNING invocation_id;
                    """, id=capture), capture)
                    forward_call = tick(forward_port)
                    barrier("forward-query")

                    pinned = permits()
                    expect(set(pinned), {"NORMAL", "RESULT"})
                    expect(pinned["NORMAL"], live["NORMAL"])
                    expect(pinned["NORMAL"][:2], [reserve, "1"])
                    expect(pinned["RESULT"][:2], [capture, "2"])
                    expect([row[-1] for row in pinned.values()], ["t", "t"])
                    before = revision()
                    schedule(undo, "now")
                    compensation_call = tick(port)
                    entered, release = reserve_holds["compensation-query"]
                    wait_for(lambda: entered.is_set() or compensation_call.done(), bool,
                             "Compensation query did not reach its participant")
                    if not entered.is_set():
                        raise AssertionError(f"Compensation blocked despite a free reserve: {compensation_call.result()!r}")

                    during_query = permits()
                    used = during_query.pop("COMPENSATION")
                    expect(used[:2], [undo, "2"])
                    expect(used[-1], "t")
                    expect(during_query, pinned)
                    expect(call("status", compensation), (200, b"COMPENSATING|1|release"))
                    release.set()
                    expect(compensation_call.result(timeout=8), (200, b"PROGRESSED"))
                    expect(call("status", compensation), (200, b"COMPENSATED|1|"))
                    expect(revision(), before + 1)
                    expect(coordinator("""
                        SELECT attempt,succeeded,lease_until_ms IS NULL FROM ns_serial_saga_intent
                        WHERE invocation_id=:'invocation';
                    """, invocation=undo), "2|t|t")
                    expect(call("result", json.dumps(evidence["release"])), (200, b"DUPLICATE"))
                    expect(call("status", compensation), (200, b"COMPENSATED|1|"))
                    expect(revision(), before + 1)
                    expect(permits(), pinned)
                    expect((normal_call.done(), forward_call.done()), (False, False))
                    expect(traffic[("/serial/dispatch", "release")], 1)
                    expect(traffic[("/serial/query", "release")], 1)
                    expect(stock("""
                        SELECT invocation_id,count(*) FROM serial_fixture_effect
                        WHERE operation='release' GROUP BY invocation_id;
                    """), f"{undo}|1")
                finally:
                    for _, release in reserve_holds.values():
                        release.set()
                expect(normal_call.result(timeout=8), (200, b"PROGRESSED"))
                expect(forward_call.result(timeout=8), (200, b"PROGRESSED"))
            expect(permits(), {})
            print("DC-18 serial Saga compensation query PASS: original invocation uses its reserve while NORMAL and RESULT remain held")
            return

        if sustained_seconds:
            coordinator("""
                CREATE TABLE fixture_capacity_samples(kind text,lane text,occupied int);
                CREATE FUNCTION sample_capacity() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE occupied int;
                BEGIN
                    EXECUTE format('SELECT count(*) FROM %I WHERE scope=$1',TG_TABLE_NAME)
                        INTO occupied USING NEW.scope;
                    INSERT INTO fixture_capacity_samples VALUES(TG_TABLE_NAME,NEW.lane,occupied);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER pending_sample AFTER INSERT ON ns_serial_saga_pending_capacity
                    FOR EACH ROW EXECUTE FUNCTION sample_capacity();
                CREATE TRIGGER worker_sample AFTER INSERT ON ns_serial_saga_worker_capacity
                    FOR EACH ROW EXECUTE FUNCTION sample_capacity();
            """)
            workers = [boot(auto=True) for _ in range(3)]
            running, accepted = {}, {}
            until = time.monotonic() + sustained_seconds
            def submit(at, key):
                return request(at, "/serial/start", json.dumps(dict(key=key, version=1, input=key)), token)

            with ThreadPoolExecutor(3) as pool:
                while running or time.monotonic() < until:
                    now = time.monotonic()
                    for identity, since in list(running.items()):
                        status, state = call("status", identity)
                        expect(status, 200)
                        assert now - since < 45, f"starved Saga {identity!r}: {state!r}"
                        if state == b"COMPENSATED|1|":
                            del running[identity]
                        else:
                            assert state.startswith((b"WAITING|", b"COMPENSATING|")), state
                    if len(running) < 3 and now < until:
                        key = f"sustained-{len(accepted)}"
                        replies = [f.result(timeout=10) for f in [pool.submit(submit, p, key) for _, p in workers]]
                        successes = {body for status, body in replies if status == 200}
                        for reply in replies:
                            if reply[0] != 200:
                                expect(reply, (503, b"CAPACITY"))
                        if successes:
                            expect(len(successes), 1)
                            identity = successes.pop()
                            assert identity not in accepted.values()
                            accepted[key] = identity
                            running[identity] = now
                    time.sleep(.05)
            count = len(accepted)
            assert count >= sustained_seconds // 5, f"insufficient sustained recovery progress: {count}"
            for key, identity in accepted.items():
                expect(submit(port, key), (200, identity))
            expect(coordinator("SELECT count(*) FROM ns_saga_start;"), str(count))
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_intent WHERE result_json IS NOT NULL;"), str(5 * count))
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_pending_capacity;"), "0")
            expect(coordinator("""
                SELECT count(DISTINCT (kind,lane)),bool_and(occupied BETWEEN 1 AND 3) FROM fixture_capacity_samples;
            """), "6|t")
            for store, operations in ((stock, ("reserve", "reject-shipment", "release")), (payment, ("capture", "refund"))):
                for operation in operations:
                    expect(store("SELECT count(*),count(DISTINCT saga_id) FROM serial_fixture_effect WHERE operation=:'op';",
                                 op=operation), f"{count}|{count}")
                    expect(traffic[("/serial/dispatch", operation)], count)
            for operation in ("capture", "refund"):
                assert traffic[("/serial/query", operation)] >= count
            expect([worker.poll() for worker, _ in workers], [None] * 3)
            print(f"DC-18 sustained PASS ({sustained_seconds}s): {count} compensated Sagas, three workers, bounded lanes, one effect per step")
            return

        if capacity_expiry:
            def begin(key):
                status, body = call("start", json.dumps(dict(key=key, version=1, input=key)))
                expect(status, 200)
                return body.decode()

            def schedule(saga, due, deadline=None):
                coordinator("""
                    UPDATE ns_serial_saga_intent i SET due_ms=least(CAST(:'due' AS bigint),i.deadline_ms),
                        deadline_ms=coalesce(nullif(:'deadline','')::bigint,i.deadline_ms)
                    FROM ns_serial_saga s WHERE s.saga_id=CAST(:'id' AS uuid) AND i.invocation_id=s.current_invocation;
                """, id=saga, due=due, deadline="" if deadline is None else deadline)

            # Leave an already committed final compensation awaiting its authoritative query.
            lost_release = begin("capacity-query")
            progress()
            cancel_release = json.dumps(dict(sagaId=lost_release, commandId="cancel-for-query",
                                             expectedVersion=1, reason="reserve only"))
            reply = call("cancel", cancel_release, operator)
            expect(reply[0], 200)
            expect(json.loads(reply[1])["decision"], "APPLIED")
            progress()
            expect(call("status", lost_release), (200, b"COMPENSATING|1|release"))
            schedule(lost_release, 253_402_300_799_000)
            compensation = begin("capacity-compensation")
            progress()  # reserve
            progress()  # capture; lose its response
            schedule(compensation, 0)
            progress()  # query capture
            progress()  # shipping fails; refund has a COMPENSATION reservation
            expect(call("status", compensation), (200, b"COMPENSATING|1|refund"))
            schedule(compensation, 253_402_300_799_000)
            expired = begin("capacity-expired")
            progress()  # reserve; capture now occupies the only RESULT reservation
            normal = begin("capacity-normal")
            schedule(normal, 253_402_300_799_000)
            schedule(expired, 0, deadline=1)
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity ORDER BY lane;"),
                   "COMPENSATION\nNORMAL\nRESULT")
            expect(call("tick"), (503, b"CAPACITY"))  # Nothing live is due; preserve backpressure and all rows.
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity ORDER BY lane;"),
                   "COMPENSATION\nNORMAL\nRESULT")
            _, peer = boot()
            schedule(lost_release, 1)
            expect(request(peer, "/serial/tick", "", token), (200, b"PROGRESSED"))
            expect(call("status", lost_release), (200, b"COMPENSATED|1|"))
            expect(call("cancel-status", cancel_release, operator), reply)
            expect(traffic[("/serial/dispatch", "release")], 1)
            expect(traffic[("/serial/query", "release")], 1)
            expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "1")
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity ORDER BY lane;"),
                   "COMPENSATION\nNORMAL\nRESULT")
            expect(call("status", expired), (200, b"WAITING|1|capture"))
            expect(call("tick"), (503, b"CAPACITY"))
            schedule(compensation, 2)
            cancel = json.dumps(dict(sagaId=normal, commandId="blocked-cancel", expectedVersion=0, reason="test"))
            checkpoint = (f"SELECT pg_backend_pid() FROM ns_serial_saga WHERE saga_id='{uuid.UUID(normal)}' "
                          "FOR UPDATE;")
            with _hold_fixture_lock(coordinator, checkpoint, "normal checkpoint under capacity gate") as blocked:
                with ThreadPoolExecutor(1) as pool:
                    pending_cancel = pool.submit(call, "cancel", cancel, operator)
                    blocked(1)
                    expect(pending_cancel.result(timeout=6), (503, b"CAPACITY_BUSY"))
                expect(call("cancel-status", cancel, operator), (404, b"UNKNOWN"))
                expect(coordinator("SELECT command_id FROM nd_management_command;"), "cancel-for-query")
                expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity ORDER BY lane;"),
                       "COMPENSATION\nNORMAL\nRESULT")
                # The other process must progress even while the original checkpoint remains locked.
                expect(request(peer, "/serial/tick", "", token), (200, b"PROGRESSED"))
            expect(traffic[("/serial/dispatch", "refund")], 1)
            expect(call("status", expired), (200, b"WAITING|1|capture"))
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity ORDER BY lane;"), "NORMAL\nRESULT")
            progress()  # Expiry can now reserve a compensation without consuming the protected RESULT slot.
            expect(call("status", expired), (200, b"COMPENSATING|1|release"))
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity ORDER BY lane;"), "COMPENSATION\nNORMAL")
            expect(traffic[("/serial/dispatch", "capture")], 1)
            expect(traffic[("/serial/dispatch", "reserve")], 3)
            schedule(compensation, 253_402_300_799_000)
            progress()  # Expired flow releases its own reservation.
            expect(call("status", expired), (200, b"COMPENSATED|1|"))
            schedule(compensation, 0)
            progress()  # Original refund is recovered by query, never dispatched twice.
            progress()  # Release the other reservation.
            expect(call("status", compensation), (200, b"COMPENSATED|1|"))
            expect(traffic[("/serial/query", "refund")], 1)
            expect(traffic[("/serial/dispatch", "refund")], 1)
            expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "3")
            expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "NORMAL")
            expect(call("status", normal), (200, b"WAITING|1|reserve"))
            applied = request(peer, "/serial/cancel", cancel, operator)
            expect(applied[0], 200)
            expect(json.loads(applied[1])["decision"], "APPLIED")
            expect(call("cancel-status", cancel, operator), applied)
            expect(call("cancel", cancel, operator), applied)
            expect(coordinator("SELECT count(*) FROM nd_management_command;"), "2")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_pending_capacity;"), "0")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            expect(traffic[("/serial/dispatch", "reserve")], 3)
            print("DC-18 serial Saga recovery PASS: saturated expiry cannot block an original compensation query")
            print("DC-18/DC-42 Saga gate PASS: blocked cancellation rolls back, peer refunds, original command applies once")
            print("DC-18 serial Saga saturation PASS: blocked expiry yields to work that frees recovery capacity")
            return

        start_wire = json.dumps({"key": "original", "version": 1, "input": "order-7"})
        if retry_integrity:
            drop_receipt = threading.Event()
            drop_receipt.set()
            original = call("start", start_wire, traceparent=f"00-{trace_id}-{'b' * 16}-01")
            expect(original[0], 200)
            progress()
            checkpoint = "SELECT row_to_json(s) FROM ns_serial_saga s;"
            saved = coordinator(checkpoint)
            coordinator("CREATE SEQUENCE retry_witness;")
            for attempt, mutation in enumerate((
                "NEW.attempt := 0",
                "NEW.due_ms := 0",
                "UPDATE ns_serial_saga SET trace_id=repeat('c',32)",
                "NEW.operation := 'different'",
            ), 1):
                coordinator(f"""
                    CREATE FUNCTION alter_retry() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN {mutation}; PERFORM nextval('retry_witness'); RETURN NEW; END $$;
                    CREATE TRIGGER alter_retry BEFORE UPDATE OF due_ms ON ns_serial_saga_intent
                    FOR EACH ROW WHEN (NEW.lease_until_ms IS NULL AND NEW.operation='capture')
                    EXECUTE FUNCTION alter_retry();
                """)
                expect(call("tick")[0], 500)
                expect(coordinator("SELECT last_value,is_called FROM retry_witness;"), f"{attempt}|t")
                expect(coordinator(checkpoint), saved)
                expect(coordinator("""
                    SELECT i.attempt,i.result_json IS NULL,i.due_ms=i.lease_until_ms,w.lane
                    FROM ns_serial_saga_intent i JOIN ns_serial_saga_worker_capacity w
                      USING(invocation_id,attempt,lease_until_ms) WHERE i.operation='capture';
                """), f"{attempt}|t|t|RESULT")
                expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
                kill(proc)
                coordinator("""
                    DROP TRIGGER alter_retry ON ns_serial_saga_intent;
                    DROP FUNCTION alter_retry();
                    UPDATE ns_serial_saga_worker_capacity SET lease_until_ms=1;
                    UPDATE ns_serial_saga_intent SET lease_until_ms=1,due_ms=0 WHERE operation='capture';
                """)
                proc, port = boot()
                expect(call("start", start_wire), original)
            drop_receipt.clear()
            progress()
            expect(order, [("/serial/dispatch", "reserve"), ("/serial/dispatch", "capture")] +
                   [("/serial/query", "capture")] * 4)
            expect(call("status", original[1].decode()), (200, b"WAITING|1|reject-shipment"))
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "RESULT")
            spans = [dict((k.lower(), v) for k, v in headers.items())["traceparent"].split("-")
                     for _, _, headers in delivery_traces]
            expect({parts[1] for parts in spans}, {trace_id})
            expect(len({parts[2] for parts in spans}), len(order))
            print("DC-05/18 retry integrity PASS: four rollbacks, one capture, query-only recovery with original trace")
            return
        if transition_integrity:
            original = call("start", start_wire, traceparent=f"00-{trace_id}-{'b' * 16}-01")
            expect(original[0], 200)
            saga = original[1].decode()
            snapshot = """
                SELECT to_jsonb(s), (SELECT jsonb_agg(i ORDER BY invocation_id) FROM ns_serial_saga_intent i),
                    (SELECT jsonb_agg(p ORDER BY invocation_id) FROM ns_serial_saga_pending_capacity p)
                FROM ns_serial_saga s;
            """
            lane_sql = "SELECT lane FROM ns_serial_saga_pending_capacity;"
            operations = ("reserve", "capture", "reject-shipment", "refund", "release")
            for index, operation in enumerate(operations):
                lane = ("NORMAL", "RESULT", "RESULT", "COMPENSATION", "COMPENSATION")[index]
                expect(coordinator(lane_sql), lane)
                if index in (1, 3):
                    coordinator("UPDATE ns_serial_saga_pending_capacity SET lane='NORMAL';")
                    before = coordinator(snapshot)
                    expect(call("tick")[0], 500)
                    expect(coordinator(snapshot), before)
                    expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
                    expect(len(order), index)
                    coordinator(f"UPDATE ns_serial_saga_pending_capacity SET lane='{lane}';")
                progress()
                expect(order[-1], ("/serial/dispatch", operation))
                wire = json.dumps(evidence[operation])
                before = coordinator(snapshot)
                mutations = [
                    "UPDATE ns_serial_saga SET trace_id=repeat('d',32)",
                    f"UPDATE ns_serial_saga_intent SET succeeded=NOT succeeded WHERE operation='{operation}'",
                ]
                if index + 1 < len(operations):
                    mutations += [
                        "UPDATE ns_serial_saga_intent SET attempt=1 WHERE invocation_id=NEW.current_invocation",
                        "UPDATE ns_serial_saga_pending_capacity SET lane='NORMAL'",
                        "DELETE FROM ns_serial_saga_pending_capacity",
                    ]
                for mutation in mutations:
                    coordinator(f"""
                        CREATE FUNCTION alter_transition() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN {mutation}; RETURN NEW; END $$;
                        CREATE TRIGGER alter_transition AFTER UPDATE OF revision ON ns_serial_saga
                        FOR EACH ROW EXECUTE FUNCTION alter_transition();
                    """)
                    expect(call("result", wire)[0], 500)
                    expect(coordinator(snapshot), before)
                    coordinator("DROP TRIGGER alter_transition ON ns_serial_saga; DROP FUNCTION alter_transition();")
                kill(proc)
                proc, port = boot()
                expect(call("result", wire), (200, b"APPLIED"))
                expect(call("result", wire), (200, b"DUPLICATE"))
                expect(call("start", start_wire), original)
            expect(call("status", saga), (200, b"COMPENSATED|1|"))
            expect(call("tick"), (200, b"IDLE"))
            expect(coordinator(lane_sql), "")
            expect(order, [("/serial/dispatch", op) for op in operations])
            expect(payment("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"), "capture,refund")
            expect(stock("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"),
                   "reject-shipment,release,reserve")
            spans = set()
            for _, _, headers in delivery_traces:
                parent = {k.lower(): v for k, v in headers.items()}["traceparent"]
                _, observed, span, _ = parent.split("-")
                expect(observed, trace_id)
                spans.add(span)
            expect(len(spans), len(operations))
            print("DC-18/23 serial transitions PASS: write drift rolls back, original results resume once with distinct spans")
            return
        if enlisted_start:
            coordinator("CREATE TABLE fixture_start_effect(saga_id uuid PRIMARY KEY);")
            def counts(sql=coordinator):
                return sql("""
                    SELECT (SELECT count(*) FROM ns_saga_start),(SELECT count(*) FROM ns_serial_saga),
                        (SELECT count(*) FROM ns_serial_saga_intent),
                        (SELECT count(*) FROM ns_serial_saga_pending_capacity),
                        (SELECT count(*) FROM fixture_start_effect);
                """)

            # Each attempt must roll back even the first pool binding, then admit the same key.
            for route in ("enqueue-wrong-runtime", "enqueue-wrong-runtime-join"):
                probe_uri, probe = stack.enter_context(database("coordinator"))
                install(probe)
                probe("""
                    CREATE TABLE fixture_start_effect(saga_id uuid PRIMARY KEY);
                    CREATE SEQUENCE enlisted_start_seen;
                    CREATE FUNCTION witness_enlisted_start() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF EXISTS (
                            SELECT FROM ns_saga_start b JOIN ns_serial_saga s USING(saga_id)
                            JOIN ns_serial_saga_intent i ON i.saga_id=s.saga_id AND i.invocation_id=s.current_invocation
                            JOIN ns_serial_saga_pending_capacity p ON p.invocation_id=i.invocation_id
                            WHERE b.saga_id=NEW.saga_id AND b.start_key='original'
                              AND p.scope='serial-fixture' AND p.lane='NORMAL'
                        ) THEN PERFORM nextval('enlisted_start_seen'); END IF;
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER witness_enlisted_start AFTER INSERT ON fixture_start_effect
                        FOR EACH ROW EXECUTE FUNCTION witness_enlisted_start();
                """)
                worker, at = boot(probe_uri)
                capacity_state = """SELECT (SELECT count(*) FROM ns_serial_saga_scope_capacity),
                                           (SELECT count(*) FROM ns_serial_saga_worker_capacity),
                                           (SELECT jsonb_agg(p) FROM ns_serial_saga_capacity_profile p);"""
                before = probe(capacity_state)
                reply = request(at, "/serial/" + route, start_wire, token)
                expect(probe("SELECT last_value,is_called FROM enlisted_start_seen;"), "1|t")
                expect(counts(probe), "0|0|0|0|0")
                expect(probe(capacity_state), before)
                expect(reply, (409, b"WRONG_RUNTIME_ROLLBACK"))
                expect(request(at, "/serial/start-status", "original", token), (404, b"UNKNOWN"))
                retry = request(at, "/serial/enqueue", start_wire, token)
                expect(retry[0], 200)
                expect(request(at, "/serial/start-status", "original", token), retry)
                expect(request(at, "/serial/enqueue", start_wire, token), retry)
                expect(probe("SELECT replace(saga_id::text,'-','') FROM fixture_start_effect;"), retry[1].decode())
                expect(probe("SELECT last_value FROM enlisted_start_seen;"), "2")
                expect(counts(probe), "1|1|1|1|1")
                expect(traffic, Counter())
                stop(worker)
            print("DC-54 Saga PASS: caught foreign runtime enqueue and JOIN roll back business and capacity; one retry")

            # Opening the bridge alone can create the first scope binding.
            coordinator("""
                CREATE SEQUENCE empty_bridge_seen;
                CREATE FUNCTION detach_empty_bridge() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga_scope_capacity SET pool=NULL WHERE pool='serial-fixture';
                    IF FOUND THEN PERFORM nextval('empty_bridge_seen'); END IF;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER detach_empty_bridge AFTER INSERT ON ns_serial_saga_scope_capacity
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION detach_empty_bridge();
            """)
            expect(call("enqueue-invalid", start_wire), (409, b"FENCED"))
            expect(coordinator("SELECT last_value,is_called FROM empty_bridge_seen;"), "1|t")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_scope_capacity;"), "0")
            expect(counts(), "0|0|0|0|0")
            coordinator("DROP TRIGGER detach_empty_bridge ON ns_serial_saga_scope_capacity; DROP FUNCTION detach_empty_bridge();")
            expect(call("enqueue-invalid", start_wire), (200, b"REJECTED"))
            expect(coordinator("SELECT pool FROM ns_serial_saga_scope_capacity;"), "serial-fixture")
            profile = "SELECT to_jsonb(p) FROM ns_serial_saga_capacity_profile p WHERE scope='serial-fixture';"
            pinned = coordinator(profile)
            assert pinned
            coordinator("CREATE SEQUENCE profile_write_seen;")
            for attempt, field in enumerate(("pending_limit", "worker_limit"), 1):
                coordinator(f"""
                    CREATE FUNCTION alter_capacity() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE ns_serial_saga_capacity_profile SET {field}={field}+1 WHERE scope='serial-fixture';
                        IF FOUND THEN PERFORM nextval('profile_write_seen'); END IF;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER alter_capacity AFTER INSERT ON fixture_start_effect
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION alter_capacity();
                """)
                expect(call("enqueue", start_wire), (503, b"CAPACITY_PROFILE_MISMATCH"))
                expect(coordinator("SELECT last_value,is_called FROM profile_write_seen;"), f"{attempt}|t")
                expect(coordinator(profile), pinned)
                expect(counts(), "0|0|0|0|0")
                expect(traffic, Counter())
                coordinator("DROP TRIGGER alter_capacity ON fixture_start_effect; DROP FUNCTION alter_capacity();")
            parent = f"00-{trace_id}-{'b' * 16}-01"
            for damage in (
                "UPDATE ns_serial_saga SET trace_id=repeat('d',32)",
                "UPDATE ns_serial_saga SET start_span_id=NULL,trace_id=NULL",
                "UPDATE ns_saga_start SET start_key='different'",
                "UPDATE ns_serial_saga_intent SET operation='different'",
                "UPDATE ns_serial_saga_intent SET attempt=1",
                "DELETE FROM ns_serial_saga_pending_capacity",
                "UPDATE ns_serial_saga_pending_capacity SET lane='RESULT'",
            ):
                coordinator(f"""
                    CREATE FUNCTION alter_enlisted() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN {damage}; RETURN NEW; END $$;
                    CREATE TRIGGER alter_enlisted AFTER INSERT ON fixture_start_effect
                    FOR EACH ROW EXECUTE FUNCTION alter_enlisted();
                """)
                expect(call("enqueue", start_wire, traceparent=parent)[0], 500)
                expect(counts(), "0|0|0|0|0")
                expect(traffic, Counter())
                coordinator("DROP TRIGGER alter_enlisted ON fixture_start_effect; DROP FUNCTION alter_enlisted();")
            # Run after the application's final write, not during the immediate INSERT.
            coordinator("""
                CREATE SEQUENCE wal_start_seen;
                CREATE FUNCTION wal_start() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    SET LOCAL synchronous_commit = off;
                    PERFORM nextval('wal_start_seen');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER wal_start AFTER INSERT ON fixture_start_effect
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION wal_start();
            """)
            expect(call("enqueue", start_wire), (503, b"STORAGE_PAUSED:WAL"))
            expect(coordinator("SELECT last_value,is_called FROM wal_start_seen;"), "1|t")
            expect(counts(), "0|0|0|0|0")
            expect(traffic, Counter())
            expect(call("start-status", "original"), (404, b"UNKNOWN"))
            coordinator("DROP TRIGGER wal_start ON fixture_start_effect; DROP FUNCTION wal_start();")
            coordinator("""
                CREATE SEQUENCE rebound_start_seen;
                CREATE FUNCTION rebound_start() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_saga_start SET flow_version=2 WHERE saga_id=NEW.saga_id;
                    IF FOUND THEN PERFORM nextval('rebound_start_seen'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER rebound_start AFTER INSERT ON fixture_start_effect
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION rebound_start();
            """)
            expect(call("enqueue", start_wire, traceparent=parent)[0], 500)
            expect(coordinator("SELECT is_called FROM rebound_start_seen;"), "t")
            expect(counts(), "0|0|0|0|0")
            expect(call("start-status", "original"), (404, b"UNKNOWN"))
            coordinator("DROP TRIGGER rebound_start ON fixture_start_effect; DROP FUNCTION rebound_start();")
            # The pending lane stays correct, but the application's last deferred write
            # detaches the entire scope from the pool admitted by the outer transaction.
            coordinator("""
                CREATE SEQUENCE scope_unbound;
                CREATE FUNCTION unbind_scope() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga_scope_capacity SET pool=NULL WHERE pool='serial-fixture';
                    IF FOUND THEN PERFORM nextval('scope_unbound'); END IF;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER unbind_scope AFTER INSERT ON fixture_start_effect
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION unbind_scope();
            """)
            expect(call("enqueue", start_wire), (409, b"FENCED"))
            expect(coordinator("SELECT last_value,is_called FROM scope_unbound;"), "1|t")
            expect(coordinator("SELECT pool FROM ns_serial_saga_scope_capacity;"), "serial-fixture")
            expect(counts(), "0|0|0|0|0")
            expect(traffic, Counter())
            coordinator("DROP TRIGGER unbind_scope ON fixture_start_effect; DROP FUNCTION unbind_scope();")
            for action in ("enqueue-rollback", "enqueue-caught"):
                expect(call(action, start_wire), (409, b"CONFLICT"))
                expect(counts(), "0|0|0|0|0")
            # Sequence increments survive rollback. Both business inserts must run,
            # but a caught JOIN conflict must never flush their deferred trigger.
            coordinator("""
                CREATE SEQUENCE caught_effect_seen;
                CREATE SEQUENCE doomed_flush_seen;
                CREATE FUNCTION observe_caught_join() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_WHEN='AFTER' THEN
                        PERFORM nextval('doomed_flush_seen');
                        RAISE EXCEPTION 'deferred work masked the JOIN conflict';
                    END IF;
                    PERFORM nextval('caught_effect_seen');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER caught_effect BEFORE INSERT ON fixture_start_effect
                    FOR EACH ROW EXECUTE FUNCTION observe_caught_join();
                CREATE CONSTRAINT TRIGGER doomed_flush AFTER INSERT ON fixture_start_effect
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION observe_caught_join();
            """)
            expect(call("enqueue-caught", start_wire), (409, b"CONFLICT"))
            expect(coordinator("SELECT last_value,is_called FROM caught_effect_seen;"), "2|t")
            expect(coordinator("SELECT is_called FROM doomed_flush_seen;"), "f")
            expect(counts(), "0|0|0|0|0")
            expect(traffic, Counter())
            unfinished = call("enqueue-child", start_wire)
            expect(coordinator("SELECT last_value,is_called FROM caught_effect_seen;"), "3|t")
            expect(coordinator("SELECT is_called FROM doomed_flush_seen;"), "f")
            expect(unfinished, (409, b"UNFINISHED_CHILD"))
            expect(counts(), "0|0|0|0|0")
            expect(traffic, Counter())
            coordinator("""
                DROP TRIGGER caught_effect ON fixture_start_effect;
                DROP TRIGGER doomed_flush ON fixture_start_effect;
                DROP FUNCTION observe_caught_join();
            """)
            # Cancel the database statement during the deferred flush, after all JOIN writes.
            coordinator("""
                CREATE TABLE start_exit_gate(id integer PRIMARY KEY);
                CREATE FUNCTION park_start_exit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM id FROM start_exit_gate FOR UPDATE;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER park_start_exit AFTER INSERT ON fixture_start_effect
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION park_start_exit();
            """)
            with ThreadPoolExecutor(1) as pool:
                with _hold_fixture_lock(coordinator, """
                    LOCK TABLE start_exit_gate IN EXCLUSIVE MODE; SELECT pg_backend_pid();
                """.strip(), "deferred Saga start verification") as blocked:
                    pending = pool.submit(call, "enqueue", start_wire)
                    blocked(1)
                    expect(coordinator("""
                        SELECT pg_cancel_backend(pid) FROM pg_locks
                        WHERE database=(SELECT oid FROM pg_database WHERE datname=current_database())
                          AND relation='start_exit_gate'::regclass AND NOT granted AND mode='RowShareLock';
                    """), "t")
                    expect(pending.result(timeout=6)[0], 500)
            expect(counts(), "0|0|0|0|0")
            expect(call("start-status", "original"), (404, b"UNKNOWN"))
            expect(traffic, Counter())
            coordinator("DROP TRIGGER park_start_exit ON fixture_start_effect; DROP FUNCTION park_start_exit();")
            with ThreadPoolExecutor(1) as pool:
                with _hold_fixture_lock(coordinator, """
                    LOCK TABLE fixture_start_effect IN SHARE MODE; SELECT pg_backend_pid();
                """.strip(), "local Saga start effect") as blocked:
                    pending = pool.submit(call, "enqueue", start_wire, traceparent=parent)
                    blocked(1)
                    expect(counts(), "0|0|0|0|0")
                    expect(pending.done(), False)
                original = pending.result(timeout=10)
            expect(original[0], 200)
            lineage = "SELECT trace_id,start_span_id FROM ns_serial_saga;"
            saved_lineage = coordinator(lineage)
            expect(saved_lineage.split("|")[0], trace_id)
            expect(coordinator("SELECT replace(saga_id::text,'-','') FROM fixture_start_effect;"), original[1].decode())
            expect(counts(), "1|1|1|1|1")
            expect(call("enqueue", start_wire.replace("original", "other")), (503, b"CAPACITY"))
            stop(proc)
            proc, port = boot()
            for action in ("enqueue", "start"):
                expect(call(action, start_wire, traceparent=f"00-{'c' * 32}-{'d' * 16}-01"), original)
                expect(coordinator(lineage), saved_lineage)
            expect(call("start-status", "original"), original)
            expect(counts(), "1|1|1|1|1")
            coordinator("UPDATE ns_serial_saga_pending_capacity SET lane='RESULT';")
            for route, wire in (("start-status", "original"), ("enqueue", start_wire)):
                expect(call(route, wire), (409, b"FENCED"))
            coordinator("UPDATE ns_serial_saga_pending_capacity SET lane='NORMAL';")
            # A statement witness survives rollback and detects even a zero-row INSERT.
            coordinator("""
                CREATE TABLE replay_write(id integer);
                CREATE SEQUENCE replay_drift_seen;
                CREATE SEQUENCE replay_insert_seen;
                CREATE FUNCTION witness_replay_insert() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM nextval('replay_insert_seen'); RETURN NULL; END $$;
                CREATE TRIGGER witness_replay_insert BEFORE INSERT ON ns_saga_start
                    FOR EACH STATEMENT EXECUTE FUNCTION witness_replay_insert();
                CREATE FUNCTION queue_replay_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO replay_write VALUES (1); RETURN NEW; END $$;
                CREATE TRIGGER queue_replay_write BEFORE INSERT ON ns_saga_start
                    FOR EACH ROW EXECUTE FUNCTION queue_replay_write();
            """)
            snapshot = """SELECT to_jsonb(s),to_jsonb(i) FROM ns_serial_saga s
                          JOIN ns_serial_saga_intent i USING(saga_id);"""
            saved = coordinator(snapshot)
            for action in ("enqueue", "start"):
                expect(call(action, start_wire), original)
                expect(coordinator("SELECT is_called FROM replay_insert_seen;"), "f")
                expect(coordinator("SELECT count(*) FROM replay_write;"), "0")
                expect(coordinator(snapshot), saved)
                expect(counts(), "1|1|1|1|1")
                expect(traffic, Counter())
            # The JOIN caller writes after replay; deferred damage must still fence its commit.
            for n, damage in enumerate(("UPDATE ns_serial_saga SET revision=revision+1",
                                        "UPDATE ns_serial_saga_intent SET operation='rerouted'"), 1):
                coordinator(f"""
                    CREATE FUNCTION drift_replay() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        {damage};
                        IF FOUND THEN PERFORM nextval('replay_drift_seen'); END IF;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER drift_replay AFTER INSERT ON replay_write
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION drift_replay();
                """)
                expect(call("enqueue-replay-write", start_wire), (409, b"FENCED"))
                expect(coordinator("SELECT is_called FROM replay_insert_seen;"), "f")
                expect(coordinator("SELECT last_value,is_called FROM replay_drift_seen;"), f"{n}|t")
                expect(coordinator("SELECT count(*) FROM replay_write;"), "0")
                expect(coordinator(snapshot), saved)
                expect(counts(), "1|1|1|1|1")
                expect(traffic, Counter())
                coordinator("DROP TRIGGER drift_replay ON replay_write; DROP FUNCTION drift_replay();")
            coordinator("DROP TRIGGER queue_replay_write ON ns_saga_start; DROP FUNCTION queue_replay_write();")
            coordinator("DROP TRIGGER witness_replay_insert ON ns_saga_start; DROP FUNCTION witness_replay_insert();")
            expect(call("start-status", "original"), original)
            expect(call("enqueue", start_wire), original)
            print("DC-42/DC-54 Saga JOIN PASS: deferred pool loss and replay checkpoint/intent drift roll back")
            expect(counts(), "1|1|1|1|1")
            progress()
            expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='reserve';"), "1")
            expect(len(delivery_traces), 1)
            headers = {k.lower(): v for k, v in delivery_traces[0][2].items()}
            _, observed, span, _ = headers["traceparent"].split("-")
            expect(observed, trace_id)
            assert span not in (saved_lineage.split("|")[1], "b" * 16)
            # Commit a v2 business start without reading the reply. A v1-only reader
            # on the pre-V021 unpooled schema must return its original identity.
            legacy_uri, legacy = stack.enter_context(database("coordinator"))
            install(legacy)
            legacy("CREATE TABLE fixture_start_effect(saga_id uuid PRIMARY KEY REFERENCES ns_saga_start(saga_id));")
            writer, at = boot(legacy_uri, versions="2", capacity_pool="disabled", registered=True)
            v2 = json.dumps(dict(key="original-v2", version=2, input="order-v2"))
            with ThreadPoolExecutor(1) as pool:
                with _hold_fixture_lock(legacy, """
                    LOCK TABLE ns_serial_saga_scope_capacity IN ACCESS EXCLUSIVE MODE;
                    SELECT pg_backend_pid();
                """, "unpooled start admission") as blocked:
                    pending = pool.submit(request, at, "/serial/enqueue", v2, token)
                    blocked(1)
                    expect(pending.result(timeout=6), (503, b"CAPACITY_BUSY"))
            expect(legacy("""SELECT (SELECT count(*) FROM ns_serial_saga_scope_capacity),
                                    (SELECT count(*) FROM ns_saga_start),
                                    (SELECT count(*) FROM fixture_start_effect);"""), "0|0|0")
            binding = """SELECT replace(b.saga_id::text,'-','') FROM ns_saga_start b
                         JOIN fixture_start_effect USING(saga_id) JOIN ns_serial_saga_intent USING(saga_id)
                         WHERE b.start_key='original-v2' AND b.flow_version=2 AND operation='capture-v2';"""
            with unread_post(at, "/serial/enqueue", v2, token):
                wait_for(lambda: legacy(binding), bool, "unpooled v2 enlisted commit")
                kill(writer)
            recovered = legacy(binding).encode()
            reader, at = boot(legacy_uri, versions="1", capacity_pool="disabled", registered=True)
            expect(request(at, "/serial/start-status", "original-v2", token), (200, recovered))
            legacy("DROP TABLE ns_serial_saga_scope_capacity;")
            expect(request(at, "/serial/start-status", "original-v2", token), (200, recovered))
            expect(request(at, "/serial/start-status", "absent", token), (404, b"UNKNOWN"))
            expect(request(at, "/serial/status", recovered, token), (200, b"WAITING|2|capture-v2"))
            expect(legacy("SELECT count(*) FROM fixture_start_effect;"), "1")
            stop(reader)
            print("DC-29/DC-54 PASS: lost v2 receipt recovered without V021; pooled replay checks pending lane")
            print("DC-18/N12-05 enlisted commit PASS: late mutation rolls back; restart dispatch uses original trace")
            print("DC-18/DC-54 Saga enqueue PASS: isolated JOIN, caught conflict, capacity and restart retain one start")
            return
        trace_headers = {"traceparent": f"00-{trace_id}-{'b' * 16}-01"} if migrate else {}
        start_route = "enqueue" if business_start else "start"
        with ThreadPoolExecutor(2) as pool:
            first, second = [job.result(timeout=10) for job in (
                pool.submit(call, start_route, start_wire, **trace_headers),
                pool.submit(call, start_route, start_wire, **trace_headers))]
        expect(first[0], 200)
        expect(second, first)
        expect(call("start", start_wire.replace("order-7", "other")), (409, b"CONFLICT"))
        saga = first[1].decode()
        if business_start:
            expect(coordinator(effects), f"{saga}|7")
            expect(call("start", start_wire.replace("original", "without-effect")), (503, b"CAPACITY"))
            guard = """
                SELECT to_jsonb(s),to_jsonb(i),to_jsonb(p),(SELECT count(*) FROM nd_management_audit)
                FROM ns_serial_saga s JOIN ns_serial_saga_intent i USING(saga_id)
                JOIN ns_serial_saga_pending_capacity p USING(invocation_id);
            """
            before_cancel = coordinator(guard)
            cancel_probe = json.dumps(dict(sagaId=saga, commandId="cancel-probe", reason="test",
                                           expectedVersion=int(coordinator("SELECT revision FROM ns_serial_saga;"))))
            coordinator("""
                CREATE SEQUENCE cancel_probe_seen;
                CREATE FUNCTION alter_cancellation() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE fixture_start_effect SET amount=amount+1;
                    IF FOUND THEN PERFORM nextval('cancel_probe_seen'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER alter_cancellation AFTER INSERT ON nd_management_audit
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION alter_cancellation();
            """)
            expect(call("cancel", cancel_probe, operator), (409, b"FENCED"))
            expect(coordinator("SELECT is_called FROM cancel_probe_seen;"), "t")
            expect(coordinator(guard), before_cancel)
            expect(coordinator(effects), f"{saga}|7")
            expect(call("cancel-status", cancel_probe, operator), (404, b"UNKNOWN"))
            coordinator("""
                DROP TRIGGER alter_cancellation ON nd_management_audit;
                CREATE TRIGGER alter_cancellation AFTER INSERT ON nd_management_command
                    FOR EACH ROW EXECUTE FUNCTION alter_cancellation();
            """)
            expect(call("cancel", cancel_probe, operator), (409, b"FENCED"))
            expect(coordinator("SELECT last_value FROM cancel_probe_seen;"), "2")
            expect(coordinator(guard), before_cancel)
            expect(coordinator(effects), f"{saga}|7")
            expect(call("cancel-status", cancel_probe, operator), (404, b"UNKNOWN"))
            coordinator("DROP TRIGGER alter_cancellation ON nd_management_command; DROP FUNCTION alter_cancellation();")
            print("DC-31 cancel PASS: changed business row rolls back decision, capacity and checkpoint")
        if backup:
            command = json.dumps(dict(sagaId=saga, commandId="archived-conflict", expectedRevision=0))
            archived_receipt = call("archive", command, operator)
            expect(archived_receipt[0], 200)
            expect(call("archive-status", command, operator), archived_receipt)
            restored_uri, restored = stack.enter_context(database("coordinator"))
            install(restored)
            work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            archive, script = work / "serial.dump", work / "restore.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, uri], check=True)
            intent_sql = "SELECT invocation_id,attempt,result_json IS NULL FROM ns_serial_saga_intent;"
            archived_intent = coordinator(intent_sql)
            assert archived_intent.endswith("|0|t"), archived_intent
            for _ in range(7):
                make_due()
                progress()
            expect(call("status", saga), (200, b"COMPENSATED|1|"))
            dispatches = traffic.copy()
            expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, archive], check=True)
            backup_sql = ROOT / "neton-saga/sql/postgresql/backup"
            prepare = backup_sql / "prepare_serial_saga_restore.sql"
            seal = backup_sql / "quarantine_restored_serial_saga.sql"
            name = restored("SELECT current_database();")

            def restore(archive_sql, epoch, target_name=name, *, prepared=True, incomplete=False,
                        suppress_epoch=False, missing_audit=False):
                command = ["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", restored_uri,
                           "-v", f"restored_epoch={epoch}", "-v", f"restored_database={target_name}"]
                if prepared:
                    command += ["-f", prepare]
                command += ["-f", archive_sql]
                if incomplete:
                    command += ["-c", "DROP TABLE public.ns_serial_saga_worker_capacity"]
                if missing_audit:
                    command += ["-c", "DROP TABLE public.ns_compensation_audit CASCADE"]
                if suppress_epoch:
                    command += ["-c", """
                        CREATE FUNCTION public.skip_serial_epoch() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            PERFORM nextval('public.serial_epoch_attempt');
                            RETURN NULL;
                        END $$;
                        CREATE TRIGGER skip_serial_epoch BEFORE INSERT ON public.ns_serial_saga_restore_quarantine
                            FOR EACH ROW EXECUTE FUNCTION public.skip_serial_epoch();
                    """]
                return subprocess.run(command + ["-f", seal], capture_output=True, text=True)

            wrong = restore(script, 2, "wrong-target")
            assert wrong.returncode and "does not match reservation" in wrong.stderr, wrong.stderr
            unprepared = restore(script, 2, prepared=False)
            assert unprepared.returncode and "restore must be prepared" in unprepared.stderr, unprepared.stderr
            partial = restore(script, 2, incomplete=True)
            assert partial.returncode and 'relation "public.ns_serial_saga_worker_capacity" does not exist' in partial.stderr, partial.stderr
            expect(restored("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            expect(restored("SELECT count(*) FROM ns_saga_start;"), "0")
            expect(restored("SELECT to_regclass('public.ns_serial_saga_restore_quarantine') IS NULL;"), "t")
            first_restore = restore(script, 2)
            assert first_restore.returncode == 0, first_restore.stderr
            expect(restored(intent_sql), archived_intent)
            epoch_query = "SELECT restore_epoch FROM ns_serial_saga_restore_quarantine;"
            expect(restored(epoch_query), "2")

            older_archive, older_sql = work / "sealed-2.dump", work / "sealed-2.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", older_archive, restored_uri], check=True)
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", older_sql, older_archive], check=True)
            advance = restore(older_sql, 4)
            assert advance.returncode == 0, advance.stderr
            # Applying the archive first would erase the existing target epoch 4;
            # 3 is newer than the archived 2, but stale for this target.
            stale = restore(older_sql, 3)
            assert stale.returncode and "exceed existing Serial Saga target epochs" in stale.stderr, stale.stderr
            expect(restored(epoch_query), "4")
            expect(restored(intent_sql), archived_intent)
            # Both reservations exceed the target's Serial epoch and the archive's epoch.
            # Only the shared compensation reservation should reject them at prepare time.
            def set_compensation_epoch(epoch):
                restored("""
                    BEGIN;
                    ALTER TABLE public.ns_compensation_restore_quarantine DISABLE TRIGGER ns_restored_compensation_seal;
                    UPDATE public.ns_compensation_restore_quarantine SET restore_epoch=:'epoch';
                    ALTER TABLE public.ns_compensation_restore_quarantine ENABLE ALWAYS TRIGGER ns_restored_compensation_seal;
                    COMMIT;
                """, epoch=epoch)

            verify_restore_seals(restored)
            set_compensation_epoch(6)
            try:
                for epoch in (5, 6):
                    rejected = restore(older_sql, epoch)
                    assert rejected.returncode and "exceed existing Serial Saga target epochs" in rejected.stderr, rejected.stderr
                    expect(restored("SELECT restore_epoch FROM public.ns_compensation_restore_quarantine;"), "6")
                    expect(restored(epoch_query), "4")
                    expect(restored(intent_sql), archived_intent)
            finally:
                set_compensation_epoch(4)

            missing = restore(older_sql, 5, missing_audit=True)
            assert missing.returncode and 'relation "public.ns_compensation_audit" does not exist' in missing.stderr, missing.stderr
            expect(restored(epoch_query), "4")
            expect(restored(intent_sql), archived_intent)
            verify_restore_seals(restored)

            # A nontransactional witness survives rollback of the archive and injected trigger.
            restored("CREATE SEQUENCE public.serial_epoch_attempt;")
            try:
                suppressed = restore(older_sql, 5, suppress_epoch=True)
                assert suppressed.returncode and "Serial Saga restore epoch was not recorded" in suppressed.stderr, suppressed.stderr
                expect(restored("SELECT last_value,is_called FROM public.serial_epoch_attempt;"), "1|t")
                expect(restored("SELECT to_regprocedure('public.skip_serial_epoch()') IS NULL;"), "t")
                expect(restored(epoch_query), "4")
                expect(restored(intent_sql), archived_intent)
                verify_restore_seals(restored)
            finally:
                restored("DROP SEQUENCE public.serial_epoch_attempt;")
            with _hold_fixture_lock(restored, """
                SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended('neton:serial-saga:backup-restore',0));
            """, "concurrent Serial Saga restore"):
                busy = restore(older_sql, 5)
                assert busy.returncode and "target is already being restored" in busy.stderr, busy.stderr
            resumed = restore(older_sql, 5)
            assert resumed.returncode == 0, resumed.stderr
            expect(restored(epoch_query), "5")
            verify_restore_seals(restored)
            expect(restored(intent_sql), archived_intent)

            user, password = "dc21_saga_" + secrets.token_hex(6), secrets.token_hex(24)
            restored('CREATE ROLE :"role" LOGIN PASSWORD :\'secret\';', role=user, secret=password)
            stack.callback(restored, 'DROP ROLE :"role";', role=user)
            stack.callback(restored, 'DROP OWNED BY :"role";', role=user)
            restored("""
                GRANT USAGE ON SCHEMA public TO :"role";
                GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public TO :"role";
                REVOKE ALL ON public.ns_serial_saga_restore_quarantine FROM :"role";
            """, role=user)
            address = urlsplit(restored_uri)
            runtime_uri = address._replace(netloc=f"{user}:{password}@{address.hostname}:{address.port}").geturl()
            for statement, reason in (
                ("UPDATE public.ns_serial_saga_intent SET attempt=attempt+1", "Restored Serial Saga is quarantined"),
                ("ALTER TABLE public.ns_serial_saga_intent DISABLE TRIGGER ns_restored_saga_seal", "must be owner"),
                ("DROP TABLE public.ns_serial_saga_restore_quarantine", "must be owner"),
            ):
                denied = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", runtime_uri, "-c", statement],
                                        capture_output=True, text=True)
                assert denied.returncode and reason in denied.stderr, denied.stderr
            for epoch in (0, 2, 5):
                endpoint = dict(source_endpoint, epoch=epoch)
                worker, restored_port = boot(runtime_uri, endpoint, auto=True)
                plan = json.dumps(dict(migrationId="restored-saga", scope=dict(namespace="serial-fixture", tenant="local",
                    caller="checkout"), source=endpoint, target=dict(target_endpoint, epoch=epoch + 1),
                    legacyCommandScopes=["checkout"], capacityPool="serial-fixture"))
                expect(request(restored_port, "/serial/tick", "", token), (409, b"FENCED"))
                expect(request(restored_port, "/serial/start", start_wire, token), (409, b"FENCED"))
                expect(request(restored_port, "/serial/start-status", "original", token), (409, b"FENCED"))
                expect(request(restored_port, "/serial/status", saga, token), (409, b"FENCED"))
                expect(request(restored_port, "/serial/archive-status", command, operator), (409, b"FENCED"))
                expect(request(restored_port, "/serial/result", json.dumps(evidence["reserve"]), token), (409, b"FENCED"))
                expect(request(restored_port, "/serial/move-prepare", plan, operator), (409, b"FENCED"))
                expect(request(restored_port, "/serial/move-retirement", plan, operator), (409, b"FENCED"))
                expect(worker.poll(), None)
                stop(worker)
                expect(traffic, dispatches)
                expect(restored(intent_sql), archived_intent)
                expect(restored("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
            expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
            print("DC-21 serial Saga backup PASS: older archive cannot lower target epoch; concurrent restore fails closed")
            return
        other_process, other_port = boot()
        expect(request(other_port, "/serial/start", start_wire.replace('"original"', '"second"'), token), (503, b"CAPACITY"))
        expect(coordinator("SELECT count(*) FROM ns_saga_start;"), "1")
        expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "NORMAL")
        stop(other_process)
        if migrate:
            original_trace = coordinator("SELECT trace_id,start_span_id FROM ns_serial_saga;")
            expect(original_trace.split("|")[0], trace_id)
            ports["source"] = port
        archived = {"sagaId": saga, "commandId": "pre-terminal", "expectedRevision": 0}
        pre_terminal = json.loads(call("archive", json.dumps(archived), operator)[1])
        expect(pre_terminal["decision"], "CONFLICT")
        expect(call("status", saga), (200, b"WAITING|1|reserve"))
        if worker_fencing:
            invocation = coordinator("SELECT invocation_id FROM ns_serial_saga_intent WHERE operation='reserve';")
            pending = "SELECT scope,invocation_id,lane FROM ns_serial_saga_pending_capacity;"
            workers = "SELECT count(*) FROM ns_serial_saga_worker_capacity;"
            effect = "SELECT invocation_id,saga_id,operation FROM serial_fixture_effect;"
            checkpoint = "SELECT row_to_json(s) FROM ns_serial_saga s;"
            original = coordinator(checkpoint)
            expect(coordinator(pending), f"serial-fixture|{invocation}|NORMAL")
            # Sequence advancement survives rollback, so an unrelated 500 cannot pass this check.
            coordinator("""
                CREATE SEQUENCE corrupted_claim;
                CREATE FUNCTION corrupt_worker_lane() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga_worker_capacity SET lane='RESULT'
                    WHERE scope=NEW.scope AND invocation_id=NEW.invocation_id AND lane='NORMAL';
                    IF FOUND THEN PERFORM nextval('corrupted_claim'); END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER corrupt_claim AFTER INSERT ON ns_serial_saga_worker_capacity
                    FOR EACH ROW EXECUTE FUNCTION corrupt_worker_lane();
            """)
            def rejected_claim(index):
                expect(call("tick")[0], 500)
                expect(coordinator("SELECT last_value,is_called FROM corrupted_claim;"), f"{index}|t")
                expect(coordinator("""
                    SELECT invocation_id,attempt,lease_until_ms IS NULL,result_json IS NULL
                    FROM ns_serial_saga_intent;
                """), f"{invocation}|0|t|t")
                expect(coordinator(checkpoint), original)
                expect(coordinator(pending), f"serial-fixture|{invocation}|NORMAL")
                expect(coordinator(workers), "0")
                expect(permit_requests, [])
                expect(stock(effect), "")

            rejected_claim(1)
            coordinator("""
                DROP TRIGGER corrupt_claim ON ns_serial_saga_worker_capacity;
                CREATE FUNCTION extend_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    NEW.lease_until_ms := NEW.lease_until_ms + 1000;
                    PERFORM nextval('corrupted_claim');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER extend_claim BEFORE UPDATE OF attempt ON ns_serial_saga_intent
                    FOR EACH ROW EXECUTE FUNCTION extend_claim();
            """)
            rejected_claim(2)
            coordinator("DROP TRIGGER extend_claim ON ns_serial_saga_intent;")
            coordinator("""
                CREATE FUNCTION lose_grant() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    DELETE FROM ns_serial_saga_worker_capacity WHERE invocation_id=NEW.invocation_id;
                    IF FOUND THEN PERFORM nextval('corrupted_claim'); END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER lose_grant AFTER UPDATE OF attempt ON ns_serial_saga_intent
                    FOR EACH ROW EXECUTE FUNCTION lose_grant();
            """)
            rejected_claim(3)
            coordinator("DROP TRIGGER lose_grant ON ns_serial_saga_intent;")
            coordinator("""
                CREATE CONSTRAINT TRIGGER lose_grant AFTER UPDATE ON ns_serial_saga_intent
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.attempt > OLD.attempt)
                    EXECUTE FUNCTION lose_grant();
            """)
            rejected_claim(4)
            coordinator("""
                DROP TRIGGER lose_grant ON ns_serial_saga_intent;
                CREATE FUNCTION suppress_worker_grant() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    DELETE FROM ns_serial_saga_pending_capacity
                    WHERE scope=NEW.scope AND invocation_id=NEW.invocation_id AND lane=NEW.lane;
                    IF FOUND THEN PERFORM nextval('corrupted_claim'); END IF;
                    RETURN NULL;
                END $$;
                CREATE TRIGGER suppress_worker_grant BEFORE INSERT ON ns_serial_saga_worker_capacity
                    FOR EACH ROW EXECUTE FUNCTION suppress_worker_grant();
            """)
            rejected_claim(5)
            coordinator("DROP TRIGGER suppress_worker_grant ON ns_serial_saga_worker_capacity;")

            replacement = str(uuid.uuid4())
            live = """
                SELECT row_to_json(i),row_to_json(w) FROM ns_serial_saga_intent i
                JOIN ns_serial_saga_worker_capacity w USING (invocation_id,attempt,lease_until_ms)
                WHERE i.invocation_id=:'id' AND i.attempt=1 AND i.result_json IS NULL
                  AND w.scope='serial-fixture' AND w.lane='NORMAL' AND w.token=CAST(:'token' AS uuid)
                  AND i.lease_until_ms > extract(epoch FROM clock_timestamp())*1000;
            """
            with ThreadPoolExecutor(1) as pool:
                tick = pool.submit(progress)
                try:
                    expect(normal_committed.wait(timeout=6), True)
                    expect(stock(effect), f"{invocation}|{saga}|reserve")
                    expect(json.loads(wires["reserve"])["ref"]["invocationId"], invocation)
                    expect(coordinator("""
                        UPDATE ns_serial_saga_worker_capacity SET token=CAST(:'token' AS uuid)
                        WHERE invocation_id=:'id' AND token<>CAST(:'token' AS uuid)
                          AND lease_until_ms > extract(epoch FROM clock_timestamp())*1000
                        RETURNING invocation_id;
                    """, id=invocation, token=replacement), invocation)
                    held = coordinator(live, id=invocation, token=replacement)
                    expect(bool(held), True)
                    # Even a zero-row DELETE fires statement triggers. The sequence survives rollback.
                    coordinator("""
                        CREATE SEQUENCE stale_worker_delete_seen;
                        CREATE FUNCTION witness_stale_worker_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            PERFORM nextval('stale_worker_delete_seen');
                            RETURN NULL;
                        END $$;
                        CREATE TRIGGER witness_stale_worker_delete AFTER DELETE ON ns_serial_saga_worker_capacity
                            FOR EACH STATEMENT EXECUTE FUNCTION witness_stale_worker_delete();
                    """)
                    expect(tick.done(), False)
                finally:
                    release_normal_reply.set()
                try:
                    tick.result(timeout=8)
                    expect(coordinator("SELECT is_called FROM stale_worker_delete_seen;"), "f")
                finally:
                    coordinator("""
                        DROP TRIGGER witness_stale_worker_delete ON ns_serial_saga_worker_capacity;
                        DROP FUNCTION witness_stale_worker_delete();
                        DROP SEQUENCE stale_worker_delete_seen;
                    """)

            expect(coordinator(live, id=invocation, token=replacement), held)
            expect(coordinator(checkpoint), original)
            expect(coordinator(pending), "")
            expect(call("status", saga), (200, b"WAITING|1|reserve"))
            expect(permit_requests, [("stock", "/serial/dispatch")])
            stop(proc)
            coordinator("""
                UPDATE ns_serial_saga_worker_capacity SET lease_until_ms=1 WHERE invocation_id=:'id';
                UPDATE ns_serial_saga_intent SET lease_until_ms=1,due_ms=0 WHERE invocation_id=:'id';
            """, id=invocation)
            proc, port = boot()
            progress()
            expect(permit_requests, [("stock", "/serial/dispatch"), ("stock", "/serial/query")])
            expect(order, [("/serial/dispatch", "reserve"), ("/serial/query", "reserve")])
            expect(stock(effect), f"{invocation}|{saga}|reserve")
            expect(coordinator("""
                SELECT invocation_id,attempt,succeeded,lease_until_ms IS NULL,result_json IS NOT NULL
                FROM ns_serial_saga_intent WHERE operation='reserve';
            """), f"{invocation}|2|t|t|t")
            expect(coordinator(workers), "0")
            expect(call("status", saga), (200, b"WAITING|1|capture"))
            # Deferred grant replacement must now roll back before transport admission.
            capture = coordinator("SELECT invocation_id FROM ns_serial_saga_intent WHERE operation='capture';")
            before_capture = coordinator(checkpoint)
            coordinator("""
                CREATE FUNCTION replace_grant() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga_worker_capacity SET token=gen_random_uuid()
                    WHERE invocation_id=NEW.invocation_id AND token=NEW.token;
                    IF FOUND THEN PERFORM nextval('corrupted_claim'); END IF;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER replace_grant AFTER INSERT ON ns_serial_saga_worker_capacity
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION replace_grant();
            """)
            expect(call("tick")[0], 500)
            expect(coordinator("SELECT last_value FROM corrupted_claim;"), "6")
            expect(permit_requests, [("stock", "/serial/dispatch"), ("stock", "/serial/query")])
            expect(payment(effect), "")
            expect(coordinator(checkpoint), before_capture)
            expect(coordinator(workers), "0")
            expect(coordinator(pending), f"serial-fixture|{capture}|RESULT")
            expect(coordinator("""
                SELECT invocation_id,attempt,lease_until_ms IS NULL,result_json IS NULL
                FROM ns_serial_saga_intent WHERE operation='capture';
            """), f"{capture}|0|t|t")
            stop(proc)
            coordinator("DROP TRIGGER replace_grant ON ns_serial_saga_worker_capacity;")
            proc, port = boot()
            progress()
            expect(payment(effect), f"{capture}|{saga}|capture")
            expect(order, [("/serial/dispatch", "reserve"), ("/serial/query", "reserve"),
                           ("/serial/dispatch", "capture")])
            expect(coordinator(workers), "0")
            print("Serial Saga worker fencing PASS: corrupt claim rolled back, stale ACK discarded, original queried once")
            return
        if settlement_lock:
            plan = json.dumps(dict(migrationId="settlement-drain", source=source_endpoint, target=target_endpoint,
                                   scope=dict(namespace="serial-fixture", tenant="local", caller="checkout"),
                                   legacyCommandScopes=["checkout"], capacityPool="serial-fixture"))
            _, destination = boot(target_uri, target_endpoint)
            expect(call("move-prepare", plan, operator), (200, b"PREPARED"))
            expect(request(destination, "/serial/move-reserve", plan, operator), (200, b"RESERVED"))
            with ThreadPoolExecutor(1) as pool:
                tick = pool.submit(progress)
                expect(normal_committed.wait(5), True)
                expect(call("move-freeze", plan, operator), (409, b"FENCED"))
                lease_cutoff = settlement_lock in ("lease", "deferred-lease")
                if settlement_lock in ("write", "lease", "deferred-lease"):
                    coordinator("""
                        CREATE SEQUENCE settlement_witness;
                        CREATE FUNCTION stall_transition() RETURNS trigger LANGUAGE plpgsql AS $$
                        DECLARE cutoff timestamptz;
                        BEGIN
                            SELECT least(drain_deadline,to_timestamp(OLD.lease_until_ms/1000.0))
                              INTO STRICT cutoff FROM ns_serial_saga_cutover;
                            IF cutoff>clock_timestamp() THEN
                                PERFORM nextval('settlement_witness');
                                PERFORM pg_sleep_until(cutoff+interval '1 millisecond');
                            END IF;
                            RETURN NULL;
                        END $$;
                    """)
                    if settlement_lock == "deferred-lease":
                        coordinator("""
                            CREATE CONSTRAINT TRIGGER stall_transition AFTER UPDATE OF result_json ON ns_serial_saga_intent
                            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION stall_transition();
                        """)
                    else:
                        coordinator("""
                            CREATE TRIGGER stall_transition AFTER UPDATE OF result_json ON ns_serial_saga_intent
                            FOR EACH ROW EXECUTE FUNCTION stall_transition();
                        """)
                    if lease_cutoff:
                        coordinator("""
                            UPDATE ns_serial_saga_intent SET lease_until_ms=
                                floor(extract(epoch FROM clock_timestamp())*1000)::bigint+500;
                        """)
                    else:
                        coordinator("""
                            UPDATE ns_serial_saga_cutover SET drain_deadline=clock_timestamp()+interval '500 milliseconds';
                        """)
                    release_normal_reply.set()
                    tick.result(timeout=5)
                    expect(coordinator("SELECT is_called FROM settlement_witness;"), "t")
                else:
                    relation = "ns_serial_saga" if settlement_lock == "checkpoint" else "ns_serial_saga_intent"
                    with _hold_fixture_lock(coordinator, f"SELECT pg_backend_pid() FROM {relation} FOR UPDATE;",
                                            "in-flight settlement across drain cutoff") as waiting:
                        release_normal_reply.set()
                        waiting(1)
                        if settlement_lock != "live":
                            expect(coordinator("""
                                UPDATE ns_serial_saga_cutover SET drain_deadline=clock_timestamp()+interval '250 milliseconds'
                                WHERE phase='DRAINING' AND drain_deadline>clock_timestamp() RETURNING phase;
                            """), "DRAINING")
                            coordinator("SELECT pg_sleep_until(drain_deadline+interval '1 millisecond') FROM ns_serial_saga_cutover;")
                    tick.result(timeout=5)
            original = json.dumps(evidence["reserve"])
            discarded = [line for line in process_log(proc.pid).splitlines() if line.startswith("SERIAL_SAGA_REPLY_DISCARDED")]
            if settlement_lock == "live":
                expect(discarded, [])
                expect(coordinator("SELECT phase,drain_deadline>clock_timestamp() FROM ns_serial_saga_cutover;"), "DRAINING|t")
                expect(call("status", saga), (200, b"WAITING|1|capture"))
                expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "RESULT")
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
                expect(call("tick"), (200, b"IDLE"))
            else:
                expect(coordinator("""
                    SELECT attempt,result_json IS NULL,lease_until_ms>extract(epoch FROM clock_timestamp())*1000,
                        (SELECT count(*) FROM ns_serial_saga_worker_capacity) FROM ns_serial_saga_intent;
                """), "1|t|f|0" if lease_cutoff else "1|t|t|0")
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_pending_capacity;"), "0")
                reason = "STALE_CLAIM" if lease_cutoff else "FENCED_WRITER"
                expect(discarded, [f"SERIAL_SAGA_REPLY_DISCARDED reason={reason}"])
                if lease_cutoff:
                    coordinator("UPDATE ns_serial_saga_cutover SET drain_deadline=clock_timestamp()-interval '1 second';")
                expect(call("result", original), (200, b"RECORDED"))
                coordinator("UPDATE ns_serial_saga_intent SET lease_until_ms=1;")
            frozen = call("move-freeze", plan, operator)
            expect(frozen[0], 200)
            expect(call("move-freeze", plan, operator), frozen)
            expect(call("tick"), (200, b"IDLE"))
            port = destination
            activated = call("move-activate", plan, operator)
            expect(activated[0], 200)
            expect(call("move-activation", plan, operator), activated)
            expect(call("start", start_wire), first)
            if settlement_lock != "live":
                progress()
            expect(call("result", original), (200, b"DUPLICATE"))
            expect(call("status", saga), (200, b"WAITING|1|capture"))
            expect(order, [("/serial/dispatch", "reserve")])
            expect(stock("SELECT count(*) FROM serial_fixture_effect;"), "1")
            print(f"DC-49 PASS: {settlement_lock} settlement obeys drain cutoff; one reserve effect and target continuation")
            return
        if claim_expiry:
            coordinator("""
                CREATE FUNCTION wait_out_first_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_sleep_until(to_timestamp(NEW.lease_until_ms / 1000.0)+interval '2 milliseconds');
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER delay_first_claim AFTER UPDATE ON ns_serial_saga_intent
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (OLD.attempt=0 AND NEW.attempt=1) EXECUTE FUNCTION wait_out_first_claim();
            """)
            progress()
            expect(order, [])
            expect(coordinator("SELECT attempt,lease_until_ms < floor(extract(epoch FROM clock_timestamp())*1000) FROM ns_serial_saga_intent;"), "1|t")
            progress()
            expect(order, [("/serial/query", "reserve")])
            expect(coordinator("SELECT attempt,result_json IS NULL FROM ns_serial_saga_intent;"), "2|t")
            expect(stock("SELECT count(*) FROM serial_fixture_effect;"), "0")
            expect(call("status", saga), (200, b"WAITING|1|reserve"))
            print("Serial Saga delayed claim PASS: lease expires at COMMIT, no dispatch, original invocation is query-only")
            return
        progress()
        if capacity_pressure:
            expect(call("status", saga), (200, b"WAITING|1|capture"))
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "RESULT")
            coordinator("UPDATE ns_serial_saga_intent SET due_ms=deadline_ms WHERE operation='capture';")
            _, blocker_port = boot()
            blocker = json.dumps({"key": "blocker", "version": 1, "input": "normal-blocker"})
            expect(request(blocker_port, "/serial/start", blocker, token)[0], 200)
            with ThreadPoolExecutor(1) as pool:
                held = pool.submit(request, blocker_port, "/serial/tick", "", token)
                try:
                    expect(normal_committed.wait(timeout=6), True)
                    expect(coordinator("SELECT lane FROM ns_serial_saga_worker_capacity;"), "NORMAL")
                    coordinator("UPDATE ns_serial_saga_intent SET due_ms=0 WHERE operation='capture';")
                    progress()
                    expect(capture_lanes, ["NORMAL\nRESULT"])
                    expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
                    expect(held.done(), False)
                    expect(coordinator("SELECT lane FROM ns_serial_saga_worker_capacity;"), "NORMAL")
                finally:
                    release_normal_reply.set()
                expect(held.result(timeout=8), (200, b"PROGRESSED"))
            # Only the original capture should be made immediately eligible for this tick.
            coordinator("""
                UPDATE ns_serial_saga_intent i SET due_ms=0 FROM ns_serial_saga s
                WHERE s.saga_id=CAST(:'id' AS uuid) AND s.current_invocation=i.invocation_id;
            """, id=saga)
            progress()
            expect(traffic[("/serial/dispatch", "capture")], 1)
            expect(traffic[("/serial/query", "capture")], 1)
            expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
            print("Serial Saga worker reserve PASS: live normal claim does not block a persisted continuation")
            return
        progress()
        expect(call("status", saga), (200, b"WAITING|1|capture"))
        expect(coordinator("SELECT count(*) FROM ns_serial_saga_pending_capacity;"), "0")
        expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
        if migrate:
            source_attempts = [line for line in process_log(proc.pid).splitlines() if line.startswith("SERIAL_HTTP_END ")]
            expect([line.split()[1:3] for line in source_attempts],
                   [["dispatch", "MATCHED"], ["dispatch", "MISMATCHED"]])
            reserve = evidence["reserve"]
            conflicting_reserve = json.dumps(dict(reserve, result=dict(reserve["result"], succeeded=False)))
            expect(call("result", conflicting_reserve), (409, b"CONFLICT"))
            expect(coordinator("SELECT conflicting_result_seen,succeeded FROM ns_serial_saga_intent WHERE operation='reserve';"),
                   "t|t")
            capture_attempt = 1
            if exhausted:
                for capture_attempt in range(2, 6):
                    make_due()
                    progress()
                    expect(coordinator("SELECT attempt,result_json IS NULL FROM ns_serial_saga_intent WHERE operation='capture';"),
                           f"{capture_attempt}|t")
                make_due()
                progress()
                expect(call("status", saga), (200, b"NEEDS_ATTENTION|1|capture"))
                expect(coordinator("SELECT attention_reason FROM ns_serial_saga;"), "ATTEMPTS_EXHAUSTED")
                expect(traffic[("/serial/dispatch", "capture")], 1)
                expect(traffic[("/serial/query", "capture")], 4)
            elif attention_evidence:
                coordinator("""
                    UPDATE ns_serial_saga_intent SET deadline_ms=0,due_ms=0,lease_until_ms=NULL WHERE operation='capture';
                """)
                progress()
                expect(call("status", saga), (200, b"NEEDS_ATTENTION|1|capture"))
                expect(coordinator("SELECT attention_reason FROM ns_serial_saga;"), "DEADLINE")
            plan = json.dumps({"migrationId": members[0][0]["plan"]["migration"] if members else "serial-move",
                               "scope": {"namespace": "serial-fixture", "tenant": "local", "caller": "checkout"},
                               "source": source_endpoint, "target": target_endpoint, "legacyCommandScopes": ["checkout"],
                               "capacityPool": "serial-fixture",
                               **({"businessTables": tables_in_plan} if business_start else {}),
                               **({"dependencies": [member for member, _, _ in members]} if members else {}),
                               **({"dependencyGroup": dependency_group} if dependency_group else {}),
                               **({"timerDependencies": [timer_dependency[0]]} if timer_dependency else {})})
            target_proc, target_port = boot(target_uri, target_endpoint)
            if business_start:
                for tables in ([], ["different_table"]):
                    wrong = json.dumps(dict(json.loads(plan), businessTables=tables))
                    expect(call("move-prepare", wrong, operator), (409, b"FENCED"))
                    expect(request(target_port, "/serial/move-reserve", wrong, operator), (409, b"FENCED"))
            if not members and not late_drain and not settlement_lock:
                wrong_proc, wrong_port = boot(capacity_pool="disabled")
                unmetered = json.loads(plan)
                del unmetered["capacityPool"]
                expect(request(wrong_port, "/serial/move-prepare", json.dumps(unmetered), operator),
                       (409, b"FENCED"))
                kill(wrong_proc)
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_cutover;"), "0")
                expect(coordinator("SELECT pool FROM ns_serial_saga_scope_capacity;"), "serial-fixture")
            expect(call("move-prepare", plan, operator), (200, b"PREPARED"))
            expect(request(target_port, "/serial/move-reserve", plan, operator), (200, b"RESERVED"))
            if cancel_migration:
                # Payment committed, but the mismatched reply left capture awaiting proof.
                command_id = "cancel-after-capture"
                cancel = json.dumps(dict(sagaId=saga, commandId=command_id, reason="customer cancelled",
                                         expectedVersion=int(coordinator("SELECT revision FROM ns_serial_saga;"))))
                applied = call("cancel", cancel, operator)
                expect(applied[0], 200)
                decision = json.loads(applied[1])
                expect(decision["decision"], "APPLIED")
                rid = decision["receiptId"]
                binding_query = "SELECT cancel_binding FROM ns_serial_saga WHERE stop_reason='CANCELLED';"
                if legacy_cancel:
                    coordinator(binding_sql)
                    reconcile_cancel(uri, coordinator, json.loads(cancel), rid, binding_query)
                binding = coordinator(binding_query)
                expect(json.loads(binding)["receiptId"], rid)
                expect("customer cancelled" in binding, False)
                local_cancel = [json.dumps(dict(receiptId=rid)), json.dumps(dict(kind="cancel", commandId=command_id))]
                decision_view = (200, f"{rid}|{command_id}|APPLIED".encode())
                for query in local_cancel:
                    expect(call("local-management-audit", query), (401, b"UNAUTHORIZED"))
                    expect(call("local-management-audit", query, operator), decision_view)
                target("ALTER TABLE ns_serial_saga RENAME COLUMN cancel_binding TO absent_binding;")
                expect(call("move-freeze", plan, operator), (409, b"FENCED"))
                expect(coordinator("SELECT phase,drain_deadline IS NULL FROM ns_serial_saga_cutover;"), "SOURCE|t")
                target("ALTER TABLE ns_serial_saga RENAME COLUMN absent_binding TO cancel_binding;")
                if not legacy_cancel:
                    saved = coordinator("SELECT decided_at::text FROM nd_management_audit WHERE receipt_id=:'rid'::uuid;", rid=rid)
                    coordinator(CANCEL_AUDIT_DAMAGE[0] + " WHERE receipt_id=:'rid'::uuid;", rid=rid)
                    expect(call("move-freeze", plan, operator), (503, b"UNKNOWN"))
                    expect(coordinator("SELECT phase,drain_deadline IS NULL FROM ns_serial_saga_cutover;"), "SOURCE|t")
                    coordinator("UPDATE nd_management_audit SET decided_at=:'saved'::timestamptz WHERE receipt_id=:'rid'::uuid;",
                                saved=saved, rid=rid)
                coordinator("UPDATE ns_serial_saga SET cancel_binding=NULL WHERE stop_reason='CANCELLED';")
                expect(call("move-freeze", plan, operator), (503, b"UNKNOWN"))
                expect(reconcile_cancel(uri, coordinator, json.loads(cancel), rid, binding_query), binding)
                retired = call("move-freeze", plan, operator)
                expect(retired[0], 200)
                expect(call("cancel", cancel, operator), (409, b"FENCED"))
                if not legacy_cancel:
                    target("""
                        CREATE FUNCTION break_audit() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            NEW.decided_at := '0001-01-01 00:00:00+00 BC';
                            RETURN NEW;
                        END $$;
                        CREATE TRIGGER break_audit BEFORE INSERT ON nd_management_audit
                            FOR EACH ROW EXECUTE FUNCTION break_audit();
                    """)
                    expect(request(target_port, "/serial/move-activate", plan, operator), (503, b"UNKNOWN"))
                    expect(target("SELECT phase,(SELECT count(*) FROM ns_serial_saga),"
                                  "(SELECT count(*) FROM nd_management_command),(SELECT count(*) FROM nd_management_audit),"
                                  "(SELECT count(*) FROM fixture_start_effect) FROM ns_serial_saga_cutover;"), "STANDBY|0|0|0|0")
                    target("DROP TRIGGER break_audit ON nd_management_audit; DROP FUNCTION break_audit();")
                target("""
                    CREATE FUNCTION break_binding() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        NEW.cancel_binding := jsonb_set(NEW.cancel_binding,'{proof}',to_jsonb(repeat('0',64)));
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER break_binding BEFORE INSERT ON ns_serial_saga
                        FOR EACH ROW EXECUTE FUNCTION break_binding();
                """)
                expect(request(target_port, "/serial/move-activate", plan, operator), (503, b"UNKNOWN"))
                expect(target("SELECT phase,(SELECT count(*) FROM ns_serial_saga),"
                              "(SELECT count(*) FROM nd_management_command),(SELECT count(*) FROM fixture_start_effect)"
                              " FROM ns_serial_saga_cutover;"), "STANDBY|0|0|0")
                kill(target_proc)
                target("DROP TRIGGER break_binding ON ns_serial_saga; DROP FUNCTION break_binding();")
                target_proc, target_port = boot(target_uri, target_endpoint)
                expect(call("move-freeze", plan, operator), retired)
                port = target_port
                activated = call("move-activate", plan, operator)
                expect(activated[0], 200)
                expect(call("move-activate", plan, operator), activated)
                expect(target(binding_query), binding)
                expect(target(orders), f"{saga}|order-7")
                expect(target(effects), f"{saga}|7")
                audits = (json.dumps(dict(plan=json.loads(plan), receiptId=rid)),
                          json.dumps(dict(plan=json.loads(plan), kind="cancel", commandId=command_id)))

                def verify_cancel():
                    expect(call("cancel", cancel, operator), applied)
                    expect(call("cancel-status", cancel, operator), applied)
                    for query in local_cancel:
                        expect(call("local-management-audit", query, operator), decision_view)
                    for query in audits:
                        expect(call("management-audit", query, operator),
                               (200, f"{rid}|{command_id}|APPLIED".encode()))

                verify_cancel()
                if not legacy_cancel:
                    cancel_evidence_sql = """
                        SELECT a.decided_at::text,c.digest FROM nd_management_command c
                        JOIN nd_management_audit a USING(receipt_id) WHERE c.receipt_id=:'rid'::uuid;
                    """
                    original_cancel = target(cancel_evidence_sql, rid=rid)
                    decided_at, cancel_digest = original_cancel.split("|")
                    for damage in CANCEL_AUDIT_DAMAGE:
                        target(damage + " WHERE receipt_id=:'rid'::uuid;", rid=rid)
                        expect(call("cancel-status", cancel, operator), (503, b"UNKNOWN"))
                        expect(call("cancel", cancel, operator), (503, b"UNKNOWN"))
                        for route, selectors in (("local-management-audit", local_cancel),
                                                 ("management-audit", audits)):
                            for query in selectors:
                                expect(call(route, query, operator), (503, b"UNKNOWN"))
                        target("""
                            BEGIN;
                            UPDATE nd_management_audit SET decided_at=:'saved_at'::timestamptz WHERE receipt_id=:'rid'::uuid;
                            UPDATE nd_management_command SET digest=:'digest' WHERE receipt_id=:'rid'::uuid;
                            COMMIT;
                        """, rid=rid, saved_at=decided_at, digest=cancel_digest)
                        expect(target(cancel_evidence_sql, rid=rid), original_cancel)
                        verify_cancel()
                        expect(target(binding_query), binding)
                        expect(target("""
                            SELECT c.command_id,receipt_id,c.outcome,a.outcome FROM nd_management_command c
                            FULL JOIN nd_management_audit a USING(receipt_id) ORDER BY c.command_id COLLATE "C";
                        """), f"{command_id}|{rid}|APPLIED|APPLIED\npre-terminal|{pre_terminal['receiptId']}|CONFLICT|CONFLICT")
                target("UPDATE ns_serial_saga SET cancel_binding=jsonb_set(cancel_binding,'{proof}',to_jsonb(repeat('0',64)));")
                for query in local_cancel:
                    expect(call("local-management-audit", query, operator), (503, b"UNKNOWN"))
                for route in ("cancel", "cancel-status"):
                    expect(call(route, cancel, operator), (409, b"FENCED"))
                for query in audits:
                    expect(call("management-audit", query, operator), (503, b"UNKNOWN"))
                target("UPDATE ns_serial_saga SET cancel_binding=:'saved'::jsonb;", saved=binding)
                target("DELETE FROM fixture_start_effect;")
                for query in audits:
                    expect(call("management-audit", query, operator), (503, b"UNKNOWN"))
                for query in local_cancel:
                    expect(call("local-management-audit", query, operator), (503, b"UNKNOWN"))
                target("INSERT INTO fixture_start_effect SELECT saga_id,7 FROM ns_saga_start;")
                verify_cancel()

                stop(target_proc)
                release_old_reply.set()  # Drop the refund reply without blocking the automatic worker.
                proc, port = boot(target_uri, target_endpoint, auto=True)
                deadline = time.monotonic() + 16
                while call("status", saga) != (200, b"COMPENSATED|1|"):
                    assert time.monotonic() < deadline, "target did not finish cancellation"
                    time.sleep(.05)
                verify_cancel()
                expect(traffic[("/serial/dispatch", "refund")], 1)
                expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
                restored_uri = restore_cancel(stack, target_uri, binding_query, binding)
                worker, replica = boot(restored_uri, target_endpoint, auto=True)
                expect(request(replica, "/serial/cancel", cancel, operator), (409, b"FENCED"))
                stop(worker)
                target("""
                    UPDATE ns_serial_saga_retention SET terminal_at=clock_timestamp()-interval '2 minutes';
                    UPDATE ns_serial_saga_intent SET deadline_ms=1,due_ms=0;
                """)
                revision = int(target("SELECT revision FROM ns_serial_saga;"))
                archive_wire = json.dumps(dict(sagaId=saga, commandId="archive-cancelled", expectedRevision=revision))
                archive_state = """
                    SELECT s.revision,s.input_json,to_jsonb(r),
                        (SELECT jsonb_object_agg(invocation_id,payload_json) FROM ns_serial_saga_intent),
                        (SELECT jsonb_agg(c ORDER BY receipt_id) FROM nd_management_command c),
                        (SELECT jsonb_agg(a ORDER BY receipt_id) FROM nd_management_audit a)
                    FROM ns_serial_saga s JOIN ns_serial_saga_retention r USING(saga_id);
                """
                before_archive = target(archive_state)
                break_binding = """
                    UPDATE ns_serial_saga SET cancel_binding=jsonb_set(cancel_binding,'{proof}',to_jsonb(repeat('0',64)))
                    WHERE stop_reason='CANCELLED';
                """
                restore_binding = "UPDATE ns_serial_saga SET cancel_binding=:'saved'::jsonb WHERE stop_reason='CANCELLED';"
                target(break_binding)
                expect(call("archive", archive_wire, operator), (409, b"FENCED"))
                expect(target(archive_state), before_archive)
                target(restore_binding, saved=binding)
                saved_time = target("SELECT decided_at::text FROM nd_management_audit WHERE receipt_id=:'rid'::uuid;", rid=rid)
                target(CANCEL_AUDIT_DAMAGE[0] + " WHERE receipt_id=:'rid'::uuid;", rid=rid)
                expect(call("archive", archive_wire, operator), (409, b"FENCED"))
                target("UPDATE nd_management_audit SET decided_at=:'stamp'::timestamptz WHERE receipt_id=:'rid'::uuid;",
                       stamp=saved_time, rid=rid)
                expect(target(archive_state), before_archive)
                archive_reply = call("archive", archive_wire, operator)
                expect(archive_reply[0], 200)
                expect(json.loads(archive_reply[1])["decision"], "APPLIED")
                expect(target("""
                    SELECT s.revision,s.input_json='null',r.archived_at IS NOT NULL,
                        (SELECT bool_and(payload_json='null') FROM ns_serial_saga_intent)
                    FROM ns_serial_saga s JOIN ns_serial_saga_retention r USING(saga_id);
                """), f"{revision + 1}|t|t|t")
                after_archive = target(archive_state)
                target(break_binding)
                for route in ("archive", "archive-status"):
                    expect(call(route, archive_wire, operator), (409, b"FENCED"))
                target(restore_binding, saved=binding)
                for route in ("archive", "archive-status"):
                    expect(call(route, archive_wire, operator), archive_reply)
                expect(target(archive_state), after_archive)
                verify_cancel()
                expect(traffic[("/serial/dispatch", "refund")], 1)
                print(f"Serial Saga cancel migration PASS: legacy={legacy_cancel}, bound receipt, audits, restore, one refund")
                return
            if not members and not late_drain and not settlement_lock:
                # Upgrade a V020 standby using only its durable plan, without a live process choosing the pool.
                target("DROP TABLE ns_serial_saga_scope_capacity;")
                target((ROOT / "neton-saga/sql/postgresql/V021__serial_saga_scope_capacity.sql").read_text())
                expect(target("SELECT pool FROM ns_serial_saga_scope_capacity;"), "serial-fixture")
            expect(call("start-status", "original"), first)
            expect(call("start-status", "missing"), (404, b"UNKNOWN"))
            expect(request(target_port, "/serial/start-status", "original", token), (409, b"FENCED"))
            expect(request(target_port, "/serial/status", saga, token), (409, b"FENCED"))
            receipt_checks = []
            if not late_drain:
                cancel_wire = json.dumps(dict(sagaId=saga, commandId="stale-cancel", expectedVersion=9999, reason="test"))
                recovery_wire = json.dumps(dict(evidence["capture"], commandId="stale-recovery",
                                                expectedRevision=9999, evidenceId="original-capture"))
                for route, wire in (("archive", json.dumps(archived)), ("cancel", cancel_wire), ("recover", recovery_wire)):
                    reply = call(route, wire, operator)
                    expect(reply[0], 200)
                    expect(json.loads(reply[1])["decision"], "CONFLICT")
                    expect(call(route + "-status", wire, operator), reply)
                    expect(request(target_port, f"/serial/{route}-status", wire, operator), (409, b"FENCED"))
                    receipt_checks.append((route + "-status", wire, reply))
            pending = "SELECT invocation_id,lane FROM ns_serial_saga_pending_capacity ORDER BY invocation_id;"
            source_pending = coordinator(pending)
            fence = """SELECT pg_backend_pid() FROM pg_advisory_xact_lock_shared(hashtextextended(
                '{"namespace":"serial-fixture","tenant":"local","caller":"checkout"}',1852404583));"""
            if receipt_checks:
                with _hold_fixture_lock(coordinator, fence.replace("_lock_shared", "_lock"), "Saga lookup contention"):
                    for route, wire, _ in receipt_checks:
                        expect(call(route, wire, operator), (409, b"FENCED"))
                    expect(call("start-status", "original"), (409, b"FENCED"))
                    expect(call("status", saga), (409, b"FENCED"))
                for route, wire, reply in receipt_checks:
                    expect(call(route, wire, operator), reply)
            with _hold_fixture_lock(coordinator, fence, "serial saga shared writer"):
                started = time.monotonic()
                expect(call("move-freeze", plan, operator), (503, b"MAINTENANCE_BUSY"))
                assert time.monotonic() - started < 3, "freeze waited for a continuously held shared scope lock"
                expect(coordinator("SELECT phase,drain_deadline IS NULL FROM ns_serial_saga_cutover;"), "SOURCE|t")
                expect(coordinator(pending), source_pending)
            if late_drain:
                capture = evidence["capture"]
                capture_wire = json.dumps(capture)
                coordinator("""
                    UPDATE ns_serial_saga_intent SET lease_until_ms=(extract(epoch FROM clock_timestamp())*1000)::bigint+60000
                    WHERE operation='capture';
                """)
                expect(call("move-freeze", plan, operator), (409, b"FENCED"))
                expect(call("start-status", "original"), first)
                expect(call("status", saga)[0], 200)
                expect(call("result", capture_wire), (503, b"RETRY_AUTHORITY"))
                coordinator("""
                    UPDATE ns_serial_saga_cutover SET drain_deadline=clock_timestamp()-interval '1 second';
                    UPDATE ns_serial_saga_intent SET lease_until_ms=1 WHERE operation='capture';
                """)
                state = "SELECT revision,stop_reason IS NULL FROM ns_serial_saga;"
                before = coordinator(state)
                expect(call("result", capture_wire, "wrong-token"), (401, b"UNAUTHORIZED"))
                wrong_ref = json.dumps(dict(capture, ref=dict(capture["ref"], invocationId="unknown-capture")))
                expect(call("result", wrong_ref), (409, b"NOT_MATCHED"))
                wire = json.dumps(dict(capture, result=dict(capture["result"], schemaVersion=99)))
                expect(call("result", wire), (400, b"INVALID"))
                with _hold_fixture_lock(coordinator, fence.replace("_lock_shared", "_lock"), "serial saga exclusive writer"):
                    expect(call("result", capture_wire), (503, b"RETRY_AUTHORITY"))
                with _hold_fixture_lock(coordinator, "SELECT pg_backend_pid() FROM ns_serial_saga FOR UPDATE;", "saga checkpoint"):
                    expect(call("result", capture_wire), (503, b"RETRY_AUTHORITY"))
                if late_drain == "evidence-first":
                    # Pool lookup follows the shared scope lock but precedes checkpoint settlement.
                    with _hold_fixture_lock(coordinator, """
                        LOCK TABLE ns_serial_saga_scope_capacity IN ACCESS EXCLUSIVE MODE;
                        SELECT pg_backend_pid();
                    """, "serial saga authority lookup"):
                        expect(call("result", capture_wire), (503, b"RETRY_AUTHORITY"))
                        with _hold_fixture_lock(coordinator, fence.replace("_lock_shared", "_lock"),
                                                "serial saga released evidence fence"):
                            expect(coordinator(state), before)
                    snapshot = """
                        SELECT row_to_json(s),row_to_json(i) FROM ns_serial_saga s
                        JOIN ns_serial_saga_intent i ON s.current_invocation=i.invocation_id;
                    """
                    saved = coordinator(snapshot)
                    coordinator("CREATE SEQUENCE evidence_witness;")
                    for count, mutation in enumerate((
                        "NEW.drain_result_json := NULL",
                        "NEW.drain_result_json := jsonb_set(NEW.drain_result_json::jsonb,'{succeeded}','false')::text",
                        "UPDATE ns_serial_saga SET trace_id=repeat('d',32)",
                    ), 1):
                        coordinator(f"""
                            CREATE FUNCTION alter_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN {mutation}; PERFORM nextval('evidence_witness'); RETURN NEW; END $$;
                            CREATE TRIGGER alter_evidence BEFORE UPDATE OF drain_result_json ON ns_serial_saga_intent
                            FOR EACH ROW EXECUTE FUNCTION alter_evidence();
                        """)
                        expect(call("result", capture_wire)[0], 500)
                        expect(coordinator("SELECT last_value,is_called FROM evidence_witness;"), f"{count}|t")
                        expect(coordinator(snapshot), saved)
                        coordinator("DROP TRIGGER alter_evidence ON ns_serial_saga_intent; DROP FUNCTION alter_evidence();")
                    print("DC-49 drain evidence PASS: no RECORDED on dropped, replaced or misattributed result")
                    binding = "SELECT to_jsonb(c) FROM ns_serial_saga_cutover c;"
                    pinned = coordinator(binding)
                    coordinator("CREATE SEQUENCE drain_fence_seen;")
                    for count, damage in enumerate((
                        "UPDATE ns_serial_saga_cutover SET drain_deadline=drain_deadline-interval '1 second'",
                        "UPDATE ns_serial_saga_cutover SET drain_deadline=clock_timestamp()+interval '1 hour'",
                        """UPDATE ns_serial_saga_cutover SET plan=jsonb_set(plan::jsonb,'{migrationId}',
                           '"replaced"'::jsonb)::text""",
                        "UPDATE ns_serial_saga_scope_capacity SET pool=NULL",
                    ), 1):
                        coordinator(f"""
                            CREATE FUNCTION alter_drain_fence() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN {damage}; IF FOUND THEN PERFORM nextval('drain_fence_seen'); END IF; RETURN NULL; END $$;
                            CREATE CONSTRAINT TRIGGER alter_drain_fence AFTER UPDATE ON ns_serial_saga_intent
                                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.drain_result_json IS NOT NULL)
                                EXECUTE FUNCTION alter_drain_fence();
                        """)
                        expect(call("result", capture_wire), (503, b"RETRY_AUTHORITY"))
                        expect(coordinator("SELECT last_value,is_called FROM drain_fence_seen;"), f"{count}|t")
                        expect(coordinator(binding), pinned)
                        expect(coordinator("SELECT pool FROM ns_serial_saga_scope_capacity;"), "serial-fixture")
                        expect(coordinator(snapshot), saved)
                        coordinator("DROP TRIGGER alter_drain_fence ON ns_serial_saga_intent; DROP FUNCTION alter_drain_fence();")
                    print("DC-41/DC-49 PASS: late evidence cannot replace the plan, move the drain deadline or detach the pool")
                coordinator("""
                    CREATE TABLE fixture_serial_drain_commit (id int PRIMARY KEY);
                    INSERT INTO fixture_serial_drain_commit VALUES(1);
                    CREATE FUNCTION hold_serial_drain_commit() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        -- Only the injected lock is allowed to wait; retain the statement deadline.
                        PERFORM set_config('lock_timeout','0',true);
                        PERFORM id FROM fixture_serial_drain_commit WHERE id=1 FOR UPDATE;
                        RETURN NEW;
                    END $$;
                """)
                if evidence_first:
                    coordinator("""
                        CREATE CONSTRAINT TRIGGER hold_serial_drain_evidence AFTER UPDATE ON ns_serial_saga_intent
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.drain_result_json IS NOT NULL)
                        EXECUTE FUNCTION hold_serial_drain_commit();
                    """)
                else:
                    coordinator("""
                        CREATE TRIGGER hold_serial_drain_freeze BEFORE UPDATE OF phase ON ns_serial_saga_cutover
                        FOR EACH ROW WHEN (NEW.phase='RETIRED') EXECUTE FUNCTION hold_serial_drain_commit();
                    """)
                barrier = "LOCK TABLE fixture_serial_drain_commit IN EXCLUSIVE MODE; SELECT pg_backend_pid();"
                with ThreadPoolExecutor(max_workers=1) as pool:
                    with _hold_fixture_lock(coordinator, barrier, "serial Saga drain commit") as blocked:
                        if evidence_first:
                            first_result = pool.submit(call, "result", capture_wire)
                            blocked(1)
                            expect(call("move-freeze", plan, operator), (503, b"MAINTENANCE_BUSY"))
                        else:
                            first_result = pool.submit(call, "move-freeze", plan, operator)
                            blocked(1)
                            expect(call("result", capture_wire), (503, b"RETRY_AUTHORITY"))
                        expect(coordinator("SELECT phase FROM ns_serial_saga_cutover;"), "DRAINING")
                        expect(coordinator("SELECT drain_result_json IS NULL FROM ns_serial_saga_intent WHERE operation='capture';"), "t")
                    reply = first_result.result(timeout=8)
                if evidence_first:
                    expect(reply, (200, b"RECORDED"))
                    expect(call("result", capture_wire), (200, b"DUPLICATE"))
                    wire = json.dumps(dict(capture, result=dict(capture["result"], succeeded=False)))
                    expect(call("result", wire), (409, b"CONFLICT"))
                else:
                    expect(reply[0], 200)
                    expect(call("move-retirement", plan, operator), reply)
                expect(coordinator(state), before)
                staged = "t|t" if evidence_first else "t|f"
                expect(coordinator("SELECT result_json IS NULL,drain_result_json IS NOT NULL FROM ns_serial_saga_intent WHERE operation='capture';"), staged)
                expect(call("tick"), (200, b"IDLE"))
                kill(proc)
                proc, port = boot()
                expect(call("result", capture_wire), (200, b"DUPLICATE") if evidence_first
                       else (503, b"RETRY_AUTHORITY"))
            if business_start:
                if linked_business:
                    expect(coordinator(orders), f"{saga}|order-7")
                    target("""ALTER TABLE fixture_start_order ADD CONSTRAINT cycle_fk
                               FOREIGN KEY(saga_id) REFERENCES fixture_start_effect(saga_id);""")
                    expect(call("move-freeze", plan, operator), (409, b"FENCED"))
                    expect(coordinator("SELECT phase FROM ns_serial_saga_cutover;"), "SOURCE")
                    target("ALTER TABLE fixture_start_order DROP CONSTRAINT cycle_fk;")
                target("ALTER TABLE fixture_start_effect DROP CONSTRAINT fixture_start_effect_saga_id_fkey;")
                expect(call("move-freeze", plan, operator), (409, b"FENCED"))
                expect(coordinator("SELECT phase FROM ns_serial_saga_cutover;"), "SOURCE")
                target("ALTER TABLE fixture_start_effect ADD FOREIGN KEY(saga_id) REFERENCES ns_saga_start(saga_id);")
                coordinator("DELETE FROM fixture_start_effect;")
                expect(call("move-freeze", plan, operator), (409, b"FENCED"))
                expect(coordinator("SELECT phase,receipt_id IS NULL FROM ns_serial_saga_cutover;"), "DRAINING|t")
                expect(coordinator(pending), source_pending)
                coordinator("INSERT INTO fixture_start_effect SELECT saga_id,7 FROM ns_saga_start;")
                # A sequence survives rollback, distinguishing the late write from an earlier failure.
                coordinator("""CREATE SEQUENCE retirement_write_seen;
                    CREATE FUNCTION late_retirement_effect() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE fixture_start_effect SET amount=amount+1;
                        IF FOUND THEN PERFORM nextval('retirement_write_seen'); END IF;
                        RETURN NEW;
                    END $$;
                    CREATE CONSTRAINT TRIGGER late_retirement_effect AFTER UPDATE ON ns_serial_saga_cutover
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (NEW.phase='RETIRED') EXECUTE FUNCTION late_retirement_effect();""")
                expect(call("move-freeze", plan, operator)[0], 500)
                expect(coordinator("SELECT is_called FROM retirement_write_seen;"), "t")
                kill(proc)
                coordinator("""DROP TRIGGER late_retirement_effect ON ns_serial_saga_cutover;
                    DROP FUNCTION late_retirement_effect();""")
                proc, port = boot()
                expect(coordinator("""SELECT phase,receipt_id IS NULL,digest IS NULL,snapshot IS NULL,
                    (SELECT bool_and(amount=7) FROM fixture_start_effect) FROM ns_serial_saga_cutover;"""),
                       "DRAINING|t|t|t|t")
                expect(coordinator(pending), source_pending)
                # Worker permits are local to the source and absent from the exported snapshot.
                coordinator("""
                    CREATE SEQUENCE retirement_permit_seen;
                    CREATE FUNCTION late_retirement_permit() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        INSERT INTO ns_serial_saga_worker_capacity(scope,invocation_id,lane,attempt,lease_until_ms)
                        SELECT 'serial-fixture',invocation_id,'NORMAL',1,
                               floor(extract(epoch FROM clock_timestamp())*1000)::bigint+60000
                        FROM ns_serial_saga_intent WHERE operation='reserve';
                        IF FOUND THEN PERFORM nextval('retirement_permit_seen'); END IF;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER late_retirement_permit AFTER UPDATE ON ns_serial_saga_cutover
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                        WHEN (NEW.phase='RETIRED') EXECUTE FUNCTION late_retirement_permit();
                """)
                expect(call("move-freeze", plan, operator)[0], 500)
                expect(coordinator("SELECT is_called FROM retirement_permit_seen;"), "t")
                expect(coordinator("""SELECT phase,receipt_id IS NULL,digest IS NULL,snapshot IS NULL
                    FROM ns_serial_saga_cutover;"""), "DRAINING|t|t|t")
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
                expect(coordinator(pending), source_pending)
                coordinator("DROP TRIGGER late_retirement_permit ON ns_serial_saga_cutover;")
                print("DC-39/DC-47 retirement PASS: deferred source permit rolls back retirement and slot release")
                expect(call("tick"), (200, b"IDLE"))
                expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
            expect(call("move-freeze", plan, operator)[0], 200)
            print("DC-49 serial Saga maintenance PASS: busy scope returns without changing phase; original plan retries")
            expect(coordinator(pending), "")
            audit_wire = json.dumps({"plan": json.loads(plan), "receiptId": pre_terminal["receiptId"]})
            audit_key = json.dumps(dict(plan=json.loads(plan), kind="archive", commandId="pre-terminal"))
            for peer_port in (target_port, port):
                expect(request(peer_port, "/serial/management-audit", audit_key, operator), (503, b"UNKNOWN"))
            expect(request(target_port, "/serial/management-audit", audit_wire, operator), (503, b"UNKNOWN"))
            expect(call("management-audit", audit_wire, operator), (503, b"UNKNOWN"))
            expect(call("start-status", "original"), (409, b"FENCED"))
            expect(call("status", saga), (409, b"FENCED"))
            for route, wire, _ in receipt_checks:
                expect(call(route, wire, operator), (409, b"FENCED"))
            expect(call("tick"), (200, b"IDLE"))
            expect(call("start", start_wire), (409, b"FENCED"))
            expect(call("result", json.dumps(evidence["capture"])), (503, b"RETRY_AUTHORITY"))
            if members:
                activate = "/serial/move-activate"
                expect(request(target_port, activate, plan, operator), (409, b"FENCED"))
                expect(dependency_reads, [(members[0][0]["plan"]["sourceResource"], first_dependency_status)])
                expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                expect(target("SELECT count(*) FROM ns_serial_saga_pending_capacity;"), "0")
                reduced = dict(json.loads(plan), dependencies=[])
                reduced.pop("dependencyGroup", None)
                expect(request(target_port, activate, json.dumps(reduced), operator), (409, b"FENCED"))
                for index, (member, _, open_target) in enumerate(members):
                    open_target()
                    if index == 0 and not dependency_group:
                        # The first target deliberately returns a different manifest on its first read.
                        expect(request(target_port, activate, plan, operator), (409, b"FENCED"))
                        expect(dependency_reads[-1], (member["plan"]["sourceResource"], 200))
                    if index + 1 < len(members):
                        expect(request(target_port, activate, plan, operator), (409, b"FENCED"))
                        expect(dependency_reads[-1][0], members[index + 1][0]["plan"]["sourceResource"])
                        assert dependency_reads[-1][1] in (404, 409), dependency_reads
                        expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                        expect(target(pending), "")
                        expect(request(target_port, "/serial/tick", "", token), (200, b"IDLE"))
                        expect(request(target_port, "/serial/start", start_wire, token), (409, b"FENCED"))
                        reads = len(dependency_reads)
                        reduced = dict(json.loads(plan), dependencies=[entry[0] for entry in members[:index + 1]])
                        reduced.pop("dependencyGroup", None)
                        expect(request(target_port, activate, json.dumps(reduced), operator), (409, b"FENCED"))
                        expect(len(dependency_reads), reads)
                if dependency_group:
                    change_group_once = True
                    expect(request(target_port, activate, plan, operator), (409, b"FENCED"))
                    assert not change_group_once, "the mismatched group receipt was never delivered"
                    expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                    expect(target(pending), "")
                if timer_dependency:
                    expect(request(target_port, activate, plan, operator), (409, b"FENCED"))
                    expect(dependency_reads[-1][0], timer_dependency[0]["source"])
                    assert dependency_reads[-1][1] in (404, 409), dependency_reads
                    expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                    expect(target(pending), "")
                    reduced = dict(json.loads(plan), timerDependencies=[])
                    expect(request(target_port, activate, json.dumps(reduced), operator), (409, b"FENCED"))
                    kill(target_proc)
                    target_proc, target_port = boot(target_uri, target_endpoint)
                    reads = len(dependency_reads)
                    expect(request(target_port, activate, plan, operator), (409, b"FENCED"))
                    expect(dependency_reads[reads:-1], [(m["plan"]["sourceResource"], 200) for m, _, _ in members])
                    expect(dependency_reads[-1][0], timer_dependency[0]["source"])
                    assert dependency_reads[-1][1] in (404, 409), dependency_reads
                    expect(request(target_port, "/serial/management-audit", audit_key, operator), (503, b"UNKNOWN"))
                    timer_dependency[2]()
                    if business_start:
                        # A deferred write after the last dependency receipt must abort the
                        # entire import. The sequence witnesses execution even on rollback.
                        target("""CREATE SEQUENCE late_write_seen;
                            CREATE FUNCTION late_effect() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN
                                UPDATE fixture_start_effect SET amount=amount+1;
                                IF FOUND THEN PERFORM nextval('late_write_seen'); END IF;
                                RETURN NEW;
                            END $$;
                            CREATE CONSTRAINT TRIGGER late_effect AFTER UPDATE ON ns_serial_saga_cutover
                            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                            WHEN (NEW.timer_dependency_evidence IS NOT NULL) EXECUTE FUNCTION late_effect();""")
                        expect(request(target_port, activate, plan, operator)[0], 500)
                        expect(target("SELECT is_called FROM late_write_seen;"), "t")
                        kill(target_proc)
                        target("DROP TRIGGER late_effect ON ns_serial_saga_cutover; DROP FUNCTION late_effect();")
                        target_proc, target_port = boot(target_uri, target_endpoint)
                        expect(target("""SELECT phase,receipt_id IS NULL,dependency_evidence IS NULL,
                            timer_dependency_evidence IS NULL,(SELECT count(*) FROM ns_saga_start),
                            (SELECT count(*) FROM nd_management_audit) FROM ns_serial_saga_cutover;"""),
                               "STANDBY|t|t|t|0|0")
                        expect(target(effects), "")
                        expect(target(pending), "")
                        expect(request(target_port, "/serial/tick", "", token), (200, b"IDLE"))
                        expect(request(target_port, "/serial/management-audit", audit_key, operator), (503, b"UNKNOWN"))
                        expect(call("management-audit", audit_key, operator), (503, b"UNKNOWN"))
                        print("DC-40/41/47 mixed activation: deferred business change rolls back all evidence before restart")
                for fault in ("missing", "replaced"):
                    recheck_fault, recheck_reads = fault, 0
                    try:
                        expect(request(target_port, activate, plan, operator), (409, b"FENCED"))
                        expect(recheck_reads, 2)
                    finally:
                        recheck_fault = None
                    expect(target("""
                        SELECT phase,receipt_id IS NULL,dependency_evidence IS NULL,
                               (SELECT count(*) FROM ns_saga_start),(SELECT count(*) FROM nd_management_audit)
                        FROM ns_serial_saga_cutover;
                    """), "STANDBY|t|t|0|0")
                    expect(target(pending), "")
                    expect(request(target_port, "/serial/result", json.dumps(evidence["capture"]), token),
                           (503, b"RETRY_AUTHORITY"))
                print("DC-41/DC-47 PASS: unavailable or replaced member on final read keeps coordinator closed")
            if business_start:
                expect(call("enqueue", start_wire), (409, b"FENCED"))
                target("""CREATE FUNCTION skip_effect() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RETURN NULL; END $$;
                    CREATE TRIGGER skip_effect BEFORE INSERT ON fixture_start_effect
                    FOR EACH ROW EXECUTE FUNCTION skip_effect();""")
                expect(request(target_port, "/serial/move-activate", plan, operator)[0], 500)
                expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                expect(target("SELECT count(*) FROM ns_saga_start;"), "0")
                expect(target(effects), "")
                if linked_business:
                    expect(target(orders), "")
                expect(target(pending), "")
                target("DROP TRIGGER skip_effect ON fixture_start_effect; DROP FUNCTION skip_effect();")
            # A target without V016 must not silently discard the durable diagnostic.
            target("ALTER TABLE ns_serial_saga_intent DROP COLUMN conflicting_result_seen;")
            expect(request(target_port, "/serial/move-activate", plan, operator)[0], 500)
            expect(target("SELECT count(*) FROM ns_serial_saga_intent;"), "0")
            expect(target("SELECT count(*) FROM ns_serial_saga_cutover WHERE phase='ACTIVE';"), "0")
            target((ROOT / "neton-saga/sql/postgresql/V016__serial_saga_result_conflict.sql").read_text())
            target("ALTER TABLE ns_serial_saga DROP COLUMN trace_id, DROP COLUMN start_span_id;")
            expect(request(target_port, "/serial/move-activate", plan, operator)[0], 500)
            expect(target("SELECT count(*) FROM ns_serial_saga;"), "0")
            expect(target("SELECT count(*) FROM ns_serial_saga_cutover WHERE phase='ACTIVE';"), "0")
            target((ROOT / "neton-saga/sql/postgresql/V017__serial_saga_trace.sql").read_text())
            if evidence_first:
                target("ALTER TABLE ns_serial_saga_intent DROP COLUMN drain_result_json;")
                expect(request(target_port, "/serial/move-activate", plan, operator)[0], 500)
                expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                expect(target("SELECT count(*) FROM ns_serial_saga_intent;"), "0")
                target((ROOT / "neton-saga/sql/postgresql/V020__serial_saga_drain_result.sql").read_text())
            if members:
                evidence_schema = ROOT / "neton-saga/sql/postgresql/V018__serial_saga_dependency_evidence.sql"
                target("ALTER TABLE ns_serial_saga_cutover DROP COLUMN dependency_evidence;")
                expect(request(target_port, "/serial/move-activate", plan, operator)[0], 500)
                expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                expect(target("SELECT count(*) FROM ns_serial_saga_intent;"), "0")
                expect(target(pending), "")
                target(evidence_schema.read_text())
                if timer_dependency:
                    timer_schema = ROOT / "neton-saga/sql/postgresql/V019__serial_saga_timer_dependency_evidence.sql"
                    target("ALTER TABLE ns_serial_saga_cutover DROP COLUMN timer_dependency_evidence;")
                    expect(request(target_port, "/serial/move-activate", plan, operator)[0], 500)
                    expect(target("SELECT phase,dependency_evidence IS NULL FROM ns_serial_saga_cutover;"), "STANDBY|t")
                    expect(target("SELECT count(*) FROM ns_serial_saga_intent;"), "0")
                    expect(target(pending), "")
                    target(timer_schema.read_text())
            else:
                # V018 is not required for an already supported standalone cutover.
                target("ALTER TABLE ns_serial_saga_cutover DROP COLUMN dependency_evidence;")
            with unread_post(target_port, "/serial/move-activate", plan, operator):
                deadline = time.monotonic() + 8
                while not (activation := target("SELECT receipt_id FROM ns_serial_saga_cutover WHERE phase='ACTIVE';")):
                    assert time.monotonic() < deadline, "target activation did not commit"
                    time.sleep(.025)
                kill(target_proc)
            proc, port = boot(target_uri, target_endpoint)
            proof_count = len(dependency_reads)
            status, receipt = call("move-activate", plan, operator)
            expect(status, 200)
            expect(len(dependency_reads), proof_count)
            expect(json.loads(receipt)["receiptId"], activation)
            if not late_drain and not settlement_lock:
                before = traffic.copy()
                profiles = "SELECT scope FROM ns_serial_saga_capacity_profile ORDER BY scope;"
                original_profiles = target(profiles)
                for wrong in ("disabled", "another-pool"):
                    rogue, other = boot(target_uri, target_endpoint, capacity_pool=wrong)
                    expect(request(other, "/serial/start-status", "original", token), first)
                    expect(request(other, "/serial/start", start_wire.replace("original", wrong), token),
                           (409, b"FENCED"))
                    expect(request(other, "/serial/tick", "", token), (409, b"FENCED"))
                    expect(request(other, "/serial/result", conflicting_reserve, token), (503, b"RETRY_AUTHORITY"))
                    for route, wire, _ in receipt_checks:
                        expect(request(other, f"/serial/{route}", wire, operator), (409, b"FENCED"))
                    for route, wire in (("cancel", cancel_wire), ("recover", recovery_wire)):
                        command = wire.replace("stale-", wrong + "-")
                        expect(request(other, "/serial/" + route, command, operator), (409, b"FENCED"))
                        expect(call(route + "-status", command, operator)[0], 404)
                    kill(rogue)
                    expect(call("start-status", wrong), (404, b"UNKNOWN"))
                    expect(target(profiles), original_profiles)
                    expect(target(pending), source_pending)
                    expect(traffic, before)
                print("DC-18/DC-39 PASS: correct epoch without the pinned pool cannot write or dispatch")
            if members:
                saved = json.loads(target("SELECT dependency_evidence FROM ns_serial_saga_cutover;"))
                expect(saved, json.loads(receipt)["dependencyEvidence"])
                expect(saved, [json.loads(lookup(json.dumps(member))[1]) for member, lookup, _ in members])
                if dependency_group:
                    expect([receipt["activationGroup"] for receipt in saved], [dependency_group] * len(members))
                    print("DC-39/DC-41 shared Saga dependency group PASS: coordinator opens last under the original group and audits each receipt")
                expect(call("move-activation", plan, operator), (status, receipt))
                # Local runtime admission must validate the same roster as the control read.
                before_damage = traffic.copy()
                captured = "SELECT to_jsonb(i) FROM ns_serial_saga_intent i WHERE operation='capture';"
                before_capture = target(captured)
                target("UPDATE ns_serial_saga_cutover SET dependency_evidence=NULL;")
                try:
                    expect(call("start-status", "original"), (409, b"FENCED"))
                    expect(call("tick"), (409, b"FENCED"))
                    expect(call("result", json.dumps(evidence["capture"])), (503, b"RETRY_AUTHORITY"))
                    expect(call("management-audit", audit_key, operator), (503, b"UNKNOWN"))
                    expect(target(captured), before_capture)
                    expect(target(pending), source_pending)
                    expect(traffic, before_damage)
                finally:
                    target("UPDATE ns_serial_saga_cutover SET dependency_evidence=:'saved'::jsonb;", saved=json.dumps(saved))
                expect(call("move-activation", plan, operator), (status, receipt))
                if timer_dependency:
                    saved_timers = json.loads(target("SELECT timer_dependency_evidence FROM ns_serial_saga_cutover;"))
                    expect(saved_timers, json.loads(receipt)["timerDependencyEvidence"])
                    expect(saved_timers, [json.loads(timer_dependency[1](json.dumps(timer_dependency[0]))[1])])
                print("DC-39/DC-41 dependency audit PASS: evidence and Saga writer activation commit together")
            expect(target(pending), source_pending)
            expect(call("start-status", "original"), first)
            expect(call("start-status", "missing"), (404, b"UNKNOWN"))
            expect(call("status", saga)[0], 200)
            print("DC-35 Saga local lookup PASS: original key and status only from the current database authority")
            expect(call("management-audit", audit_wire), (401, b"UNAUTHORIZED"))
            expect(call("management-audit", audit_wire, operator),
                   (200, f"{pre_terminal['receiptId']}|pre-terminal|CONFLICT".encode()))
            expect(call("management-audit", audit_key), (401, b"UNAUTHORIZED"))
            expect(call("management-audit", audit_key, operator),
                   (200, f"{pre_terminal['receiptId']}|pre-terminal|CONFLICT".encode()))
            wrong_kind = json.dumps(dict(plan=json.loads(plan), kind="cancel", commandId="pre-terminal"))
            expect(call("management-audit", wrong_kind, operator), (404, b"UNKNOWN"))
            for route, wire, reply in receipt_checks:
                command_id = json.loads(wire)["commandId"]
                key = json.dumps(dict(plan=json.loads(plan), kind=route.removesuffix("-status"), commandId=command_id))
                local_key = json.dumps(dict(kind=route.removesuffix("-status"), commandId=command_id))
                expect(call("local-management-audit", local_key, operator),
                       (200, f"{json.loads(reply[1])['receiptId']}|{command_id}|CONFLICT".encode()))
                expect(request(ports["source"], "/serial/local-management-audit", local_key, operator),
                       (503, b"UNKNOWN"))
                expect(call("management-audit", key, operator),
                       (200, f"{json.loads(reply[1])['receiptId']}|{command_id}|CONFLICT".encode()))
                expect(call(route, wire, operator), reply)
                expect(request(ports["source"], f"/serial/{route}", wire, operator), (409, b"FENCED"))
            if receipt_checks:
                print("DC-39 Saga command lookup PASS: standby and retired deny; activated target returns original decisions")
            expect(call("start", start_wire, traceparent=f"00-{'c' * 32}-{'d' * 16}-01"), first)
            if business_start:
                expect(target(effects), f"{saga}|7")
                if linked_business:
                    expect(target(orders), f"{saga}|order-7")
                install_wait_access(target)

                def authority(at, move, key=None):
                    query = dict(waitMillis=0, plan=move)
                    query["sagaId" if key is None else "startKey"] = saga if key is None else key
                    return request(at, "/serial/await-terminal", json.dumps(query), operator)

                pinned = json.loads(plan)
                found = authority(port, pinned)
                expect(found, (200, f"{saga}|WAITING|{target('SELECT revision FROM ns_serial_saga;')}".encode()))
                expect(authority(port, pinned, "original"), found)
                expect(authority(port, None, "original"), found)
                expect(authority(port, pinned, "missing"), (404, b"UNKNOWN"))
                for grant in (2, 3):
                    target("UPDATE serial_fixture_wait_access SET checks=0,grant_limit=:'n' WHERE lane='authority';",
                           n=str(grant))
                    expect(authority(port, pinned, "original"), (403, b"FORBIDDEN"))
                target("UPDATE serial_fixture_wait_access SET checks=0,grant_limit=NULL WHERE lane='authority';")
                expect(authority(port, pinned, "original"), found)
                # Replaying a migrated binding does not require reloading its executable definition.
                v2_only, other = boot(target_uri, target_endpoint, versions="2")
                try:
                    expect(request(other, "/serial/start-status", "original", token), first)
                    expect(authority(other, None, "original"), found)
                    expect(request(other, "/serial/enqueue", start_wire, token), first)
                    for change in (dict(version=2), dict(input="order-8")):
                        changed = json.dumps(dict(json.loads(start_wire), **change))
                        expect(request(other, "/serial/enqueue", changed, token), (409, b"CONFLICT"))
                    expect(target(effects), f"{saga}|7")
                    expect(target(pending), source_pending)
                finally:
                    kill(v2_only)
                    ports["target"] = port
                unknown = (503, b"UNKNOWN")
                target("""
                    INSERT INTO ns_saga_start(namespace,tenant,caller_scope,flow_name,start_key,flow_version,input_digest)
                    SELECT namespace,tenant,caller_scope,flow_name,'orphan',flow_version,input_digest FROM ns_saga_start;
                """)
                expect(authority(port, pinned, "orphan"), unknown)
                expect(authority(port, None, "orphan"), unknown)
                expect(call("start-status", "orphan"), (409, b"FENCED"))
                target("DELETE FROM ns_saga_start WHERE start_key='orphan';")
                expect(call("start", start_wire.replace("original", "without-effect")), (409, b"FENCED"))
                expect(call("start-status", "without-effect"), (404, b"UNKNOWN"))
                expect(target(pending), source_pending)
                incompatible, other = boot(target_uri, target_endpoint, registered=False)
                expect(request(other, "/serial/start-status", "original", token), (409, b"FENCED"))
                expect(request(other, "/serial/start", start_wire, token), (409, b"FENCED"))
                expect(request(other, "/serial/tick", "", token), (409, b"FENCED"))
                expect(authority(other, pinned, "original"), unknown)
                expect(authority(other, None, "original"), unknown)
                for route, wire, _ in receipt_checks:
                    expect(request(other, f"/serial/{route}", wire, operator), (409, b"FENCED"))
                kill(incompatible)
                ports["target"] = port
                target("DELETE FROM fixture_start_effect;")
                expect(authority(port, pinned), unknown)
                expect(authority(port, pinned, "original"), unknown)
                expect(call("enqueue", start_wire), (409, b"FENCED"))
                expect(call("start-status", "original"), (409, b"FENCED"))
                expect(call("status", saga), (409, b"FENCED"))
                target("INSERT INTO fixture_start_effect SELECT saga_id,7 FROM ns_saga_start;")
                # Keep the rows byte-for-byte intact: a key match must not hide
                # a lost durability contract or an unvalidated owner binding.
                def incompatible_shape():
                    before = traffic.copy()
                    for key in ("original", "missing"):
                        expect(authority(port, pinned, key), unknown)
                        expect(call("start-status", key), (409, b"FENCED"))
                    expect(call("management-audit", audit_key, operator), unknown)
                    expect(call("tick"), (409, b"FENCED"))
                    expect(call("enqueue", start_wire), (409, b"FENCED"))
                    expect(call("result", conflicting_reserve), (503, b"RETRY_AUTHORITY"))
                    expect(target(effects), f"{saga}|7")
                    expect(target(pending), source_pending)
                    expect(traffic, before)

                target("ALTER TABLE fixture_start_effect DROP CONSTRAINT fixture_start_effect_saga_id_fkey;")
                incompatible_shape()
                target("ALTER TABLE fixture_start_effect ADD FOREIGN KEY(saga_id) REFERENCES ns_saga_start(saga_id) NOT VALID;")
                incompatible_shape()
                target("ALTER TABLE fixture_start_effect VALIDATE CONSTRAINT fixture_start_effect_saga_id_fkey;")
                target("ALTER TABLE fixture_start_effect SET UNLOGGED;")
                incompatible_shape()
                target("ALTER TABLE fixture_start_effect SET LOGGED;")
                expect(authority(port, pinned, "original"), found)
                expect(call("enqueue", start_wire), first)
                print("DC-21/DC-29/DC-40 PASS: business FK loss, unvalidated FK and unlogged rows fence reads and dispatch")
                target("UPDATE ns_serial_saga_scope_capacity SET pool=NULL;")
                before_drift = traffic.copy()
                expect(call("start-status", "original"), (409, b"FENCED"))
                expect(call("start-status", "missing"), (409, b"FENCED"))
                for route, wire, _ in receipt_checks:
                    expect(call(route, wire, operator), (409, b"FENCED"))
                expect(call("archive", json.dumps(archived), operator), (409, b"FENCED"))
                expect(authority(port, pinned), unknown)
                expect(call("management-audit", audit_key, operator), unknown)
                expect(call("tick"), (409, b"FENCED"))
                expect(call("enqueue", start_wire), (409, b"FENCED"))
                expect(call("result", conflicting_reserve), (503, b"RETRY_AUTHORITY"))
                expect(traffic, before_drift)
                target("UPDATE ns_serial_saga_scope_capacity SET pool='serial-fixture';")
                for route, wire, reply in receipt_checks:
                    expect(call(route, wire, operator), reply)
                expect(authority(port, pinned, "original"), found)
                expect(call("management-audit", audit_key, operator),
                       (200, f"{pre_terminal['receiptId']}|pre-terminal|CONFLICT".encode()))
                expect(call("enqueue", start_wire), first)
                expect(call("start-status", "original"), first)
                expect(target(effects), f"{saga}|7")
                expect(coordinator(effects), f"{saga}|7")
                print("DC-40/41/54 enlisted start PASS: business row, original key and pending charge survive cutover")
            coordinator = target
            expect(coordinator("SELECT trace_id,start_span_id FROM ns_serial_saga;"), original_trace)
            expect(coordinator("SELECT conflicting_result_seen,succeeded FROM ns_serial_saga_intent WHERE operation='reserve';"),
                   "t|t")
            if late_drain:
                expect(call("status", saga), (200, b"NEEDS_ATTENTION|1|capture" if attention_evidence else b"WAITING|1|capture"))
                expect(coordinator("SELECT result_json IS NULL,drain_result_json IS NOT NULL FROM ns_serial_saga_intent WHERE operation='capture';"), staged)
                traffic_before = traffic.copy()
                if evidence_first:
                    progress()
                else:
                    if attention_evidence:
                        expect(call("tick"), (200, b"IDLE"))
                    expect(call("result", capture_wire), (200, b"APPLIED"))
                expect(traffic, traffic_before)
                expect(call("status", saga), (200, b"COMPENSATING|1|refund" if attention_evidence else b"WAITING|1|reject-shipment"))
                expect(call("result", capture_wire), (200, b"DUPLICATE"))
                expect(coordinator("SELECT attempt,succeeded,drain_result_json IS NULL FROM ns_serial_saga_intent WHERE operation='capture';"),
                       f"{capture_attempt}|t|t")
                expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
                if exhausted:
                    progress()  # The refund is committed; the relay drops its first reply.
                    make_due()
                    progress()  # Recover the original refund with a query, not another dispatch.
                    progress()  # Release stock after the refund.
                    expect(call("status", saga), (200, b"COMPENSATED|1|"))
                    expect(payment("SELECT operation,count(*) FROM serial_fixture_effect GROUP BY operation ORDER BY operation;"),
                           "capture|1\nrefund|1")
                    expect(traffic[("/serial/dispatch", "capture")], 1)
                    expect(traffic[("/serial/dispatch", "refund")], 1)
                    expect(traffic[("/serial/query", "refund")], 1)
                print(f"DC-49 late Saga RESULT {late_drain} PASS: active target advances once without transport")
                return
        elif not automatic:
            stop(proc)
            proc, port = boot()
        if automatic:
            revision = int(coordinator("SELECT revision FROM ns_serial_saga;"))
            cancel = json.dumps({"sagaId": saga, "commandId": "cancel-after-capture", "expectedVersion": revision,
                                 "reason": "customer cancelled"})
            expect(call("cancel", cancel), (401, b"UNAUTHORIZED"))
            coordinator("""
                CREATE SEQUENCE cancellation_revision_seen;
                CREATE FUNCTION change_cancel_revision() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga SET revision=revision+1 WHERE stop_reason='CANCELLED';
                    IF FOUND THEN PERFORM nextval('cancellation_revision_seen'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER change_cancel_revision AFTER INSERT ON nd_management_audit
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_cancel_revision();
            """)
            expect(call("cancel", cancel, operator), (409, b"FENCED"))
            expect(coordinator("SELECT is_called FROM cancellation_revision_seen;"), "t")
            expect(coordinator("SELECT revision,stop_reason IS NULL FROM ns_serial_saga;"), f"{revision}|t")
            expect(call("cancel-status", cancel, operator), (404, b"UNKNOWN"))
            coordinator("DROP TRIGGER change_cancel_revision ON nd_management_audit; DROP FUNCTION change_cancel_revision();")
            cancellation = call("cancel", cancel, operator)
            expect(cancellation[0], 200)
            expect(json.loads(cancellation[1])["decision"], "APPLIED")
            expect(call("status", saga), (200, b"WAITING|1|capture"))
            stop(proc)
            proc, port = boot(auto=True)
            try:
                expect(refund_committed.wait(timeout=6), True)
                expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
                expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "0")
                expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
                kill(proc)
            finally:
                release_old_reply.set()
            proc, port = boot(auto=True)
            deadline = time.monotonic() + 16
            while call("status", saga) != (200, b"COMPENSATED|1|"):
                assert time.monotonic() < deadline, "restarted automatic worker did not recover the original refund"
                time.sleep(.05)
            expect(call("cancel-status", cancel, operator), cancellation)
            expect(call("cancel", cancel, operator), cancellation)
            expect(coordinator("SELECT stop_reason FROM ns_serial_saga;"), "CANCELLED")
            coordinator("UPDATE ns_serial_saga SET stop_reason='OTHER';")
            for route in ("cancel-status", "cancel"):
                expect(call(route, cancel, operator), (409, b"FENCED"))
            coordinator("UPDATE ns_serial_saga SET stop_reason='CANCELLED';")
            expect(call("cancel-status", cancel, operator), cancellation)
            expect(coordinator("SELECT count(*) FROM nd_management_command WHERE command_id='cancel-after-capture';"), "1")
            print("DC-31 automatic cancellation PASS: changed revision rolls back; damaged stop fences original receipt")
        else:
            make_due()
            progress()
            expect(call("status", saga), (200, b"WAITING|1|reject-shipment"))
            progress()
            expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
            expect(coordinator("SELECT lane FROM ns_serial_saga_pending_capacity;"), "COMPENSATION")
        if not automatic and takeover:
            _, next_port = boot()
            with ThreadPoolExecutor(1) as pool:
                previous = pool.submit(call, "tick")
                try:
                    expect(refund_committed.wait(timeout=6), True)
                    expect(request(next_port, "/serial/tick", "", token), (200, b"IDLE"))
                    expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "0")
                    expect(coordinator("""
                        BEGIN;
                        UPDATE ns_serial_saga_worker_capacity SET lease_until_ms=1
                        WHERE invocation_id=(SELECT invocation_id FROM ns_serial_saga_intent WHERE operation='refund')
                        AND attempt=1 RETURNING lane;
                        UPDATE ns_serial_saga_intent SET lease_until_ms=1,due_ms=0
                        WHERE operation='refund' AND attempt=1 AND result_json IS NULL RETURNING attempt;
                        COMMIT;
                    """), "COMPENSATION\n1")
                    expect(request(next_port, "/serial/tick", "", token), (200, b"PROGRESSED"))
                    expect(call("status", saga), (200, b"COMPENSATING|1|release"))
                    before = coordinator("SELECT revision,current_invocation FROM ns_serial_saga;")
                    expect(previous.done(), False)
                finally:
                    release_old_reply.set()
                expect(previous.result(timeout=8), (200, b"PROGRESSED"))
            expect(coordinator("SELECT revision,current_invocation FROM ns_serial_saga;"), before)
            expect(coordinator("SELECT attempt,succeeded FROM ns_serial_saga_intent WHERE operation='refund';"), "2|t")
            expect(call("result", json.dumps(evidence["refund"])), (200, b"DUPLICATE"))
        elif not automatic:
            progress()
            expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
        expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "1" if automatic else "0")
        expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
        if not automatic and not takeover:
            stop(proc)
            proc, port = boot(target_uri, target_endpoint) if migrate else boot()
        if manual:
            coordinator("""
                UPDATE ns_serial_saga_intent SET due_ms=0,deadline_ms=1 WHERE operation='refund';
            """)
            progress()
            expect(call("status", saga), (200, b"NEEDS_ATTENTION|1|refund"))
            expect(call("tick"), (200, b"IDLE"))
            revision = int(coordinator("SELECT revision FROM ns_serial_saga;"))
            command = dict(evidence["refund"], commandId="refund-recovery", expectedRevision=revision, evidenceId="proof-01")
            wire = json.dumps(command)
            expect(call("recover", wire), (401, b"UNAUTHORIZED"))
            expect(call("recover-status", wire, operator), (404, b"UNKNOWN"))
            wrong = dict(command, commandId="old-revision", expectedRevision=revision - 1)
            expect(json.loads(call("recover", json.dumps(wrong), operator)[1])["decision"], "CONFLICT")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_recovery_evidence;"), "0")
            # An INSERT count of one does not prove that the original evidence was recorded.
            coordinator("""
                CREATE FUNCTION substitute_proof() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN NEW.evidence_id := 'substituted'; RETURN NEW; END $$;
                CREATE TRIGGER substitute_proof BEFORE INSERT ON ns_serial_saga_recovery_evidence
                FOR EACH ROW EXECUTE FUNCTION substitute_proof();
            """)
            expect(call("recover", wire, operator), (503, b"UNKNOWN"))
            expect(call("recover-status", wire, operator), (404, b"UNKNOWN"))
            expect(coordinator("""
                SELECT revision,state,(SELECT count(*) FROM ns_serial_saga_recovery_evidence),
                    (SELECT count(*) FROM nd_management_command WHERE command_id='refund-recovery'),
                    (SELECT count(*) FROM ns_serial_saga_intent WHERE operation='refund' AND result_json IS NOT NULL)
                FROM ns_serial_saga;
            """), f"{revision}|NEEDS_ATTENTION|0|0|0")
            coordinator("""
                DROP TRIGGER substitute_proof ON ns_serial_saga_recovery_evidence;
                DROP FUNCTION substitute_proof();
            """)
            # A valid receipt and refund proof cannot vouch for a rewritten successor.
            coordinator("""
                CREATE SEQUENCE recovery_drift_seen;
                CREATE FUNCTION recovery_drift() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga_intent SET operation='wrong-release' WHERE operation='release';
                    IF FOUND THEN PERFORM nextval('recovery_drift_seen'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER recovery_drift AFTER INSERT ON nd_management_audit
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION recovery_drift();
            """)
            try:
                expect(call("recover", wire, operator), (409, b"FENCED"))
                expect(coordinator("SELECT is_called FROM recovery_drift_seen;"), "t")
            finally:
                coordinator("DROP TRIGGER recovery_drift ON nd_management_audit; DROP FUNCTION recovery_drift();")
            expect(call("recover-status", wire, operator), (404, b"UNKNOWN"))
            expect(coordinator("""
                SELECT revision,state,(SELECT count(*) FROM ns_serial_saga_recovery_evidence),
                    (SELECT count(*) FROM ns_serial_saga_intent WHERE operation='release'),
                    (SELECT count(*) FROM ns_serial_saga_pending_capacity),
                    (SELECT result_json IS NULL FROM ns_serial_saga_intent WHERE operation='refund')
                FROM ns_serial_saga;
            """), f"{revision}|NEEDS_ATTENTION|0|0|0|t")
            # The release intent itself stays intact. Only its capacity changes after
            # verifyPending, while the original recovery decision is being audited.
            coordinator("CREATE SEQUENCE recovery_capacity_seen;")
            capacity_before = """
                SELECT s.revision,s.state,i.result_json IS NULL,
                    (SELECT pool FROM ns_serial_saga_scope_capacity),
                    (SELECT count(*) FROM ns_serial_saga_pending_capacity),
                    (SELECT count(*) FROM ns_serial_saga_worker_capacity),
                    (SELECT count(*) FROM ns_serial_saga_intent WHERE operation='release'),
                    (SELECT count(*) FROM ns_serial_saga_recovery_evidence),
                    (SELECT count(*) FROM nd_management_command WHERE command_id='refund-recovery'),
                    (SELECT count(*) FROM nd_management_audit)
                FROM ns_serial_saga s JOIN ns_serial_saga_intent i USING(saga_id) WHERE i.operation='refund';
            """
            baseline = coordinator(capacity_before)
            seen_traffic = traffic.copy()
            release_faults = (
                "DELETE FROM ns_serial_saga_pending_capacity WHERE lane='COMPENSATION'",
                *(("UPDATE fixture_start_effect SET amount=amount+1",) if business_start else ()),
                "UPDATE ns_serial_saga_pending_capacity SET lane='NORMAL' WHERE lane='COMPENSATION'",
                "UPDATE ns_serial_saga_scope_capacity SET pool=NULL WHERE pool='serial-fixture'",
                """INSERT INTO ns_serial_saga_worker_capacity(scope,invocation_id,lane,attempt,lease_until_ms)
                   SELECT scope,invocation_id,lane,1,253402300799000 FROM ns_serial_saga_pending_capacity
                   WHERE lane='COMPENSATION'""",
            )
            faults = [(mutation, (409, b"FENCED")) for mutation in release_faults]
            # Keep the release reservation intact. Pending already has one COMPENSATION;
            # workers start empty. Fill a reserved lane without exceeding three, then
            # exceed the physical limit with both recovery lanes represented.
            expect(coordinator("""
                SELECT pending_limit,pending_compensation,pending_result,worker_limit,worker_compensation,worker_result
                FROM ns_serial_saga_capacity_profile WHERE scope='serial-fixture';
            """), "3|1|1|3|1|1")
            for pool, lanes in (
                ("pending", ("NORMAL", "NORMAL")),
                ("pending", ("NORMAL", "RESULT", "RESULT")),
                ("worker", ("NORMAL", "NORMAL", "COMPENSATION")),
                ("worker", ("NORMAL", "NORMAL", "RESULT")),
                ("worker", ("NORMAL", "COMPENSATION", "RESULT", "RESULT")),
            ):
                columns = ",attempt,lease_until_ms" if pool == "worker" else ""
                lease = ",1,253402300799000" if pool == "worker" else ""
                values = ",".join(f"({n},'{lane}')" for n, lane in enumerate(lanes))
                mutation = f"""
                    INSERT INTO ns_serial_saga_{pool}_capacity(scope,invocation_id,lane{columns})
                    SELECT p.scope,'unrelated-'||x.n,x.lane{lease}
                    FROM ns_serial_saga_pending_capacity p
                    CROSS JOIN (VALUES {values}) AS x(n,lane)
                    WHERE p.scope='serial-fixture' AND p.lane='COMPENSATION';
                    GET DIAGNOSTICS inserted = ROW_COUNT;
                    IF inserted <> {len(lanes)} THEN RAISE EXCEPTION 'unexpected {pool} fault cardinality'; END IF
                """
                faults.append((mutation, (503, b"CAPACITY_PROFILE_MISMATCH")))
            for count, (mutation, expected_failure) in enumerate(faults, 1):
                coordinator(f"""
                    CREATE FUNCTION drift_release_capacity() RETURNS trigger LANGUAGE plpgsql AS $$
                    DECLARE inserted integer;
                    BEGIN
                        {mutation};
                        IF FOUND THEN PERFORM nextval('recovery_capacity_seen'); END IF;
                        RETURN NEW;
                    END $$;
                    CREATE CONSTRAINT TRIGGER drift_release_capacity AFTER INSERT ON nd_management_audit
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION drift_release_capacity();
                """)
                try:
                    expect(call("recover", wire, operator), expected_failure)
                    expect(coordinator("SELECT last_value,is_called FROM recovery_capacity_seen;"), f"{count}|t")
                finally:
                    coordinator("""DROP TRIGGER drift_release_capacity ON nd_management_audit;
                                   DROP FUNCTION drift_release_capacity();""")
                expect(coordinator(capacity_before), baseline)
                if business_start:
                    expect(coordinator(effects), f"{saga}|7")
                expect(call("recover-status", wire, operator), (404, b"UNKNOWN"))
                expect(traffic, seen_traffic)
            peer, peer_port = boot()
            callback_peer, callback_port = boot()
            racing_archive = json.dumps(dict(sagaId=saga, commandId="archive-during-recovery", expectedRevision=revision))
            # Recovery holds the checkpoint while its evidence INSERT waits. The peer must
            # decide against the post-recovery revision, without erasing the pending release.
            with ExitStack() as lost_reply, ThreadPoolExecutor(2) as pool:
                with _hold_fixture_lock(coordinator, """
                    LOCK TABLE ns_serial_saga_recovery_evidence IN EXCLUSIVE MODE; SELECT pg_backend_pid();
                """.strip(), "recovery before archive") as waiting:
                    lost_reply.enter_context(unread_post(port, "/serial/recover", wire, operator))
                    waiting(1)
                    race = pool.submit(request, peer_port, "/serial/archive", racing_archive, operator)
                    waiting(2)
                    callback = pool.submit(request, callback_port, "/serial/result", json.dumps(evidence["refund"]), token)
                    waiting(3)
                expect(callback.result(timeout=6), (200, b"DUPLICATE"))
                refused = race.result(timeout=6)
                expect(refused[0], 200)
                expect(json.loads(refused[1])["decision"], "CONFLICT")
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_intent WHERE payload_json='null';"), "0")
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_retention;"), "0")
                deadline = time.monotonic() + 8
                while not (receipt := coordinator("SELECT receipt_id FROM ns_serial_saga_recovery_evidence;")):
                    assert time.monotonic() < deadline, "evidence recovery did not commit"
                    time.sleep(.025)
                kill(proc)
            stop(callback_peer)
            stop(peer)
            proc, port = boot()
            expect(call("archive-status", racing_archive, operator), refused)
            code, body = call("recover-status", wire, operator)
            expect(code, 200)
            expect(json.loads(body), {"receiptId": receipt, "decision": "APPLIED"})
            release_slot = """
                SELECT p.scope,p.lane,i.invocation_id,i.attempt FROM ns_serial_saga_pending_capacity p
                JOIN ns_serial_saga_intent i USING(invocation_id) WHERE i.operation='release';
            """
            slot = coordinator(release_slot)
            expect(slot, f"serial-fixture|COMPENSATION|{saga}:0:COMPENSATION|0")
            with ThreadPoolExecutor(2) as pool:
                for reply in pool.map(lambda _: call("recover", wire, operator), range(2)):
                    expect(reply, (200, body))
            expect(coordinator(release_slot), slot)
            expect(coordinator("""
                SELECT (SELECT count(*) FROM ns_serial_saga_pending_capacity),
                       (SELECT count(*) FROM ns_serial_saga_worker_capacity),
                       (SELECT count(*) FROM ns_serial_saga_intent WHERE operation='release'),
                       (SELECT count(*) FROM nd_management_command WHERE command_id='refund-recovery'),
                       (SELECT count(*) FROM ns_serial_saga_recovery_evidence);
            """), "1|0|1|1|1")
            expect(traffic, seen_traffic)
            print("DC-18/DC-39 PASS: recovery audit preserves one compensation slot across lost reply and replay")
            # V014 uses ON CONFLICT DO NOTHING. A pre-existing clock must not age
            # the pending release before its effect has even been dispatched.
            coordinator("""
                INSERT INTO ns_serial_saga_retention(saga_id,terminal_at)
                SELECT saga_id,clock_timestamp()-interval '1 day' FROM ns_serial_saga;
            """)
            expect(call("start-status", "original"), (409, b"FENCED"))
            expect(call("tick"), (409, b"FENCED"))
            expect(coordinator(release_slot), slot)
            expect(traffic, seen_traffic)
            coordinator("DELETE FROM ns_serial_saga_retention;")
            expect(call("start-status", "original"), first)
            expect(call("recover", json.dumps(dict(command, evidenceId="proof-02")), operator), (409, b"CONFLICT"))
            expect(coordinator("""
                SELECT count(*),min(evidence_id),min(expected_revision) FROM ns_serial_saga_recovery_evidence
                JOIN nd_management_audit USING(receipt_id);
            """), f"1|proof-01|{revision}")
        elif not automatic and not takeover:
            make_due()
            progress()
        if not automatic:
            expect(call("status", saga), (200, b"COMPENSATING|1|release"))
            if next_hop:
                target((ROOT / "neton-saga/sql/postgresql/V022__serial_saga_migration_predecessor.sql").read_text())
                third_uri, third = stack.enter_context(database("coordinator"))
                install(third)
                if business_start:
                    third(effect_schema)
                third("BEGIN;\n" + integrity + "\nCOMMIT;")
                endpoint = dict(resource="third", incarnation="third-db", epoch=2)
                _, third_port = boot(third_uri, endpoint)
                prior = json.loads(plan)
                code, body = call("move-activation", plan, operator)
                expect(code, 200)
                previous = json.loads(body)
                # Pin only the new plan's dependencies. Prior receipts cannot satisfy this gate.
                members, next_group = prepare_successor() if prepare_successor else ([], None)
                successor = dict(migrationId="serial-next", source=target_endpoint, target=endpoint,
                                 scope=prior["scope"], legacyCommandScopes=prior["legacyCommandScopes"],
                                 capacityPool=prior["capacityPool"], dependencies=[m for m, _, _ in members],
                                 **({"businessTables": prior["businessTables"]} if business_start else {}),
                                 **({"dependencyGroup": next_group} if next_group else {}))
                wire = json.dumps(successor)
                prepared = json.dumps(dict(plan=successor, previous=previous))
                fenced = (409, b"FENCED")
                pending = "SELECT invocation_id,lane FROM ns_serial_saga_pending_capacity;"
                original = target(pending)
                assert original.endswith("|COMPENSATION"), original
                expect(call("move-prepare", wire, operator), fenced)
                if business_start:
                    dropped = dict(successor, businessTables=[])
                    expect(call("move-next", json.dumps(dict(plan=dropped, previous=previous)), operator), fenced)
                    expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "ACTIVE")
                wrong = dict(previous, receiptId=str(uuid.uuid4()))
                expect(call("move-next", json.dumps(dict(plan=successor, previous=wrong)), operator), fenced)
                if dependency_group:
                    changed = json.loads(prepared)
                    changed["previous"]["dependencyEvidence"][0]["activationGroup"] = "0" * 64
                    expect(call("move-next", json.dumps(changed), operator), fenced)
                expect(call("move-activation", plan, operator), (200, body))
                expect(request(third_port, "/serial/move-reserve", wire, operator), (200, b"RESERVED"))
                # V022 allows the initial predecessor write. A trigger can still
                # substitute its receipt on that write, or change the plan at exit.
                target("CREATE SEQUENCE next_drift_seen;")
                for n, (timing, mutation) in enumerate((
                    ("BEFORE", """NEW.predecessor_activation := jsonb_set(NEW.predecessor_activation::jsonb,
                                  '{receiptId}',to_jsonb(OLD.source_receipt_id::text))::text"""),
                    ("AFTER", "UPDATE ns_serial_saga_cutover SET plan=OLD.plan"),
                ), 1):
                    constraint = "CONSTRAINT" if timing == "AFTER" else ""
                    deferred = "DEFERRABLE INITIALLY DEFERRED" if timing == "AFTER" else ""
                    target(f"""
                        CREATE FUNCTION drift_next() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN {mutation}; PERFORM nextval('next_drift_seen'); RETURN NEW; END $$;
                        CREATE {constraint} TRIGGER drift_next {timing} UPDATE ON ns_serial_saga_cutover
                            {deferred} FOR EACH ROW WHEN (OLD.phase='ACTIVE' AND NEW.phase='SOURCE')
                            EXECUTE FUNCTION drift_next();
                    """)
                    expect(call("move-next", prepared, operator), fenced)
                    expect(target("SELECT last_value,is_called FROM next_drift_seen;"), f"{n}|t")
                    expect(target("SELECT phase,predecessor_activation IS NULL FROM ns_serial_saga_cutover;"), "ACTIVE|t")
                    expect(call("move-activation", plan, operator), (200, body))
                    expect(target(pending), original)
                    expect(third("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                    target("DROP TRIGGER drift_next ON ns_serial_saga_cutover; DROP FUNCTION drift_next();")
                print("DC-40/DC-47 PASS: original activation survives predecessor and deferred successor substitution")
                with unread_post(port, "/serial/move-next", prepared, operator):
                    wait_for(lambda: target("SELECT phase FROM ns_serial_saga_cutover;"),
                             lambda phase: phase == "SOURCE", "successor plan commit")
                    kill(proc)
                proc, port = boot(target_uri, target_endpoint)
                expect(call("move-next", prepared, operator), (200, b"PREPARED"))
                expect(call("move-next", json.dumps(dict(plan=successor, previous=wrong)), operator), fenced)
                expect(json.loads(target("SELECT predecessor_activation FROM ns_serial_saga_cutover;")), previous)
                expect(target("""
                    SELECT receipt_id IS NULL,source_receipt_id IS NULL,digest IS NULL,
                           to_jsonb(c)->>'dependency_evidence' IS NULL,to_jsonb(c)->>'timer_dependency_evidence' IS NULL
                    FROM ns_serial_saga_cutover c;
                """), "t|t|t|t|t")
                expect(call("management-audit", audit_wire, operator), (503, b"UNKNOWN"))
                for route in ("move-reserve", "move-activate", "move-activation"):
                    expect(call(route, plan, operator), fenced)
                code, retired = call("move-freeze", wire, operator)
                expect(code, 200)
                expect(target(pending), "")
                expect(call("status", saga), fenced)
                expect(call("tick"), (200, b"IDLE"))
                stale_retirement.set()
                expect(request(third_port, "/serial/move-activate", wire, operator), fenced)
                expect(stale_retirement.is_set(), False)
                expect(third("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                expect(third(pending), "")
                for member, lookup, activate in members:
                    expect(request(third_port, "/serial/move-activate", wire, operator), fenced)
                    expect(dependency_reads[-1], (member["plan"]["sourceResource"], 404))
                    expect(third("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
                    expect(third(pending), "")
                    expect(traffic[("/serial/dispatch", "release")], 0)
                    activate()
                code, activated = request(third_port, "/serial/move-activate", wire, operator)
                expect(code, 200)
                if members:
                    expect(json.loads(activated)["dependencyEvidence"], [json.loads(read(None)[1]) for _, read, _ in members])
                expect(json.loads(activated)["retirementId"], json.loads(retired)["receiptId"])
                expect(third(pending), original)
                expect(call("move-next", prepared, operator), (200, b"PREPARED"))
                expect(call("move-activate", plan, operator), fenced)
                expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "RETIRED")
                expect(request(third_port, "/serial/start", start_wire, token), first)
                if business_start:
                    if linked_business:
                        expect(third(orders), f"{saga}|order-7")
                        expect(third(effects), f"{saga}|7")
                        print("DC-40/DC-41 PASS: immediate FK order, cycle refusal and atomic two-hop business import")
                    install_wait_access(third)
                    active = authority(third_port, successor, "original")
                    expect(active, (200, f"{saga}|COMPENSATING|{third('SELECT revision FROM ns_serial_saga;')}".encode()))
                    changed_input = json.dumps(dict(json.loads(start_wire), input="order-8"))
                    changed_version = json.dumps(dict(json.loads(start_wire), version=2))

                    def local_wait():
                        return request(third_port, "/serial/await-terminal",
                                       json.dumps(dict(sagaId=saga, waitMillis=0)), operator)

                    def replay_attempts(wire, expected):
                        for route in ("start", "enqueue"):
                            expect(request(third_port, f"/serial/{route}", wire, token), expected)

                    def invalid_active():
                        expect(local_wait(), unknown)
                        expect(request(third_port, "/serial/status", saga, token), fenced)
                        expect(request(third_port, "/serial/start-status", "original", token), fenced)
                        for candidate in (start_wire, changed_input, changed_version):
                            replay_attempts(candidate, fenced)
                        expect(third(effects), f"{saga}|7")
                        expect(traffic[("/serial/dispatch", "release")], 0)

                    expect(local_wait(), active)
                    third("UPDATE ns_serial_saga_pending_capacity SET lane='NORMAL';")
                    expect(authority(third_port, successor), unknown)
                    expect(authority(third_port, successor, "original"), unknown)
                    invalid_active()
                    third("UPDATE ns_serial_saga_pending_capacity SET lane='COMPENSATION';")
                    saved_input = third("SELECT input_json FROM ns_serial_saga;")
                    third("""UPDATE ns_serial_saga SET input_json='"order-8"';""")
                    invalid_active()
                    expect(authority(third_port, successor), unknown)
                    expect(authority(third_port, successor, "original"), unknown)
                    third("UPDATE ns_serial_saga SET input_json=:'saved';", saved=saved_input)
                    expect(local_wait(), active)
                    expect(third(pending), original)
                    for candidate in (changed_input, changed_version):
                        replay_attempts(candidate, (409, b"CONFLICT"))
                    expect(authority(third_port, successor), active)
                    expect(authority(port, pinned, "original"), unknown)
                    third("DELETE FROM fixture_start_effect;")
                    expect(request(third_port, "/serial/tick", "", token), fenced)
                    expect(third(pending), original)
                    expect(third("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
                    expect(traffic[("/serial/dispatch", "release")], 0)
                    third("INSERT INTO fixture_start_effect SELECT saga_id,7 FROM ns_saga_start;")
                    expect(request(third_port, "/serial/enqueue", start_wire, token), first)
                    expect(third(effects), f"{saga}|7")
                    expect(call("enqueue", start_wire), fenced)
                audit = json.dumps(dict(json.loads(audit_wire), plan=successor))
                expect(request(third_port, "/serial/management-audit", audit, operator),
                       (200, f"{pre_terminal['receiptId']}|pre-terminal|CONFLICT".encode()))
                for route, command, reply in receipt_checks:
                    command_id = json.loads(command)["commandId"]
                    key = dict(kind=route.removesuffix("-status"), commandId=command_id)
                    for peer in (port, third_port):
                        expect(request(peer, "/serial/management-audit", json.dumps(dict(key, plan=prior)), operator),
                               (503, b"UNKNOWN"))
                    expect(request(third_port, "/serial/management-audit", json.dumps(dict(key, plan=successor)), operator),
                           (200, f"{json.loads(reply[1])['receiptId']}|{command_id}|CONFLICT".encode()))
                expect(request(third_port, "/serial/tick", "", token), (200, b"PROGRESSED"))
                expect(request(third_port, "/serial/tick", "", token), (200, b"IDLE"))
                expect(request(third_port, "/serial/status", saga, token), (200, b"COMPENSATED|1|"))
                if business_start:
                    terminal = authority(third_port, successor, "original")
                    expect(terminal, (200, f"{saga}|COMPENSATED|{third('SELECT revision FROM ns_serial_saga;')}".encode()))
                    expect(authority(third_port, successor), terminal)
                    def incomplete_terminal():
                        expect(authority(third_port, successor), unknown)
                        expect(authority(third_port, successor, "original"), unknown)
                        expect(local_wait(), unknown)
                        replay_attempts(changed_input, fenced)
                        for route, value in (("start-status", "original"), ("status", saga), ("enqueue", start_wire)):
                            expect(request(third_port, "/serial/" + route, value, token), fenced)
                        expect(third(effects), f"{saga}|7")
                        expect(third(pending), "")
                    saved_input = third("SELECT input_json FROM ns_serial_saga;")
                    third("UPDATE ns_serial_saga SET input_json='null';")
                    incomplete_terminal()
                    third("UPDATE ns_serial_saga SET input_json=:'saved';", saved=saved_input)
                    expect(authority(third_port, successor, "original"), terminal)
                    third("UPDATE ns_serial_saga_retention SET terminal_at=clock_timestamp()-interval '2 minutes';")
                    third("UPDATE ns_serial_saga_intent SET deadline_ms=1,due_ms=0;")
                    snapshot = "SELECT revision,input_json FROM ns_serial_saga;"
                    original_input = third(snapshot)
                    archive_request = json.dumps(dict(sagaId=saga, commandId="archive-hop",
                                                      expectedRevision=int(third("SELECT revision FROM ns_serial_saga;"))))
                    with ThreadPoolExecutor(1) as pool:
                        with _hold_fixture_lock(third, "DELETE FROM fixture_start_effect RETURNING pg_backend_pid();",
                                                "archive business effect", commit_on_release=True) as waiting:
                            race = pool.submit(request, third_port, "/serial/archive", archive_request, operator)
                            waiting(1)
                        expect(race.result(timeout=6), fenced)
                    expect(third(snapshot), original_input)
                    expect(third("SELECT count(*) FROM nd_management_command WHERE command_id='archive-hop';"), "0")
                    third("INSERT INTO fixture_start_effect SELECT saga_id,7 FROM ns_saga_start;")
                    with ThreadPoolExecutor(1) as pool:
                        with _hold_fixture_lock(third, "UPDATE fixture_start_effect SET amount=8 RETURNING pg_backend_pid();",
                                                "archive changed effect", commit_on_release=True) as waiting:
                            race = pool.submit(request, third_port, "/serial/archive", archive_request, operator)
                            waiting(1)
                        expect(race.result(timeout=6), fenced)
                    expect(third(snapshot), original_input)
                    expect(third(effects), f"{saga}|8")
                    third("UPDATE fixture_start_effect SET amount=7;")
                    third("""
                        CREATE SEQUENCE archive_effect_attempt;
                        CREATE FUNCTION change_archived_effect() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            UPDATE fixture_start_effect SET amount=amount+1;
                            IF FOUND THEN PERFORM nextval('archive_effect_attempt'); END IF;
                            RETURN NEW;
                        END $$;
                        CREATE CONSTRAINT TRIGGER change_archived_effect AFTER INSERT ON nd_management_audit
                            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_archived_effect();
                    """)
                    expect(request(third_port, "/serial/archive", archive_request, operator), fenced)
                    expect(third("SELECT is_called FROM archive_effect_attempt;"), "t")
                    expect(third(effects), f"{saga}|7")
                    expect(third(snapshot), original_input)
                    expect(third("SELECT count(*) FROM nd_management_command WHERE command_id='archive-hop';"), "0")
                    third("DROP TRIGGER change_archived_effect ON nd_management_audit; DROP FUNCTION change_archived_effect();")
                    accepted = request(third_port, "/serial/archive", archive_request, operator)
                    expect(accepted[0], 200)
                    expect(json.loads(accepted[1])["decision"], "APPLIED")
                    expect(request(third_port, "/serial/archive-status", archive_request, operator), accepted)
                    expect(request(third_port, "/serial/archive", archive_request, operator), accepted)
                    archive_key = json.dumps(dict(kind="archive", commandId="archive-hop", plan=successor))
                    archive_audit = (200, f"{json.loads(accepted[1])['receiptId']}|archive-hop|APPLIED".encode())
                    expect(request(third_port, "/serial/management-audit", archive_key, operator), archive_audit)
                    third("DELETE FROM fixture_start_effect;")
                    expect(request(third_port, "/serial/management-audit", archive_key, operator), (503, b"UNKNOWN"))
                    for action in ("archive-status", "archive"):
                        expect(request(third_port, "/serial/" + action, archive_request, operator), fenced)
                    expect(third("SELECT count(*) FROM nd_management_command WHERE command_id='archive-hop';"), "1")
                    third("INSERT INTO fixture_start_effect SELECT saga_id,7 FROM ns_saga_start;")
                    expect(request(third_port, "/serial/archive-status", archive_request, operator), accepted)
                    expect(request(third_port, "/serial/management-audit", archive_key, operator), archive_audit)
                    print("DC-28/DC-31 archive PASS: deferred business drift rolled back, missing effect fenced replay")
                    expect(request(third_port, "/serial/start-status", "original", token), first)
                    expect(third("SELECT count(*) FROM ns_serial_saga_intent WHERE payload_json!='null';"), "0")
                    archived = authority(third_port, successor, "original")
                    expect(archived, (200, f"{saga}|COMPENSATED|{third('SELECT revision FROM ns_serial_saga;')}".encode()))
                    expect(local_wait(), archived)
                    # Both digests remain well-formed. Only the supplied input can reveal
                    # that the retained payload hash and the original key disagree.
                    for table, column, prefix in (("ns_saga_start", "input_digest", "neton-serial-saga-start-v1:"),
                                                  ("ns_serial_saga_retention", "input_sha256", "")):
                        digest = third(f"SELECT {column} FROM {table};")
                        third(f"UPDATE {table} SET {column}=encode(sha256(convert_to(:'payload','UTF8')),'hex');",
                              payload=prefix + json.dumps("order-8"))
                        replay_attempts(start_wire, fenced)
                        replay_attempts(changed_input, fenced)
                        third(f"UPDATE {table} SET {column}=:'digest';", digest=digest)
                        replay_attempts(start_wire, first)
                        replay_attempts(changed_input, (409, b"CONFLICT"))
                        replay_attempts(changed_version, (409, b"CONFLICT"))
                    expect(third(effects), f"{saga}|7")
                    expect(third(pending), "")
                    print("DC-29/DC-35 PASS: local waits and replay require intact active and archived start evidence")
                    third("CREATE TABLE retained AS SELECT * FROM ns_serial_saga_retention;")
                    for mutation in ("DELETE FROM ns_serial_saga_retention",
                                     "UPDATE ns_serial_saga_retention SET intent_payload_digests='{}'",
                                     """UPDATE ns_serial_saga_retention SET intent_payload_digests=
                                        intent_payload_digests || jsonb_build_object('extra',repeat('a',64))"""):
                        third(mutation + ";")
                        incomplete_terminal()
                        third("DELETE FROM ns_serial_saga_retention; INSERT INTO ns_serial_saga_retention SELECT * FROM retained;")
                        expect(authority(third_port, successor, "original"), archived)
                    expect(request(third_port, "/serial/enqueue", start_wire, token), first)
                    print("DC-28/29/35 terminal identity PASS: original input or exact archived roster required after two hops")
                    expect(request(third_port, "/serial/management-audit", audit, operator),
                           (200, f"{pre_terminal['receiptId']}|pre-terminal|CONFLICT".encode()))
                    print("DC-35/40 Saga authority PASS: incomplete business, checkpoint, pool or lane never reports valid status")
                expect(third(pending), "")
                expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "1")
                expect(traffic[("/serial/dispatch", "release")], 1)
                print("DC-40/DC-41 Serial Saga next hop PASS: predecessor isolated, old writers fenced, one release")
                return
            if terminal_wait:
                verify_terminal_wait(coordinator, call, operator, saga, plan, control_reads, progress)
            else:
                progress()
        expect(call("status", saga), (200, b"COMPENSATED|1|"))
        expect(coordinator("""
            SELECT (SELECT count(*) FROM ns_serial_saga_pending_capacity),
                   (SELECT count(*) FROM ns_serial_saga_worker_capacity);
        """), "0|0")
        capture = evidence["capture"]
        expect(call("result", json.dumps(capture), "bad-token"), (401, b"UNAUTHORIZED"))
        expect(call("result", json.dumps(capture)), (200, b"DUPLICATE"))
        expect(coordinator("SELECT conflicting_result_seen FROM ns_serial_saga_intent WHERE operation='capture';"), "f")
        wrong = dict(capture, ref=dict(capture["ref"], stepId="not-capture"))
        expect(call("result", json.dumps(wrong)), (409, b"NOT_MATCHED"))
        contradiction = dict(capture, result=dict(capture["result"], succeeded=False))
        expect(call("result", json.dumps(contradiction)), (409, b"CONFLICT"))
        evidence_query = "SELECT conflicting_result_seen,succeeded,xmin::text FROM ns_serial_saga_intent WHERE operation='capture';"
        marker = coordinator(evidence_query)
        expect(marker.split("|")[:2], ["t", "t"])
        expect(call("result", json.dumps(contradiction)), (409, b"CONFLICT"))
        expect(coordinator(evidence_query), marker)
        expect(call("status", saga), (200, b"COMPENSATED|1|"))
        expect(order, [("/serial/dispatch", "reserve"), ("/serial/dispatch", "capture"), ("/serial/query", "capture")]
               + ([] if automatic else [("/serial/dispatch", "reject-shipment")]) + [("/serial/dispatch", "refund")]
               + ([] if manual else [("/serial/query", "refund")]) + [("/serial/dispatch", "release")])
        expect(stock("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"),
               "release,reserve" if automatic else "reject-shipment,release,reserve")
        expect(payment("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"), "capture,refund")
        revision = int(coordinator("SELECT revision FROM ns_serial_saga;"))
        archived.update(commandId="retention-live", expectedRevision=revision)
        expect(call("archive", json.dumps(archived)), (401, b"UNAUTHORIZED"))
        expect(json.loads(call("archive", json.dumps(archived), operator)[1])["decision"], "CONFLICT")
        coordinator("UPDATE ns_serial_saga_retention SET terminal_at=clock_timestamp()-interval '2 minutes';")
        archived.update(commandId="replay-live")
        expect(json.loads(call("archive", json.dumps(archived), operator)[1])["decision"], "CONFLICT")
        expect(coordinator("SELECT count(*) FROM ns_serial_saga_intent WHERE payload_json='null';"), "0")
        # Replace only fixture deadlines to advance the replay clock, not the invocation or accepted results.
        coordinator("UPDATE ns_serial_saga_intent SET deadline_ms=1,due_ms=0;")
        if manual:
            # A maintenance transaction extends an intent's protection before the archive
            # acquires that row. Checking only the checkpoint snapshot would miss this change.
            changed = json.dumps(dict(archived, commandId="archive-raced-deadline"))
            with ThreadPoolExecutor(1) as pool:
                with _hold_fixture_lock(coordinator, """
                    UPDATE ns_serial_saga_intent SET deadline_ms=253402300799000
                    WHERE operation='capture' RETURNING pg_backend_pid();
                """.strip(), "archive intent protection", commit_on_release=True) as waiting:
                    race = pool.submit(call, "archive", changed, operator)
                    waiting(1)
                decision = race.result(timeout=6)
            expect(decision[0], 200)
            expect(json.loads(decision[1])["decision"], "CONFLICT")
            expect(coordinator("SELECT deadline_ms FROM ns_serial_saga_intent WHERE operation='capture';"), "253402300799000")
            expect(coordinator("SELECT archived_at IS NULL FROM ns_serial_saga_retention;"), "t")
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_intent WHERE payload_json='null';"), "0")
            coordinator("UPDATE ns_serial_saga_intent SET deadline_ms=1 WHERE operation='capture';")
        archived.update(commandId="archive-first")
        archive_wire = json.dumps(archived)
        digest_sql = """
            SELECT encode(sha256(convert_to(input_json,'UTF8')),'hex'),
                   (SELECT jsonb_object_agg(invocation_id,encode(sha256(convert_to(payload_json,'UTF8')),'hex'))
                    FROM ns_serial_saga_intent)
            FROM ns_serial_saga FOR UPDATE;
        """
        original_digests = coordinator(digest_sql)
        if manual:
            # All replay deadlines have elapsed. PostgreSQL -infinity plus any
            # retention interval is still -infinity, not proof of elapsed time.
            coordinator("UPDATE ns_serial_saga_retention SET terminal_at='-infinity';")
            invalid_time = json.dumps(dict(archived, commandId="archive-nonfinite"))
            code, invalid_receipt = call("archive", invalid_time, operator)
            expect(code, 200)
            expect(json.loads(invalid_receipt)["decision"], "CONFLICT")
            expect(call("archive-status", invalid_time, operator), (200, invalid_receipt))
            expect(coordinator(digest_sql), original_digests)
            expect(coordinator("SELECT archived_at IS NULL FROM ns_serial_saga_retention;"), "t")
            expect(coordinator("SELECT revision FROM ns_serial_saga;"), str(revision))
            coordinator("UPDATE ns_serial_saga_retention SET terminal_at=clock_timestamp()-interval '2 minutes';")
            audit_count = coordinator("SELECT count(*) FROM nd_management_audit;")
            identity_sql = """
                SELECT to_jsonb(b),to_jsonb(e),to_jsonb(c),to_jsonb(a)
                FROM ns_saga_start b JOIN ns_serial_saga_recovery_evidence e USING(saga_id)
                JOIN nd_management_command c USING(receipt_id) JOIN nd_management_audit a USING(receipt_id);
            """
            original_identity = coordinator(identity_sql)

            def check_archive_rollback():
                expect(coordinator(digest_sql), original_digests)
                expect(coordinator("SELECT archived_at IS NULL FROM ns_serial_saga_retention;"), "t")
                expect(coordinator("SELECT count(*) FROM nd_management_audit;"), audit_count)
                expect(coordinator("SELECT count(*) FROM nd_management_command WHERE command_id='archive-first';"), "0")
                expect(call("archive-status", archive_wire, operator), (404, b"UNKNOWN"))

            coordinator("""
                CREATE SEQUENCE archive_suppression_seen;
                CREATE FUNCTION suppress_archive() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE ns_serial_saga_intent SET payload_json=payload_json||' '
                    WHERE saga_id=NEW.saga_id AND operation='capture';
                    IF FOUND THEN PERFORM nextval('archive_suppression_seen'); END IF;
                    RETURN NULL;
                END $$;
                CREATE TRIGGER suppress_archive BEFORE UPDATE OF archived_at ON ns_serial_saga_retention
                    FOR EACH ROW EXECUTE FUNCTION suppress_archive();
            """)
            expect(call("archive", archive_wire, operator), (409, b"FENCED"))
            expect(coordinator("SELECT is_called FROM archive_suppression_seen;"), "t")
            expect(coordinator("SELECT revision FROM ns_serial_saga;"), str(revision))
            check_archive_rollback()
            coordinator("DROP TRIGGER suppress_archive ON ns_serial_saga_retention;")
            print("DC-12/DC-39 archive PASS: suppressed eligible update leaves no payload change or conflict receipt")

            with ThreadPoolExecutor(1) as pool:
                coordinator("CREATE TABLE saved_capture AS SELECT * FROM ns_serial_saga_intent WHERE operation='capture';")
                with _hold_fixture_lock(coordinator, """
                    DELETE FROM ns_serial_saga_intent WHERE operation='capture' RETURNING pg_backend_pid();
                """.strip(), "archive lost payload", commit_on_release=True) as waiting:
                    race = pool.submit(call, "archive", archive_wire, operator)
                    waiting(1)
                expect(race.result(timeout=6), (409, b"FENCED"))
                expect(coordinator("SELECT count(*) FROM ns_serial_saga_intent WHERE operation='capture';"), "0")
                coordinator("INSERT INTO ns_serial_saga_intent SELECT * FROM saved_capture; DROP TABLE saved_capture;")
                check_archive_rollback()

                # A start-key change preserves the input digest. Only the pre-wait
                # identity can distinguish it from the original binding.
                with _hold_fixture_lock(coordinator, """
                    UPDATE ns_saga_start SET start_key='rebound' RETURNING pg_backend_pid();
                """.strip(), "archive start identity", commit_on_release=True) as waiting:
                    race = pool.submit(call, "archive", archive_wire, operator)
                    waiting(1)
                expect(race.result(timeout=6), (409, b"FENCED"))
                check_archive_rollback()
                expect(coordinator("SELECT start_key FROM ns_saga_start;"), "rebound")
                coordinator("UPDATE ns_saga_start SET start_key='original';")
                expect(coordinator(identity_sql), original_identity)

                # Retry against already damaged evidence as well as racing its replacement.
                with _hold_fixture_lock(coordinator, """
                    UPDATE ns_serial_saga_recovery_evidence SET evidence_id='substituted' RETURNING pg_backend_pid();
                """.strip(), "archive recovery identity", commit_on_release=True) as waiting:
                    race = pool.submit(call, "archive", archive_wire, operator)
                    waiting(1)
                expect(race.result(timeout=6), (409, b"FENCED"))
            check_archive_rollback()
            expect(call("recover-status", wire, operator), (503, b"UNKNOWN"))
            expect(call("archive", archive_wire, operator), (409, b"FENCED"))
            check_archive_rollback()
            coordinator("UPDATE ns_serial_saga_recovery_evidence SET evidence_id='proof-01';")
            expect(coordinator(identity_sql), original_identity)
            # Damage predates the archive snapshot: comparing before/after hashes alone cannot detect it.
            refund_attempt = int(coordinator("SELECT attempt FROM ns_serial_saga_intent WHERE operation='refund';"))
            expect(refund_attempt > 0, True)
            coordinator("UPDATE ns_serial_saga_intent SET attempt=0 WHERE operation='refund';")
            expect(call("archive", archive_wire, operator), (409, b"FENCED"))
            check_archive_rollback()
            expect(coordinator(identity_sql), original_identity)
            coordinator(f"UPDATE ns_serial_saga_intent SET attempt={refund_attempt} WHERE operation='refund';")
            coordinator("""
                CREATE TABLE missing_domain AS SELECT * FROM ns_serial_saga_command_scope
                    WHERE command_scope=(SELECT scope FROM nd_management_command WHERE command_id='refund-recovery');
                DELETE FROM ns_serial_saga_command_scope WHERE command_scope IN (SELECT command_scope FROM missing_domain);
            """)
            expect(call("archive", archive_wire, operator), (409, b"FENCED"))
            check_archive_rollback()
            for action in ("recover-status", "recover"):
                expect(call(action, wire, operator), (503, b"UNKNOWN"))
            expect(coordinator("SELECT count(*) FROM ns_serial_saga_command_scope JOIN missing_domain USING(command_scope);"), "0")
            coordinator("INSERT INTO ns_serial_saga_command_scope SELECT * FROM missing_domain; DROP TABLE missing_domain;")
            expect(call("recover-status", wire, operator), (200, body))

            def verify_registered_replay(sql, commands):
                sql("""
                    CREATE SEQUENCE command_registry_attempt;
                    CREATE FUNCTION witness_registry() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN PERFORM nextval('command_registry_attempt'); RETURN NULL; END $$;
                    CREATE TRIGGER witness_registry BEFORE INSERT ON ns_serial_saga_command_scope
                        FOR EACH STATEMENT EXECUTE FUNCTION witness_registry();
                """)
                for action, payload, expected in commands:
                    expect(call(action, payload, operator), expected)
                    expect(sql("SELECT is_called FROM command_registry_attempt;"), "f")
                sql("DROP TRIGGER witness_registry ON ns_serial_saga_command_scope; "
                    "DROP FUNCTION witness_registry(); DROP SEQUENCE command_registry_attempt;")

            verify_registered_replay(coordinator, [("recover", wire, (200, body))])
            if dynamic_commands:
                coordinator("""
                    CREATE TABLE prior_recovery AS SELECT * FROM ns_serial_saga_recovery_evidence;
                    DELETE FROM ns_serial_saga_recovery_evidence;
                """)
                expect(call("archive", archive_wire, operator), (409, b"FENCED"))
                check_archive_rollback()
                coordinator("INSERT INTO ns_serial_saga_recovery_evidence SELECT * FROM prior_recovery; DROP TABLE prior_recovery;")
                expect(coordinator(identity_sql), original_identity)
            for mutation in (
                "UPDATE ns_saga_start SET start_key='rebound'",
                "UPDATE ns_saga_start SET input_digest=repeat('0',64)",
                "UPDATE ns_serial_saga_recovery_evidence SET evidence_id='substituted'",
                "DELETE FROM ns_serial_saga_recovery_evidence",
                "DELETE FROM ns_serial_saga_command_scope WHERE command_scope=(SELECT scope FROM nd_management_command WHERE command_id='refund-recovery')",
                "DELETE FROM ns_serial_saga_command_scope WHERE command_scope=(SELECT scope FROM nd_management_command WHERE command_id='archive-first')",
                "UPDATE ns_serial_saga SET input_json='{}'",
                "UPDATE ns_serial_saga_intent SET payload_json='{}'",
                "UPDATE ns_serial_saga_retention SET input_sha256=repeat('0',64)",
                "UPDATE ns_serial_saga_retention SET archived_at=terminal_at",
                "UPDATE ns_serial_saga_retention SET intent_payload_digests='{}'",
                "UPDATE ns_serial_saga_intent SET result_json='{}' WHERE result_json IS NOT NULL",
            ):
                coordinator(f"""
                    CREATE FUNCTION alter_archive() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN {mutation}; RETURN NEW; END $$;
                    CREATE TRIGGER alter_archive AFTER INSERT ON nd_management_audit
                    FOR EACH ROW EXECUTE FUNCTION alter_archive();
                """)
                try:
                    expect(call("archive", archive_wire, operator), (409, b"FENCED"))
                finally:
                    coordinator("DROP TRIGGER alter_archive ON nd_management_audit; DROP FUNCTION alter_archive();")
                check_archive_rollback()
                expect(coordinator(identity_sql), original_identity)
                expect(call("start-status", "original"), first)
                expect(call("recover-status", wire, operator), (200, body))
            print("DC-28/DC-31/DC-39 archive audit drift PASS: start, recovery, redaction, digests and results fenced")
            # The archive has already redacted the payloads in its own transaction, but
            # cannot commit until the audit INSERT succeeds. Kill before releasing it.
            with _hold_fixture_lock(coordinator, """
                LOCK TABLE nd_management_audit IN SHARE ROW EXCLUSIVE MODE; SELECT pg_backend_pid();
            """.strip(), "archive before audit") as waiting:
                with unread_post(port, "/serial/archive", archive_wire, operator):
                    waiting(1)
                    kill(proc)
            expect(coordinator(digest_sql), original_digests)
            expect(coordinator("SELECT archived_at IS NULL FROM ns_serial_saga_retention;"), "t")
            expect(coordinator("SELECT count(*) FROM nd_management_command WHERE command_id='archive-first';"), "0")
            proc, port = boot()
            expect(call("archive-status", archive_wire, operator), (404, b"UNKNOWN"))
        with unread_post(port, "/serial/archive", archive_wire, operator):
            deadline = time.monotonic() + 8
            while coordinator("SELECT archived_at IS NOT NULL FROM ns_serial_saga_retention;") != "t":
                assert time.monotonic() < deadline, "archive did not commit"
                time.sleep(.025)
            kill(proc)
        _, port = boot(target_uri, target_endpoint) if migrate else boot()
        code, archived_receipt = call("archive-status", archive_wire, operator)
        expect(code, 200)
        expect(json.loads(archived_receipt)["decision"], "APPLIED")
        expect(coordinator("SELECT input_sha256,intent_payload_digests FROM ns_serial_saga_retention;"),
               original_digests)
        expect(call("archive", archive_wire, operator), (200, archived_receipt))
        if manual:
            for column, sentinel in (("terminal_at", "-infinity"), ("archived_at", "infinity")):
                saved = coordinator(f"SELECT {column}::text FROM ns_serial_saga_retention;")
                coordinator(f"UPDATE ns_serial_saga_retention SET {column}='{sentinel}';")
                for route in ("archive-status", "archive"):
                    expect(call(route, archive_wire, operator), (409, b"FENCED"))
                coordinator(f"UPDATE ns_serial_saga_retention SET {column}=:'saved';", saved=saved)
                expect(call("archive-status", archive_wire, operator), (200, archived_receipt))
            print("DC-12/DC-39 PASS: archive retention and receipt replay require finite timestamps")
            expect(coordinator(identity_sql), original_identity)
            refund = evidence["refund"]
            late = json.dumps(dict(refund, result=dict(refund["result"], succeeded=False)))
            refund_sql = """
                SELECT conflicting_result_seen,succeeded,attempt,result_json,xmin::text
                FROM ns_serial_saga_intent WHERE operation='refund';
            """
            prior_refund = coordinator(refund_sql)
            expect(prior_refund.split("|")[:2], ["f", "t"])
            registry_sql = "SELECT to_jsonb(m) FROM ns_serial_saga_command_scope m ORDER BY command_scope;"
            registry = coordinator(registry_sql)
            coordinator("""
                CREATE SEQUENCE late_registry_seen;
                CREATE FUNCTION lose_registry() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    DELETE FROM ns_serial_saga_command_scope WHERE command_scope=(
                        SELECT scope FROM nd_management_command WHERE command_id=TG_ARGV[0]);
                    IF FOUND THEN PERFORM nextval('late_registry_seen'); END IF;
                    RETURN NEW;
                END $$;
            """)
            for count, domain_command in enumerate(("refund-recovery", "archive-first"), 1):
                coordinator("""
                    CREATE CONSTRAINT TRIGGER lose_registry AFTER UPDATE OF conflicting_result_seen ON ns_serial_saga_intent
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION lose_registry(:'command');
                """, command=domain_command)
                try:
                    expect(call("result", late), (409, b"FENCED"))
                    expect(coordinator("SELECT last_value,is_called FROM late_registry_seen;"), f"{count}|t")
                finally:
                    coordinator("DROP TRIGGER lose_registry ON ns_serial_saga_intent;")
                expect(coordinator(registry_sql), registry)
                expect(coordinator(refund_sql), prior_refund)
                expect(coordinator(identity_sql), original_identity)
            coordinator("DROP FUNCTION lose_registry();")
            coordinator("""
                CREATE SEQUENCE late_drift_seen;
                CREATE FUNCTION late_drift() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    DELETE FROM ns_serial_saga_recovery_evidence;
                    IF FOUND THEN PERFORM nextval('late_drift_seen'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER late_drift AFTER UPDATE OF conflicting_result_seen ON ns_serial_saga_intent
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION late_drift();
            """)
            try:
                expect(call("result", late), (409, b"FENCED"))
                expect(coordinator("SELECT is_called FROM late_drift_seen;"), "t")
            finally:
                coordinator("DROP TRIGGER late_drift ON ns_serial_saga_intent; DROP FUNCTION late_drift();")
            expect(coordinator(refund_sql), prior_refund)
            expect(coordinator(identity_sql), original_identity)
            expect(call("result", late), (409, b"CONFLICT"))
            marked = coordinator(refund_sql)
            expect(marked.rsplit("|", 1)[0], "t" + prior_refund[1:].rsplit("|", 1)[0])
            expect(call("result", late), (409, b"CONFLICT"))
            expect(call("result", json.dumps(refund)), (200, b"DUPLICATE"))
            expect(coordinator(refund_sql), marked)
            expect(coordinator(identity_sql), original_identity)
            repeat = json.dumps(dict(archived, commandId="already-archived", expectedRevision=revision + 1))
            expect(json.loads(call("archive", repeat, operator)[1])["decision"], "CONFLICT")
            expect(call("archive", changed, operator), decision)
            expect(call("archive-status", racing_archive, operator), refused)
            expect(call("recover-status", wire, operator), (200, body))
            expect(call("recover", wire, operator), (200, body))
            expect(coordinator("""
                SELECT count(*) FROM ns_serial_saga_recovery_evidence JOIN nd_management_audit USING(receipt_id)
                WHERE receipt_id=CAST(:'id' AS uuid) AND evidence_id='proof-01';
            """, id=receipt), "1")
            print("DC-28/DC-31 Saga archive race PASS: recovery evidence, live deadlines and original decisions survive restart")
        expect(coordinator("SELECT conflicting_result_seen,succeeded FROM ns_serial_saga_intent WHERE operation='capture';"),
               "t|t")
        expect(call("start", start_wire), first)
        expect(call("result", json.dumps(capture)), (200, b"DUPLICATE"))
        expect(call("status", saga), (200, b"COMPENSATED|1|"))
        expect(call("tick"), (200, b"IDLE"))
        expect(coordinator("""
            SELECT (SELECT input_json FROM ns_serial_saga),
                   (SELECT count(*) FROM ns_serial_saga_intent WHERE payload_json='null' AND result_json IS NOT NULL),
                   (SELECT count(*) FROM ns_serial_saga_retention, jsonb_object_keys(intent_payload_digests)),
                   (SELECT count(*) FROM nd_management_audit WHERE receipt_id=CAST(:'receipt' AS uuid));
        """, receipt=json.loads(archived_receipt)["receiptId"]), "null|4|4|1" if automatic else "null|5|5|1")
        print("Serial Saga archive PASS: terminal and replay windows enforced; original keys/results survive redaction and restart")
        print("Serial Saga capacity PASS: two processes share a strict normal bound and return reservations and worker permits")
        if automatic:
            print("Serial Saga automatic HTTP PASS: no manual ticks after capture; restart queries the original refund")
        elif takeover:
            print("Serial Saga takeover HTTP PASS: refund committed once; second worker queries; old contradictory reply cannot advance")
        elif migrate:
            spans = []
            wire_methods = {}
            for path, _, headers in delivery_traces:
                values = {name.lower(): value for name, value in headers.items()}
                version, observed, span, flags = values["traceparent"].split("-")
                expect((version, observed, flags), ("00", trace_id, "00"))
                expect({"baggage", "tracestate"} & values.keys(), set())
                spans.append(span)
                wire_methods[span] = path.rsplit("/", 1)[-1]
            attempts = [line for path in attempt_logs for line in path.read_text().splitlines()
                        if line.startswith("SERIAL_HTTP_END ")]
            expect(len(attempts), len(spans))
            recorded = {}
            for line in attempts:
                _, method, outcome, duration, observed, span = line.split()
                expect(observed, trace_id)
                assert int(duration) >= 0
                expect(method, wire_methods[span])
                expect(span in recorded, False)
                recorded[span] = (method, outcome)
            assert ("query", "MATCHED") in recorded.values(), recorded
            assert ("dispatch", "MISMATCHED") in recorded.values(), recorded
            expect(len(spans), sum(traffic.values()))
            expect(len(set(spans + [original_trace.split("|")[1]])), len(spans) + 1)
            print("N12-05 Serial Saga trace PASS: persisted start trace, fresh spans, no lineage loss on migration or idempotent replay")
            print("N12-05 Serial Saga HTTP diagnostics PASS: redacted outcomes and exact wire spans survive worker replacement")
            print("Serial Saga migration HTTP PASS: activation reply lost, old writer fenced, restarted target queries the original capture")
            if members:
                cutover = "SELECT receipt_id,dependency_evidence,timer_dependency_evidence FROM ns_serial_saga_cutover;"
                saved_cutover = target(cutover)
                seen_traffic, seen_reads = traffic.copy(), list(dependency_reads)
                expect(call("move-activate", plan, operator), (status, receipt))
                queued = json.dumps({"key": "not-yet-claimed", "version": 1, "input": "order-8"})
                expect(call(start_route, queued)[0], 200)
                pending = "SELECT invocation_id,lane FROM ns_serial_saga_pending_capacity;"
                saved_pending = target(pending)
                assert saved_pending.endswith("|NORMAL"), saved_pending
                work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
                archive, sql = work / "activated.dump", work / "activated.sql"
                subprocess.run(["pg_dump", "--format=custom", "--file", archive, target_uri], check=True)
                subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                                "--file", sql, archive], check=True)
                scripts = ROOT / "neton-saga/sql/postgresql/backup"
                name = target("SELECT current_database();")
                if business_start:
                    inventory = effects.rstrip(";") + " ORDER BY saga_id;"
                    saved_effects = target(inventory)
                    expect(len(saved_effects.splitlines()), 2)
                    incompatible = "business table missing or incompatible"
                    damages = [
                        ("DELETE FROM public.fixture_start_effect", "business row missing"),
                        ("ALTER TABLE public.fixture_start_effect DROP CONSTRAINT fixture_start_effect_saga_id_fkey", incompatible),
                        ("ALTER TABLE public.fixture_start_effect SET UNLOGGED", incompatible),
                        ("DELETE FROM public.ns_serial_saga_pending_capacity", "pending reservations do not match"),
                        ("UPDATE public.ns_serial_saga_pending_capacity SET lane='RESULT'", "pending reservations do not match"),
                        ("UPDATE public.ns_serial_saga_scope_capacity SET pool=NULL", "pool differs from cutover plan"),
                    ]
                    malformed = [
                        None, {}, "fixture_start_effect", [None], [True], [1], [{}], [[]],
                        [""], ["Bad"], ["a" * 64], ["ns_saga_start"], ["nd_management_command"], ["pg_class"],
                        ["fixture_start_effect"] * 2, [f"fixture_{i}" for i in range(9)],
                    ]
                    if linked_business:
                        order_inventory = orders.rstrip(";") + " ORDER BY saga_id;"
                        saved_orders = target(order_inventory)
                        expect(len(saved_orders.splitlines()), 2)
                        malformed.append(tables_in_plan[::-1])
                        damages.extend([
                            ("ALTER TABLE public.fixture_start_order DROP CONSTRAINT fixture_start_order_saga_id_fkey",
                             incompatible),
                            # Remove the immediate child FK so DELETE reaches the quarantine check.
                            ("ALTER TABLE public.fixture_start_effect DROP CONSTRAINT order_fk; "
                             "DELETE FROM public.fixture_start_order", "business row missing"),
                        ])
                    plan_query = "SELECT plan FROM public.ns_serial_saga_cutover ORDER BY plan;"
                    saved_plan = target(plan_query)
                    for value in malformed:
                        damages.append(("UPDATE public.ns_serial_saga_cutover SET plan="
                                        f"jsonb_set(plan::jsonb, '{{businessTables}}', '{json.dumps(value)}'::jsonb)::text",
                                        "malformed businessTables"))
                    for damage, reason in damages:
                        failed = subprocess.run([
                            "psql", "-Xq", "--single-transaction", "-v", "ON_ERROR_STOP=1", "-d", target_uri,
                            "-v", f"restored_database={name}", "-v", "restored_epoch=2",
                            "-f", scripts / "prepare_serial_saga_restore.sql", "-f", sql, "-c", damage,
                            "-f", scripts / "quarantine_restored_serial_saga.sql",
                        ], capture_output=True, text=True, timeout=12)
                        assert failed.returncode and reason in failed.stderr, (damage, failed.stderr)
                        expect(target("SELECT to_regclass('public.ns_serial_saga_restore_quarantine') IS NULL;"), "t")
                        expect(target(plan_query), saved_plan)
                        if linked_business:
                            expect(target(order_inventory), saved_orders)
                        expect(target(inventory), saved_effects)
                        expect(target(pending), saved_pending)
                        expect(target(cutover), saved_cutover)
                    print("DC-21 Saga restore rollback PASS: malformed businessTables, business, FK, persistence, pending, lane and pool damage rejected")
                with ThreadPoolExecutor(1) as pool, subprocess.Popen([
                    "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-d", target_uri,
                    "-v", f"restored_database={name}", "-v", "restored_epoch=2",
                ], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as restoring:
                    try:
                        hold_retirement.set()
                        waiting_audit = pool.submit(call, "management-audit", audit_wire, operator)
                        assert retirement_ready.wait(3), "audit did not reach the real retirement proof"
                        restoring.stdin.write(f"BEGIN;\n\\i '{scripts / 'prepare_serial_saga_restore.sql'}'\n"
                                              "\\echo RESTORE_LOCKED\n")
                        restoring.stdin.flush()
                        for line in restoring.stdout:
                            if line.strip() == "RESTORE_LOCKED":
                                break
                        else:
                            raise AssertionError(restoring.stderr.read())
                        # The committed ACTIVE row is still visible, but the restore owns the lock.
                        expect(target(cutover), saved_cutover)
                        for route in ("move-activation", "move-activate", "move-reservation"):
                            expect(call(route, plan, operator), (409, b"FENCED"))
                        expect(call("tick"), (409, b"FENCED"))
                        expect(call("start", start_wire.replace('"original"', '"blocked-by-restore"')), (409, b"FENCED"))
                        if business_start:
                            expect(call("enqueue", queued), (409, b"FENCED"))
                        expect(call("result", json.dumps(capture)), (409, b"FENCED"))
                        expect(target(pending), saved_pending)
                        expect(traffic, seen_traffic)
                        hold_retirement.clear()
                        release_retirement.set()
                        expect(waiting_audit.result(timeout=5), (503, b"UNKNOWN"))
                        proof_reads = control_reads.copy()
                        expect(call("management-audit", audit_wire, operator), (503, b"UNKNOWN"))
                        expect(call("management-audit", audit_key, operator), (503, b"UNKNOWN"))
                        expect(control_reads, proof_reads)
                        _, errors = restoring.communicate(
                            f"\\i '{sql}'\n\\i '{scripts / 'quarantine_restored_serial_saga.sql'}'\nCOMMIT;\n",
                            timeout=12)
                        assert restoring.returncode == 0, errors
                    finally:
                        release_retirement.set()
                        if restoring.poll() is None:
                            restoring.kill()
                expect(target(cutover), saved_cutover)
                expect(target("SELECT restore_epoch FROM ns_serial_saga_restore_quarantine;"), "2")
                expect(target(pending), saved_pending)
                expect(call("management-audit", audit_key, operator), (503, b"UNKNOWN"))
                verify_restore_seals(target)
                if business_start:
                    expect(call("enqueue", start_wire), (409, b"FENCED"))
                    expect(call("enqueue", queued.replace("not-yet-claimed", "after-restore")), (409, b"FENCED"))
                    target("""
                        DO $$ BEGIN
                            BEGIN
                                UPDATE fixture_start_effect SET amount=amount+1;
                                RAISE EXCEPTION 'Restored business table writable';
                            EXCEPTION WHEN SQLSTATE '55000' THEN
                                IF SQLERRM NOT LIKE 'Restored Serial Saga is quarantined%' THEN RAISE; END IF;
                            END;
                        END $$;
                    """)
                    expect(target(inventory), saved_effects)
                    expect(target(pending), saved_pending)
                    print("DC-21 enlisted restore PASS: original and new starts fenced; business rows sealed")
                for route in ("move-activation", "move-activate"):
                    expect(call(route, plan, operator), (409, b"FENCED"))
                expect(call("management-audit", audit_wire, operator), (503, b"UNKNOWN"))
                expect(control_reads, proof_reads)
                expect(call("tick"), (409, b"FENCED"))
                expect(call("start", start_wire), (409, b"FENCED"))
                expect(traffic, seen_traffic)
                expect(dependency_reads, seen_reads)
                print("DC-21/DC-39 dependency audit restore PASS: committed evidence preserved but never authoritative")
                print("DC-21/DC-18 active restore PASS: an eligible Saga intent keeps its slot without claiming or dispatching")
        elif manual:
            plan = json.dumps(dict(migrationId="move-archived", source=source_endpoint, target=target_endpoint,
                                   **({"businessTables": tables_in_plan} if business_start else {}),
                                   scope=dict(namespace="serial-fixture", tenant="local", caller="checkout"),
                                   legacyCommandScopes=[] if dynamic_commands else ["checkout"], capacityPool="serial-fixture"))
            audit_sql = """
                SELECT c.command_id,c.receipt_id,c.digest,c.outcome,a.outcome
                FROM nd_management_command c JOIN nd_management_audit a USING(receipt_id)
                ORDER BY c.command_id;
            """
            archived_sql = """
                SELECT input_sha256,intent_payload_digests,archived_at IS NOT NULL,
                       (SELECT count(*) FROM ns_serial_saga_intent WHERE payload_json='null'),
                       (SELECT input_json FROM ns_serial_saga)
                FROM ns_serial_saga_retention;
            """
            before = coordinator(audit_sql), coordinator(archived_sql)
            seen = traffic.copy()
            # A valid refund proof cannot also belong to a cancel or archive receipt.
            cancel_wire = json.dumps(dict(sagaId=saga, commandId="cancel-archived", expectedVersion=revision,
                                          reason="late cancellation"))
            extra_archive = json.dumps(dict(json.loads(archive_wire), commandId="archive-cross-kind"))
            coordinator("""
                CREATE SEQUENCE crossed_receipt_seen;
                CREATE FUNCTION cross_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO ns_serial_saga_recovery_evidence
                        (receipt_id,saga_id,invocation_id,expected_revision,evidence_id)
                    SELECT NEW.receipt_id,saga_id,invocation_id,expected_revision,evidence_id
                    FROM ns_serial_saga_recovery_evidence WHERE evidence_id='proof-01';
                    IF FOUND THEN PERFORM nextval('crossed_receipt_seen'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER cross_receipt AFTER INSERT ON nd_management_audit
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION cross_receipt();
            """)
            try:
                for count, (route, payload) in enumerate((("cancel", cancel_wire), ("archive", extra_archive)), 1):
                    expect(call(route, payload, operator), (503, b"UNKNOWN"))
                    expect(coordinator("SELECT last_value,is_called FROM crossed_receipt_seen;"), f"{count}|t")
                    expect(call(route + "-status", payload, operator), (404, b"UNKNOWN"))
                    expect((coordinator(audit_sql), coordinator(archived_sql)), before)
                    expect(coordinator("SELECT receipt_id FROM ns_serial_saga_recovery_evidence;"), receipt)
            finally:
                coordinator("DROP TRIGGER cross_receipt ON nd_management_audit; DROP FUNCTION cross_receipt();")
            cancel_reply = call("cancel", cancel_wire, operator)
            expect(cancel_reply[0], 200)
            expect(json.loads(cancel_reply[1])["decision"], "CONFLICT")
            expect(call("cancel-status", cancel_wire, operator), cancel_reply)
            before = coordinator(audit_sql), coordinator(archived_sql)
            standby, destination = boot(target_uri, target_endpoint)
            expect(call("move-prepare", plan, operator), (200, b"PREPARED"))
            expect(request(destination, "/serial/move-reserve", plan, operator), (200, b"RESERVED"))
            if dynamic_commands:
                kinds = """SELECT string_agg(command_kind,',' ORDER BY command_kind)
                           FROM ns_serial_saga_command_scope;"""
                expect(coordinator(kinds), "ARCHIVE,CANCEL,RECOVERY")
                expect(call("move-freeze", plan, operator), (409, b"FENCED"))
                expect(coordinator("SELECT phase,drain_deadline IS NULL FROM ns_serial_saga_cutover;"), "SOURCE|t")
                target((ROOT / "neton-saga/sql/postgresql/V023__serial_saga_command_kind.sql").read_text())
                expect(request(destination, "/serial/move-reserve", plan, operator), (200, b"RESERVED"))
                coordinator("""
                    CREATE TABLE saved_proof AS SELECT * FROM ns_serial_saga_recovery_evidence;
                    DELETE FROM ns_serial_saga_recovery_evidence;
                """)
                expect(call("move-freeze", plan, operator), (503, b"UNKNOWN"))
                expect(coordinator("SELECT phase,receipt_id IS NULL FROM ns_serial_saga_cutover;"), "SOURCE|t")
                coordinator("INSERT INTO ns_serial_saga_recovery_evidence SELECT * FROM saved_proof; DROP TABLE saved_proof;")
            coordinator("UPDATE ns_serial_saga_recovery_evidence SET expected_revision=expected_revision+1;")
            expect(call("move-freeze", plan, operator), (503, b"UNKNOWN"))
            expect(coordinator("SELECT phase,receipt_id IS NULL FROM ns_serial_saga_cutover;"), "SOURCE|t")
            expect(call("recover-status", wire, operator), (503, b"UNKNOWN"))
            coordinator("UPDATE ns_serial_saga_recovery_evidence SET expected_revision=expected_revision-1;")
            # Keep the redaction, audit and recovery request intact. Only the original
            # archive CAS no longer matches; a round-trip of the damaged rows is not proof.
            coordinator("UPDATE ns_serial_saga SET revision=revision+1;")
            expect(call("archive-status", archive_wire, operator), (409, b"FENCED"))
            expect(call("move-freeze", plan, operator), (503, b"UNKNOWN"))
            expect(coordinator("SELECT phase,receipt_id IS NULL,drain_deadline IS NULL FROM ns_serial_saga_cutover;"),
                   "SOURCE|t|t")
            expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
            coordinator("UPDATE ns_serial_saga SET revision=revision-1;")
            expect(call("archive-status", archive_wire, operator), (200, archived_receipt))
            coordinator("""
                CREATE TABLE original_retention AS SELECT * FROM ns_serial_saga_retention;
                UPDATE ns_serial_saga_retention SET intent_payload_digests='{}';
            """)
            expect(call("move-freeze", plan, operator), (409, b"FENCED"))
            expect(coordinator("SELECT phase,receipt_id IS NULL,drain_deadline IS NULL FROM ns_serial_saga_cutover;"),
                   "SOURCE|t|t")
            expect(target("SELECT phase FROM ns_serial_saga_cutover;"), "STANDBY")
            coordinator("""
                DELETE FROM ns_serial_saga_retention;
                INSERT INTO ns_serial_saga_retention SELECT * FROM original_retention;
                DROP TABLE original_retention;
            """)
            expect((coordinator(audit_sql), coordinator(archived_sql)), before)
            retired = call("move-freeze", plan, operator)
            expect(retired[0], 200)
            expect(call("recover", wire, operator), (409, b"FENCED"))
            expect(call("archive", archive_wire, operator), (409, b"FENCED"))
            expect(call("cancel-status", cancel_wire, operator), (409, b"FENCED"))
            with _hold_fixture_lock(target, """
                LOCK TABLE nd_management_audit IN EXCLUSIVE MODE; SELECT pg_backend_pid();
            """.strip(), "archived target audit import") as waiting:
                with unread_post(destination, "/serial/move-activate", plan, operator):
                    waiting(1)
                    kill(standby)
            expect(target("SELECT phase FROM ns_serial_saga_cutover FOR UPDATE;"), "STANDBY")
            expect(target(audit_sql), "")
            expect(target(archived_sql), "")
            expect(target("SELECT count(*) FROM ns_saga_start;"), "0")
            expect(call("move-freeze", plan, operator), retired)
            _, port = boot(target_uri, target_endpoint)
            expect(call("move-activate", plan.replace("move-archived", "other-plan"), operator), (409, b"FENCED"))
            # None of these target-local fields belongs to the transferred JSON.
            # Drift only after import verification, on the STANDBY -> ACTIVE update.
            target("CREATE SEQUENCE late_activation_seen;")
            for n, damage in enumerate((
                "UPDATE ns_serial_saga_cutover SET retention_enabled=false",
                "UPDATE ns_serial_saga_scope_capacity SET pool=NULL",
                """INSERT INTO ns_serial_saga_worker_capacity(scope,invocation_id,lane,attempt,lease_until_ms)
                   SELECT 'serial-fixture',invocation_id,'COMPENSATION',attempt,253402300799000
                   FROM ns_serial_saga_intent WHERE operation='refund'""",
            ), 1):
                target(f"""
                    CREATE FUNCTION alter_activation() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        {damage};
                        IF FOUND THEN PERFORM nextval('late_activation_seen'); END IF;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER alter_activation AFTER UPDATE ON ns_serial_saga_cutover
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                        WHEN (OLD.phase='STANDBY' AND NEW.phase='ACTIVE') EXECUTE FUNCTION alter_activation();
                """)
                expect(call("move-activate", plan, operator)[0], 500)
                expect(target("SELECT last_value,is_called FROM late_activation_seen;"), f"{n}|t")
                expect(target("""
                    SELECT phase,retention_enabled,receipt_id IS NULL,source_receipt_id IS NULL,
                        (SELECT pool FROM ns_serial_saga_scope_capacity),
                        (SELECT count(*) FROM ns_serial_saga_worker_capacity),
                        (SELECT count(*) FROM ns_saga_start),
                        (SELECT count(*) FROM ns_serial_saga_recovery_evidence)
                    FROM ns_serial_saga_cutover;
                """), "STANDBY|t|t|t|serial-fixture|0|0|0")
                expect((target(audit_sql), target(archived_sql)), ("", ""))
                expect(call("recover-status", wire, operator), (409, b"FENCED"))
                expect(call("archive-status", archive_wire, operator), (409, b"FENCED"))
                expect(traffic, seen)
                target("DROP TRIGGER alter_activation ON ns_serial_saga_cutover; DROP FUNCTION alter_activation();")
            print("DC-28/DC-31/DC-47 PASS: activation rejects deferred retention, pool and worker drift")
            activated = call("move-activate", plan, operator)
            expect(activated[0], 200)
            expect(call("move-activation", plan, operator), activated)
            expect(call("start", start_wire), first)
            expect(call("recover-status", wire, operator), (200, body))
            expect(call("recover", wire, operator), (200, body))
            expect(call("archive-status", archive_wire, operator), (200, archived_receipt))
            expect(call("archive", archive_wire, operator), (200, archived_receipt))
            expect(call("archive-status", racing_archive, operator), refused)
            expect(call("archive-status", changed, operator), decision)
            target("ALTER TABLE ns_serial_saga_recovery_evidence RENAME TO fixture_missing_evidence;")
            try:
                for operation in ("cancel-status", "cancel"):
                    expect(call(operation, cancel_wire, operator), (503, b"UNKNOWN"))
            finally:
                target("ALTER TABLE fixture_missing_evidence RENAME TO ns_serial_saga_recovery_evidence;")
            expect(call("cancel-status", cancel_wire, operator), cancel_reply)
            expect(call("cancel", cancel_wire, operator), cancel_reply)
            expect(call("result", json.dumps(capture)), (200, b"DUPLICATE"))
            expect(call("tick"), (200, b"IDLE"))
            recovery_key = json.dumps(dict(plan=json.loads(plan), kind="recover", commandId="refund-recovery"))
            if business_start:
                expect(target(effects), f"{saga}|7")
                target("DELETE FROM fixture_start_effect;")
                for action in ("recover", "recover-status"):
                    expect(call(action, wire, operator), (503, b"UNKNOWN"))
                expect(call("management-audit", recovery_key, operator), (503, b"UNKNOWN"))
                by_receipt = json.dumps(dict(plan=json.loads(plan), receiptId=receipt))
                expect(call("management-audit", by_receipt, operator), (503, b"UNKNOWN"))
                expect((target(audit_sql), target(archived_sql)), before)
                target("INSERT INTO fixture_start_effect SELECT saga_id,7 FROM ns_saga_start;")
                expect(call("recover-status", wire, operator), (200, body))
                print("DC-39 recovery PASS: missing migrated effect fences archived recovery and its audit")
            archive_key = json.dumps(dict(plan=json.loads(plan), kind="archive", commandId="archive-first"))
            for identity, command_id, by_key in ((receipt, "refund-recovery", recovery_key),
                                                 (json.loads(archived_receipt)["receiptId"], "archive-first", archive_key)):
                lookup = json.dumps(dict(plan=json.loads(plan), receiptId=identity))
                expect(call("management-audit", lookup, operator), (200, f"{identity}|{command_id}|APPLIED".encode()))
                expect(call("management-audit", by_key, operator), (200, f"{identity}|{command_id}|APPLIED".encode()))
            expect(target("SELECT receipt_id,evidence_id FROM ns_serial_saga_recovery_evidence;"), f"{receipt}|proof-01")
            expect(target(refund_sql).rsplit("|", 1)[0], marked.rsplit("|", 1)[0])
            expect(call("result", late), (409, b"CONFLICT"))
            expect(call("result", json.dumps(refund)), (200, b"DUPLICATE"))
            print("DC-28/DC-31/DC-39 archived refund PASS: lost intent and deferred drift fenced; original result retained")
            if dynamic_commands:
                expect(target(kinds), coordinator(kinds))
            for store in (target, coordinator):
                expect((store(audit_sql), store(archived_sql)), before)
            restored_uri, restored = stack.enter_context(database("coordinator"))
            install(restored)
            work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            dump, script = work / "archived.dump", work / "archived.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", dump, target_uri], check=True)
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, dump], check=True)
            scripts = ROOT / "neton-saga/sql/postgresql/backup"
            name = restored("SELECT current_database();")
            subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", restored_uri,
                            "-v", f"restored_database={name}", "-v", "restored_epoch=2",
                            "-f", scripts / "prepare_serial_saga_restore.sql", "-f", script,
                            "-f", scripts / "quarantine_restored_serial_saga.sql"], check=True, stdout=subprocess.DEVNULL)
            verify_restore_seals(restored)
            proof_reads = control_reads.copy()
            worker, replica = boot(restored_uri, target_endpoint, auto=True)
            ports["target"] = port
            for route, payload, auth in (("start", start_wire, token), ("tick", "", token),
                                         ("archive", archive_wire, operator), ("recover", wire, operator),
                                         ("result", json.dumps(capture), token)):
                expect(request(replica, "/serial/" + route, payload, auth), (409, b"FENCED"))
            expect(request(replica, "/serial/management-audit", lookup, operator), (503, b"UNKNOWN"))
            def local_selector(query):
                selector = json.loads(query)
                del selector["plan"]
                return json.dumps(selector)

            for query in (lookup, archive_key, recovery_key):
                expect(request(replica, "/serial/local-management-audit", local_selector(query), operator),
                       (503, b"UNKNOWN"))
            for key in (archive_key, recovery_key):
                expect(request(replica, "/serial/management-audit", key, operator), (503, b"UNKNOWN"))
            stop(worker)
            expect(control_reads, proof_reads)
            expect((restored(audit_sql), restored(archived_sql)), before)
            expect(restored("SELECT receipt_id,evidence_id FROM ns_serial_saga_recovery_evidence;"), f"{receipt}|proof-01")
            expect(call("start", start_wire), first)
            expect(call("recover-status", wire, operator), (200, body))
            expect(call("archive-status", archive_wire, operator), (200, archived_receipt))
            expect((target(audit_sql), target(archived_sql)), before)
            expect(traffic, seen)
            # Damage only the isolated destination after verifying the intact restore.
            archive_id = json.loads(archived_receipt)["receiptId"]
            archive_lookup = json.dumps(dict(plan=json.loads(plan), receiptId=archive_id))
            archive_found = (200, f"{archive_id}|archive-first|APPLIED".encode())

            def check_archive_audit(reply):
                for query in (archive_key, archive_lookup):
                    expect(call("management-audit", query, operator), reply)
                    expect(call("local-management-audit", local_selector(query), operator), reply)

            unknown_audit = (503, b"UNKNOWN")
            check_archive_audit(archive_found)
            # The roster is intact, but the archived payload was still protected
            # at the recorded redaction time. Validate against that instant, not now.
            expect(target("""
                UPDATE ns_serial_saga_intent i
                SET deadline_ms=floor(extract(epoch FROM r.archived_at)*1000)::bigint+1
                FROM ns_serial_saga_retention r WHERE i.saga_id=r.saga_id AND i.operation='refund'
                AND i.deadline_ms=1 RETURNING i.operation;
            """), "refund")
            for action in ("archive-status", "archive"):
                expect(call(action, archive_wire, operator), (409, b"FENCED"))
            expect(call("start-status", "original"), (409, b"FENCED"))
            check_archive_audit(unknown_audit)
            target("UPDATE ns_serial_saga_intent SET deadline_ms=1 WHERE operation='refund';")
            check_archive_audit(archive_found)
            expect(call("start-status", "original"), first)
            target("""
                CREATE TABLE intact_roster AS SELECT saga_id,intent_payload_digests FROM ns_serial_saga_retention;
                UPDATE ns_serial_saga_retention SET intent_payload_digests=intent_payload_digests-
                    (SELECT invocation_id FROM ns_serial_saga_intent WHERE operation='refund');
            """)
            for action in ("archive-status", "archive"):
                expect(call(action, archive_wire, operator), (409, b"FENCED"))
            check_archive_audit(unknown_audit)
            # A historical refusal did not redact anything and needs no successful archive proof.
            prior_id = pre_terminal["receiptId"]
            for selector in (dict(kind="archive", commandId="pre-terminal"), dict(receiptId=prior_id)):
                expect(call("management-audit", json.dumps(dict(plan=json.loads(plan), **selector)), operator),
                       (200, f"{prior_id}|pre-terminal|CONFLICT".encode()))
            expect(target(audit_sql), before[0])
            target("""UPDATE ns_serial_saga_retention r SET intent_payload_digests=i.intent_payload_digests
                      FROM intact_roster i WHERE i.saga_id=r.saga_id; DROP TABLE intact_roster;""")
            for action in ("archive-status", "archive"):
                expect(call(action, archive_wire, operator), (200, archived_receipt))
            check_archive_audit(archive_found)
            # A healthy roster alone cannot identify the original command revision.
            target("UPDATE ns_serial_saga SET revision=revision+1;")
            expect(call("archive-status", archive_wire, operator), (409, b"FENCED"))
            check_archive_audit(unknown_audit)
            target("UPDATE ns_serial_saga SET revision=revision-1;")
            check_archive_audit(archive_found)
            expect((target(audit_sql), target(archived_sql)), before)
            cancel_key = json.dumps(dict(plan=json.loads(plan), kind="cancel", commandId="cancel-archived"))
            if dynamic_commands:
                # A typed cancel domain cannot masquerade as the writer's fixed archive domain.
                cancel_id = json.loads(cancel_reply[1])["receiptId"]
                cancel_lookup = json.dumps(dict(plan=json.loads(plan), receiptId=cancel_id))
                target("""
                    CREATE TABLE original_cancel_domain AS SELECT * FROM ns_serial_saga_command_scope
                        WHERE command_scope=(SELECT scope FROM nd_management_command WHERE receipt_id=:'rid');
                    DELETE FROM ns_serial_saga_command_scope WHERE command_scope IN (SELECT command_scope FROM original_cancel_domain);
                    INSERT INTO ns_serial_saga_command_scope(namespace,tenant,caller_scope,command_scope,command_kind)
                        SELECT namespace,tenant,caller_scope,command_scope,'ARCHIVE' FROM original_cancel_domain;
                """, rid=cancel_id)
                for query in (cancel_key, cancel_lookup):
                    expect(call("management-audit", query, operator), unknown_audit)
                target("""
                    DELETE FROM ns_serial_saga_command_scope WHERE command_scope IN (SELECT command_scope FROM original_cancel_domain);
                    INSERT INTO ns_serial_saga_command_scope SELECT * FROM original_cancel_domain;
                    DROP TABLE original_cancel_domain;
                """)
            for route, payload, reply, key in (("cancel", cancel_wire, cancel_reply, cancel_key),
                                               ("archive", archive_wire, (200, archived_receipt), archive_key)):
                decision_row = json.loads(reply[1])
                rid = decision_row["receiptId"]
                by_id = json.dumps(dict(plan=json.loads(plan), receiptId=rid))
                audit_reply = (200, f"{rid}|{json.loads(payload)['commandId']}|{decision_row['decision']}".encode())
                for query in (key, by_id):
                    expect(call("management-audit", query, operator), audit_reply)
                target("""
                    INSERT INTO ns_serial_saga_recovery_evidence
                        (receipt_id,saga_id,invocation_id,expected_revision,evidence_id)
                    SELECT CAST(:'rid' AS uuid),saga_id,invocation_id,expected_revision,evidence_id
                    FROM ns_serial_saga_recovery_evidence WHERE receipt_id=:'original';
                """, rid=rid, original=receipt)
                for action in (route + "-status", route):
                    expect(call(action, payload, operator), (503, b"UNKNOWN"))
                for query in (key, by_id):
                    expect(call("management-audit", query, operator), (503, b"UNKNOWN"))
                expect(call("recover-status", wire, operator), (200, body))
                expect((target(audit_sql), target(archived_sql)), before)
                target("DELETE FROM ns_serial_saga_recovery_evidence WHERE receipt_id=:'rid';", rid=rid)
                for action in (route + "-status", route):
                    expect(call(action, payload, operator), reply)
                for query in (key, by_id):
                    expect(call("management-audit", query, operator), audit_reply)
            print("DC-31/DC-39 PASS: crossed recovery evidence rejected on audit, migration replay and original-key lookup")
            verify_registered_replay(target, [("cancel", cancel_wire, cancel_reply),
                                              ("archive", archive_wire, (200, archived_receipt)),
                                              ("recover", wire, (200, body))])
            expect((target(audit_sql), target(archived_sql)), before)
            recovery_lookup = json.dumps(dict(plan=json.loads(plan), receiptId=receipt))
            target("""
                CREATE TABLE saved_registry AS SELECT * FROM ns_serial_saga_command_scope
                    WHERE command_scope=(SELECT scope FROM nd_management_command WHERE receipt_id=:'receipt');
                DELETE FROM ns_serial_saga_command_scope WHERE command_scope IN (SELECT command_scope FROM saved_registry);
            """, receipt=receipt)
            for query in (recovery_key, recovery_lookup):
                expect(call("management-audit", query, operator), (503, b"UNKNOWN"))
            for action in ("recover-status", "recover"):
                expect(call(action, wire, operator), (503, b"UNKNOWN"))
            for action in ("archive-status", "archive"):
                expect(call(action, archive_wire, operator), (409, b"FENCED"))
            expect(target("SELECT count(*) FROM ns_serial_saga_command_scope JOIN saved_registry USING(command_scope);"), "0")
            check_archive_audit(unknown_audit)
            expect((target(audit_sql), target(archived_sql)), before)
            target("INSERT INTO ns_serial_saga_command_scope SELECT * FROM saved_registry; DROP TABLE saved_registry;")
            check_archive_audit(archive_found)
            expect(call("archive-status", archive_wire, operator), (200, archived_receipt))
            expect(call("recover-status", wire, operator), (200, body))
            print("DC-28/DC-39 PASS: archived roster and recovery registration required across restart and migration")
            for query in (recovery_key, recovery_lookup):
                expect(call("management-audit", query, operator), (200, f"{receipt}|refund-recovery|APPLIED".encode()))

            def check_invalid_recovery():
                for route in ("recover", "recover-status"):
                    expect(call(route, wire, operator), (503, b"UNKNOWN"))
                for query in (recovery_key, recovery_lookup):
                    expect(call("management-audit", query, operator), (503, b"UNKNOWN"))
                expect((target(audit_sql), target(archived_sql)), before)

            # Keep the original request, result and audit. Even expectedRevision + 1
            # is insufficient after archive, which consumes a revision of its own.
            for table, column, predicate, invalid in (
                    ("ns_serial_saga_intent", "attempt", "operation='refund'", 0),
                    ("ns_serial_saga", "revision", "true", command["expectedRevision"]),
                    ("ns_serial_saga", "revision", "true", command["expectedRevision"] + 1)):
                saved = int(target(f"SELECT {column} FROM {table} WHERE {predicate};"))
                expect(saved > invalid, True)
                target(f"UPDATE {table} SET {column}={invalid} WHERE {predicate};")
                check_invalid_recovery()
                for route in ("archive-status", "archive"):
                    expect(call(route, archive_wire, operator), (409, b"FENCED"))
                check_archive_audit(unknown_audit)
                target(f"UPDATE {table} SET {column}={saved} WHERE {predicate};")
                expect(call("recover-status", wire, operator), (200, body))
                check_archive_audit(archive_found)
            print("DC-31/DC-39 PASS: migration binds archive revision; recovery requires dispatch and checkpoint advance")
            target("UPDATE ns_serial_saga_recovery_evidence SET evidence_id='substituted';")
            expect(call("archive-status", archive_wire, operator), (409, b"FENCED"))
            check_archive_audit(unknown_audit)
            check_invalid_recovery()
            target("DELETE FROM ns_serial_saga_recovery_evidence;")
            check_invalid_recovery()
            for route in ("archive-status", "archive"):
                expect(call(route, archive_wire, operator), (409, b"FENCED"))
            check_archive_audit(unknown_audit)
            target("""
                INSERT INTO ns_serial_saga_recovery_evidence(receipt_id,saga_id,invocation_id,expected_revision,evidence_id)
                SELECT CAST(:'receipt' AS uuid),saga_id,invocation_id,:'revision'::integer,'proof-01'
                FROM ns_serial_saga_intent WHERE operation='refund';
            """, receipt=receipt, revision=str(command["expectedRevision"]))
            expect(call("recover-status", wire, operator), (200, body))
            check_archive_audit(archive_found)
            print("DC-31/DC-39 recovery proof PASS: substitution rolls back; damaged migration and audit fail closed")
            if dynamic_commands:
                print("DC-39 dynamic command domains PASS: no declared names, missing evidence blocks freeze and UUID lookup")
            target("""DELETE FROM nd_management_audit WHERE receipt_id=:'receipt';""", receipt=receipt)
            expect(call("recover-status", wire, operator), (503, b"UNKNOWN"))
            expect(call("management-audit", recovery_key, operator), (503, b"UNKNOWN"))
            expect(call("management-audit", recovery_lookup, operator), unknown_audit)
            for query in (recovery_key, recovery_lookup):
                expect(call("local-management-audit", local_selector(query), operator), unknown_audit)
            expect(call("archive-status", archive_wire, operator), (409, b"FENCED"))
            check_archive_audit(unknown_audit)
            print("DC-31/DC-39 PASS: archive command, key and UUID require the original roster, revision and recovery audit")
            target("""DELETE FROM ns_serial_saga_command_scope WHERE command_scope=(
                        SELECT scope FROM nd_management_command WHERE receipt_id=:'receipt');""",
                   receipt=json.loads(archived_receipt)["receiptId"])
            for query in (archive_key, archive_lookup):
                expect(call("management-audit", query, operator), (503, b"UNKNOWN"))
                expect(call("local-management-audit", local_selector(query), operator), unknown_audit)
            expect(traffic, seen)
            print("DC-31/DC-39 audit key PASS: original decisions after restore; missing audit or registry stays unknown")
            print("DC-21 archived restore PASS: evidence, capacity and audit sealed; only live target serves original keys")
            print("DC-28/DC-39 archived migration PASS: interrupted audit import rolls back; original evidence and keys resume")
            print("Serial Saga evidence recovery PASS: unauthorized and stale denied; original receipt and audit survive lost reply and restart")
        else:
            print("Serial Saga HTTP PASS: stable start, restart query-only recovery, reverse refund order and late-result fencing")


def native(binary):
    with database("coordinator", fixed_name="neton_serial_saga_test") as (uri, sql):
        install(sql, typed_commands=True, recovery=False)
        expect(sql("SELECT to_regclass('ns_serial_saga_recovery_evidence') IS NULL;"), "t")
        case = "cancellationAndLateResultFenceWorkerAndReverseOnlyAfterProof"
        legacy = subprocess.run([str(binary), "--ktest_filter=*SerialSagaPostgresTest." + case, "--ktest_logger=GTEST"],
                                env=dict(os.environ, NETON_SERIAL_SAGA_TEST_DB=uri), capture_output=True, text=True)
        print(legacy.stdout, end="")
        if legacy.returncode:
            print(legacy.stderr, file=sys.stderr, end="")
        legacy.check_returncode()
        expect("[  PASSED  ] 1 tests." in legacy.stdout.splitlines(), True)
    with ExitStack() as stack:
        uri, source = stack.enter_context(database("coordinator", fixed_name="neton_serial_saga_test"))
        _, target = stack.enter_context(database("coordinator", fixed_name="neton_serial_saga_test_target"))
        for sql in (source, target):
            install(sql, typed_commands=True)
        result = subprocess.run([str(binary), "--ktest_filter=*SerialSaga*", "--ktest_logger=GTEST"],
                                env=dict(os.environ, NETON_SERIAL_SAGA_TEST_DB=uri), capture_output=True, text=True)
        print(result.stdout, end="")
        if result.returncode:
            print(result.stderr, file=sys.stderr, end="")
        result.check_returncode()
        expect("[  PASSED  ] 20 tests." in result.stdout.splitlines(), True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--native-tests", type=Path)
    parser.add_argument("--startup-only", action="store_true")
    parser.add_argument("--drain-evidence-only", action="store_true")
    parser.add_argument("--terminal-wait-only", action="store_true")
    parser.add_argument("--next-hop-only", action="store_true")
    parser.add_argument("--version-rollout-only", action="store_true")
    parser.add_argument("--compensation-query-reserve-only", action="store_true")
    parser.add_argument("--worker-fencing-only", action="store_true")
    parser.add_argument("--enlisted-start-only", action="store_true")
    parser.add_argument("--transition-integrity-only", action="store_true")
    parser.add_argument("--recovery-proof-only", action="store_true")
    parser.add_argument("--cancel-migration-only", action="store_true")
    parser.add_argument("--delivery-trace-only", action="store_true")
    parser.add_argument("--extended-capacity-only", action="store_true")
    parser.add_argument("--backup-only", action="store_true")
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    if args.extended_capacity_only:
        run(binary, sustained_seconds=180)
        raise SystemExit(0)
    if args.backup_only:
        run(binary, backup=True)
        raise SystemExit(0)
    if args.delivery_trace_only:
        run(binary, nested_trace=True)
        for interruption in ("TIMEOUT", "CLIENT_TIMEOUT", "CANCELLED"):
            run(binary, interruption=interruption)
        raise SystemExit(0)
    if args.cancel_migration_only:
        run(binary, automatic=True, migrate=True, business_start=True, linked_business=True, legacy_cancel=True)
        run(binary, automatic=True, migrate=True, business_start=True, linked_business=True)
        raise SystemExit(0)
    if args.startup_only:
        verify_startup(binary)
        raise SystemExit(0)
    if args.recovery_proof_only:
        for order in ("recovery-first", "callback-first"):
            run(binary, recovery_race=order)
        run(binary, manual=True)
        run(binary, manual=True, dynamic_commands=True)
        run(binary, manual=True, business_start=True, linked_business=True)
        raise SystemExit(0)
    if args.transition_integrity_only:
        run(binary, transition_integrity=True)
        run(binary, late_reconciliation=True)
        raise SystemExit(0)
    if args.enlisted_start_only:
        run(binary, enlisted_start=True)
        raise SystemExit(0)
    if args.worker_fencing_only:
        for fault in ("deferred", "suppressed"):
            run(binary, interruption="CANCELLED", cancellation_drift=fault)
        run(binary, worker_fencing=True)
        run(binary, retry_integrity=True)
        run(binary, interruption="CANCELLED", late_after_stop=True)
        run(binary, migrate=True, settlement_lock="deferred-lease")
        raise SystemExit(0)
    if args.next_hop_only:
        run(binary, migrate=True, next_hop=True)
        run(binary, migrate=True, next_hop=True, business_start=True)
        raise SystemExit(0)
    if args.terminal_wait_only:
        run(binary, migrate=True, terminal_wait=True)
        raise SystemExit(0)
    if args.compensation_query_reserve_only:
        run(binary, compensation_query_reserve=True)
        raise SystemExit(0)
    if args.version_rollout_only:
        run(binary, version_rollout=True)
        raise SystemExit(0)
    if args.drain_evidence_only:
        for order in ("evidence-first", "freeze-first", "attention-evidence", "attention-freeze-first",
                      "exhausted-evidence", "exhausted-freeze-first"):
            run(binary, migrate=True, late_drain=order)
        raise SystemExit(0)
    verify_startup(binary)
    run(binary)
    run(binary, pool_race=True)
    run(binary, enlisted_start=True)
    run(binary, transition_integrity=True)
    run(binary, late_reconciliation=True)
    for order in ("recovery-first", "callback-first"):
        run(binary, recovery_race=order)
    run(binary, version_rollout=True)
    run(binary, manual=True)
    run(binary, manual=True, dynamic_commands=True)
    run(binary, manual=True, business_start=True, linked_business=True)
    run(binary, migrate=True, terminal_wait=True)
    run(binary, migrate=True, next_hop=True)
    run(binary, migrate=True, next_hop=True, business_start=True)
    run(binary, migrate=True, next_hop=True, business_start=True, linked_business=True)
    for relation in ("checkpoint", "intent", "live", "write", "lease", "deferred-lease"):
        run(binary, migrate=True, settlement_lock=relation)
    run(binary, takeover=True)
    run(binary, automatic=True)
    run(binary, automatic=True, migrate=True, business_start=True, linked_business=True)
    run(binary, automatic=True, migrate=True, business_start=True, linked_business=True, legacy_cancel=True)
    run(binary, claim_expiry=True)
    run(binary, migrate=True, transaction_boundaries=True)
    run(binary, claim_fairness=True)
    run(binary, claim_fairness="deferred")
    for fault in ("deferred", "suppressed"):
        run(binary, interruption="CANCELLED", cancellation_drift=fault)
    run(binary, worker_fencing=True)
    run(binary, retry_integrity=True)
    run(binary, capacity_pressure=True)
    run(binary, compensation_query_reserve=True)
    run(binary, capacity_expiry=True)
    run(binary, sustained_seconds=60)
    run(binary, result_race="cancel-first")
    run(binary, result_race="callback-first")
    run(binary, backup=True)
    run(binary, interruption="TIMEOUT")
    run(binary, interruption="CLIENT_TIMEOUT")
    run(binary, interruption="CANCELLED")
    run(binary, interruption="CANCELLED", late_after_stop=True)
    run(binary, nested_trace=True)
    if args.native_tests:
        native(args.native_tests.resolve(strict=True))

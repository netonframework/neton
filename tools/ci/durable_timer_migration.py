"""Interrupt timer cutover inside the destination transaction and resume by the original plan."""
import argparse
import json
import os
import secrets
import socket
import subprocess
import tempfile
import threading
import time
from datetime import datetime, timezone
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start, stop
from durable_outbox_copy import wait_for

RESTORE_LOCK = "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended('neton:timer:backup-restore',0));"
EXTRA_DECISION = """
    WITH extra AS (
        INSERT INTO public.nd_management_command(scope,actor,command_id,digest,outcome)
        VALUES ('transfer','timer-operator','extra',repeat('c',64),'APPLIED')
        RETURNING receipt_id,outcome
    )
    INSERT INTO public.nd_management_audit(receipt_id,outcome) SELECT receipt_id,outcome FROM extra
"""


def restore_timer_archive(entry, env, live_uri, side):
    scripts = ROOT / "neton-durable/sql/postgresql/backup"
    with database("control") as (uri, restored), tempfile.TemporaryDirectory() as work:
        dump, archive = Path(work) / "timer.dump", Path(work) / "timer.sql"
        auth = secrets.token_hex(32)
        body = json.dumps(dict(id="before-restore", reason="timer archive probe",
                               owner=dict(slot="absent", generation=1, incarnation=secrets.token_hex(16))))
        with ExitStack() as stack:
            _, port = start(stack, entry[0], "control", live_uri, auth)
            decision = request(port, "/control/command", body, auth)
            expect(decision[0], 409)
            expect(json.loads(decision[1])["decision"], "CONFLICT")
            expect(request(port, "/control/lookup", body, auth), decision)
        subprocess.run(["pg_dump", "--format=custom", "--file", dump, live_uri], check=True)
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", archive, dump], check=True)

        def restore(name, *, prepared=True, corrupt=None):
            command = ["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", uri,
                       "-v", f"restored_database={name}"]
            if prepared:
                command += ["-f", scripts / "prepare_timer_restore.sql"]
            command += ["-f", archive]
            if corrupt is not None:
                command += ["-c", corrupt]
            return subprocess.run(command + ["-f", scripts / "quarantine_restored_timer.sql"],
                                  capture_output=True, text=True, timeout=20)

        def expect_rollback():
            expect(restored("""
                SELECT (SELECT count(*) FROM nd_timer_owner), (SELECT count(*) FROM nd_timer),
                       (SELECT count(*) FROM nd_timer_cutover), (SELECT count(*) FROM nd_management_command),
                       (SELECT count(*) FROM nd_management_audit), (SELECT count(*) FROM fixture_timer_effect),
                       to_regclass('public.nd_timer_restore_quarantine') IS NULL;
            """), "0|0|0|0|0|0|t")

        name = restored("SELECT current_database();")
        wrong = restore("wrong-target")
        assert wrong.returncode and "does not match reservation" in wrong.stderr, wrong.stderr
        unprepared = restore(name, prepared=False)
        assert unprepared.returncode and "must be prepared" in unprepared.stderr, unprepared.stderr
        expect_rollback()
        with _hold_fixture_lock(restored, RESTORE_LOCK, "competing timer restore"):
            busy = restore(name)
            assert busy.returncode and "already being restored" in busy.stderr, busy.stderr

        def reject_corruption(statement, message):
            result = restore(name, corrupt=statement)
            assert result.returncode and message in result.stderr, result.stderr
            expect_rollback()

        if side == "target":
            reject_corruption("""
                UPDATE public.nd_timer SET generation=generation+1
                WHERE scope='transfer' AND slot='pending' AND state='SCHEDULED';
            """, "Invalid restored timer history")
        else:
            reject_corruption(EXTRA_DECISION, "Invalid restored timer retirement")
            reject_corruption("""
                UPDATE public.nd_timer SET due_ms=due_ms+1
                WHERE scope='transfer' AND slot='pending' AND state='SCHEDULED';
            """, "Invalid restored timer retirement")
        for instant in ("0001-01-01 00:00:00+00 BC", "10000-01-01 00:00:00+00", "infinity"):
            reject_corruption(f"""
                ALTER TABLE public.nd_management_audit DISABLE TRIGGER USER;
                UPDATE public.nd_management_audit SET decided_at='{instant}';
                ALTER TABLE public.nd_management_audit ENABLE TRIGGER USER;
            """, "Invalid restored timer decision")
        # V077 checks completeness at commit; quarantine must reject the decision first.
        reject_corruption("""
            INSERT INTO public.nd_management_command(scope,actor,command_id,digest,outcome)
            VALUES ('transfer','fixture-operator','missing-audit',repeat('a',64),'APPLIED');
        """, "Invalid restored timer decision")

        first = restore(name)
        assert first.returncode == 0, first.stderr
        repeated = restore(name)
        assert repeated.returncode == 0, repeated.stderr
        expect(restored("SELECT phase FROM nd_timer_cutover;"), "ACTIVE" if side == "target" else "RETIRED")
        with ExitStack() as stack:
            _, port = start(stack, entry[0], "control", uri, auth)
            for path in ("lookup", "command"):
                expect(request(port, "/control/" + path, body, auth), (503, b"UNKNOWN"))
            expect(restored("""
                SELECT receipt_id FROM nd_management_command JOIN nd_management_audit USING (receipt_id)
                WHERE scope='fixture' AND actor='operator' AND command_id='before-restore';
            """), json.loads(decision[1])["receiptId"])
        snapshot_sql = "SELECT slot,state,version FROM nd_timer ORDER BY slot,generation;"
        snapshot = restored(snapshot_sql)
        assert "pending|SCHEDULED|" in snapshot, snapshot
        for _ in range(2):
            subprocess.run(entry, env=dict(env, **{f"DC03_INBOX_{side.upper()}": uri},
                                          DC03_TIMER_STEP=f"restore-{side}"), check=True, timeout=20)
            expect(restored(snapshot_sql), snapshot)
        for statement in ("UPDATE nd_timer SET state='FIRED';", "DELETE FROM nd_timer_restore_quarantine;",
                          "DELETE FROM nd_management_audit;", "TRUNCATE nd_management_command CASCADE;",
                          "TRUNCATE nd_timer_restore_quarantine;"):
            denied = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", uri,
                                     "-c", statement], capture_output=True, text=True)
            assert denied.returncode and "Restored timers are quarantined" in denied.stderr, denied.stderr


def start_timer_http(stack, entry, env, stage, ready, token, peer=None):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
    (work / "config").mkdir()
    (work / "config/application.conf").write_text(
        f'[application]\nname = "{ready}"\n[server]\nhost = "127.0.0.1"\nport = {port}\n')
    service_env = dict(env, DC03_TIMER_STEP=stage, DC03_TIMER_HTTP_TOKEN=token, DC03_TIMER_HTTP_PORT=str(port))
    if peer is not None:
        service_env["DC03_TIMER_HTTP_PEER"] = peer
    log = work / "process.log"
    with log.open("wb") as output:
        process = subprocess.Popen(entry, env=service_env, cwd=work, stdout=output, stderr=output)
    stack.callback(stop, process)
    deadline = time.monotonic() + 15
    while process.poll() is None and time.monotonic() < deadline:
        try:
            status, raw = request(port, "/ready")
            if status == 200 and raw.decode().strip('"') == ready:
                return process, port
        except OSError:
            pass
        time.sleep(.03)
    raise AssertionError(f"{ready} failed readiness: {log.read_text()}")


def command_evidence(sql, scope_filter=""):
    return sql(f"""
        SELECT c.scope,c.actor,c.command_id,c.digest,c.outcome,receipt_id,a.outcome,a.decided_at
        FROM nd_management_command c FULL JOIN nd_management_audit a USING (receipt_id)
        {scope_filter} ORDER BY c.scope,c.actor,c.command_id;
    """)


def routed_timer_bridge(stack, entry, env, origin, destination):
    token = secrets.token_hex(32)
    move = json.loads(origin("SELECT plan FROM nd_timer_cutover WHERE phase='RETIRED';"))
    expect(move["includeCommands"], True)
    source_rows = command_evidence(origin)
    transferred = command_evidence(origin, "WHERE c.scope='transfer'")
    expect(len(source_rows.splitlines()), 3)
    expect(len(transferred.splitlines()), 2)
    commands = []
    for row, (key, digest, decision) in zip(transferred.splitlines(), (
            ("applied", "a" * 64, "APPLIED"), ("conflict", "b" * 64, "CONFLICT"))):
        scope, actor, command_id, stored_digest, outcome, receipt, audited, timestamp = row.split("|")
        expect((scope, actor, command_id, stored_digest, outcome, audited),
               ("transfer", "timer-operator", key, digest, decision, decision))
        assert receipt and timestamp
        utc = datetime.fromisoformat(timestamp).astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
        commands.append((dict(actor=actor, commandId=key, digest=digest), dict(receiptId=receipt, decision=decision), utc))
    incarnation, generation, source_due = origin("""
        SELECT incarnation,generation,due_ms FROM nd_timer WHERE slot='future';
    """).split("|")
    earlier = dict(slot="future", incarnation=incarnation, generation=int(generation))
    next_owner = dict(earlier, generation=int(generation) + 1)
    due = int(source_due) - 5
    for sql in (origin, destination):
        sql("CREATE TABLE fixture_routed_timer_write(write_key text PRIMARY KEY,due_ms bigint NOT NULL);")
    _, proof_port = start_timer_http(stack, entry, env, "routed-proof-http", "timer-proof", token)
    observations = []
    mode = "valid"

    class ProofRelay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            expect(self.path, "/timer-routed/retirement")
            expect(self.headers["Authorization"], "Bearer " + token)
            wire = self.rfile.read(int(self.headers["Content-Length"]))
            expect(json.loads(wire), move)
            status, body = request(proof_port, self.path, wire, token)
            if mode == "damaged-snapshot":
                expect((status, body), (404, b"NOT_FOUND"))
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            expect(status, 200)
            actual = json.loads(body)
            expect(actual["move"], move)
            observations.append(actual)
            if mode == "missing":
                status, body = 404, b"NOT_FOUND"
            elif mode == "wrong":
                bad = "0" * 64 if actual["digest"] != "0" * 64 else "f" * 64
                body = json.dumps(dict(actual, digest=bad)).encode()
            self.send_response(status)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), ProofRelay))
    serving = threading.Thread(target=relay.serve_forever, daemon=True)
    serving.start()
    stack.callback(serving.join, 5)
    stack.callback(relay.shutdown)
    peer = f"http://127.0.0.1:{relay.server_port}"

    def boot():
        return start_timer_http(stack, entry, env, "routed-write-http", "timer-write", token, peer)

    process, port = boot()
    write_path = "/timer-routed/write"

    def body(key, **overrides):
        return json.dumps(dict(dict(key=key, expected=earlier, dueMs=due), **overrides)).encode()

    def business_rows(sql):
        return sql("SELECT write_key,due_ms FROM fixture_routed_timer_write ORDER BY write_key;")

    def timers(sql):
        return sql("SELECT generation,due_ms,state FROM nd_timer WHERE slot='future' ORDER BY generation;")

    def check_commands(*, available, standby=False, target_rows=transferred):
        for command, receipt, utc in commands:
            key = dict(actor=command["actor"], commandId=command["commandId"])
            for query in (dict(key, replay=False), dict(command, replay=False), dict(command, replay=True),
                          dict(key, replay=False, audit=True)):
                before = len(observations)
                payload = json.dumps(query)
                status, raw = request(port, "/timer-routed/command", payload, token)
                if not standby:
                    expect(len(observations) - before, 1)
                if available:
                    expect(status, 200)
                    expect(json.loads(raw), dict(receipt=receipt, decidedAtUtc=utc) if query.get("audit") else receipt)
                else:
                    expect((status, raw), (503, b"UNKNOWN"))
        expect(command_evidence(origin), source_rows)
        expect(command_evidence(destination), "" if standby else target_rows)

    expect(request(port, write_path, body("standby"), token), (503, b"UNKNOWN"))
    check_commands(available=False, standby=True)
    expect(business_rows(destination), "")
    expect(timers(destination), "")

    def verify_commands():
        nonlocal mode
        expect(command_evidence(destination), transferred)
        for mode in ("missing", "wrong"):
            check_commands(available=False)
        mode = "valid"
        check_commands(available=True)
        for command, _, _ in commands:
            for replay in (False, True):
                changed = dict(command, digest="c" * 64, replay=replay)
                before = len(observations)
                expect(request(port, "/timer-routed/command", json.dumps(changed), token), (409, b"ID_CONFLICT"))
                expect(len(observations) - before, 1)
        check_commands(available=True)

        # Keep the retirement proof and target decisions intact. Missing target audits
        # must not turn either fixed outcome into a miss or a fresh decision.
        destination("CREATE TABLE saved_timer_audits AS SELECT * FROM nd_management_audit;")
        try:
            removed = destination("DELETE FROM nd_management_audit RETURNING receipt_id;")
            expect(sorted(removed.splitlines()), sorted(receipt["receiptId"] for _, receipt, _ in commands))
            unaudited = "\n".join(row.rsplit("|", 2)[0] + "||" for row in transferred.splitlines())
            check_commands(available=False, target_rows=unaudited)
        finally:
            destination("INSERT INTO nd_management_audit SELECT * FROM saved_timer_audits; DROP TABLE saved_timer_audits;")
        check_commands(available=True)
        print("DC-31 routed timer PASS: digest conflict, missing audit UNKNOWN, original receipts and audit times restored")
        # Race original and changed requests after authority and audit recovery.
        # Both APPLIED and CONFLICT are durable decisions, not new commands.
        def replay(case):
            command, _, changed = case
            data = dict(command, replay=True)
            if changed:
                data["digest"] = "c" * 64
            return request(port, "/timer-routed/command", json.dumps(data), token)

        cases = [(cmd, receipt, changed) for cmd, receipt, _ in commands for changed in (False, True)] * 2
        with ThreadPoolExecutor(4) as pool:
            for (_, receipt, changed), (status, raw) in zip(cases, pool.map(replay, cases)):
                if changed:
                    expect((status, raw), (409, b"ID_CONFLICT"))
                else:
                    expect(status, 200)
                    expect(json.loads(raw), receipt)
        check_commands(available=True)
        print("DC-31/DC-40 timer replay PASS: concurrent retries retained both decisions and audit rows")
        # A valid stored digest is insufficient if a late write changed the drained audit.
        seal = origin("SELECT to_jsonb(f) FROM nd_timer_cutover f WHERE scope='transfer';")
        def shift_audit(sign):
            expect(origin(f"""
                UPDATE nd_management_audit a SET decided_at=a.decided_at {sign} interval '1 microsecond'
                FROM nd_management_command c WHERE a.receipt_id=c.receipt_id AND c.scope='transfer'
                  AND c.actor='timer-operator' AND c.command_id='applied' RETURNING c.command_id;
            """), "applied")

        shift_audit("+")
        mode = "damaged-snapshot"
        try:
            expect(origin("SELECT to_jsonb(f) FROM nd_timer_cutover f WHERE scope='transfer';"), seal)
            expect(request(proof_port, "/timer-routed/retirement", json.dumps(move), token), (404, b"NOT_FOUND"))
            command = commands[0][0]
            for query in (dict(actor=command["actor"], commandId=command["commandId"], audit=True, replay=False),
                          dict(command, replay=True)):
                expect(request(port, "/timer-routed/command", json.dumps(query), token), (503, b"UNKNOWN"))
            expect(request(port, write_path, body("late-audit"), token), (503, b"UNKNOWN"))
            expect(business_rows(destination), "")
            expect(command_evidence(destination), transferred)
        finally:
            shift_audit("-")
            mode = "valid"
        check_commands(available=True)
        print("Timer commands PASS: scoped audit preserved, proof required, both decisions replayed without decide")

    def after_activation():
        nonlocal process, port, mode
        original = f"{generation}|{source_due}|SCHEDULED"
        expect(timers(destination), original)

        def lookup(owner):
            return request(port, "/timer-routed/lookup", json.dumps(owner), token)

        def change_snapshot(expression):
            origin(f"""
                BEGIN;
                ALTER TABLE nd_timer_cutover DISABLE TRIGGER nd_timer_cutover_transition;
                UPDATE nd_timer_cutover SET snapshot={expression} WHERE scope='transfer' AND phase='RETIRED';
                ALTER TABLE nd_timer_cutover ENABLE TRIGGER nd_timer_cutover_transition;
                COMMIT;
            """)

        # Preserve the stored digest, plan and both receipt IDs; only the retired transfer changes.
        change_snapshot("snapshot || ' '")
        mode = "damaged-snapshot"
        try:
            expect(request(proof_port, "/timer-routed/retirement", json.dumps(move), token), (404, b"NOT_FOUND"))
            expect(lookup(earlier), (503, b"UNKNOWN"))
            expect(lookup(next_owner), (503, b"UNKNOWN"))
            expect(request(port, write_path, body("damaged-source"), token), (503, b"UNKNOWN"))
        finally:
            change_snapshot("left(snapshot,-1)")
            mode = "valid"
        expect(lookup(next_owner), (404, b"NOT_FOUND"))
        expect(json.loads(lookup(earlier)[1]), dict(timer=earlier, dueMs=int(source_due), state="SCHEDULED"))
        expect(business_rows(destination), "")

        # A delayed business trigger replaces only the activation ID after the nested JOIN.
        # The outer bridge must reject without polling the source under target locks.
        activation = destination("SELECT receipt_id FROM nd_timer_cutover WHERE scope='transfer';")
        destination("""
            CREATE SEQUENCE fixture_replaced_activation;
            CREATE FUNCTION fixture_replace_activation() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE saved nd_timer_cutover%ROWTYPE;
            BEGIN
                SELECT * INTO STRICT saved FROM nd_timer_cutover WHERE scope='transfer' AND phase='ACTIVE';
                TRUNCATE nd_timer_cutover;
                saved.receipt_id := gen_random_uuid();
                INSERT INTO nd_timer_cutover SELECT saved.*;
                PERFORM nextval('fixture_replaced_activation');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER fixture_replace_activation AFTER INSERT ON fixture_routed_timer_write
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_replace_activation();
        """)
        before = len(observations)
        expect(request(port, write_path, body("ambiguous"), token), (503, b"UNKNOWN"))
        expect(len(observations) - before, 1)
        expect(destination("SELECT last_value,is_called FROM fixture_replaced_activation;"), "1|t")
        expect(destination("SELECT receipt_id FROM nd_timer_cutover WHERE scope='transfer';"), activation)
        expect(business_rows(destination), "")
        expect(timers(destination), original)
        expect(lookup(next_owner), (404, b"NOT_FOUND"))
        destination("DROP TRIGGER fixture_replace_activation ON fixture_routed_timer_write; "
                    "DROP FUNCTION fixture_replace_activation();")
        for mode in ("missing", "wrong"):
            before = len(observations)
            expect(request(port, write_path, body(mode), token), (503, b"UNKNOWN"))
            expect(len(observations) - before, 1)
            expect(business_rows(destination), "")
            expect(timers(destination), original)
        mode = "valid"
        before = len(observations)
        expect(request(port, write_path, body("rollback", rollback=True), token), (409, b"ROLLED_BACK"))
        expect(len(observations) - before, 1)
        expect(business_rows(destination), "")
        expect(timers(destination), original)

        # Discard the HTTP response. The independent observer sees SQL business and
        # timer effects in one committed snapshot before killing the serving process.
        payload = body("ambiguous")
        before = len(observations)
        with socket.create_connection(("127.0.0.1", port), timeout=5) as conn:
            headers = (f"POST {write_path} HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {token}\r\n"
                       f"Content-Type: application/json\r\nContent-Length: {len(payload)}\r\nConnection: close\r\n\r\n")
            conn.sendall(headers.encode() + payload)
            wait_for(lambda: destination("""
                SET statement_timeout='5s';
                SELECT t.generation,b.due_ms,t.state FROM fixture_routed_timer_write b
                JOIN nd_timer t ON t.slot='future' AND t.incarnation=:'incarnation'
                  AND t.generation=:'generation' AND t.due_ms=b.due_ms
                WHERE b.write_key='ambiguous';
            """, incarnation=incarnation, generation=next_owner["generation"]),
                lambda result: result == f"{next_owner['generation']}|{due}|SCHEDULED",
                "timer and business transaction did not commit together")
            expect(len(observations) - before, 1)
            process.kill()
            process.wait(timeout=5)
        process, port = boot()
        before = len(observations)
        status, raw = request(port, "/timer-routed/lookup", json.dumps(next_owner), token)
        expect(status, 200)
        expect(json.loads(raw), dict(timer=next_owner, dueMs=due, state="SCHEDULED"))
        expect(len(observations) - before, 1)
        missing = dict(next_owner, generation=next_owner["generation"] + 1)
        destination("UPDATE nd_timer_owner SET generation=generation+1 WHERE scope='transfer' AND slot='future';")
        try:
            for key in (earlier, next_owner, missing):
                expect(lookup(key), (503, b"UNKNOWN"))
        finally:
            destination("UPDATE nd_timer_owner SET generation=generation-1 WHERE scope='transfer' AND slot='future';")
        expect(lookup(next_owner), (200, raw))
        expect(lookup(missing), (404, b"NOT_FOUND"))
        expect(json.loads(lookup(earlier)[1]), dict(timer=earlier, dueMs=int(source_due), state="CANCELLED"))
        print("DC-42/DC-54 PASS: damaged proof and deferred activation replacement fenced; original keys recovered")
        before = len(observations)
        expect(request(port, write_path, body("stale"), token), (409, b"STALE_OWNER"))
        expect(len(observations) - before, 1)
        expect(business_rows(destination), f"ambiguous|{due}")
        expect(business_rows(origin), "")
        expect(timers(origin), original)
        expect(timers(destination), f"{generation}|{source_due}|CANCELLED\n{next_owner['generation']}|{due}|SCHEDULED")
        print("DC-54 routed timer bridge PASS: one proof per transaction, target-only atomic write, exact key after lost reply")

    return verify_commands, after_activation


def prepare_with_host_limits(origin, step):
    # expectNoUpgrade checks the host defaults on a new native connection.
    try:
        origin("ALTER DATABASE :\"DBNAME\" SET lock_timeout='150ms'; ALTER DATABASE :\"DBNAME\" SET statement_timeout='900ms';")
        step("prepare")
    finally:
        origin("ALTER DATABASE :\"DBNAME\" RESET lock_timeout; ALTER DATABASE :\"DBNAME\" RESET statement_timeout;")


def reject_drift(sql, step, stage, event, body, table="nd_timer_cutover", *, deferred=False):
    def state():
        return tuple(sql(f"SELECT to_jsonb(t) FROM {name} t ORDER BY 1;")
                     for name in ("nd_timer_owner", "nd_timer", "nd_timer_cutover",
                                  "nd_management_command", "nd_management_audit"))

    original = state()
    kind = "CONSTRAINT TRIGGER" if deferred else "TRIGGER"
    timing = "DEFERRABLE INITIALLY DEFERRED" if deferred else ""
    sql(f"""
        CREATE FUNCTION drift_timer() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN {body}; RETURN NEW; END $$;
        CREATE {kind} drift_timer {event} ON {table} {timing} FOR EACH ROW EXECUTE FUNCTION drift_timer();
    """)
    try:
        step("reject-" + stage)
        expect(state(), original)
    finally:
        sql(f"DROP TRIGGER drift_timer ON {table}; DROP FUNCTION drift_timer();")


def reject_late_quarantine(sql, step, stage):
    sql("CREATE SEQUENCE fixture_timer_quarantine_seen;")
    reject_drift(sql, step, stage, "AFTER UPDATE" if stage == "activate" else "AFTER INSERT",
                 "CREATE TABLE public.nd_timer_restore_quarantine(id integer); "
                 "PERFORM nextval('fixture_timer_quarantine_seen')", deferred=True)
    expect(sql("SELECT last_value,is_called FROM fixture_timer_quarantine_seen;"), "1|t")
    expect(sql("SELECT to_regclass('public.nd_timer_restore_quarantine') IS NULL;"), "t")
    sql("DROP SEQUENCE fixture_timer_quarantine_seen;")


def run(binary):
    with database("control") as (source, origin), database("control") as (target, destination), ExitStack() as http:
        env = dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target, DC03_TIMER_COMMANDS="1")
        entry = [binary, "--verify-timer-migration"]

        def step(stage, timeout=20):
            subprocess.run(entry, env=dict(env, DC03_TIMER_STEP=stage), check=True, timeout=timeout)

        step("caught-owner-input")
        reject_drift(origin, step, "checkpoint-owner", "AFTER UPDATE",
                     "UPDATE nd_timer_owner SET generation=generation+1 WHERE scope=NEW.scope AND slot=NEW.slot",
                     "nd_timer", deferred=True)
        reject_drift(origin, step, "checkpoint-timer", "AFTER UPDATE",
                     "IF OLD.state='LEASED' THEN UPDATE nd_timer SET due_ms=due_ms+1 "
                     "WHERE scope=NEW.scope AND slot=NEW.slot; END IF", "nd_timer", deferred=True)
        expect(origin("""
            SELECT (SELECT count(*) FROM fixture_timer_effect),
                   (SELECT count(*) FROM nd_timer_owner), (SELECT count(*) FROM nd_timer);
        """), "0|0|0")
        print("DC-42/54 PASS: caught direct owner validation in nested JOIN rolled back business and timer writes")
        reject_drift(destination, step, "reserve", "BEFORE INSERT", "NEW.plan := 'other'")
        reject_drift(destination, step, "reserve", "AFTER INSERT", EXTRA_DECISION, deferred=True)
        reject_late_quarantine(destination, step, "reserve")
        prepare_with_host_limits(origin, step)
        # Pin the AD half of the era collision before the source seals its snapshot.
        expect(origin("""
            UPDATE nd_management_audit a SET decided_at=TIMESTAMPTZ '2025-01-02 03:04:05.123456+00'
            FROM nd_management_command c WHERE a.receipt_id=c.receipt_id
                AND c.scope='transfer' AND c.command_id='applied' RETURNING c.command_id;
        """), "applied")
        alter_pending = "UPDATE nd_timer SET due_ms=due_ms+1 WHERE slot='pending'"
        reject_drift(origin, step, "freeze", "BEFORE UPDATE", "RETURN NULL", "nd_timer")
        reject_drift(origin, step, "freeze", "BEFORE INSERT", "NEW.receipt_id := gen_random_uuid()")
        reject_drift(origin, step, "freeze", "AFTER INSERT", alter_pending)
        reject_drift(origin, step, "freeze", "AFTER INSERT", alter_pending, deferred=True)
        reject_late_quarantine(origin, step, "freeze")
        old = origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='pending';")
        draining = origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='draining';")
        env.update(DC03_TIMER_OLD=old,
                   DC03_TIMER_WRITE_KEY=origin("SELECT incarnation FROM nd_timer_owner WHERE slot='receipt-key';"))
        timer_lock = "hashtextextended('transfer',72669234)"
        with _hold_fixture_lock(origin, "SELECT pg_backend_pid() FROM "
                                f"pg_advisory_xact_lock({timer_lock});", "timer exclusive"):
            # Apply the shorter caller budget to every connection in the disposable source pool.
            origin("ALTER DATABASE :\"DBNAME\" SET lock_timeout='150ms';")
            try:
                step("blocked-local-schedule", timeout=4)
            finally:
                origin("ALTER DATABASE :\"DBNAME\" RESET lock_timeout;")
            step("blocked-default-schedule", timeout=12)
            expect(origin("SELECT generation,due_ms FROM nd_timer WHERE slot='receipt-key';"),
                   "1|9223372036854775807")
        with _hold_fixture_lock(origin, "SELECT pg_backend_pid() FROM "
                                f"pg_advisory_xact_lock_shared({timer_lock});", "timer shared"):
            step("blocked-freeze", timeout=12)
            expect(origin("SELECT count(*) FROM nd_timer_cutover;"), "0")
            expect(origin("SELECT incarnation,generation,token,version FROM nd_timer WHERE slot='pending';"), old)
        with ExitStack() as workers:
            with hold_table(origin, "timer_fire_gate") as reached:
                firing = workers.enter_context(subprocess.Popen(entry, env=dict(env, DC03_TIMER_STEP="fire",
                                                                               DC03_TIMER_OLD=draining)))
                reached(1)
                moving = workers.enter_context(subprocess.Popen(entry, env=dict(env, DC03_TIMER_STEP="freeze")))
                reached(2)
                expect(origin("SELECT count(*) FROM nd_timer_cutover;"), "0")
            expect(firing.wait(timeout=10), 0)
            expect(moving.wait(timeout=10), 0)
        expect(origin("SELECT phase FROM nd_timer_cutover;"), "RETIRED")
        expect(origin("SELECT slot,state FROM nd_timer ORDER BY slot;"),
               "draining|FIRED\nfinished|FIRED\nfuture|SCHEDULED\npending|SCHEDULED\nreceipt-key|SCHEDULED")
        # No restore lock or quarantine marker: the only discrepancy is the drained timer.
        seal = origin("SELECT to_jsonb(f) FROM nd_timer_cutover f WHERE scope='transfer';")
        expect(origin(alter_pending + " RETURNING slot;"), "pending")
        try:
            step("restore-source", timeout=5)
            expect(origin("SELECT to_jsonb(f) FROM nd_timer_cutover f WHERE scope='transfer';"), seal)
            expect(destination("SELECT phase FROM nd_timer_cutover;"), "STANDBY")
            expect(command_evidence(destination), "")
        finally:
            expect(origin("UPDATE nd_timer SET due_ms=due_ms-1 WHERE slot='pending' RETURNING slot;"), "pending")
        step("standby")
        verify_commands, verify_routed = routed_timer_bridge(http, entry, env, origin, destination)
        destination("""
            CREATE FUNCTION hold_cutover() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM 1 FROM timer_fire_gate WHERE id=1 FOR UPDATE; RETURN NEW; END $$;
            CREATE TRIGGER delay_cutover BEFORE UPDATE ON nd_timer_cutover FOR EACH ROW EXECUTE FUNCTION hold_cutover();
        """)
        with hold_table(destination, "timer_fire_gate") as reached:
            proc = subprocess.Popen(entry, env=dict(env, DC03_TIMER_STEP="activate"))
            try:
                reached(1)
                expect(destination("SELECT count(*) FROM nd_timer;"), "0")
                expect(command_evidence(destination), "")
                expect(destination("SELECT phase FROM nd_timer_cutover;"), "STANDBY")
            finally:
                proc.kill()
                proc.wait(timeout=5)
        expect(destination("SELECT count(*) FROM nd_timer;"), "0")
        destination("DROP TRIGGER delay_cutover ON nd_timer_cutover;")
        expect(command_evidence(destination), "")
        reject_drift(destination, step, "activate", "BEFORE UPDATE", "NEW.source_receipt_id := gen_random_uuid()")
        reject_drift(destination, step, "activate", "BEFORE UPDATE", "NEW.receipt_id := gen_random_uuid()")
        reject_drift(destination, step, "activate", "AFTER UPDATE", alter_pending)
        reject_drift(destination, step, "activate", "AFTER UPDATE", EXTRA_DECISION)
        reject_drift(destination, step, "activate", "AFTER UPDATE", EXTRA_DECISION, deferred=True)
        reject_drift(destination, step, "activate", "AFTER UPDATE", alter_pending, deferred=True)
        reject_drift(destination, step, "activate", "AFTER UPDATE",
                     "UPDATE nd_timer SET due_ms=-1 WHERE scope=NEW.scope AND slot='pending'", deferred=True)
        for change in ("outcome='CONFLICT'", "decided_at=TIMESTAMPTZ '2025-01-02 03:04:05.123456+00 BC'"):
            reject_drift(destination, step, "activate", "AFTER UPDATE", f"""
                UPDATE nd_management_audit a SET {change} FROM nd_management_command c
                WHERE a.receipt_id=c.receipt_id AND c.scope=NEW.scope AND c.command_id='applied'
            """, deferred=True)
        reject_drift(destination, step, "activate", "AFTER UPDATE",
                     "UPDATE nd_timer_owner SET generation=generation+1 WHERE scope=NEW.scope AND slot='pending'",
                     deferred=True)
        reject_late_quarantine(destination, step, "activate")
        print("Timer cutover rollback PASS: reservation, lease release, history and receipt drift rejected")
        with ExitStack() as controllers:
            with hold_table(origin, "timer_fire_gate") as reached:
                delayed = [controllers.enter_context(subprocess.Popen(entry, env=dict(env, DC03_TIMER_STEP=stage)))
                           for stage in ("late-matching", "late-retirement", "late-digest")]
                reached(len(delayed))
                subprocess.run(entry, env=dict(env, DC03_TIMER_STEP="activate"), stdout=subprocess.DEVNULL,
                               check=True, timeout=20)
            for controller in delayed:
                expect(controller.wait(timeout=10), 0)
        print("DC-47 timer controller race PASS: only matching in-flight evidence recovered the winning receipt")
        receipt = destination("SELECT receipt_id FROM nd_timer_cutover WHERE phase='ACTIVE';")
        expect(destination("SELECT source_receipt_id FROM nd_timer_cutover;"),
               origin("SELECT receipt_id FROM nd_timer_cutover;"))
        env.update(DC03_TIMER_RECEIPT=receipt)
        verify_commands()
        with _hold_fixture_lock(origin, RESTORE_LOCK, "timer restore preparation on source"):
            step("restore-source", timeout=5)
        with _hold_fixture_lock(destination, RESTORE_LOCK, "timer restore preparation on target"):
            step("restore-target", timeout=5)
        restore_timer_archive(entry, env, source, "source")
        restore_timer_archive(entry, env, target, "target")
        print("DC-21 timer backup PASS: both copied proofs fenced, pending timer unchanged, original target still authoritative")
        with _hold_fixture_lock(destination, "SELECT pg_backend_pid() FROM "
                                f"pg_advisory_xact_lock({timer_lock});", "timer exclusive"):
            step("busy", timeout=5)
        step("write-without-ack")
        reject_drift(destination, step, "claim-owner-drift", "AFTER UPDATE",
                     "UPDATE nd_timer_owner SET generation=generation+1 WHERE scope=NEW.scope AND slot=NEW.slot",
                     "nd_timer", deferred=True)
        step("verify")
        expect(destination("SELECT slot,outcome FROM fixture_timer_effect;"), "pending|FIRED")
        expect(destination("SELECT count(*) FROM nd_timer WHERE state='FIRED' AND slot<>'cycle';"), "3")
        expect(destination("SELECT generation,state FROM nd_timer WHERE slot='cycle' ORDER BY generation;"),
               "1|FIRED\n2|SCHEDULED")
        expect(origin("SELECT count(*) FROM nd_timer WHERE slot='cycle';"), "0")
        expect(origin("SELECT slot,outcome FROM fixture_timer_effect;"), "draining|FIRED")
        expect(origin("SELECT generation,state FROM nd_timer WHERE slot='receipt-key';"), "1|SCHEDULED")
        expect(destination("SELECT generation,state FROM nd_timer WHERE slot='receipt-key' ORDER BY generation;"),
               "1|CANCELLED\n2|CANCELLED")
        destination("""
            CREATE FUNCTION skip_fair_claim() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RETURN NULL; END $$;
            CREATE TRIGGER skip_fair_claim BEFORE UPDATE ON nd_timer FOR EACH ROW
                WHEN (NEW.slot='fair-a' AND NEW.state='LEASED') EXECUTE FUNCTION skip_fair_claim();
        """)
        step("claim-fair")
        expect(origin("SELECT count(*) FROM nd_timer WHERE slot LIKE 'fair-%';"), "0")
        expect(destination("SELECT slot,outcome FROM fixture_timer_effect WHERE slot LIKE 'fair-%' ORDER BY slot;"),
               "fair-a|FIRED\nfair-b|FIRED")
        print("DC-18 timer authority PASS: fresh proofs, pinned slot isolated, both target effects once")
        verify_routed()
        before = command_evidence(destination)

        def unchanged_command():
            expect(command_evidence(destination), before)
            expect(destination("SELECT count(*) FROM nd_timer_owner WHERE slot='command-after-move';"), "0")
            expect(destination("SELECT count(*) FROM nd_timer WHERE slot='command-after-move';"), "0")

        owner_filter = "FROM nd_timer_owner WHERE scope='transfer' AND slot='receipt-key'"
        expect(destination(f"SELECT count(*) {owner_filter};"), "1")
        with _hold_fixture_lock(destination, f"SELECT pg_backend_pid() {owner_filter} FOR UPDATE;", "command owner"):
            try:
                destination('ALTER DATABASE :"DBNAME" SET lock_timeout=\'150ms\'; '
                            'ALTER DATABASE :"DBNAME" SET statement_timeout=\'900ms\';')
                step("command-blocked", timeout=4)
                unchanged_command()
            finally:
                destination('ALTER DATABASE :"DBNAME" RESET lock_timeout; ALTER DATABASE :"DBNAME" RESET statement_timeout;')
        step("command-rollback")
        unchanged_command()
        reject_drift(destination, step, "audit", "BEFORE INSERT", "NEW.decided_at := 'infinity'",
                     "nd_management_audit")
        unchanged_command()
        for mutation in ("UPDATE nd_timer SET due_ms=0", "UPDATE nd_timer_owner SET generation=generation+1"):
            reject_drift(destination, step, "command", "AFTER INSERT",
                         mutation + " WHERE scope='transfer' AND slot='command-after-move'",
                         "nd_management_audit", deferred=True)
            unchanged_command()
        step("command-without-ack")
        history = command_evidence(destination)
        step("command-after-restart")
        expect(command_evidence(destination), history)
        for sql, expected in ((origin, ""), (destination, "APPLIED|APPLIED|1|SCHEDULED")):
            expect(sql("""
                SELECT c.outcome,a.outcome,t.generation,t.state FROM nd_management_command c
                JOIN nd_management_audit a USING(receipt_id) JOIN nd_timer t ON t.scope=c.scope
                WHERE c.scope='transfer' AND c.actor='timer-operator' AND c.command_id='new'
                  AND t.slot='command-after-move';
            """), expected)
        print("DC-42/54 timer JOIN PASS: firing slot fenced, caught command failure rolled back, same key replayed")
        print("Timer cutover PASS: interrupted import rolls back, same plan and owner resume, stale token and duplicate effect rejected")
        print("Timer authority PASS: original generation lookup after lost ack; no fallback on absent, mismatched, or busy authority;"
              " target-only writes; bounded schedule/freeze, tighter host limits preserved, and no lock upgrade")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

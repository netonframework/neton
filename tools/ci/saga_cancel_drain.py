"""Saga cancellation, authoritative timer recovery and post-deadline RESULT handoff over real Neton HTTP."""
import argparse
import json
import os
import secrets
import socket
import subprocess
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start


def run(binary, mode):
    with ExitStack() as stack:
        auth, operator = (secrets.token_hex(32) for _ in range(2))
        stores = {role: stack.enter_context(database(role)) for role in ("stock", "payment", "coordinator")}
        ledger = stores["coordinator"][1]
        saga = uuid.uuid4().hex
        expiry = int(time.time()) + 3600
        blocked, proceed = threading.Event(), threading.Event()
        stack.callback(proceed.set)
        observed = []
        _, stock_port = start(stack, binary, "stock", stores["stock"][0], auth)
        _, payment_port = start(stack, binary, "payment", stores["payment"][0], auth)

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                if self.headers.get("Authorization") != "Bearer " + auth:
                    self.send_error(401)
                    return
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                action = json.loads(raw)["action"]
                observed.append((self.path, action))
                delay_reserve = mode == "cancel" and self.path == "/saga/receive" and action == "reserve"
                delay_release = mode == "drain" and self.path == "/saga/receive" and action == "release"
                if delay_reserve:
                    blocked.set()
                    if not proceed.wait(10):
                        self.send_error(504)
                        return
                status, result = request(stock_port, self.path, raw, auth)
                if mode == "cancel" and self.path == "/saga/outcome" and status == 200 and observed.count((self.path, action)) == 2:
                    bad = json.loads(result)
                    bad["receipt"]["identity"]["invocationId"] = "an unrelated operation"
                    result = json.dumps(bad).encode()
                if delay_release:
                    blocked.set()
                    if not proceed.wait(10):
                        self.send_error(504)
                        return
                if delay_reserve:
                    expect(status, 200)
                    self.close_connection = True
                    self.connection.shutdown(socket.SHUT_RDWR)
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
        urls = {"stock": f"http://127.0.0.1:{relay.server_port}", "payment": f"http://127.0.0.1:{payment_port}"}

        def coordinator(uri=None, control=None):
            return start(stack, binary, "coordinator", uri or stores["coordinator"][0], auth, operator=operator,
                         saga_urls=urls, control=control or {"RESOURCE": "source"}, renew=True,
                         attempts=1 if mode == "drain" else 8)

        proc, port = coordinator()

        def call(op, body="", credential=auth, at=None):
            return request(at or port, f"/saga/{op}", body, credential)

        def state(sql=ledger):
            return sql("SELECT state,version,cancel_requested FROM saga_state WHERE id=:'id';", id=saga)

        def stock():
            return stores["stock"][1]("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga)

        def result(role, action):
            return stores[role][1]("SELECT wire FROM saga_queue WHERE message_id=:'key';",
                                   key=f"{saga}:{action}:result").encode()

        if mode == "cancel":
            expect(call("begin", f"{saga}:{expiry}"), (200, b"READY"))
            with ThreadPoolExecutor(max_workers=1) as pool:
                pending = pool.submit(call, "dispatch", f"{saga}:reserve:command")
                expect(blocked.wait(5), True)
                try:
                    cancel = f"{saga}|cancel-01|0|client requested cancellation"
                    expect(call("cancel", cancel), (403, b"FORBIDDEN"))
                    expect(ledger("SELECT attempted FROM saga_queue WHERE message_id=:'key';", key=f"{saga}:reserve:command"),
                           "t")
                    # The root lock is deliberately held too. Returning TIMER_PAUSED before
                    # either lock is released proves the command did not wait for the Saga row.
                    timer_and_saga = f"""
                        DO $$ BEGIN
                            PERFORM pg_advisory_xact_lock(hashtextextended('checkout-reconcile',72669234));
                        END $$;
                        SELECT pg_backend_pid() FROM saga_state WHERE id='{uuid.UUID(saga).hex}' FOR UPDATE;
                    """
                    before = state()
                    expect(before, "RESERVING|0|f")
                    with _hold_fixture_lock(ledger, timer_and_saga, "Checkout timer gate and Saga root"):
                        expect(call("cancel", cancel, operator), (503, b"TIMER_PAUSED"))
                        expect(call("cancel-status", cancel, operator), (404, b"UNKNOWN"))
                        expect(state(), before)
                        for table in ("nd_management_command", "nd_management_audit", "saga_cancel_receipt",
                                      "nd_timer_owner", "nd_timer"):
                            expect(ledger(f"SELECT count(*) FROM {table};"), "0")
                    raw = cancel.encode()
                    with socket.create_connection(("127.0.0.1", port), timeout=5) as conn:
                        head = (f"POST /saga/cancel HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {operator}\r\n"
                                f"Content-Length: {len(raw)}\r\nConnection: close\r\n\r\n").encode()
                        conn.sendall(head + raw)
                        until = time.monotonic() + 5
                        while not (committed := ledger("""
                            SELECT receipt_id::text FROM nd_management_command WHERE command_id='cancel-01' AND outcome='APPLIED';
                        """)):
                            assert time.monotonic() < until, "cancellation did not commit before the reply was abandoned"
                            time.sleep(.025)
                    with _hold_fixture_lock(ledger, timer_and_saga, "Checkout timer gate and Saga root on replay"):
                        status, receipt = call("cancel", cancel, operator)
                        expect(status, 200)
                        expect(json.loads(receipt), {"receiptId": committed, "decision": "APPLIED"})
                        expect(call("cancel-status", cancel, operator), (200, receipt))
                        expect(call("cancel", cancel, auth), (403, b"FORBIDDEN"))
                        expect(call("cancel", cancel + " changed", operator), (409, b"ID_CONFLICT"))
                    expect(ledger("""
                        SELECT c.digest=encode(sha256(convert_to(:'input','UTF8')),'hex'),count(a.*)
                        FROM nd_management_command c JOIN nd_management_audit a USING(receipt_id)
                        WHERE c.command_id='cancel-01' GROUP BY c.digest;
                    """, input=f"cancel:v1:{saga}:0:client requested cancellation"), "t|1")
                    expect(ledger("SELECT count(*) FROM saga_cancel_receipt WHERE saga_id=:'id';", id=saga), "1")
                    expect(ledger("""
                        SELECT o.generation,t.generation,t.due_ms,t.state
                        FROM nd_timer_owner o JOIN nd_timer t USING (scope,slot,incarnation)
                        WHERE o.scope='checkout-reconcile' AND o.slot=:'slot';
                    """, slot=f"{saga}:reserve"), "1|1|0|SCHEDULED")
                    expect(call("cancel", cancel, operator), (200, receipt))
                    expect(call("cancel", cancel + " changed", operator), (409, b"ID_CONFLICT"))
                    expect(state(), "RESERVING|1|t")
                    expect(call("dispatch", f"{saga}:reserve:command"), (200, b"RECONCILE_ONLY"))
                    expect(call("reconcile", "", operator), (200, b"UNKNOWN"))
                    expect(ledger("SELECT state FROM nd_timer;"), "FIRED")
                    expect(ledger("SELECT count(*) FROM saga_probe;"), "1")
                    expect(stock(), "")
                finally:
                    proceed.set()
                expect(pending.result(), (200, b"UNKNOWN"))
            expect(stock(), "t|0")
            proc.kill()
            proc.wait(timeout=5)
            _, port = coordinator()
            expect(call("cancel-status", cancel, operator), (200, receipt))
            ledger("UPDATE saga_probe SET next_query=clock_timestamp();")
            expect(call("reconcile", "", operator), (200, b"UNKNOWN"))
            expect(state(), "RESERVING|1|t")
            ledger("UPDATE saga_probe SET next_query=clock_timestamp();")
            expect(call("reconcile", "", operator), (200, b"RECONCILED"))
            expect(state(), "COMPENSATING|2|t")
            expect(call("reconcile", "", operator), (200, b"IDLE"))
            expect(call("receive", result("stock", "reserve"))[0], 200)
            expect(call("dispatch", f"{saga}:release:command"), (200, b"HANDED_OFF"))
            expect(call("receive", result("stock", "release"))[0], 200)
            expect(state(), "COMPENSATED|3|t")
            expect(stock(), "f|1")
            expect(observed.count(("/saga/receive", "reserve")), 1)
            expect(observed.count(("/saga/outcome", "reserve")), 3)
            expect(stores["payment"][1]("SELECT count(*) FROM payment_decision;"), "0")
            expect(ledger("SELECT count(*) FROM nd_management_audit;"), "1")
            new_id = uuid.uuid4().hex
            expect(call("begin", f"{new_id}:{expiry}"), (200, b"READY"))
            expect(call("cancel", f"{new_id}|new-cancel|0|no I/O issued", operator)[0], 200)
            expect(call("dispatch", f"{new_id}:reserve:command"), (200, b"RECONCILE_ONLY"))
            expect(ledger("SELECT state FROM saga_state WHERE id=:'id';", id=new_id), "CANCELLED")
            print("DC-54 Checkout cancel gate PASS: fresh command paused before root lock; original key resumed once and replay bypassed timer gate")
            print("Saga cancel/timer PASS: 404 stays unknown, timer recovers by original query after restart, one compensation and no charge")
            return

        start_key = "checkout-drained-" + saga
        stable_start = f"{start_key}|1|{expiry}"
        status, start_receipt = call("start", stable_start)
        expect(status, 200)
        saga = json.loads(start_receipt)["sagaId"]
        expect(call("start-status", start_key), (200, start_receipt))
        expect(call("dispatch", f"{saga}:reserve:command"), (200, b"HANDED_OFF"))
        expect(call("receive", result("stock", "reserve"))[0], 200)
        expect(call("dispatch", f"{saga}:charge:command"), (200, b"HANDED_OFF"))
        cancellation = f"{saga}|drain-timer|1|cancel known charge outcome"
        status, cancel_receipt = call("cancel", cancellation, operator)
        expect(status, 200)
        expect(json.loads(cancel_receipt)["decision"], "APPLIED")
        conflicting_cancel = f"{saga}|stale-cancel|1|stale cancellation"
        status, conflict_receipt = call("cancel", conflicting_cancel, operator)
        expect(status, 409)
        expect(json.loads(conflict_receipt)["decision"], "CONFLICT")
        unrelated_saga = uuid.uuid4().hex
        expect(call("begin", f"{unrelated_saga}:{expiry}"), (200, b"READY"))
        unrelated_cancel = f"{unrelated_saga}|unrelated-cancel|9|stale cancellation elsewhere"
        expect(call("cancel", unrelated_cancel, operator)[0], 409)
        expect(ledger("SELECT count(*) FROM nd_management_audit;"), "3")
        expect(call("reconcile", "", operator), (200, b"RECONCILED"))
        expect(ledger("SELECT state FROM nd_timer;"), "FIRED")
        expect(state(), "COMPENSATING|3|t")
        plan = f"{saga}|plan-001|target"
        with ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(call, "dispatch", f"{saga}:release:command")
            expect(blocked.wait(5), True)
            try:
                expect(call("retire", plan, operator), (409, b"CONFLICT"))
                expect(ledger("SELECT phase FROM ns_saga_snapshot WHERE saga_id=:'id';", id=saga), "DRAINING")
                during_drain = f"{saga}|after-drain|3|new cancellation during drain"
                expect(call("cancel", during_drain, operator), (409, b"ID_CONFLICT"))
                expect(call("cancel-status", during_drain, operator), (404, b"UNKNOWN"))
                expect(call("cancel", cancellation, operator), (200, cancel_receipt))
                expect(ledger("SELECT count(*) FROM nd_management_audit;"), "3")
                ledger("UPDATE ns_saga_snapshot SET deadline=clock_timestamp()-interval '1 second' WHERE saga_id=:'id' AND phase='DRAINING';",
                       id=saga)
                late = result("stock", "release")
                status, ack = call("receive", late)
                expect(status, 200)
                expect(call("receive", late), (200, ack))
                expect(state(), "COMPENSATING|3|t")
                expect(ledger("SELECT consumed FROM saga_late_result;"), "f")
            finally:
                proceed.set()
            expect(pending.result(), (200, b"FENCED"))
        proc.kill()
        proc.wait(timeout=5)
        _, port = coordinator()
        expect(call("retire", plan, operator)[0], 200)
        expect(call("cancel-status", cancellation, operator), (200, cancel_receipt))
        late_cancel = f"{saga}|after-retirement|5|late cancellation"
        expect(call("cancel", late_cancel, operator), (409, b"ID_CONFLICT"))
        expect(call("cancel-status", late_cancel, operator), (404, b"UNKNOWN"))
        expect(call("receive", late), (409, b"ID_CONFLICT"))
        target_uri, target_sql = stack.enter_context(database("coordinator"))
        target_control = {"RESOURCE": "target", "SOURCE": "source", "SOURCE_URL": f"http://127.0.0.1:{port}"}
        target_proc, target = coordinator(target_uri, target_control)
        expect(call("cancel", cancellation, operator, target), (409, b"ID_CONFLICT"))
        expect(call("cancel-status", cancellation, operator, target), (404, b"UNKNOWN"))
        # The sequence survives rollback and proves the deferred mutation actually ran.
        target_sql("CREATE SEQUENCE activation_fault;")
        for ordinal, mutation in enumerate((
            "UPDATE ns_saga_snapshot SET activation_id=gen_random_uuid()",
            "DELETE FROM ns_saga_compensation_member",
            "UPDATE ns_compensation SET max_attempts=max_attempts+1",
            "DELETE FROM saga_cancel_receipt",
            "UPDATE saga_late_result SET consumed=false",
            "UPDATE saga_state SET version=version+1",
            "DELETE FROM nd_timer",
            "DELETE FROM saga_queue",
        ), 1):
            target_sql(f"""
                CREATE FUNCTION corrupt_activation() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    {mutation};
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing activation row'; END IF;
                    PERFORM nextval('activation_fault');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER corrupt_activation AFTER INSERT ON ns_saga_snapshot
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION corrupt_activation();
            """)
            try:
                expect(call("activate", f"{saga}|plan-001", operator, target)[0], 500)
                expect(target_sql("SELECT last_value FROM activation_fault WHERE is_called;"), str(ordinal))
                for table in ("ns_saga_snapshot", "ns_saga_compensation_member", "ns_compensation",
                              "saga_state", "saga_cancel_receipt", "nd_management_command", "nd_management_audit",
                              "saga_queue", "saga_late_result", "ns_saga_start", "nd_timer", "nd_dc03_inbox"):
                    expect(target_sql(f"SELECT count(*) FROM {table};"), "0")
                expect(call("cancel-status", cancellation, operator), (200, cancel_receipt))
            finally:
                target_sql("DROP TRIGGER corrupt_activation ON ns_saga_snapshot; DROP FUNCTION corrupt_activation();")
        print("Whole Saga deferred activation PASS: receipt, members, checkpoint, audit and late RESULT rollback")
        status, activation = call("activate", f"{saga}|plan-001", operator, target)
        expect(status, 200)
        expect(call("activate", f"{saga}|plan-001", operator, target), (200, activation))
        expect(target_sql("SELECT activation_id::text FROM ns_saga_snapshot WHERE phase='ACTIVE';"), activation.decode())
        expect(call("start-status", start_key, auth, target), (200, start_receipt))
        expect(call("start", stable_start, auth, target), (200, start_receipt))
        expect(call("start", f"{start_key}|1|{expiry + 1}", auth, target), (409, b"ID_CONFLICT"))
        expect(call("cancel-status", cancellation, auth, target), (403, b"FORBIDDEN"))
        expect(call("cancel-status", cancellation, operator, target), (200, cancel_receipt))
        expect(call("cancel", cancellation, operator, target), (200, cancel_receipt))
        expect(call("cancel", cancellation + " changed", operator, target), (409, b"ID_CONFLICT"))
        expect(call("cancel-status", conflicting_cancel, operator, target), (409, conflict_receipt))
        expect(call("cancel", conflicting_cancel, operator, target), (409, conflict_receipt))
        expect(call("cancel-status", unrelated_cancel, operator, target), (404, b"UNKNOWN"))
        history = """
            SELECT jsonb_agg(jsonb_build_array(to_jsonb(c),to_jsonb(a),b.saga_id) ORDER BY c.command_id)
            FROM saga_cancel_receipt b JOIN nd_management_command c USING(receipt_id)
            JOIN nd_management_audit a USING(receipt_id) WHERE b.saga_id=:'id';
        """
        expect(target_sql(history, id=saga), ledger(history, id=saga))
        expect(target_sql("SELECT count(*) FROM nd_management_audit;"), "2")
        expect(state(target_sql), "COMPENSATED|5|t")
        expect(target_sql("SELECT consumed FROM saga_late_result;"), "t")
        expect(target_sql("SELECT state,generation,max_attempts FROM ns_compensation;"), "NEEDS_ATTENTION|1|1")
        expect(target_sql("SELECT event,reason FROM ns_compensation_audit;"), "NEEDS_ATTENTION|LEASE_EXPIRED")
        for table in ("ns_saga_start", "ns_compensation_audit",
                      "nd_timer_owner", "nd_timer", "nd_dc03_inbox"):
            rows = f"SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)) FROM {table} t;"
            expect(target_sql(rows), ledger(rows))
        membership = "SELECT command_id FROM ns_saga_compensation_member WHERE saga_id=:'id';"
        expect(target_sql(membership, id=saga), ledger(membership, id=saga))
        expect(ledger(membership, id=unrelated_saga), f"{unrelated_saga}:release:command")
        expect(target_sql(membership, id=unrelated_saga), "")
        checkout_queue = """
            SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t))
            FROM saga_queue t WHERE message_id LIKE :'id'||':%';
        """
        expect(target_sql(checkout_queue, id=saga), ledger(checkout_queue, id=saga))
        expect(call("receive", late, auth, target), (200, ack))
        expect(call("dispatch", f"{saga}:release:command", auth, target), (200, b"RESULT_RECORDED"))
        retired = "SELECT retired FROM ns_compensation WHERE id=:'id'||':release:command';"
        expect(ledger(retired, id=saga), "t")
        expect(ledger(retired, id=unrelated_saga), "f")
        expect(state(), "NEEDS_ATTENTION|4|t")
        expect(stock(), "f|1")
        expect(observed.count(("/saga/receive", "release")), 1)
        target_proc.kill()
        target_proc.wait(timeout=5)
        _, target = coordinator(target_uri, target_control)
        expect(call("activate", f"{saga}|plan-001", operator, target), (200, activation))
        expect(call("cancel-status", cancellation, operator, target), (200, cancel_receipt))
        expect(call("cancel-status", conflicting_cancel, operator, target), (409, conflict_receipt))
        expect(target_sql(history, id=saga), ledger(history, id=saga))
        print("Whole Saga PASS: stable start, timer, receipts and audit preserved; target consumes late result once")


def verify_compensation_restore(binary):
    scripts = ROOT / "neton-saga/sql/postgresql/backup"
    prepare = scripts / "prepare_compensation_restore.sql"
    quarantine = scripts / "quarantine_restored_compensation.sql"
    marker = "public.ns_compensation_restore_quarantine"
    tables = ("ns_compensation", "ns_compensation_audit", "ns_compensation_recovery",
              "ns_compensation_drain", "ns_compensation_handoff", "ns_saga_snapshot",
              "ns_saga_compensation_member")
    inventory = "SELECT " + ",".join(
        f"(SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)) FROM public.{table} t)"
        for table in (*tables, "saga_state", "saga_queue")
    ) + ";"

    def verify(binary_mode, source, target):
        result = subprocess.run([binary, binary_mode], check=True, timeout=30, stdout=subprocess.PIPE, text=True,
                                env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))
        print(result.stdout, end="")
        return result.stdout.splitlines()

    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        source = stack.enter_context(database("coordinator"))
        target = stack.enter_context(database("coordinator"))
        verify("--verify-saga-members", source[0], target[0])
        auth, operator = (secrets.token_hex(32) for _ in range(2))
        stock_uri, stock = stack.enter_context(database("stock"))
        _, port = start(stack, binary, "stock", stock_uri, auth)
        observed = []

        class Witness(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                observed.append(self.path)
                status, result = request(port, self.path, raw, auth)
                self.send_response(status)
                self.send_header("Content-Length", str(len(result)))
                self.end_headers()
                self.wfile.write(result)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Witness))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(relay.shutdown)
        url = f"http://127.0.0.1:{relay.server_port}"

        def coordinator(uri):
            return start(stack, binary, "coordinator", uri, auth, operator=operator,
                         saga_urls={"stock": url, "payment": url}, control={"RESOURCE": "source"})[1]

        live = coordinator(source[0])
        saga = uuid.uuid4().hex
        message = f"{saga}:reserve:command"
        expect(request(live, "/saga/begin", f"{saga}:{int(time.time()) + 3600}", auth), (200, b"READY"))

        def restore(side, original):
            uri, sql = original
            expect(sql("SELECT id FROM ns_compensation_handoff;"), "standalone")
            expect(sql("SELECT saga_id,phase FROM ns_saga_snapshot WHERE saga_id='members';"),
                   "members|RETIRED" if side == "source" else "members|ACTIVE")
            saved = sql(inventory)
            archive, script = work / f"{side}.dump", work / f"{side}.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, uri], check=True)
            if side == "source":
                expect(sql("SELECT attempted,receipt IS NULL FROM saga_queue;"), "f|t")
                expect(request(live, "/saga/dispatch", message, auth), (200, b"HANDED_OFF"))
                expect(sql("SELECT attempted,receipt IS NULL FROM saga_queue;"), "t|f")
                expect(observed, ["/saga/receive"])
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, archive], check=True)
            restored_uri, restored = stack.enter_context(database("empty_restore"))
            name = restored("SELECT current_database();")
            psql = ["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", restored_uri]

            def apply(epoch, *, prepared=True, damage=None):
                args = psql + ["--single-transaction", "-v", f"restored_database={name}",
                               "-v", f"restored_epoch={epoch}"]
                if prepared:
                    args += ["-f", prepare]
                args += ["-f", script]
                if damage:
                    args += ["-c", damage]
                return subprocess.run(args + ["-f", quarantine], capture_output=True, text=True)

            # Without preparation even the archive's DDL must disappear on failure.
            unprepared = apply(2, prepared=False)
            assert unprepared.returncode and "restore must be prepared" in unprepared.stderr.lower(), unprepared.stderr
            expect(restored(f"""
                SELECT to_regclass('public.ns_compensation') IS NULL,
                       to_regclass('public.ns_saga_snapshot') IS NULL,to_regclass('{marker}') IS NULL;
            """), "t|t|t")
            for change, reason in (
                ("CREATE TABLE public.ns_serial_saga_cutover(writer_epoch bigint)",
                 "Mixed archive requires the Serial Saga restore procedure"),
                ("UPDATE public.ns_compensation SET retired=NOT retired WHERE id='standalone'",
                 "retired flag or handoff inconsistent"),
                ("DELETE FROM public.ns_saga_compensation_member WHERE command_id='first'",
                 "retired flag or handoff inconsistent" if side == "source" else "snapshot members missing"),
                ("""INSERT INTO public.ns_compensation_recovery(id,request_id,generation,workflow_version,actor,evidence)
                    VALUES ('standalone','resume',1,1,'operator','checked')""", "audit missing or inconsistent"),
            ):
                damaged = apply(2, damage=change)
                assert damaged.returncode and reason in damaged.stderr, damaged.stderr
                expect(restored(f"""
                    SELECT to_regclass('public.ns_compensation') IS NULL,
                           to_regclass('public.ns_saga_snapshot') IS NULL,to_regclass('{marker}') IS NULL;
                """), "t|t|t")
            sealed = apply(2)
            assert sealed.returncode == 0, sealed.stderr
            epoch_sql = f"SELECT singleton,restore_epoch FROM {marker};"
            expect(restored(epoch_sql), "t|2")
            expect(restored(inventory), saved)

            # An older reservation must not replace the sealed tables even with identical contents.
            relation = "SELECT 'public.ns_compensation'::regclass::oid;"
            before = restored(relation)
            stale = apply(1)
            assert stale.returncode and "Restore epoch must exceed existing compensation target epochs" in stale.stderr, (
                stale.stderr)
            expect(restored(relation), before)
            expect(restored(epoch_sql), "t|2")
            for table in (*tables, "ns_compensation_restore_quarantine"):
                blocked = subprocess.run(psql + ["-c", f"DELETE FROM public.{table}"],
                                         capture_output=True, text=True)
                assert blocked.returncode and "quarantined" in blocked.stderr.lower(), (table, blocked.stderr)
            expect(restored(inventory), saved)
            expect(restored(epoch_sql), "t|2")
            return restored_uri, restored, saved

        copies = [restore("source", source), restore("target", target)]
        output = verify("--verify-restored-compensation", copies[0][0], copies[1][0])
        archived = coordinator(copies[0][0])
        for key in (message, ""):
            expect(request(archived, "/saga/dispatch", key, auth), (503, b"SAGA_WRITER_FENCED"))
        expect(observed, ["/saga/receive"])
        expect(stock("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga), "t|0")
        expect(copies[0][1]("SELECT attempted,receipt IS NULL FROM saga_queue;"), "f|t")
        expect("DC-21 compensation PASS: both archived stores fenced before replay" in output, True)
        for _, restored, saved in copies:
            expect(restored(inventory), saved)
            expect(restored(f"SELECT singleton,restore_epoch FROM {marker};"), "t|2")
        print("DC-21 compensation PASS: both restored handoffs sealed; unprepared and stale restores rolled back")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    for mode in ("cancel", "drain"):
        run(binary, mode)
    verify_compensation_restore(binary)

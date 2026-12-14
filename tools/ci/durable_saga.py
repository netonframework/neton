"""Three real Neton processes and databases; relay only injects transport faults."""
import argparse
import json
import secrets
import socket
import threading
import time
import uuid
from contextlib import ExitStack
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import _hold_fixture_lock, database, expect, hold_table, request, start


def run(binary, scenario, *, short_lease=False):
    with ExitStack() as stack:
        roles = ("coordinator", "stock", "payment")
        token = secrets.token_hex(32)
        operator = secrets.token_hex(32)
        saga = uuid.uuid4().hex
        stores = {role: stack.enter_context(database(role)) for role in roles}
        services, urls, seen, queried, deliveries = {}, {}, {}, {}, {}
        late = scenario in ("renew-write", "handoff-write", "retry-write", "attention-write")
        drain = scenario in ("drain-finish-expiry", "drain-write")
        losses = ({"release:command", "release:result"} if scenario == "replay" else
                  {"reserve:command", "charge:command"} if scenario == "forward-loss" else
                  {"release:command"} if scenario in ("recovery", "schedule", "transfer", "migration",
                                                     "retry-write", "attention-write") else set())
        held_ack, resume_ack = threading.Event(), threading.Event()
        hold_release = late or drain or scenario in ("takeover", "expired", "schedule", "deadline-race", "finish-expiry")
        attempts = {"exhaustion": 2, "expired": 1, "recovery": 1, "migration": 1, "attention-write": 1}.get(scenario, 8)

        def state():
            return stores["coordinator"][1]("SELECT state,version FROM saga_state WHERE id=:'id';", id=saga)

        def stock():
            return stores["stock"][1]("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga)

        def stored_receipt(role, suffix):
            return stores[role][1]("SELECT receipt FROM saga_queue WHERE message_id=:'id';", id=f"{saga}:{suffix}")

        def relay_for(role):
            class Relay(BaseHTTPRequestHandler):
                def log_message(self, *args):
                    pass

                def do_POST(self):
                    if self.headers.get("Authorization") != "Bearer " + token or self.path not in ("/saga/receive", "/saga/outcome"):
                        self.send_error(401)
                        return
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    identity = json.loads(raw)["identity"]
                    mid = identity["messageId"]
                    if self.path == "/saga/receive":
                        deliveries[mid] = deliveries.get(mid, 0) + 1
                    try:
                        status, ack = request(services[role][1], self.path, raw, token)
                    except ConnectionRefusedError:
                        if scenario != "recovery" or role != "coordinator":
                            raise
                        # A participant can drain its outbox before the restarted coordinator binds.
                        self.send_error(503)
                        return
                    if self.path == "/saga/outcome":
                        queried.setdefault(mid, []).append((status, ack))
                        if scenario == "migration" and status == 200 and len(queried[mid]) == 1:
                            held_ack.set()
                            if not resume_ack.wait(7):
                                raise AssertionError("migration did not release the existing worker")
                        if scenario == "transfer" and status == 200 and len(queried[mid]) == 1:
                            bad = json.loads(ack)
                            bad["receipt"]["identity"]["invocationId"] = "different-operation"
                            ack = json.dumps(bad).encode()
                    elif status == 200:
                        rid = stores[role][1](
                            "SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';", id=mid)
                        expect(json.loads(ack)["receiptId"], rid)
                        seen.setdefault(mid, []).append((raw, ack))
                        fault = mid.removeprefix(saga + ":")
                        if hold_release and fault == "release:command" and len(seen[mid]) == 1:
                            held_ack.set()
                            if not resume_ack.wait(8):
                                raise AssertionError("test did not release the old worker")
                        if fault in losses:
                            # These reads use independent connections after the receiver returned.
                            if scenario == "forward-loss":
                                expect(stock(), "t|0")
                                expect(state(), "RESERVING|0" if fault == "reserve:command" else "CHARGING|1")
                                if fault == "charge:command":
                                    expect(stores["payment"][1]("SELECT count(*) FROM payment_decision;"), "1")
                            else:
                                expect(stock(), "f|1")
                                expect(state(), "COMPENSATING|2" if fault.endswith(":command") else "COMPENSATED|3")
                            losses.remove(fault)
                            self.close_connection = True
                            self.connection.shutdown(socket.SHUT_RDWR)
                            return
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(ack)))
                    self.end_headers()
                    self.wfile.write(ack)

            relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
            thread = threading.Thread(target=relay.serve_forever, daemon=True)
            thread.start()
            stack.callback(thread.join)
            stack.callback(relay.shutdown)
            return f"http://127.0.0.1:{relay.server_port}"

        def boot(auto=False):
            # Start the compensation target before enabling the coordinator's one restored attempt.
            for role in (("stock", "payment", "coordinator") if auto else roles):
                control = ({"RESOURCE": "source-1"} if role == "coordinator" and (drain or scenario in ("transfer", "migration")) else
                           {"RECOVERY_ACCESS": "1"} if role == "coordinator" and scenario == "recovery" else
                           {"ACCEPT_PAYMENT": "1"} if role == "payment" and scenario == "forward-loss" else None)
                services[role] = start(stack, binary, role, stores[role][0], token, saga_urls=urls,
                                       attempts=attempts, operator=operator if role == "coordinator" else None,
                                       auto=auto, renew=hold_release or scenario == "migration",
                                       scheduled=late or scenario in ("schedule", "transfer", "migration", "deadline-race", "finish-expiry"),
                                       control=control)

        def crash_and_restart(auto=False):
            for proc, _ in services.values():
                proc.kill()
                proc.wait(timeout=5)
            boot(auto)

        def call(role, route, body, answer):
            expect(request(services[role][1], "/saga/" + route, body, token), (200, answer.encode()))

        def dispatch(role, suffix="", answer="HANDED_OFF"):
            call(role, "dispatch", f"{saga}:{suffix}" if suffix else "", answer)

        urls.update({role: relay_for(role) for role in roles})
        boot()
        call("coordinator", "begin", f"{saga}:{int(time.time()) + 600}", "READY")
        if scenario == "forward-loss":
            for participant, action, pending, completed in (
                ("stock", "reserve", "RESERVING|0", "CHARGING|1"),
                ("payment", "charge", "CHARGING|1", "SUCCEEDED|2"),
            ):
                command = f"{action}:command"
                mid = f"{saga}:{command}"
                dispatch("coordinator", command, "UNKNOWN")
                expect(state(), pending)
                expect(stored_receipt("coordinator", command), "")
                original, durable_ack = seen[mid][0]
                crash_and_restart()
                status, reply = request(services[participant][1], "/saga/outcome", original, token)
                expect(status, 200)
                outcome = json.loads(reply)
                expect(outcome["receipt"], json.loads(durable_ack))
                expect(json.loads(outcome["resultWire"])["result"], "ok")
                expect(deliveries[mid], 1)
                dispatch("coordinator", command)
                expect(seen[mid], [(original, durable_ack)] * 2)
                expect(stored_receipt("coordinator", command), json.loads(durable_ack)["receiptId"])
                dispatch(participant, f"{action}:result")
                expect(state(), completed)
            expect(stock(), "t|0")
            expect(stores["payment"][1]("SELECT count(*) FROM payment_decision;"), "1")
            expect(losses, set())
            dispatch("coordinator", answer="IDLE")
            print("DC-06 PASS: reserve and successful charge committed before ACK loss; original keys recover only one effect each")
            return
        dispatch("coordinator", "reserve:command")
        expect(state(), "RESERVING|0")
        expect(stock(), "t|0")
        crash_and_restart()
        dispatch("stock", "reserve:result")
        expect(state(), "CHARGING|1")
        dispatch("coordinator", "charge:command")
        expect(state(), "CHARGING|1")
        dispatch("payment", "charge:result")
        expect(state(), "COMPENSATING|2")

        coordinator_sql = stores["coordinator"][1]
        lease = "SELECT state,generation FROM ns_compensation;"
        audit = "SELECT generation,event,reason FROM ns_compensation_audit;"
        def delay_write():
            # The sequence proves we reached the final write even if the settlement rolls back.
            table = "ns_compensation_audit" if scenario == "attention-write" else "ns_compensation"
            event = "INSERT" if scenario == "attention-write" else "UPDATE"
            deadline = "(SELECT deadline FROM ns_saga_snapshot)" if drain else "(SELECT cutoff FROM fixture_cutoff)"
            coordinator_sql(f"""
                CREATE SEQUENCE fixture_crossed;
                CREATE TABLE fixture_cutoff AS SELECT lease_until AS cutoff FROM ns_compensation;
                CREATE FUNCTION delayed_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_sleep_until({deadline}+interval '10 milliseconds');
                    PERFORM nextval('fixture_crossed');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER delayed_write AFTER {event} ON {table} FOR EACH ROW EXECUTE FUNCTION delayed_write();
            """)

        if late:
            port = services["coordinator"][1]
            command = f"{saga}:release:command"
            with ThreadPoolExecutor(1) as pool:
                pending = pool.submit(request, port, "/saga/dispatch", command, token)
                try:
                    expect(held_ack.wait(7), True)
                    expect(stock(), "f|1")
                    coordinator_sql("UPDATE ns_compensation SET lease_until=clock_timestamp()+interval '1 second';")
                    delay_write()
                    if scenario == "renew-write":
                        expect(request(port, "/saga/renew", command, token), (200, b"FENCED"))
                    resume_ack.set()
                    expect(pending.result(timeout=8), (200, b"FENCED"))
                finally:
                    resume_ack.set()
            expect(coordinator_sql("SELECT last_value,is_called FROM fixture_crossed;"), "1|t")
            expect(coordinator_sql("SELECT lease_until=cutoff,lease_until<=clock_timestamp() "
                                   "FROM ns_compensation CROSS JOIN fixture_cutoff;"), "t|t")
            expect(coordinator_sql(lease), "LEASED|1")
            expect(state(), "COMPENSATING|2")
            expect(coordinator_sql(audit), "")
            expect(stored_receipt("coordinator", "release:command"), "")
            expect(losses, set())
            crash_and_restart()
            if scenario == "attention-write":
                dispatch("coordinator", "release:command", "NEEDS_ATTENTION")
                expect(coordinator_sql(audit), "1|NEEDS_ATTENTION|LEASE_EXPIRED")
                expect(state(), "NEEDS_ATTENTION|3")
                restore = f"{saga}|restore-late|1|3|receiver-idempotency-verified:incident-17"
                expect(request(services["coordinator"][1], "/saga/recover", restore, operator), (200, b"RESUMED"))
                expect(request(services["coordinator"][1], "/saga/recover-status", restore, operator), (200, b"RESUMED"))
            dispatch("coordinator", "release:command")
            expect(coordinator_sql(lease), "HANDED_OFF|2")
            expect(stored_receipt("coordinator", "release:command"), json.loads(seen[command][0][1])["receiptId"])
            expect(len(queried[command]), 1)
            expect(deliveries[command], 1)
            expect(stock(), "f|1")
            expect(state(), "COMPENSATED|5" if scenario == "attention-write" else "COMPENSATED|3")
            print("DC-26 compensation PASS:", scenario, "rolled back; restart reconciled without resend")
            return
        if drain or scenario in ("transfer", "migration"):
            target_uri, target_sql = stack.enter_context(database("coordinator"))
            source_port = services["coordinator"][1]
            plan = uuid.uuid4().hex
            retire = f"{saga}|{plan}|target-1"
            activation = f"{saga}|{plan}"
            cid = f"{saga}:release:command"

            def boot_target(resource="target-1", auto=False):
                return start(stack, binary, "coordinator", target_uri, token, saga_urls=urls, operator=operator,
                             auto=auto, scheduled=True, control={"RESOURCE": resource, "SOURCE": "source-1",
                                 "SOURCE_URL": f"http://127.0.0.1:{services['coordinator'][1]}"})

            target_proc, target_port = boot_target()
            expect(request(target_port, "/saga/activate", activation, operator), (409, b"CONFLICT"))
            if drain:
                with ThreadPoolExecutor(1) as pool:
                    pending = pool.submit(request, source_port, "/saga/dispatch", cid, token)
                    try:
                        expect(held_ack.wait(7), True)
                        expect(stock(), "f|1")
                        expect(request(source_port, "/saga/retire", retire, operator), (409, b"CONFLICT"))
                        with _hold_fixture_lock(coordinator_sql, """
                            LOCK TABLE saga_queue IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
                        """.strip(), "compensation handoff callback during drain") as blocked:
                            # Cross the drain deadline while blocked, well before the 3s SQL lock timeout.
                            coordinator_sql("""
                                UPDATE ns_compensation SET lease_until=clock_timestamp()+interval '60 seconds';
                                UPDATE ns_saga_snapshot SET deadline=clock_timestamp()+interval '1500 milliseconds' WHERE phase='DRAINING';
                            """)
                            if scenario == "drain-write":
                                delay_write()
                            resume_ack.set()
                            blocked(1)
                            if scenario == "drain-finish-expiry":
                                expect(coordinator_sql("SELECT deadline>clock_timestamp() FROM ns_saga_snapshot WHERE phase='DRAINING';"), "t")
                                coordinator_sql("SELECT pg_sleep_until(deadline+interval '1 millisecond') FROM ns_saga_snapshot;")
                            expect(coordinator_sql("SELECT lease_until>clock_timestamp() FROM ns_compensation;"), "t")
                        expect(pending.result(timeout=8), (200, b"FENCED"))
                        if scenario == "drain-write":
                            expect(coordinator_sql("SELECT last_value,is_called FROM fixture_crossed;"), "1|t")
                            expect(coordinator_sql("SELECT lease_until>clock_timestamp() FROM ns_compensation;"), "t")
                    finally:
                        resume_ack.set()
                expect(coordinator_sql(lease), "LEASED|1")
                expect(stored_receipt("coordinator", "release:command"), "")
                expect(state(), "COMPENSATING|2")
                expect(request(source_port, "/saga/retire", retire, operator)[0], 200)
                active = request(target_port, "/saga/activate", activation, operator)
                expect(active[0], 200)
                target_proc.kill()
                target_proc.wait(timeout=5)
                crash_and_restart()
                _, target_port = boot_target()
                expect(request(target_port, "/saga/activate", activation, operator), active)
                dispatch("coordinator", "release:command", "RETIRED")
                expect(request(target_port, "/saga/dispatch", cid, token), (200, b"HANDED_OFF"))
                expect(target_sql(lease), "HANDED_OFF|2")
                expect(target_sql("SELECT state,version FROM saga_state;"), "COMPENSATED|3")
                expect(target_sql("SELECT receipt FROM saga_queue WHERE message_id=:'id';", id=cid),
                       json.loads(seen[cid][0][1])["receiptId"])
                expect(state(), "COMPENSATING|2")
                expect(deliveries[cid], 1)
                expect(len(queried[cid]), 1)
                expect(stock(), "f|1")
                print("Saga drain settlement PASS: live lease cannot settle after drain deadline; restarted target reconciles original compensation")
                return
            if scenario == "migration":
                dispatch("coordinator", "release:command", "NEEDS_ATTENTION")
                expect(stock(), "f|1")
                recovery = f"{saga}|recovery-01|1|3|receiver-idempotency-verified:migration"
                rejected = f"{saga}|migration-stale|0|3|receiver-idempotency-verified:migration"
                expect(request(source_port, "/saga/recover", rejected, operator), (409, b"CONFLICT"))
                raw = recovery.encode()
                with socket.create_connection(("127.0.0.1", source_port), timeout=5) as conn:
                    head = (f"POST /saga/recover HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {operator}\r\n"
                            f"Content-Length: {len(raw)}\r\nConnection: close\r\n\r\n").encode()
                    conn.sendall(head + raw)
                    until = time.monotonic() + 5
                    while coordinator_sql("SELECT count(*) FROM ns_compensation_recovery WHERE request_id='recovery-01';") != "1":
                        assert time.monotonic() < until, "recovery did not commit before the reply was abandoned"
                        time.sleep(.025)
                expect(request(source_port, "/saga/recover-status", recovery, operator), (200, b"RESUMED"))
                expect(request(target_port, "/saga/recover-status", recovery, operator), (404, b"UNKNOWN"))
                with _hold_fixture_lock(coordinator_sql, "SELECT pg_backend_pid() FROM ns_compensation FOR UPDATE;",
                                        "retire waiting for member") as blocked:
                    with ThreadPoolExecutor(1) as pool:
                        waiting = pool.submit(request, source_port, "/saga/retire", retire, operator)
                        blocked(1)
                        expect(waiting.result(timeout=4), (503, b"HANDOFF_BUSY"))
                expect(coordinator_sql("SELECT phase,plan IS NULL FROM ns_saga_snapshot;"), "OWNED|t")
                coordinator_sql("""
                    CREATE SEQUENCE drain_witness;
                    CREATE FUNCTION shift_drain() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM nextval('drain_witness');
                        UPDATE ns_saga_snapshot SET deadline=deadline+interval '1 hour' WHERE saga_id=NEW.saga_id;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER shift_drain AFTER UPDATE ON ns_saga_snapshot
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                        WHEN (OLD.phase='OWNED' AND NEW.phase='DRAINING') EXECUTE FUNCTION shift_drain();
                """)
                with ThreadPoolExecutor(1) as pool:
                    pending = pool.submit(request, source_port, "/saga/dispatch", cid, token)
                    try:
                        expect(held_ack.wait(7), True)
                        expect(coordinator_sql(lease), "LEASED|2")
                        expect(request(source_port, "/saga/retire", retire, operator)[0], 500)
                        expect(coordinator_sql("SELECT last_value,is_called FROM drain_witness;"), "1|t")
                        expect(coordinator_sql("SELECT phase,plan IS NULL,deadline IS NULL FROM ns_saga_snapshot;"), "OWNED|t|t")
                        coordinator_sql("DROP TRIGGER shift_drain ON ns_saga_snapshot;")
                        expect(request(source_port, "/saga/retire", retire, operator), (409, b"CONFLICT"))
                        expect(request(source_port, "/saga/retirement", saga, operator), (409, b"CONFLICT"))
                        expect(request(target_port, "/saga/activate", activation, operator), (409, b"CONFLICT"))
                        dispatch("coordinator", "release:command", "DRAINING")
                        expect(request(source_port, "/saga/renew", cid, token), (200, b"FENCED"))
                    finally:
                        resume_ack.set()
                    expect(pending.result(), (200, b"HANDED_OFF"))
                expect(state(), "COMPENSATED|5")
                expect(request(source_port, "/saga/retire", retire, operator)[0], 200)
                expect(request(source_port, "/saga/retire", f"{saga}|{plan}|wrong", operator), (409, b"CONFLICT"))
                retired = request(source_port, "/saga/retirement", saga, operator)
                expect(retired[0], 200)
                coordinator_sql("UPDATE ns_compensation_recovery SET evidence='changed' WHERE request_id='recovery-01';")
                expect(request(source_port, "/saga/retirement", saga, operator)[0], 500)
                expect(request(source_port, "/saga/retire", retire, operator)[0], 500)
                expect(request(target_port, "/saga/activate", activation, operator), (409, b"CONFLICT"))
                expect(target_sql("SELECT count(*) FROM ns_saga_snapshot;"), "0")
                coordinator_sql("UPDATE ns_compensation_recovery SET evidence='receiver-idempotency-verified:migration' "
                                "WHERE request_id='recovery-01';")
                expect(request(source_port, "/saga/retire", retire, operator), retired)
                print("DC-42/DC-47 handoff PASS: bounded member wait, deferred deadline rollback and retired audit proof")
                for table, mutation in (
                    ("ns_compensation_audit", "RETURN NULL;"),
                    ("ns_compensation_recovery", "IF NEW.outcome='CONFLICT' THEN RETURN NULL; END IF; RETURN NEW;"),
                    ("ns_compensation_recovery", "NEW.evidence := 'different'; RETURN NEW;"),
                ):
                    target_sql(f"""
                        CREATE OR REPLACE FUNCTION damage_history() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN PERFORM nextval('fixture_history_attempt'); {mutation} END $$;
                        CREATE SEQUENCE fixture_history_attempt;
                        CREATE TRIGGER damage_history BEFORE INSERT ON {table}
                            FOR EACH ROW EXECUTE FUNCTION damage_history();
                    """)
                    expect(request(target_port, "/saga/activate", activation, operator)[0], 500)
                    expect(target_sql("SELECT is_called FROM fixture_history_attempt;"), "t")
                    for relation in ("ns_saga_snapshot", "ns_saga_compensation_member", "ns_compensation",
                                     "ns_compensation_audit", "ns_compensation_recovery", "saga_state", "saga_queue"):
                        expect(target_sql(f"SELECT count(*) FROM {relation};"), "0")
                    expect(coordinator_sql("SELECT retired FROM ns_compensation;"), "t")
                    target_sql(f"DROP TRIGGER damage_history ON {table}; DROP SEQUENCE fixture_history_attempt;")
                print("DC-31/DC-47 compensation PASS: suppressed or changed audit rolls back the whole activation")
                discarded = []

                class DropActivation(BaseHTTPRequestHandler):
                    def log_message(self, *args):
                        pass

                    def do_POST(self):
                        raw = self.rfile.read(int(self.headers["Content-Length"]))
                        status, ack = request(target_port, self.path, raw, operator)
                        expect(status, 200)
                        expect(target_sql("SELECT activation_id::text FROM ns_saga_snapshot WHERE phase='ACTIVE';"), ack.decode())
                        discarded.append(ack)
                        self.close_connection = True
                        self.connection.shutdown(socket.SHUT_RDWR)

                relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), DropActivation))
                thread = threading.Thread(target=relay.serve_forever, daemon=True)
                thread.start()
                stack.callback(thread.join)
                stack.callback(relay.shutdown)
                try:
                    request(relay.server_port, "/saga/activate", activation, operator)
                except OSError:
                    pass
                else:
                    raise AssertionError("target activation response was not lost")
                expect(len(discarded), 1)
                for proc in (target_proc, services["coordinator"][0]):
                    proc.kill()
                    proc.wait(timeout=5)
                # Recover activation from local truth while the retired source is unavailable.
                _, target_port = boot_target(auto=True)
                expect(request(target_port, "/saga/activate", activation, operator), (200, discarded[0]))
                expect(request(target_port, "/saga/activate", f"{saga}|wrong", operator), (409, b"CONFLICT"))
                expect(request(target_port, "/saga/recover-status", recovery, operator), (200, b"RESUMED"))
                expect(request(target_port, "/saga/recover-status", rejected, operator), (409, b"CONFLICT"))
                expect(request(target_port, "/saga/recover", recovery, operator), (200, b"REPLAYED"))
                expect(target_sql("SELECT state,version FROM saga_state;"), "COMPENSATED|5")
                for table in ("ns_compensation_audit", "ns_compensation_recovery", "nd_dc03_inbox", "saga_queue"):
                    sql = f"SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)) FROM {table} t;"
                    expect(target_sql(sql), coordinator_sql(sql))
                expect(deliveries[cid], 1)
                expect(stock(), "f|1")
                expect(coordinator_sql("SELECT retired FROM ns_compensation;"), "t")
                services["coordinator"] = start(stack, binary, "coordinator", stores["coordinator"][0], token,
                                                saga_urls=urls, operator=operator, control={"RESOURCE": "source-1"})
                dispatch("coordinator", answer="IDLE")
                dispatch("stock", "release:result", "UNKNOWN")
                expect(deliveries[cid], 1)
                print("Saga drained migration PASS: active claim drained, audit and receipts preserved, lost activation ACK recovered locally, no duplicate compensation")
                return
            dispatch("coordinator", "release:command", "UNKNOWN")
            expect(stock(), "f|1")
            expect(request(source_port, "/saga/retire", retire, token), (403, b"FORBIDDEN"))
            # The HTTP checkout drains the whole snapshot, not a legacy single-command row.
            coordinator_sql("""
                CREATE TABLE fixture_drain_effect(plan text);
                CREATE FUNCTION witness_drain() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO fixture_drain_effect VALUES (NEW.plan); RETURN NEW; END $$;
                CREATE TRIGGER witness_drain BEFORE UPDATE OF phase ON ns_saga_snapshot
                    FOR EACH ROW WHEN (NEW.phase='DRAINING') EXECUTE FUNCTION witness_drain();
            """)
            status, proof = request(source_port, "/saga/retire", retire, operator)
            expect(status, 200)
            expect(request(source_port, "/saga/retire", retire, operator), (200, proof))
            expect(request(source_port, "/saga/retire", f"{saga}|{plan}|other-1", operator), (409, b"CONFLICT"))
            expect(coordinator_sql("SELECT plan FROM fixture_drain_effect;"), plan)
            expect(request(source_port, "/saga/retirement", saga, operator), (200, proof))
            dispatch("coordinator", "release:command", "RETIRED")
            dispatch("stock", "release:result", "UNKNOWN")
            fake_proc, fake_port = boot_target(resource="other-1")
            expect(request(fake_port, "/saga/activate", activation, operator), (409, b"CONFLICT"))
            fake_proc.kill()
            fake_proc.wait(timeout=5)
            expect(target_sql("SELECT count(*) FROM ns_compensation;"), "0")
            target_sql("""
                CREATE TABLE fixture_import_gate(id integer);
                INSERT INTO fixture_import_gate VALUES (1);
                CREATE SEQUENCE fixture_import_attempt;
                CREATE TABLE fixture_import_effect(relation_name text);
                CREATE FUNCTION witness_import() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_import_effect VALUES (TG_TABLE_NAME);
                    IF TG_TABLE_NAME='ns_saga_snapshot' THEN
                        PERFORM nextval('fixture_import_attempt');
                        PERFORM id FROM fixture_import_gate;
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER witness_import BEFORE INSERT ON ns_saga_snapshot
                    FOR EACH ROW EXECUTE FUNCTION witness_import();
                CREATE TRIGGER witness_import BEFORE INSERT ON ns_compensation
                    FOR EACH ROW EXECUTE FUNCTION witness_import();
            """)
            contender, contender_port = boot_target()
            with ThreadPoolExecutor(2) as pool:
                with _hold_fixture_lock(target_sql, """
                    LOCK TABLE fixture_import_gate IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
                """.strip(), "concurrent compensation snapshot imports") as blocked:
                    imports = [pool.submit(request, at, "/saga/activate", activation, operator)
                               for at in (target_port, contender_port)]
                    blocked(2)
                    expect(target_sql("SELECT last_value,is_called FROM fixture_import_attempt;"), "2|t")
                replies = [future.result(timeout=10) for future in imports]
            contender.kill()
            contender.wait(timeout=5)

            def check_import():
                expect(target_sql("SELECT last_value,is_called FROM fixture_import_attempt;"), "2|t")
                expect(target_sql("SELECT relation_name FROM fixture_import_effect ORDER BY relation_name;"),
                       "ns_compensation\nns_saga_snapshot")

            active = request(target_port, "/saga/activate", activation, operator)
            expect(active[0], 200)
            expect(replies, [active, active])
            check_import()
            uuid.UUID(active[1].decode())
            target_proc.kill()
            target_proc.wait(timeout=5)
            crash_and_restart()
            source_port = services["coordinator"][1]
            _, target_port = boot_target()
            expect(request(target_port, "/saga/activate", activation, operator), active)
            check_import()
            expect(target_sql("SELECT count(*) FROM ns_saga_snapshot WHERE phase='ACTIVE';"), "1")
            expect(target_sql(lease), "READY|1")
            target_sql("UPDATE ns_compensation SET next_attempt_at=clock_timestamp()-interval '1 second';")
            expect(request(target_port, "/saga/dispatch", cid, token), (200, b"UNKNOWN"))
            expect(target_sql("SELECT state,version FROM saga_state;"), "COMPENSATING|2")
            expect(target_sql("SELECT count(*) FROM nd_dc03_inbox;"), "2")
            target_sql("UPDATE ns_compensation SET next_attempt_at=clock_timestamp()-interval '1 second';")
            expect(request(target_port, "/saga/dispatch", cid, token), (200, b"HANDED_OFF"))
            expect(target_sql("SELECT state,version FROM saga_state;"), "COMPENSATED|3")
            expect(coordinator_sql("SELECT state,version FROM saga_state;"), "COMPENSATING|2")
            expect(coordinator_sql("SELECT retired FROM ns_compensation;"), "t")
            expect(deliveries[cid], 1)
            expect(len(queried[cid]), 2)
            expect(stock(), "f|1")
            dispatch("coordinator", "release:command", "RETIRED")
            print("Saga cross-database PASS: one-way retired source, target-only activation, restart, mismatched outcome rejected, no duplicate compensation")
            return
        if scenario == "schedule":
            other = uuid.uuid4().hex
            coordinator_sql("UPDATE ns_compensation_admission SET capacity=1;")
            call("coordinator", "begin", f"{other}:{int(time.time()) + 600}", "READY")
            for role, suffix in (("coordinator", "reserve:command"), ("stock", "reserve:result"),
                                 ("coordinator", "charge:command"), ("payment", "charge:result")):
                call(role, "dispatch", f"{other}:{suffix}", "HANDED_OFF")
            cid = f"{saga}:release:command"
            other_id = f"{other}:release:command"
            _, replacement = start(stack, binary, "coordinator", stores["coordinator"][0], token,
                                   saga_urls=urls, scheduled=True)
            # Ensure the single slot is held across a real HTTP request, not a synthetic SQL claim.
            with ThreadPoolExecutor(1) as pool:
                first = pool.submit(request, services["coordinator"][1], "/saga/dispatch", cid, token)
                try:
                    expect(held_ack.wait(7), True)
                    expect(request(replacement, "/saga/dispatch", other_id, token), (200, b"AT_CAPACITY"))
                    expect(coordinator_sql("SELECT generation FROM ns_compensation WHERE id=:'id';", id=other_id), "0")
                    before = coordinator_sql("SELECT clock_timestamp();")
                finally:
                    resume_ack.set()
                expect(first.result(), (200, b"UNKNOWN"))
            after = coordinator_sql("SELECT clock_timestamp();")
            expect(coordinator_sql("""
                SELECT next_attempt_at BETWEEN CAST(:'before' AS timestamptz)+interval '1 second'
                AND CAST(:'after' AS timestamptz)+interval '2 seconds' FROM ns_compensation WHERE id=:'id';
            """, before=before, after=after, id=cid), "t")
            coordinator_sql("UPDATE ns_compensation SET next_attempt_at=clock_timestamp()+interval '1 hour' WHERE id=:'id';", id=cid)
            crash_and_restart()
            dispatch("coordinator", "release:command", "BACKOFF")
            expect(len(seen[cid]), 1)
            expect(queried.get(cid), None)
            # Force the persisted due date; no dependency on a sleep or scheduler speed.
            coordinator_sql("UPDATE ns_compensation SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE id=:'id';", id=cid)
            coordinator_sql("""
                CREATE SEQUENCE prepared_handoff;
                CREATE FUNCTION require_prepared_handoff() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE gate bigint := hashtextextended(jsonb_build_array(
                    'neton-inbox-v1','checkout','local','stock','coordinator')::text,0);
                BEGIN
                    IF NOT EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND locktype='advisory'
                        AND granted AND mode='ShareLock' AND objsubid=1
                        AND classid::bigint=((gate >> 32) & 4294967295)
                        AND objid::bigint=(gate & 4294967295)) THEN
                        RAISE EXCEPTION 'missing result Inbox gate before handoff';
                    END IF;
                    PERFORM nextval('prepared_handoff');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER require_prepared_handoff BEFORE UPDATE OF receipt ON saga_queue
                    FOR EACH ROW WHEN (NEW.message_id=:'cid') EXECUTE FUNCTION require_prepared_handoff();
            """, cid=cid)
            dispatch("coordinator", "release:command")
            expect(coordinator_sql("SELECT last_value,is_called FROM prepared_handoff;"), "1|t")
            expect(len(seen[cid]), 1)
            expect(queried[cid][0][0], 200)
            expect(coordinator_sql("SELECT state,version FROM saga_state WHERE id=:'id';", id=saga), "COMPENSATED|3")
            expect(stores["stock"][1]("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga), "f|1")
            # The original asynchronous callback can arrive after reconciliation without progressing twice.
            dispatch("stock", "release:result")
            expect(coordinator_sql("SELECT state,version FROM saga_state WHERE id=:'id';", id=saga), "COMPENSATED|3")
            # Without a committed outcome, a read miss cannot authorize another execution.
            stores["stock"][1]("ALTER TABLE reservation ADD CONSTRAINT deny_other_release CHECK (saga_id <> :'id' OR reserved);", id=other)
            call("coordinator", "dispatch", other_id, "UNKNOWN")
            coordinator_sql("UPDATE ns_compensation SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE id=:'id';", id=other_id)
            call("coordinator", "dispatch", other_id, "UNKNOWN")
            expect(queried[other_id][0][0], 404)
            expect(deliveries[other_id], 1)
            expect(coordinator_sql("SELECT state,version FROM saga_state WHERE id=:'id';", id=other), "COMPENSATING|2")
            print("Saga scheduling PASS: shared concurrency cap, persisted jittered backoff, restart reconciles committed result without resend")
            return
        if scenario == "recovery":
            coordinator_sql("CREATE TABLE fixture_recovery_access(allowed boolean NOT NULL); "
                            "INSERT INTO fixture_recovery_access VALUES (true);")
            coordinator_sql("""
                CREATE SEQUENCE deferred_witness;
                CREATE FUNCTION expire_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM nextval('deferred_witness');
                    UPDATE ns_compensation SET lease_until=clock_timestamp() WHERE id=NEW.id;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER expire_claim AFTER UPDATE ON ns_compensation
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (OLD.state='READY' AND NEW.state='LEASED') EXECUTE FUNCTION expire_claim();
            """)
            dispatch("coordinator", "release:command", "BUSY")
            expect(coordinator_sql("SELECT last_value,is_called FROM deferred_witness;"), "1|t")
            expect(coordinator_sql(lease), "READY|0")
            expect(deliveries.get(f"{saga}:release:command", 0), 0)
            expect(stock(), "t|0")
            coordinator_sql("DROP TRIGGER expire_claim ON ns_compensation;")
            dispatch("coordinator", "release:command", "NEEDS_ATTENTION")
            expect(stock(), "f|1")
            expect(state(), "NEEDS_ATTENTION|3")
            port = services["coordinator"][1]
            base = f"{saga}|recovery-01|1|3|receiver-idempotency-verified:incident-17"
            restore = "/saga/recover"
            lookup = "/saga/recover-status"
            expect(request(port, lookup, base, token), (403, b"FORBIDDEN"))
            expect(request(port, lookup, base, operator), (404, b"UNKNOWN"))
            expect(request(port, restore, base, token), (403, b"FORBIDDEN"))

            for count, change in enumerate((
                "UPDATE ns_compensation SET max_attempts=max_attempts+1 WHERE id=NEW.id",
                "UPDATE ns_compensation SET next_attempt_at=next_attempt_at+interval '1 day' WHERE id=NEW.id",
                "UPDATE ns_compensation_recovery SET evidence='changed' WHERE id=NEW.id AND request_id=NEW.request_id",
            ), start=2):
                coordinator_sql(f"""
                    CREATE OR REPLACE FUNCTION damage_decision() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM nextval('deferred_witness');
                        {change};
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER damage_decision AFTER INSERT ON ns_compensation_recovery
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION damage_decision();
                """)
                expect(request(port, restore, base, operator), (503, b"RECOVERY_UNKNOWN"))
                expect(coordinator_sql("SELECT last_value FROM deferred_witness;"), str(count))
                expect(state(), "NEEDS_ATTENTION|3")
                expect(coordinator_sql("SELECT state,generation,max_attempts FROM ns_compensation;"), "NEEDS_ATTENTION|1|1")
                expect(request(port, lookup, base, operator), (404, b"UNKNOWN"))
                coordinator_sql("DROP TRIGGER damage_decision ON ns_compensation_recovery;")

            def wait_at(path, barrier, revoke):
                with ThreadPoolExecutor(1) as pool:
                    with _hold_fixture_lock(coordinator_sql, barrier + "; SELECT pg_backend_pid();", path) as blocked:
                        job = pool.submit(request, port, path, base, operator)
                        blocked(1)
                        if revoke:
                            coordinator_sql("UPDATE fixture_recovery_access SET allowed=false;")
                        else:
                            expect(job.result(timeout=6), (503, b"RECOVERY_UNKNOWN"))
                    if revoke:
                        expect(job.result(timeout=5), (403, b"FORBIDDEN"))
                        coordinator_sql("UPDATE fixture_recovery_access SET allowed=true;")

            # SHARE permits the replay SELECT, but blocks INSERT after the workflow CAS.
            for barrier, revoke in (("LOCK TABLE ns_compensation IN EXCLUSIVE MODE", True),
                                    ("LOCK TABLE ns_compensation_recovery IN SHARE MODE", True),
                                    ("LOCK TABLE ns_compensation_recovery IN SHARE MODE", False)):
                wait_at(restore, barrier, revoke)
                expect(state(), "NEEDS_ATTENTION|3")
                expect(coordinator_sql("SELECT state,generation,max_attempts FROM ns_compensation;"), "NEEDS_ATTENTION|1|1")
                expect(coordinator_sql("SELECT count(*) FROM ns_compensation_recovery;"), "0")
                expect(request(port, lookup, base, operator), (404, b"UNKNOWN"))
            stale_version = f"{saga}|stale-version|1|2|receiver-idempotency-verified:incident-17"
            stale_generation = f"{saga}|stale-generation|0|3|receiver-idempotency-verified:incident-17"
            for rejected in (stale_version, stale_generation):
                expect(request(port, restore, rejected, operator), (409, b"CONFLICT"))
                expect(request(port, lookup, rejected, operator), (409, b"CONFLICT"))
                expect(request(port, restore, rejected, operator), (409, b"CONFLICT"))
            # Correcting operands must not turn a recorded conflict under the same key into an action.
            expect(request(port, restore, base.replace("recovery-01", "stale-version"), operator), (409, b"CONFLICT"))
            expect(request(port, restore, base.replace("receiver-idempotency-verified:", "invalid:"), operator),
                   (403, b"FORBIDDEN"))
            expect(state(), "NEEDS_ATTENTION|3")
            expect(coordinator_sql("SELECT outcome,count(*) FROM ns_compensation_recovery GROUP BY outcome;"), "CONFLICT|2")
            with ThreadPoolExecutor(2) as pool:
                with hold_table(coordinator_sql, "ns_compensation") as wait_for:
                    jobs = [pool.submit(request, port, restore, base, operator) for _ in range(2)]
                    wait_for(2)
                expect(sorted(job.result() for job in jobs), [(200, b"REPLAYED"), (200, b"RESUMED")])
            expect(request(port, restore, base + "-mismatch", operator), (409, b"CONFLICT"))
            expect(request(port, lookup, base + "-mismatch", operator), (409, b"CONFLICT"))
            expect(request(port, lookup, base.replace("receiver-idempotency-verified:", "invalid:"), operator),
                   (403, b"FORBIDDEN"))
            expect(request(port, lookup, base, operator), (200, b"RESUMED"))
            expect(state(), "COMPENSATING|4")
            expect(coordinator_sql("SELECT state,generation,max_attempts FROM ns_compensation;"), "READY|1|2")
            for revoke in (True, False):
                wait_at(lookup, "LOCK TABLE ns_compensation_recovery IN ACCESS EXCLUSIVE MODE", revoke)
                expect(request(port, lookup, base, operator), (200, b"RESUMED"))
                expect(state(), "COMPENSATING|4")
            print("DC-36/DC-42 compensation PASS: revocation and lock timeout preserve original budget and decision")
            crash_and_restart(auto=True)
            count_pending = "SELECT count(*) FROM saga_queue WHERE receipt IS NULL;"
            deadline = time.monotonic() + 15
            while state() != "COMPENSATED|5" or any(stores[r][1](count_pending) != "0" for r in roles):
                if time.monotonic() >= deadline:
                    raise AssertionError("automatic restart did not complete queues")
                time.sleep(.05)
            expect(stock(), "f|1")
            command_id = f"{saga}:release:command"
            expect(len(seen[command_id]), 1)
            expect(queried[command_id][0][0], 200)
            expect(coordinator_sql("""
                SELECT request_id,actor,generation,workflow_version,evidence FROM ns_compensation_recovery WHERE outcome='RESUMED';
            """), "recovery-01|checkout-operator|1|3|receiver-idempotency-verified:incident-17")
            expect(request(services["coordinator"][1], lookup, stale_version, operator), (409, b"CONFLICT"))
            expect(coordinator_sql("SELECT outcome,count(*) FROM ns_compensation_recovery GROUP BY outcome ORDER BY outcome;"),
                   "CONFLICT|2\nRESUMED|1")
            expect(request(services["coordinator"][1], restore, base, operator), (200, b"REPLAYED"))
            expect(request(services["coordinator"][1], lookup, base, operator), (200, b"RESUMED"))
            expect(state(), "COMPENSATED|5")
            print("Saga recovery PASS: authorization and CAS enforced; concurrent replay audited once; automatic restart reconciled original command")
            return
        if scenario == "exhaustion":
            stock_sql = stores["stock"][1]
            stock_sql("ALTER TABLE reservation ADD CONSTRAINT unavailable CHECK(reserved);")
            dispatch("coordinator", "release:command", "UNKNOWN")
            expect(coordinator_sql(lease), "READY|1")
            expect(coordinator_sql(audit), "")
            crash_and_restart()
            dispatch("coordinator", "release:command", "NEEDS_ATTENTION")
            expect(state(), "NEEDS_ATTENTION|3")
            expect(coordinator_sql(lease), "NEEDS_ATTENTION|2")
            expect(coordinator_sql(audit), "2|NEEDS_ATTENTION|DELIVERY_UNCONFIRMED")
            expect(coordinator_sql("SELECT count(*) FROM ns_compensation_audit WHERE occurred_at IS NOT NULL;"), "1")
            expect(stored_receipt("coordinator", "release:command"), "")
            expect(stock(), "t|0")
            # Operator work stays visible and does not get retried automatically after recovery.
            stock_sql("ALTER TABLE reservation DROP CONSTRAINT unavailable;")
            crash_and_restart()
            dispatch("coordinator", answer="IDLE")
            dispatch("coordinator", "release:command", "NEEDS_ATTENTION")
            expect(coordinator_sql(audit), "2|NEEDS_ATTENTION|DELIVERY_UNCONFIRMED")
            expect(stock(), "t|0")
            print("Saga exhaustion PASS: bounded by persisted attempts; pending responsibility and single audit survive restart")
            return
        if scenario == "finish-expiry":
            port = services["coordinator"][1]
            command = f"{saga}:release:command"
            with ThreadPoolExecutor(1) as pool:
                pending = pool.submit(request, port, "/saga/dispatch", command, token)
                try:
                    expect(held_ack.wait(7), True)
                    expect(stock(), "f|1")
                    expect(coordinator_sql(lease), "LEASED|1")
                    coordinator_sql("UPDATE ns_compensation SET lease_until=clock_timestamp()+interval '2 seconds';")
                    with _hold_fixture_lock(coordinator_sql, """
                        LOCK TABLE saga_queue IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
                    """.strip(), "compensation handoff callback") as blocked:
                        resume_ack.set()
                        blocked(1)
                        coordinator_sql("SELECT pg_sleep_until(lease_until+interval '1 millisecond') FROM ns_compensation;")
                    expect(pending.result(timeout=8), (200, b"FENCED"))
                finally:
                    resume_ack.set()
            expect(coordinator_sql(lease), "LEASED|1")
            expect(stored_receipt("coordinator", "release:command"), "")
            dispatch("coordinator", "release:command")
            expect(coordinator_sql(lease), "HANDED_OFF|2")
            expect(stored_receipt("coordinator", "release:command"), json.loads(seen[command][0][1])["receiptId"])
            expect(deliveries[command], 1)
            expect(len(queried[command]), 1)
            expect(stock(), "f|1")
            print("Saga final compensation fence PASS: late local handoff rolls back; next generation reconciles without resend")
            return
        if scenario == "deadline-race":
            port = services["coordinator"][1]
            command = f"{saga}:release:command"
            result = f"{saga}:release:result"
            with ThreadPoolExecutor(2) as pool:
                pending = pool.submit(request, port, "/saga/dispatch", command, token)
                try:
                    expect(held_ack.wait(7), True)
                    expect(coordinator_sql(lease), "LEASED|1")
                    dispatch("stock", "release:result")
                    expect(state(), "COMPENSATED|3")
                    expect(stored_receipt("coordinator", "release:command"), "")

                    # Exercise both expiry before the 3s lock cap and failure to acquire the lock.
                    coordinator_sql("UPDATE ns_compensation SET lease_until=clock_timestamp()+CAST(:'ttl' AS interval);",
                                    ttl="2 seconds" if short_lease else "4 seconds")
                    with hold_table(coordinator_sql, "ns_compensation") as blocked:
                        renewal = pool.submit(request, port, "/saga/renew", command, token)
                        blocked(1)  # The old worker must have acquired its in-memory claim.
                        resume_ack.set()
                        blocked(2)
                        expiry = "SELECT lease_until<=clock_timestamp() FROM ns_compensation;"
                        expect(coordinator_sql(expiry), "f")
                        deadline = time.monotonic() + 6
                        while coordinator_sql(expiry) != "t":
                            if time.monotonic() >= deadline:
                                raise AssertionError("database lease did not expire behind the lock")
                            time.sleep(.02)
                        if short_lease:
                            expect(renewal.done(), False)
                            expect(pending.done(), False)
                    expect(renewal.result(), (200, b"FENCED"))
                    expect(pending.result(), (200, b"FENCED"))
                finally:
                    resume_ack.set()

            expect(coordinator_sql(lease), "LEASED|1")
            expect(stored_receipt("coordinator", "release:command"), "")
            expect(state(), "COMPENSATED|3")
            wire, result_receipt = seen[result][0]
            crash_and_restart()
            expect(request(services["coordinator"][1], "/saga/receive", wire, token), (200, result_receipt))
            dispatch("coordinator", "release:command")
            expect(coordinator_sql(lease), "HANDED_OFF|2")
            expect(stored_receipt("coordinator", "release:command"), json.loads(seen[command][0][1])["receiptId"])
            expect(deliveries[command], 1)
            expect(len(queried[command]), 1)
            expect(stock(), "f|1")
            expect(state(), "COMPENSATED|3")
            expect(coordinator_sql(audit), "")
            print("DC-26 Checkout PASS: RESULT beat ACK; renew and finish crossed expiry under lock; generation 2 reconciled without resend")
            return
        if hold_release:
            _, replacement = start(stack, binary, "coordinator", stores["coordinator"][0], token, saga_urls=urls)
            old_port = services["coordinator"][1]
            command_id = f"{saga}:release:command"
            with ThreadPoolExecutor(1) as pool:
                old = pool.submit(request, old_port, "/saga/dispatch", command_id, token)
                try:
                    expect(held_ack.wait(7), True)
                    expect(stock(), "f|1")
                    expect(coordinator_sql(lease), "LEASED|1")
                    coordinator_sql("UPDATE ns_compensation SET lease_until=clock_timestamp()+interval '5 seconds';")
                    expect(request(old_port, "/saga/renew", command_id, token), (200, b"RENEWED"))
                    expect(coordinator_sql("SELECT lease_until > clock_timestamp()+interval '20 seconds' FROM ns_compensation;"), "t")
                    expect(request(replacement, "/saga/dispatch", command_id, token), (200, b"BUSY"))
                    coordinator_sql("UPDATE ns_compensation SET lease_until=clock_timestamp()-interval '1 second';")
                    with ThreadPoolExecutor(2) as competitors:
                        with hold_table(coordinator_sql, "ns_compensation") as wait_for:
                            new = competitors.submit(request, replacement, "/saga/dispatch", command_id, token)
                            renewed = competitors.submit(request, old_port, "/saga/renew", command_id, token)
                            wait_for(2)
                        takeover = new.result()
                        expect(renewed.result(), (200, b"FENCED"))
                    if scenario == "expired":
                        expect(takeover, (200, b"NEEDS_ATTENTION"))
                    else:
                        expect(takeover, (200, b"HANDED_OFF"))
                        expect(coordinator_sql(lease), "HANDED_OFF|2")
                    expect(request(old_port, "/saga/renew", command_id, token), (200, b"FENCED"))
                finally:
                    resume_ack.set()
                expect(old.result(timeout=10), (200, b"FENCED"))
            if scenario == "expired":
                expect(coordinator_sql(lease), "NEEDS_ATTENTION|1")
                expect(coordinator_sql(audit), "1|NEEDS_ATTENTION|LEASE_EXPIRED")
                expect(state(), "NEEDS_ATTENTION|3")
                expect(stored_receipt("coordinator", "release:command"), "")
                expect(len(seen[command_id]), 1)
                expect(stock(), "f|1")
                print("Saga lease expiry PASS: last claim expires after remote commit; late receipt cannot clear audit or pending state")
                return
            first, second = seen[command_id]
            expect(first, second)
            expect(stored_receipt("coordinator", "release:command"), json.loads(second[1])["receiptId"])
            expect(coordinator_sql(lease), "HANDED_OFF|2")
            expect(coordinator_sql(audit), "")
            dispatch("stock", "release:result")
            expect(stock(), "f|1")
            expect(state(), "COMPENSATED|3")
            print("Saga takeover PASS: live claim excluded; generation 2 commits; generation 1 receives its ACK but is fenced")
            return

        # Transient local compensation failure must roll back the business and its receipt.
        stock_sql = stores["stock"][1]
        stock_sql("ALTER TABLE reservation ADD CONSTRAINT unavailable CHECK(reserved);")
        dispatch("coordinator", "release:command", "UNKNOWN")
        expect(stock(), "t|0")
        expect(stock_sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")
        stock_sql("ALTER TABLE reservation DROP CONSTRAINT unavailable;")
        dispatch("coordinator", "release:command", "UNKNOWN")
        expect(state(), "COMPENSATING|2")
        expect(stock(), "f|1")
        expect(stored_receipt("coordinator", "release:command"), "")
        crash_and_restart()

        # Callback may finish before the original compensation command is acknowledged.
        dispatch("stock", "release:result", "UNKNOWN")
        expect(state(), "COMPENSATED|3")
        expect(stored_receipt("stock", "release:result"), "")
        crash_and_restart()
        dispatch("stock")
        dispatch("coordinator")
        for suffix in ("release:command", "release:result"):
            first, second = seen[f"{saga}:{suffix}"]
            expect(first, second)
            sender = "coordinator" if suffix.endswith(":command") else "stock"
            expect(stored_receipt(sender, suffix), json.loads(first[1])["receiptId"])
        expect(stock(), "f|1")
        expect(state(), "COMPENSATED|3")
        expect(stores["payment"][1]("SELECT count(*) FROM payment_decision;"), "1")
        expected_queues = {
            "coordinator": ("charge:command", "release:command", "reserve:command"),
            "stock": ("release:result", "reserve:result"),
            "payment": ("charge:result",),
        }
        for role in roles:
            dispatch(role, answer="IDLE")
            expect(stores[role][1]("SELECT message_id,receipt IS NOT NULL FROM saga_queue ORDER BY message_id;"),
                   "\n".join(f"{saga}:{suffix}|t" for suffix in expected_queues[role]))
        expect(deliveries[f"{saga}:release:result"], 2)
        expect(losses, set())
        print("DC-23 Checkout PASS: terminal RESULT receipt replayed; all three queues contain only the original command/result inventory")
        print("Saga HTTP PASS: async results; compensation rollback; command and result ACK lost after commit; "
              "three-process restart; same command/result replayed; one release and one terminal transition")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary, "deadline-race", short_lease=True)
    for scenario in ("forward-loss", "replay", "exhaustion", "takeover", "expired", "deadline-race", "finish-expiry",
                     "recovery", "schedule", "transfer", "migration", "drain-finish-expiry",
                     "renew-write", "handoff-write", "retry-write", "attention-write", "drain-write"):
        run(binary, scenario)

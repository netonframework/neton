"""DC-18 checkout: real HTTP and PostgreSQL, finite pending-row capacity."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import secrets
import subprocess
import threading
import time

from durable_dc03 import _hold_fixture_lock, database, expect, hold_table, request, start, stop


def process_log_path(pid):
    cwd = Path(f"/proc/{pid}/cwd")
    if not cwd.exists():
        lines = subprocess.check_output(["lsof", "-a", "-p", str(pid), "-d", "cwd", "-Fn"], text=True).splitlines()
        cwd = Path(next(line[1:] for line in lines if line.startswith("n")))
    return (cwd / "process.log").resolve()


def process_log(pid):
    return process_log_path(pid).read_text()


def run(binary):
    with ExitStack() as stack:
        auth, operator = secrets.token_hex(32), secrets.token_hex(32)
        uri, coordinator = stack.enter_context(database("coordinator"))
        stock_uri, stock = stack.enter_context(database("stock"))
        payment_uri, payment = stack.enter_context(database("payment"))
        expiry = coordinator("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+3600")
        _, stock_port = start(stack, binary, "stock", stock_uri, auth)
        _, payment_port = start(stack, binary, "payment", payment_uri, auth)
        peers = {"stock": f"http://127.0.0.1:{stock_port}", "payment": f"http://127.0.0.1:{payment_port}"}
        capacity = {"QUEUE_BOUND": "3", "RECOVERY_RESERVE": "1"}
        proc, port = start(stack, binary, "coordinator", uri, auth, operator=operator,
                           saga_urls=peers, control=capacity)
        _, other_port = start(stack, binary, "coordinator", uri, auth, operator=operator,
                              saga_urls=peers, control=capacity)

        def call(operation, body="", token=auth, *, instance=port):
            return request(instance, f"/saga/{operation}", body, token)

        def begin(key):
            status, body = call("start", f"{key}|1|{expiry}")
            expect(status, 200)
            return json.loads(body)["sagaId"]

        def send(key="", *, instance=port):
            expect(call("dispatch", key, instance=instance), (200, b"HANDED_OFF"))

        def wire(store, key):
            data = store("SELECT wire FROM saga_queue WHERE message_id=:'key'", key=key)
            assert data, key
            return data

        def pending():
            return coordinator("SELECT count(*) FROM saga_queue WHERE receipt IS NULL")

        def state(saga):
            return coordinator("SELECT state,version FROM saga_state WHERE id=:'saga'", saga=saga)

        def handed_off(key):
            return coordinator("SELECT receipt IS NOT NULL FROM saga_queue WHERE message_id=:'key'", key=key)

        # SHARE permits the initial profile read but blocks its first INSERT.
        with ThreadPoolExecutor(max_workers=1) as executor:
            with _hold_fixture_lock(coordinator, """
                LOCK TABLE ns_recovery_queue_profile IN SHARE MODE; SELECT pg_backend_pid();
            """.strip(), "initial recovery capacity profile insert") as blocked:
                starting = executor.submit(call, "start", f"dc18-payment|1|{expiry}", instance=other_port)
                blocked(1)
                expect(starting.result(timeout=6), (503, b"RECOVERY_QUEUE_PAUSED:GATE_BUSY"))
                expect(coordinator("SELECT count(*) FROM ns_recovery_queue_profile"), "0")
                expect(call("start-status", "dc18-payment")[0], 404)
                expect(pending(), "0")

        coordinator("""
            CREATE SEQUENCE fixture_capacity_rewrites;
            CREATE FUNCTION fixture_rewrite_profile() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('fixture_capacity_rewrites');
                UPDATE ns_recovery_queue_profile SET physical_limit=physical_limit+1 WHERE scope=NEW.scope;
                RETURN NEW;
            END $$;
            CREATE TRIGGER rewrite_profile AFTER INSERT ON ns_recovery_queue_profile
                FOR EACH ROW EXECUTE FUNCTION fixture_rewrite_profile();
        """)
        expect(call("start", f"dc18-payment|1|{expiry}", instance=other_port),
               (503, b"RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH"))
        expect(coordinator("SELECT is_called FROM fixture_capacity_rewrites;"), "t")
        expect(coordinator("SELECT count(*) FROM ns_recovery_queue_profile;"), "0")
        expect(call("start-status", "dc18-payment")[0], 404)
        expect(pending(), "0")
        coordinator("DROP TRIGGER rewrite_profile ON ns_recovery_queue_profile;")
        coordinator("""
            CREATE CONSTRAINT TRIGGER deferred_profile AFTER INSERT ON ns_recovery_queue_profile
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_rewrite_profile();
        """)
        expect(call("start", f"dc18-payment|1|{expiry}", instance=other_port),
               (503, b"RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH"))
        expect(coordinator("SELECT last_value FROM fixture_capacity_rewrites;"), "2")
        expect(coordinator("SELECT count(*) FROM ns_recovery_queue_profile;"), "0")
        expect(call("start-status", "dc18-payment")[0], 404)
        expect(pending(), "0")
        coordinator("DROP TRIGGER deferred_profile ON ns_recovery_queue_profile;")
        # Retry the original key and prepare three in-flight workflows using actual participant decisions.
        charging = begin("dc18-payment")
        expect(call("start", f"dc18-blocked|1|{expiry}")[0], 503)
        expect(call("start-status", "dc18-blocked")[0], 404)
        _, mismatched = start(stack, binary, "coordinator", uri, auth, operator=operator,
                              saga_urls=peers, control={"QUEUE_BOUND": "30", "RECOVERY_RESERVE": "1"})
        expect(call("start", f"dc18-mismatched|1|{expiry}", instance=mismatched),
               (503, b"RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH"))
        expect(call("start-status", "dc18-mismatched", instance=other_port)[0], 404)
        expect(coordinator("SELECT physical_limit,compensation_reserve,result_reserve FROM ns_recovery_queue_profile;"), "3|1|1")
        expect(pending(), "1")
        send(f"{charging}:reserve:command")
        expect(call("receive", wire(stock, f"{charging}:reserve:result"))[0], 200)
        send(f"{charging}:charge:command")
        declined = wire(payment, f"{charging}:charge:result")
        cancellation = begin("dc18-compensation")
        send(f"{cancellation}:reserve:command")
        expect(call("cancel", f"{cancellation}|dc18-cancel|0|cancel in flight", operator)[0], 200)
        continuing = begin("dc18-continuation")
        send(f"{continuing}:reserve:command")

        # Hold the first queue insert after admission. PostgreSQL must see both
        # requests blocked before release, including any waiter on the capacity gate.
        keys = ("dc18-normal-a", "dc18-normal-b")
        # A later producer must not change an already pinned pool through deferred
        # queue writes. Keep the replacement valid under the SQL constraints.
        coordinator("""
            CREATE FUNCTION redirect_reserve() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE ns_recovery_queue_profile SET physical_limit=4,compensation_reserve=2;
                IF FOUND THEN PERFORM nextval('fixture_capacity_rewrites'); END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER redirect_reserve AFTER INSERT ON saga_queue
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION redirect_reserve();
        """)
        expect(call("start", f"{keys[0]}|1|{expiry}", instance=other_port),
               (503, b"RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH"))
        expect(coordinator("SELECT last_value FROM fixture_capacity_rewrites;"), "3")
        expect(coordinator("SELECT physical_limit,compensation_reserve,result_reserve FROM ns_recovery_queue_profile;"),
               "3|1|1")
        expect(call("start-status", keys[0])[0], 404)
        expect(pending(), "0")
        coordinator("DROP TRIGGER redirect_reserve ON saga_queue;")
        # Keep the profile intact but consume protected capacity after the admitted start writes.
        coordinator("""
            CREATE SEQUENCE fixture_queue_overflow_seen;
            CREATE FUNCTION overflow_pending_queue() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO saga_queue(message_id,wire) VALUES ('fixture-overflow:reserve:command',NEW.wire);
                IF TG_ARGV[0]='4' THEN
                    INSERT INTO saga_queue(message_id,wire) VALUES
                        ('fixture-overflow:release:command',NEW.wire),
                        ('fixture-overflow:reserve:result',NEW.wire);
                END IF;
                IF (SELECT count(*) FROM saga_queue WHERE receipt IS NULL) <> TG_ARGV[0]::integer THEN
                    RAISE EXCEPTION 'unexpected pending count during deferred queue overflow';
                END IF;
                PERFORM nextval('fixture_queue_overflow_seen');
                RETURN NULL;
            END $$;
        """)
        for attempt, total in enumerate((2, 4), 1):
            coordinator("""
                CREATE CONSTRAINT TRIGGER overflow_pending_queue AFTER INSERT ON saga_queue
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (NEW.message_id LIKE '%:reserve:command' AND NEW.message_id NOT LIKE 'fixture-overflow:%')
                    EXECUTE FUNCTION overflow_pending_queue(:'total');
            """, total=total)
            expect(call("start", f"{keys[0]}|1|{expiry}", instance=other_port),
                   (503, b"RECOVERY_QUEUE_PAUSED:PROFILE_MISMATCH"))
            expect(coordinator("SELECT last_value,is_called FROM fixture_queue_overflow_seen;"), f"{attempt}|t")
            expect(call("start-status", keys[0])[0], 404)
            expect(pending(), "0")
            expect(coordinator("SELECT count(*) FROM saga_queue WHERE message_id LIKE 'fixture-overflow:%';"), "0")
            coordinator("DROP TRIGGER overflow_pending_queue ON saga_queue;")
        coordinator("DROP FUNCTION overflow_pending_queue(); DROP SEQUENCE fixture_queue_overflow_seen;")
        with ThreadPoolExecutor(max_workers=2) as executor:
            with hold_table(coordinator, "saga_queue") as blocked:
                requests = [executor.submit(call, "start", f"{key}|1|{expiry}", instance=target)
                            for key, target in zip(keys, (port, other_port))]
                blocked(2)
                expect(pending(), "0")
            replies = [attempt.result(timeout=10) for attempt in requests]
        expect(sorted(status for status, _ in replies), [200, 503])
        (winner,) = (i for i, (status, _) in enumerate(replies) if status == 200)
        normal = json.loads(replies[winner][1])["sagaId"]
        expect(call("start-status", keys[1 - winner], instance=other_port)[0], 404)
        expect(pending(), "1")

        # Both reserved lanes remain available across service instances.
        expect(call("start", f"dc18-blocked|1|{expiry}")[0], 503)
        expect(call("receive", wire(stock, f"{cancellation}:reserve:result"), instance=other_port)[0], 200)
        expect(state(cancellation), "COMPENSATING|2")
        expect(call("receive", wire(stock, f"{continuing}:reserve:result"))[0], 200)
        expect(state(continuing), "CHARGING|1")
        expect(pending(), "3")
        before = coordinator("SELECT count(*) FROM nd_dc03_inbox")
        expect(call("receive", declined), (503, b"RECOVERY_QUEUE_PAUSED:PHYSICAL_BOUND"))
        expect(coordinator("SELECT count(*) FROM nd_dc03_inbox"), before)
        expect(state(charging), "CHARGING|1")
        expect(pending(), "3")
        # All subsequent calls are barriers on committed state, not sleeps.
        send()
        expect(handed_off(f"{normal}:reserve:command"), "t")
        send(instance=other_port)
        expect(handed_off(f"{cancellation}:release:command"), "t")
        send()
        expect(handed_off(f"{continuing}:charge:command"), "t")
        assert "DC18_QUEUE_PAUSED reason=PHYSICAL_BOUND role=coordinator lane=COMPENSATION maxPending=3" in process_log(proc.pid)

        accepted = call("receive", declined, instance=other_port)
        expect(accepted[0], 200)
        expect(call("receive", declined), accepted)
        expect(state(charging), "COMPENSATING|2")
        send(f"{charging}:release:command")
        for saga in (charging, cancellation):
            expect(stock("SELECT releases FROM reservation WHERE saga_id=:'saga'", saga=saga), "1")

        # Keep the normal lane continuously eligible during recovery selection. Both
        # coordinators take turns through the same automatic selector used by runDispatcher.
        expect(pending(), "0")
        for cycle in range(6):
            compensation = begin(f"dc18-fair-release-{cycle}")
            send(f"{compensation}:reserve:command")
            expect(call("cancel", f"{compensation}|fair-cancel-{cycle}|0|restore capacity", operator)[0], 200)
            result = begin(f"dc18-fair-result-{cycle}")
            send(f"{result}:reserve:command")
            normal = begin(f"dc18-fair-normal-{cycle}")
            with ThreadPoolExecutor(max_workers=2) as executor:
                arrivals = [executor.submit(call, "receive", wire(stock, f"{saga}:reserve:result"), instance=instance)
                            for saga, instance in ((compensation, port), (result, other_port))]
                for arrival in arrivals:
                    expect(arrival.result(timeout=10)[0], 200)
            release_key, result_key = f"{compensation}:release:command", f"{result}:charge:command"
            expect(pending(), "3")
            for caller in range(4):
                send(instance=(port, other_port)[(cycle + caller) % 2])
                if handed_off(release_key) == handed_off(result_key) == "t":
                    break
                if handed_off(f"{normal}:reserve:command") == "t":
                    normal = begin(f"dc18-fair-refill-{cycle}-{caller}")
            expect(handed_off(release_key), "t")
            expect(handed_off(result_key), "t")
            expect(stock("SELECT releases FROM reservation WHERE saga_id=:'saga'", saga=compensation), "1")
            expect(payment("SELECT count(*) FROM payment_decision WHERE saga_id=:'saga'", saga=result), "1")
            if handed_off(f"{normal}:reserve:command") != "t":
                send(f"{normal}:reserve:command")
            expect(pending(), "0")
        print("DC-18 checkout PASS: two-instance admission, reserved recovery, sustained normal-lane pressure and same-key retry")

        with _hold_fixture_lock(coordinator, """
            SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended('neton-saga:recovery-queue:dc03:checkout',0));
        """.strip(), "recovery queue admission gate"):
            expect(call("start", f"dc18-busy|1|{expiry}", instance=other_port),
                   (503, b"RECOVERY_QUEUE_PAUSED:GATE_BUSY"))
            expect(call("start-status", "dc18-busy")[0], 404)
            expect(pending(), "0")
        send(f"{begin('dc18-busy')}:reserve:command")
        expect(pending(), "0")

        blocked_key = "dc18-profile-lock"
        with ThreadPoolExecutor(max_workers=1) as executor:
            with _hold_fixture_lock(coordinator, """
                LOCK TABLE ns_recovery_queue_profile IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
            """.strip(), "recovery capacity profile") as blocked:
                pending_start = executor.submit(call, "start", f"{blocked_key}|1|{expiry}", instance=other_port)
                blocked(1)
                expect(pending_start.result(timeout=6), (503, b"RECOVERY_QUEUE_PAUSED:GATE_BUSY"))
                expect(call("start-status", blocked_key)[0], 404)
                expect(pending(), "0")
        send(f"{begin(blocked_key)}:reserve:command")
        expect(pending(), "0")
        print("DC-18 profile lock PASS: admission pauses without recording the key; original key recovers")

        count_key = "dc18-count-lock"
        before_count = coordinator("SELECT count(*) FROM saga_state;")
        with ThreadPoolExecutor(max_workers=1) as executor:
            with _hold_fixture_lock(coordinator, """
                LOCK TABLE saga_queue IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
            """.strip(), "recovery pending-count read") as blocked:
                pending_start = executor.submit(call, "start", f"{count_key}|1|{expiry}", instance=other_port)
                blocked(1)
                expect(pending_start.result(timeout=6), (503, b"RECOVERY_QUEUE_PAUSED:GATE_BUSY"))
                expect(call("start-status", count_key)[0], 404)
                expect(coordinator("SELECT count(*) FROM saga_state;"), before_count)
                expect(coordinator("""
                    SELECT pg_try_advisory_xact_lock(hashtextextended('neton-saga:recovery-queue:dc03:checkout',0));
                """), "t")
        count_recovered = begin(count_key)
        expect(begin(count_key), count_recovered)
        expect(pending(), "1")
        send(f"{count_recovered}:reserve:command")
        expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=count_recovered), "1")
        expect(pending(), "0")
        print("DC-18 pending count lock PASS: bounded pause releases admission gate; original key recovers once")

        insert_key = "dc18-insert-lock"
        before_insert = coordinator("SELECT count(*) FROM saga_state;")
        with ThreadPoolExecutor(max_workers=1) as executor:
            # EXCLUSIVE permits the capacity SELECT but holds the subsequent INSERT.
            with hold_table(coordinator, "saga_queue") as blocked:
                attempt = executor.submit(call, "start", f"{insert_key}|1|{expiry}", instance=other_port)
                blocked(1)
                expect(attempt.result(timeout=6), (503, b"RECOVERY_QUEUE_PAUSED:GATE_BUSY"))
                expect(call("start-status", insert_key)[0], 404)
                expect(coordinator("SELECT count(*) FROM saga_state;"), before_insert)
                expect(pending(), "0")
                expect(coordinator("""
                    SELECT pg_try_advisory_xact_lock(hashtextextended('neton-saga:recovery-queue:dc03:checkout',0));
                """), "t")
        recovered = begin(insert_key)
        expect(begin(insert_key), recovered)
        expect(pending(), "1")
        send(f"{recovered}:reserve:command")
        expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=recovered), "1")
        expect(pending(), "0")
        print("DC-18 queue write lock PASS: admitted insert rolls back and original key recovers once")

        coordinator("""
            CREATE SEQUENCE fixture_dispatch_attempt;
            CREATE FUNCTION fixture_fail_first_dispatch() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF nextval('fixture_dispatch_attempt') = 1 THEN
                    RAISE EXCEPTION 'transient dispatch fixture';
                END IF;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER fixture_dispatch_before_write BEFORE UPDATE OF attempted ON saga_queue
              FOR EACH ROW WHEN (NOT OLD.attempted AND NEW.attempted)
              EXECUTE FUNCTION fixture_fail_first_dispatch();
        """)
        recovered = begin("dc18-worker-recovery")
        message = f"{recovered}:reserve:command"
        original_wire = wire(coordinator, message)
        worker, _ = start(stack, binary, "coordinator", uri, auth, operator=operator,
                          saga_urls=peers, control=capacity, auto=True)
        end = time.monotonic() + 8
        while handed_off(message) != "t":
            if worker.poll() is not None or time.monotonic() >= end:
                raise AssertionError("automatic worker stopped after the failed dispatch transaction")
            time.sleep(.025)
        expect(coordinator("SELECT last_value FROM fixture_dispatch_attempt;"), "2")
        expect(process_log(worker.pid).count("SAGA_WORKER_PAUSED role=coordinator stage=dispatch error="), 1)
        expect(wire(coordinator, message), original_wire)
        expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=recovered), "1")
        expect(stock("SELECT count(*) FROM nd_dc03_inbox WHERE message_id=:'id';", id=message), "1")
        expect(pending(), "0")
        print("DC-18 checkout PASS: automatic worker survives a failed transaction and dispatches the original intent once")

        stop(worker)
        coordinator("DROP TRIGGER fixture_dispatch_before_write ON saga_queue;")
        automatic_release = begin("dc18-auto-release")
        send(f"{automatic_release}:reserve:command")
        expect(call("cancel", f"{automatic_release}|dc18-auto-cancel|0|restore capacity", operator)[0], 200)
        automatic_result = begin("dc18-auto-result")
        send(f"{automatic_result}:reserve:command")
        automatic_normal = begin("dc18-auto-normal")
        for saga in (automatic_release, automatic_result):
            expect(call("receive", wire(stock, f"{saga}:reserve:result"))[0], 200)
        jobs = (f"{automatic_release}:release:command", f"{automatic_result}:charge:command",
                f"{automatic_normal}:reserve:command")
        original_wires = {message: wire(coordinator, message) for message in jobs}
        expect(pending(), "3")
        refused_key = "dc18-auto-while-full"
        expect(call("start", f"{refused_key}|1|{expiry}", instance=other_port), (503, b"RECOVERY_QUEUE_PAUSED:PHYSICAL_BOUND"))
        expect(call("start-status", refused_key)[0], 404)

        # Neither worker may select work until PostgreSQL observes both automatic loops waiting.
        with _hold_fixture_lock(coordinator, """
            LOCK TABLE saga_queue IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
        """.strip(), "automatic recovery selectors") as blocked:
            workers = [start(stack, binary, "coordinator", uri, auth, operator=operator,
                             saga_urls=peers, control=capacity, auto=True)[0] for _ in range(2)]
            blocked(2)
        end = time.monotonic() + 12
        while any(handed_off(message) != "t" for message in jobs):
            if any(process.poll() is not None for process in workers) or time.monotonic() >= end:
                raise AssertionError("automatic workers did not drain all three occupied lanes")
            time.sleep(.025)
        for process in workers:
            stop(process)
        expect(pending(), "0")
        expect({message: wire(coordinator, message) for message in jobs}, original_wires)
        expect(stock("SELECT releases FROM reservation WHERE saga_id=:'id';", id=automatic_release), "1")
        expect(payment("SELECT count(*) FROM payment_decision WHERE saga_id=:'id';", id=automatic_result), "1")
        expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=automatic_normal), "1")
        for sql, message in ((stock, jobs[0]), (payment, jobs[1]), (stock, jobs[2])):
            expect(sql("SELECT count(*) FROM nd_dc03_inbox WHERE message_id=:'key';", key=message), "1")
        admitted = begin(refused_key)
        expect(call("start-status", refused_key)[0], 200)
        expect(begin(refused_key), admitted)
        admitted_message = f"{admitted}:reserve:command"
        expect(handed_off(admitted_message), "f")
        send(admitted_message)
        send(admitted_message, instance=other_port)
        expect(stock("SELECT count(*) FROM nd_dc03_inbox WHERE message_id=:'key';", key=admitted_message), "1")
        expect(pending(), "0")
        print("DC-18 automatic saturation PASS: two PostgreSQL-gated workers drained all reserved lanes once; refused key recovered")

        abandoned = begin("dc18-abandoned-normal")
        abandoned_message = f"{abandoned}:reserve:command"
        abandoned_wire = wire(coordinator, abandoned_message)
        replacement_key = "dc18-after-abandoned"
        expect(call("start", f"{replacement_key}|1|{expiry}", instance=other_port),
               (503, b"RECOVERY_QUEUE_PAUSED:NORMAL_LIMIT"))
        expect(call("start-status", replacement_key)[0], 404)
        cancellation = f"{abandoned}|dc18-unsent-cancel|0|release unused capacity"
        decision = call("cancel", cancellation, operator)
        expect(decision[0], 200)
        expect(state(abandoned), "CANCELLED|1")
        expect(call("cancel", cancellation, operator, instance=other_port), decision)
        expect(call("dispatch", abandoned_message), (200, b"RECONCILE_ONLY"))
        expect(coordinator("SELECT attempted,receipt IS NULL FROM saga_queue WHERE message_id=:'id';", id=abandoned_message),
               "f|t")
        expect(wire(coordinator, abandoned_message), abandoned_wire)
        expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=abandoned), "0")
        replacement = begin(replacement_key)
        expect(begin(replacement_key), replacement)
        send(f"{replacement}:reserve:command", instance=other_port)
        expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=replacement), "1")
        expect(pending(), "1")  # The cancelled intent remains as history, not usable work.
        print("DC-18 cancelled intent PASS: an unsent cancellation returns capacity without removing history")

        ack_held, release_ack = threading.Event(), threading.Event()

        class HoldReserveAck(BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def do_POST(self):
                expect(self.path, "/saga/receive")
                expect(self.headers["Authorization"], "Bearer " + auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                status, ack = request(stock_port, self.path, raw, auth)
                expect(status, 200)
                ack_held.set()
                if not release_ack.wait(8):
                    self.send_error(503)
                    return
                self.send_response(200)
                self.send_header("Content-Length", str(len(ack)))
                self.end_headers()
                self.wfile.write(ack)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), HoldReserveAck))
        relay_thread = threading.Thread(target=relay.serve_forever, daemon=True)
        relay_thread.start()
        stack.callback(relay_thread.join)
        stack.callback(relay.shutdown)
        proxied, proxied_port = start(stack, binary, "coordinator", uri, auth, operator=operator, control=capacity,
                                     saga_urls=dict(peers, stock=f"http://127.0.0.1:{relay.server_port}"))
        in_flight = begin("dc18-result-before-ack")
        message_id = f"{in_flight}:reserve:command"
        next_key = "dc18-res-next"
        with ThreadPoolExecutor(max_workers=1) as executor:
            delayed = executor.submit(call, "dispatch", message_id, instance=proxied_port)
            try:
                expect(ack_held.wait(5), True)
                expect(call("start", f"{next_key}|1|{expiry}", instance=other_port),
                       (503, b"RECOVERY_QUEUE_PAUSED:NORMAL_LIMIT"))
                expect(call("start-status", next_key)[0], 404)
                result_wire = wire(stock, f"{in_flight}:reserve:result")
                response = call("receive", result_wire, instance=other_port)
                expect(response[0], 200)
                expect(call("receive", result_wire), response)
                expect(state(in_flight), "CHARGING|1")
                expect(handed_off(message_id), "f")
                admitted = begin(next_key)
                expect(begin(next_key), admitted)
                expect(handed_off(message_id), "f")  # Capacity cannot manufacture a transport receipt.
            finally:
                release_ack.set()
            expect(delayed.result(timeout=8), (200, b"HANDED_OFF"))
        stop(proxied)
        send(f"{admitted}:reserve:command", instance=other_port)
        for saga in (in_flight, admitted):
            expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=saga), "1")
        print("DC-18 result-before-ACK PASS: committed outcome returns capacity without synthesizing a receipt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=lambda value: str(Path(value).resolve()))
    run(parser.parse_args().binary)

"""Real Neton HTTP / PostgreSQL: automatic relay through lost, mismatched, and valid durable receipts."""

import argparse
import json
import os
import secrets
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import _hold_fixture_lock, database, expect, install_target_timeout_checks, request, start, stop
from durable_outbox_copy import wait_for


def run(binary, *, deferred=False):
    with ExitStack() as stack:
        sender_uri, send_sql = stack.enter_context(database("outbox"))
        receiver_uri, recv_sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, token)
        first_commit = threading.Event()
        finish_first = threading.Event()
        third_seen = threading.Event()
        finish_third = threading.Event()
        observed = []
        disconnects = []
        stalled = []
        late = []

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/outbox/receive")
                wire = self.rfile.read(int(self.headers["Content-Length"]))
                expect(self.headers["Authorization"], "Bearer " + token)
                status, reply = request(receiver, self.path, wire, token)
                expect(status, 200)
                if json.loads(wire)["payload"] == "19":
                    late.append((wire, reply))
                    if len(late) == 1:
                        expect(send_sql("""
                            UPDATE nd_outbox SET lease_until=clock_timestamp()+interval '1 second'
                            WHERE payload='19' AND delivery_state='LEASED' AND attempts=1
                              AND lease_until>clock_timestamp()+interval '1 second' RETURNING attempts;
                        """), "1")
                    attempt = 0
                elif json.loads(wire)["payload"] == "17":
                    stalled.append((wire, reply))
                    attempt = 0
                elif json.loads(wire)["payload"] == "11":
                    disconnects.append((wire, reply))
                    if len(disconnects) == 1:
                        return  # Live sender receives EOF after the receiver committed.
                    attempt = 0
                else:
                    observed.append((wire, reply))
                    attempt = len(observed)
                if attempt == 1:
                    first_commit.set()
                    finish_first.wait(15)
                    return  # No HTTP response, after the receiver returned its committed receipt.
                if attempt == 2:
                    wrong = json.loads(reply)
                    wrong["identity"]["messageId"] = "not-the-original-message"
                    reply = json.dumps(wrong).encode()
                elif attempt == 3:
                    third_seen.set()
                    finish_third.wait(15)
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        proxy = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        serving = threading.Thread(target=proxy.serve_forever, daemon=True)
        serving.start()
        stack.callback(serving.join)
        stack.callback(proxy.shutdown)
        stack.callback(finish_first.set)
        stack.callback(finish_third.set)
        send_sql("UPDATE nd_outbox_writer SET dispatch_limit=1;")
        worker, port = start(stack, binary, "outbox", sender_uri, token, proxy.server_port)
        expiry = int(send_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        status, ref = request(port, "/outbox/join", json.dumps({"key": "relay", "payload": "7", "deadline": expiry}), token)
        expect(status, 200)
        assert first_commit.wait(10), "worker did not route the committed message"
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(send_sql("SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox;"), "LEASED|1|t")
        status, other = request(port, "/outbox/submit", json.dumps({"key": "other", "payload": "8", "deadline": expiry,
                                                                 "destination": "unconfigured"}), token)
        expect(status, 200)
        worker.kill()
        worker.wait(5)
        finish_first.set()
        # Observe two completed scheduler turns with the previous worker's outstanding lease.
        send_sql("""
            UPDATE nd_outbox SET lease_until=clock_timestamp()+interval '1 minute' WHERE delivery_state='LEASED';
            CREATE SEQUENCE fixture_relay_turns;
            CREATE FUNCTION witness_relay_turn() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('fixture_relay_turns'); RETURN NULL; END;
            $$;
            CREATE TRIGGER relay_turn BEFORE UPDATE OF delivery_state ON nd_outbox
                FOR EACH STATEMENT EXECUTE FUNCTION witness_relay_turn();
        """)
        restarted, port = start(stack, binary, "outbox", sender_uri, token, proxy.server_port)
        deadline = time.monotonic() + 8
        while int(send_sql("SELECT last_value FROM fixture_relay_turns;")) < 3:
            assert time.monotonic() < deadline, "replacement scheduler did not poll durable storage"
            time.sleep(.02)
        expect(send_sql("SELECT delivery_state,attempts FROM nd_outbox WHERE operation_id=:'id';", id=other.decode()),
               "READY|0")
        # Advance the abandoned lease in the database, without sleeping for a wall-clock timeout.
        send_sql("UPDATE nd_outbox SET lease_until=clock_timestamp() WHERE delivery_state='LEASED';")
        assert third_seen.wait(10), "bad receipt stopped automatic retry or stranded the lease"
        expect(send_sql("""SELECT delivery_state,attempts,receipt_id IS NULL,last_outcome FROM nd_outbox
                            WHERE operation_id=:'id';""", id=ref.decode()),
               "LEASED|3|t|UNCONFIRMED")
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(len(set(observed)), 1)
        wire, receipt = (json.loads(part) for part in observed[0])
        expect(wire["identity"]["invocationId"], ref.decode())
        # Hold the real ACK across a renewal. The new grant must settle the same attempt.
        lease = """SELECT lease_token,lease_until FROM nd_outbox WHERE operation_id=:'id'
                   AND delivery_state='LEASED' AND attempts=3 AND receipt_id IS NULL"""
        owner, granted = send_sql(lease + ";", id=ref.decode()).split("|")
        wait_for(lambda: send_sql(lease + """
                     AND lease_token=:'owner' AND lease_until>:'granted'::timestamptz
                     AND lease_until<=to_timestamp(accept_until);
                 """, id=ref.decode(), owner=owner, granted=granted),
                 bool, "EVENT extended the same token before the held ACK")
        finish_third.set()
        wanted = f"HANDED_OFF|3|{receipt['receiptId']}"
        deadline = time.monotonic() + 8
        while send_sql("""SELECT delivery_state,attempts,coalesce(receipt_id,'-') FROM nd_outbox
                          WHERE operation_id=:'id';""", id=ref.decode()) != wanted:
            assert time.monotonic() < deadline, "matching durable receipt did not complete handoff"
            time.sleep(.02)
        expect(send_sql("SELECT count(*) FROM outbox_fixture_business;"), "1")
        expect(recv_sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")
        expect(len(observed), 3)
        print("DC-05 EVENT renewal PASS: same attempt confirmed after renewal, one effect")

        status, disconnected = request(port, "/outbox/join",
            json.dumps({"key": "disconnect", "payload": "11", "deadline": expiry}), token)
        expect(status, 200)
        deadline = time.monotonic() + 8
        while send_sql("""SELECT delivery_state,attempts,receipt_id IS NOT NULL FROM nd_outbox
                          WHERE operation_id=:'id';""", id=disconnected.decode()) != "HANDED_OFF|2|t":
            assert time.monotonic() < deadline, "live worker did not recover the dropped connection"
            time.sleep(.02)
        expect(restarted.poll(), None)
        expect(len(disconnects), 2)
        expect(disconnects[0], disconnects[1])
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "18|2")
        expect(recv_sql("SELECT count(*) FROM nd_dc03_inbox;"), "2")
        print("Automatic Neton HTTP Outbox PASS: cross-process claim cap, lost/wrong receipt recovery, stable identity, one effect")
        print("DC-02 PASS: live sender recovered post-commit connection loss without duplicate effect")

        stop(restarted)
        # The receiver has committed. Stall only the first matching ACK write, not claim or replay.
        send_sql("""
            CREATE SEQUENCE fixture_ack_attempt;
            CREATE FUNCTION stall_first_ack() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.delivery_state='HANDED_OFF' AND nextval('fixture_ack_attempt')=1 THEN
                    PERFORM pg_sleep(30);
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER stall_ack BEFORE UPDATE ON nd_outbox FOR EACH ROW EXECUTE FUNCTION stall_first_ack();
        """)
        worker, port = start(stack, binary, "outbox", sender_uri, token, proxy.server_port, outbox_drain=True)
        status, key = request(port, "/outbox/join",
            json.dumps({"key": "slow-ack", "payload": "17", "deadline": expiry}), token)
        expect(status, 200)
        wait_for(lambda: send_sql("SELECT is_called FROM fixture_ack_attempt;"), lambda called: called == "t",
                 "settlement did not reach the slow statement")
        wait_for(lambda: send_sql("""
            SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
              AND wait_event='PgSleep' AND query LIKE '%UPDATE nd_outbox SET lease_token%';
        """), lambda n: n == "1", "settlement did not stall")
        wait_for(lambda: send_sql("""
            SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event='PgSleep';
        """), lambda n: n == "0", "settlement statement was not bounded")
        expect(request(port, "/outbox/await-relay", "", token), (200, b"WORKER_FAILED"))
        expect(send_sql("""
            SELECT delivery_state,attempts,receipt_id IS NULL,lease_until>clock_timestamp()
            FROM nd_outbox WHERE operation_id=:'id' FOR UPDATE NOWAIT;
        """, id=key.decode()), "LEASED|1|t|t")
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "35|3")
        stop(worker)
        install_target_timeout_checks(send_sql)
        send_sql("""
            UPDATE nd_outbox SET lease_until=clock_timestamp() WHERE operation_id=:'id';
            CREATE TRIGGER verify_dispatch_limits BEFORE UPDATE ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION dc42_check_timeouts(:'DBNAME');
        """, id=key.decode())
        _, port = start(stack, binary, "outbox", sender_uri, token, proxy.server_port, outbox_drain=True)
        original = json.loads(stalled[0][1])["receiptId"]
        expect(request(port, "/outbox/await-relay", "", token), (200, original.encode()))
        expect(send_sql("SELECT delivery_state,attempts,receipt_id FROM nd_outbox WHERE operation_id=:'id';",
                        id=key.decode()), f"HANDED_OFF|2|{original}")
        expect(stalled, [stalled[0], stalled[0]])
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "35|3")
        print("DC-05/DC-42 Outbox PASS: bounded ACK rollback, tighter host limits, exact replay after restart")

        send_sql("""
            CREATE SEQUENCE late_ack_witness;
            CREATE FUNCTION stall_late_ack() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.payload='19' AND NEW.delivery_state='HANDED_OFF' AND OLD.attempts=1
                    AND OLD.lease_until>clock_timestamp() THEN
                    PERFORM nextval('late_ack_witness');
                    PERFORM pg_sleep_until(OLD.lease_until+interval '1 millisecond');
                END IF;
                RETURN NULL;
            END $$;
            CREATE :kind TRIGGER late_ack AFTER UPDATE ON nd_outbox :timing
                FOR EACH ROW EXECUTE FUNCTION stall_late_ack();
        """, kind="CONSTRAINT" if deferred else "", timing="DEFERRABLE INITIALLY DEFERRED" if deferred else "")
        status, key = request(port, "/outbox/join",
            json.dumps({"key": "late-ack", "payload": "19", "deadline": expiry}), token)
        expect(status, 200)
        final = wait_for(lambda: send_sql("""
            SELECT attempts,receipt_id FROM nd_outbox WHERE operation_id=:'id' AND delivery_state='HANDED_OFF';
        """, id=key.decode()), bool, "settlement after in-statement expiry")
        expect(send_sql("SELECT last_value,is_called FROM late_ack_witness;"), "1|t")
        expect(final, f"2|{json.loads(late[0][1])['receiptId']}")
        expect(late, [late[0], late[0]])
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "54|4")
        phase = "deferred" if deferred else "in-statement"
        print(f"DC-05 EVENT PASS: {phase} lease expiry rolls back; original receipt confirmed on replay")


def cancel_during_renewal(binary):
    with ExitStack() as stack:
        sender_uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, recv = stack.enter_context(database("receiver"))
        token, control = secrets.token_hex(32), secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, token)
        sql("""
            CREATE FUNCTION hold_event_renewal() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM pg_advisory_xact_lock(50501);
                RETURN NEW;
            END $$;
            CREATE TRIGGER hold_renewal AFTER UPDATE OF lease_until ON nd_outbox
                FOR EACH ROW WHEN (OLD.delivery_state='LEASED' AND NEW.delivery_state='LEASED'
                    AND OLD.lease_token=NEW.lease_token AND NEW.lease_until>OLD.lease_until)
                EXECUTE FUNCTION hold_event_renewal();
        """)
        worker, port = start(stack, binary, "outbox", sender_uri, token, receiver,
                             trace={"EVENT_STOP_TOKEN": control})
        path = "/fixture/event-worker/"
        expect(request(port, path + "cancel", "", token)[0], 401)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        snapshot = """SELECT to_jsonb(o) FROM nd_outbox o WHERE delivery_state='LEASED'
                      AND attempts=1 AND receipt_id IS NULL AND lease_token IS NOT NULL
                      AND lease_until>clock_timestamp()"""
        with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(50501);",
                                "EVENT renewal after update") as blocked:
            status, ref = request(port, "/outbox/join",
                                  json.dumps({"key": "shutdown", "payload": "7", "deadline": expiry}), token)
            expect(status, 200)
            blocked(1)
            # Cancel before unlocking, but join only after the driver can finish its statement.
            status, receipt = request(port, path + "cancel", "", control)
            expect(status, 200)
            before = json.loads(sql(snapshot + ";"))
            expect(before["operation_id"], ref.decode())
        expect(request(port, path + "join", "", control), (200, b"stopped"))
        expect(worker.poll(), None)
        expect(json.loads(sql(snapshot + " FOR UPDATE NOWAIT;")), before)
        expect(recv("SELECT receipt_id FROM nd_dc03_inbox;"), receipt.decode())
        expect(recv("SELECT balance,applies FROM ledger;"), "7|1")

        # Leave the stopped process alive. Only the replacement may reclaim this exact message.
        sql("UPDATE nd_outbox SET lease_until=clock_timestamp() WHERE operation_id=:'id';", id=ref.decode())
        _, replacement = start(stack, binary, "outbox", sender_uri, token, receiver, outbox_drain=True)
        expect(request(replacement, "/outbox/await-relay", "", token), (200, receipt))
        expect(sql("""SELECT message_id,delivery_state,attempts,receipt_id,lease_token IS NULL,lease_until IS NULL
                      FROM nd_outbox WHERE operation_id=:'id';""", id=ref.decode()),
               f"{before['message_id']}|HANDED_OFF|2|{receipt.decode()}|t|t")
        expect(recv("SELECT receipt_id FROM nd_dc03_inbox;"), receipt.decode())
        expect(recv("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-05 EVENT shutdown PASS: cancelled renewal rolled back, original receipt recovered once")


def recover_suppressed_write(binary):
    with ExitStack() as stack:
        sender_uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, received = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, token)
        sql("""
            CREATE TABLE leaked_turn(state text);
            CREATE SEQUENCE attempted_turn;
            CREATE FUNCTION suppress_turn() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.delivery_state=TG_ARGV[0] THEN
                    PERFORM nextval('attempted_turn');
                    INSERT INTO leaked_turn VALUES (NEW.delivery_state);
                    RETURN NULL;
                END IF;
                RETURN NEW;
            END $$;
        """)
        for state in ("LEASED", "HANDED_OFF"):
            sql("""
                ALTER SEQUENCE attempted_turn RESTART;
                CREATE TRIGGER skip_turn BEFORE UPDATE OF delivery_state ON nd_outbox
                    FOR EACH ROW EXECUTE FUNCTION suppress_turn(:'state');
            """, state=state)
            worker, port = start(stack, binary, "outbox", sender_uri, token, receiver, outbox_drain=True)
            if state == "LEASED":
                expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
                body = json.dumps({"key": "skip-turn", "payload": "17", "deadline": expiry})
                status, original = request(port, "/outbox/join", body, token)
                expect(status, 200)
            wait_for(lambda: sql("SELECT is_called FROM attempted_turn;"), lambda v: v == "t", state)
            outcome = request(port, "/outbox/await-relay", "", token)
            stop(worker)
            # Sequence survives rollback, but transactional side effects must not.
            expect(sql("SELECT count(*) FROM leaked_turn;"), "0")
            expect(outcome, (200, b"WORKER_FAILED"))
            expect(sql("SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox;"),
                   "READY|0|t" if state == "LEASED" else "LEASED|1|t")
            expect(received("SELECT count(*) FROM nd_dc03_inbox;"), "0" if state == "LEASED" else "1")
            sql("DROP TRIGGER skip_turn ON nd_outbox;")
        sql("UPDATE nd_outbox SET lease_until=clock_timestamp();")
        _, port = start(stack, binary, "outbox", sender_uri, token, receiver, outbox_drain=True)
        expect(request(port, "/outbox/submit", body, token), (200, original))
        expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "1")
        wait_for(lambda: sql("SELECT delivery_state,attempts,receipt_id IS NOT NULL FROM nd_outbox;"),
                 lambda v: v == "HANDED_OFF|2|t", "original delivery did not settle")
        expect(received("SELECT balance,applies FROM ledger;"), "17|1")
        print("DC-05 PASS: suppressed claim and ACK roll back, original key recovers once")


def recover_saturated_outage(binary, *, skew=False, outage_seconds=60):
    with ExitStack() as stack:
        sender_uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, recv_sql = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        receiver_proc, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        producers = [start(stack, binary, "outbox", sender_uri, auth)[1] for _ in range(2)]
        expires = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;")) + (3600 if skew else 0)

        def submit(port, key):
            return request(port, "/outbox/submit", json.dumps({"key": key, "payload": "3", "deadline": expires}), auth)

        sql("""UPDATE nd_outbox_writer SET dispatch_limit=2;
               INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
               SELECT 'fixture','capacity','fixture',n::text,'v1:sha256:'||repeat('a',64),1 FROM generate_series(1,4071) n;
               CREATE TABLE fixture_retry_turn(message_id uuid,attempt int,kind text,planned timestamptz,observed timestamptz);
               CREATE FUNCTION witness_retry_turn() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN
                 IF NEW.delivery_state='LEASED' THEN
                   INSERT INTO fixture_retry_turn VALUES(NEW.message_id,NEW.attempts,'CLAIM',OLD.next_attempt_at,clock_timestamp());
                 ELSIF NEW.delivery_state='RETRY_WAIT' THEN
                   INSERT INTO fixture_retry_turn VALUES(NEW.message_id,NEW.attempts,'RETRY',NEW.next_attempt_at,clock_timestamp());
                 END IF;
                 RETURN NEW;
               END; $$;
               CREATE TRIGGER fixture_retry_turn BEFORE UPDATE OF delivery_state ON nd_outbox
                   FOR EACH ROW EXECUTE FUNCTION witness_retry_turn();
               CREATE SEQUENCE fixture_dispatch_polls;
               CREATE FUNCTION witness_dispatch_poll() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN PERFORM nextval('fixture_dispatch_polls'); RETURN NULL; END; $$;
               CREATE TRIGGER fixture_dispatch_poll BEFORE UPDATE OF delivery_state ON nd_outbox
                   FOR EACH STATEMENT EXECUTE FUNCTION witness_dispatch_poll();""")
        for index in range(24):
            expect(submit(producers[0], f"outage-{index}")[0], 200)
        with ThreadPoolExecutor(2) as workers:
            decisions = sorted(result.result() for result in (
                workers.submit(submit, producers[0], "limiter-a"), workers.submit(submit, producers[1], "limiter-b")))
        expect([status for status, _ in decisions], [200, 409])
        expect(decisions[1][1], b"ADMISSION_REJECTED")
        expect(sql("SELECT (SELECT count(*) FROM nd_submission),(SELECT count(*) FROM nd_outbox);"), "4096|25")

        online, two_inflight, release = (threading.Event() for _ in range(3))
        lock = threading.Lock()
        wires, active, peak = {}, 0, 0
        disconnected = []

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                nonlocal active, peak
                expect(self.path, "/outbox/receive")
                expect(self.headers["Authorization"], "Bearer " + auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                identity = json.loads(raw)["identity"]
                with lock:
                    expect(wires.setdefault(identity["messageId"], raw), raw)
                    if not online.is_set():
                        disconnected.append(identity["messageId"])
                        return  # Hard disconnect before forwarding anything to the receiver.
                with lock:
                    active += 1
                    if not release.is_set():
                        peak = max(peak, active)
                        if active == 2:
                            two_inflight.set()
                try:
                    if not release.wait(5):
                        raise AssertionError("fixture did not release the two in-flight deliveries")
                    status, receipt = request(receiver, self.path, raw, auth)
                    expect(status, 200)
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(receipt)))
                    self.end_headers()
                    self.wfile.write(receipt)
                finally:
                    with lock:
                        active -= 1

        proxy = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        serving = threading.Thread(target=proxy.serve_forever, daemon=True)
        serving.start()
        stack.callback(serving.join)
        stack.callback(proxy.shutdown)
        stack.callback(release.set)
        def start_workers(*, witness=False):
            return [start(stack, binary, "outbox", sender_uri, auth, proxy.server_port,
                          outbox_concurrency=2, outbox_drain=witness)
                    for _ in range(2)]

        workers = start_workers()

        def until(statement, wanted):
            deadline = time.monotonic() + 12
            while sql(statement) != wanted:
                if receiver_proc.poll() is not None:
                    raise AssertionError(f"DC-11 receiver exited during recovery: {receiver_proc.returncode}")
                if time.monotonic() >= deadline:
                    raise AssertionError(f"did not reach {wanted!r}: {sql(statement)!r}")
                time.sleep(.025)

        # Park only committed retries, never rewrite the dispatcher's own settlement.
        # Match the witnessed schedule exactly; a missing or altered deadline must fail.
        until("""
            WITH parked AS (
                UPDATE nd_outbox o SET next_attempt_at=w.planned+interval '1 hour'
                FROM fixture_retry_turn w
                WHERE o.delivery_state='RETRY_WAIT' AND o.attempts=2 AND o.message_id=w.message_id
                  AND w.kind='RETRY' AND w.attempt=2 AND o.next_attempt_at=w.planned
                RETURNING o.message_id
            )
            SELECT (SELECT count(*) FROM parked) + count(*) FROM nd_outbox o
            JOIN fixture_retry_turn w ON o.message_id=w.message_id AND w.kind='RETRY' AND w.attempt=2
            WHERE o.delivery_state='RETRY_WAIT' AND o.attempts=2 AND o.next_attempt_at=w.planned+interval '1 hour';
        """, "25")
        expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='RETRY_WAIT' AND attempts=2;"), "25")
        expect(sql("SELECT count(*) FROM nd_outbox WHERE receipt_id IS NOT NULL;"), "0")
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(submit(producers[0], "extra-during-outage"), (409, b"ADMISSION_REJECTED"))
        expect(submit(producers[1], "outage-0")[0], 200)

        for worker, _ in workers:
            stop(worker)
        parked = sql("SELECT string_agg(message_id::text || '/' || next_attempt_at::text,',' ORDER BY message_id) FROM nd_outbox;")
        if skew:
            # Only new connections in this disposable sender DB see the injected clock.
            # The receiver, monotonic HTTP timers and the real outage interval are independent.
            sql("""
                CREATE SCHEMA fixture_time;
                CREATE TABLE fixture_time.offset_seconds(seconds int NOT NULL);
                INSERT INTO fixture_time.offset_seconds VALUES (-3600);
                CREATE FUNCTION fixture_time.clock_timestamp() RETURNS timestamptz LANGUAGE sql VOLATILE AS $$
                    SELECT pg_catalog.clock_timestamp() + seconds * interval '1 second' FROM fixture_time.offset_seconds
                $$;
                ALTER DATABASE :"DBNAME" SET search_path TO fixture_time,pg_catalog,public;
            """)
            expect(sql("SELECT round(extract(epoch FROM clock_timestamp()-pg_catalog.clock_timestamp()));"), "-3600")
        else:
            online.set()
        restarted = start_workers(witness=True)
        for _, port in restarted:
            expect(request(port, "/outbox/await-poll", "", auth), (200, b"POLLED"))
        polls = int(sql("SELECT last_value FROM fixture_dispatch_polls;"))
        until(f"SELECT last_value>={polls + 8} FROM fixture_dispatch_polls;", "t")
        expect(sql("SELECT string_agg(message_id::text || '/' || next_attempt_at::text,',' ORDER BY message_id) FROM nd_outbox;"), parked)
        expect(sql("SELECT count(*) FROM fixture_retry_turn WHERE kind='CLAIM' AND attempt>2;"), "0")
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "0|0")
        if skew:
            # Keep the relay disconnected while both replacement workers continue polling.
            started = time.monotonic()
            # Keep shifts below the one-hour parked deadline while disconnected.
            shifts = [1800, -1800, 0] if outage_seconds >= 300 else []
            while time.monotonic() - started < outage_seconds:
                time.sleep(2)
                if shifts and time.monotonic() - started >= outage_seconds * (4 - len(shifts)) / 4:
                    offset = shifts.pop(0)
                    sql("UPDATE fixture_time.offset_seconds SET seconds=:'offset';", offset=offset)
                    expect(sql("SELECT round(extract(epoch FROM clock_timestamp()-pg_catalog.clock_timestamp()));"),
                           str(offset))
                current = int(sql("SELECT last_value FROM fixture_dispatch_polls;"))
                assert current > polls, "dispatch stopped polling during the outage"
                polls = current
                expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='RETRY_WAIT' AND attempts=2 AND receipt_id IS NULL;"), "25")
                expect(len(disconnected), 50)
                expect([worker.poll() for worker, _ in restarted], [None, None])
            expect(sql("SELECT string_agg(message_id::text || '/' || next_attempt_at::text,',' ORDER BY message_id) FROM nd_outbox;"), parked)
            expect(recv_sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(shifts, [])
            expect(submit(producers[0], "still-full"), (409, b"ADMISSION_REJECTED"))
            expect(submit(producers[1], "outage-0")[0], 200)
            online.set()
            sql("UPDATE fixture_time.offset_seconds SET seconds=3600;")
            expect(sql("SELECT round(extract(epoch FROM clock_timestamp()-pg_catalog.clock_timestamp()));"), "3600")
        else:
            sql("UPDATE nd_outbox SET next_attempt_at=clock_timestamp() WHERE delivery_state='RETRY_WAIT';")
        try:
            expect(two_inflight.wait(6), True)
            # Two other worker coroutines must actually poll while both slots are occupied.
            polls = int(sql("SELECT last_value FROM fixture_dispatch_polls;"))
            until(f"SELECT last_value>={polls + 4} FROM fixture_dispatch_polls;", "t")
            expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='LEASED';"), "2")
        finally:
            release.set()
        until("SELECT count(*) FROM nd_outbox WHERE delivery_state='HANDED_OFF' AND receipt_id IS NOT NULL;", "25")
        expect(receiver_proc.poll(), None)
        expect(peak, 2)
        expect(len(wires), 25)
        if skew:
            # Exercise both resumed response paths against the original committed identities.
            receipts = json.loads(sql("SELECT json_object_agg(message_id, receipt_id) FROM nd_outbox;"))

            def verify_receipt(raw):
                identity = json.loads(raw)["identity"]
                for operation in ("lookup", "receive"):
                    status, body = request(receiver, "/outbox/" + operation, raw, auth)
                    expect(status, 200)
                    reply = json.loads(body)
                    expect(reply["identity"], identity)
                    expect(reply["receiptId"], receipts[identity["messageId"]])
                    expect(reply["state"], "SUCCEEDED")

            with ThreadPoolExecutor(max_workers=2) as pool:
                list(pool.map(verify_receipt, wires.values()))
            expect(receiver_proc.poll(), None)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "75|25")
        expect(sql("SELECT count(*) FROM fixture_retry_turn WHERE kind='CLAIM' AND observed<planned;"), "0")
        expect(sql("""SELECT count(*) FROM fixture_retry_turn WHERE kind='RETRY' AND attempt=1
                       AND (planned-observed NOT BETWEEN interval '320 ms' AND interval '750 ms');"""), "0")
        expect(sql("""SELECT count(*) FROM fixture_retry_turn WHERE kind='RETRY' AND attempt=2
                       AND (planned-observed NOT BETWEEN interval '680 ms' AND interval '1500 ms');"""), "0")
        expect(sql("SELECT count(*) FROM nd_outbox WHERE attempts<>3;"), "0")
        expect(len(disconnected), 50)
        if skew:
            expect(sql("""SELECT count(*) FROM fixture_retry_turn WHERE kind='CLAIM' AND attempt=3
                       AND observed > pg_catalog.clock_timestamp()+interval '55 minutes';"""), "25")
            print("DC-11 receipt replay PASS: 25 lookups and 25 redeliveries, unchanged receipts and ledger")
            print(f"DC-11 SQL clock PASS: {outage_seconds}s disconnected polling, -1h to +1h sender skew, unchanged retry deadlines")
        expect([worker.poll() for worker, _ in restarted], [None, None])
        print("DC-11 Outbox PASS: saturated outage, persisted jitter and restart cutoff, two concurrent sends, one effect per message")


def recover_mixed_expiry(binary):
    with ExitStack() as stack:
        sender_uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, recv_sql = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        _, submitter = start(stack, binary, "outbox", sender_uri, auth)
        sql("UPDATE nd_outbox_writer SET dispatch_limit=1;")
        short = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+20;"))

        def submit(key, payload, deadline):
            status, operation = request(submitter, "/outbox/submit", json.dumps(dict(
                key=key, payload=payload, deadline=deadline, retentionDeadline=short + 3600)), auth)
            expect(status, 200)
            return operation.decode()

        attempted = submit("mixed-attempted", "7", short)
        committed_short, release_short, committed_live, release_live = (threading.Event() for _ in range(4))
        seen = []
        confirmed = {}
        lock = threading.Lock()
        live = {}

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/outbox/receive")
                expect(self.headers["Authorization"], "Bearer " + auth)
                wire = self.rfile.read(int(self.headers["Content-Length"]))
                event = json.loads(wire)
                operation = event["identity"]["invocationId"]
                with lock:
                    seen.append(operation)
                # An expired or unexpected dispatch must not reach the receiver.
                expect(operation in live or operation == attempted, True)
                status, receipt = request(receiver, self.path, wire, auth)
                expect(status, 200)
                with lock:
                    # Preserve the first wire/receipt, even if the regression sends it again.
                    confirmed.setdefault(operation, (wire, receipt))
                if operation == attempted:
                    committed_short.set()
                    assert release_short.wait(10), "short-deadline ACK barrier was not released"
                    return  # Never acknowledge the already-committed business effect.
                committed_live.set()
                assert release_live.wait(10), "live ACK barrier was not released"
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(receipt)))
                self.end_headers()
                self.wfile.write(receipt)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(release_short.set)
        stack.callback(release_live.set)
        old_worker, _ = start(stack, binary, "outbox", sender_uri, auth, relay.server_port)
        assert committed_short.wait(6), "short-deadline delivery did not commit on the receiver"
        old_worker.kill()
        old_worker.wait(timeout=5)
        release_short.set()
        short_wire, short_receipt = confirmed[attempted]
        original = json.loads(short_receipt)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(recv_sql("SELECT receipt_id::text FROM nd_dc03_inbox;"), original["receiptId"])
        expect(sql("""
            SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox WHERE operation_id=:'id';
        """, id=attempted), "LEASED|1|t")

        # Only submit through real HTTP; don't edit deadlines or synthesize attempts.
        unsent = [submit(f"mixed-unsent-{i}", "3", short) for i in range(65)]
        for payload in ("11", "13"):
            live[submit(f"mixed-live-{payload}", payload, short + 600)] = payload
        expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='READY' AND attempts=0;"), "67")
        sql("SELECT pg_sleep_until(to_timestamp(:'deadline'::bigint)+interval '1 millisecond');", deadline=short)
        expect(sql("""
            SELECT count(*) FILTER (WHERE accept_until<=extract(epoch FROM clock_timestamp())),
                   count(*) FILTER (WHERE accept_until>extract(epoch FROM clock_timestamp()))
            FROM nd_outbox;
        """), "66|2")

        snapshot = "SELECT to_jsonb(o) FROM nd_outbox o ORDER BY message_id FOR UPDATE;"
        before = sql(snapshot)
        sql("""
            CREATE SEQUENCE quarantine_witness;
            CREATE FUNCTION damage_quarantine() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET payload=payload||'0' WHERE message_id=NEW.message_id;
                PERFORM nextval('quarantine_witness');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER damage_quarantine AFTER UPDATE OF delivery_state ON nd_outbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.delivery_state='QUARANTINED')
                EXECUTE FUNCTION damage_quarantine();
        """)
        def single_attempt():
            # A sequence witnesses the trigger, not rollback. Stop retries and await
            # the worker failure so a later independent sweep cannot race the snapshot.
            with patch.dict(os.environ, DC03_OUTBOX_STOP_ON_FAILURE="1"):
                return start(stack, binary, "outbox", sender_uri, auth, relay.server_port, outbox_drain=True)

        damaged, port = single_attempt()
        wait_for(lambda: sql("SELECT is_called FROM quarantine_witness;"), lambda value: value == "t",
                 "EVENT quarantine reached deferred payload change")
        expect(request(port, "/outbox/await-relay", "", auth), (200, b"WORKER_FAILED"))
        expect(sql(snapshot), before)
        stop(damaged)
        expect(seen, [attempted])
        sql("DROP TRIGGER damage_quarantine ON nd_outbox;")

        # The final claim in this same transaction must not invalidate its earlier sweep.
        sql("""
            CREATE FUNCTION damage_swept_peer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET payload=payload||'0' WHERE message_id=(
                    SELECT message_id FROM nd_outbox WHERE delivery_state='QUARANTINED'
                    ORDER BY message_id LIMIT 1
                );
                IF NOT FOUND THEN RAISE EXCEPTION 'expected a swept peer'; END IF;
                PERFORM nextval('quarantine_witness');
                RETURN NULL;
            END $$;
        """)
        for kind, timing in (("", ""), ("CONSTRAINT", "DEFERRABLE INITIALLY DEFERRED")):
            sql("""
                ALTER SEQUENCE quarantine_witness RESTART;
                CREATE :kind TRIGGER damage_swept_peer AFTER UPDATE OF delivery_state ON nd_outbox :timing
                    FOR EACH ROW WHEN (NEW.delivery_state='LEASED') EXECUTE FUNCTION damage_swept_peer();
            """, kind=kind, timing=timing)
            damaged, port = single_attempt()
            wait_for(lambda: sql("SELECT is_called FROM quarantine_witness;"), lambda value: value == "t",
                     "EVENT claim changed a swept peer")
            expect(request(port, "/outbox/await-relay", "", auth), (200, b"WORKER_FAILED"))
            expect(sql(snapshot), before)
            stop(damaged)
            expect(seen, [attempted])
            expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
            sql("DROP TRIGGER damage_swept_peer ON nd_outbox;")
        print("DC-05/DC-11 EVENT PASS: claim drift rolls back the full sweep and attempt before network I/O")

        # Keep an older expired row locked across both live sends. One worker makes its first
        # sweep observable while the first healthy receipt is held at the relay.
        locked = unsent[0]
        with _hold_fixture_lock(sql, f"SELECT pg_backend_pid() FROM nd_outbox WHERE operation_id='{locked}' FOR UPDATE;",
                                "expired Outbox head"):
            try:
                restarted, _ = start(stack, binary, "outbox", sender_uri, auth, relay.server_port)
                assert committed_live.wait(6), "expired rows blocked the first live delivery"
                expect(sql("""
                    SELECT count(*) FILTER (WHERE delivery_state='QUARANTINED'),
                           count(*) FILTER (WHERE delivery_state<>'QUARANTINED')
                    FROM nd_outbox WHERE accept_until=:'deadline';
                """, deadline=short), "64|2")
                expect(recv_sql("SELECT applies FROM ledger;"), "2")
            finally:
                release_live.set()
            wait_for(lambda: sql("""
                SELECT count(*) FROM nd_outbox WHERE accept_until>:'deadline'
                  AND delivery_state='HANDED_OFF' AND receipt_id IS NOT NULL;
            """, deadline=short), lambda count: count == "2", "both live deliveries did not confirm while expired head was locked")
            expect(sql("SELECT delivery_state,attempts FROM nd_outbox WHERE operation_id=:'id';", id=locked), "READY|0")
        wait_for(lambda: sql("""
            SELECT count(*) FROM nd_outbox WHERE accept_until=:'deadline' AND delivery_state='QUARANTINED';
        """, deadline=short), lambda count: count == "66", "expired backlog did not drain after releasing the lock")
        expect(sql("""
            SELECT attempts,last_outcome,receipt_id IS NULL,lease_token IS NULL,count(*) FROM nd_outbox
            WHERE accept_until=:'deadline' GROUP BY 1,2,3,4 ORDER BY attempts;
        """, deadline=short), "0|EXPIRED_UNSENT|t|t|65\n1|UNCONFIRMED|t|t|1")
        expect(sql("""
            SELECT count(*) FROM nd_outbox WHERE accept_until>:'deadline'
                AND delivery_state='HANDED_OFF' AND attempts=1 AND receipt_id IS NOT NULL;
        """, deadline=short), "2")
        expect(restarted.poll(), None)
        with lock:
            expect(seen[0], attempted)
            expect(sorted(seen[1:]), sorted(live))
        expect(request(receiver, "/outbox/lookup", short_wire, auth), (200, short_receipt))
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "31|3")
        expect(recv_sql("SELECT count(*) FROM nd_dc03_inbox;"), "3")
        expect(sql("SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox WHERE operation_id=:'id';",
                   id=attempted), "QUARANTINED|1|t")
        print("DC-11 mixed backlog PASS: 64-row sweep, both live sends past locked expiry, original receipt recovered without resend")


def counting_relay(stack, receiver, auth):
    seen = []

    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            wire = self.rfile.read(int(self.headers["Content-Length"]))
            seen.append(json.loads(wire)["identity"]["invocationId"])
            expect(self.path, "/outbox/receive")
            expect(self.headers["Authorization"], "Bearer " + auth)
            status, receipt = request(receiver, self.path, wire, auth)
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(receipt)))
            self.end_headers()
            self.wfile.write(receipt)

    relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
    thread = threading.Thread(target=relay.serve_forever, daemon=True)
    thread.start()
    stack.callback(thread.join, 5)
    stack.callback(relay.shutdown)
    return relay.server_port, seen


def recover_poison_expiry(binary, *, deferred):
    with ExitStack() as stack:
        sender_uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, recv_sql = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        _, submitter = start(stack, binary, "outbox", sender_uri, auth)
        sql("UPDATE nd_outbox_writer SET dispatch_limit=1;")
        short = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+5;"))

        def submit(key, payload, deadline):
            status, operation = request(submitter, "/outbox/submit", json.dumps(dict(
                key=key, payload=payload, deadline=deadline, retentionDeadline=short + 3600)), auth)
            expect(status, 200)
            return operation.decode()

        expired = {submit("poison-first", "3", short), submit("poison-peer", "5", short)}
        live = submit("poison-live", "11", short + 600)
        # Fault the actual sweep head, including the UUID tie-breaker.
        bad, peer = sql("""
            SELECT operation_id FROM nd_outbox WHERE accept_until=:'deadline'
            ORDER BY next_attempt_at,message_id;
        """, deadline=short).splitlines()
        expect({bad, peer}, expired)
        sql("""
            CREATE SEQUENCE poison_attempt;
            CREATE FUNCTION reject_quarantine() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('poison_attempt');
                RAISE EXCEPTION 'persistent EVENT quarantine fault';
            END $$;
            CREATE :kind TRIGGER reject_quarantine AFTER UPDATE OF delivery_state ON nd_outbox :timing
                FOR EACH ROW WHEN (NEW.operation_id=:'bad'::uuid AND NEW.delivery_state='QUARANTINED')
                EXECUTE FUNCTION reject_quarantine();
            SELECT pg_sleep_until(to_timestamp(:'deadline'::bigint)+interval '1 millisecond');
        """, bad=bad, deadline=short, kind="CONSTRAINT" if deferred else "",
            timing="DEFERRABLE INITIALLY DEFERRED" if deferred else "")

        relay_port, seen = counting_relay(stack, receiver, auth)
        worker, _ = start(stack, binary, "outbox", sender_uri, auth, relay_port)

        def quarantined(operation):
            return sql("""
                SELECT count(*) FROM nd_outbox WHERE operation_id=:'id' AND delivery_state='QUARANTINED'
                  AND attempts=0 AND last_outcome='EXPIRED_UNSENT' AND receipt_id IS NULL
                  AND lease_token IS NULL AND lease_until IS NULL;
            """, id=operation)

        def check_delivery():
            expect(seen, [live])
            expect(recv_sql("SELECT balance,applies FROM ledger;"), "11|1")
            receipt, = recv_sql("SELECT receipt_id::text FROM nd_dc03_inbox;").splitlines()
            expect(sql("""
                SELECT receipt_id::text FROM nd_outbox WHERE operation_id=:'id'
                  AND delivery_state='HANDED_OFF' AND attempts=1 AND receipt_id IS NOT NULL;
            """, id=live), receipt)
            return receipt

        # nextval survives the abort. Require repeated failures, not a one-shot retry.
        wait_for(lambda: int(sql("SELECT last_value FROM poison_attempt;")), lambda n: n >= 2,
                 "persistent quarantine fault reached twice")
        wait_for(lambda: quarantined(peer), lambda n: n == "1", "expired peer isolated from poison")
        wait_for(lambda: sql("SELECT delivery_state FROM nd_outbox WHERE operation_id=:'id';", id=live),
                 lambda state: state == "HANDED_OFF", "live EVENT delivered despite poison")
        expect(sql("""
            SELECT delivery_state,attempts,receipt_id IS NULL,lease_token IS NULL,lease_until IS NULL
            FROM nd_outbox WHERE operation_id=:'id';
        """, id=bad), "READY|0|t|t|t")
        original_receipt = check_delivery()

        # Repair only the fault; the same worker must recover the original row unaided.
        sql("DROP TRIGGER reject_quarantine ON nd_outbox;")
        wait_for(lambda: quarantined(bad), lambda n: n == "1", "repaired EVENT quarantine")
        expect(worker.poll(), None)
        expect(quarantined(peer), "1")
        expect(check_delivery(), original_receipt)
        print(f"EVENT quarantine isolation PASS (deferred={deferred}): peer drained, live delivered once, poison recovered")


def recover_poison_claim(binary, *, deferred):
    with ExitStack() as stack:
        sender_uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, recv_sql = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        _, submitter = start(stack, binary, "outbox", sender_uri, auth)
        relay_port, seen = counting_relay(stack, receiver, auth)
        sql("UPDATE nd_outbox_writer SET dispatch_limit=1;")
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        body = json.dumps(dict(key="claim-head", payload="7", deadline=deadline))
        status, original = request(submitter, "/outbox/join", body, auth)
        expect(status, 200)
        head = original.decode()
        snapshot = "SELECT to_jsonb(o) FROM nd_outbox o WHERE operation_id=:'id';"
        before = sql(snapshot, id=head)
        message = json.loads(before)["message_id"]
        sql("""
            CREATE SEQUENCE claim_fault;
            CREATE FUNCTION fail_claim() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_ARGV[0]='deferred' THEN
                    UPDATE nd_outbox SET payload=payload||'0' WHERE message_id=NEW.message_id;
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing claim'; END IF;
                    PERFORM nextval('claim_fault');
                    RETURN NULL;
                END IF;
                PERFORM nextval('claim_fault');
                RAISE EXCEPTION 'persistent EVENT claim fault';
            END $$;
            CREATE :kind TRIGGER fail_claim AFTER UPDATE OF delivery_state ON nd_outbox :timing
                FOR EACH ROW WHEN (NEW.message_id=:'message'::uuid AND NEW.delivery_state='LEASED')
                EXECUTE FUNCTION fail_claim(:'mode');
        """, message=message, mode="deferred" if deferred else "immediate",
            kind="CONSTRAINT" if deferred else "", timing="DEFERRABLE INITIALLY DEFERRED" if deferred else "")

        def handoff(operation):
            return sql("""
                SELECT receipt_id::text FROM nd_outbox WHERE operation_id=:'id'
                  AND delivery_state='HANDED_OFF' AND attempts=1 AND receipt_id IS NOT NULL
                  AND lease_token IS NULL AND lease_until IS NULL;
            """, id=operation)

        # The head is the only due EVENT until its claim has actually failed.
        worker, port = start(stack, binary, "outbox", sender_uri, auth, relay_port)
        wait_for(lambda: sql("SELECT is_called FROM claim_fault;"), lambda v: v == "t", "first claim fault")
        expect(sql(snapshot, id=head), before)
        expect(seen, [])
        status, later = request(port, "/outbox/submit",
                                json.dumps(dict(key="claim-later", payload="11", deadline=deadline)), auth)
        expect(status, 200)
        live = later.decode()
        wait_for(lambda: handoff(live), bool, "later EVENT blocked by failing claim")
        receipt = handoff(live)
        # A further failed attempt proves the worker is still polling the original key.
        failures = int(sql("SELECT last_value FROM claim_fault;"))
        wait_for(lambda: int(sql("SELECT last_value FROM claim_fault;")), lambda n: n > failures,
                 "failed claim was not revisited")
        expect(sql(snapshot, id=head), before)
        expect(seen, [live])
        expect(recv_sql("SELECT receipt_id::text FROM nd_dc03_inbox;"), receipt)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "11|1")

        # No restart, re-enqueue or retry request before the original message settles.
        sql("DROP TRIGGER fail_claim ON nd_outbox;")
        wait_for(lambda: handoff(head), bool, "original EVENT did not recover after claim repair")
        expect(worker.poll(), None)
        expect(sql("SELECT message_id FROM nd_outbox WHERE operation_id=:'id';", id=head), message)
        expect(request(port, "/outbox/submit", body, auth), (200, original))
        expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "1")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "2")
        expect(handoff(live), receipt)
        expect(sorted(recv_sql("SELECT receipt_id::text FROM nd_dc03_inbox;").splitlines()),
               sorted([receipt, handoff(head)]))
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "18|2")
        expect(seen, [live, head])
        print(f"EVENT claim isolation PASS (deferred={deferred}): later delivery once, original key recovered")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    focused = parser.add_mutually_exclusive_group()
    focused.add_argument("--mixed-expiry-only", action="store_true")
    focused.add_argument("--poison-expiry-only", action="store_true")
    focused.add_argument("--poison-claim-only", action="store_true")
    focused.add_argument("--clock-outage-only", action="store_true")
    focused.add_argument("--extended-clock-outage", action="store_true",
                         help="Run the SQL clock skew and saturated recovery case with a 180s outage")
    focused.add_argument("--clock-jumps-only", action="store_true",
                         help="Five minutes offline with repeated forward and backward SQL clock shifts")
    args = parser.parse_args()
    if args.clock_jumps_only:
        recover_saturated_outage(args.binary.resolve(strict=True), skew=True, outage_seconds=300)
        raise SystemExit(0)
    binary = args.binary.resolve(strict=True)
    if args.clock_outage_only or args.extended_clock_outage:
        recover_saturated_outage(binary, skew=True, outage_seconds=180 if args.extended_clock_outage else 60)
        raise SystemExit(0)
    if not args.mixed_expiry_only:
        if not args.poison_expiry_only:
            for deferred in (False, True):
                recover_poison_claim(binary, deferred=deferred)
            if args.poison_claim_only:
                raise SystemExit(0)
        for deferred in (False, True):
            recover_poison_expiry(binary, deferred=deferred)
        if args.poison_expiry_only:
            raise SystemExit(0)
        cancel_during_renewal(binary)
        recover_suppressed_write(binary)
        run(binary)
        run(binary, deferred=True)
        recover_saturated_outage(binary)
        recover_saturated_outage(binary, skew=True)
    recover_mixed_expiry(binary)

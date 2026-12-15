"""Outbox migration gate with real PostgreSQL and an independently committed HTTP receipt."""

import json
import secrets
import sys
import threading
import time
from concurrent.futures import Future
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import database, expect, hold_outbox_row, request, start


def wait_for(read, accept, description):
    deadline = time.monotonic() + 10
    while True:
        value = read()
        if accept(value):
            return value
        if time.monotonic() >= deadline:
            raise AssertionError(f"{description}: last observed {value!r}")
        time.sleep(.03)


def hold_receipt(stack, receiver, recv_sql, token, envelopes=None, observe=None, *, drop_reply=False):
    committed = Future()
    release = threading.Event()

    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            try:
                expect(committed.done(), False)
                expect(self.path, "/outbox/receive")
                expect(self.headers["Authorization"], "Bearer " + token)
                wire = self.rfile.read(int(self.headers["Content-Length"]))
                if envelopes is not None:
                    envelopes.append(wire)
                if observe is not None:
                    observe(wire, self.headers.get("traceparent"))
                status, reply = request(receiver, self.path, wire, token)
                expect(status, 200)
                identity = json.loads(wire)["identity"]
                receipt = json.loads(reply)
                expect(receipt["identity"], identity)
                # Confirm the receiver's commit on an independent connection before releasing the proof.
                expect(recv_sql("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';",
                                id=identity["messageId"]), receipt["receiptId"])
                expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
                committed.set_result(receipt)
                if not release.wait(50):
                    raise AssertionError("test did not release the committed receipt")
                if drop_reply:
                    self.close_connection = True
                    return
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)
            except Exception as error:
                if not committed.done():
                    committed.set_exception(error)
                raise

    proxy = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
    thread = threading.Thread(target=proxy.serve_forever, daemon=True)
    thread.start()
    stack.callback(thread.join, 5)
    stack.callback(proxy.shutdown)
    return proxy.server_port, committed, release


def run_case(binary, *, past_cutoff, freeze_before_receipt=False, cross_at=None):
    with ExitStack() as stack:
        send_uri, send_sql = stack.enter_context(database("outbox"))
        recv_uri, recv_sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", recv_uri, token)
        proxy_port, committed, release = hold_receipt(stack, receiver, recv_sql, token)
        send_sql("UPDATE nd_outbox_writer SET dispatch_limit=1;")
        worker, sender = start(stack, binary, "outbox", send_uri, token, proxy_port, outbox_drain=True)
        stack.callback(release.set)

        def post(op, body=""):
            return request(sender, "/outbox/" + op, body, token)

        def row(operation_id):
            return send_sql("""
                SELECT message_id,operation_id,payload,attempts,delivery_state,
                       coalesce(receipt_id,'-'),coalesce(last_outcome,'-'),
                       coalesce(lease_token::text,'-'),coalesce(lease_until::text,'-')
                FROM nd_outbox WHERE operation_id=:'id';
            """, id=operation_id).split("|")

        def writer():
            return send_sql("SELECT writable,coalesce(drain_deadline::text,'-') FROM nd_outbox_writer;")

        expiry = int(send_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))

        def produce(op, key, payload="7"):
            return post(op, json.dumps({"key": key, "payload": payload, "deadline": expiry}))

        status, op_id = produce("join", "in-flight")
        expect(status, 200)
        receipt = committed.result(timeout=15)
        op_id = op_id.decode()
        message_id = receipt["identity"]["messageId"]
        expect(receipt["identity"]["invocationId"], op_id)
        leased = row(op_id)
        expect(leased[:7], [message_id, op_id, "7", "1", "LEASED", "-", "-"])
        expect([value != "-" for value in leased[7:]], [True, True])

        # Leave another due message behind the held receipt to expose any post-drain claim.
        status, ready_id = produce("submit", "still-ready", "11")
        expect(status, 200)
        ready_id = ready_id.decode()
        ready = row(ready_id)
        expect(ready[1:], [ready_id, "11", "0", "READY", "-", "-", "-", "-"])

        expect(request(sender, "/outbox/drain", "60000"), (401, b"unauthorized"))
        expect(request(sender, "/outbox/freeze", "", "wrong-token"), (401, b"unauthorized"))
        expect(post("freeze"), (503, b"UNKNOWN"))
        expect(post("drain-next", "60000"), (503, b"UNKNOWN"))
        expect(writer(), "t|-")
        clock_ms = "SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint;"
        before = int(send_sql(clock_ms))
        status, deadline = post("drain", "60000")
        after = int(send_sql(clock_ms))
        expect(status, 200)
        expect(before <= int(deadline) - 60_000 <= after, True)
        draining = writer()
        expect(draining.startswith("t|"), True)
        expect(send_sql("""
            SELECT drain_deadline > clock_timestamp()
               AND abs(extract(epoch FROM drain_deadline)*1000 - :'deadline'::bigint) < 1
            FROM nd_outbox_writer;
        """, deadline=deadline.decode()), "t")
        expect(post("drain", "30000"), (200, deadline))
        expect(post("freeze-next"), (503, b"UNKNOWN"))
        expect(post("freeze"), (200, b"false"))
        expect(writer(), draining)
        expect(row(op_id), leased)

        expect(produce("join", "rejected-join"), (503, b"UNKNOWN"))
        expect(produce("submit", "rejected-submit"), (503, b"UNKNOWN"))
        expect(send_sql("SELECT submission_key FROM outbox_fixture_business;"), "in-flight")
        expect(send_sql("SELECT submission_key FROM nd_submission ORDER BY submission_key;"), "in-flight\nstill-ready")
        expect(send_sql("SELECT count(*) FROM nd_outbox;"), "2")

        def snapshot():
            return send_sql("SELECT to_jsonb(o) FROM nd_outbox o ORDER BY operation_id;")

        if cross_at:
            before_settle = snapshot()
        if cross_at == "commit":
            # Sequence increments survive rollback and prove the deferred write ran before cutoff.
            send_sql("""
                CREATE SEQUENCE crossed;
                CREATE FUNCTION delay_handoff() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE cutoff timestamptz;
                BEGIN
                    SELECT drain_deadline INTO cutoff FROM nd_outbox_writer;
                    IF clock_timestamp() < cutoff THEN
                        PERFORM pg_sleep_until(cutoff + interval '1 millisecond');
                        PERFORM nextval('crossed');
                    END IF;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER delay_handoff AFTER UPDATE ON nd_outbox
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.delivery_state='HANDED_OFF')
                    EXECUTE FUNCTION delay_handoff();
            """)
        if past_cutoff:
            # Advance only the gate clock boundary: the abandoned token was still live at freeze.
            cutoff = send_sql("""
                UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()
                    + :'ms'::integer * interval '1 millisecond'
                RETURNING drain_deadline::text;
            """, ms=1000 if cross_at else -1)
            expect(send_sql("SELECT lease_until > clock_timestamp() FROM nd_outbox WHERE operation_id=:'id';",
                            id=op_id), "t")
            settled = leased[:4] + ["RETRY_WAIT", "-", "UNCONFIRMED", "-", "-"]
            if freeze_before_receipt:
                expect(post("freeze"), (200, b"true"))
                expect(writer(), f"f|{cutoff}")
                expect(row(op_id), settled)
        else:
            settled = leased[:4] + ["HANDED_OFF", receipt["receiptId"], "-", "-", "-"]

        if cross_at == "lock":
            with hold_outbox_row(send_sql, op_id) as blocked:
                release.set()
                blocked(1)
                expect(send_sql("SELECT drain_deadline > clock_timestamp() FROM nd_outbox_writer;"), "t")
                send_sql("SELECT pg_sleep_until(drain_deadline + interval '1 millisecond') FROM nd_outbox_writer;")
        else:
            release.set()
        expected = b"WORKER_FAILED" if cross_at else receipt["receiptId"].encode()
        expect(post("await-relay"), (200, expected))
        if cross_at == "commit":
            expect(send_sql("SELECT is_called FROM crossed;"), "t")
        if cross_at:
            expect(send_sql("""
                SELECT drain_deadline <= clock_timestamp() AND lease_until > clock_timestamp()
                FROM nd_outbox_writer CROSS JOIN nd_outbox WHERE operation_id=:'id';
            """, id=op_id), "t")
            expect(snapshot(), before_settle)
        expect(row(op_id), leased if past_cutoff and not freeze_before_receipt else settled)
        expect(row(ready_id), ready)
        if not past_cutoff:
            expect(writer(), draining)
            expect(post("freeze"), (200, b"true"))
            expect(writer(), "f" + draining[1:])
        elif not freeze_before_receipt:
            expect(writer(), f"t|{cutoff}")
            expect(post("freeze"), (200, b"true"))
            expect(writer(), f"f|{cutoff}")
        frozen = writer()
        expect(post("freeze"), (200, b"true"))
        expect(post("freeze-next"), (503, b"UNKNOWN"))
        expect(post("drain-next", "30000"), (503, b"UNKNOWN"))
        expect(writer(), frozen)
        expect(row(op_id), settled)
        expect(row(ready_id), ready)
        expect(worker.poll(), None)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(recv_sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")


def run_takeover(binary, *, interrupt=False, expire=False):
    with ExitStack() as stack:
        send_uri, send_sql = stack.enter_context(database("outbox"))
        recv_uri, recv_sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", recv_uri, token)
        envelopes = []
        old_proxy, old_committed, old_release = hold_receipt(stack, receiver, recv_sql, token, envelopes)
        new_proxy, new_committed, new_release = hold_receipt(stack, receiver, recv_sql, token, envelopes)
        send_sql("UPDATE nd_outbox_writer SET dispatch_limit=1;")
        old_process, old_worker = start(stack, binary, "outbox", send_uri, token, old_proxy, outbox_drain=True)
        stack.callback(old_release.set)

        def post(port, op, body=""):
            return request(port, "/outbox/" + op, body, token)

        def state():
            return send_sql("""
                SELECT delivery_state,attempts,coalesce(lease_token::text,'-'),coalesce(receipt_id,'-')
                FROM nd_outbox;
            """).split("|")

        expiry = int(send_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint;")) + (6 if expire else 600)
        expect(post(old_worker, "submit", json.dumps({"key": "old-lease", "payload": "7", "deadline": expiry}))[0], 200)
        proof = old_committed.result(timeout=15)
        old = state()
        expect(old[:2], ["LEASED", "1"])
        expect(old[3], "-")
        expect(old[2] != "-", True)

        if interrupt:
            with hold_outbox_row(send_sql, proof["identity"]["invocationId"]) as blocked:
                old_release.set()
                blocked(1)
                old_process.kill()
                old_process.wait(timeout=5)
            expect(state(), old)

        if expire:
            # Let the original envelope expire without editing its identity or lease.
            send_sql("SELECT pg_sleep_until(to_timestamp(accept_until)) FROM nd_outbox;")
            _, restarted = start(stack, binary, "outbox", send_uri, token, new_proxy, outbox_drain=True)
            stack.callback(new_release.set)
            wait_for(state, lambda row: row[0] == "QUARANTINED", "expired ambiguous delivery")
            expect(state(), ["QUARANTINED", "1", "-", "-"])
            expect(send_sql("SELECT last_outcome FROM nd_outbox;"), "UNCONFIRMED")
            expect(post(restarted, "find", json.dumps({"key": "old-lease"})),
                   (200, b"EXPIRED"))
            expect(len(envelopes), 1)
            status, reply = post(receiver, "receive", envelopes[0])
            expect(status, 200)
            expect(json.loads(reply), proof)
            expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
            print("DC-05/DC-17 PASS: expired ambiguous delivery quarantined without resend; original receipt recovered")
            return

        # Move only the persisted cutoff, not either worker's socket deadline.
        expect(send_sql("""
            UPDATE nd_outbox SET lease_until=clock_timestamp()-interval '1 millisecond'
            WHERE lease_token=CAST(:'token' AS uuid) AND delivery_state='LEASED'
            RETURNING message_id::text;
        """, token=old[2]), proof["identity"]["messageId"])
        _, new_worker = start(stack, binary, "outbox", send_uri, token, new_proxy, outbox_drain=True)
        stack.callback(new_release.set)
        expect(new_committed.result(timeout=15), proof)
        new = state()
        expect(new[:2], ["LEASED", "2"])
        expect(new[3], "-")
        expect(new[2] not in {"-", old[2]}, True)
        expect(envelopes, [envelopes[0], envelopes[0]])

        receipt = proof["receiptId"]
        if not interrupt:
            old_release.set()
            expect(post(old_worker, "await-relay"), (200, receipt.encode()))
            expect(state(), new)
        new_release.set()
        expect(post(new_worker, "await-relay"), (200, receipt.encode()))
        expect(state(), ["HANDED_OFF", "2", "-", receipt])
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(recv_sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")
    print(f"DC-05 Outbox PASS (interrupt={interrupt}): takeover with same envelope and receipt, one effect")


def run(binary):
    run_case(binary, past_cutoff=False)
    print("Outbox migration PASS: draining rejects producers and claims, but accepts in-flight proof before cutoff")
    run_case(binary, past_cutoff=True)
    run_case(binary, past_cutoff=True, freeze_before_receipt=True)
    print("Outbox migration PASS: cutoff fences old workers even before freeze; freeze preserves unresolved delivery")
    for stage in ("lock", "commit"):
        run_case(binary, past_cutoff=True, cross_at=stage)
        print(f"Outbox migration PASS: live lease fenced across drain cutoff during {stage}")
    run_takeover(binary)
    run_takeover(binary, interrupt=True)
    run_takeover(binary, interrupt=True, expire=True)


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

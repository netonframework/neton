"""Real Neton HTTP / PostgreSQL: automatic relay through lost, mismatched, and valid durable receipts."""

import json
import secrets
import sys
import threading
import time
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import database, expect, request, start


def run(binary):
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

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/outbox/receive")
                wire = self.rfile.read(int(self.headers["Content-Length"]))
                expect(self.headers["Authorization"], "Bearer " + token)
                status, reply = request(receiver, self.path, wire, token)
                expect(status, 200)
                if json.loads(wire)["payload"] == "11":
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
        finish_third.set()
        wanted = f"HANDED_OFF|3|{receipt['receiptId']}"
        deadline = time.monotonic() + 8
        while send_sql("""SELECT delivery_state,attempts,coalesce(receipt_id,'-') FROM nd_outbox
                          WHERE operation_id=:'id';""", id=ref.decode()) != wanted:
            assert time.monotonic() < deadline, "matching durable receipt did not complete handoff"
            time.sleep(.02)
        expect(send_sql("SELECT count(*) FROM outbox_fixture_business;"), "1")
        expect(recv_sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")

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


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

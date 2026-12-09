"""DC-30 EVENT/NONE: lose one committed HTTP receipt, restart, and retry its original envelope."""

import argparse
import json
import os
import queue
import secrets
import subprocess
import threading
import time
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import database, expect, request, start
from durable_outbox_trace import OTHER, PARENT, TRACE, WIRE, post


def wait_for(read, expected):
    deadline = time.monotonic() + 10
    while True:
        actual = read()
        if actual == expected:
            return
        if time.monotonic() >= deadline:
            expect(actual, expected)
        time.sleep(.025)


def run(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, sender_sql = stack.enter_context(database("outbox"))
        peers = {}
        for target in ("ledger", "audit"):
            uri, sql = stack.enter_context(database("receiver"))
            _, port = start(stack, binary, "receiver", uri, token, target=target)
            peers[target] = (port, sql)

        observations = queue.Queue()
        release = threading.Event()
        attempts = {"ledger": 0, "audit": 0}
        spans = []
        lock = threading.Lock()

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                try:
                    expect(self.path, "/outbox/receive")
                    expect(self.headers.get("Authorization"), "Bearer " + token)
                    wire = self.rfile.read(int(self.headers["Content-Length"]))
                    identity = json.loads(wire)["identity"]
                    target = identity["target"]
                    trace = WIRE.fullmatch(self.headers.get("traceparent", ""))
                    if trace is None:
                        raise AssertionError("missing or invalid fan-out delivery traceparent")
                    expect(trace[1], TRACE)
                    if trace[2] in (PARENT, "0" * 16):
                        raise AssertionError("fan-out delivery reused the inbound parent span")
                    expect(self.headers.get("baggage"), None)
                    expect(self.headers.get("tracestate"), None)
                    with lock:
                        attempts[target] += 1
                        attempt = attempts[target]
                        spans.append(trace[2])
                    port, sql = peers[target]
                    status, reply = request(port, self.path, wire, token)
                    expect(status, 200)
                    receipt = json.loads(reply)
                    expect(receipt["identity"], identity)
                    expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
                    expect(sql("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';",
                               id=identity["messageId"]), receipt["receiptId"])
                    observations.put((target, attempt, wire, reply))
                    if target == "audit" and attempt == 1:
                        # No bytes of this receipt may reach the old process.
                        if not release.wait(30):
                            raise AssertionError("sender was not killed while the committed receipt was held")
                        self.close_connection = True
                        return
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(reply)))
                    self.end_headers()
                    self.wfile.write(reply)
                except Exception as error:
                    observations.put(error)
                    raise

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(release.set)

        def launch_sender():
            return start(stack, binary, "outbox", source, token, relay.server_port,
                         outbox_drain=True, outbox_concurrency=2, outbox_fanout=True, trace={"PROPAGATE": "1"})

        def observation():
            got = observations.get(timeout=12)
            if isinstance(got, Exception):
                raise got
            return got

        sender, sender_port = launch_sender()
        expires = int(sender_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        submission = json.dumps({"key": "fanout-through-http", "payload": "7", "deadline": expires})
        endpoint = "/outbox/submit-fanout"
        expect(request(sender_port, endpoint, submission), (401, b"unauthorized"))
        status, enrollment = post(sender_port, endpoint, submission, token, {
            "traceparent": f"00-{TRACE}-{PARENT}-01", "baggage": "test=discard", "tracestate": "test=discard",
        })
        expect(status, 200)
        initial = json.loads(enrollment)
        members = {m["targetId"]: m for m in initial["members"]}
        expect(len(initial["members"]), 2)
        expect(set(members), set(peers))
        expect(len({row["messageId"] for row in members.values()}), 2)
        expect(len({row["operationId"] for row in members.values()}), 2)

        def status_of(invocation, suffix=""):
            code, body = request(sender_port, "/outbox/status-fanout" + suffix, invocation, token)
            expect(code, 200)
            return json.loads(body)

        def expect_group(states):
            group = status_of(initial["invocationId"])
            expect(group["type"].rsplit(".", 1)[-1], "Found")
            expect(group["invocationId"], initial["invocationId"])
            expect([row["targetId"] for row in group["members"]], sorted(states))
            expect({row["targetId"]: (row["deliveryState"], row.get("receiptId")) for row in group["members"]}, states)
            expect({row["targetId"]: row["operationId"] for row in group["members"]},
                   {target: row["operationId"] for target, row in members.items()})

        first = {}
        for _ in peers:
            target, attempt, wire, reply = observation()
            expect(attempt, 1)
            identity = json.loads(wire)["identity"]
            expect(identity["invocationId"], initial["invocationId"])
            expect(identity["messageId"], members[target]["messageId"])
            first[target] = (wire, reply)
        expect(set(first), set(peers))
        receipt_ids = {target: json.loads(reply)["receiptId"] for target, (_, reply) in first.items()}
        expect(len(set(receipt_ids.values())), 2)

        def deliveries():
            return sender_sql("""
                SELECT target_id,delivery_state,attempts,coalesce(receipt_id,'-')
                FROM nd_outbox ORDER BY target_id;
            """)

        unacked = f"audit|LEASED|1|-\nledger|HANDED_OFF|1|{receipt_ids['ledger']}"
        wait_for(deliveries, unacked)
        expect_group({"audit": ("LEASED", None), "ledger": ("HANDED_OFF", receipt_ids["ledger"])})
        expect(status_of(initial["invocationId"], "-other")["type"].rsplit(".", 1)[-1], "NotFound")
        expect(status_of(initial["invocationId"], "-denied")["type"].rsplit(".", 1)[-1], "Forbidden")
        def stored_trace():
            return sender_sql("""
                SELECT target_id, delivery_trace_id, delivery_parent_span_id FROM nd_outbox ORDER BY target_id;
            """)

        lineage = stored_trace()
        trace_rows = [line.split("|") for line in lineage.splitlines()]
        expect([row[:2] for row in trace_rows], [["audit", TRACE], ["ledger", TRACE]])
        # Both rows originated in one handler span, not the remote caller's span.
        expect(trace_rows[0][2], trace_rows[1][2])
        if trace_rows[0][2] in ("", PARENT, "0" * 16):
            raise AssertionError("invalid persisted fan-out parent span")
        expect(sender.poll(), None)
        sender.kill()
        sender.wait(timeout=5)
        release.set()
        expect(deliveries(), unacked)

        _, sender_port = launch_sender()
        expect(request(sender_port, "/outbox/await-poll", "", token), (200, b"POLLED"))
        expect(deliveries(), unacked)
        # Advance only the dead process's lease, not its attempts or receipt.
        expect(sender_sql("""
            UPDATE nd_outbox SET lease_until=clock_timestamp()-interval '1 second'
            WHERE message_id=:'id' AND delivery_state='LEASED' AND attempts=1 AND receipt_id IS NULL
            RETURNING message_id::text;
        """, id=members["audit"]["messageId"]), members["audit"]["messageId"])
        expect(observation(), ("audit", 2, *first["audit"]))
        acknowledged = (f"audit|HANDED_OFF|2|{receipt_ids['audit']}\n"
                        f"ledger|HANDED_OFF|1|{receipt_ids['ledger']}")
        wait_for(deliveries, acknowledged)
        expect_group({target: ("HANDED_OFF", receipt) for target, receipt in receipt_ids.items()})
        expect(post(sender_port, endpoint, submission, token, {"traceparent": f"00-{OTHER}-{PARENT}-01"}),
               (200, enrollment))
        expect(stored_trace(), lineage)
        expect(request(sender_port, "/outbox/find", '{"key":"fanout-through-http"}', token),
               (200, initial["invocationId"].encode()))
        for target, (port, sql) in peers.items():
            wire, reply = first[target]
            expect(request(port, "/outbox/lookup", wire, token), (200, reply))
            expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")
            expect(request(sender_port, "/outbox/await-result",
                           json.dumps({"operationId": members[target]["operationId"], "waitMillis": 100}), token),
                   (200, b'{"type":"neton.durable.OutboxResultStatus.ResultNotRequested"}'))
        expect(deliveries(), acknowledged)
        expect(attempts, {"ledger": 1, "audit": 2})
        expect(len(set(spans)), 3)
        sender_sql("UPDATE nd_submission SET details_compacted=true WHERE operation_id=:'id';", id=members["audit"]["operationId"])
        expired = status_of(initial["invocationId"])
        expect(expired["type"].rsplit(".", 1)[-1], "Expired")
        expect(set(expired), {"type"})
        sender_sql("UPDATE nd_outbox_writer SET writable=false;")
        expect(status_of(initial["invocationId"])["type"].rsplit(".", 1)[-1], "Unknown")
        print("DC-30 HTTP PASS: distinct targets committed once; killed sender retried only the missing receipt")
        print("N12-05 fan-out trace PASS: both targets keep original lineage; restart creates a fresh retry span")
        print("DC-35 fan-out status PASS: both targets observed together; scope, authority and expiration fail closed")


def run_native(binary):
    with ExitStack() as stack:
        fixtures = (("DELIVERY", "outbox"), ("DELIVERY_RECEIVER", "receiver"),
                    ("COPY_SOURCE", "outbox_migration"), ("COPY_TARGET", "outbox_migration"))
        env = dict(os.environ, NETON_DC30_REQUIRED="true")
        for key, role in fixtures:
            env[f"NETON_DC30_{key}_URI"] = stack.enter_context(database(role))[0]
        result = subprocess.run([str(binary), "--ktest_filter=*.Dc30OutboxDeliveryContractTest.*", "--ktest_logger=GTEST"],
                                env=env, text=True, stdout=subprocess.PIPE)
        print(result.stdout, end="")
        result.check_returncode()
        expect("[  PASSED  ] 2 tests." in result.stdout.splitlines(), True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--native-tests", type=Path)
    args = parser.parse_args()
    run(args.binary.resolve(strict=True))
    if args.native_tests is not None:
        run_native(args.native_tests.resolve(strict=True))

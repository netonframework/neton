"""Exercise an application-defined Saga against three real HTTP processes and databases."""

import argparse
import json
import secrets
import threading
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import ROOT, database, expect, request, start, stop


def run(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        uri, coordinator = stack.enter_context(database("coordinator"))
        coordinator((ROOT / "neton-saga/sql/postgresql/V011__serial_saga_runtime.sql").read_text())
        traffic, wires, evidence = Counter(), {}, {}
        order = []
        lock = threading.Lock()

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
                    expect(self.headers["Authorization"], "Bearer " + token)
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    intent = json.loads(raw)
                    operation = intent["operation"]
                    status, result = request(port, self.path, raw, token)
                    expect(status, 200)
                    with lock:
                        key = (self.path, operation)
                        traffic[key] += 1
                        expect(wires.setdefault(operation, raw), raw)
                        evidence[operation] = {"ref": intent["ref"], "result": json.loads(result)}
                        order.append(key)
                    if self.path == "/serial/dispatch" and operation in ("capture", "refund"):
                        # The participant already committed, but the caller receives no proof.
                        self.send_error(503)
                        return
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(result)))
                    self.end_headers()
                    self.wfile.write(result)

            relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
            thread = threading.Thread(target=relay.serve_forever, daemon=True)
            thread.start()
            stack.callback(thread.join)
            stack.callback(relay.shutdown)
            return f"http://127.0.0.1:{relay.server_port}", sql

        stock_url, stock = peer("stock")
        payment_url, payment = peer("payment")

        def boot():
            return start(stack, binary, "coordinator", uri, token, trace={
                "SERIAL_SAGA": "1", "STOCK": stock_url, "PAYMENT": payment_url,
            })

        proc, port = boot()

        def call(operation, body="", auth=token):
            return request(port, f"/serial/{operation}", body, auth)

        def progress():
            expect(call("tick"), (200, b"PROGRESSED"))

        def make_due():
            coordinator("""
                UPDATE ns_serial_saga_intent i SET due_ms=0 FROM ns_serial_saga s
                WHERE s.current_invocation=i.invocation_id;
            """)

        wire = json.dumps({"key": "original", "version": 1, "input": "order-7"})
        with ThreadPoolExecutor(2) as pool:
            first, second = [job.result(timeout=10) for job in (pool.submit(call, "start", wire), pool.submit(call, "start", wire))]
        expect(first[0], 200)
        expect(second, first)
        expect(call("start", wire.replace("order-7", "other")), (409, b"CONFLICT"))
        saga = first[1].decode()
        expect(call("status", saga), (200, b"WAITING|1|reserve"))
        progress()
        progress()
        expect(call("status", saga), (200, b"WAITING|1|capture"))
        expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='capture';"), "1")
        stop(proc)
        proc, port = boot()
        make_due()
        progress()
        expect(call("status", saga), (200, b"WAITING|1|reject-shipment"))
        progress()
        expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
        progress()
        expect(call("status", saga), (200, b"COMPENSATING|1|refund"))
        expect(stock("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "0")
        expect(payment("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
        stop(proc)
        _, port = boot()
        make_due()
        progress()
        expect(call("status", saga), (200, b"COMPENSATING|1|release"))
        progress()
        expect(call("status", saga), (200, b"COMPENSATED|1|"))
        capture = evidence["capture"]
        expect(call("result", json.dumps(capture), "bad-token"), (401, b"UNAUTHORIZED"))
        expect(call("result", json.dumps(capture)), (200, b"DUPLICATE"))
        wrong = dict(capture, ref=dict(capture["ref"], stepId="not-capture"))
        expect(call("result", json.dumps(wrong)), (200, b"NOT_MATCHED"))
        contradiction = dict(capture, result=dict(capture["result"], succeeded=False))
        expect(call("result", json.dumps(contradiction)), (200, b"CONFLICT"))
        expect(call("status", saga), (200, b"COMPENSATED|1|"))
        expect(order, [("/serial/dispatch", "reserve"), ("/serial/dispatch", "capture"),
                       ("/serial/query", "capture"), ("/serial/dispatch", "reject-shipment"),
                       ("/serial/dispatch", "refund"), ("/serial/query", "refund"), ("/serial/dispatch", "release")])
        expect(stock("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"),
               "reject-shipment,release,reserve")
        expect(payment("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"), "capture,refund")
        print("Serial Saga HTTP PASS: stable start, restart query-only recovery, reverse refund order and late-result fencing")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

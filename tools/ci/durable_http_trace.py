"""N12-05: traced and legacy EVENTs share one real HTTP dispatcher without sharing a parent."""
import json
import secrets
import sys
import threading
import time
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import database, expect, request, start
from durable_outbox_copy import wait_for
from durable_outbox_trace import OTHER, PARENT, RAW, TRACE, WIRE, post


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        remote, ledger = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", remote, token)
        _, producer = start(stack, binary, "outbox", uri, token, trace={"FIXTURE": "1"})
        seen = []

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                parent = self.headers.get_all("traceparent", [])
                seen.append((json.loads(raw)["identity"]["invocationId"], parent,
                             self.headers.get("baggage"), self.headers.get("tracestate"), RAW.encode() in raw))
                status, body = post(receiver, self.path, raw, token, {"traceparent": parent[0]} if parent else {})
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(relay.shutdown)
        sql("UPDATE nd_outbox_writer SET dispatch_limit=1")
        deadline = int(time.time()) + 180
        spans = set()
        for index, root in enumerate((TRACE, None, OTHER)):
            payload = {"key": f"mixed-{index}", "deadline": deadline}
            if root:
                status, raw = post(producer, "/trace-submit", json.dumps(payload), token, {
                    "traceparent": f"00-{root}-{PARENT}-01", "baggage": "private=" + RAW, "tracestate": "x=" + RAW})
                expect(status, 200)
                op, origin = raw.decode().strip('"').split("/")
            else:
                status, raw = request(worker, "/outbox/submit", json.dumps(dict(payload, payload="7")), token)
                expect(status, 200)
                op, origin = raw.decode(), None
            if index == 0:
                # The first committed parent predates the worker process.
                _, worker = start(stack, binary, "outbox", uri, token, relay.server_port, trace={"PROPAGATE": "1"})
            wait_for(lambda: sql("""
                SELECT delivery_state,attempts,delivery_trace_id,delivery_parent_span_id
                FROM nd_outbox WHERE operation_id=:'op';
            """, op=op), lambda row: row == f"HANDED_OFF|1|{root or ''}|{origin or ''}", "mixed trace handoff")
            expect(len(seen), index + 1)
            identity, headers, baggage, state, leaked = seen[index]
            expect((identity, baggage, state, leaked), (op, None, None, False))
            if root:
                header, = headers
                match = WIRE.fullmatch(header)
                assert match and match[1] == root and match[2] not in (origin, PARENT, "0" * 16)
                spans.add(match[2])
            else:
                expect(headers, [])
        expect(len(spans), 2)
        expect(ledger("SELECT balance,applies FROM ledger"), "21|3")
        print("N12-05 HTTP trace PASS: persisted parent, untraced handoff, independent next parent")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

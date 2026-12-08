"""DC-23/DC-30: automatic RESULT survives receiver restart after committed ACK loss."""
import hashlib
import json
import queue
import secrets
import sys
import threading
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, database, expect, request, start
from durable_outbox_copy import wait_for


def run(binary):
    with ExitStack() as stack:
        sender_db, sender_sql = stack.enter_context(database("outbox"))
        receiver_db, receiver_sql = stack.enter_context(database("receiver"))
        receiver_sql((ROOT / "neton-durable/sql/postgresql/V032__async_result_outbox.sql").read_text())
        receiver_sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
        token, push_token = secrets.token_hex(32), secrets.token_hex(32)
        with patch.dict("os.environ", {
            "DC03_RESULT_PEER_LEDGER": "http://127.0.0.1:1",
            "DC03_RESULT_PEER_AUDIT": "http://127.0.0.1:1",
            "DC03_RESULT_PUSH_TOKEN_LEDGER": push_token,
        }):
            _, sender = start(stack, binary, "outbox", sender_db, token)
        expiry = int(receiver_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="result-dispatch", invocationId="result-dispatch",
                        requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
        status, body = request(sender, "/outbox/results/register", json.dumps(dict(
            key="auto-result", retentionUntil=expiry + 600, targets=[dict(identity=identity, acceptUntil=expiry)])), token)
        expect(status, 200)
        operation = body.decode()
        wake = threading.Event()
        observations = queue.Queue()
        lock = threading.Lock()
        wires = []

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                try:
                    expect(self.path, "/result")
                    expect(self.headers["Authorization"], "Bearer " + push_token)
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    with lock:
                        wires.append(raw)
                        attempt = len(wires)
                    status, acknowledgment = request(sender, "/outbox/results/observe", raw, push_token)
                    expect(status, 200)
                    expect(json.loads(acknowledgment), dict(protocolVersion=1, result=json.loads(raw)))
                    observations.put(raw)
                    if attempt == 1:
                        wake.wait(8)
                        self.close_connection = True
                        return
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(acknowledgment)))
                    self.end_headers()
                    self.wfile.write(acknowledgment)
                except Exception as error:
                    observations.put(error)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(wake.set)

        def boot():
            with patch.dict("os.environ", {
                "DC03_ASYNC_RESULT_URL": f"http://127.0.0.1:{relay.server_port}/result",
                "DC03_ASYNC_RESULT_TOKEN": push_token, "DC03_ASYNC_RESULT_OPERATION": operation,
                "DC03_ASYNC_RESULT_DEADLINE": str(expiry + 600),
            }):
                return start(stack, binary, "receiver", receiver_db, token, async_inbox=True)

        def next_wire():
            try:
                value = observations.get(timeout=12)
            except queue.Empty as error:
                inbox = receiver_sql("SELECT result IS NOT NULL,rejection IS NOT NULL FROM nd_async_inbox;")
                outbox = receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;")
                raise AssertionError(f"No RESULT observed; Inbox={inbox!r}, Outbox={outbox!r}") from error
            if isinstance(value, Exception):
                raise value
            return value

        receiver, port = boot()
        status, body = request(port, "/async/accept",
                               json.dumps(dict(identity=identity, amount=7, expiresAt=expiry)), token)
        expect(status, 202)
        receipt = json.loads(body)["receiptId"]
        original = next_wire()
        expect(json.loads(original), dict(operationId=operation, receipt=dict(
            identity=identity, receiptId=receipt, state="SUCCEEDED", result="credited:7")))
        expect(receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"), "LEASED|1")
        expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
        receiver.kill()
        receiver.wait(timeout=5)
        wake.set()
        receiver_sql("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second';")
        _, restarted = boot()
        expect(next_wire(), original)
        wait_for(lambda: receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                 lambda value: value == "CONFIRMED|2", "matching RESULT acknowledgment")
        expect(request(restarted, "/async/accept", json.dumps(dict(identity=identity, amount=7, expiresAt=expiry)), token)[0], 200)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "1")
        expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
        expect(sender_sql("SELECT count(*) FROM nd_outbox;"), "0")
        expect(len(wires), 2)
        print("DC-23/DC-30 automatic RESULT PASS: durable intent, lost ACK restart, exact replay, no confirmation loop")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

"""DC-30: independent CALLBACK targets, definitive rejection, out-of-order reports and lost ACK."""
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
        receivers = {name: stack.enter_context(database("receiver")) for name in ("audit", "ledger")}
        for migration in ("V034__sender_query_command_intent.sql", "V035__sender_query_dispatch.sql"):
            sender_sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        for _, sql in receivers.values():
            for migration in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql"):
                sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())

        auth = secrets.token_hex(32)
        peer_auth = {name: secrets.token_hex(32) for name in receivers}
        base_env = {f"DC03_RESULT_PEER_{name.upper()}": "http://127.0.0.1:1" for name in receivers}
        base_env.update({f"DC03_RESULT_PUSH_TOKEN_{name.upper()}": token for name, token in peer_auth.items()})
        with patch.dict("os.environ", base_env):
            _, sender = start(stack, binary, "outbox", sender_db, auth)

        expiry = int(sender_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        invocation = "callback-two-targets"
        identities = {}
        for name, amount in (("audit", 13), ("ledger", 7)):
            canonical = f'["neton-command-callback-v1", "credit", 1, "{amount}"]'.encode()
            identities[name] = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target=name,
                                    messageId=f"callback-{name}", invocationId=invocation,
                                    requestDigest=hashlib.sha256(canonical).hexdigest())
        status, op = request(sender, "/outbox/results/register", json.dumps(dict(
            key=invocation, retentionUntil=expiry + 600,
            targets=[dict(identity=identity, acceptUntil=expiry) for identity in identities.values()])), auth)
        expect(status, 200)

        allow_audit, drop_audit = threading.Event(), threading.Event()
        audit_waiting, audit_committed = queue.Queue(), queue.Queue()
        wires = {name: [] for name in receivers}
        lock = threading.Lock()

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                name = self.path.removeprefix("/")
                expect(self.headers["Authorization"], f"Bearer {peer_auth[name]}")
                body = self.rfile.read(int(self.headers["Content-Length"]))
                with lock:
                    wires[name].append(body)
                    attempt = len(wires[name])
                if name == "audit" and attempt == 1:
                    audit_waiting.put(body)
                    if not allow_audit.wait(8):
                        raise AssertionError("audit callback was never released")
                status, ack = request(sender, "/outbox/results/observe", body, peer_auth[name])
                expect(status, 200)
                expect(json.loads(ack), dict(protocolVersion=1, result=json.loads(body)))
                if name == "audit" and attempt == 1:
                    audit_committed.put(body)
                    drop_audit.wait(8)
                    self.close_connection = True
                    return
                self.send_response(status)
                self.send_header("Content-Length", str(len(ack)))
                self.end_headers()
                self.wfile.write(ack)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(allow_audit.set)
        stack.callback(drop_audit.set)

        def receiver(name):
            with patch.dict("os.environ", {
                "DC03_CALLBACK_COMMAND": "1", "DC03_CALLBACK_COMMAND_INVOCATION": invocation,
                "DC03_ASYNC_RESULT_URL": f"http://127.0.0.1:{relay.server_port}/{name}",
                "DC03_ASYNC_RESULT_TOKEN": peer_auth[name], "DC03_ASYNC_RESULT_OPERATION": op.decode(),
                "DC03_ASYNC_RESULT_DEADLINE": str(expiry + 600),
            }):
                return start(stack, binary, "receiver", receivers[name][0], auth, target=name, async_reject=name == "audit")

        audit, audit_port = receiver("audit")
        _, ledger_port = receiver("ledger")
        commands = [dict(identity=identities[name], operationType="credit", schemaVersion=1, acceptUntil=expiry,
                         payload=amount, kind="COMMAND", replyMode="CALLBACK", callbackOperationId=op.decode())
                    for name, amount in (("audit", "13"), ("ledger", "7"))]
        with patch.dict("os.environ", {
            "DC03_CALLBACK_COMMAND_ENQUEUE": "1", "DC03_COMMAND_SCOPE": "dc03", "DC03_QUERY_COMMAND_TOKEN": auth,
            "DC03_QUERY_DISPATCH_URL": f"http://127.0.0.1:{ledger_port}/command/accept",
            "DC03_QUERY_DISPATCH_URL_AUDIT": f"http://127.0.0.1:{audit_port}/command/accept",
        }):
            _, worker = start(stack, binary, "outbox", sender_db, auth)
        request_body = json.dumps(dict(operationId=op.decode(), commands=commands))
        expect(request(worker, "/outbox/callback-commands", request_body, auth), (200, op))
        audit_wire = audit_waiting.get(timeout=12)
        wait_for(lambda: sender_sql("SELECT target_id,state FROM nd_remote_result;"),
                 lambda value: value == "ledger|SUCCEEDED", "ledger settles while audit callback is held")
        expect(request(sender, "/outbox/results/observe", audit_wire, peer_auth["ledger"])[0], 403)
        expect(receivers["audit"][1]("SELECT balance,applies FROM ledger;"), "0|0")
        expect(receivers["ledger"][1]("SELECT balance,applies FROM ledger;"), "7|1")
        allow_audit.set()
        expect(audit_committed.get(timeout=8), audit_wire)
        audit.kill()
        audit.wait(timeout=5)
        drop_audit.set()
        audit_sql = receivers["audit"][1]
        audit_sql("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second';")
        receiver("audit")
        wait_for(lambda: audit_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                 lambda value: value == "CONFIRMED|2", "audit callback confirmed on exact replay")
        expect(wires["audit"], [audit_wire, audit_wire])
        expect(len(wires["ledger"]), 1)
        expect(sender_sql("SELECT target_id,state,coalesce(rejection,result) FROM nd_remote_result ORDER BY target_id;"),
               "audit|FAILED|CREDIT_POLICY\nledger|SUCCEEDED|credited:7")
        expect(sender_sql("SELECT count(DISTINCT receipt_id) FROM nd_remote_result;"), "2")
        expect(audit_sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(receivers["ledger"][1]("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-30 CALLBACK fanout PASS: independent targets, ordered settlement and rejected effect rollback")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

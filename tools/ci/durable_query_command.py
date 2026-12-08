"""DC-30 QUERY command wire: real Neton sender/receiver and independent PostgreSQL."""
import hashlib
import json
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
        sender_db, _ = stack.enter_context(database("sender"))
        receiver_db, sql = stack.enter_context(database("receiver"))
        send_token, receive_token = secrets.token_hex(32), secrets.token_hex(32)
        readback = []

        def receiver(worker):
            with patch.dict("os.environ", {"DC03_QUERY_COMMAND": "1", "DC03_QUERY_COMMAND_WORKER": str(int(worker))}):
                return start(stack, binary, "receiver", receiver_db, receive_token)

        process, target = receiver(worker=False)

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.headers["Authorization"], f"Bearer {receive_token}")
                body = self.rfile.read(int(self.headers["Content-Length"]))
                status, response = request(target, self.path, body, receive_token)
                if self.path == "/command/accept":
                    readback.append(body)
                    if len(readback) == 1:
                        expect(status, 202)
                        self.close_connection = True
                        return
                    if len(readback) == 2:
                        wrong = json.loads(response)
                        wrong["identity"]["requestDigest"] = "0" * 64
                        response = json.dumps(wrong).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        with patch.dict("os.environ", {"DC03_QUERY_COMMAND_URL": f"http://127.0.0.1:{relay.server_port}/command",
                                       "DC03_QUERY_COMMAND_TOKEN": receive_token}):
            _, sender = start(stack, binary, "sender", sender_db, send_token)

        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        digest = hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "7"]').hexdigest()
        identity = dict(protocolVersion=1, namespace="dc03-command", tenant="local", source="orders", target="ledger",
                        messageId="command-original", invocationId="command-invocation", requestDigest=digest)
        command = dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=deadline,
                       payload="7", kind="COMMAND", replyMode="QUERY")
        raw = json.dumps(command)
        expect(request(target, "/command/accept", raw, send_token)[0], 401)
        invalid_digest = hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "not-a-credit"]').hexdigest()
        invalid_payload = dict(command, payload="not-a-credit", identity=dict(identity, requestDigest=invalid_digest))
        for wrong in (dict(command, replyMode="CALLBACK"), dict(command, operationType="refund"),
                      dict(command, payload="8"), invalid_payload):
            expect(request(target, "/command/accept", json.dumps(wrong), receive_token)[0], 400)
        expect(request(sender, "/command/query", raw, send_token), (503, b"UNKNOWN"))
        expect(sql("SELECT count(*) FROM nd_async_inbox;"), "0")
        expect(request(sender, "/command/accept", raw, send_token), (503, b"UNKNOWN"))
        expect(request(sender, "/command/accept", raw, send_token), (503, b"UNKNOWN"))
        status, value = request(sender, "/command/query", raw, send_token)
        expect(status, 202)
        received = json.loads(value)
        expect(received["state"], "RECEIVED")
        expect(sql("SELECT count(*) FROM nd_async_inbox;"), "1")
        expect(sql("SELECT balance,applies FROM ledger;"), "0|0")

        process.kill()
        process.wait(timeout=5)
        _, target = receiver(worker=True)
        wait_for(lambda: sql("SELECT balance,applies FROM ledger;"), lambda value: value == "7|1", "one command effect")
        status, value = request(sender, "/command/query", raw, send_token)
        expect(status, 200)
        terminal = json.loads(value)
        expect(terminal, dict(identity=identity, receiptId=received["receiptId"], state="SUCCEEDED", result="credited:7"))
        expect(request(sender, "/command/accept", raw, send_token), (200, value))
        expect(readback, [readback[0]] * 3)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-30 QUERY COMMAND PASS: durable 202, lost/mismatched receipt stays unknown, original result after restart")


def verify_intent(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        sql((ROOT / "neton-durable/sql/postgresql/V034__sender_query_command_intent.sql").read_text())
        sql("CREATE TABLE fixture_query_effect(operation_id uuid PRIMARY KEY);")
        token = secrets.token_hex(32)

        def boot():
            with patch.dict("os.environ", {"DC03_QUERY_COMMAND_ENQUEUE": "1"}):
                return start(stack, binary, "outbox", uri, token)

        process, port = boot()
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        digest = hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "7"]').hexdigest()
        identity = dict(protocolVersion=1, namespace="dc03-command", tenant="local", source="orders", target="ledger",
                        messageId="command-a", invocationId="command-intent", requestDigest=digest)
        first = dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=deadline,
                     payload="7", kind="COMMAND", replyMode="QUERY")
        second = dict(first, identity=dict(identity, target="other", messageId="command-b"))
        commands = [first, second]

        def enqueue(port, commands=commands, roll_back=False, local_effect=True):
            body = json.dumps(dict(key="original", commands=commands, retentionUntil=deadline + 600,
                                   localEffect=local_effect, rollBack=roll_back))
            return request(port, "/outbox/query-commands", body, token)

        sql("""
            CREATE FUNCTION fail_other() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.target_id='other' THEN RETURN NULL; END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER fail_other BEFORE INSERT ON nd_result_target FOR EACH ROW EXECUTE FUNCTION fail_other();
        """)
        expect(enqueue(port)[0], 500)
        for table in ("nd_submission", "nd_result_plan", "nd_result_target"):
            expect(sql(f"SELECT count(*) FROM {table};"), "0")
        sql("DROP TRIGGER fail_other ON nd_result_target;")
        expect(enqueue(port, roll_back=True), (409, b"ROLLED_BACK"))
        for table in ("fixture_query_effect", "nd_submission", "nd_result_plan", "nd_result_target"):
            expect(sql(f"SELECT count(*) FROM {table};"), "0")
        status, original = enqueue(port)
        expect(status, 200)
        expect(sql("SELECT operation_id::text FROM nd_result_plan;"), original.decode())
        saved = json.loads(sql("SELECT json_agg(query_wire::json ORDER BY target_id) FROM nd_result_target;"))
        expect(saved, commands)
        process.kill()
        process.wait(timeout=5)
        _, port = boot()
        expect(enqueue(port, list(reversed(commands))), (200, original))
        expect(enqueue(port, [dict(first, payload="8"), second])[0], 409)
        expect(enqueue(port, local_effect=False)[0], 409)
        expect(sql("SELECT operation_id::text FROM fixture_query_effect;"), original.decode())
        expect(sql("SELECT count(*) FROM nd_result_target;"), "2")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "0")
        print("DC-30 QUERY intent PASS: local effect, original wires and result plan commit once with the original key")


if __name__ == "__main__":
    executable = Path(sys.argv[1]).resolve(strict=True)
    run(executable)
    verify_intent(executable)

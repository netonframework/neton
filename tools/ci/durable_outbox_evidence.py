"""Reconcile Outbox handoff with a real receiver, without resending the business operation."""

import json
import secrets
import sys
import threading
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import database, expect, request, start


def run_case(binary, manual_first):
    with ExitStack() as stack:
        send_uri, send_sql = stack.enter_context(database("outbox"))
        recv_uri, recv_sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", recv_uri, token)
        traces = []
        mode = "normal"
        received = threading.Event()
        resume = threading.Event()

        class LookupPeer(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/outbox/lookup")
                expect(self.headers["Authorization"], "Bearer " + token)
                body = self.rfile.read(int(self.headers["Content-Length"]))
                traces.append(body)
                status, reply = request(receiver, self.path, body, token)
                if status == 200 and mode == "hold":
                    received.set()
                    expect(resume.wait(8), True)
                elif status == 200 and mode != "normal":
                    mismatched = json.loads(reply)
                    if mode == "identity":
                        mismatched["identity"]["messageId"] = "unrelated"
                    else:
                        mismatched["receiptId"] = "conflicting-receipt"
                    reply = json.dumps(mismatched).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        peer = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), LookupPeer))
        thread = threading.Thread(target=peer.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(peer.shutdown)
        pool = stack.enter_context(ThreadPoolExecutor(max_workers=1))
        stack.callback(resume.set)
        _, sender = start(stack, binary, "outbox", send_uri, token, outbox_drain=True, outbox_lookup_port=peer.server_port)
        expiry = int(send_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        status, operation = request(sender, "/outbox/submit", json.dumps({"key": "proof", "payload": "7", "deadline": expiry}), token)
        expect(status, 200)
        op_id = operation.decode()
        query = json.dumps({"operationId": op_id})

        def reconcile(expected):
            expect(request(sender, "/outbox/reconcile", query, token), (200, expected.encode()))

        command = json.dumps({"operationId": op_id, "commandId": "manual", "expectedAttempts": 3})

        def recover(expected, response=None):
            status, first = response or request(sender, "/outbox/recover", command, token)
            expect(status, 200)
            expect(json.loads(first)["decision"], expected)
            expect(request(sender, "/outbox/recover", command, token), (200, first))
            expect(request(sender, "/outbox/recover-denied", command, token), (403, b"DENIED"))
            expect(send_sql("SELECT outcome,count(*) FROM nd_management_audit GROUP BY outcome;"), f"{expected}|1")
            expect(send_sql("SELECT operation_id,expected_attempts,reason_code FROM nd_outbox_recovery_audit;"),
                   f"{op_id}|3|OPERATOR_RETRY")

        send_sql("UPDATE nd_outbox SET delivery_state='QUARANTINED',last_outcome='UNCONFIRMED',attempts=3;")
        reconcile("UNKNOWN")
        expect(len(traces), 1)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(send_sql("SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox;"), "QUARANTINED|3|t")
        status, receipt_body = request(receiver, "/outbox/receive", traces[0], token)
        expect(status, 200)
        receipt = json.loads(receipt_body)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")

        mode = "identity"
        reconcile("CONFLICT")
        expect(send_sql("SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox;"), "QUARANTINED|3|t")
        fingerprint = send_sql("SELECT evidence_conflict FROM nd_outbox;")
        expect(len(fingerprint), 64)
        mode = "normal"
        if manual_first:
            mode = "hold"
            pending = pool.submit(reconcile, "APPLIED")
            try:
                expect(received.wait(8), True)
                recover("APPLIED")
                expect(send_sql("SELECT delivery_state,attempts,replay_limit FROM nd_outbox;"), "READY|3|4")
                expect(request(sender, "/outbox/drain", "60000", token)[0], 200)
                send_sql("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 second';")
            finally:
                resume.set()
            pending.result(timeout=8)
            mode = "normal"
        else:
            delayed = json.dumps(dict(json.loads(command), hold=True))
            pending = pool.submit(request, sender, "/outbox/recover", delayed, token)
            try:
                expect(request(sender, "/outbox/status-checkpoint/recovery", "", token), (200, b"REACHED"))
                reconcile("APPLIED")
            finally:
                expect(request(sender, "/outbox/status-resume/recovery", "", token), (200, b"RESUMED"))
            recover("CONFLICT", pending.result(timeout=8))
            expect(request(sender, "/outbox/drain", "60000", token)[0], 200)
            send_sql("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 second';")
            reconcile("ALREADY_APPLIED")
        reconcile("ALREADY_APPLIED")
        mode = "receipt"
        reconcile("CONFLICT")
        expect(send_sql("SELECT delivery_state,attempts,receipt_id,evidence_applied,evidence_conflict FROM nd_outbox;"),
               f"HANDED_OFF|3|{receipt['receiptId']}|t|{fingerprint}")
        expect(request(sender, "/outbox/freeze", "", token), (200, b"true"))
        reconcile("UNKNOWN")
        expect(len(traces), 5 if manual_first else 6)
        expect(len(set(traces)), 1)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")


def run(binary):
    run_case(binary, manual_first=True)
    run_case(binary, manual_first=False)
    print("Outbox audit PASS: both recovery/evidence orders; one fixed command audit, immutable conflict evidence, one effect")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

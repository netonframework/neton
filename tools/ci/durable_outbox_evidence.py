"""Reconcile Outbox handoff and carry definitive recovery receipts across a real cutover."""

import hashlib
import json
import secrets
import sys
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import database, expect, request, start


def migrate_recovery_history(stack, binary, token, send_uri, send_sql, sender, receipts):
    target_uri, target_sql = stack.enter_context(database("outbox_migration"))
    target_sql("UPDATE nd_outbox_writer SET resource_id='recovery-target',generation=2,writable=false;")
    plan = dict(migration="recovery-copy", sourceResource="recovery-source", sourceEpoch=1,
                targetResource="recovery-target", targetEpoch=2, targetIncarnation=str(uuid.uuid4()),
                outboxManaged=True)
    status, digest = request(sender, "/outbox/manifest", "", token)
    expect(status, 200)
    plan["sourceSnapshotDigest"] = digest.decode()
    plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    controller = "controller"
    for sql, resource in ((send_sql, plan["sourceResource"]), (target_sql, plan["targetResource"])):
        sql("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
            VALUES (:'resource',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
            VALUES (:'resource',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true);
        """, resource=resource, token=controller, **plan)

    def launch(uri, resource, peer=None):
        config = {"RESOURCE": resource}
        if peer is not None:
            config["PEER"] = f"http://127.0.0.1:{peer}"
        return start(stack, binary, "migration", uri, token, cutover=config)[1]

    reservation = launch(target_uri, plan["targetResource"])
    origin = launch(send_uri, plan["sourceResource"], reservation)
    importer = launch(target_uri, plan["targetResource"], origin)

    def cutover(port, op, body):
        return request(port, f"/migration/cutover/{op}", json.dumps(body), token)

    last = None
    for index, size in enumerate((2, 1)):
        status, wire = request(sender, "/outbox/export", json.dumps(dict(after=last, limit=size)), token)
        expect(status, 200)
        page = json.loads(wire)
        rows = json.loads(page["rows"])
        expect(len(rows), size)
        expect(page.get("after"), last)
        if index == 0:
            expect([set(row) for row in rows], [{"submission", "message"}, {"recovery"}])
        else:
            expect([set(row) for row in rows], [{"recovery"}])
        expect(page["last"], "r:" + rows[-1]["recovery"]["receipt_id"])
        cursor = 0 if index == 0 else 2
        batch = dict(plan=plan, token=controller, id=f"history-page-{index}", expectedVersion=index,
                     cursor=cursor, nextCursor=cursor + size, page=page)
        status, first = cutover(importer, "copy-outbox", batch)
        expect(status, 200)
        expect(cutover(importer, "copy-outbox", batch), (200, first))
        last = page["last"]
    expect(request(sender, "/outbox/export", json.dumps(dict(after=last, limit=1)), token), (404, b"NOT_FOUND"))

    def history(sql):
        return sql("""
            SELECT to_jsonb(h) FROM nd_outbox_recovery_history h ORDER BY command_id;
        """)

    frozen_history = history(send_sql)
    expect(history(target_sql), frozen_history)
    expect(target_sql("SELECT count(*) FROM nd_management_command;"), "2")
    _, target = start(stack, binary, "outbox", target_uri, token, outbox_drain=True,
                      outbox_binding=(plan["targetResource"], plan["targetEpoch"]))
    expect(request(target, "/outbox/recover", receipts[0][0], token), (503, b"UNKNOWN"))

    control = dict(plan=plan, token=controller, version=0, digest=digest.decode())
    expect(cutover(origin, "verify", control), (200, b"VERIFIED"))
    expect(cutover(origin, "retire-outbox", control)[0], 200)
    control["version"] = 2
    expect(cutover(importer, "verify", control), (200, b"VERIFIED"))
    target_sql("UPDATE nd_management_audit SET decided_at=decided_at+interval '1 second';")
    expect(cutover(importer, "activate-outbox", control), (409, b"CONFLICT"))
    expect(target_sql("SELECT writable FROM nd_outbox_writer;"), "f")
    target_sql("UPDATE nd_management_audit SET decided_at=decided_at-interval '1 second';")
    expect(cutover(importer, "activate-outbox", control)[0], 200)
    for command, original in receipts:
        expect(request(target, "/outbox/recover", command, token), (200, original))
        changed = json.dumps(dict(json.loads(command), expectedAttempts=4))
        expect(request(target, "/outbox/recover", changed, token), (409, b"ID_CONFLICT"))
        expect(request(target, "/outbox/recover-denied", command, token), (403, b"DENIED"))
        expect(request(sender, "/outbox/recover", command, token), (503, b"UNKNOWN"))
    expect(history(target_sql), frozen_history)
    expect(target_sql("SELECT delivery_state,attempts,replay_limit FROM nd_outbox;"), "HANDED_OFF|3|4")


def run_case(binary, manual_first):
    with ExitStack() as stack:
        send_uri, send_sql = stack.enter_context(database("outbox_migration" if manual_first else "outbox"))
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
        binding = ("recovery-source", 1) if manual_first else None
        if binding is not None:
            send_sql("UPDATE nd_outbox_writer SET resource_id='recovery-source',generation=1;")
        _, sender = start(stack, binary, "outbox", send_uri, token, outbox_drain=True,
                          outbox_lookup_port=peer.server_port, outbox_binding=binding)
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
            return first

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
                applied = recover("APPLIED")
                expect(send_sql("SELECT delivery_state,attempts,replay_limit FROM nd_outbox;"), "READY|3|4")
                missing = json.dumps(dict(operationId=str(uuid.uuid4()), commandId="absent", expectedAttempts=3))
                status, conflict = request(sender, "/outbox/recover", missing, token)
                expect(status, 200)
                expect(json.loads(conflict)["decision"], "CONFLICT")
                expect(send_sql("SELECT count(*) FROM nd_outbox WHERE operation_id=:'op';",
                                op=json.loads(missing)["operationId"]), "0")
                send_sql("""
                    INSERT INTO nd_management_command(scope,actor,command_id,digest,outcome)
                    VALUES ('unrelated','fixture-operator','other',repeat('a',64),'APPLIED');
                """)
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
        if manual_first:
            migrate_recovery_history(stack, binary, token, send_uri, send_sql, sender,
                                     [(command, applied), (missing, conflict)])


def run(binary):
    run_case(binary, manual_first=True)
    run_case(binary, manual_first=False)
    print("Outbox audit PASS: both recovery/evidence orders, one effect, and original recovery receipts after cutover")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

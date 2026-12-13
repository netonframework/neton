"""DC-21: an offline Inbox restore cannot answer as authority or replay local work."""

import hashlib
import json
import secrets
import subprocess
import sys
import tempfile
import threading
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch
from urllib.parse import urlsplit

from durable_dc03 import ROOT, database, expect, hold_table, request, start, stop
from durable_outbox_copy import wait_for


def run(binary):
    with ExitStack() as stack:
        src, source = stack.enter_context(database("receiver"))
        dst, target = stack.enter_context(database("receiver"))
        sender_db, sender_sql = stack.enter_context(database("outbox"))
        token, status_token, push_token = (secrets.token_hex(32) for _ in range(3))
        for migration in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql",
                          "V037__callback_inbox_trace.sql", "V044__async_inbox_result_binding.sql",
                          "V045__async_inbox_result_terminal_fence.sql", "V047__async_result_recovery_audit.sql",
                          "V048__async_result_reservation_capacity.sql"):
            source((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        source("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
        expiry = int(source("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        wire_identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger")
        canonical = ["neton-outbox-event-v1", "EVENT", "NONE", "dc03", "local", "orders", "ledger",
                     "sync", "notifications", 1, "order-created", 1, "7", expiry, expiry]
        digest = hashlib.sha256(json.dumps(canonical, separators=(",", ":")).encode()).hexdigest()
        sync_wire = json.dumps(dict(identity=dict(wire_identity, messageId="sync", invocationId="sync", requestDigest=digest),
            destination="notifications", subscriptionVersion=1, operationType="order-created",
            schemaVersion=1, payload="7", acceptUntil=expiry, executeUntil=expiry))

        def credit(key):
            return json.dumps(dict(identity=dict(wire_identity, messageId=key, invocationId=key,
                requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest()), amount=7, expiresAt=expiry))

        audited = credit("audited")
        with patch.dict("os.environ", {"DC03_RESULT_PEER_LEDGER": "http://127.0.0.1:1",
                                      "DC03_RESULT_PEER_AUDIT": "http://127.0.0.1:1",
                                      "DC03_RESULT_PUSH_TOKEN_LEDGER": push_token}):
            _, sender_port = start(stack, binary, "outbox", sender_db, token)
        status, operation = request(sender_port, "/outbox/results/register", json.dumps(dict(
            key="backup-audit", retentionUntil=expiry + 300,
            targets=[dict(identity=json.loads(audited)["identity"], acceptUntil=expiry)])), token)
        expect(status, 200)

        sent = threading.Event()
        proof_read = threading.Event()

        class Peer(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                if self.path == "/proof":
                    proof_read.set()
                    status, body = request(sender_port, "/outbox/results/proof",
                                           self.rfile.read(int(self.headers["Content-Length"])), push_token)
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                sent.set()
                self.send_error(503)

        peer = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Peer))
        serve = threading.Thread(target=peer.serve_forever, daemon=True)
        serve.start()
        stack.callback(serve.join)
        stack.callback(peer.shutdown)
        result_env = {"DC03_ASYNC_RESULT_URL": f"http://127.0.0.1:{peer.server_port}/result",
                      "DC03_ASYNC_RESULT_TOKEN": push_token, "DC03_ASYNC_RESULT_STATUS_TOKEN": status_token,
                      "DC03_ASYNC_RESULT_DEADLINE": str(expiry + 300), "DC03_RESULT_CANCEL_FIXTURE": "1",
                      "DC03_ASYNC_RESERVE_RESULT": "1",
                      "DC03_ASYNC_RESULT_OPERATION": operation.decode(),
                      "DC03_ASYNC_RESULT_PROOF_URL": f"http://127.0.0.1:{peer.server_port}/proof"}

        def receiver(uri, result=False):
            if not result:
                return start(stack, binary, "receiver", uri, token, async_inbox=True)
            with patch.dict("os.environ", result_env):
                return start(stack, binary, "receiver", uri, token, async_inbox=True)

        sync_source, sync_port = start(stack, binary, "receiver", src, token)
        sync_receipt = request(sync_port, "/outbox/receive", sync_wire, token)
        expect(sync_receipt[0], 200)
        stop(sync_source)
        worker, port = receiver(src, result=True)
        expect(request(port, "/fixture/result-worker/stop", "", status_token), (200, b"stopped"))
        terminal, queued = credit("terminal"), credit("queued")
        expect(request(port, "/async/accept", terminal, token)[0], 202)
        wait_for(lambda: request(port, "/async/result", terminal, token)[0], lambda code: code == 200,
                 "terminal receipt before backup")
        expect(source("SELECT state,attempts FROM nd_async_result_outbox;"), "PENDING|0")
        status, accepted = request(port, "/async/accept", audited, token)
        expect(status, 202)
        audited_id = json.loads(accepted)["receiptId"]
        wait_for(lambda: request(port, "/async/result", audited, token)[0], lambda code: code == 200,
                 "audited receipt before backup")
        result_wire = source("SELECT wire FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=audited_id)
        expect(request(sender_port, "/outbox/results/observe", result_wire, push_token)[0], 200)
        source("UPDATE nd_async_result_outbox SET state='NEEDS_ATTENTION',attempts=8 WHERE receipt_id=:'id';",
               id=audited_id)
        reconcile = "/async/delivery-reconcile"
        recovery = json.dumps(dict(receiptId=audited_id, commandId="before-backup", expectedAttempts=8,
                                   reasonCode="MATCHED_PROOF"))
        response = request(port, reconcile, recovery, status_token)
        expect(response[0], 200)
        expect(proof_read.is_set(), True)
        proof_read.clear()
        audit = json.loads(response[1])
        expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{audited_id}|SUCCEEDED")
        stop(worker)
        with hold_table(source, "receipt_gate") as blocked:
            worker, port = receiver(src)
            blocked(1)
            status, receipt = request(port, "/async/accept", queued, token)
            expect(status, 202)
            stop(worker)

        work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        archive, sql = work / "inbox.dump", work / "restore.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", archive, src], check=True)
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", sql, archive], check=True)
        worker, port = receiver(src)
        wait_for(lambda: request(port, "/async/result", queued, token)[0], lambda code: code == 200,
                 "original database completed the queued effect after backup")
        expect(source("SELECT balance,applies FROM ledger;"), "28|4")
        stop(worker)

        scripts = ROOT / "neton-durable/sql/postgresql/backup"
        prepare, seal = scripts / "prepare_inbox_restore.sql", scripts / "quarantine_restored_inbox.sql"
        name = target("SELECT current_database();")
        base = ["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", dst,
                "-v", f"restored_database={name}"]
        rejected = subprocess.run(base + ["-f", sql, "-f", seal], capture_output=True, text=True)
        assert rejected.returncode and "must be prepared" in rejected.stderr, rejected.stderr
        expect(target("SELECT balance,applies FROM ledger;"), "0|0")
        prepared = base + ["-f", prepare, "-f", sql, "-f", seal]
        subprocess.run(prepared + ["-v", "restored_generation=11"], check=True)
        snapshot = "SELECT jsonb_agg(to_jsonb(q) ORDER BY receipt_id) FROM nd_async_result_outbox q;"
        original = target(snapshot)
        for change in (
            "SET send_until=send_until+1",
            "SET wire=jsonb_set(wire::jsonb,'{operationId}',to_jsonb(gen_random_uuid()))::text",
            "SET wire=jsonb_set(wire::jsonb,'{receipt,identity,messageId}',to_jsonb('other'::text))::text",
            "SET wire=jsonb_set(wire::jsonb,'{receipt,result}',to_jsonb('changed'::text))::text",
            "SET wire=jsonb_set(wire::jsonb,'{receipt,state}',to_jsonb('RECEIVED'::text))::text",
            "DELETE",
        ):
            table = "public.nd_async_result_outbox"
            mutation = f"DELETE FROM {table}" if change == "DELETE" else f"UPDATE {table} {change}"
            fault = (f"ALTER TABLE {table} DISABLE TRIGGER USER; {mutation} WHERE state='PENDING'; "
                     f"ALTER TABLE {table} ENABLE TRIGGER USER;")
            damaged = subprocess.run(base + ["-v", "restored_generation=12", "-f", prepare, "-f", sql,
                                             "-c", fault, "-f", seal], capture_output=True, text=True)
            reason = "binding" if change == "DELETE" else "envelope"
            assert damaged.returncode and f"Inconsistent restored RESULT {reason}" in damaged.stderr, (
                change, damaged.stderr[-600:])
            expect(target("SELECT generation FROM nd_inbox_restore_quarantine;"), "11")
            expect(target(snapshot), original)
        print("DC-21 RESULT backup PASS: six damaged pending deliveries rejected without replacing sealed evidence")
        # The archive already has one pending and one confirmed RESULT. Populate
        # just enough additional rows to cross each limit only with the reservation.
        for count, state in ((255, "PENDING"), (4094, "CONFIRMED")):
            fault = f"""
                SET LOCAL search_path=pg_catalog,public;
                ALTER TABLE nd_async_result_outbox DISABLE TRIGGER USER;
                WITH copies AS (
                    INSERT INTO nd_async_inbox
                    SELECT (jsonb_populate_record(i,jsonb_build_object('receipt_id',gen_random_uuid(),
                        'message_id','copy-'||n,'invocation_id','copy-'||n))).*
                    FROM nd_async_inbox i CROSS JOIN generate_series(1,{count}) n WHERE message_id='terminal'
                    RETURNING *
                )
                INSERT INTO nd_async_result_outbox
                SELECT (jsonb_populate_record(q,jsonb_build_object('receipt_id',c.receipt_id,'state','{state}',
                    'wire',jsonb_set(jsonb_set(jsonb_set(q.wire::jsonb,'{{receipt,receiptId}}',to_jsonb(c.receipt_id)),
                        '{{receipt,identity,messageId}}',to_jsonb(c.message_id)),
                        '{{receipt,identity,invocationId}}',to_jsonb(c.invocation_id))::text))).*
                FROM copies c CROSS JOIN nd_async_result_outbox q WHERE q.state='PENDING';
                ALTER TABLE nd_async_result_outbox ENABLE TRIGGER USER;
                SET LOCAL search_path=pg_catalog;
            """
            # The ordinary queued acceptance has no binding. Exactly full is legal;
            # roll back this successful seal so the next import sees the same database.
            restore = base + ["-v", "restored_generation=12", "-f", prepare, "-f", sql, "-c", fault]
            full = subprocess.run(restore + ["-f", seal, "-c", "ROLLBACK"], capture_output=True, text=True)
            assert full.returncode == 0, full.stderr[-600:]
            reserve = """
                SET LOCAL search_path=pg_catalog,public;
                UPDATE public.nd_async_inbox SET result_operation_id=gen_random_uuid(),
                    result_send_until=accept_until+300 WHERE message_id='queued';
                SET LOCAL search_path=pg_catalog;
            """
            damaged = subprocess.run(restore + ["-c", reserve, "-f", seal], capture_output=True, text=True)
            assert damaged.returncode and "Inconsistent restored RESULT capacity" in damaged.stderr, (
                count, damaged.stderr[-600:])
            expect(target("SELECT generation FROM nd_inbox_restore_quarantine;"), "11")
            expect(target(snapshot), original)
        print("DC-18/DC-21 RESULT backup PASS: reservations count against outstanding and retained limits")
        rejected = subprocess.run(prepared + ["-v", "restored_generation=3"], capture_output=True, text=True)
        assert rejected.returncode and "exceed the existing Inbox seal" in rejected.stderr, rejected.stderr
        expect(target("SELECT generation FROM nd_inbox_restore_quarantine;"), "11")

        sync_worker, at = start(stack, binary, "receiver", dst, token)
        for route in ("receive", "lookup"):
            expect(request(at, f"/outbox/{route}", sync_wire, token), (503, b"UNKNOWN"))
        stop(sync_worker)
        rollbacks = "SELECT xact_rollback FROM pg_stat_database WHERE datname=current_database();"
        before = int(target(rollbacks))
        worker, at = receiver(dst, result=True)
        wait_for(lambda: int(target(rollbacks)), lambda n: n >= before + 2, "closed restored worker transactions")
        for route, wire in (("accept", terminal), ("result", queued), ("accept", queued), ("result", terminal)):
            expect(request(at, f"/async/{route}", wire, token), (503, b"UNKNOWN"))
        expect(request(at, reconcile, recovery, status_token), (503, b"UNKNOWN"))
        stop(worker)
        expect(sent.is_set(), False)
        expect(proof_read.is_set(), False)
        expect(target("SELECT balance,applies FROM ledger;"), "21|3")
        expect(target("SELECT state,attempts FROM nd_async_result_outbox ORDER BY state;"), "CONFIRMED|8\nPENDING|0")
        expect(json.loads(target("SELECT recovery_audit FROM nd_async_result_outbox WHERE receipt_id=:'id';",
                                 id=audited_id)), audit)
        expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{audited_id}|SUCCEEDED")
        expect(target("SELECT result_operation_id,result_send_until FROM nd_async_inbox WHERE message_id='terminal';"),
               f"{result_env['DC03_ASYNC_RESULT_OPERATION']}|{expiry + 300}")
        expect(target("SELECT receipt_id::text,result IS NULL FROM nd_async_inbox WHERE message_id='queued';"),
               f"{json.loads(receipt)['receiptId']}|t")
        # A worker that ignores the runtime gate still cannot claim the archived RESULT.
        old_claim = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", dst,
            "-c", "UPDATE nd_async_result_outbox SET attempts=attempts+1"],
            capture_output=True, text=True)
        assert old_claim.returncode and "Restored Inbox is quarantined" in old_claim.stderr, old_claim.stderr
        for table in ("nd_migration_batch_payload", "nd_migration_mapping"):
            blocked = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", dst,
                                      "-c", f"DELETE FROM public.{table} WHERE false"], capture_output=True, text=True)
            assert blocked.returncode and "Restored Inbox is quarantined" in blocked.stderr, blocked.stderr
        print("DC-21 Inbox backup PASS: no authoritative ACK, pending business/RESULT unchanged, generation cannot roll back")
        print("DC-21/DC-39 RESULT audit backup PASS: original audit preserved but not returned as authoritative")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

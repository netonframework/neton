"""Reconcile Outbox handoff and carry definitive recovery receipts across a real cutover."""

import hashlib
import http.client
import json
import secrets
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, advance_retention_clock, database, expect, hold_outbox_row, hold_table, request, start, stop
from durable_outbox_drain import hold_receipt
from durable_outbox_copy import read_across_activation_change, reject_activation_drift, wait_for
from outbox_recovery_integrity import verify as verify_recovery
from saga_forward_cutover import kill, unread_post


RECOVERY_GUARD = ROOT / "neton-durable/sql/postgresql/V078__outbox_recovery_integrity.sql"


def protect_commands(sql, *, legacy=False):
    sql((ROOT / "neton-durable/sql/postgresql/V077__management_decision_integrity.sql").read_text())
    if not legacy:
        sql(RECOVERY_GUARD.read_text())


def migrate_recovery_history(stack, binary, token, send_uri, send_sql, sender, receipts, *, saturated=False,
                             late=None, activation_drift=False):
    target_uri, target_sql = stack.enter_context(database("outbox_migration"))
    protect_commands(target_sql, legacy=not saturated)
    target_sql("UPDATE nd_outbox_writer SET resource_id='recovery-target',generation=2,writable=false;")
    plan = dict(migration="recovery-copy", sourceResource="recovery-source", sourceEpoch=1,
                targetResource="recovery-target", targetEpoch=2, targetIncarnation=str(uuid.uuid4()),
                outboxManaged=True)
    def manifest():
        return request(sender, "/outbox/manifest", "", token)

    if not saturated:
        expect(send_sql("SELECT attempts,replay_limit FROM nd_outbox;"), "3|4")
        for attempts, limit in ((3, 0), (3, 5), (2, 4), (5, 4), (4, 5)):
            send_sql("UPDATE nd_outbox SET attempts=:'attempts',replay_limit=:'limit';",
                     attempts=attempts, limit=limit)
            try:
                expect(manifest(), (409, b"CONFLICT"))
            finally:
                send_sql("UPDATE nd_outbox SET attempts=3,replay_limit=4;")

        receipt_id, reason = send_sql("""
            SELECT receipt_id,reason_code FROM nd_outbox_recovery_history WHERE outcome='APPLIED';
        """).split("|")

        def set_reason(value):
            send_sql("""
                BEGIN;
                ALTER TABLE nd_outbox_recovery_audit DISABLE TRIGGER nd_keep_outbox_recovery_audit;
                UPDATE nd_outbox_recovery_audit SET reason_code=:'reason' WHERE receipt_id=:'receipt';
                ALTER TABLE nd_outbox_recovery_audit ENABLE TRIGGER nd_keep_outbox_recovery_audit;
                COMMIT;
            """, reason=value, receipt=receipt_id)

        set_reason("CHANGED" if reason != "CHANGED" else "OTHER")
        try:
            expect(manifest(), (409, b"CONFLICT"))
        finally:
            set_reason(reason)

    status, digest = manifest()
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
        if peer is not None and uri == target_uri:
            config.update(AUTHORITY_PLAN=json.dumps(plan), AUTHORITY_VERSION=str(512 if saturated else 2))
            if late:
                config["OUTBOX_LOOKUP"] = f"http://127.0.0.1:{late[0]}/outbox/lookup"
        if peer is not None:
            config["PEER"] = f"http://127.0.0.1:{peer}"
        return start(stack, binary, "migration", uri, token, cutover=config)

    _, reservation = launch(target_uri, plan["targetResource"])
    _, origin = launch(send_uri, plan["sourceResource"], reservation)
    importer_process, importer = launch(target_uri, plan["targetResource"], origin)

    def cutover(port, op, body):
        return request(port, f"/migration/cutover/{op}", json.dumps(body), token)

    last = None
    cursor = 0
    sizes = [16] * 512 if saturated else [2, 1]
    for index, size in enumerate(sizes):
        status, wire = request(sender, "/outbox/export", json.dumps(dict(after=last, limit=size)), token)
        expect(status, 200)
        page = json.loads(wire)
        rows = json.loads(page["rows"])
        expect(len(rows), size)
        expect(page.get("after"), last)
        if saturated:
            expected_fields = {"submission", "message"} if cursor < 4096 else {"recovery"}
            expect([set(row) for row in rows], [expected_fields] * size)
        elif index == 0:
            expect([set(row) for row in rows], [{"submission", "message"}, {"recovery"}])
        else:
            expect([set(row) for row in rows], [{"recovery"}])
        tail = rows[-1]
        expect(page["last"], "r:" + tail["recovery"]["receipt_id"] if "recovery" in tail else tail["message"]["message_id"])
        batch = dict(plan=plan, token=controller, id=f"history-page-{index}", expectedVersion=index,
                     cursor=cursor, nextCursor=cursor + size, page=page)
        if not saturated and index == 0:
            expect(manifest(), (200, digest))

            def reject_copy(exported, records):
                encoded = json.dumps(records)
                payload = f"neton-outbox-page-v2:{exported.get('after') or ''}:{exported['last']}:{encoded}"
                changed = dict(exported, rows=encoded, digest=hashlib.sha256(payload.encode()).hexdigest())
                invalid = dict(batch, page=changed, nextCursor=len(records))
                expect(cutover(importer, "copy-outbox", invalid), (409, b"CONFLICT"))
                expect(target_sql("""
                    SELECT cursor_pos,manifest_version,
                        (SELECT count(*) FROM nd_migration_batch),
                        (SELECT count(*) FROM nd_migration_batch_payload),
                        (SELECT count(*) FROM nd_submission),(SELECT count(*) FROM nd_outbox),
                        (SELECT count(*) FROM nd_management_command),(SELECT count(*) FROM nd_management_audit),
                        (SELECT count(*) FROM nd_outbox_recovery_audit)
                    FROM nd_migration_control WHERE migration_id='recovery-copy';
                """), "0|0|0|0|0|0|0|0|0")

            recovery = rows[1]["recovery"]
            original = recovery["digest"]
            recovery["digest"] = ("0" if original[0] != "0" else "1") + original[1:]
            reject_copy(page, rows)

            # Receipt UUID order varies. Include both decisions so the grant is always on this page.
            status, wire = request(sender, "/outbox/export", json.dumps(dict(after=None, limit=3)), token)
            expect(status, 200)
            complete = json.loads(wire)
            records = json.loads(complete["rows"])
            expect(sorted(row["recovery"]["outcome"] for row in records[1:]), ["APPLIED", "CONFLICT"])
            expect(records[0]["message"]["replay_limit"], 4)
            records[0]["message"]["replay_limit"] = 5
            reject_copy(complete, records)
            # Locally valid range, but no APPLIED decision for a fifth attempt.
            records[0]["message"]["attempts"] = 4
            reject_copy(complete, records)
        if saturated and index == len(sizes) - 1:
            connection = http.client.HTTPConnection("127.0.0.1", importer, timeout=10)
            try:
                connection.request("POST", "/migration/cutover/copy-outbox", json.dumps(batch), {
                    "Authorization": "Bearer " + token, "Content-Type": "application/json", "Connection": "close",
                })
                deadline = time.monotonic() + 10
                while target_sql("SELECT cursor_pos,manifest_version FROM nd_migration_control "
                                 "WHERE migration_id='recovery-copy';") != f"{cursor + size}|{index + 1}":
                    if time.monotonic() >= deadline:
                        response = connection.getresponse()
                        raise AssertionError(f"last batch did not commit: HTTP {response.status} {response.read()!r}")
                    time.sleep(.03)
                importer_process.kill()
                importer_process.wait(timeout=5)
            finally:
                connection.close()
            importer_process, importer = launch(target_uri, plan["targetResource"], origin)
        status, first = cutover(importer, "copy-outbox", batch)
        expect(status, 200)
        if not saturated or index == len(sizes) - 1:
            expect(cutover(importer, "copy-outbox", batch), (200, first))
        if saturated and index == len(sizes) - 1:
            expect(json.loads(first)["receiptId"], target_sql(
                "SELECT receipt_id::text FROM nd_migration_batch WHERE batch_id=:'id';", id=batch["id"]))
        last = page["last"]
        cursor += size
    expect(request(sender, "/outbox/export", json.dumps(dict(after=last, limit=1)), token), (404, b"NOT_FOUND"))

    def history(sql):
        return sql("""
            SELECT to_jsonb(h) FROM nd_outbox_recovery_history h ORDER BY command_id;
        """)

    frozen_history = history(send_sql)
    expect(history(target_sql), frozen_history)
    expect(target_sql("SELECT count(*) FROM nd_management_command;"), "4096" if saturated else "2")
    _, target = start(stack, binary, "outbox", target_uri, token, outbox_drain=True,
                      outbox_binding=(plan["targetResource"], plan["targetEpoch"]))
    expect(request(target, "/outbox/recover", receipts[0][0], token), (503, b"UNKNOWN"))

    control = dict(plan=plan, token=controller, version=0, digest=digest.decode())
    expect(cutover(origin, "verify", control), (200, b"VERIFIED"))
    expect(cutover(origin, "retire-outbox", control)[0], 200)
    control["version"] = len(sizes)
    expect(cutover(importer, "verify", control), (200, b"VERIFIED"))
    if not saturated:
        target_sql("UPDATE nd_outbox SET replay_limit=5;")
        try:
            expect(cutover(importer, "activate-outbox", control), (409, b"CONFLICT"))
            expect(target_sql("""
                SELECT writable,(SELECT count(*) FROM nd_migration_activation) FROM nd_outbox_writer;
            """), "f|0")
        finally:
            target_sql("UPDATE nd_outbox SET replay_limit=4;")

    def routed(body):
        return request(importer, "/outbox/authority-recovery", body, token)

    def by_key(body):
        return request(importer, "/outbox/authority-recovery-key", json.loads(body)["commandId"], token)

    def replay(body):
        return request(importer, "/outbox/authority-replay", body, token)

    expect(replay(receipts[0][0]), (503, b"UNKNOWN"))
    if late:
        path = "/outbox/authority-reconcile/handoff"
        operation = json.loads(receipts[0][0])["operationId"]
        expect(request(importer, path, operation, token), (503, b"UNKNOWN"))
    expect(routed(receipts[0][0]), (503, b"UNKNOWN"))
    expect(by_key(receipts[0][0]), (503, b"UNKNOWN"))
    # Simulate a damaged archive independently of the online write guard.
    def drift(sign):
        target_sql(f"""
            BEGIN;
            ALTER TABLE nd_management_audit DISABLE TRIGGER nd_guard_management_audit;
            UPDATE nd_management_audit SET decided_at=decided_at{sign}interval '1 second';
            ALTER TABLE nd_management_audit ENABLE TRIGGER nd_guard_management_audit;
            COMMIT;
        """)

    drift("+")
    expect(cutover(importer, "activate-outbox", control), (409, b"CONFLICT"))
    expect(target_sql("SELECT writable FROM nd_outbox_writer;"), "f")
    drift("-")
    # UTC formatting without an era would otherwise reproduce the original manifest.
    target_sql("""
        BEGIN;
        ALTER TABLE nd_management_audit DISABLE TRIGGER nd_guard_management_audit;
        CREATE TABLE fixture_saved_times AS SELECT receipt_id,decided_at FROM nd_management_audit;
        UPDATE nd_management_audit SET decided_at=CAST(
            to_char(decided_at AT TIME ZONE 'UTC','YYYY-MM-DD HH24:MI:SS.US') || '+00 BC' AS timestamptz);
        ALTER TABLE nd_management_audit ENABLE TRIGGER nd_guard_management_audit;
        COMMIT;
    """)
    expect(cutover(importer, "activate-outbox", control), (409, b"CONFLICT"))
    expect(target_sql("SELECT writable FROM nd_outbox_writer;"), "f")
    target_sql("""
        BEGIN;
        ALTER TABLE nd_management_audit DISABLE TRIGGER nd_guard_management_audit;
        UPDATE nd_management_audit a SET decided_at=s.decided_at FROM fixture_saved_times s
            WHERE a.receipt_id=s.receipt_id;
        DROP TABLE fixture_saved_times;
        ALTER TABLE nd_management_audit ENABLE TRIGGER nd_guard_management_audit;
        COMMIT;
    """)
    expect(cutover(importer, "activate-outbox", control)[0], 200)
    if late:
        _, blind = launch(target_uri, plan["targetResource"], 1)
        expect(request(blind, path, operation, token), (503, b"UNKNOWN"))
        snapshot = "SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox;"
        expect(target_sql(snapshot), "READY|3|t")
        if activation_drift:
            reject_activation_drift(target_sql, "nd_outbox", lambda: request(importer, path, operation, token), update=True)
            expect(target_sql(snapshot), "READY|3|t")
        expect(request(importer, path, operation, token), (200, b"APPLIED"))
        expect(request(importer, path, operation, token), (200, b"ALREADY_APPLIED"))
        expect(target_sql("SELECT receipt_id,evidence_applied,lease_token IS NULL FROM nd_outbox;"),
               f"{late[1]}|t|t")
        expect(send_sql(snapshot), "READY|3|t")
        print("DC-39 handoff authority PASS: late receipt after manual recovery settles only the activated target")
    for command, original in receipts:
        expect(by_key(command), (200, original))
        expect(routed(command), (200, original))
        expect(replay(command), (200, original))
        expect(request(target, "/outbox/recover", command, token), (200, original))
        changed = json.dumps(dict(json.loads(command), expectedAttempts=4))
        expect(routed(changed), (404, b"NOT_FOUND"))
        expect(by_key(changed), (200, original))
        expect(replay(changed), (409, b"ID_CONFLICT"))
        expect(request(target, "/outbox/recover", changed, token), (409, b"ID_CONFLICT"))
        expect(request(target, "/outbox/recover-denied", command, token), (403, b"DENIED"))
        expect(request(sender, "/outbox/recover", command, token), (503, b"UNKNOWN"))
    command, original = receipts[0]
    absent = json.dumps(dict(json.loads(command), commandId="never-issued"))
    if not saturated and not late:
        for read in (by_key, routed):
            for wire in (command, absent):
                expect(read_across_activation_change(target_sql, lambda: read(wire)), (503, b"UNKNOWN"))
    expect(by_key(absent), (404, b"NOT_FOUND"))
    expect(routed(absent), (404, b"NOT_FOUND"))
    if not saturated:
        target_sql("CREATE TABLE saved_recovery AS SELECT * FROM nd_outbox_recovery_audit;")
        migration = RECOVERY_GUARD.read_text()
        for mutation in ("DELETE FROM nd_outbox_recovery_audit",
                         "UPDATE nd_outbox_recovery_audit SET reason_code='CHANGED'"):
            target_sql(mutation)
            target_sql(f"""
                DO $probe$
                BEGIN
                    EXECUTE $ddl$ {migration} $ddl$;
                    RAISE EXCEPTION 'V078 accepted a broken archive';
                EXCEPTION WHEN SQLSTATE 'P0078' THEN NULL;
                END $probe$;
            """)
            for body, _ in receipts:
                expect(by_key(body), (503, b"UNKNOWN"))
                expect(routed(json.dumps(dict(json.loads(body), expectedAttempts=4))), (503, b"UNKNOWN"))
                expect(routed(body), (503, b"UNKNOWN"))
                expect(replay(body), (503, b"UNKNOWN"))
                for op in ("recover", "recover-status"):
                    expect(request(target, f"/outbox/{op}", body, token), (503, b"UNKNOWN"))
            expect(routed(absent), (404, b"NOT_FOUND"))
            target_sql("DELETE FROM nd_outbox_recovery_audit; INSERT INTO nd_outbox_recovery_audit SELECT * FROM saved_recovery;")
        target_sql(migration)
        expect(by_key(command), (200, original))
        expect(routed(command), (200, original))
        verify_recovery(target_sql)
        print("DC-31/DC-39 routed Outbox recovery PASS: damaged domain evidence stays unknown, original key survives repair")
    expect(history(target_sql), frozen_history)
    if saturated:
        original_id = json.loads(receipts[0][0])["operationId"]
        expect(target_sql("SELECT delivery_state,attempts,replay_limit FROM nd_outbox WHERE operation_id=:'id';",
                          id=original_id), "READY|1|2")
        expect(target_sql("SELECT (SELECT count(*) FROM nd_outbox),(SELECT count(*) FROM nd_outbox_recovery_history);"),
               "4096|4096")
        expect(send_sql("SELECT writable FROM nd_outbox_writer;"), "f")
        print("DC-18/DC-39/DC-50 Outbox migration PASS: 8192 records, lost final response, original audit after activation")
    else:
        expect(target_sql("SELECT delivery_state,attempts,replay_limit FROM nd_outbox;"), "HANDED_OFF|3|4")
        fresh = json.dumps(dict(json.loads(command), commandId="post-activation"))
        reject_activation_drift(target_sql, "nd_outbox_recovery_audit", lambda: replay(fresh))
        expect(by_key(fresh), (404, b"NOT_FOUND"))
        code, decision = replay(fresh)
        expect(code, 200)
        expect(json.loads(decision)["decision"], "CONFLICT")
        expect(routed(fresh), (200, decision))
        expect(by_key(fresh), (200, decision))
        expect(replay(fresh), (200, decision))
        expect(history(send_sql), frozen_history)
        expect(target_sql("SELECT delivery_state,attempts,replay_limit FROM nd_outbox;"), "HANDED_OFF|3|4")
        print("DC-39 routed recovery PASS: original and new decisions on the active writer only")


def run_case(binary, manual_first, late=False, activation_drift=False):
    with ExitStack() as stack:
        send_uri, send_sql = stack.enter_context(database("outbox_migration" if manual_first else "outbox"))
        protect_commands(send_sql)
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
                    if late:
                        self.close_connection = True
                        return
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
        pool = stack.enter_context(ThreadPoolExecutor(max_workers=2))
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
            expect(request(sender, "/outbox/recover-status", command, token), (200, first))
            revoked_lookup = json.dumps(dict(json.loads(command), hold=True))
            with hold_table(send_sql, "nd_outbox_writer") as blocked:
                pending_lookup = pool.submit(request, sender, "/outbox/recover-status", revoked_lookup, token)
                blocked(1)
                expect(request(sender, "/outbox/status-resume/recovery-read", "", token), (200, b"RESUMED"))
            expect(pending_lookup.result(timeout=8), (403, b"DENIED"))
            expect(request(sender, "/outbox/recover-status", command, token), (200, first))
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
        if not manual_first:
            snapshot = "SELECT to_jsonb(o),to_jsonb(s) FROM nd_outbox o JOIN nd_submission s USING(operation_id);"
            before = send_sql(snapshot)
            for mode, change in (("normal", "attempts=attempts+1"), ("identity", "evidence_conflict=repeat('0',64)")):
                send_sql(f"""
                    CREATE SEQUENCE settlement_fault;
                    CREATE FUNCTION corrupt_settlement() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF nextval('settlement_fault')=1 THEN
                            UPDATE nd_outbox SET {change} WHERE operation_id=NEW.operation_id;
                        END IF;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER corrupt_settlement AFTER UPDATE ON nd_outbox
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION corrupt_settlement();
                """)
                reconcile("UNKNOWN")
                expect(send_sql("SELECT is_called FROM settlement_fault;"), "t")
                expect(send_sql(snapshot), before)
                send_sql("DROP TRIGGER corrupt_settlement ON nd_outbox; DROP FUNCTION corrupt_settlement(); DROP SEQUENCE settlement_fault;")
            expect(len(traces), 3)
        reconcile("CONFLICT")
        expect(send_sql("SELECT delivery_state,attempts,receipt_id IS NULL FROM nd_outbox;"), "QUARANTINED|3|t")
        fingerprint = send_sql("SELECT evidence_conflict FROM nd_outbox;")
        expect(len(fingerprint), 64)
        mode = "normal"
        if manual_first:
            original = send_sql("SELECT delivery_state,attempts,replay_limit,evidence_conflict FROM nd_outbox;")
            snapshot = "SELECT row_to_json(o) FROM nd_outbox o;"
            original_row = send_sql(snapshot)

            def check_recovery_fault(event, table, body, condition=""):
                send_sql(f"""
                    CREATE FUNCTION recovery_fault() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN {body} END $$;
                    CREATE TRIGGER recovery_fault {event} ON {table}
                        FOR EACH ROW {condition} EXECUTE FUNCTION recovery_fault();
                """)
                try:
                    expect(request(sender, "/outbox/recover", command, token), (503, b"UNKNOWN"))
                    expect(request(sender, "/outbox/recover-status", command, token), (404, b"UNKNOWN"))
                    expect(send_sql(snapshot), original_row)
                    expect(send_sql("""
                        SELECT (SELECT count(*) FROM nd_management_command),
                               (SELECT count(*) FROM nd_management_audit),
                               (SELECT count(*) FROM nd_outbox_recovery_audit);
                    """), "0|0|0")
                finally:
                    send_sql(f"DROP TRIGGER recovery_fault ON {table}; DROP FUNCTION recovery_fault();")

            for body in (
                "RETURN NULL;",
                "NEW.replay_limit := NEW.replay_limit + 1; RETURN NEW;",
                "NEW.next_attempt_at := NEW.next_attempt_at + interval '1 hour'; RETURN NEW;",
            ):
                check_recovery_fault("BEFORE UPDATE", "nd_outbox", body,
                                     "WHEN (OLD.delivery_state='QUARANTINED' AND NEW.delivery_state='READY')")
            check_recovery_fault("AFTER INSERT", "nd_management_audit",
                                 "UPDATE nd_outbox SET payload='8' WHERE delivery_state='READY'; RETURN NEW;")
            writer = "SELECT to_jsonb(w) FROM nd_outbox_writer w;"
            original_writer = send_sql(writer)
            send_sql("""
                CREATE SEQUENCE recovery_writer_fault;
                CREATE FUNCTION replace_recovery_writer() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_outbox_writer SET generation=generation+1;
                    IF FOUND THEN PERFORM nextval('recovery_writer_fault'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER replace_writer AFTER INSERT ON nd_management_audit
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION replace_recovery_writer();
            """)
            expect(request(sender, "/outbox/recover", command, token), (503, b"UNKNOWN"))
            expect(send_sql("SELECT is_called FROM recovery_writer_fault;"), "t")
            expect(send_sql(writer), original_writer)
            expect(send_sql(snapshot), original_row)
            expect(send_sql("""
                SELECT (SELECT count(*) FROM nd_management_command),(SELECT count(*) FROM nd_management_audit),
                       (SELECT count(*) FROM nd_outbox_recovery_audit);
            """), "0|0|0")
            send_sql("DROP TRIGGER replace_writer ON nd_management_audit;")

            send_sql("""
                CREATE FUNCTION replace_reason() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN NEW.reason_code='WRONG_REASON'; RETURN NEW; END $$;
                CREATE TRIGGER replace_reason BEFORE INSERT ON nd_outbox_recovery_audit
                    FOR EACH ROW EXECUTE FUNCTION replace_reason();
            """)
            expect(request(sender, "/outbox/recover", command, token), (503, b"UNKNOWN"))
            expect(request(sender, "/outbox/recover-status", command, token), (404, b"UNKNOWN"))
            expect(send_sql("SELECT delivery_state,attempts,replay_limit,evidence_conflict FROM nd_outbox;"), original)
            expect(send_sql("""
                SELECT (SELECT count(*) FROM nd_management_command),
                       (SELECT count(*) FROM nd_management_audit),
                       (SELECT count(*) FROM nd_outbox_recovery_audit);
            """), "0|0|0")
            send_sql("DROP TRIGGER replace_reason ON nd_outbox_recovery_audit; DROP FUNCTION replace_reason();")
            admin, admin_port = start(stack, binary, "outbox", send_uri, token, outbox_drain=True,
                                      outbox_binding=binding)
            mode = "hold"
            pending = pool.submit(reconcile, "UNKNOWN" if late else "APPLIED")
            try:
                expect(received.wait(8), True)
                with unread_post(admin_port, "/outbox/recover", command, token):
                    receipt_id = wait_for(lambda: send_sql("""
                        SELECT receipt_id FROM nd_outbox_recovery_history
                        WHERE command_id='manual' AND outcome='APPLIED';
                    """), bool, "committed manual decision before dropping the response")
                    kill(admin)
                _, restarted = start(stack, binary, "outbox", send_uri, token, outbox_drain=True,
                                     outbox_binding=binding)
                observed = request(restarted, "/outbox/recover-status", command, token)
                expect(observed[0], 200)
                expect(json.loads(observed[1])["receiptId"], receipt_id)
                applied = recover("APPLIED", observed)
                expect(request(restarted, "/outbox/recover", command, token), observed)
                expect(send_sql("SELECT delivery_state,attempts,replay_limit FROM nd_outbox;"), "READY|3|4")
                missing = json.dumps(dict(operationId=str(uuid.uuid4()), commandId="absent", expectedAttempts=3))
                status, conflict = request(sender, "/outbox/recover", missing, token)
                expect(status, 200)
                expect(json.loads(conflict)["decision"], "CONFLICT")
                expect(send_sql("SELECT count(*) FROM nd_outbox WHERE operation_id=:'op';",
                                op=json.loads(missing)["operationId"]), "0")
                send_sql("""
                    WITH unrelated AS (
                        INSERT INTO nd_management_command(scope,actor,command_id,digest,outcome)
                        VALUES ('unrelated','fixture-operator','other',repeat('a',64),'APPLIED')
                        RETURNING receipt_id,outcome
                    )
                    INSERT INTO nd_management_audit(receipt_id,outcome) SELECT * FROM unrelated;
                """)
                expect(request(sender, "/outbox/drain", "60000", token)[0], 200)
                send_sql("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 second';")
            finally:
                resume.set()
            pending.result(timeout=8)
            mode = "normal"
            if late:
                expect(request(sender, "/outbox/freeze", "", token), (200, b"true"))
                verify_recovery(send_sql)
                migrate_recovery_history(stack, binary, token, send_uri, send_sql, sender,
                                         [(command, applied), (missing, conflict)],
                                         late=(peer.server_port, receipt["receiptId"]), activation_drift=activation_drift)
                # The extra proof lookup precedes the failed target commit. No background resend is allowed.
                expect(len(traces), 6 if activation_drift else 5)
                expect(len(set(traces)), 1)
                expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
                return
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
        expect(len(traces), 5 if manual_first else 8)
        expect(len(set(traces)), 1)
        expect(recv_sql("SELECT balance,applies FROM ledger;"), "7|1")
        if manual_first:
            verify_recovery(send_sql)
            migrate_recovery_history(stack, binary, token, send_uri, send_sql, sender,
                                     [(command, applied), (missing, conflict)])


def expiry_between_claim_and_send(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, ledger = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        _, submission = start(stack, binary, "outbox", uri, auth)
        sql("""
            CREATE FUNCTION hold_claim_through_expiry() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM pg_sleep(GREATEST(0, extract(epoch FROM to_timestamp(NEW.accept_until)-clock_timestamp())));
                RETURN NEW;
            END; $$;
            CREATE TRIGGER hold_claim_through_expiry AFTER UPDATE ON nd_outbox
                FOR EACH ROW WHEN (OLD.delivery_state = 'READY' AND NEW.delivery_state = 'LEASED')
                EXECUTE FUNCTION hold_claim_through_expiry();
        """)
        expires = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+6;"))
        body = json.dumps(dict(key="expiry-before-send", payload="7", deadline=expires, retentionDeadline=expires+3600))
        status, operation = request(submission, "/outbox/submit", body, auth)
        expect(status, 200)
        start(stack, binary, "outbox", uri, auth, receiver, outbox_drain=True)
        deadline = time.monotonic() + 12
        while True:
            row = sql("""
                SELECT delivery_state, attempts, receipt_id IS NULL, lease_token IS NULL,
                       lease_until IS NULL, COALESCE(last_outcome,'-')
                FROM nd_outbox WHERE operation_id=:'id';
            """, id=operation.decode())
            if row == "QUARANTINED|1|t|t|t|UNCONFIRMED":
                break
            if time.monotonic() >= deadline:
                raise AssertionError(f"claim crossing dispatch deadline was not settled: {row}")
            time.sleep(.025)
        expect(ledger("SELECT balance,applies FROM ledger;"), "0|0")
        print("DC-17 Outbox PASS: a claim crossing the send deadline clears its owned lease without confirming delivery")


def ack_waits_past_acceptance_deadline(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, ledger = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        sends = []
        proxy, committed, release = hold_receipt(stack, receiver, ledger, auth, envelopes=sends)
        stack.callback(release.set)
        _, sender = start(stack, binary, "outbox", uri, auth, proxy, outbox_drain=True, outbox_lookup_port=receiver)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+5;"))
        status, operation = request(sender, "/outbox/submit", json.dumps(
            dict(key="handoff-cutoff", payload="7", deadline=deadline, retentionDeadline=deadline+600)), auth)
        expect(status, 200)
        receipt = committed.result(timeout=8)
        with hold_outbox_row(sql, operation.decode()) as blocked:
            # Release close enough to the cutoff that the receiver's ACK reaches the local
            # settlement, but the row wait does not trip its independent two-second lock timeout.
            sql("SELECT pg_sleep_until(to_timestamp(accept_until)-interval '1200 milliseconds') FROM nd_outbox;")
            release.set()
            blocked(1)
            expect(sql("SELECT to_timestamp(accept_until)>clock_timestamp() FROM nd_outbox;"), "t")
            sql("SELECT pg_sleep_until(to_timestamp(accept_until)+interval '1 millisecond') FROM nd_outbox;")
        state_sql = "SELECT delivery_state,attempts,receipt_id,lease_token IS NULL,evidence_applied FROM nd_outbox;"
        wait_for(lambda: sql(state_sql), lambda state: state == "QUARANTINED|1||t|f",
                 "an expired ACK must not confirm the local delivery")
        proof = json.dumps(dict(operationId=operation.decode()))
        expect(request(sender, "/outbox/reconcile", proof, auth), (200, b"APPLIED"))
        expect(request(sender, "/outbox/reconcile", proof, auth), (200, b"ALREADY_APPLIED"))
        expect(sql(state_sql), f"HANDED_OFF|1|{receipt['receiptId']}|t|t")
        expect(len(sends), 1)
        expect(ledger("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-05/DC-17 EVENT cutoff PASS: expired ACK cannot settle; independent evidence confirms once without replay")


def expired_delivery_window(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, ledger = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        lock = threading.Lock()
        delayed, release = threading.Event(), threading.Event()
        original_wires = {}
        sent = []
        confirmed = {}
        wrong_proof = False

        class Peer(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.headers["Authorization"], "Bearer " + auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                event = json.loads(raw)
                payload = event["payload"]
                with lock:
                    expect(original_wires.setdefault(payload, raw), raw)
                    if self.path == "/outbox/receive":
                        sent.append(payload)
                if self.path == "/outbox/receive":
                    if payload != "13":
                        status, receipt = request(receiver, self.path, raw, auth)
                        expect(status, 200)
                        with lock:
                            expect(confirmed.setdefault(payload, receipt), receipt)
                    return  # Simulate loss before receiver (13) or loss of the committed ACK (7, 11).
                expect(self.path, "/outbox/lookup")
                status, reply = request(receiver, self.path, raw, auth)
                if status == 200 and payload == "11":
                    delayed.set()
                    expect(release.wait(8), True)
                    if wrong_proof:
                        bad = json.loads(reply)
                        bad["identity"]["requestDigest"] = "0" * 64
                        reply = json.dumps(bad).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        peer = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Peer))
        thread = threading.Thread(target=peer.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(peer.shutdown)
        stack.callback(release.set)

        def boot(send):
            return start(stack, binary, "outbox", uri, auth, peer.server_port if send else None,
                         outbox_drain=True, outbox_lookup_port=peer.server_port)

        def expire_count():
            return sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='QUARANTINED' AND receipt_id IS NULL;")

        _, submission = boot(False)
        expires = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+6;"))
        bodies = {p: json.dumps(dict(key=f"expiry-{p}", payload=p, deadline=expires, retentionDeadline=expires+3600))
                  for p in ("7", "11", "13")}
        ids = {}
        for payload, body in bodies.items():
            status, operation = request(submission, "/outbox/submit", body, auth)
            expect(status, 200)
            ids[payload] = operation.decode()

        def query(port, payload):
            return request(port, "/outbox/reconcile", json.dumps({"operationId": ids[payload]}), auth)

        expect(query(submission, "7"), (200, b"UNKNOWN"))
        expect(ledger("SELECT balance,applies FROM ledger;"), "0|0")
        expect(sent, [])
        original, _ = boot(True)
        deadline = time.monotonic() + 12
        while expire_count() != "3":
            if time.monotonic() >= deadline:
                raise AssertionError("three deliveries did not reach expiry without confirmation")
            time.sleep(.025)
        expect(ledger("SELECT balance,applies FROM ledger;"), "18|2")
        expect(sql("SELECT count(*) FROM nd_outbox WHERE attempts>0;"), "3")
        attempts = sql("SELECT operation_id,attempts FROM nd_outbox ORDER BY operation_id;")
        observed = len(sent)
        stop(original)
        _, restarted = boot(True)

        expect(query(restarted, "13"), (200, b"UNKNOWN"))
        expect(query(restarted, "7"), (200, b"APPLIED"))
        expect(query(restarted, "7"), (200, b"ALREADY_APPLIED"))
        expect(sql("SELECT receipt_id FROM nd_outbox WHERE operation_id=:'id';", id=ids["7"]),
               json.loads(confirmed["7"])["receiptId"])
        expect(request(restarted, "/outbox/submit", bodies["7"], auth), (200, ids["7"].encode()))
        expect(request(restarted, "/outbox/submit", bodies["13"].replace("expiry-13", "fresh-key"), auth),
               (409, b"ADMISSION_REJECTED"))
        attempt = int(sql("SELECT attempts FROM nd_outbox WHERE operation_id=:'id';", id=ids["13"]))
        status, audit = request(restarted, "/outbox/recover",
            json.dumps(dict(operationId=ids["13"], commandId="expired-no-retry", expectedAttempts=attempt)), auth)
        expect(status, 200)
        expect(json.loads(audit)["decision"], "CONFLICT")

        # Simulate a retention boundary while a management retry waits for its
        # row. Keep the transport cutoff open to isolate the retention check.
        retry_operation = ids["13"]
        sql("UPDATE nd_outbox SET accept_until=:'until',execute_until=:'until' WHERE operation_id=:'id';",
            until=expires+3600, id=retry_operation)
        command = json.dumps(dict(operationId=retry_operation, commandId="retention-on-lock", expectedAttempts=attempt))
        with ThreadPoolExecutor(1) as workers:
            with hold_outbox_row(sql, retry_operation) as blocked:
                pending = workers.submit(request, submission, "/outbox/recover", command, auth)
                blocked(1)
                sql("UPDATE nd_submission SET retention_until=floor(extract(epoch FROM clock_timestamp()))::bigint WHERE operation_id=:'id';",
                    id=retry_operation)
            decision = pending.result(timeout=8)
        expect(decision[0], 200)
        expect(json.loads(decision[1])["decision"], "CONFLICT")
        expect(request(submission, "/outbox/recover", command, auth), decision)
        expect(sql("SELECT delivery_state,replay_limit FROM nd_outbox WHERE operation_id=:'id';", id=retry_operation), "QUARANTINED|0")
        expect(sql("SELECT count(*) FROM nd_outbox_recovery_history WHERE command_id='retention-on-lock' AND outcome='CONFLICT';"), "1")
        sql("UPDATE nd_outbox SET accept_until=:'until',execute_until=:'until' WHERE operation_id=:'id';",
            until=expires, id=retry_operation)

        # Retention can end while the peer is returning an otherwise matching proof.
        with ThreadPoolExecutor(1) as workers:
            pending = workers.submit(query, restarted, "11")
            try:
                expect(delayed.wait(6), True)
                sql("UPDATE nd_submission SET retention_until=floor(extract(epoch FROM clock_timestamp()))::bigint WHERE operation_id=:'id';",
                    id=ids["11"])
            finally:
                release.set()
            expect(pending.result(timeout=8), (200, b"UNKNOWN"))

        # Now let an unmatching proof reach the write transaction while retention
        # is still valid. Its Outbox row lock must not authorize a stale snapshot.
        wrong_proof = True
        sql("UPDATE nd_submission SET retention_until=:'retain' WHERE operation_id=:'id';",
            retain=expires+3600, id=ids["11"])
        with ThreadPoolExecutor(1) as workers:
            with hold_outbox_row(sql, ids["11"]) as blocked:
                pending = workers.submit(query, restarted, "11")
                blocked(1)
                sql("UPDATE nd_submission SET retention_until=floor(extract(epoch FROM clock_timestamp()))::bigint WHERE operation_id=:'id';",
                    id=ids["11"])
            expect(pending.result(timeout=8), (200, b"UNKNOWN"))
        expect(sql("SELECT evidence_conflict IS NULL FROM nd_outbox WHERE operation_id=:'id';", id=ids["11"]), "t")
        expect(request(restarted, "/outbox/submit", bodies["11"], auth), (409, b"EXPIRED"))
        renewed = json.dumps(dict(json.loads(bodies["11"]), deadline=expires+300))
        expect(request(restarted, "/outbox/submit", renewed, auth), (409, b"CONFLICT"))
        expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='QUARANTINED' AND receipt_id IS NULL;"), "2")
        expect(sql("SELECT operation_id,attempts FROM nd_outbox ORDER BY operation_id;"), attempts)
        expect(len(sent), observed)
        expect(ledger("SELECT balance,applies FROM ledger;"), "18|2")
        print("DC-17 Outbox PASS: expired sends stay fenced, retained outcome reconciles, proof racing retention expiry is ignored")

        def compact(port):
            return request(port, "/outbox/compact", "1", auth)

        expect(compact(restarted), (200, b"0"))
        related = json.dumps(dict(operationId=ids["7"], commandId="compact-history", expectedAttempts=1))
        status, receipt = request(restarted, "/outbox/recover", related, auth)
        expect(status, 200)
        expect(json.loads(receipt)["decision"], "CONFLICT")
        advance_retention_clock(sql, 2)
        _, maintenance = boot(False)
        sql("UPDATE nd_outbox SET payload='damaged' WHERE operation_id=:'id';", id=ids["7"])
        expect(compact(maintenance), (200, b"0"))
        expect(sql("SELECT payload FROM nd_outbox WHERE operation_id=:'id';", id=ids["7"]), "damaged")
        sql("UPDATE nd_outbox SET payload='7' WHERE operation_id=:'id';", id=ids["7"])
        sql("""CREATE TABLE command_commit_gate(id int PRIMARY KEY);
               INSERT INTO command_commit_gate VALUES (1);
               CREATE FUNCTION witness_compaction() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN PERFORM 1 FROM command_commit_gate WHERE id=1 FOR UPDATE; RETURN NEW; END; $$;
               CREATE TRIGGER witness_compaction AFTER UPDATE OF payload ON nd_outbox
                 FOR EACH ROW EXECUTE FUNCTION witness_compaction();""")

        def detail():
            return sql("""SELECT o.payload,s.details_compacted,o.receipt_id,s.request_digest
                          FROM nd_submission s JOIN nd_outbox o USING(operation_id) WHERE s.operation_id=:'id';""", id=ids["7"])

        intact = detail()
        history_sql = """SELECT to_jsonb(h) FROM nd_outbox_recovery_history h ORDER BY receipt_id;"""
        history = sql(history_sql)
        # Pre-V077/V078: prove the deferred write ran, even though the transaction rolls back.
        sql("CREATE SEQUENCE fixture_history_writes;")
        for index, (table, change, key) in enumerate((
            ("nd_management_audit", "decided_at=decided_at+interval '1 second'", "compact-history"),
            ("nd_outbox_recovery_audit", "reason_code='CHANGED'", "compact-history"),
            ("nd_management_command", "actor='changed'", "expired-no-retry"),
        ), 1):
            sql(f"""
                CREATE FUNCTION change_history() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE {table} SET {change} WHERE receipt_id=(
                        SELECT receipt_id FROM nd_management_command WHERE command_id='{key}');
                    IF FOUND THEN PERFORM nextval('fixture_history_writes'); END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER change_history AFTER UPDATE OF payload ON nd_outbox
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_history();
            """)
            expect(compact(maintenance), (503, b"UNKNOWN"))
            expect(sql("SELECT last_value,is_called FROM fixture_history_writes;"), f"{index}|t")
            expect(detail(), intact)
            expect(sql(history_sql), history)
            sql("DROP TRIGGER change_history ON nd_outbox; DROP FUNCTION change_history();")
        sql("DROP SEQUENCE fixture_history_writes;")
        # A deferred side effect must not transfer a different submission's replay key.
        sql("""
            CREATE SEQUENCE fixture_identity_writes;
            CREATE FUNCTION change_identity() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_submission SET submission_key='changed' WHERE submission_key='expiry-13';
                IF FOUND THEN PERFORM nextval('fixture_identity_writes'); END IF;
                RETURN NEW;
            END $$;
            CREATE CONSTRAINT TRIGGER change_identity AFTER UPDATE OF payload ON nd_outbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_identity();
        """)
        expect(compact(maintenance), (503, b"UNKNOWN"))
        expect(sql("SELECT last_value,is_called FROM fixture_identity_writes;"), "1|t")
        expect(detail(), intact)
        expect(sql("SELECT operation_id FROM nd_submission WHERE submission_key='expiry-13';"), ids["13"])
        sql("DROP TRIGGER change_identity ON nd_outbox; DROP FUNCTION change_identity(); DROP SEQUENCE fixture_identity_writes;")
        sql("""
            CREATE FUNCTION skip_redaction() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RETURN NULL; END $$;
            CREATE TRIGGER skip_redaction BEFORE UPDATE OF payload ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION skip_redaction();
        """)
        expect(compact(maintenance), (503, b"UNKNOWN"))
        expect(detail(), intact)
        sql("DROP TRIGGER skip_redaction ON nd_outbox; DROP FUNCTION skip_redaction();")
        old, compactor = boot(False)
        with ThreadPoolExecutor(1) as workers:
            with hold_table(sql, "command_commit_gate") as blocked:
                pending = workers.submit(compact, compactor)
                blocked(1)
                expect(detail(), intact)
                expect(compact(maintenance), (200, b"0"))
                expect(detail(), intact)
                old.kill()
                old.wait(timeout=5)
                try:
                    pending.result(timeout=5)
                except (ConnectionResetError, http.client.RemoteDisconnected):
                    pass
                else:
                    raise AssertionError("killed compactor returned a response")
        expect(detail(), intact)
        sql("""CREATE SEQUENCE fixture_compaction_attempts;
               CREATE FUNCTION fail_first_compaction() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN
                   IF nextval('fixture_compaction_attempts')=1 THEN RAISE EXCEPTION 'fixture storage failure'; END IF;
                   RETURN NEW;
               END; $$;
               CREATE TRIGGER fail_first_compaction AFTER UPDATE OF payload ON nd_outbox
                   FOR EACH ROW EXECUTE FUNCTION fail_first_compaction();""")
        redacted = "|t|" + intact.split("|", 2)[2]
        sweeper, _ = start(stack, binary, "outbox", uri, auth, outbox_retention_millis=100,
                           outbox_retention_observer_failure=True)
        deadline = time.monotonic() + 8
        while detail() != redacted:
            if sweeper.poll() is not None or time.monotonic() >= deadline:
                raise AssertionError("background compaction did not recover after a failed write")
            time.sleep(.02)
        expect(sql("SELECT last_value FROM fixture_compaction_attempts;"), "2")
        expect(sweeper.poll(), None)
        expect(compact(maintenance), (200, b"0"))
        expect(detail(), redacted)
        expect(sql(history_sql), history)
        expect(request(restarted, "/outbox/recover", related, auth), (200, receipt))
        expect(sql("SELECT payload FROM nd_outbox WHERE delivery_state='QUARANTINED' ORDER BY payload;"), "11\n13")

        # Simulate a stale time-based expiry observation: the persisted marker still prevents disclosure/replay.
        sql('ALTER DATABASE :"DBNAME" RESET search_path;')
        # Temporarily undo the earlier expiry injection to check replay, then
        # migrate both original expired records with their exact timestamps.
        expiry = sql("SELECT retention_until FROM nd_submission WHERE operation_id=:'id';", id=retry_operation)
        def retention(value):
            sql("UPDATE nd_submission SET retention_until=:'retain' WHERE operation_id=:'id';",
                retain=value, id=retry_operation)
        retention(expires+3600)
        try:
            _, recovered = boot(False)
            expect(request(recovered, "/outbox/submit", bodies["13"], auth), (200, ids["13"].encode()))
            expect(ledger("SELECT balance,applies FROM ledger;"), "18|2")
        finally:
            retention(expiry)
        expect(request(restarted, "/outbox/submit", bodies["7"], auth), (409, b"EXPIRED"))
        expect(query(restarted, "7"), (200, b"UNKNOWN"))
        status, view = request(restarted, "/outbox/status", json.dumps({"operationId": ids["7"]}), auth)
        expect(status, 200)
        result = json.loads(view)
        expect(result.pop("type").rsplit(".", 1)[-1].lower(), "expired")
        expect(result, {})
        expect(request(restarted, "/outbox/drain", "60000", auth)[0], 200)
        sql("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 second';")
        expect(request(restarted, "/outbox/freeze", "", auth), (200, b"true"))
        expect(compact(restarted), (503, b"UNKNOWN"))
        status, manifest = request(restarted, "/outbox/manifest", "", auth)
        expect(status, 200)
        status, raw = request(restarted, "/outbox/export", '{"limit":16}', auth)
        expect(status, 200)
        page = json.loads(raw)
        records = json.loads(page["rows"])
        protected = next(row for row in records if row.get("submission", {}).get("operation_id") == ids["7"])
        expect(protected["submission"]["details_compacted"], True)
        expect(protected["message"]["payload"], "")

        target_uri, target_sql = stack.enter_context(database("outbox_migration"))
        source_resource, source_epoch = sql("SELECT resource_id,generation FROM nd_outbox_writer;").split("|")
        plan = dict(migration="compact-copy", sourceResource=source_resource, sourceEpoch=int(source_epoch),
                    targetResource="compact-target", targetEpoch=int(source_epoch)+1, targetIncarnation=str(uuid.uuid4()),
                    sourceSnapshotDigest=manifest.decode(), outboxManaged=True)
        plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        target_sql("""UPDATE nd_outbox_writer SET resource_id=:'targetResource',generation=:'targetEpoch',writable=false;
                      INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                      VALUES (:'targetResource',:'migration',:'planDigest','controller',clock_timestamp()+interval '1 hour','FROZEN');
                      INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                          target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                      VALUES (:'targetResource',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                              :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true);""", **plan)
        _, target = start(stack, binary, "migration", target_uri, auth, cutover={"RESOURCE": plan["targetResource"]})
        status, _ = request(target, "/migration/cutover/copy-outbox", json.dumps(dict(plan=plan, token="controller",
            id="only-page", expectedVersion=0, cursor=0, nextCursor=len(records), page=page)), auth)
        expect(status, 200)
        expect(target_sql("""SELECT o.payload,s.details_compacted,o.receipt_id,s.request_digest
                             FROM nd_submission s JOIN nd_outbox o USING(operation_id) WHERE s.operation_id=:'id';""", id=ids["7"]), redacted)
        expect(target_sql("SELECT count(*) FROM nd_submission WHERE details_compacted;"), "1")
        historical = """SELECT o.operation_id,o.delivery_state,o.attempts,s.request_digest,
                                o.accept_until,o.execute_until,s.retention_until
                         FROM nd_outbox o JOIN nd_submission s USING(operation_id)
                         WHERE delivery_state='QUARANTINED' AND lease_token IS NULL AND lease_until IS NULL
                           AND greatest(accept_until,execute_until,retention_until)<=extract(epoch FROM statement_timestamp())
                         ORDER BY o.operation_id;"""
        original_history = sql(historical)
        expect(len(original_history.splitlines()), 2)
        expect(target_sql(historical), original_history)
        print("DC-12/DC-28/DC-35 Outbox retention PASS: failed background write retried once, crash-safe redaction, permanent expiry and migrated marker")


def retention_fairness(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, ledger = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        sender, port = start(stack, binary, "outbox", uri, auth, receiver)
        expires = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        for index in range(7):
            body = json.dumps(dict(key=f"retention-{index}", payload="7", deadline=expires, retentionDeadline=expires+600))
            expect(request(port, "/outbox/submit", body, auth)[0], 200)
        wait_for(lambda: sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='HANDED_OFF' AND receipt_id IS NOT NULL;"),
                 lambda count: count == "7", "all retention fixtures have real handoff receipts")
        stop(sender)
        expect(ledger("SELECT balance,applies FROM ledger;"), "49|7")
        # Tie the deadlines and rank the actual UUIDs, not the submission order.
        # Sequence calls survive failed batches; the redaction log must not.
        sql("""
            CREATE TABLE retention_original AS
                SELECT row_number() OVER (ORDER BY s.retention_until,s.operation_id) AS pos,
                       s.operation_id,to_jsonb(s) AS submission,to_jsonb(o) AS envelope
                FROM nd_submission s JOIN nd_outbox o USING(operation_id);
            CREATE TABLE retention_log(operation_id uuid);
            CREATE SEQUENCE retention_first;
            CREATE SEQUENCE retention_second;
            CREATE SEQUENCE retention_skip;
            CREATE FUNCTION block_retention() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE n bigint;
            BEGIN
                SELECT pos INTO STRICT n FROM retention_original WHERE operation_id=OLD.operation_id;
                IF n<=3 THEN
                    INSERT INTO retention_log VALUES (OLD.operation_id);
                    IF n=3 THEN
                        PERFORM nextval('retention_skip');
                        RETURN NULL;
                    END IF;
                    PERFORM nextval(CASE WHEN n=1 THEN 'retention_first' ELSE 'retention_second' END::regclass);
                    RAISE EXCEPTION 'persistent retention fault %',n;
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER block_retention BEFORE UPDATE OF payload ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION block_retention();
            CREATE FUNCTION log_retention() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO retention_log VALUES (OLD.operation_id);
                RETURN NULL;
            END $$;
            CREATE TRIGGER log_retention AFTER UPDATE OF payload ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION log_retention();
        """)
        expect(sql("SELECT count(*),count(DISTINCT retention_until) FROM nd_submission;"), "7|1")
        advance_retention_clock(sql, 2)
        with patch.dict("os.environ", {"DC03_OUTBOX_RETENTION_LIMIT": "7"}):
            worker, _ = start(stack, binary, "outbox", uri, auth, outbox_retention_millis=100)

        def progress():
            return sql("""
                SELECT a.is_called,b.is_called,c.is_called,
                       (SELECT count(*) FROM nd_submission WHERE details_compacted)
                FROM retention_first a,retention_second b,retention_skip c;
            """)

        def verify(blocked):
            # Compare complete records, including the original keys, digests and receipts.
            expect(sql("""
                SELECT count(*) FROM retention_original r JOIN nd_submission s USING(operation_id)
                    JOIN nd_outbox o USING(operation_id)
                WHERE to_jsonb(s)=CASE WHEN r.pos<=:blocked THEN r.submission
                          ELSE r.submission || '{"details_compacted":true}'::jsonb END
                  AND to_jsonb(o)=CASE WHEN r.pos<=:blocked THEN r.envelope
                          ELSE r.envelope || '{"payload":""}'::jsonb END
                  AND (SELECT count(*) FROM retention_log l WHERE l.operation_id=r.operation_id)
                      =CASE WHEN r.pos<=:blocked THEN 0 ELSE 1 END;
            """, blocked=blocked), "7")
            expect(sql("SELECT count(*) FROM retention_log;"), str(7 - blocked))
            expect(ledger("SELECT balance,applies FROM ledger;"), "49|7")
            expect(worker.poll(), None)

        wait_for(progress, lambda value: value == "t|t|t|4", "healthy retention rows past three persistent faults")
        verify(3)
        sql("DROP TRIGGER block_retention ON nd_outbox;")
        wait_for(progress, lambda value: value == "t|t|t|7", "same retention worker revisits repaired rows")
        verify(0)
        print("Outbox retention PASS: two errors and one skipped update isolated; all seven compacted once")


def independent_recovery_capacity(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox_migration"))
        protect_commands(sql)
        token = secrets.token_hex(32)
        binding = ("recovery-source", 1)
        sql("UPDATE nd_outbox_writer SET resource_id='recovery-source';")
        first, a = start(stack, binary, "outbox", uri, token, outbox_drain=True, outbox_binding=binding)
        second, b = start(stack, binary, "outbox", uri, token, outbox_drain=True, outbox_binding=binding)
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+600;"))
        status, operation = request(a, "/outbox/submit", json.dumps(
            dict(key="original", payload="7", deadline=deadline)), token)
        expect(status, 200)
        sql("""
            UPDATE nd_outbox SET delivery_state='QUARANTINED',attempts=1;
            INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
            SELECT namespace,tenant,caller_scope,'seed-'||n,request_digest,retention_until
            FROM nd_submission CROSS JOIN generate_series(1,4095) n;
            INSERT INTO nd_outbox(namespace,tenant,caller_scope,operation_id,destination,target_id,
                subscription_version,operation_type,schema_version,kind,reply_mode,payload,accept_until,execute_until)
            SELECT s.namespace,s.tenant,s.caller_scope,s.operation_id,o.destination,o.target_id,
                o.subscription_version,o.operation_type,o.schema_version,o.kind,o.reply_mode,o.payload,o.accept_until,o.execute_until
            FROM nd_submission s CROSS JOIN nd_outbox o WHERE s.submission_key<>'original';
            WITH seeded AS (
                INSERT INTO nd_management_command(scope,actor,command_id,digest,outcome)
                SELECT 'outbox-recovery-v1','fixture-operator','seed-'||n,:'digest','CONFLICT'
                FROM generate_series(1,4095) n RETURNING receipt_id
            ), audited AS (
                INSERT INTO nd_management_audit(receipt_id,outcome) SELECT receipt_id,'CONFLICT' FROM seeded
            )
            INSERT INTO nd_outbox_recovery_audit(receipt_id,namespace,tenant,caller_scope,operation_id,expected_attempts,reason_code)
            SELECT receipt_id,'dc03','local','orders',:'id',1,'OPERATOR_RETRY' FROM seeded;
        """, id=operation.decode(), digest=hashlib.sha256(json.dumps(
            ["dc03", "local", "orders", operation.decode(), "1", "OPERATOR_RETRY"],
            separators=(",", ":")).encode()).hexdigest())
        expect(request(a, "/outbox/submit", json.dumps(dict(key="overflow", payload="7", deadline=deadline)),
                       token), (409, b"ADMISSION_REJECTED"))

        commands = [json.dumps(dict(commandId=key, operationId=operation.decode(), expectedAttempts=1))
                    for key in ("last-a", "last-b")]
        with ThreadPoolExecutor(max_workers=2) as pool:
            barrier = threading.Barrier(2, timeout=5)

            def compete(port, body):
                barrier.wait()
                return request(port, "/outbox/recover", body, token)

            tasks = [pool.submit(compete, port, body) for port, body in zip((a, b), commands)]
            outcomes = [task.result() for task in tasks]
        expect(sorted(status for status, _ in outcomes), [200, 409])
        winner = next(index for index, result in enumerate(outcomes) if result[0] == 200)
        expect(json.loads(outcomes[winner][1])["decision"], "APPLIED")
        expect(outcomes[1 - winner], (409, b"ADMISSION_REJECTED"))
        expect(sql("SELECT count(*) FROM nd_outbox_recovery_history;"), "4096")
        expect(sql("SELECT count(*) FROM nd_management_command WHERE command_id LIKE 'last-%';"), "1")
        expect(sql("SELECT delivery_state,replay_limit FROM nd_outbox WHERE operation_id=:'id';",
                   id=operation.decode()), "READY|2")
        stop(first)
        stop(second)
        _, reopened = start(stack, binary, "outbox", uri, token, outbox_drain=True, outbox_binding=binding)
        for route in ("recover", "recover-status"):
            expect(request(reopened, f"/outbox/{route}", commands[winner], token), outcomes[winner])
        expect(request(reopened, "/outbox/recover", commands[1 - winner], token), (409, b"ADMISSION_REJECTED"))
        expect(request(reopened, "/outbox/drain", "1000", token)[0], 200)
        expect(request(reopened, "/outbox/freeze", "", token), (200, b"true"))
        status, digest = request(reopened, "/outbox/manifest", "", token)
        expect(status, 200)
        expect(len(bytes.fromhex(digest.decode())), 32)
        expect(sql("SELECT (SELECT count(*) FROM nd_outbox),(SELECT count(*) FROM nd_outbox_recovery_history);"),
               "4096|4096")
        print("DC-18/DC-39 Outbox capacity PASS: independent last recovery slot, original receipt survives restart, full snapshot verifies")
        migrate_recovery_history(stack, binary, token, uri, sql, reopened,
                                 [(commands[winner], outcomes[winner][1])], saturated=True)


def run(binary):
    expiry_between_claim_and_send(binary)
    ack_waits_past_acceptance_deadline(binary)
    run_case(binary, manual_first=True)
    run_case(binary, manual_first=True, late=True)
    run_case(binary, manual_first=True, late=True, activation_drift=True)
    run_case(binary, manual_first=False)
    expired_delivery_window(binary)
    retention_fairness(binary)
    independent_recovery_capacity(binary)
    print("Outbox audit PASS: both recovery/evidence orders, one effect, and original recovery receipts after cutover")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

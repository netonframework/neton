"""Copy a frozen PostgreSQL Outbox in pages, then resume at the sole writable target."""

import argparse
import hashlib
import json
import re
import secrets
import socket
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_outbox_row, request, start, stop
from durable_inbox_migration import verify_restored_control_proofs
from durable_outbox_drain import hold_receipt, wait_for


def read_across_activation_change(sql, read):
    """Replace the proven receipt after peer resolution but before writer admission."""
    original = sql("SELECT receipt_id FROM nd_migration_activation;")
    replacement = str(uuid.uuid4())
    with ThreadPoolExecutor(max_workers=1) as pool:
        sql("ALTER TABLE nd_migration_activation DISABLE TRIGGER nd_migration_keep_activation;")
        try:
            with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM nd_outbox_writer FOR UPDATE;",
                                    "target activation read") as waiting:
                pending = pool.submit(read)
                waiting(1)
                expect(sql("UPDATE nd_migration_activation SET receipt_id=:'id' RETURNING receipt_id;",
                           id=replacement), replacement)
            return pending.result(timeout=6)
        finally:
            sql("UPDATE nd_migration_activation SET receipt_id=:'id'; "
                "ALTER TABLE nd_migration_activation ENABLE TRIGGER nd_migration_keep_activation;", id=original)
            expect(sql("SELECT receipt_id FROM nd_migration_activation;"), original)


def reject_activation_drift(sql, table, submit, *, update=False):
    """Prove the standalone writer rechecks the exact activation after deferred effects."""
    original = sql("SELECT receipt_id FROM nd_migration_activation;")
    event = "UPDATE" if update else "INSERT"
    sql(f"""
        CREATE SEQUENCE fixture_activation_changed;
        CREATE FUNCTION fixture_replace_activation() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            UPDATE nd_migration_activation SET receipt_id=gen_random_uuid();
            IF FOUND THEN PERFORM nextval('fixture_activation_changed'); END IF;
            RETURN NULL;
        END $$;
        ALTER TABLE nd_migration_activation DISABLE TRIGGER nd_migration_keep_activation;
        CREATE CONSTRAINT TRIGGER fixture_change_activation AFTER {event} ON {table}
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_replace_activation();
    """)
    try:
        expect(submit(), (503, b"UNKNOWN"))
        expect(sql("SELECT is_called FROM fixture_activation_changed;"), "t")
        expect(sql("SELECT receipt_id FROM nd_migration_activation;"), original)
    finally:
        sql(f"""
            DROP TRIGGER fixture_change_activation ON {table};
            ALTER TABLE nd_migration_activation ENABLE TRIGGER nd_migration_keep_activation;
            DROP FUNCTION fixture_replace_activation();
            DROP SEQUENCE fixture_activation_changed;
        """)


def snapshot(sql):
    return sql("""
        SELECT s.submission_key,s.operation_id,o.message_id,s.request_digest,s.retention_until,
               o.payload,o.delivery_state,o.attempts,coalesce(o.last_outcome,'-'),coalesce(o.receipt_id,'-'),
               o.lease_token IS NULL AND o.lease_until IS NULL
        FROM nd_submission s JOIN nd_outbox o USING (operation_id) ORDER BY s.submission_key;
    """)


def run(binary, *, slots=False):
    with ExitStack() as stack:
        source, source_sql = stack.enter_context(database("outbox_migration"))
        target, target_sql = stack.enter_context(database("outbox_migration"))
        receiver_uri, receiver_sql = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        controller = "controller"
        source_binding = ("outbox-origin", 7)
        target_binding = ("outbox-destination", 8)

        for sql, binding, writable in ((source_sql, source_binding, "true"), (target_sql, target_binding, "false")):
            if slots:
                sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
            sql("""
                UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',writable=:'writable',dispatch_limit=1;
            """, resource=binding[0], epoch=binding[1], writable=writable)

        def outbox(port, op, body=""):
            return request(port, f"/outbox/{op}", body, auth)

        def launch_outbox(uri, binding, relay):
            return start(stack, binary, "outbox", uri, auth, relay, outbox_drain=True,
                         outbox_binding=binding, trace={"PROPAGATE": "1"})

        def launch_migration(uri, binding, peer=None, authority_plan=None):
            config = {"RESOURCE": binding[0]}
            if peer is not None:
                config["PEER"] = f"http://127.0.0.1:{peer}"
            if authority_plan is not None:
                config.update(AUTHORITY_PLAN=json.dumps(authority_plan), AUTHORITY_VERSION="2")
            return start(stack, binary, "migration", uri, auth, cutover=config)

        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        original_trace = Queue()
        proxy, committed, release = hold_receipt(stack, receiver, receiver_sql, auth,
                                                  observe=lambda wire, header: original_trace.put((wire, header)))
        _, producer = launch_outbox(source, source_binding, None)
        expiry = int(source_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))

        def input_for(key, payload):
            return json.dumps(dict(key=key, payload=payload, deadline=expiry))

        def submit_authority(port, body):
            return outbox(port, "authority-submit", body)

        def find_authority(port, key):
            return outbox(port, "authority-find", json.dumps(dict(key=key)))

        @contextmanager
        def send_without_reading(port, path, payload):
            with socket.create_connection(("127.0.0.1", port), timeout=10) as conn:
                head = (f"POST {path} HTTP/1.1\r\nHost: localhost\r\n"
                        f"Authorization: Bearer {auth}\r\nContent-Type: application/json\r\n"
                        f"Content-Length: {len(payload)}\r\nConnection: close\r\n\r\n").encode()
                conn.sendall(head + payload)
                yield

        original = input_for("ambiguous", "7")
        pending = input_for("pending", "11")
        status, original_op = outbox(producer, "submit", original)
        expect(status, 200)
        source_sql("""
            UPDATE nd_outbox SET delivery_trace_id=repeat('a',32),delivery_parent_span_id=repeat('b',16)
            WHERE operation_id=:'id';
        """, id=original_op.decode())
        _, sender = launch_outbox(source, source_binding, proxy)
        stack.callback(release.set)
        proof = committed.result(timeout=15)
        source_wire, source_header = original_trace.get(timeout=5)

        def span(header):
            match = re.fullmatch(r"00-([0-9a-f]{32})-([0-9a-f]{16})-00", header or "")
            assert match is not None, header
            expect(match[1], "a" * 32)
            assert match[2] not in {"0" * 16, "b" * 16}
            return match[2]

        source_span = span(source_header)
        expect(proof["identity"]["invocationId"], original_op.decode())
        original_message = proof["identity"]["messageId"]
        status, pending_op = outbox(sender, "submit", pending)
        expect(status, 200)
        expect(outbox(sender, "manifest"), (503, b"UNKNOWN"))
        expect(outbox(sender, "export", '{"limit":1}'), (503, b"UNKNOWN"))
        expect(outbox(sender, "drain", "60000")[0], 200)
        source_sql("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 millisecond';")
        # A blocked attempt must not revoke only part of the source or extend drain.
        def source_state():
            return source_sql("""
                SELECT to_jsonb(w), (SELECT jsonb_agg(o ORDER BY operation_id) FROM nd_outbox o)
                FROM nd_outbox_writer w;
            """)

        before_freeze = source_state()
        with ThreadPoolExecutor(max_workers=1) as pool, hold_outbox_row(source_sql, original_op.decode()) as blocked:
            attempt = pool.submit(outbox, sender, "freeze")
            blocked(1)
            # A PostgreSQL row-lock timeout reaches the fixture HTTP error handler.
            expect(attempt.result(timeout=6)[0], 500)
        expect(source_state(), before_freeze)
        expect(outbox(sender, "freeze"), (200, b"true"))
        release.set()
        expect(outbox(sender, "await-relay"), (200, proof["receiptId"].encode()))
        frozen = snapshot(source_sql)
        expect([row.split("|")[6:] for row in frozen.splitlines()],
               [["RETRY_WAIT", "1", "UNCONFIRMED", "-", "t"], ["READY", "0", "-", "-", "t"]])
        expect(request(sender, "/outbox/manifest", ""), (401, b"unauthorized"))
        expect(request(sender, "/outbox/export", '{"limit":1}'), (401, b"unauthorized"))
        status, source_digest = outbox(sender, "manifest")
        expect(status, 200)
        digest = source_digest.decode()
        # Equal totals hide one orphan key and one operation represented twice.
        source_sql("""
            CREATE TABLE saved_pending AS SELECT * FROM nd_outbox WHERE operation_id=:'pending';
            DELETE FROM nd_outbox WHERE operation_id=:'pending';
            INSERT INTO nd_result_plan(operation_id,namespace,tenant,caller_scope,invocation_id)
                SELECT operation_id,namespace,tenant,caller_scope,'duplicate' FROM nd_outbox;
            INSERT INTO nd_result_target(operation_id,target_id,message_id,request_digest,accept_until)
                SELECT operation_id,'ledger','duplicate',repeat('a',64),accept_until FROM nd_outbox;
        """, pending=pending_op.decode())
        expect(outbox(sender, "manifest"), (409, b"CONFLICT"))
        source_sql("""
            DELETE FROM nd_result_target;
            DELETE FROM nd_result_plan;
            INSERT INTO nd_outbox SELECT * FROM saved_pending;
            DROP TABLE saved_pending;
        """)
        expect(outbox(sender, "manifest"), (200, source_digest))

        def export(after=None):
            return outbox(sender, "export", json.dumps(dict(after=after, limit=1)))

        status, first_wire = export()
        expect(status, 200)
        first = json.loads(first_wire)
        status, second_wire = export(first["last"])
        expect(status, 200)
        second = json.loads(second_wire)
        expect(first.get("after"), None)
        expect(second["after"], first["last"])
        for page in (first, second):
            rows = json.loads(page["rows"])
            expect(len(rows), 1)
            expect(rows[0]["message"]["message_id"], page["last"])
        expect(export(second["last"]), (404, b"NOT_FOUND"))
        expect(export(), (200, first_wire))
        expect(outbox(sender, "manifest"), (200, source_digest))

        plan = dict(migration="outbox-copy", sourceResource=source_binding[0],
                    sourceEpoch=source_binding[1], targetResource=target_binding[0], targetEpoch=target_binding[1],
                    targetIncarnation=str(uuid.uuid4()), sourceSnapshotDigest=digest, outboxManaged=True)
        plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()

        for sql, binding in ((source_sql, source_binding), (target_sql, target_binding)):
            sql("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:'local',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                    :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true);
            """, local=binding[0], token=controller, **plan)

        def control_body(version, token=controller):
            return json.dumps(dict(plan=plan, token=token, version=version, digest=digest)).encode()

        def cutover(port, op, version=0, token=controller):
            return request(port, f"/migration/cutover/{op}", control_body(version, token), auth)

        def verify(port, version):
            expect(cutover(port, "verify", version), (200, b"VERIFIED"))

        def batch_body(index, page):
            return json.dumps(dict(plan=plan, token=controller, id=f"page-{index + 1}",
                                   expectedVersion=index, cursor=index, nextCursor=index + 1, page=page)).encode()

        copy_path = "/migration/cutover/copy-outbox"
        _, reservation = launch_migration(target, target_binding)
        origin_worker, origin = launch_migration(source, source_binding, reservation)
        import_worker, importer = launch_migration(target, target_binding, origin, plan)
        authority_path = "/outbox/authority-status/" + original_op.decode()
        expect(request(importer, authority_path, "")[0], 401)
        expect(request(importer, authority_path, "", auth)[0], 503)
        expect(request(importer, "/outbox/authority-submit", original), (401, b"unauthorized"))
        expect(request(importer, "/outbox/authority-find", '{"key":"ambiguous"}'), (401, b"unauthorized"))
        expect(submit_authority(importer, input_for("before-retirement", "99")), (503, b"UNKNOWN"))
        expect(find_authority(importer, "ambiguous"), (503, b"UNKNOWN"))
        first_batch = batch_body(0, first)
        expect(request(importer, copy_path, first_batch), (401, b"unauthorized"))
        expect(request(importer, copy_path, batch_body(0, dict(first, rows=first["rows"] + " ")), auth),
               (409, b"CONFLICT"))
        expect(request(importer, copy_path, batch_body(1, second), auth), (409, b"CONFLICT"))
        expect(target_sql("SELECT count(*) FROM nd_outbox;"), "0")
        target_sql("""
            CREATE SEQUENCE page_witness;
            CREATE FUNCTION change_checkpoint_page() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET attempts=attempts+1;
                IF FOUND THEN PERFORM nextval('page_witness'); END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER change_checkpoint_page AFTER UPDATE OF cursor_pos ON nd_migration_control
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_checkpoint_page();
        """)
        controls = "SELECT to_jsonb(c) FROM nd_migration_control c ORDER BY resource_id,migration_id;"
        before_copy = target_sql(controls)
        expect(request(importer, copy_path, first_batch, auth), (409, b"CONFLICT"))
        expect(target_sql(controls), before_copy)
        expect(target_sql("SELECT last_value,is_called FROM page_witness;"), "1|t")
        expect(target_sql("""SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch),
                            (SELECT count(*) FROM nd_outbox),(SELECT count(*) FROM nd_submission)
                            FROM nd_migration_control WHERE resource_id=:'resource' AND migration_id=:'migration';""",
                          resource=target_binding[0], migration=plan["migration"]), "0|0|0|0|0")
        target_sql("DROP TRIGGER change_checkpoint_page ON nd_migration_control;")
        status, first_receipt = request(importer, copy_path, first_batch, auth)
        expect(status, 200)
        expect(target_sql("SELECT count(*) FROM nd_outbox;"), "1")
        expect(json.loads(first_receipt)["manifestVersion"], 1)

        # Recover the committed checkpoint from a fresh process before copying the next page.
        import_worker.kill()
        import_worker.wait(timeout=5)
        import_worker, importer = launch_migration(target, target_binding, origin, plan)
        expect(request(importer, copy_path, first_batch, auth), (200, first_receipt))
        status, second_receipt = request(importer, copy_path, batch_body(1, second), auth)
        expect(status, 200)
        expect(json.loads(second_receipt)["manifestVersion"], 2)
        expect(snapshot(target_sql), frozen)
        expect(target_sql("""
            SELECT delivery_trace_id,delivery_parent_span_id FROM nd_outbox WHERE operation_id=:'id';
        """, id=original_op.decode()), "a" * 32 + "|" + "b" * 16)

        # Observe a real target dispatcher transaction after the copied rows are visible.
        target_trace = Queue()

        class TargetRelay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/outbox/receive")
                expect(self.headers.get("Authorization"), "Bearer " + auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                target_trace.put((raw, self.headers.get("traceparent")))
                status, reply = request(receiver, self.path, raw, auth)
                self.send_response(status)
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        target_proxy = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), TargetRelay))
        serving = threading.Thread(target=target_proxy.serve_forever, daemon=True)
        serving.start()
        stack.callback(serving.join, 5)
        stack.callback(target_proxy.shutdown)
        _, destination = launch_outbox(target, target_binding, target_proxy.server_port)
        expect(outbox(destination, "await-poll"), (200, b"POLLED"))
        expect(outbox(destination, "submit", original), (503, b"UNKNOWN"))
        expect(snapshot(target_sql), frozen)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
        verify(importer, 2)
        expect(cutover(importer, "activate-outbox", 2), (409, b"CONFLICT"))
        verify(origin, 0)
        expect(cutover(origin, "retire"), (409, b"CONFLICT"))
        expect(request(origin, "/migration/cutover/retire-outbox", control_body(0)), (401, b"unauthorized"))
        status, retirement = cutover(origin, "retire-outbox")
        expect(status, 200)
        retirement = json.loads(retirement)
        expect(retirement["plan"], plan)
        expect(retirement["outboxManifest"], digest)
        expect(cutover(importer, "activate", 2), (409, b"CONFLICT"))
        expect(request(importer, "/migration/cutover/activate-outbox", control_body(2)), (401, b"unauthorized"))
        expect(submit_authority(importer, input_for("before-activation", "99")), (503, b"UNKNOWN"))
        expect(find_authority(importer, "ambiguous"), (503, b"UNKNOWN"))

        expect(target_sql("SELECT writable FROM nd_outbox_writer;"), "f")
        expect(snapshot(target_sql), frozen)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")

        # Do not read the activation response. Recover by receipt after both control processes stop.
        with send_without_reading(importer, "/migration/cutover/activate-outbox", control_body(2)):
            receipt_id = wait_for(lambda: target_sql("""
                SELECT a.receipt_id FROM nd_migration_activation a
                JOIN nd_migration_control c USING (resource_id,migration_id)
                JOIN nd_outbox_writer w ON w.resource_id=c.resource_id
                WHERE c.phase='ACTIVATED' AND w.writable;
            """), bool, "target activation and writer opening did not commit")
            import_worker.kill()
            import_worker.wait(timeout=5)
        import_worker, importer = launch_migration(target, target_binding, origin, plan)
        status, view = request(importer, authority_path, "", auth)
        expect(status, 200)
        expect(json.loads(view)["view"]["writer"], {"resourceId": target_binding[0], "generation": target_binding[1]})
        expect(json.loads(view)["view"]["operationId"], original_op.decode())
        missing = "/outbox/authority-status/00000000-0000-0000-0000-000000000001"
        status, absent = request(importer, missing, "", auth)
        expect(status, 200)
        expect(json.loads(absent)["type"].endswith("NotFound"), True)
        for path in (authority_path, missing):
            code, body = read_across_activation_change(target_sql, lambda: request(importer, path, "", auth))
            expect(code, 503)
            expect(json.loads(body)["type"].endswith("Unknown"), True)
        for key in ("ambiguous", "new-after-cutover"):
            expect(read_across_activation_change(target_sql, lambda: find_authority(importer, key)), (503, b"UNKNOWN"))
        expect(find_authority(importer, "ambiguous"), (200, original_op))
        expect(find_authority(importer, "pending"), (200, pending_op))
        target_sql("UPDATE nd_outbox SET payload='substituted' WHERE operation_id=:'id';", id=original_op.decode())
        expect(find_authority(importer, "ambiguous"), (503, b"UNKNOWN"))
        expect(submit_authority(importer, original), (503, b"UNKNOWN"))
        target_sql("UPDATE nd_outbox SET payload='7' WHERE operation_id=:'id';", id=original_op.decode())
        expect(find_authority(importer, "ambiguous"), (200, original_op))
        expect(submit_authority(importer, original), (200, original_op))
        expect(submit_authority(importer, input_for("ambiguous", "99")), (409, b"CONFLICT"))
        expect(find_authority(importer, "new-after-cutover"), (404, b"NOT_FOUND"))
        reject_activation_drift(target_sql, "nd_outbox",
                                lambda: submit_authority(importer, input_for("new-after-cutover", "13")))
        expect(find_authority(importer, "new-after-cutover"), (404, b"NOT_FOUND"))

        # Withhold the HTTP response from the caller and witness the target commit from PostgreSQL.
        # Recover after a process restart using only the original submission key, without resubmission.
        with send_without_reading(importer, "/outbox/authority-submit", input_for("new-after-cutover", "13").encode()):
            new_op = wait_for(lambda: target_sql("""
                SELECT s.operation_id FROM nd_submission s JOIN nd_outbox o USING (operation_id)
                WHERE s.submission_key='new-after-cutover' AND o.payload='13';
            """), bool, "new authoritative submission did not commit")
            import_worker.kill()
            import_worker.wait(timeout=5)
        _, importer = launch_migration(target, target_binding, origin, plan)
        expect(find_authority(importer, "new-after-cutover"), (200, new_op.encode()))
        code, settled = request(importer, authority_path, "wait", auth)
        expect(code, 200)
        expect(json.loads(settled)["view"]["deliveryState"], "HANDED_OFF")

        stop(origin_worker)
        expect(request(importer, authority_path, "", auth)[0], 503)
        code, hidden = request(importer, authority_path, "wait", auth)
        expect(code, 503)
        expect(set(json.loads(hidden)), {"type"})
        expect(find_authority(importer, "new-after-cutover"), (503, b"UNKNOWN"))
        expect(find_authority(importer, "source-offline"), (503, b"UNKNOWN"))
        expect(submit_authority(importer, input_for("source-offline", "99")), (503, b"UNKNOWN"))
        expect(target_sql("SELECT count(*) FROM nd_submission WHERE submission_key='source-offline';"), "0")
        status, activation = cutover(importer, "activation", 2, token="")
        expect(status, 200)
        expect(json.loads(activation), dict(plan=plan, retirementId=retirement["receiptId"], receiptId=receipt_id,
                                           manifestVersion=2, manifestDigest=digest))
        expect(cutover(importer, "activate-outbox", 2), (200, activation))

        wait_for(lambda: target_sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='HANDED_OFF';"),
                 lambda n: n == "3", "target did not settle the copied and new deliveries")
        forwarded = [target_trace.get(timeout=5) for _ in range(3)]
        (retried,) = [header for raw, header in forwarded if raw == source_wire]
        assert span(retried) != source_span
        expect([header for raw, header in forwarded if raw != source_wire], [None, None])
        expect(target_trace.empty(), True)
        expect(target_sql("""
            SELECT message_id,attempts,receipt_id FROM nd_outbox WHERE operation_id=:'id';
        """, id=original_op.decode()), f"{original_message}|2|{proof['receiptId']}")
        pending_message = source_sql("SELECT message_id FROM nd_outbox WHERE operation_id=:'id';", id=pending_op.decode())
        expect(receiver_sql("SELECT message_id FROM nd_dc03_inbox WHERE invocation_id=:'id';", id=pending_op.decode()),
               pending_message)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "31|3")
        expect(receiver_sql("SELECT count(*) FROM nd_dc03_inbox;"), "3")
        expect(target_sql("SELECT count(*) FROM nd_submission;"), "3")
        if slots:
            expect(target_sql("SELECT count(operation_id) FROM nd_submission_slot;"), "3")
        expect(source_sql("SELECT phase FROM nd_migration_control WHERE resource_id=:'resource';", resource=source_binding[0]),
               "RETIRED")
        expect(source_sql("SELECT writable FROM nd_outbox_writer;"), "f")
        expect(outbox(sender, "submit", input_for("retired-source", "99")), (503, b"UNKNOWN"))
        expect(snapshot(source_sql), frozen)
        verify_restored_control_proofs(binary, source, source_sql, target, target_sql, outbox=True)
        print("Outbox copy PASS: stable copied IDs and trace, fresh retry span, pinned key recovery, one effect per message")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary)
    run(binary, slots=True)

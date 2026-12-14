"""DC-21: restore a pre-ack Outbox backup without replaying its original envelope."""

import argparse
import json
import os
import re
import secrets
import subprocess
import tempfile
import threading
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch
from urllib.parse import urlsplit

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_outbox_row, request, start, stop
from saga_recovery_capacity import process_log


QUARANTINE = ROOT / "neton-durable/sql/postgresql/backup/quarantine_restored_outbox.sql"
PREPARE = QUARANTINE.with_name("prepare_outbox_restore.sql")
ENVELOPE = """SELECT row_to_json(o)::text FROM (
    SELECT message_id, namespace, tenant, caller_scope, operation_id, destination, target_id,
           subscription_version, operation_type, schema_version, kind, reply_mode, payload,
           accept_until, execute_until FROM nd_outbox WHERE operation_id=:'id'
) o;"""


def verify_slot_rollback(source_uri, source, restored, restore, work):
    # Backfill a real submission while keeping the original pre-V079 archive intact.
    source((QUARANTINE.parent.parent / "V079__outbox_submission_slots.sql").read_text())
    expect(source("SELECT count(*),count(operation_id) FROM nd_submission_slot;"), "4096|1")
    archive, script = work / "slots.dump", work / "slots.sql"
    subprocess.run(["pg_dump", "--format=custom", "--file", archive, source_uri], check=True)
    subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                    "--file", script, archive], check=True)
    command = restore + ["-f", script]

    def reject(fault):
        result = subprocess.run(command + ["-c", fault, "-f", QUARANTINE], capture_output=True, text=True)
        assert result.returncode and "Inconsistent restored Outbox recovery slot schema" in result.stderr, (
            fault, result.stderr)
        expect(restored("SELECT resource_id,generation,writable FROM nd_outbox_writer;"), "outbox-fixture|1|f")
        expect(restored("SELECT (SELECT count(*) FROM nd_submission), (SELECT count(*) FROM nd_outbox), "
                        "to_regclass('public.nd_submission_slot') IS NULL, "
                        "to_regprocedure('public.nd_charge_submission_slot()') IS NULL;"), "0|0|t|t")

    # Matching values and valid constraints must not disguise a different FK endpoint.
    for local, remote, name, policy in (
        ("nd_submission", "nd_submission_slot", "nd_submission_has_slot", "DEFERRABLE INITIALLY DEFERRED"),
        ("nd_submission_slot", "nd_submission", "nd_submission_slot_operation_id_fkey", "ON DELETE RESTRICT"),
    ):
        for table in (local, remote):
            key = "shadow" if table == local else "operation_id"
            ref = "shadow" if table == remote else "operation_id"
            reject(f"""
                ALTER TABLE public.{table} ADD COLUMN shadow uuid GENERATED ALWAYS AS (operation_id) STORED UNIQUE;
                ALTER TABLE public.{local} DROP CONSTRAINT {name};
                ALTER TABLE public.{local} ADD CONSTRAINT {name} FOREIGN KEY ({key})
                    REFERENCES public.{remote}({ref}) {policy};
            """)
    reject("ALTER TABLE public.nd_submission_slot DROP CONSTRAINT nd_submission_slot_pkey")
    reject("ALTER TABLE public.nd_submission_slot DROP CONSTRAINT nd_submission_slot_slot_check")
    reject("ALTER TABLE public.nd_submission_slot DROP CONSTRAINT nd_submission_slot_slot_check, "
           "ADD CHECK (slot BETWEEN 1 AND 4097)")
    reject("ALTER TABLE public.nd_submission_slot ALTER COLUMN operation_id SET DEFAULT gen_random_uuid()")
    reject("""
        ALTER TABLE public.nd_submission DROP CONSTRAINT nd_submission_has_slot;
        ALTER TABLE public.nd_submission_slot DROP CONSTRAINT nd_submission_slot_operation_id_key;
        CREATE UNIQUE INDEX shadow_unique ON public.nd_submission_slot(operation_id);
        ALTER TABLE public.nd_submission ADD CONSTRAINT nd_submission_has_slot FOREIGN KEY (operation_id)
            REFERENCES public.nd_submission_slot(operation_id) DEFERRABLE INITIALLY DEFERRED;
    """)
    reject("""
        ALTER TABLE public.nd_submission_slot RENAME TO misplaced_slots;
        DROP FUNCTION public.nd_charge_submission_slot() CASCADE;
    """)
    print("DC-18/21 V079 restore PASS: wrong FK endpoints and incomplete slot structure rolled back")


def verify_fanout_restore(binary, token, work, single_target_script):
    with ExitStack() as stack:
        uri, source = stack.enter_context(database("outbox"))
        target_uri, target = stack.enter_context(database("outbox"))
        target("UPDATE nd_outbox_writer SET writable=false;")
        sender, port = start(stack, binary, "outbox", uri, token, outbox_fanout=True,
                             trace={"PROPAGATE": "1"})
        deadline = int(source("SELECT extract(epoch FROM clock_timestamp())::bigint + 600;"))
        body = json.dumps({"key": "backup-fanout", "payload": "7", "deadline": deadline})
        status, _ = request(port, "/outbox/submit-fanout", body, token,
                            traceparent="00-1234567890abcdef1234567890abcdef-1234567890abcdef-01")
        expect(status, 200)
        stop(sender)
        expect(source("SELECT count(*),count(delivery_trace_id) FROM nd_outbox;"), "2|2")
        archive, script = work / "fanout.dump", work / "fanout.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", archive, uri], check=True)
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", script, archive], check=True)
        name = target("SELECT current_database();")

        def restore(generation, archive_sql, changes):
            return ["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", target_uri,
                    "-v", f"restored_database={name}", "-v", "restored_resource=outbox-fixture",
                    "-v", f"restored_generation={generation}", "-f", PREPARE, "-f", archive_sql,
                    "-c", changes, "-f", QUARANTINE]

        def reject(fault, archive_sql=script):
            result = subprocess.run(restore(2, archive_sql, fault), capture_output=True, text=True)
            assert result.returncode and "Inconsistent restored Outbox fanout group" in result.stderr, (
                fault, result.stderr)
            expect(target("SELECT generation,writable,(SELECT count(*) FROM nd_submission),"
                          "(SELECT count(*) FROM nd_outbox) FROM nd_outbox_writer;"), "1|f|0|0")

        member = "operation_id<>fanout_invocation_id"
        key = f"operation_id IN (SELECT operation_id FROM public.nd_outbox WHERE {member})"
        for change in ("delivery_trace_id=repeat('a',32)", "delivery_parent_span_id=repeat('b',16)",
                       "delivery_trace_id=NULL,delivery_parent_span_id=NULL", "operation_type='other'",
                       "schema_version=schema_version+1", "accept_until=accept_until-1",
                       "execute_until=execute_until+1", "payload='8'"):
            reject(f"UPDATE public.nd_outbox SET {change} WHERE {member}")
        for change in ("submission_key='fanout:v1:' || repeat('a',64)",
                       "request_digest='v1:sha256:' || repeat('b',64)", "retention_until=retention_until+1"):
            reject(f"UPDATE public.nd_submission SET {change} WHERE {key}")
        # Keep both derived keys correct, leaving only the anchor missing.
        reject("""
            UPDATE public.nd_outbox SET fanout_invocation_id='11111111-1111-1111-1111-111111111111';
            UPDATE public.nd_submission s SET submission_key='fanout:v1:' ||
                encode(sha256(convert_to(o.fanout_invocation_id::text || ':' || o.target_id,'UTF8')),'hex')
            FROM public.nd_outbox o WHERE s.operation_id=o.operation_id;
        """)
        # Move both sides of the scoped FK together.
        reject(f"""
            CREATE TEMP TABLE moved AS SELECT * FROM public.nd_outbox WHERE {member};
            DELETE FROM public.nd_outbox WHERE {member};
            UPDATE public.nd_submission SET tenant='other' WHERE operation_id IN (SELECT operation_id FROM moved);
            UPDATE moved SET tenant='other';
            INSERT INTO public.nd_outbox SELECT * FROM moved;
        """)
        reject("UPDATE public.nd_outbox SET payload='changed-together'")
        with patch.dict(os.environ, DC03_FANOUT_THREE="1"):
            sender, port = start(stack, binary, "outbox", uri, token, outbox_fanout=True)
        triple = json.dumps(dict(key="archive-three", payload="3", deadline=deadline))
        status, raw = request(port, "/outbox/submit-fanout", triple, token)
        expect(status, 200)
        expect(len(json.loads(raw)["members"]), 3)
        stop(sender)
        three = work / "three.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", archive, uri], check=True)
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", three, archive], check=True)
        remove = """
            WITH removed AS (DELETE FROM public.nd_outbox WHERE target_id='warehouse' RETURNING operation_id)
            DELETE FROM public.nd_submission WHERE operation_id IN (SELECT operation_id FROM removed);
        """
        legacy = """
            UPDATE public.nd_submission k SET submission_key='fanout:v1:' ||
                encode(sha256(convert_to(m.fanout_invocation_id::text || ':' || m.target_id,'UTF8')),'hex')
            FROM public.nd_outbox m WHERE m.operation_id=k.operation_id AND k.submission_key LIKE 'fanout:v2:%';
        """
        redact = """
            UPDATE public.nd_submission SET details_compacted=true;
            UPDATE public.nd_outbox SET delivery_state='HANDED_OFF',receipt_id=message_id::text,payload='';
        """
        reject(remove, three)
        reject(legacy + remove, three)
        reject(redact + remove, three)
        subprocess.run(restore(2, three, redact), check=True)
        expect(target("SELECT count(*) FROM nd_outbox WHERE payload='' AND delivery_state='HANDED_OFF';"), "5")
        expect(target("SELECT generation,writable FROM nd_outbox_writer;"), "2|f")
        print("DC-21/30 roster PASS: missing third member rejected on live, legacy and redacted snapshots")

        compact = f"""
            UPDATE public.nd_submission SET details_compacted=true WHERE {key};
            UPDATE public.nd_outbox SET payload='' WHERE {member};
        """
        subprocess.run(restore(3, script, compact), check=True)
        expect(target("SELECT generation,writable FROM nd_outbox_writer;"), "3|f")
        expect(target("SELECT count(*),count(*) FILTER (WHERE details_compacted AND payload=''),"
                      "count(*) FILTER (WHERE NOT details_compacted AND payload='7') "
                      "FROM nd_outbox JOIN nd_submission USING(operation_id);"), "2|1|1")
        print("DC-21/30 fanout restore PASS: inconsistent groups rolled back; partial compaction preserved")

        # Restore the pre-ack single-target archive without the V029 schema.
        subprocess.run(restore(4, single_target_script, """
            DROP FUNCTION public.nd_require_fanout_dispatcher() CASCADE;
            ALTER TABLE public.nd_outbox DROP COLUMN fanout_invocation_id;
        """), check=True)
        expect(target("SELECT generation,writable FROM nd_outbox_writer;"), "4|f")
        expect(target("SELECT delivery_state,payload FROM nd_outbox;"), "READY|7")
        print("DC-21 pre-V029 restore PASS: single-target envelope preserved without fanout columns")


def run(binary):
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("outbox"))
        restored_uri, restored = stack.enter_context(database("outbox"))
        receiver_uri, receiver = stack.enter_context(database("receiver"))
        empty_uri, empty = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver_port = start(stack, binary, "receiver", receiver_uri, token)
        _, empty_port = start(stack, binary, "receiver", empty_uri, token)
        submitter, port = start(stack, binary, "outbox", source_uri, token)
        deadline = int(source("SELECT extract(epoch FROM clock_timestamp())::bigint + 600;"))
        submission = json.dumps({"key": "before-backup", "payload": "7", "deadline": deadline})
        status, ref = request(port, "/outbox/submit", submission, token)
        expect(status, 200)
        operation = ref.decode()
        snapshot = json.loads(source(ENVELOPE, id=operation))
        expect(source("SELECT delivery_state, attempts FROM nd_outbox;"), "READY|0")
        stop(submitter)

        work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        backup = work / "pre-ack.dump"
        restore_sql = work / "restore.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", backup, source_uri], check=True)

        sender, port = start(stack, binary, "outbox", source_uri, token, receiver_port, outbox_drain=True)
        status, receipt = request(port, "/outbox/await-relay", "", token)
        expect(status, 200)
        expect(source("SELECT delivery_state, attempts, receipt_id FROM nd_outbox;"),
               "HANDED_OFF|1|" + receipt.decode())
        expect(receiver("SELECT balance, applies FROM ledger;"), "7|1")
        expect(receiver("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';",
                        id=snapshot["message_id"]), receipt.decode())
        stop(sender)

        # The scratch target has the same fixture schema, so replace it atomically.
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", restore_sql, backup], check=True)
        verify_fanout_restore(binary, token, work, restore_sql)
        prepared = ["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-v", "restored_generation=2", "--single-transaction",
                    "-d", restored_uri, "-f", PREPARE]
        restore = prepared + ["-f", restore_sql]
        target_name = restored("SELECT current_database();")
        absent_target = subprocess.run(restore + ["-v", "restored_resource=outbox-fixture", "-f", QUARANTINE],
                                       capture_output=True, text=True)
        assert absent_target.returncode and "Missing restored_database" in absent_target.stderr, absent_target.stderr
        # The source has the same resource and a lower generation. A name mismatch must
        # stop before loading the archive, even if both of those checks would succeed.
        wrong_target = restore.copy()
        wrong_target[wrong_target.index("-d") + 1] = source_uri
        rejected = subprocess.run(wrong_target + ["-v", f"restored_database={target_name}",
                                 "-v", "restored_resource=outbox-fixture", "-f", QUARANTINE],
                                  capture_output=True, text=True)
        assert rejected.returncode and "Restored Outbox database does not match reservation" in rejected.stderr, rejected.stderr
        expect(source("SELECT generation,writable FROM nd_outbox_writer;"), "1|t")
        expect(source("SELECT delivery_state,attempts,receipt_id FROM nd_outbox;"), "HANDED_OFF|1|" + receipt.decode())
        print("DC-21 restore target PASS: same resource on the wrong database keeps its writer and receipt")
        restore += ["-v", f"restored_database={target_name}"]
        restored("UPDATE nd_outbox_writer SET writable=false;")
        verify_slot_rollback(source_uri, source, restored, prepared + [
            "-v", f"restored_database={target_name}", "-v", "restored_resource=outbox-fixture"], work)
        for config, reason in (([], "Missing restored_resource psql variable"),
                               (["-v", "restored_resource=another-writer"], "resource does not match reservation")):
            rejected = subprocess.run(restore + config + ["-f", QUARANTINE], capture_output=True, text=True)
            assert rejected.returncode and reason in rejected.stderr, rejected.stderr
            expect(restored("SELECT resource_id,generation,writable FROM nd_outbox_writer;"), "outbox-fixture|1|f")
            expect(restored("SELECT count(*) FROM nd_outbox;"), "0")
        unprepared = subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction",
                                     "-d", restored_uri, "-f", restore_sql, "-f", QUARANTINE],
                                    capture_output=True, text=True)
        assert unprepared.returncode and "restore must be prepared" in unprepared.stderr, unprepared.stderr
        expect(restored("SELECT count(*) FROM nd_outbox;"), "0")
        restore += ["-v", "restored_resource=outbox-fixture"]
        failed = subprocess.run(restore + ["-c", "DELETE FROM public.nd_outbox_writer", "-f", QUARANTINE],
                                capture_output=True, text=True)
        assert failed.returncode and "Missing restored Outbox writer binding" in failed.stderr, failed.stderr
        expect(restored("SELECT resource_id,generation,writable FROM nd_outbox_writer;"), "outbox-fixture|1|f")
        expect(restored("SELECT count(*) FROM nd_outbox;"), "0")
        expect(restored("SELECT to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NULL;"), "t")
        subprocess.run(restore + ["-f", QUARANTINE], check=True)
        expect(json.loads(restored(ENVELOPE, id=operation)), snapshot)
        expect(restored("SELECT generation, writable FROM nd_outbox_writer;"), "2|f")

        # Normal runtime must not remove the seal or reopen it as part of another cutover.
        reopen = subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-d", restored_uri,
                                 "-c", "UPDATE nd_outbox_writer SET writable=true"],
                                capture_output=True, text=True)
        assert reopen.returncode and "Restored Outbox writer is quarantined" in reopen.stderr, reopen.stderr

        # Use a real independent login for dispatch and reconciliation rather than the
        # fixture table owner. PostgreSQL row locks require UPDATE on the locked table.
        role = "dc21_runtime_" + secrets.token_hex(8)
        password = secrets.token_hex(24)
        restored('CREATE ROLE :"role" LOGIN PASSWORD :\'password\';', role=role, password=password)
        stack.callback(restored, 'DROP ROLE :"role";', role=role)
        stack.callback(restored, 'DROP OWNED BY :"role";', role=role)
        restored("""
            GRANT USAGE ON SCHEMA public TO :"role";
            GRANT SELECT, UPDATE ON public.nd_outbox_writer,public.nd_outbox TO :"role";
            GRANT SELECT, UPDATE ON public.nd_submission TO :"role";
            GRANT SELECT, UPDATE ON public.nd_management_command, public.nd_management_audit,
                public.nd_outbox_recovery_audit TO :"role";
        """, role=role)
        address = urlsplit(restored_uri)
        runtime_uri = address._replace(netloc=f"{role}:{password}@{address.hostname}:{address.port}").geturl()
        for command, error in (
            ("UPDATE public.nd_outbox_writer SET writable=true", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_outbox SET replay_limit=1", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_outbox SET attempts=attempts+1", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_outbox SET payload='changed'", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_outbox SET delivery_trace_id=NULL", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_outbox SET delivery_parent_span_id=NULL", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_outbox SET fanout_invocation_id=NULL", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_submission SET submission_key='other'", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_management_command SET digest='changed'", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_management_audit SET outcome='APPLIED'", "Restored Outbox writer is quarantined"),
            ("UPDATE public.nd_outbox_recovery_audit SET reason_code='CHANGED'", "Restored Outbox writer is quarantined"),
            ("ALTER TABLE public.nd_outbox_writer DISABLE TRIGGER nd_restored_outbox_quarantine", "must be owner"),
            ("DROP FUNCTION public.nd_reject_restored_outbox_writer_change() CASCADE", "must be owner"),
            ("SET session_replication_role=replica", "permission denied"),
        ):
            rejected = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", runtime_uri, "-c", command],
                                      capture_output=True, text=True)
            assert rejected.returncode and error in rejected.stderr, rejected.stderr

        # The peer has no dedupe record. A replay would apply the original effect again
        # there. Confirm the running worker reaches admission for both generations.
        for generation in (1, 2):
            worker, port = start(stack, binary, "outbox", runtime_uri, token, empty_port, outbox_drain=True,
                                 outbox_binding=("outbox-fixture", generation))
            expect(request(port, "/outbox/await-poll", "", token), (200, b"POLLED"))
            expect(request(port, "/outbox/submit", submission, token)[0], 503)
            expect(worker.poll(), None)
            stop(worker)
            expect(restored("SELECT delivery_state, attempts, receipt_id IS NULL FROM nd_outbox;"), "READY|0|t")
        expect(empty("SELECT applies FROM ledger;"), "0")
        expect(empty("SELECT count(*) FROM nd_dc03_inbox;"), "0")
        expect(receiver("SELECT balance, applies FROM ledger;"), "7|1")
        print("DC-21 restore boundary PASS: failed seal rolled back the archive and the runtime login could not remove quarantine")
        print("DC-21 PASS: pre-ack Outbox restore stayed sealed; original envelope and independent receipt preserved")

        mode = "empty"
        lookups = []
        reached, release = threading.Event(), threading.Event()
        concurrent_proof = threading.Barrier(2, timeout=4)

        class EvidencePeer(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/outbox/lookup")
                expect(self.headers["Authorization"], "Bearer " + token)
                for name in ("traceparent", "tracestate", "baggage"):
                    expect(self.headers[name], None)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                identity = json.loads(raw)["identity"]
                expect(identity["messageId"], snapshot["message_id"])
                expect(identity["invocationId"], operation)
                lookups.append(raw)
                status, body = request(empty_port if mode == "empty" else receiver_port, self.path, raw, token)
                if mode == "mismatch":
                    expect(status, 200)
                    wrong = json.loads(body)
                    wrong["identity"]["requestDigest"] = "0" * 64
                    body = json.dumps(wrong).encode()
                if mode == "hold":
                    expect(status, 200)
                    reached.set()
                    expect(release.wait(8), True)
                if mode == "race":
                    expect(status, 200)
                    concurrent_proof.wait()
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        peer = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), EvidencePeer))
        thread = threading.Thread(target=peer.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(peer.shutdown)
        stack.callback(release.set)

        proof_request = json.dumps({"operationId": operation})

        def reconcile(at):
            return request(at, "/outbox/reconcile-restored", proof_request, token)

        def lookup_logs(process):
            return re.findall(r"^OUTBOX_LOOKUP_END (\w+) \d+$", process_log(process.pid), re.MULTILINE)

        wrong_process, wrong_writer = start(stack, binary, "outbox", source_uri, token, outbox_lookup_port=peer.server_port,
                                            trace={"LOOKUP_LOG": "1", "PROPAGATE": "1"})
        expect(reconcile(wrong_writer), (200, b"UNKNOWN"))
        source("UPDATE nd_outbox_writer SET writable=false;")
        expect(reconcile(wrong_writer), (200, b"UNKNOWN"))
        expect(lookups, [])
        expect(lookup_logs(wrong_process), [])

        def restored_worker():
            return start(stack, binary, "outbox", runtime_uri, token, empty_port, outbox_drain=True,
                         outbox_binding=("outbox-fixture", 2), outbox_lookup_port=peer.server_port,
                         trace={"LOOKUP_LOG": "1", "PROPAGATE": "1"})

        worker, port = restored_worker()
        mode = "normal"
        # Without the operation membership read, even a valid seal is not a lookup permit.
        expect(reconcile(port), (200, b"UNKNOWN"))
        expect(lookups, [])
        expect(lookup_logs(worker), [])
        restored('GRANT SELECT (operation_id) ON public.nd_result_plan TO :"role";', role=role)

        def replace_seal(events):
            restored(f"""
                BEGIN;
                DROP TRIGGER nd_restored_outbox_quarantine ON public.nd_outbox_writer;
                CREATE TRIGGER nd_restored_outbox_quarantine BEFORE {events} ON public.nd_outbox_writer
                    FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_outbox_writer_change();
                ALTER TABLE public.nd_outbox_writer ENABLE ALWAYS TRIGGER nd_restored_outbox_quarantine;
                COMMIT;
            """)

        try:
            for incomplete in ("INSERT", "INSERT OR UPDATE OF writable OR DELETE OR TRUNCATE"):
                replace_seal(incomplete)
                expect(reconcile(port), (200, b"UNKNOWN"))
                expect(lookups, [])
                expect(lookup_logs(worker), [])
                expect(restored("SELECT delivery_state, attempts, receipt_id IS NULL FROM nd_outbox;"), "READY|0|t")
        finally:
            replace_seal("INSERT OR UPDATE OR DELETE OR TRUNCATE")
        print("DC-21 restore seal shape PASS: partial and column-restricted seals cannot reconcile")

        with ThreadPoolExecutor(1) as pool:
            with _hold_fixture_lock(restored, "LOCK TABLE nd_outbox_writer IN ROW EXCLUSIVE MODE; SELECT pg_backend_pid();",
                                    "restore lookup writer") as waiting:
                denied_body = json.dumps({"operationId": operation, "checkpoint": "reconcile-read-revoked"})
                denied = pool.submit(request, port, "/outbox/reconcile-restored", denied_body, token)
                waiting(1)
                expect(request(port, "/outbox/status-resume/reconcile-read-revoked", "", token), (200, b"RESUMED"))
            expect(denied.result(timeout=8), (200, b"FORBIDDEN"))
        expect(lookups, [])
        expect(lookup_logs(worker), [])
        expect(restored("SELECT delivery_state, attempts, receipt_id IS NULL FROM nd_outbox;"), "READY|0|t")
        print("DC-21 restore lookup authorization PASS: revocation during writer wait prevents outbound lookup")

        mode = "empty"
        expect(reconcile(port), (200, b"UNKNOWN"))
        mode = "mismatch"
        expect(reconcile(port), (200, b"CONFLICT"))
        expect(restored("SELECT delivery_state, attempts, receipt_id IS NULL FROM nd_outbox;"), "READY|0|t")
        mode = "hold"
        with ThreadPoolExecutor(1) as pool:
            pending = pool.submit(reconcile, port)
            try:
                expect(reached.wait(6), True)
                # Simulate privileged maintenance changing the proof of quarantine during lookup.
                # Keep writable=false regardless of trigger state; no live worker can acquire a claim.
                restored("ALTER TABLE nd_outbox_writer DISABLE TRIGGER nd_restored_outbox_quarantine;")
            finally:
                release.set()
            expect(pending.result(timeout=8), (200, b"UNKNOWN"))
        restored("ALTER TABLE nd_outbox_writer ENABLE ALWAYS TRIGGER nd_restored_outbox_quarantine;")
        expect(restored("SELECT delivery_state, attempts, receipt_id IS NULL FROM nd_outbox;"), "READY|0|t")
        expect(lookup_logs(worker), ["NO_VALID_RESPONSE", "MISMATCHED", "MATCHED"])

        mode = "normal"
        with ThreadPoolExecutor(1) as pool:
            with hold_outbox_row(restored, operation) as waiting:
                denied_body = json.dumps({"operationId": operation, "checkpoint": "reconcile-revoked"})
                denied = pool.submit(request, port, "/outbox/reconcile-restored", denied_body, token)
                waiting(1)
                expect(request(port, "/outbox/status-resume/reconcile-revoked", "", token), (200, b"RESUMED"))
            expect(denied.result(timeout=8), (200, b"FORBIDDEN"))
        expect(restored("SELECT delivery_state, attempts, receipt_id IS NULL,evidence_applied FROM nd_outbox;"),
               "READY|0|t|f")
        expect(restored("SELECT generation,writable FROM nd_outbox_writer;"), "2|f")
        print("DC-21 restore authorization PASS: revocation during row wait does not settle the receipt")

        # Both instances have read the same unrestored outcome before either
        # can receive the trusted proof and try to persist it.
        competing_worker, competing_port = restored_worker()
        mode = "race"
        with ThreadPoolExecutor(2) as pool:
            with hold_outbox_row(restored, operation) as waiting:
                pending = [pool.submit(reconcile, at) for at in (port, competing_port)]
                waiting(2)
                # Both writers have checked the seal and are about to settle evidence.
                # Maintenance must not remove that seal until those transactions finish.
                ddl = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose",
                                      "-d", restored_uri, "-c",
                                      "SET lock_timeout='250ms'; "
                                      "ALTER TABLE public.nd_outbox_writer DISABLE TRIGGER nd_restored_outbox_quarantine"],
                                     capture_output=True, text=True, timeout=3)
                assert ddl.returncode and "55P03" in ddl.stderr, (ddl.returncode, ddl.stderr)
            expect(sorted(result.result(timeout=8) for result in pending),
                   [(200, b"ALREADY_APPLIED"), (200, b"APPLIED")])
        expect(lookup_logs(worker), ["NO_VALID_RESPONSE", "MISMATCHED", "MATCHED", "MATCHED", "MATCHED"])
        expect(lookup_logs(competing_worker), ["MATCHED"])
        print("DC-21 seal maintenance PASS: trigger DDL cannot interleave with evidence settlement")
        mode = "normal"
        stop(competing_worker)
        stop(worker)
        worker, port = restored_worker()
        expect(reconcile(port), (200, b"ALREADY_APPLIED"))
        expect(lookup_logs(worker), ["MATCHED"])
        expect(request(port, "/outbox/await-poll", "", token), (200, b"POLLED"))
        expect(request(port, "/outbox/submit", submission, token), (503, b"UNKNOWN"))
        expect(restored("SELECT delivery_state, attempts, receipt_id,evidence_applied FROM nd_outbox;"),
               f"HANDED_OFF|0|{receipt.decode()}|t")
        expect(restored("SELECT generation,writable FROM nd_outbox_writer;"), "2|f")
        expect(empty("SELECT balance,applies FROM ledger;"), "0|0")
        expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
        expect(len(lookups), 7)
        expect(len(set(lookups)), 1)
        print("DC-21 restore evidence PASS: concurrent proofs settle once, durable after restart, no replay or automatic unlock")
        print("N12-05 Outbox lookup PASS: lookup outcome logged without proof data or propagation; a matched lookup is not settlement")

        # An archive from the already-quarantined recovery contains the seal itself.
        # Restore it into another disposable database, never reopen it in the old one.
        stop(worker)
        sealed_backup, sealed_sql = work / "sealed.dump", work / "sealed.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", sealed_backup, restored_uri], check=True)
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", sealed_sql, sealed_backup], check=True)
        repeated_uri, repeated = stack.enter_context(database("outbox"))
        repeated_name = repeated("SELECT current_database();")
        repeat_restore = ["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-v", "restored_resource=outbox-fixture", "--single-transaction",
                          "-v", f"restored_database={repeated_name}", "-d", repeated_uri, "-f", PREPARE, "-f", sealed_sql]
        stale = subprocess.run(repeat_restore + ["-v", "restored_generation=2", "-f", QUARANTINE],
                               capture_output=True, text=True)
        assert stale.returncode and "Restored generation must exceed the archive generation" in stale.stderr, stale.stderr
        expect(repeated("SELECT count(*) FROM nd_outbox;"), "0")
        absent = subprocess.run(repeat_restore + ["-f", QUARANTINE], capture_output=True, text=True)
        assert absent.returncode and "Missing restored_generation psql variable" in absent.stderr, absent.stderr
        expect(repeated("SELECT count(*) FROM nd_outbox;"), "0")
        repeat_restore += ["-v", "restored_generation=11"]
        failed = subprocess.run(repeat_restore + ["-c", "ALTER TABLE public.nd_outbox_writer "
                                "ADD CONSTRAINT fixture_generation_limit CHECK (generation <= 2)", "-f", QUARANTINE],
                                capture_output=True, text=True)
        assert failed.returncode and 'violates check constraint "fixture_generation_limit"' in failed.stderr, failed.stderr
        expect(repeated("SELECT count(*) FROM nd_outbox;"), "0")
        expect(repeated("SELECT count(*) FROM pg_trigger WHERE tgrelid='nd_outbox_writer'::regclass AND tgname='nd_restored_outbox_quarantine';"), "0")
        subprocess.run(repeat_restore + ["-f", QUARANTINE], check=True)
        expect(repeated("SELECT generation,writable FROM nd_outbox_writer;"), "11|f")
        expect(repeated("SELECT tgenabled FROM pg_trigger WHERE tgrelid='nd_outbox_writer'::regclass AND tgname='nd_restored_outbox_quarantine';"), "A")
        seal_query = """
            SELECT oid,tgenabled FROM pg_trigger WHERE tgrelid='public.nd_outbox_writer'::regclass
              AND tgname='nd_restored_outbox_quarantine';
        """
        original_seal = repeated(seal_query)
        stale_target = subprocess.run(repeat_restore + ["-v", "restored_generation=3", "-f", QUARANTINE],
                                      capture_output=True, text=True)
        assert stale_target.returncode and "exceed the existing Outbox target generation" in stale_target.stderr, stale_target.stderr
        expect(repeated(seal_query), original_seal)
        expect(repeated("SELECT generation,writable FROM nd_outbox_writer;"), "11|f")
        # An accidental standalone invocation must stop at LOCK TABLE. With
        # psql's default error handling it would drop and recreate the live seal.
        standalone = subprocess.run(["psql", "-Xq", "-v", "restored_generation=12",
                                     "-d", repeated_uri, "-f", QUARANTINE], capture_output=True, text=True)
        expect(repeated(seal_query), original_seal)
        assert standalone.returncode and "can only be used in transaction blocks" in standalone.stderr, standalone.stderr
        expect(repeated("SELECT generation,writable FROM nd_outbox_writer;"), "11|f")
        mismatched = subprocess.run(["psql", "-Xq", "-v", "restored_resource=another-writer",
                                     "-v", f"restored_database={repeated_name}",
                                     "-v", "restored_generation=12", "--single-transaction",
                                     "-d", repeated_uri, "-f", PREPARE, "-f", QUARANTINE], capture_output=True, text=True)
        assert mismatched.returncode and "resource does not match reservation" in mismatched.stderr, mismatched.stderr
        expect(repeated(seal_query), original_seal)
        expect(repeated("SELECT generation,writable FROM nd_outbox_writer;"), "11|f")
        with _hold_fixture_lock(repeated, "LOCK TABLE public.nd_outbox_writer IN ACCESS SHARE MODE; SELECT pg_backend_pid();",
                                "restored writer reader"):
            contended = subprocess.run(["psql", "-Xq", "-v", "VERBOSITY=verbose",
                                       "-v", f"restored_database={repeated_name}",
                                       "-v", "restored_resource=outbox-fixture", "-v", "restored_generation=12",
                                       "--single-transaction", "-d", repeated_uri,
                                       "-c", "CREATE TABLE public.fixture_restore_step(marker integer)",
                                       "-f", PREPARE, "-f", QUARANTINE],
                                      capture_output=True, text=True, timeout=5)
            assert contended.returncode and "55P03" in contended.stderr, contended.stderr
            expect(repeated("SELECT to_regclass('public.fixture_restore_step') IS NULL;"), "t")
            expect(repeated(seal_query), original_seal)
            expect(repeated("SELECT generation,writable FROM nd_outbox_writer;"), "11|f")
        print("DC-21 standalone restore guard PASS: failed LOCK TABLE does not replace the existing seal")
        print("DC-21 restore resource PASS: missing or wrong binding rolls back; existing seal is unchanged")
        print("DC-21 restore contention PASS: busy target fails immediately and rolls back the preceding step")
        expect(json.loads(repeated(ENVELOPE, id=operation)), snapshot)
        expect(repeated("SELECT delivery_state,attempts,receipt_id,evidence_applied FROM nd_outbox;"),
               f"HANDED_OFF|0|{receipt.decode()}|t")
        repeated("""
            GRANT USAGE ON SCHEMA public TO :"role";
            GRANT SELECT, UPDATE ON public.nd_outbox_writer,public.nd_outbox TO :"role";
            GRANT SELECT ON public.nd_submission TO :"role";
            GRANT SELECT (operation_id) ON public.nd_result_plan TO :"role";
        """, role=role)
        repeated_login = urlsplit(repeated_uri)._replace(netloc=urlsplit(runtime_uri).netloc).geturl()
        for generation in (2, 3, 11):
            second_worker, second_port = start(stack, binary, "outbox", repeated_login, token, empty_port,
                outbox_drain=True, outbox_binding=("outbox-fixture", generation), outbox_lookup_port=peer.server_port)
            expect(request(second_port, "/outbox/await-poll", "", token), (200, b"POLLED"))
            expect(reconcile(second_port), (200, b"ALREADY_APPLIED" if generation == 11 else b"UNKNOWN"))
            expect(request(second_port, "/outbox/submit", submission, token), (503, b"UNKNOWN"))
            stop(second_worker)
            expect(len(lookups), 8 if generation == 11 else 7)
        expect(len(set(lookups)), 1)
        expect(empty("SELECT balance,applies FROM ledger;"), "0|0")
        print("DC-21 sealed archive PASS: no generation downgrade, original evidence, no replay")


if __name__ == "__main__":
    from outbox_recovery_backup import run as verify_recovery_backup

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary)
    verify_recovery_backup(binary)
    verify_recovery_backup(binary, slots=True)

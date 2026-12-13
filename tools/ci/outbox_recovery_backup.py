"""Restore Outbox decisions and V079 charges without granting the archive writer authority."""

import json
import re
import secrets
import subprocess
import tempfile
import uuid
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_outbox_evidence import protect_commands
from durable_outbox_trace import PARENT, TRACE


AUDITS = ("nd_management_command", "nd_management_audit", "nd_outbox_recovery_audit")
PREPARE = ROOT / "neton-durable/sql/postgresql/backup/prepare_outbox_restore.sql"
QUARANTINE = PREPARE.with_name("quarantine_restored_outbox.sql")
WRITER = "SELECT resource_id,generation,writable FROM nd_outbox_writer;"


def snapshot(sql):
    # The history view alone hides orphaned rows.
    rows = {table: sql(f"SELECT to_jsonb(r) FROM public.{table} r ORDER BY to_jsonb(r);")
            for table in (*AUDITS, "nd_outbox_recovery_history", "nd_submission", "nd_outbox")}
    if sql("SELECT to_regclass('public.nd_submission_slot') IS NOT NULL;") == "t":
        rows["slots"] = sql("SELECT count(*),jsonb_object_agg(slot,operation_id ORDER BY slot) "
                            "FILTER (WHERE operation_id IS NOT NULL) FROM nd_submission_slot;")
    return rows


def run(binary, *, slots=False):
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("outbox"))
        target_uri, target = stack.enter_context(database("outbox"))
        receiver_uri, receiver = stack.enter_context(database("receiver"))
        protect_commands(source)
        if slots:
            source((PREPARE.parent.parent / "V079__outbox_submission_slots.sql").read_text())
        token = secrets.token_hex(32)
        submitter, ingress = start(stack, binary, "outbox", source_uri, token, trace={"FIXTURE": "1"})
        deadline = int(source("SELECT extract(epoch FROM clock_timestamp())::bigint + 600;"))
        submission = json.dumps(dict(key="recovery-backup", deadline=deadline))
        status, result = request(ingress, "/trace-submit", submission, token,
                                 traceparent=f"00-{TRACE}-{PARENT}-01")
        expect(status, 200)
        operation, span = result.decode().split("/")
        assert re.fullmatch("[0-9a-f]{16}", span) and span not in (PARENT, "0" * 16)
        expect(source("SELECT delivery_trace_id,delivery_parent_span_id FROM nd_outbox;"), f"{TRACE}|{span}")
        stop(submitter)
        _, live = start(stack, binary, "outbox", source_uri, token, outbox_drain=True)
        source("UPDATE nd_outbox SET delivery_state='QUARANTINED',last_outcome='UNCONFIRMED',attempts=3;")
        receipts = []
        for decision, op in (("APPLIED", operation), ("CONFLICT", str(uuid.uuid4()))):
            command = json.dumps(dict(operationId=op, commandId=decision.lower(), expectedAttempts=3))
            status, body = request(live, "/outbox/recover", command, token)
            expect(status, 200)
            expect(json.loads(body)["decision"], decision)
            expect(source("SELECT receipt_id FROM nd_outbox_recovery_history "
                          "WHERE command_id=:'cmd' AND outcome=:'decision' AND operation_id=:'op';",
                          cmd=decision.lower(), decision=decision, op=op), json.loads(body)["receiptId"])
            receipts.append((command, body))
        expect(source("SELECT delivery_state,attempts,replay_limit FROM nd_outbox;"), "READY|3|4")
        original = snapshot(source)
        if slots:
            expect(source("SELECT count(*),count(operation_id) FROM nd_submission_slot;"), "4096|1")
            expect(source("SELECT operation_id FROM nd_submission_slot WHERE operation_id IS NOT NULL;"), operation)

        work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        archive, script = work / "recovery.dump", work / "restore.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", archive, source_uri], check=True)
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", script, archive], check=True)
        target("UPDATE nd_outbox_writer SET writable=false;")
        before = snapshot(target)
        psql = ["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", target_uri]
        restore = psql + ["--single-transaction", "-v", "restored_generation=2",
                          "-v", "restored_resource=outbox-fixture",
                          "-v", "restored_database=" + target("SELECT current_database();"),
                          "-f", PREPARE, "-f", script]
        def reject(fault, reason):
            failed = subprocess.run(restore + ["-c", fault, "-f", QUARANTINE], capture_output=True, text=True)
            assert failed.returncode and "Inconsistent restored Outbox recovery " + reason in failed.stderr, (
                fault, failed.stderr)
            expect(target(WRITER), "outbox-fixture|1|f")
            expect(snapshot(target), before)

        reject("DROP TABLE public.nd_outbox_recovery_audit CASCADE", "schema")
        if slots:
            reject("DROP TABLE public.nd_submission_slot CASCADE", "slot schema")
            reject("ALTER TABLE public.nd_submission DISABLE TRIGGER nd_charge_submission_slot", "slot schema")
            reject("ALTER TABLE public.nd_submission DROP CONSTRAINT nd_submission_has_slot", "slot schema")
            reject("ALTER TABLE public.nd_submission_slot DROP CONSTRAINT nd_submission_slot_operation_id_fkey",
                   "slot schema")
            reject("DELETE FROM public.nd_submission_slot WHERE slot=4096", "slot inventory")
            reject("UPDATE public.nd_submission_slot SET operation_id=NULL WHERE operation_id IS NOT NULL",
                   "slot inventory")
        for change in ("replay_limit=0", "replay_limit=5", "attempts=2", "attempts=5"):
            reject("UPDATE public.nd_outbox SET " + change, "allowance")
        # Damage only the disposable archive image, then reinstate its normal guards.
        for table, mutation in (
            ("nd_outbox_recovery_audit", "DELETE FROM public.nd_outbox_recovery_audit"),
            ("nd_outbox_recovery_audit", "UPDATE public.nd_outbox_recovery_audit SET reason_code='CHANGED'"),
            ("nd_management_audit", "DELETE FROM public.nd_management_audit"),
            ("nd_management_audit", "UPDATE public.nd_management_audit SET decided_at='0001-01-01 00:00:00+00 BC'"),
            ("nd_management_audit", "UPDATE public.nd_management_audit SET decided_at='10000-01-01 00:00:00+00'"),
            ("nd_management_audit", "UPDATE public.nd_management_audit SET decided_at='infinity'"),
        ):
            fault = f"""
                ALTER TABLE public.{table} DISABLE TRIGGER USER;
                {mutation} WHERE receipt_id IN (
                    SELECT receipt_id FROM public.nd_management_command WHERE outcome='CONFLICT'
                );
                ALTER TABLE public.{table} ENABLE TRIGGER USER;
            """
            reject(fault, "decision")

        subprocess.run(restore + ["-f", QUARANTINE], check=True)
        expect(target(WRITER), "outbox-fixture|2|f")
        expect(snapshot(target), original)
        for table in AUDITS + (("nd_submission_slot",) if slots else ()):
            # tgtype 62: BEFORE INSERT/UPDATE/DELETE/TRUNCATE, FOR EACH STATEMENT.
            expect(target("""
                SELECT tgenabled,tgtype,tgnargs,tgattr::text='' AND tgqual IS NULL
                FROM pg_trigger WHERE tgrelid=:'relation'::regclass
                  AND tgname='nd_restored_outbox_quarantine';
            """, relation="public." + table), "A|62|0|t")
            # No rows reach the V077/V078 immutability guards.
            rejected = subprocess.run(psql + ["-c", f"DELETE FROM public.{table} WHERE false"],
                                      capture_output=True, text=True)
            assert rejected.returncode and "quarantined" in rejected.stderr, (table, rejected.stderr)

        _, peer = start(stack, binary, "receiver", receiver_uri, token)
        for generation in (1, 2):
            worker, port = start(stack, binary, "outbox", target_uri, token, peer, outbox_drain=True,
                                 outbox_binding=("outbox-fixture", generation))
            expect(request(port, "/outbox/await-poll", "", token), (200, b"POLLED"))
            for command, _ in receipts:
                for route in ("recover", "recover-status"):
                    expect(request(port, "/outbox/" + route, command, token), (503, b"UNKNOWN"))
            expect(worker.poll(), None)
            stop(worker)
            expect(target(WRITER), "outbox-fixture|2|f")
            expect(snapshot(target), original)
            expect(receiver("SELECT applies FROM ledger;"), "0")
            expect(receiver("SELECT count(*) FROM nd_dc03_inbox;"), "0")

        for command, body in receipts:
            for route in ("recover-status", "recover"):
                expect(request(live, "/outbox/" + route, command, token), (200, body))
        expect(source(WRITER), "outbox-fixture|1|t")
        expect(snapshot(source), original)
        print("Outbox recovery backup PASS: corrupt restores rolled back; sealed history preserved both live decisions",
              "V079" if slots else "legacy")

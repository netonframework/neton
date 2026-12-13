"""Automatic RESULT replay, cutover, and bounded delivery without a matching ACK."""
import hashlib
import json
import os
import queue
import re
import secrets
import subprocess
import sys
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start, stop
from durable_outbox_copy import wait_for
from saga_recovery_capacity import process_log

SETTLEMENT_EXIT_FAULTS = ("closed-ack", "closed-retry", "forged-audit", "changed-input", "skipped-ack", "disk-ack",
                          "changed-age", "changed-parent")


def worker_fairness(binary):
    for mode in ("suppress", "raise", "deferred"):
        run(binary, fairness=mode)


def worker_sweep_fairness(binary):
    for mode in ("suppress", "raise", "deferred"):
        run(binary, fairness=mode, sweep_fairness=True)


def run(binary, migrate=False, exhaust=False, capacity=0, expired=False, callback=False, cancel=False, gate_timeout=False,
        settle_wait=False, pending_reserve=False, send_cutoff=False, client_timeout=False, reserved_sink=False,
        compete=False, corrupt=None, proof_mode=False, mixed=False, preflight=False, inbox_stop=None, catch_full=False,
        late_proof=None, inbox_fault=None, pooled_sweep=False, deferred=False, fairness=False, sweep_fairness=False):
    assert not deferred or settle_wait in ("changed-claim", "changed-result")
    constraint = "CONSTRAINT" if deferred else ""
    timing = "DEFERRABLE INITIALLY DEFERRED" if deferred else ""
    assert not pooled_sweep or (reserved_sink and not expired and not exhaust and not migrate)
    assert inbox_fault is None or (reserved_sink and inbox_fault in (
        "claim", "success", "reject", "wire", "schedule", "confirmed", "deadline", "age", "parent"))
    assert late_proof is None or (late_proof in ("pending", "leased") and proof_mode and reserved_sink)
    assert not catch_full or (capacity in (256, 4096) and not callback and not reserved_sink)
    assert inbox_stop is None or (inbox_stop in ("success", "reject") and cancel and reserved_sink and not callback)
    assert not compete or (reserved_sink and not callback and capacity == 256 and not pending_reserve)
    assert not mixed or (reserved_sink and not callback and capacity in (256, 4096))
    exit_fault = settle_wait in SETTLEMENT_EXIT_FAULTS
    assert not exit_fault or reserved_sink
    pooled = late_proof or pooled_sweep or exit_fault
    decision_fault = exit_fault or settle_wait in ("changed-result", "changed-schedule", "changed-claim", "concurrent-result")
    trace = (callback or reserved_sink) and (migrate or cancel or late_proof is not None or decision_fault or inbox_fault is not None)
    original_trace_id = "1" * 32
    original_trace = f"00-{original_trace_id}-{'2' * 16}-00" if trace else None
    other_trace = f"00-{'a' * 32}-{'b' * 16}-00" if trace else None
    with ExitStack() as stack:
        sender_db, sender_sql = stack.enter_context(database("outbox"))
        if callback:
            for migration in ("V034__sender_query_command_intent.sql", "V035__sender_query_dispatch.sql",
                              "V036__sender_command_trace.sql"):
                sender_sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        receiver_db, receiver_sql = stack.enter_context(database("receiver"))
        target_db, target_sql = stack.enter_context(database("receiver")) if migrate else (receiver_db, receiver_sql)
        failure_schema = (ROOT / "neton-durable/sql/postgresql/V033__async_result_failure.sql").read_text()
        trace_schema = (ROOT / "neton-durable/sql/postgresql/V037__callback_inbox_trace.sql").read_text()
        binding_schema = (ROOT / "neton-durable/sql/postgresql/V044__async_inbox_result_binding.sql").read_text()
        terminal_fence = (ROOT / "neton-durable/sql/postgresql/V045__async_inbox_result_terminal_fence.sql").read_text()
        reservation_schema = (ROOT / "neton-durable/sql/postgresql/V048__async_result_reservation_capacity.sql").read_text()
        invalid_schema = (ROOT / "neton-durable/sql/postgresql/V046__async_result_invalid_envelope.sql").read_text()
        audit_schema = (ROOT / "neton-durable/sql/postgresql/V047__async_result_recovery_audit.sql").read_text()
        for sql in ((receiver_sql, target_sql) if migrate else (receiver_sql,)):
            sql((ROOT / "neton-durable/sql/postgresql/V032__async_result_outbox.sql").read_text())
            sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
        receiver_sql(failure_schema)
        receiver_sql(trace_schema)
        if reserved_sink:
            receiver_sql(binding_schema)
            receiver_sql(terminal_fence)
            receiver_sql(reservation_schema)
        if corrupt and corrupt != "legacy":
            receiver_sql(invalid_schema)
        if proof_mode or exit_fault:
            receiver_sql(audit_schema)
        if pooled:
            for migration in ("V057__async_result_outstanding_pool.sql", "V075__result_pool_checked_release.sql"):
                receiver_sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
            receiver_sql("""
                INSERT INTO nd_async_result_pool VALUES ('outcomes',1);
                INSERT INTO nd_async_result_pool_member VALUES ('dc03','local','orders','ledger','outcomes');
            """)
            if late_proof:
                receiver_sql("INSERT INTO receipt_gate VALUES (3);")
        token, push_token, status_token = (secrets.token_hex(32) for _ in range(3))
        def boot_sender():
            with patch.dict("os.environ", {
                "DC03_RESULT_PEER_LEDGER": "http://127.0.0.1:1",
                "DC03_RESULT_PEER_AUDIT": "http://127.0.0.1:1",
                "DC03_RESULT_PUSH_TOKEN_LEDGER": push_token,
                "DC03_EXPORT_RESULT_TRACE": "1" if trace else "0",
            }):
                return start(stack, binary, "outbox", sender_db, token)
        sender_process, sender = boot_sender()
        def exported_result_spans():
            status, body = request(sender, "/fixture/result-route-exports", token=token)
            expect(status, 200)
            rows = json.loads(body)
            for trace_id, request_id in rows:
                assert re.fullmatch(r"[0-9a-f]{32}", trace_id)
                assert re.fullmatch(r"[0-9a-f]{16}", request_id)
            return rows
        if trace:
            expect(request(sender, "/fixture/result-route-exports", token=push_token)[0], 401)
            expect(exported_result_spans(), [])
        def completed_attempts(process):
            return re.findall(r"^RESULT_ATTEMPT_END (\w+) (\d+) (\S+) (\S+)$", process_log(process.pid), re.MULTILINE)
        def completed_lookups(process):
            return re.findall(r"^RESULT_LOOKUP_END (\w+) \d+$", process_log(process.pid), re.MULTILINE)
        def effect_spans(process):
            rows = re.findall(r"^INBOX_EFFECT_LOG (.+)$", process_log(process.pid), re.MULTILINE)
            spans = []
            for row in rows:
                match = re.fullmatch(rf"{original_trace_id} ([0-9a-f]{{16}})", row)
                assert match and int(match[1], 16), row
                spans.append(match[1])
            return spans
        interrupted = []
        expiry = int(receiver_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        amount = 13 if inbox_fault == "reject" else 7
        canonical = b'["neton-command-callback-v1", "credit", 1, "7"]' if callback else f"credit:v1:{amount}".encode()
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="result-dispatch", invocationId="result-dispatch",
                        requestDigest=hashlib.sha256(canonical).hexdigest())
        status, body = request(sender, "/outbox/results/register", json.dumps(dict(
            key="auto-result", retentionUntil=expiry + 600, targets=[dict(identity=identity, acceptUntil=expiry)])), token)
        expect(status, 200)
        operation = body.decode()
        wake = threading.Event()
        timeout_reply = threading.Event()
        second_ack = threading.Event()
        first_push = threading.Event()
        forward_push = threading.Event()
        corrupt_proof = threading.Event()
        corrupt_terminal = threading.Event()
        hold_proof = threading.Event()
        proof_waiting = threading.Event()
        release_proof = threading.Event()
        policy_token = uuid.uuid4().hex
        observations = queue.Queue()
        lock = threading.Lock()
        wires = []
        trace_headers = []

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                try:
                    expect(self.headers["Authorization"], "Bearer " + push_token)
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    if self.path == "/proof":
                        for header in ("traceparent", "tracestate", "baggage"):
                            expect(self.headers[header], None)
                        status, body = request(sender, "/outbox/results/proof", raw, push_token)
                        if status == 200 and hold_proof.is_set():
                            proof_waiting.set()
                            assert release_proof.wait(5), "timed out waiting to release authoritative RESULT proof"
                        if status == 200 and (corrupt_proof.is_set() or corrupt_terminal.is_set()):
                            invalid = json.loads(body)
                            if corrupt_proof.is_set():
                                invalid["result"]["operationId"] = str(uuid.uuid4())
                            else:
                                invalid["result"]["receipt"]["result"] = "not-the-persisted-terminal"
                            body = json.dumps(invalid).encode()
                        self.send_response(status)
                        self.send_header("Content-Length", str(len(body)))
                        self.end_headers()
                        self.wfile.write(body)
                        return
                    expect(self.path, "/result")
                    with lock:
                        wires.append(raw)
                        trace_headers.append(self.headers["traceparent"])
                        attempt = len(wires)
                    expect(self.headers["tracestate"], None)
                    expect(self.headers["baggage"], None)
                    if proof_mode and attempt == 1:
                        first_push.set()
                        expect(forward_push.wait(8), True)
                    status, acknowledgment = request(sender, "/outbox/results/observe", raw, push_token,
                                                     traceparent=self.headers["traceparent"])
                    expect(status, 200)
                    expect(json.loads(acknowledgment), dict(protocolVersion=1, result=json.loads(raw)))
                    observations.put(raw)
                    if late_proof and attempt == 2:
                        assert second_ack.wait(8), "second ACK was not released"
                    elif settle_wait or send_cutoff:
                        release = wake if attempt == 1 else second_ack
                        assert release.wait(8), "settlement test did not release its ACK"
                        if attempt == 1 and settle_wait in ("changed-schedule", "closed-retry"):
                            self.close_connection = True
                            return
                    elif attempt == 1 and not (capacity or gate_timeout or preflight or inbox_fault or fairness):
                        wake.wait(8)
                        self.close_connection = True
                        return
                    if exhaust:
                        if attempt == 2:
                            timeout_reply.wait(12)
                            self.close_connection = True
                            return
                        if attempt == 3:
                            self.close_connection = True
                            return
                        if attempt == 4:
                            acknowledgment = b"not a valid ACK"
                        else:
                            wrong = json.loads(acknowledgment)
                            wrong["result"]["operationId"] = "wrong-operation"
                            acknowledgment = json.dumps(wrong).encode()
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
        stack.callback(timeout_reply.set)
        stack.callback(second_ack.set)
        stack.callback(forward_push.set)

        cutoff = None

        def boot(uri=receiver_db, changed_binding=False, legacy_sink=False, operation_pin=None, pause_claim=False,
                 pause_effect=False, untraced=False):
            with patch.dict("os.environ", {
                "DC03_ASYNC_RESULT_URL": f"http://127.0.0.1:{relay.server_port}/result",
                "DC03_ASYNC_RESULT_TOKEN": push_token,
                "DC03_ASYNC_RESULT_OPERATION": str(uuid.uuid4()) if changed_binding else (operation_pin or operation),
                "DC03_ASYNC_RESULT_DEADLINE": str(cutoff if send_cutoff else (expiry - 1 if changed_binding else expiry + 600)),
                "DC03_ASYNC_RESULT_STATUS_TOKEN": status_token,
                "DC03_RECEIVER_RESULT_TRACE": "1" if trace and not legacy_sink and not untraced else "0",
                "DC03_RESULT_ATTEMPT_DIAGNOSTICS": "1" if trace or exhaust else "0",
                "DC03_RESULT_AMBIENT_LOG": "1" if trace or exhaust else "0",
                "DC03_CATCH_RESULT_FULL": "1" if catch_full else "0",
                "DC03_RESULT_CANCEL_FIXTURE": "1" if cancel or proof_mode or pause_claim else "0",
                "DC03_RESULT_PREFLIGHT_GATE": "1" if pause_claim else "0",
                "DC03_RESULT_RETRY_GATE": "1" if late_proof else "0",
                "DC03_INBOX_CANCEL_FIXTURE": "1" if pause_effect else "0",
                "DC03_ASYNC_RESERVE_RESULT": "1" if reserved_sink and not legacy_sink else "0",
            } | ({"DC03_ASYNC_RESULT_POOL": "outcomes"} if pooled else {}) |
                ({"DC03_RESULT_HTTP_TIMEOUT_MS": "1000"} if client_timeout else {}) |
                ({"DC03_ASYNC_RESULT_PROOF_URL": f"http://127.0.0.1:{relay.server_port}/proof",
                  "DC03_RESULT_POLICY_TOKEN": policy_token} if proof_mode else {}) |
                ({"DC03_CALLBACK_COMMAND": "1", "DC03_CALLBACK_COMMAND_INVOCATION": identity["invocationId"]} if callback else {})):
                return start(stack, binary, "receiver", uri, token, async_inbox=not callback,
                             async_reject=inbox_stop == "reject" or inbox_fault in ("claim", "reject"))

        def cutover(stage, schema_conflict=False):
            result = subprocess.run([binary, f"--{stage}-result-cutover"], check=not schema_conflict, timeout=30,
                                    capture_output=schema_conflict, text=schema_conflict,
                                    env=dict(os.environ, DC03_INBOX_SOURCE=receiver_db, DC03_INBOX_TARGET=target_db))
            if schema_conflict and (result.returncode == 0 or "neton.durable.MigrationBatchConflict" not in result.stderr):
                raise AssertionError(f"Expected migration to reject the older target schema: {result.stderr!r}")

        def next_wire():
            try:
                value = observations.get(timeout=12)
            except queue.Empty as error:
                inbox = receiver_sql("SELECT result IS NOT NULL,rejection IS NOT NULL FROM nd_async_inbox "
                                     "WHERE message_id='result-dispatch';")
                outbox = receiver_sql("SELECT state,attempts,count(*) FROM nd_async_result_outbox GROUP BY 1,2;")
                raise AssertionError(f"No RESULT observed; Inbox={inbox!r}, Outbox={outbox!r}") from error
            if isinstance(value, Exception):
                raise value
            return value

        def summary(port, auth=status_token):
            return request(port, "/async/delivery-summary", token=auth)

        def expect_summary(port, pending=0, leased=0, confirmed=0, attention=0, min_age=0, awaiting=0):
            status, payload = summary(port)
            expect(status, 200)
            data = json.loads(payload)
            age = data.pop("oldestUnconfirmedAgeMillis", None)
            expect(data.pop("awaitingResult", 0), awaiting)
            expect(data, dict(pending=pending, leased=leased, confirmed=confirmed, needsAttention=attention))
            if pending or leased or attention:
                assert type(age) is int and age >= min_age, age
            else:
                expect(age, None)
            return age

        if fairness:
            trigger = ("CONSTRAINT TRIGGER suppress_result_claim AFTER UPDATE ON nd_async_result_outbox "
                       "DEFERRABLE INITIALLY DEFERRED" if fairness == "deferred" else
                       "TRIGGER suppress_result_claim BEFORE UPDATE OF state ON nd_async_result_outbox")
            ids = [f"00000000-0000-4000-8000-{n:012d}" for n in range(1, 5 if sweep_fairness else 4)]
            pushes = []
            for index, rid in enumerate(ids):
                command, op = identity, operation
                if index:
                    key = f"fair-result-{index}"
                    command = dict(identity, messageId=key, invocationId=key)
                    status, body = request(sender, "/outbox/results/register", json.dumps(dict(
                        key=key, retentionUntil=expiry + 600,
                        targets=[dict(identity=command, acceptUntil=expiry)])), token)
                    expect(status, 200)
                    op = body.decode()
                pushes.append(dict(operationId=op, receipt=dict(
                    identity=command, receiptId=rid, state="SUCCEEDED", result="credited:7")))

            # Insert in reverse order with one timestamp so receipt_id alone breaks the tie.
            receiver_sql("""
                WITH items AS (
                    SELECT item, (item->'receipt'->>'receiptId')::uuid AS rid,
                           item->'receipt'->'identity' AS ident
                    FROM jsonb_array_elements(:'pushes'::jsonb) AS x(item)
                ), terminals AS (
                    INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,
                        invocation_id,digest,accept_until,receipt_id,payload,result)
                    SELECT 'dc03','local','orders','ledger',ident->>'messageId',ident->>'invocationId',
                           ident->>'requestDigest',:'expiry',rid,'credit:v1:7','credited:7' FROM items
                    RETURNING receipt_id
                )
                INSERT INTO nd_async_result_outbox(receipt_id,namespace,tenant,source_id,target_id,
                    wire,send_until,next_attempt_at,attempts)
                SELECT rid,'dc03','local','orders','ledger',item::text,:'deadline',statement_timestamp(),
                       CASE WHEN rid < :'first_live'::uuid THEN 8 ELSE 0 END
                FROM items JOIN terminals ON receipt_id=rid ORDER BY rid DESC;
                CREATE SEQUENCE first_blocked;
                CREATE SEQUENCE second_blocked;
                CREATE TABLE claim_log(receipt_id uuid, both_seen boolean);
                CREATE FUNCTION suppress_result_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO claim_log SELECT NEW.receipt_id,a.is_called AND b.is_called
                        FROM first_blocked a CROSS JOIN second_blocked b;
                    IF NEW.receipt_id=TG_ARGV[0]::uuid THEN
                        PERFORM nextval('first_blocked');
                    ELSIF NEW.receipt_id=TG_ARGV[1]::uuid THEN
                        PERFORM nextval('second_blocked');
                    ELSE
                        RETURN NEW;
                    END IF;
                    IF TG_ARGV[2]='suppress' THEN RETURN NULL; END IF;
                    RAISE EXCEPTION 'fixture RESULT transition aborted';
                END $$;
                CREATE :trigger
                    FOR EACH ROW WHEN (NEW.state=:'phase' AND NEW.receipt_id<=:'through'::uuid)
                    EXECUTE FUNCTION suppress_result_claim(:'first', :'second', :'mode');
            """, pushes=json.dumps(pushes), expiry=expiry, deadline=expiry + 600, first=ids[0], second=ids[1],
                trigger=trigger, mode=fairness, phase="NEEDS_ATTENTION" if sweep_fairness else "LEASED",
                first_live=ids[3] if sweep_fairness else ids[0], through=ids[1] if sweep_fairness else ids[2])
            expect(receiver_sql("SELECT count(*),count(DISTINCT next_attempt_at) FROM nd_async_result_outbox;"),
                   f"{len(ids)}|1")
            if sweep_fairness:
                states = """SELECT receipt_id,state,attempts,coalesce(last_failure,'-'),
                                   lease_token IS NULL AND lease_until IS NULL
                            FROM nd_async_result_outbox ORDER BY receipt_id;"""
                pending = [f"{rid}|PENDING|8|-|t" for rid in ids[:3]]
                quarantined = [f"{rid}|NEEDS_ATTENTION|8|ATTEMPTS_EXHAUSTED|t" for rid in ids[:3]]
                confirmed = f"{ids[3]}|CONFIRMED|1|-|t"
                expect(receiver_sql(states), "\n".join(pending + [f"{ids[3]}|PENDING|0|-|t"]))
                worker, _ = boot()
                # Observe both outcomes together; neither dispatch nor quarantine has to finish first.
                partial = "\n".join(pending[:2] + [quarantined[2], confirmed])
                wait_for(lambda: receiver_sql(states), lambda rows: rows == partial,
                         f"healthy RESULT and third exhausted row progress despite {fairness} sweep faults")
                wait_for(lambda: receiver_sql("SELECT a.is_called,b.is_called FROM first_blocked a CROSS JOIN second_blocked b;"),
                         lambda seen: seen == "t|t", "both exhausted RESULT transitions intercepted")
                expect(receiver_sql("SELECT count(*) FROM claim_log;"), "0")
                expect(json.loads(next_wire()), pushes[3])
                expect(len(wires), 1)
                receiver_sql("DROP TRIGGER suppress_result_claim ON nd_async_result_outbox;")
                final = "\n".join(quarantined + [confirmed])
                wait_for(lambda: receiver_sql(states), lambda rows: rows == final,
                         "same RESULT worker quarantined both remaining exhausted rows")
                expect(worker.poll(), None)
                expect(receiver_sql("SELECT count(*) FROM claim_log;"), "0")
                expect(list(map(json.loads, wires)), [pushes[3]])
                expect(sender_sql("SELECT receipt_id,state,result FROM nd_remote_result;"),
                       f"{ids[3]}|SUCCEEDED|credited:7")
                print(f"DC-05 RESULT sweep fairness PASS ({fairness}): three quarantines and one delivery")
                return

            states = """SELECT receipt_id,state,attempts,lease_token IS NULL,lease_until IS NULL
                        FROM nd_async_result_outbox ORDER BY receipt_id;"""
            worker, _ = boot()
            expect(json.loads(next_wire()), pushes[2])
            wait_for(lambda: receiver_sql(states), lambda rows: rows ==
                     f"{ids[0]}|PENDING|0|t|t\n{ids[1]}|PENDING|0|t|t\n{ids[2]}|CONFIRMED|1|t|t",
                     "third RESULT confirmed while both older claims remain suppressed")
            # The sequences survive rollback, but neither rejected claim may commit its log row.
            expect(receiver_sql("SELECT receipt_id,both_seen FROM claim_log;"), f"{ids[2]}|t")
            expect(sender_sql("SELECT receipt_id FROM nd_remote_result;"), ids[2])
            expect(len(wires), 1)
            receiver_sql("DROP TRIGGER suppress_result_claim ON nd_async_result_outbox;")
            confirmed = "\n".join(f"{rid}|CONFIRMED|1|t|t" for rid in ids)
            wait_for(lambda: receiver_sql(states), lambda rows: rows == confirmed, "same RESULT worker drained all rows")
            expect(worker.poll(), None)
            expect(sorted(map(json.loads, wires), key=lambda push: push["receipt"]["receiptId"]), pushes)
            expect(sender_sql("SELECT receipt_id,state,result FROM nd_remote_result ORDER BY receipt_id;"),
                   "\n".join(f"{rid}|SUCCEEDED|credited:7" for rid in ids))
            print(f"DC-05 RESULT fairness PASS ({fairness}): two failed claims, third confirmed, same worker delivered each once")
            return

        if capacity:
            # Seed occupancy without making the filler records eligible for dispatch.
            receiver_sql("""
                WITH slots AS (
                    INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,
                        invocation_id,digest,accept_until,payload,result)
                    SELECT 'dc03','local','orders','ledger','fixture-'||n,'fixture-'||n,
                           repeat('f',64),floor(extract(epoch FROM clock_timestamp()))::bigint+3600,
                           'fixture','fixture'
                    FROM generate_series(1,CAST(:'slots' AS integer)) AS n
                    RETURNING receipt_id,namespace,tenant,source_id,target_id,accept_until
                )
                INSERT INTO nd_async_result_outbox(receipt_id,namespace,tenant,source_id,target_id,
                    wire,send_until,next_attempt_at,state)
                SELECT receipt_id,namespace,tenant,source_id,target_id,'{}',accept_until,
                       to_timestamp(accept_until),:'filler_state' FROM slots;
            """, slots=capacity - int(pending_reserve or compete or mixed),
                 filler_state="CONFIRMED" if capacity == 4096 else "PENDING")
            if pending_reserve:
                receiver_sql("""
                    INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,
                        accept_until,payload,owner_token,owner_until)
                    VALUES ('dc03','local','orders','ledger','fixture-reservation','fixture-reservation',
                        repeat('a',64),:'expiry','fixture',gen_random_uuid(),clock_timestamp()+interval '1 hour');
                """, expiry=expiry)
            receiver_sql("""
                CREATE SEQUENCE capacity_business_attempt;
                CREATE FUNCTION witness_capacity_attempt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM nextval('capacity_business_attempt');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER witness_capacity_attempt BEFORE UPDATE ON ledger
                    FOR EACH ROW EXECUTE FUNCTION witness_capacity_attempt();
            """)
        accept_path = "/command/accept" if callback else "/async/accept"
        wire = (dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=expiry, payload="7",
                     kind="COMMAND", replyMode="CALLBACK", callbackOperationId=operation)
                if callback else dict(identity=identity, amount=amount, expiresAt=expiry))
        if mixed:
            unbound = dict(identity, invocationId="unbound-result", messageId="unbound-result")
            status, second = request(sender, "/outbox/results/register", json.dumps(dict(
                key="unbound-result", retentionUntil=expiry + 600,
                targets=[dict(identity=unbound, acceptUntil=expiry)])), token)
            expect(status, 200)
            legacy_wire = json.dumps(dict(wire, identity=unbound))
            with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM receipt_gate FOR UPDATE;",
                                    "bound acceptance before dispatch"):
                receiver, port = boot()
                status, accepted = request(port, accept_path, json.dumps(wire), token)
                expect(status, 202)
                reserved_id = json.loads(accepted)["receiptId"]
                receiver_sql("""
                    UPDATE nd_async_inbox SET owner_token=gen_random_uuid(),owner_until=clock_timestamp()+interval '1 hour'
                    WHERE receipt_id=:'id';
                """, id=reserved_id)
            stop(receiver)
            legacy, port = boot(legacy_sink=True, operation_pin=second.decode())
            status, accepted = request(port, accept_path, legacy_wire, token)
            expect(status, 202)
            legacy_id = json.loads(accepted)["receiptId"]
            wait_for(lambda: process_log(legacy.pid), lambda log: "ASYNC_INBOX_WORKER_PAUSED" in log,
                     "legacy business transaction rejected by reserved capacity")
            expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), str(capacity - 1))
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(request(port, "/async/result", legacy_wire, token), (202, accepted))
            expect(len(wires), 0)
            stop(legacy)
            receiver_sql("""
                UPDATE nd_async_inbox SET owner_token=gen_random_uuid(),owner_until=clock_timestamp()+interval '1 hour'
                WHERE receipt_id=:'id';
            """, id=legacy_id)
            receiver_sql("UPDATE nd_async_inbox SET owner_token=NULL,owner_until=NULL WHERE receipt_id=:'id';",
                         id=reserved_id)
            receiver, _ = boot()
            expect(json.loads(next_wire())["receipt"]["receiptId"], reserved_id)
            wait_for(lambda: receiver_sql("SELECT state FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=reserved_id),
                     lambda state: state == "CONFIRMED", "reserved RESULT must complete using its own slot")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            stop(receiver)
            if capacity == 4096:
                receiver_sql("DELETE FROM nd_async_result_outbox WHERE receipt_id=(SELECT receipt_id FROM nd_async_inbox "
                             "WHERE message_id='fixture-1') AND state='CONFIRMED';")
            receiver_sql("UPDATE nd_async_inbox SET owner_token=NULL,owner_until=NULL WHERE receipt_id=:'id';", id=legacy_id)
            _, port = boot(legacy_sink=True, operation_pin=second.decode())
            expect(json.loads(next_wire())["receipt"]["receiptId"], legacy_id)
            wait_for(lambda: receiver_sql("SELECT state FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=legacy_id),
                     lambda state: state == "CONFIRMED", "legacy RESULT resumes once space is available")
            expect(request(port, "/async/result", legacy_wire, token)[0], 200)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "14|2")
            expect(sender_sql("SELECT count(*) FROM nd_remote_result WHERE state='SUCCEEDED';"), "2")
            expect(len(wires), 2)
            print(f"DC-18 RESULT mixed producer PASS ({capacity} rows): legacy worker cannot consume the bound slot")
            return
        if preflight:
            receiver_sql("INSERT INTO receipt_gate VALUES (2);")
            receiver, port = boot(pause_claim=True)
            with ExitStack() as migration:
                with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM receipt_gate WHERE id=2 FOR UPDATE;",
                                        "committed RESULT before preflight") as blocked:
                    status, body = request(port, accept_path, json.dumps(wire), token)
                    expect(status, 202)
                    receipt = json.loads(body)["receiptId"]
                    blocked(1)
                    stored = receiver_sql("SELECT wire FROM nd_async_result_outbox WHERE state='LEASED' AND attempts=1;")
                    expect(json.loads(stored)["receipt"]["receiptId"], receipt)
                    migration.enter_context(_hold_fixture_lock(receiver_sql, """
                        SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
                            'neton-inbox-v1','dc03','local','orders','ledger')::text,0));
                    """.strip(), "Inbox migration after RESULT claim"))
                wait_for(lambda: "RESULT_DISPATCH_FENCED" in process_log(receiver.pid), bool,
                         "RESULT worker rechecks authority after claim")
                expect(request(port, "/fixture/result-worker/stop", "", status_token), (200, b"stopped"))
                expect(wires, [])
                expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
                expect(receiver_sql("SELECT state,attempts,lease_until>clock_timestamp() FROM nd_async_result_outbox;"),
                       "LEASED|1|t")
            stop(receiver)
            receiver_sql("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second';")
            _, restarted = boot()
            expect(next_wire(), stored.encode())
            wait_for(lambda: receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                     lambda value: value == "CONFIRMED|2", "RESULT resumes on the original lease identity")
            expect_summary(restarted, confirmed=1)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(len(wires), 1)
            print("DC-05/DC-47 RESULT PASS: migration after claim fences I/O; restart sends the original receipt once")
            return
        if inbox_fault:
            receiver_sql("""
                CREATE SEQUENCE inbox_write_witness;
                CREATE FUNCTION change_inbox_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_ARGV[0]='claim' AND NEW.owner_token IS NOT NULL THEN
                        NEW.payload := 'credit:v1:8';
                    ELSIF TG_ARGV[0]='reject' AND NEW.rejection IS NOT NULL THEN
                        NEW.rejection := 'WRONG_POLICY';
                    ELSIF TG_ARGV[0]='success' AND NEW.result IS NOT NULL THEN
                        NEW.result := 'incorrect';
                    ELSIF TG_ARGV[0]='age' AND NEW.result IS NOT NULL THEN
                        NEW.received_at := NEW.received_at + interval '1 microsecond';
                    ELSIF TG_ARGV[0]='parent' AND NEW.result IS NOT NULL THEN
                        NEW.receiver_parent_span_id := CASE WHEN NEW.receiver_parent_span_id=repeat('a',16)
                            THEN repeat('b',16) ELSE repeat('a',16) END;
                    ELSIF TG_ARGV[0] IN ('wire','schedule','confirmed','deadline') AND NEW.result IS NOT NULL THEN
                        UPDATE nd_async_result_outbox SET
                            send_until=CASE WHEN TG_ARGV[0]='deadline' THEN send_until-1 ELSE send_until END,
                            wire=CASE WHEN TG_ARGV[0]='wire' THEN '{}' ELSE wire END,
                            next_attempt_at=CASE WHEN TG_ARGV[0]='schedule' THEN clock_timestamp()+interval '1 day'
                                                 ELSE next_attempt_at END,
                            state=CASE WHEN TG_ARGV[0]='confirmed' THEN 'CONFIRMED' ELSE state END
                        WHERE receipt_id=NEW.receipt_id;
                        IF NOT FOUND THEN RAISE EXCEPTION 'missing result'; END IF;
                    ELSE
                        RETURN NEW;
                    END IF;
                    PERFORM nextval('inbox_write_witness');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER zz_change_inbox_write BEFORE UPDATE ON nd_async_inbox
                    FOR EACH ROW EXECUTE FUNCTION change_inbox_write(:'fault');
            """, fault=inbox_fault)
        if settle_wait == "changed-claim":
            receiver_sql("""
                CREATE SEQUENCE fixture_claim_witness;
                CREATE FUNCTION change_claim_result() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_async_inbox SET result='incorrect' WHERE receipt_id=NEW.receipt_id;
                    PERFORM nextval('fixture_claim_witness');
                    RETURN NEW;
                END $$;
                CREATE :kind TRIGGER change_claim_result AFTER UPDATE ON nd_async_result_outbox :timing
                    FOR EACH ROW WHEN (NEW.state='LEASED') EXECUTE FUNCTION change_claim_result();
            """, kind=constraint, timing=timing)
        if send_cutoff:
            # Set the actual sink deadline instead of rewriting its durable intent in a trigger.
            cutoff = int(receiver_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+5;"))
        receiver, port = boot(pause_effect=bool(inbox_stop))
        if late_proof == "leased":
            # A blocked idle scan must not make V057 reject the first canonical receipt.
            with _hold_fixture_lock(receiver_sql, """
                LOCK TABLE nd_async_result_outbox IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();
            """.strip(), "empty RESULT poll") as blocked:
                blocked(1)
                expect(receiver_sql("""
                    SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                      AND wait_event_type='Lock' AND query LIKE '%nd_async_result_outbox%'
                      AND query NOT LIKE '%LIMIT 0%';
                """), "1")
                expect(receiver_sql("""
                    SELECT pg_try_advisory_xact_lock(hashtextextended(jsonb_build_array(
                        'neton-result-outbox-v1','dc03','local','orders','ledger')::text,0));
                """), "t")
        if compete:
            other_id = dict(identity, messageId="result-competitor", invocationId="result-competitor")
            second_status, second_operation = request(sender, "/outbox/results/register", json.dumps(dict(
                key="auto-result-competitor", retentionUntil=expiry + 600,
                targets=[dict(identity=other_id, acceptUntil=expiry)])), token)
            expect(second_status, 200)
            competitor, other_port = boot(operation_pin=second_operation.decode())
            inputs = ((port, operation, wire), (other_port, second_operation.decode(), dict(wire, identity=other_id)))

            def accept(index, selected_port=None):
                initial_port, _, payload = inputs[index]
                return request(selected_port or initial_port, accept_path, json.dumps(payload), token)

            with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM ledger FOR UPDATE;",
                                    "business effect must not free the final slot"):
                with ThreadPoolExecutor(max_workers=2) as pool:
                    with _hold_fixture_lock(receiver_sql, """
                        SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
                            'neton-result-outbox-v1','dc03','local','orders','ledger')::text,0));
                    """.strip(), "two canonical reservations competing for the final slot") as blocked:
                        jobs = [pool.submit(accept, index) for index in range(2)]
                        blocked(2)
                    replies = [job.result(timeout=8) for job in jobs]
                expect(sorted(code for code, _ in replies), [202, 503])
                winner = next(index for index, (code, _) in enumerate(replies) if code == 202)
                loser = 1 - winner
                expect(replies[loser], (503, b"RESULT_CAPACITY"))
                _, winner_operation, winner_payload = inputs[winner]
                _, loser_operation, loser_payload = inputs[loser]
                winner_receipt = json.loads(replies[winner][1])["receiptId"]
                expect(receiver_sql("SELECT receipt_id,result_operation_id FROM nd_async_inbox WHERE result IS NULL;"),
                       f"{winner_receipt}|{winner_operation}")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                expect(len(wires), 0)
                expect_summary(port, pending=255, awaiting=1)
                alias = dict(winner_payload, identity=dict(winner_payload["identity"], messageId="winner-alias"))
                expect(request(other_port, accept_path, json.dumps(alias), token)[0], 202)
                expect_summary(other_port, pending=255, awaiting=1)

            def confirm(operation_id, payload, expected_receipt):
                pushed = json.loads(next_wire())
                expect((pushed["operationId"], pushed["receipt"]["identity"], pushed["receipt"]["receiptId"]),
                       (operation_id, payload["identity"], expected_receipt))
                wait_for(lambda: receiver_sql(
                    "SELECT state,attempts FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=expected_receipt),
                    lambda value: value == "CONFIRMED|1", "the reserved result confirms once")

            confirm(winner_operation, winner_payload, winner_receipt)
            expect_summary(port, pending=255, confirmed=1)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            stop(receiver)
            stop(competitor)
            _, restarted = boot(operation_pin=loser_operation)
            expect(request(restarted, "/async/result", json.dumps(loser_payload), token), (404, b"UNKNOWN"))
            status, accepted = accept(loser, restarted)
            expect(status, 202)
            loser_receipt = json.loads(accepted)["receiptId"]
            confirm(loser_operation, loser_payload, loser_receipt)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "14|2")
            expect(sender_sql("SELECT count(*) FROM nd_remote_result WHERE state='SUCCEEDED';"), "2")
            expect(len(wires), 2)
            expect_summary(restarted, pending=255, confirmed=2)
            print("DC-18 ASYNC RESULT concurrency PASS: two instances share the last reservation; original rejected key recovers")
            print("DC-18/N12-05 ASYNC RESULT reservation summary PASS: two instances see one awaiting canonical receipt, alias takes no slot")
            return
        if (callback or reserved_sink) and capacity:
            body = json.dumps(wire)
            lookup_path = "/command/query" if callback else "/async/result"
            if reserved_sink:
                beyond_send = json.dumps(dict(wire, expiresAt=expiry + 601))
                expect(request(port, accept_path, beyond_send, token)[0], 400)
            expect(request(port, accept_path, body, token), (503, b"RESULT_CAPACITY"))
            expect(request(port, lookup_path, body, token), (404, b"UNKNOWN"))
            expect(receiver_sql("SELECT count(*) FROM nd_async_inbox WHERE message_id='result-dispatch';"), "0")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(receiver_sql("SELECT is_called FROM capacity_business_attempt;"), "f")
            expect(len(wires), 0)
            fixture = "WHERE receipt_id=(SELECT receipt_id FROM nd_async_inbox WHERE message_id='fixture-1')"
            if pending_reserve:
                expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox WHERE state<>'CONFIRMED';"), "255")
                receiver_sql("DELETE FROM nd_async_inbox WHERE message_id='fixture-reservation';")
            elif capacity == 4096:
                expect(receiver_sql("DELETE FROM nd_async_result_outbox " + fixture + " RETURNING state;"), "CONFIRMED")
            else:
                receiver_sql("UPDATE nd_async_result_outbox SET state='CONFIRMED' " + fixture)
            status, accepted = request(port, accept_path, body, token)
            expect(status, 202)
            receipt = json.loads(accepted)["receiptId"]
            expect(json.loads(next_wire())["receipt"]["receiptId"], receipt)
            wait_for(lambda: receiver_sql("""
                SELECT state,attempts FROM nd_async_result_outbox WHERE receipt_id=:'id';
            """, id=receipt), lambda value: value == "CONFIRMED|1", "reserved original RESULT confirms")
            stop(receiver)
            _, restarted = boot()
            with _hold_fixture_lock(receiver_sql, """
                SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
                    'neton-result-outbox-v1','dc03','local','orders','ledger')::text,0));
            """.strip(), "existing CALLBACK must not wait for a new slot"):
                replay_status, replay = request(restarted, accept_path, body, token)
                expect(replay_status, 200)
                expect(json.loads(replay)["receiptId"], receipt)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(len(wires), 1)
            lane = "CALLBACK" if callback else "ASYNC RESULT"
            print(f"DC-18 {lane} admission PASS ({capacity} rows): no 202 without capacity; original key completes and replays")
            if pending_reserve:
                print(f"DC-18 {lane} reservation PASS: a pending canonical receipt occupies the last future RESULT slot")
            return
        if callback:
            if trace:
                expect(request(port, accept_path, json.dumps(wire), traceparent=other_trace)[0], 401)
            wrong = dict(wire, callbackOperationId="00000000-0000-4000-8000-000000000000")
            expect(request(port, accept_path, json.dumps(wrong), token)[0], 400)
            wrong = dict(wire, identity=dict(identity, invocationId="unregistered"))
            expect(request(port, accept_path, json.dumps(wrong), token)[0], 400)
            expect(receiver_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
            with patch.dict("os.environ", {
                "DC03_CALLBACK_COMMAND_ENQUEUE": "1", "DC03_COMMAND_SCOPE": "dc03",
                "DC03_QUERY_DISPATCH_URL": f"http://127.0.0.1:{port}/command/accept",
                "DC03_QUERY_COMMAND_TOKEN": token,
            }):
                _, callback_sender = start(stack, binary, "outbox", sender_db, token,
                                           trace={"PROPAGATE": "1"} if trace else None)
            attach = json.dumps(dict(operationId=operation, commands=[wire]))
            expect(request(callback_sender, "/outbox/callback-commands", attach, token, traceparent=original_trace),
                   (200, operation.encode()))
            expect(request(callback_sender, "/outbox/callback-commands", attach, token, traceparent=other_trace),
                   (200, operation.encode()))
            wrong_wire = dict(wire, payload="8")
            wrong_attach = json.dumps(dict(operationId=operation, commands=[wrong_wire]))
            expect(request(callback_sender, "/outbox/callback-commands", wrong_attach, token), (409, b"ID_CONFLICT"))
            wait_for(lambda: receiver_sql("SELECT count(*) FROM nd_async_inbox;"),
                     lambda value: value == "1", "automatic CALLBACK command delivery")
            status, body = request(port, "/command/query", json.dumps(wire), token)
            if status not in (200, 202):
                raise AssertionError(f"Expected accepted CALLBACK receipt, got {status}: {body!r}")
        elif gate_timeout:
            with _hold_fixture_lock(receiver_sql, """
                SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
                    'neton-result-outbox-v1','dc03','local','orders','ledger')::text,0));
            """.strip(), "RESULT enqueue gate timeout") as blocked:
                status, body = request(port, accept_path, json.dumps(wire), token)
                expect(status, 202)
                blocked(1)
                wait_for(lambda: "ASYNC_INBOX_WORKER_PAUSED" in process_log(receiver.pid), bool,
                         "worker observes the RESULT queue lock timeout while the lock remains held")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                expect(receiver_sql("SELECT result IS NULL,rejection IS NULL FROM nd_async_inbox;"), "t|t")
                expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
                expect(request(port, accept_path, json.dumps(wire), token), (202, body))
        else:
            if trace:
                expect(request(port, accept_path, json.dumps(wire), traceparent=other_trace)[0], 401)
                expect(receiver_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
            if migrate and not proof_mode and not corrupt:
                receiver_sql("""
                    CREATE SEQUENCE ingress_witness;
                    CREATE FUNCTION alter_ingress() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_ARGV[0]='missing' THEN
                            UPDATE nd_async_inbox SET receiver_trace_id=NULL,receiver_parent_span_id=NULL
                                WHERE receipt_id=NEW.receipt_id;
                        ELSIF TG_ARGV[0]='parent' THEN
                            UPDATE nd_async_inbox SET receiver_parent_span_id=CASE
                                WHEN receiver_parent_span_id=repeat('a',16) THEN repeat('b',16)
                                ELSE repeat('a',16) END WHERE receipt_id=NEW.receipt_id;
                        ELSE
                            UPDATE nd_async_inbox SET result='phantom' WHERE receipt_id=NEW.receipt_id;
                        END IF;
                        PERFORM nextval('ingress_witness');
                        RETURN NEW;
                    END $$;
                """)
                for mode in (("missing", "parent") if reserved_sink else ("terminal",)):
                    receiver_sql("""
                        ALTER SEQUENCE ingress_witness RESTART;
                        CREATE TRIGGER alter_ingress AFTER INSERT ON nd_async_inbox
                        FOR EACH ROW EXECUTE FUNCTION alter_ingress(:'mode');
                    """, mode=mode)
                    expect(request(port, accept_path, json.dumps(wire), token, traceparent=original_trace),
                           (503, b"UNKNOWN"))
                    expect(receiver_sql("SELECT is_called FROM ingress_witness;"), "t")
                    expect(receiver_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                    expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                    expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                    expect(wires, [])
                    receiver_sql("DROP TRIGGER alter_ingress ON nd_async_inbox;")
                    print(f"N12-05/DC-14 Inbox PASS: ingress fault {mode} rolled back")
            if reserved_sink and migrate and not proof_mode:
                receiver_sql("""
                    CREATE SEQUENCE binding_witness;
                    CREATE FUNCTION change_binding() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM nextval('binding_witness');
                        NEW.result_send_until := NEW.result_send_until+1;
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER zz_change_binding BEFORE UPDATE OF result_send_until ON nd_async_inbox
                    FOR EACH ROW EXECUTE FUNCTION change_binding();
                """)
                expect(request(port, accept_path, json.dumps(wire), token, traceparent=original_trace),
                       (503, b"RESULT_CAPACITY"))
                expect(receiver_sql("SELECT is_called FROM binding_witness;"), "t")
                expect(receiver_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                receiver_sql("DROP TRIGGER zz_change_binding ON nd_async_inbox;")
                with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM ledger FOR UPDATE;",
                                        "canonical RESULT accepted before the effect can commit") as blocked:
                    status, body = request(port, accept_path, json.dumps(wire), token, traceparent=original_trace)
                    expect(status, 202)
                    blocked(1)
                    expect(receiver_sql("SELECT result_operation_id,result_send_until,result IS NULL FROM nd_async_inbox;"),
                           f"{operation}|{expiry + 600}|t")
                    expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                    interrupted = effect_spans(receiver)
                    expect(len(interrupted), 1)
                    stop(receiver)
                    receiver, port = boot(changed_binding=True, legacy_sink=True)
                    expect(request(port, accept_path, json.dumps(wire), token, traceparent=other_trace), (status, body))
                wait_for(lambda: "ASYNC_INBOX_WORKER_PAUSED" in process_log(receiver.pid), bool,
                         "mismatched RESULT sink cannot commit the pending canonical receipt")
                stop(receiver)
                expect(receiver_sql("SELECT result IS NULL,rejection IS NULL FROM nd_async_inbox;"), "t|t")
                expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
                expect(len(wires), 0)
                legacy, _ = start(stack, binary, "receiver", receiver_db, token, async_inbox=True)
                wait_for(lambda: "ASYNC_INBOX_WORKER_PAUSED" in process_log(legacy.pid), bool,
                         "worker without a RESULT sink cannot commit the bound receipt")
                stop(legacy)
                expect(receiver_sql("SELECT result IS NULL,rejection IS NULL FROM nd_async_inbox;"), "t|t")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                receiver, port = boot(changed_binding=True)
                print("DC-23 ASYNC RESULT fence PASS: absent and mismatched sinks roll back before durable terminal or dispatch")
            else:
                status, body = request(port, accept_path, json.dumps(wire), token, traceparent=original_trace)
            expect(status, 202)
        receipt = json.loads(body)["receiptId"]

        if inbox_fault:
            wait_for(lambda: receiver_sql("SELECT is_called FROM inbox_write_witness;"),
                     lambda called: called == "t", "Inbox write intercepted")
            wait_for(lambda: "ASYNC_INBOX_WORKER_PAUSED" in process_log(receiver.pid), bool,
                     "changed Inbox write rolls back and reports failure")
            stop(receiver)
            expect(receiver_sql("""
                SELECT receipt_id,payload,result IS NULL,rejection IS NULL,owner_token IS NULL,
                       result_operation_id,receiver_trace_id FROM nd_async_inbox;
            """), f"{receipt}|credit:v1:{amount}|t|t|{'f' if inbox_fault == 'reject' else 't'}|{operation}|{original_trace_id}")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
            expect(wires, [])
            if inbox_fault == "parent":
                saved = receiver_sql("SELECT to_jsonb(i) FROM nd_async_inbox i;")
                receiver_sql("ALTER SEQUENCE inbox_write_witness RESTART;")
                replacement, _ = boot(untraced=True)
                wait_for(lambda: receiver_sql("SELECT is_called FROM inbox_write_witness;"),
                         lambda called: called == "t", "untraced replacement reached the same write")
                wait_for(lambda: "ASYNC_INBOX_WORKER_PAUSED" in process_log(replacement.pid), bool,
                         "untraced replacement rejects changed parent")
                stop(replacement)
                expect(receiver_sql("SELECT to_jsonb(i) FROM nd_async_inbox i;"), saved)
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                expect(wires, [])
            receiver_sql("DROP TRIGGER zz_change_inbox_write ON nd_async_inbox;")
            if inbox_fault == "reject":
                receiver_sql("UPDATE nd_async_inbox SET owner_until=clock_timestamp()-interval '1 second';")
            boot()
            terminal = json.loads(next_wire())["receipt"]
            expect(terminal["receiptId"], receipt)
            expect(terminal["rejection"] if inbox_fault == "reject" else terminal["result"],
                   "CREDIT_POLICY" if inbox_fault == "reject" else "credited:7")
            wait_for(lambda: receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                     lambda value: value == "CONFIRMED|1", "original Inbox decision confirms once")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0" if inbox_fault == "reject" else "7|1")
            expect(len(wires), 1)
            assert re.fullmatch(rf"00-{original_trace_id}-[0-9a-f]{{16}}-00", trace_headers[0])
            print(f"DC-14/DC-23 Inbox {inbox_fault} PASS: altered write aborted, original receipt resumed once")
            return

        if settle_wait == "changed-claim":
            wait_for(lambda: receiver_sql("SELECT is_called FROM fixture_claim_witness;"),
                     lambda called: called == "t", "RESULT claim changed canonical decision")
            stop(receiver)
            expect(receiver_sql("SELECT state,attempts,lease_token IS NULL FROM nd_async_result_outbox;"), "PENDING|0|t")
            expect(receiver_sql("SELECT result,receiver_trace_id FROM nd_async_inbox;"), f"credited:7|{original_trace_id}")
            expect(wires, [])
            expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
            receiver_sql("DROP TRIGGER change_claim_result ON nd_async_result_outbox;")
            # Both rows must be eligible on the same poll. The real delivery is still PENDING.
            receiver_sql("""
                WITH exhausted AS (
                    INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,
                        invocation_id,digest,accept_until,payload,result)
                    VALUES ('dc03','local','orders','ledger','sweep-a','sweep-a',repeat('f',64),
                            :'expiry','fixture','fixture')
                    RETURNING receipt_id,namespace,tenant,source_id,target_id,accept_until
                )
                INSERT INTO nd_async_result_outbox(receipt_id,namespace,tenant,source_id,target_id,
                    wire,send_until,attempts)
                SELECT receipt_id,namespace,tenant,source_id,target_id,'{}',accept_until,8 FROM exhausted;
                CREATE SEQUENCE sweep_claim_witness;
                CREATE FUNCTION damage_prior_sweep() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_async_result_outbox SET last_failure='DEADLINE_ELAPSED'
                    WHERE receipt_id<>NEW.receipt_id AND state='NEEDS_ATTENTION'
                      AND last_failure='ATTEMPTS_EXHAUSTED';
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing prior sweep'; END IF;
                    PERFORM nextval('sweep_claim_witness');
                    RETURN NEW;
                END $$;
                CREATE :kind TRIGGER damage_prior_sweep AFTER UPDATE ON nd_async_result_outbox :timing
                    FOR EACH ROW WHEN (NEW.state='LEASED') EXECUTE FUNCTION damage_prior_sweep();
            """, expiry=expiry, kind=constraint, timing=timing)
            snapshot = "SELECT jsonb_agg(to_jsonb(o) ORDER BY receipt_id) FROM nd_async_result_outbox o;"
            before = receiver_sql(snapshot)
            broken, _ = boot()
            wait_for(lambda: receiver_sql("SELECT is_called FROM sweep_claim_witness;"),
                     lambda called: called == "t", "claim trigger rewrote the prior sweep")
            wait_for(lambda: "ASYNC_RESULT_WORKER_ATTENTION" in process_log(broken.pid), bool,
                     "claim invalidated sweep evidence")
            stop(broken)
            expect(receiver_sql(snapshot), before)
            expect(wires, [])
            expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
            receiver_sql("DROP TRIGGER damage_prior_sweep ON nd_async_result_outbox;")
            wake.set()
            boot()
            expect(json.loads(next_wire())["receipt"]["receiptId"], receipt)
            wait_for(lambda: receiver_sql("SELECT state,attempts FROM nd_async_result_outbox WHERE receipt_id=:'rid';",
                                          rid=receipt),
                     lambda value: value == "CONFIRMED|1", "original RESULT survives a rejected claim")
            expect(receiver_sql("SELECT state,attempts,last_failure FROM nd_async_result_outbox WHERE receipt_id<>:'rid';",
                                rid=receipt), "NEEDS_ATTENTION|8|ATTEMPTS_EXHAUSTED")
            print(f"DC-54 RESULT PASS: claim drift rolls back sweep and attempt before I/O (deferred={deferred})")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(len(wires), 1)
            assert re.fullmatch(rf"00-{original_trace_id}-[0-9a-f]{{16}}-00", trace_headers[0])
            print("DC-05/DC-23 RESULT claim PASS: canonical drift rolls back without I/O or attempt")
            return

        if inbox_stop:
            path = "/fixture/inbox-worker/stop"
            expect(request(port, path, "{}", token)[0], 401)
            expect(request(port, path, "{}", status_token), (200, b"stopped"))
            expect(request(port, accept_path, json.dumps(wire), token, traceparent=other_trace), (202, body))
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
            expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(len(wires), 0)
            binding = receiver_sql("""
                SELECT receipt_id,result_operation_id,result_send_until,receiver_trace_id,
                    result IS NULL,rejection IS NULL,owner_token IS NOT NULL,owner_until>clock_timestamp()
                FROM nd_async_inbox;
            """)
            suffix = "t|t" if inbox_stop == "reject" else "f|"
            expect(binding, f"{receipt}|{operation}|{expiry + 600}|{original_trace_id}|t|t|{suffix}")
            interrupted = effect_spans(receiver)
            expect(len(interrupted), 1)
            stop(receiver)
            receiver, port = boot()
            if inbox_stop == "reject":
                expect(request(port, accept_path, json.dumps(wire), token), (202, body))
                expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                receiver_sql("UPDATE nd_async_inbox SET owner_until=clock_timestamp() WHERE receipt_id=:'id';",
                             id=receipt)
            print(f"DC-05/DC-14 Inbox stop {inbox_stop} PASS: cancelled effect rolled back, original reservation retained")

        def delivery_status(port, auth=status_token):
            return request(port, "/async/delivery-status", json.dumps(receipt), auth)

        if gate_timeout:
            expect(json.loads(next_wire()), dict(operationId=operation, receipt=dict(
                identity=identity, receiptId=receipt, state="SUCCEEDED", result="credited:7")))
            wait_for(lambda: receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                     lambda value: value == "CONFIRMED|1", "original RESULT confirms after release")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect_summary(port, confirmed=1)
            expect(len(wires), 1)
            print("RESULT enqueue gate timeout PASS: no partial commit, same receipt completes once after release")
            return

        if not callback:
            expect(delivery_status(port, token)[0], 401)
            expect(summary(port, token)[0], 401)
            expect(request(port, "/async/delivery-status",
                           json.dumps("00000000-0000-4000-8000-000000000000"), status_token)[0], 404)
        if capacity:
            wait_for(lambda: receiver_sql("SELECT is_called FROM capacity_business_attempt;"),
                     lambda value: value == "t", "worker executed business SQL against a full RESULT queue")
            if catch_full:
                wait_for(lambda: process_log(receiver.pid), lambda log: "RESULT_FULL_CAUGHT" in log,
                         "terminal sink caught admission failure")
                wait_for(lambda: "ASYNC_INBOX_WORKER_PAUSED" in process_log(receiver.pid) or
                         receiver_sql("SELECT applies FROM ledger;") != "0", bool, "outer transaction finished")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
                assert "ASYNC_INBOX_WORKER_PAUSED" in process_log(receiver.pid)
            envelope = json.dumps(dict(identity=identity, amount=7, expiresAt=expiry))
            status, replay = request(port, "/async/accept", envelope, token)
            expect(status, 202)
            expect(json.loads(replay)["receiptId"], receipt)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), str(capacity))
            if capacity == 4096:
                expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox WHERE state<>'CONFIRMED';"), "0")
            expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
            if capacity == 4096:
                expect_summary(port, confirmed=4096, awaiting=1)
            else:
                expect_summary(port, pending=256, awaiting=1)
            fixture = "WHERE receipt_id=(SELECT receipt_id FROM nd_async_inbox WHERE message_id='fixture-1')"
            if capacity == 4096:
                # Remove only a synthetic fixture row; this is not a production retention operation.
                expect(receiver_sql("DELETE FROM nd_async_result_outbox " + fixture + " RETURNING state;"), "CONFIRMED")
            else:
                receiver_sql("UPDATE nd_async_result_outbox SET state='CONFIRMED' " + fixture + ";")
            expect(json.loads(next_wire()), dict(operationId=operation, receipt=dict(
                identity=identity, receiptId=receipt, state="SUCCEEDED", result="credited:7")))
            wait_for(lambda: receiver_sql("SELECT state FROM nd_async_result_outbox "
                                          "WHERE receipt_id=:'receipt';", receipt=receipt),
                     lambda value: value == "CONFIRMED", "RESULT after a slot becomes available")
            status, replay = request(port, "/async/accept", envelope, token)
            expect(status, 200)
            expect(json.loads(replay)["receiptId"], receipt)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox WHERE state<>'CONFIRMED';"),
                   "0" if capacity == 4096 else "255")
            expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"),
                   "4096" if capacity == 4096 else "257")
            if capacity == 4096:
                expect_summary(port, confirmed=4096)
            else:
                expect_summary(port, pending=255, confirmed=2)
            expect(len(wires), 1)
            if catch_full:
                print(f"DC-54 RESULT PASS ({capacity} rows): caught enqueue failure still aborts the owner transaction")
            print(f"Automatic RESULT capacity PASS ({capacity} rows): full queue rolls back effect, original receipt resumes once")
            return
        if late_proof:
            expect(first_push.wait(5), True)
            forward_push.set()
            original = next_wire()
            wake.set()
            snapshot = """SELECT state,attempts,lease_token IS NULL,lease_until IS NULL,recovery_audit IS NULL
                          FROM nd_async_result_outbox;"""
            wait_for(lambda: receiver_sql(snapshot), lambda row: row == "PENDING|1|t|t|t", "lost ACK awaiting retry")
            charges = "SELECT receipt_id FROM nd_async_result_pool_charge;"
            expect(receiver_sql(charges), receipt)
            receiver_sql("""
                BEGIN;
                CREATE FUNCTION skip_release() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RETURN NULL; END $$;
                CREATE TRIGGER skip_release BEFORE DELETE ON nd_async_result_pool_charge
                    FOR EACH ROW EXECUTE FUNCTION skip_release();
                DO $$ BEGIN
                    UPDATE nd_async_result_outbox SET state='CONFIRMED',last_failure=NULL;
                    RAISE EXCEPTION 'confirmed despite skipped charge release';
                EXCEPTION WHEN SQLSTATE 'P0057' THEN
                    IF SQLERRM <> 'RESULT confirmation must release its original pool charge' THEN RAISE; END IF;
                END $$;
                ROLLBACK;
            """)
            expect(receiver_sql(snapshot), "PENDING|1|t|t|t")
            command = dict(receiptId=receipt, commandId="late-proof", expectedAttempts=1, reasonCode="MATCHED_PROOF")

            def reconcile():
                return request(port, "/async/delivery-reconcile", json.dumps(command), status_token)

            corrupt_proof.set()
            expect(reconcile(), (409, b"UNRESOLVED"))
            corrupt_proof.clear()
            expect(receiver_sql(snapshot), "PENDING|1|t|t|t")
            # Even V075 cannot check a release trigger that never fires. The real
            # evidence transaction must roll back both the audit and confirmation.
            release_trigger = "nd_release_confirmed_async_result_pool_charge"
            receiver_sql(f"ALTER TABLE nd_async_result_outbox DISABLE TRIGGER {release_trigger};")
            expect(reconcile(), (503, b"UNKNOWN"))
            expect(receiver_sql(snapshot), "PENDING|1|t|t|t")
            expect(receiver_sql(charges), receipt)
            expect(len(wires), 1)
            receiver_sql(f"ALTER TABLE nd_async_result_outbox ENABLE TRIGGER {release_trigger};")
            receiver_sql("""
                CREATE SEQUENCE result_audit_fault;
                CREATE FUNCTION damage_result_audit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM nextval('result_audit_fault');
                    IF TG_ARGV[0]='schedule' THEN
                        NEW.next_attempt_at := OLD.next_attempt_at + interval '1 day';
                        RETURN NEW;
                    END IF;
                    NEW.recovery_audit := CASE WHEN TG_ARGV[0]='drop' THEN NULL
                        ELSE jsonb_set(NEW.recovery_audit,'{auditId}',to_jsonb(gen_random_uuid())) END;
                    RETURN NEW;
                END $$;
            """)
            for fault in ("drop", "replace", "schedule"):
                schedule = receiver_sql("SELECT next_attempt_at FROM nd_async_result_outbox;")
                receiver_sql("""
                    ALTER SEQUENCE result_audit_fault RESTART;
                    CREATE TRIGGER zz_damage_result_audit BEFORE UPDATE OF recovery_audit ON nd_async_result_outbox
                        FOR EACH ROW EXECUTE FUNCTION damage_result_audit(:'fault');
                """, fault=fault)
                expect(reconcile(), (503, b"UNKNOWN"))
                expect(receiver_sql("SELECT is_called FROM result_audit_fault;"), "t")
                expect(receiver_sql("SELECT next_attempt_at FROM nd_async_result_outbox;"), schedule)
                expect(receiver_sql(snapshot), "PENDING|1|t|t|t")
                expect(receiver_sql(charges), receipt)
                expect(receiver_sql("SELECT recovery_audit IS NULL FROM nd_async_result_outbox;"), "t")
                expect(len(wires), 1)
                receiver_sql("DROP TRIGGER zz_damage_result_audit ON nd_async_result_outbox;")
            print("DC-18/DC-39 RESULT audit PASS: missing or substituted audit rolls back confirmation and pool release")
            lineage = "SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox;"
            before = receiver_sql(lineage)
            root, parent = before.split("|")
            expect(root, original_trace_id)
            assert len(parent) == 16
            hold_proof.set()
            with ThreadPoolExecutor(1) as executor:
                stale = executor.submit(reconcile)
                try:
                    expect(proof_waiting.wait(4), True)
                    receiver_sql("""
                        UPDATE nd_async_inbox SET receiver_parent_span_id=
                            CASE WHEN receiver_parent_span_id=repeat('a',16) THEN repeat('b',16) ELSE repeat('a',16) END;
                    """)
                finally:
                    hold_proof.clear()
                    release_proof.set()
                expect(stale.result(timeout=5), (409, b"UNRESOLVED"))
            proof_waiting.clear()
            release_proof.clear()
            expect(receiver_sql(snapshot), "PENDING|1|t|t|t")
            expect(receiver_sql(charges), receipt)
            receiver_sql("UPDATE nd_async_inbox SET receiver_parent_span_id=:'parent';", parent=parent)
            receiver_sql("""
                CREATE FUNCTION clear_result_trace() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_async_inbox SET receiver_trace_id=NULL,receiver_parent_span_id=NULL
                        WHERE receipt_id=NEW.receipt_id;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER clear_result_trace AFTER UPDATE OF recovery_audit ON nd_async_result_outbox
                    FOR EACH ROW EXECUTE FUNCTION clear_result_trace();
            """)
            expect(reconcile(), (503, b"UNKNOWN"))
            expect(receiver_sql(lineage), before)
            expect(receiver_sql(snapshot), "PENDING|1|t|t|t")
            expect(receiver_sql(charges), receipt)
            receiver_sql("DROP TRIGGER clear_result_trace ON nd_async_result_outbox;")
            print("N12-05/DC-39 RESULT proof PASS: stale lineage rejected, post-update loss rolls back charge and audit")
            inputs = "SELECT payload,accept_until,received_at FROM nd_async_inbox;"
            original_inputs = receiver_sql(inputs)
            receiver_sql("""
                CREATE FUNCTION damage_proof_exit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS (SELECT FROM nd_async_result_pool_charge WHERE receipt_id=NEW.receipt_id) THEN
                        RAISE EXCEPTION 'proof fault preceded pool release';
                    END IF;
                    IF TG_ARGV[0]='payload' THEN
                        UPDATE nd_async_inbox SET payload=payload||'-drift' WHERE receipt_id=NEW.receipt_id;
                    ELSIF TG_ARGV[0]='deadline' THEN
                        UPDATE nd_async_inbox SET accept_until=accept_until-1 WHERE receipt_id=NEW.receipt_id;
                    ELSIF TG_ARGV[0]='age' THEN
                        UPDATE nd_async_inbox SET received_at=received_at+interval '1 microsecond'
                            WHERE receipt_id=NEW.receipt_id;
                    ELSE
                        CREATE TABLE public.nd_inbox_restore_quarantine(id integer);
                    END IF;
                    PERFORM nextval('result_audit_fault');
                    RETURN NULL;
                END $$;
            """)
            for fault in ("payload", "deadline", "age", "quarantine"):
                receiver_sql("""
                    ALTER SEQUENCE result_audit_fault RESTART;
                    CREATE CONSTRAINT TRIGGER damage_proof_exit AFTER UPDATE OF recovery_audit ON nd_async_result_outbox
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION damage_proof_exit(:'fault');
                """, fault=fault)
                expect(reconcile(), (503, b"UNKNOWN"))
                expect(receiver_sql("SELECT is_called FROM result_audit_fault;"), "t")
                expect(receiver_sql(inputs), original_inputs)
                expect(receiver_sql("SELECT to_regclass('public.nd_inbox_restore_quarantine') IS NULL;"), "t")
                expect(receiver_sql(snapshot), "PENDING|1|t|t|t")
                expect(receiver_sql(charges), receipt)
                expect(receiver_sql("SELECT recovery_audit IS NULL FROM nd_async_result_outbox;"), "t")
                expect(len(wires), 1)
                receiver_sql("DROP TRIGGER damage_proof_exit ON nd_async_result_outbox;")
            print("DC-18/DC-39 RESULT proof PASS: deferred input drift or quarantine rolls back audit and release")
            if late_proof == "leased":
                hold_proof.set()
                with ThreadPoolExecutor(1) as executor:
                    stale = executor.submit(reconcile)
                    try:
                        expect(proof_waiting.wait(4), True)
                        expect(receiver_sql("DELETE FROM receipt_gate WHERE id=3 RETURNING id;"), "3")
                        expect(next_wire(), original)
                        expect(receiver_sql(snapshot), "LEASED|2|f|f|t")
                    finally:
                        hold_proof.clear()
                        release_proof.set()
                    expect(stale.result(timeout=5), (409, b"UNRESOLVED"))
                expect(receiver_sql(snapshot), "LEASED|2|f|f|t")
                command.update(commandId="second-attempt", expectedAttempts=2)
            attempts = command["expectedAttempts"]
            with ThreadPoolExecutor(2) as executor:
                with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM nd_async_result_pool_charge FOR UPDATE;",
                                        "RESULT charge release") as blocked:
                    jobs = [executor.submit(reconcile) for _ in range(2)]
                    blocked(2)
                    expect(receiver_sql(charges), receipt)
                    expect(receiver_sql(snapshot), "PENDING|1|t|t|t" if attempts == 1 else "LEASED|2|f|f|t")
                decision, replay = [job.result(timeout=6) for job in jobs]
            expect(decision[0], 200)
            expect(replay, decision)
            expect(json.loads(decision[1])["command"], command)
            expect(receiver_sql(charges), "")
            expect(receiver_sql(snapshot), f"CONFIRMED|{attempts}|t|t|f")
            second_ack.set()
            ends = wait_for(lambda: completed_attempts(receiver), lambda rows: len(rows) == attempts, "late RESULT ACK")
            expect([row[0] for row in ends], ["NO_VALID_RESPONSE"] + ["MATCHED"] * (attempts - 1))
            expect([row[2] for row in ends], [original_trace_id] * attempts)
            expect(trace_headers, [f"00-{root}-{span}-00" for _, _, root, span in ends])
            expect(len(set(row[3] for row in ends)), attempts)
            expect(request(port, "/fixture/result-worker/stop", "", status_token), (200, b"stopped"))
            stop(receiver)
            restarted, port = boot()
            # Recover the original reply before any resubmission can mask a missing decision.
            expect(request(port, "/async/delivery-decision", json.dumps(command), status_token), decision)
            expect(request(port, "/async/delivery-audit", receipt, status_token), decision)
            expect(reconcile(), decision)
            expect(completed_lookups(restarted), [])
            expect(receiver_sql(charges), "")
            expect(receiver_sql(snapshot), f"CONFIRMED|{attempts}|t|t|f")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(wires, [original] * attempts)
            print(f"DC-39 RESULT {late_proof} PASS: original proof, one decision, revoked lease and stable restart")
            return
        if proof_mode:
            proof = dict(operationId=operation, identity=identity, receiptId=receipt)
            path = "/async/delivery-proof"
            expect(first_push.wait(5), True)
            expect(request(port, path, json.dumps(proof), token)[0], 401)
            expect(request(sender, "/outbox/results/proof", json.dumps(proof), token)[0], 401)
            expect(request(port, path, json.dumps(proof), status_token), (503, b"UNKNOWN"))
            expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
            forward_push.set()
            original = next_wire()
            expect(request(port, "/fixture/result-worker/stop", "", status_token), (200, b"stopped"))
            before = receiver_sql("SELECT state,attempts,lease_token,lease_until,wire FROM nd_async_result_outbox;")
            expect(before.split("|")[:2], ["LEASED", "1"])
            stop(sender_process)
            sender_process, sender = boot_sender()
            for change in (dict(receiptId=str(uuid.uuid4())), dict(operationId=str(uuid.uuid4())),
                           dict(identity=dict(identity, tenant="other"))):
                expect(request(port, path, json.dumps(dict(proof, **change)), status_token), (503, b"UNKNOWN"))
            corrupt_proof.set()
            expect(request(port, path, json.dumps(proof), status_token), (503, b"UNKNOWN"))
            corrupt_proof.clear()
            for _ in range(2):
                status, evidence = request(port, path, json.dumps(proof), status_token, traceparent=other_trace)
                expect(status, 200)
                expect(json.loads(evidence), dict(protocolVersion=1, result=json.loads(original)))
            expect(completed_lookups(receiver), ["NO_VALID_RESPONSE"] * 3 + ["MISMATCHED", "MATCHED", "MATCHED"])
            attempts = completed_attempts(receiver)
            expect(len(attempts), 1)
            outcome, _, root, span = attempts[0]
            expect(outcome, "CANCELLED")
            expect(root, original_trace_id)
            assert re.fullmatch("[0-9a-f]{16}", span) and int(span, 16)
            expect(trace_headers, [f"00-{root}-{span}-00"])
            trace_select = "SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox;"
            original_context = receiver_sql(trace_select)
            expect(original_context.split("|")[0], root)
            expect(len(effect_spans(receiver)), 1)
            assert span not in effect_spans(receiver)
            expect(receiver_sql("SELECT state,attempts,lease_token,lease_until,wire FROM nd_async_result_outbox;"), before)
            expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(len(wires), 1)
            print("DC-23/DC-39 RESULT proof PASS: independently read exact committed evidence after restart without settlement or resend")
            stop(receiver)
            wake.set()
            receiver_sql("UPDATE nd_async_result_outbox SET attempts=8,lease_until=clock_timestamp()-interval '1 second';")
            active, active_port = boot()
            wait_for(lambda: receiver_sql("SELECT state FROM nd_async_result_outbox;"), lambda s: s == "NEEDS_ATTENTION",
                     "exhausted RESULT is visible before audited settlement")
            reconcile = "/async/delivery-reconcile"
            audit_path = "/async/delivery-audit"
            expect(request(active_port, audit_path, receipt, token)[0], 401)
            expect(request(active_port, audit_path, receipt, status_token), (404, b"NOT_FOUND"))
            command = dict(receiptId=receipt, commandId="lost-ack", expectedAttempts=8, reasonCode="MATCHED_PROOF")
            decision_path = "/async/delivery-decision"
            expect(request(active_port, decision_path, json.dumps(command), status_token), (404, b"NOT_FOUND"))
            expect(request(active_port, reconcile, json.dumps(command), token)[0], 401)
            stale = dict(command, expectedAttempts=7)
            expect(request(active_port, reconcile, json.dumps(stale), status_token), (409, b"UNRESOLVED"))
            corrupt_proof.set()
            expect(request(active_port, reconcile, json.dumps(command), status_token), (409, b"UNRESOLVED"))
            corrupt_proof.clear()
            corrupt_terminal.set()
            expect(request(active_port, reconcile, json.dumps(command), status_token), (409, b"UNRESOLVED"))
            corrupt_terminal.clear()
            expect(receiver_sql("SELECT state,recovery_audit IS NULL FROM nd_async_result_outbox;"), "NEEDS_ATTENTION|t")
            policy = "/fixture/result-policy"
            expect(request(active_port, policy, "deny", status_token)[0], 401)
            with ThreadPoolExecutor(max_workers=1) as pool:
                hold_proof.set()
                pending = pool.submit(request, active_port, reconcile, json.dumps(command), status_token)
                try:
                    assert proof_waiting.wait(5), "authoritative proof did not reach the relay"
                    expect(request(active_port, policy, "deny", policy_token), (200, b"deny"))
                finally:
                    hold_proof.clear()
                    release_proof.set()
                expect(pending.result(timeout=8)[0], 401)
                expect(receiver_sql("SELECT state,recovery_audit IS NULL FROM nd_async_result_outbox;"), "NEEDS_ATTENTION|t")
                expect(request(active_port, policy, "allow", policy_token), (200, b"allow"))
                with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM nd_async_result_outbox FOR UPDATE;",
                                        "RESULT recovery settlement row") as blocked:
                    pending = pool.submit(request, active_port, reconcile, json.dumps(command), status_token)
                    blocked(1)
                    expect(request(active_port, policy, "deny", policy_token), (200, b"deny"))
                expect(pending.result(timeout=8)[0], 401)
                expect(receiver_sql("SELECT state,recovery_audit IS NULL FROM nd_async_result_outbox;"), "NEEDS_ATTENTION|t")
                expect(len(wires), 1)
                expect(request(active_port, policy, "allow", policy_token), (200, b"allow"))
            print("DC-39 RESULT authorization PASS: revocation during proof or PostgreSQL lock wait prevents settlement")
            # Park a third request outside SQL. A failed proof must not mask the
            # same command committed by the other two requests in the meantime.
            observer, observer_port = boot()
            for endpoint in (active_port, observer_port):
                expect(request(endpoint, "/fixture/result-worker/stop", "", status_token), (200, b"stopped"))
            proof_waiting.clear()
            release_proof.clear()
            hold_proof.set()
            with ThreadPoolExecutor(max_workers=3) as pool:
                delayed = pool.submit(request, observer_port, reconcile, json.dumps(command), status_token)
                try:
                    expect(proof_waiting.wait(4), True)
                    hold_proof.clear()
                    receiver_sql("BEGIN; LOCK TABLE nd_async_result_outbox IN ACCESS EXCLUSIVE MODE NOWAIT; ROLLBACK;")
                    jobs = [pool.submit(request, active_port, reconcile, json.dumps(command), status_token) for _ in range(2)]
                    one, two = [job.result(timeout=4) for job in jobs]
                    corrupt_proof.set()
                finally:
                    hold_proof.clear()
                    release_proof.set()
                expect(delayed.result(timeout=6), one)
                corrupt_proof.clear()
            stop(observer)
            expect(one[0], 200)
            expect(one, two)
            audit = json.loads(one[1])
            expect(audit["command"], command)
            expect(audit["operationId"], operation)
            expect(audit["actor"], "fixture-result-operator")
            expect(receiver_sql("SELECT state,attempts,last_failure IS NULL FROM nd_async_result_outbox;"), "CONFIRMED|8|t")
            expect(json.loads(receiver_sql("SELECT recovery_audit FROM nd_async_result_outbox;")), audit)
            expect(request(active_port, audit_path, receipt, status_token), one)
            other_key = dict(command, commandId="other-command")
            other_receipt = dict(command, receiptId="00000000-0000-4000-8000-000000000000")
            changed = dict(command, reasonCode="CHANGED")

            def decision_at(endpoint, body):
                return request(endpoint, decision_path, json.dumps(body), status_token)

            # The reader passed initial authorization but cannot inspect the audit yet.
            with ThreadPoolExecutor(max_workers=1) as pool:
                for body in (command, changed, other_key):
                    with _hold_fixture_lock(receiver_sql, """
                        LOCK TABLE nd_async_result_outbox IN ACCESS EXCLUSIVE MODE;
                        SELECT pg_backend_pid();
                    """, "RESULT decision authorization") as blocked:
                        pending = pool.submit(decision_at, active_port, body)
                        blocked(1)
                        expect(request(active_port, policy, "deny", policy_token), (200, b"deny"))
                    expect(pending.result(timeout=6)[0], 401)
                    expect(request(active_port, policy, "allow", policy_token), (200, b"allow"))
            expect(decision_at(active_port, command), one)
            expect(request(active_port, reconcile, json.dumps(changed), status_token),
                   (409, b"UNRESOLVED"))
            stop(active)
            stop(sender_process)
            if migrate:
                for schema in (failure_schema, trace_schema, binding_schema, terminal_fence, reservation_schema):
                    target_sql(schema)
                cutover("prepare", schema_conflict=True)
                expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
                expect(target_sql("SELECT cursor_pos FROM nd_migration_control;"), "0")
                target_sql(audit_schema)
                cutover("prepare")
                cutover("activate")
                _, retired = boot()
                expect(request(retired, reconcile, json.dumps(command), status_token), (503, b"UNKNOWN"))
                expect(request(retired, audit_path, receipt, status_token), (503, b"UNKNOWN"))
                expect(request(retired, decision_path, json.dumps(command), status_token), (503, b"UNKNOWN"))
                for body in (changed, other_key, other_receipt):
                    expect(decision_at(retired, body), (503, b"UNKNOWN"))
            migrated, active_port = boot(target_db)
            for body in (other_key, other_receipt):
                expect(decision_at(active_port, body), (404, b"NOT_FOUND"))
            for body in (changed, stale):
                expect(decision_at(active_port, body), (409, b"ID_CONFLICT"))
            expect(decision_at(active_port, command), one)
            expect(completed_lookups(migrated), [])
            print("DC-31/DC-39 RESULT PASS: authorization precedes matches, misses and conflicts across cutover")
            expect(target_sql(trace_select), original_context)
            expect(request(active_port, audit_path, receipt, status_token), one)
            confirmed = delivery_status(active_port)
            expect(confirmed[0], 200)
            expect(json.loads(confirmed[1])["state"], "CONFIRMED")
            # Preserve the canonical terminal while its co-committed RESULT is absent from this scope.
            target_sql("UPDATE nd_async_result_outbox SET namespace='misplaced' WHERE receipt_id=:'id';", id=receipt)
            expect(delivery_status(active_port), (503, b"UNKNOWN"))
            expect(summary(active_port), (503, b"UNKNOWN"))
            expect(request(active_port, audit_path, receipt, status_token), (503, b"UNKNOWN"))
            for body in (command, changed, other_key):
                expect(decision_at(active_port, body), (503, b"UNKNOWN"))
            expect(decision_at(active_port, other_receipt), (404, b"NOT_FOUND"))
            expect(request(active_port, reconcile, json.dumps(command), status_token), (503, b"UNKNOWN"))
            target_sql("UPDATE nd_async_result_outbox SET namespace=:'ns' WHERE receipt_id=:'id';",
                       ns=identity["namespace"], id=receipt)
            expect_summary(active_port, confirmed=1)
            expect(delivery_status(active_port), confirmed)
            expect(decision_at(active_port, command), one)
            print("DC-31/DC-39 RESULT PASS: missing migrated delivery is unknown, not a missing command or empty queue")
            target_sql("CREATE TABLE fixture_wire AS SELECT wire FROM nd_async_result_outbox;")
            target_sql("UPDATE nd_async_result_outbox SET wire='{';")
            expect(delivery_status(active_port), (503, b"UNKNOWN"))
            target_sql("UPDATE nd_async_result_outbox SET wire=(SELECT wire FROM fixture_wire);")
            expect(delivery_status(active_port), confirmed)
            target_sql("CREATE TABLE fixture_audit AS SELECT recovery_audit FROM nd_async_result_outbox;")
            target_sql("""UPDATE nd_async_result_outbox SET recovery_audit=recovery_audit ||
                          '{"actor":"other-operator"}'::jsonb;""")
            expect(request(active_port, decision_path, json.dumps(command), status_token), (409, b"ID_CONFLICT"))
            target_sql("UPDATE nd_async_result_outbox SET recovery_audit=(SELECT recovery_audit FROM fixture_audit);")
            for change in (
                """'{"operationId":"00000000-0000-4000-8000-000000000000"}'::jsonb""",
                """jsonb_build_object('command',(recovery_audit->'command') || '{"expectedAttempts":7}'::jsonb)""",
                """'{"auditId":"invalid"}'::jsonb""",
            ):
                target_sql(f"UPDATE nd_async_result_outbox SET recovery_audit=recovery_audit || {change};")
                expect(delivery_status(active_port), (503, b"UNKNOWN"))
                expect(request(active_port, decision_path, json.dumps(command), status_token), (503, b"UNKNOWN"))
                expect(decision_at(active_port, other_key), (503, b"UNKNOWN"))
                expect(request(active_port, audit_path, receipt, status_token), (503, b"UNKNOWN"))
                expect(request(active_port, reconcile, json.dumps(command), status_token), (503, b"UNKNOWN"))
                target_sql("UPDATE nd_async_result_outbox SET recovery_audit=(SELECT recovery_audit FROM fixture_audit);")
                expect(delivery_status(active_port), confirmed)
            expect(request(active_port, audit_path, receipt, status_token), one)
            print("DC-39 RESULT audit lookup PASS: authorized original receipt, retired writer and inconsistent evidence fenced")
            expect(request(active_port, decision_path, json.dumps(command), status_token), one)
            expect(request(active_port, reconcile, json.dumps(command), status_token), one)
            expect(json.loads(target_sql("SELECT recovery_audit FROM nd_async_result_outbox;")), audit)
            expect(completed_lookups(migrated), [])
            expect(completed_attempts(migrated), [])
            print("N12-05 RESULT proof PASS: original delivery trace retained, proof requests and logs isolated")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(len(wires), 1)
            print("DC-23/DC-39 RESULT audited settlement PASS: concurrent replay and cutover retain the original audit without resend")
            return
        original = next_wire()
        if corrupt:
            stop(receiver)
            wake.set()
            modified = "{"
            if corrupt == "binding":
                wrong = json.loads(original)
                wrong["operationId"] = str(uuid.uuid4())
                modified = json.dumps(wrong)
            receiver_sql("""
                UPDATE nd_async_result_outbox SET wire=:'wire',lease_until=clock_timestamp()-interval '1 second'
                WHERE receipt_id=:'id';
            """, wire=modified, id=receipt)
            if corrupt == "late":
                receiver_sql("""
                    CREATE SEQUENCE quarantine_witness;
                    CREATE FUNCTION delay_quarantine() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF NEW.attempts=2 AND NEW.state='LEASED' THEN
                            NEW.lease_until := clock_timestamp()+interval '500 milliseconds';
                        ELSIF OLD.attempts=2 AND NEW.state='NEEDS_ATTENTION' AND OLD.lease_until>clock_timestamp() THEN
                            PERFORM nextval('quarantine_witness');
                            PERFORM pg_sleep_until(OLD.lease_until+interval '1 millisecond');
                        END IF;
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER delay_quarantine BEFORE UPDATE ON nd_async_result_outbox
                        FOR EACH ROW EXECUTE FUNCTION delay_quarantine();
                """)
            other_id = dict(identity, messageId="after-invalid", invocationId="after-invalid")
            status, second_operation = request(sender, "/outbox/results/register", json.dumps(dict(
                key="after-invalid", retentionUntil=expiry + 600,
                targets=[dict(identity=other_id, acceptUntil=expiry)])), token)
            expect(status, 200)
            restarted_process, restarted = boot(operation_pin=second_operation.decode())
            failure = "" if corrupt == "legacy" else "INVALID_ENVELOPE"
            def quarantine_state(sql):
                return sql("""
                    SELECT state,attempts,lease_token IS NULL,coalesce(last_failure,'') FROM nd_async_result_outbox
                    WHERE receipt_id=:'id';
                """, id=receipt)
            isolated = f"NEEDS_ATTENTION|{3 if corrupt == 'late' else 2}|t|{failure}"
            if corrupt == "late":
                wait_for(lambda: quarantine_state(receiver_sql), lambda state: state.startswith("NEEDS_ATTENTION|"),
                         "expired quarantine reclaimed")
                expect(receiver_sql("SELECT is_called FROM quarantine_witness;"), "t")
                expect(quarantine_state(receiver_sql), isolated)
            if migrate:
                assert failure
                wait_for(lambda: quarantine_state(receiver_sql), lambda state: state == isolated,
                         "source quarantines before migration")
                receiver_sql("UPDATE nd_async_inbox SET received_at=clock_timestamp()-interval '8 minutes';")
                original_age = expect_summary(restarted, attention=1, min_age=480_000)
                wait_for(lambda: process_log(restarted_process.pid).count("ASYNC_RESULT_WORKER_ATTENTION"),
                         lambda n: n == 1, "source announces quarantined result once")
                stop(restarted_process)
                expect(len(wires), 1)
                for schema in (failure_schema, trace_schema, binding_schema, terminal_fence, reservation_schema):
                    target_sql(schema)
                cutover("prepare", schema_conflict=True)
                expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
                expect(target_sql("SELECT cursor_pos FROM nd_migration_control;"), "0")
                target_sql(invalid_schema)
                cutover("prepare")
                expect(quarantine_state(target_sql), isolated)
                cutover("activate")
                _, retired = boot(operation_pin=second_operation.decode())
                expect(delivery_status(retired)[0], 503)
                expect(summary(retired), (503, b"UNKNOWN"))
                restarted_process, restarted = boot(target_db, operation_pin=second_operation.decode())
                expect_summary(restarted, attention=1, min_age=original_age)
            status, accepted = request(restarted, accept_path, json.dumps(dict(wire, identity=other_id)), token)
            expect(status, 202)
            second_receipt = json.loads(accepted)["receiptId"]
            observed = json.loads(next_wire())
            expect(observed["operationId"], second_operation.decode())
            expect(observed["receipt"]["receiptId"], second_receipt)
            expect(quarantine_state(target_sql), isolated)
            expect(target_sql("SELECT wire FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=receipt), modified)
            status, view = delivery_status(restarted)
            expect(status, 200)
            expect(json.loads(view).get("lastFailure"), failure or None)
            wait_for(lambda: target_sql("SELECT state,attempts FROM nd_async_result_outbox WHERE receipt_id=:'id';",
                                         id=second_receipt),
                     lambda state: state == "CONFIRMED|1", "healthy RESULT confirms despite the quarantined record")
            if migrate:
                expect(process_log(restarted_process.pid).count("ASYNC_RESULT_WORKER_ATTENTION"), 0)
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
                expect(target_sql("SELECT balance,applies FROM ledger;"), "7|1")
                expect_summary(restarted, attention=1, confirmed=1, min_age=original_age)
                print("DC-23/DC-50 invalid RESULT cutover PASS: target preserves evidence without reopening dispatch")
                print("N12-05 RESULT backlog age PASS: original acceptance time survives cutover without a stale-source summary")
            else:
                wait_for(lambda: process_log(restarted_process.pid).count("ASYNC_RESULT_WORKER_ATTENTION"),
                         lambda n: n == 1, "invalid saved RESULT alerts once")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "14|2")
            expect(sender_sql("SELECT count(*) FROM nd_remote_result WHERE state='SUCCEEDED';"), "2")
            expect(len(wires), 2)
            print(f"DC-11/DC-23 RESULT invalid {corrupt} PASS: no network replay of damaged evidence; next result confirms")
            return
        expect(json.loads(original), dict(operationId=operation, receipt=dict(
            identity=identity, receiptId=receipt, state="SUCCEEDED", result="credited:7")))
        expect(receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"), "LEASED|1")
        if not callback:
            expect_summary(port, leased=1)
        expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
        if send_cutoff:
            expect(receiver_sql("SELECT send_until FROM nd_async_result_outbox;"), str(cutoff))
            with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM nd_async_result_outbox FOR UPDATE;",
                                    "RESULT cutoff settlement row") as blocked:
                wake.set()
                blocked(1)
                expect(receiver_sql("SELECT to_timestamp(send_until)>clock_timestamp() FROM nd_async_result_outbox;"), "t")
                receiver_sql("SELECT pg_sleep_until(to_timestamp(send_until)+interval '1 millisecond') "
                             "FROM nd_async_result_outbox;")
            wait_for(lambda: receiver_sql("SELECT state,attempts,last_failure FROM nd_async_result_outbox;"),
                     lambda state: state == "NEEDS_ATTENTION|1|DEADLINE_ELAPSED", "expired RESULT is not confirmed")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "1")
            expect(len(wires), 1)
            print("DC-05/DC-23 RESULT cutoff PASS: matching ACK waited beyond send cutoff; no local confirmation or resend")
            return
        if exit_fault:
            original_inbox = receiver_sql("SELECT to_jsonb(i) FROM nd_async_inbox i;")
            expect(receiver_sql("SELECT receipt_id FROM nd_async_result_pool_charge;"), receipt)
            receiver_sql("""
                CREATE SEQUENCE fixture_settlement_witness;
                CREATE FUNCTION damage_exit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_ARGV[0]='skipped-ack' THEN
                        UPDATE nd_async_inbox SET payload='incorrect' WHERE receipt_id=NEW.receipt_id;
                        PERFORM nextval('fixture_settlement_witness');
                        RETURN NULL;
                    END IF;
                    IF (NEW.state='CONFIRMED') = EXISTS (
                        SELECT FROM nd_async_result_pool_charge WHERE receipt_id=NEW.receipt_id
                    ) THEN RAISE EXCEPTION 'unexpected charge before deferred fault'; END IF;
                    IF TG_ARGV[0]='disk-ack' THEN
                        PERFORM nextval('fixture_settlement_witness');
                        RAISE EXCEPTION 'fixture disk full after charge release' USING ERRCODE='53100';
                    ELSIF TG_ARGV[0]='forged-audit' THEN
                        UPDATE nd_async_result_outbox SET recovery_audit=jsonb_build_object(
                            'auditId',gen_random_uuid(),'operationId',NEW.wire::jsonb->>'operationId',
                            'actor','fixture-result-operator','decidedAtEpochMillis',1,
                            'command',jsonb_build_object('receiptId',NEW.receipt_id,'commandId','fake',
                                'expectedAttempts',NEW.attempts,'reasonCode','MATCHED_PROOF'))
                        WHERE receipt_id=NEW.receipt_id;
                    ELSIF TG_ARGV[0]='changed-input' THEN
                        UPDATE nd_async_inbox SET payload='credit:v1:8',accept_until=accept_until-1
                        WHERE receipt_id=NEW.receipt_id;
                    ELSIF TG_ARGV[0]='changed-age' THEN
                        UPDATE nd_async_inbox SET received_at=received_at+interval '1 microsecond'
                            WHERE receipt_id=NEW.receipt_id;
                    ELSIF TG_ARGV[0]='changed-parent' THEN
                        UPDATE nd_async_inbox SET receiver_parent_span_id=
                            CASE WHEN receiver_parent_span_id=repeat('a',16) THEN repeat('b',16) ELSE repeat('a',16) END
                            WHERE receipt_id=NEW.receipt_id;
                    ELSE
                        CREATE TABLE public.nd_inbox_restore_quarantine(id integer);
                    END IF;
                    PERFORM nextval('fixture_settlement_witness');
                    RETURN NEW;
                END $$;
                CREATE :kind TRIGGER damage_exit :phase UPDATE OF state ON nd_async_result_outbox
                    :timing FOR EACH ROW
                    WHEN (OLD.state='LEASED' AND OLD.attempts=1 AND NEW.state=:'expected')
                    EXECUTE FUNCTION damage_exit(:'fault');
            """, fault=settle_wait, expected="PENDING" if settle_wait == "closed-retry" else "CONFIRMED",
                kind="" if settle_wait == "skipped-ack" else "CONSTRAINT",
                phase="BEFORE" if settle_wait == "skipped-ack" else "AFTER",
                timing="" if settle_wait == "skipped-ack" else "DEFERRABLE INITIALLY DEFERRED")
        if settle_wait in ("changed-wire", "changed-result", "changed-schedule"):
            receiver_sql("""
                CREATE SEQUENCE fixture_settlement_witness;
                CREATE FUNCTION change_result_wire() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_ARGV[0]='changed-wire' THEN
                        NEW.wire := NEW.wire || ' ';
                    ELSIF TG_ARGV[0]='changed-result' THEN
                        UPDATE nd_async_inbox SET result='incorrect' WHERE receipt_id=NEW.receipt_id;
                    ELSE
                        NEW.next_attempt_at := clock_timestamp()+interval '1 day';
                    END IF;
                    PERFORM nextval('fixture_settlement_witness');
                    RETURN NEW;
                END $$;
                CREATE :kind TRIGGER change_result_wire :phase UPDATE ON nd_async_result_outbox :timing
                    FOR EACH ROW WHEN (OLD.attempts=1 AND NEW.state=:'expected')
                    EXECUTE FUNCTION change_result_wire(:'fault');
            """, fault=settle_wait, expected="PENDING" if settle_wait == "changed-schedule" else "CONFIRMED",
                kind=constraint, timing=timing, phase="AFTER" if deferred else "BEFORE")
        if settle_wait == "after-update":
            receiver_sql("""
                CREATE SEQUENCE fixture_settlement_witness;
                CREATE FUNCTION stall_result_ack() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF OLD.attempts=1 AND NEW.state='CONFIRMED' AND OLD.lease_until>clock_timestamp() THEN
                        PERFORM nextval('fixture_settlement_witness');
                        PERFORM pg_sleep_until(OLD.lease_until+interval '1 millisecond');
                    END IF;
                    RETURN NULL;
                END $$;
                CREATE TRIGGER stall_result_ack AFTER UPDATE ON nd_async_result_outbox
                    FOR EACH ROW EXECUTE FUNCTION stall_result_ack();
            """)
        if settle_wait:
            if settle_wait == "extended":
                expect(receiver_sql("""
                    UPDATE nd_async_result_outbox SET lease_until=lease_until+interval '100 milliseconds'
                    WHERE state='LEASED' AND attempts=1 AND lease_until>clock_timestamp()
                    RETURNING attempts;
                """), "1")
            elif settle_wait != "disk-ack":
                # Expire before lock timeout so a timeout cannot stand in for post-lock fencing.
                expect(receiver_sql("""
                    UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()+interval '2 seconds'
                    WHERE state='LEASED' AND attempts=1 AND lease_until>clock_timestamp()+interval '2 seconds'
                    RETURNING attempts;
                """), "1")
            if settle_wait == "extended":
                wake.set()
            elif settle_wait == "concurrent-result":
                with _hold_fixture_lock(receiver_sql, """
                    UPDATE nd_async_inbox SET result='concurrent' RETURNING pg_backend_pid();
                """.strip(), "canonical decision during ACK", commit_on_release=True) as blocked:
                    wake.set()
                    blocked(1)
                wait_for(lambda: "ASYNC_RESULT_WORKER_ATTENTION" in process_log(receiver.pid), bool,
                         "stale ACK rolled back after concurrent decision changed")
                expect(receiver_sql("SELECT state,attempts,lease_until>clock_timestamp() FROM nd_async_result_outbox;"),
                       "LEASED|1|t")
                expect(receiver_sql("UPDATE nd_async_inbox SET result='credited:7' WHERE result='concurrent' RETURNING result;"),
                       "credited:7")
            elif settle_wait == "changed-wire" or decision_fault:
                snapshot = "SELECT to_jsonb(o) FROM nd_async_result_outbox o FOR UPDATE;"
                leased = receiver_sql(snapshot)
                if settle_wait == "disk-ack":
                    with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM nd_async_result_pool_charge FOR UPDATE;",
                                            "RESULT charge before deferred disk pause") as blocked:
                        wake.set()
                        blocked(1)
                        expect(receiver_sql("SELECT is_called FROM fixture_settlement_witness;"), "f")
                        expect(receiver_sql("SELECT receipt_id FROM nd_async_result_pool_charge;"), receipt)
                        expect(receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"), "LEASED|1")
                else:
                    wake.set()
                wait_for(lambda: receiver_sql("SELECT is_called FROM fixture_settlement_witness;"),
                         lambda called: called == "t", f"RESULT settlement fault reached: {settle_wait}")
                expect(receiver_sql(snapshot), leased)
                if settle_wait == "disk-ack":
                    wait_for(lambda: process_log(receiver.pid).count("ASYNC_RESULT_STORAGE_PAUSED reason=DISK_FULL"),
                             lambda count: count == 1, "deferred RESULT disk pause after matching ACK")
                    expect(process_log(receiver.pid).count("ASYNC_RESULT_WORKER_ATTENTION"), 0)
                if exit_fault:
                    expect(receiver_sql("SELECT to_jsonb(i) FROM nd_async_inbox i;"), original_inbox)
                    expect(receiver_sql("SELECT receipt_id FROM nd_async_result_pool_charge;"), receipt)
                    expect(receiver_sql("SELECT to_regclass('public.nd_inbox_restore_quarantine') IS NULL;"), "t")
                expect(receiver_sql("SELECT result FROM nd_async_inbox;"), "credited:7")
                expect(receiver_sql("SELECT lease_until>clock_timestamp() FROM nd_async_result_outbox;"), "t")
                if settle_wait == "disk-ack":
                    expect(receiver_sql("""
                        UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second'
                        WHERE state='LEASED' AND attempts=1 RETURNING receipt_id;
                    """), receipt)
            elif settle_wait == "after-update":
                wake.set()
                wait_for(lambda: receiver_sql("SELECT is_called FROM fixture_settlement_witness;"),
                         lambda called: called == "t", "ACK update entered before lease expiry")
                state = wait_for(lambda: receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                                 lambda row: row != "LEASED|1", "settlement after lease expiry")
                expect(state, "LEASED|2")
            else:
                with _hold_fixture_lock(receiver_sql, "SELECT pg_backend_pid() FROM nd_async_result_outbox FOR UPDATE;",
                                        "RESULT settlement row") as blocked:
                    wake.set()
                    blocked(1)
                    expect(receiver_sql("SELECT lease_until>clock_timestamp() FROM nd_async_result_outbox;"), "t")
                    receiver_sql("SELECT pg_sleep_until(lease_until+interval '1 millisecond') FROM nd_async_result_outbox;")
                    blocked(1)
            expect(next_wire(), original)
            expect(receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"), "LEASED|2")
            second_ack.set()
            wait_for(lambda: receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                     lambda state: state == "CONFIRMED|2", "fresh attempt settles the same RESULT")
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "1")
            if decision_fault:
                if exit_fault:
                    expect(receiver_sql("SELECT count(*) FROM nd_async_result_pool_charge;"), "0")
                    expect(receiver_sql("SELECT recovery_audit IS NULL FROM nd_async_result_outbox;"), "t")
                    expect(receiver_sql("SELECT to_jsonb(i) FROM nd_async_inbox i;"), original_inbox)
                    print(f"DC-05/DC-54 RESULT {settle_wait} PASS: settlement fault rolled back; original charge released once")
                expect(len(wires), 2)
                assert all(re.fullmatch(rf"00-{original_trace_id}-[0-9a-f]{{16}}-00", h) for h in trace_headers)
                expect(len(set(trace_headers)), 2)
                print(f"DC-05/DC-23 RESULT {settle_wait} PASS: original decision, fresh span, one effect")
                return
            if settle_wait == "changed-wire":
                expect(len(wires), 2)
                print("DC-05/DC-23 RESULT wire PASS: altered bytes roll back; original envelope confirms once")
                return
            if settle_wait == "extended":
                expect(len(wires), 2)
                print("DC-05 RESULT PASS: extended lease rejects old ACK; fresh replay confirms once")
                return
            phase = "after update" if settle_wait == "after-update" else "waiting for the row"
            print(f"DC-05/DC-26 RESULT settlement PASS: expired {phase}; fresh exact replay confirms once")
            return
        trace_select = "SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox;"
        if trace:
            receiver_trace = receiver_sql(trace_select)
            root, parent = receiver_trace.split("|")
            assert re.fullmatch(r"[0-9a-f]{32}", root) and int(root, 16) != 0
            assert re.fullmatch(r"[0-9a-f]{16}", parent) and int(parent, 16) != 0
            if callback:
                expect(root, sender_sql("SELECT command_trace_id FROM nd_result_target;"))
            expect(root, original_trace_id)
            completed = effect_spans(receiver)
            expect(len(completed), 1)
            effects = interrupted + completed
            expect(len(set(effects)), len(effects))
            assert parent not in effects
            expect(len(wait_for(exported_result_spans, bool, "first RESULT route export")), 1)
            first_log = re.findall(r"^RESULT_ATTEMPT_LOG (.+)$", process_log(receiver.pid), re.MULTILINE)
        if cancel:
            cancel_path = "/fixture/result-worker/stop"
            expect(request(port, cancel_path, "{}", token)[0], 401)
            expect(request(port, cancel_path, "{}", status_token), (200, b"stopped"))
            cancelled_ends = completed_attempts(receiver)
            expect(receiver_sql("SELECT state,attempts,last_failure IS NULL,lease_token IS NOT NULL "
                                "FROM nd_async_result_outbox;"), "LEASED|1|t|t")
            expect(len(wires), 1)
        receiver.kill()
        receiver.wait(timeout=5)
        wake.set()
        receiver_sql("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second';")
        if expired or pooled_sweep:
            if pooled_sweep:
                charges = "SELECT receipt_id,pool_id FROM nd_async_result_pool_charge;"
                expect(receiver_sql(charges), f"{receipt}|outcomes")
                receiver_sql("UPDATE nd_async_result_outbox SET attempts=8;")
            else:
                receiver_sql("UPDATE nd_async_result_outbox SET send_until=1;")
            snapshot = "SELECT to_jsonb(o) FROM nd_async_result_outbox o FOR UPDATE;"
            before = receiver_sql(snapshot)
            inbox_before = receiver_sql("SELECT to_jsonb(i) FROM nd_async_inbox i;")
            receiver_sql("""
                CREATE SEQUENCE sweep_witness;
                CREATE FUNCTION damage_sweep() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_ARGV[0]='skip' THEN
                        PERFORM nextval('sweep_witness');
                        RETURN NULL;
                    ELSIF TG_ARGV[0]='canonical' THEN
                        UPDATE nd_async_inbox SET payload=payload||'-drift' WHERE receipt_id=NEW.receipt_id;
                        IF NOT FOUND THEN RAISE EXCEPTION 'missing canonical receipt'; END IF;
                    ELSIF TG_ARGV[0]='confirm' THEN
                        NEW.state := 'CONFIRMED';
                        NEW.last_failure := NULL;
                    ELSE
                        NEW.wire := NEW.wire || ' ';
                    END IF;
                    PERFORM nextval('sweep_witness');
                    RETURN NEW;
                END $$;
            """)
            for fault in ("skip", "confirm", "wire", "canonical"):
                receiver_sql("""
                    ALTER SEQUENCE sweep_witness RESTART;
                    CREATE :kind TRIGGER damaged_sweep :phase UPDATE ON nd_async_result_outbox :timing
                    FOR EACH ROW WHEN (NEW.state='NEEDS_ATTENTION')
                    EXECUTE FUNCTION damage_sweep(:'fault');
                """, fault=fault, kind="CONSTRAINT" if fault == "canonical" else "",
                    phase="AFTER" if fault == "canonical" else "BEFORE",
                    timing="DEFERRABLE INITIALLY DEFERRED" if fault == "canonical" else "")
                broken, _ = boot()
                wait_for(lambda: receiver_sql("SELECT is_called FROM sweep_witness;"),
                         lambda value: value == "t", f"expired RESULT reached {fault} trigger")
                wait_for(lambda: "ASYNC_RESULT_WORKER_ATTENTION" in process_log(broken.pid), bool,
                         f"expired RESULT {fault} alarm")
                stop(broken)
                expect(receiver_sql(snapshot), before)
                expect(receiver_sql("SELECT to_jsonb(i) FROM nd_async_inbox i;"), inbox_before)
                if pooled_sweep:
                    expect(receiver_sql(charges), f"{receipt}|outcomes")
                expect(len(wires), 1)
                receiver_sql("DROP TRIGGER damaged_sweep ON nd_async_result_outbox;")
            print("DC-05/DC-23 RESULT sweep PASS: skipped update, false confirmation, wire and Inbox drift rolled back")
        if migrate:
            receiver_sql("UPDATE nd_async_result_outbox SET last_failure='UNCONFIRMED';")
            if reserved_sink:
                send_until = str(expiry + 600)
                source_gate = receiver_sql("SELECT opened FROM nd_inbox_cutover;")
                receiver_sql("UPDATE nd_async_result_outbox SET send_until=send_until-1;")
                cutover("prepare", schema_conflict=True)
                expect(receiver_sql("SELECT opened FROM nd_inbox_cutover;"), source_gate)
                expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
                receiver_sql("UPDATE nd_async_result_outbox SET send_until=:'deadline';", deadline=send_until)
                expect(receiver_sql("SELECT send_until FROM nd_async_result_outbox;"), send_until)
            cutover("prepare", schema_conflict=True)
            expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
            expect(target_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
            expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
            expect(target_sql("SELECT cursor_pos,manifest_version,verified_version IS NULL FROM nd_migration_control;"), "0|0|t")
            expect(target_sql("SELECT opened FROM nd_inbox_cutover;"), "f")
            expect(receiver_sql("SELECT opened FROM nd_inbox_cutover;"), "f")
            target_sql(failure_schema)
            if trace:
                cutover("prepare", schema_conflict=True)
                expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
            target_sql(trace_schema)
            if reserved_sink:
                cutover("prepare", schema_conflict=True)
                expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
                target_sql(binding_schema)
                cutover("prepare", schema_conflict=True)
                expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
                expect(target_sql("SELECT cursor_pos FROM nd_migration_control;"), "0")
                target_sql(terminal_fence)
                cutover("prepare", schema_conflict=True)
                expect(target_sql("SELECT count(*) FROM nd_async_inbox;"), "0")
                expect(target_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
                expect(target_sql("SELECT cursor_pos FROM nd_migration_control;"), "0")
                target_sql(reservation_schema)
            cutover("prepare")
            expect(target_sql("SELECT state,attempts,lease_token IS NULL,last_failure FROM nd_async_result_outbox;"),
                   "PENDING|1|t|UNCONFIRMED")
            expect(target_sql("SELECT opened FROM nd_inbox_cutover;"), "f")
            if reserved_sink:
                expect(target_sql("SELECT result_operation_id,result_send_until FROM nd_async_inbox;"),
                       f"{operation}|{expiry + 600}")
            source_probe, reopened_source = boot()
            target_probe, standby = boot(target_db)
            envelope = json.dumps(wire)
            lookup_path = "/command/query" if callback else "/async/result"
            expect(request(reopened_source, accept_path, envelope, token)[0], 503)
            expect(request(standby, lookup_path, envelope, token)[0], 503)
            if not callback:
                expect(delivery_status(reopened_source)[0], 503)
                expect(delivery_status(standby)[0], 503)
                expect(summary(reopened_source)[0], 503)
                expect(summary(standby)[0], 503)
            expect(len(wires), 1)
            # The migration controller deliberately fails fast on a shared Inbox gate.
            # Quiesce both probe workers before retrying the plan in a new controller.
            for probe, sql in ((source_probe, receiver_sql), (target_probe, target_sql)):
                probe.kill()
                probe.wait(timeout=5)
                wait_for(lambda: sql("SELECT count(*) FROM pg_stat_activity "
                                     "WHERE datname=current_database() AND pid<>pg_backend_pid();"),
                         lambda value: value == "0", "probe database connections drained")
            cutover("activate")
            _, reopened_source = boot()
            restarted_process, restarted = boot(target_db)
        else:
            restarted_process, restarted = boot()
        if not expired and not pooled_sweep:
            expect(next_wire(), original)
        if exhaust or expired or pooled_sweep:
            attempts = 1 if expired else 8
            wire_count = 1 if pooled_sweep else attempts
            for _ in range(3, wire_count + 1):
                expect(next_wire(), original)
            wait_for(lambda: receiver_sql("SELECT state,attempts,lease_token IS NULL,lease_until IS NULL "
                                          "FROM nd_async_result_outbox;"),
                     lambda value: value == f"NEEDS_ATTENTION|{attempts}|t|t", "durable RESULT attention state")
            alarm = "ASYNC_RESULT_WORKER_ATTENTION"
            wait_for(lambda: process_log(restarted_process.pid).count(alarm),
                     lambda value: value == 1, "RESULT attention observer")
            if exhaust:
                ends = completed_attempts(restarted_process)
                expect([row[0] for row in ends], ["TIMEOUT", "NO_VALID_RESPONSE", "MALFORMED"] + ["MISMATCHED"] * 4)
                expect([(row[2], row[3]) for row in ends], [("-", "-")] * 7)
                deadline = "client timeout" if client_timeout else "worker timeout"
                print(f"RESULT attempt diagnostics PASS: {deadline}, disconnect, malformed/mismatched ACKs and failing logger do not confirm")
            restarted_process.kill()
            restarted_process.wait(timeout=5)
            after_restart, restarted = boot()
            status, replay = request(restarted, "/async/accept",
                                     json.dumps(dict(identity=identity, amount=7, expiresAt=expiry)), token)
            expect(status, 200)
            expect(json.loads(replay)["receiptId"], receipt)
            expect(receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"), f"NEEDS_ATTENTION|{attempts}")
            status, view = delivery_status(restarted)
            expect(status, 200)
            expect(json.loads(view), dict(state="NEEDS_ATTENTION", attempts=attempts, sendUntil=1 if expired else expiry + 600,
                                          lastFailure="DEADLINE_ELAPSED" if expired else "ATTEMPTS_EXHAUSTED"))
            expect_summary(restarted, attention=1)
            expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(len(wires), wire_count)
            expect(process_log(after_restart.pid).count(alarm), 0)
            if pooled_sweep:
                expect(receiver_sql(charges), f"{receipt}|outcomes")
                print("DC-18 RESULT sweep PASS: exhausted receipt retains its exact pool charge across restart")
            elif expired:
                print("Automatic RESULT deadline PASS: expired lease is reported once without sending again")
            else:
                print("Automatic RESULT retry bound PASS: mismatched HTTP ACKs never confirm, exact replay exhausts durably")
            return
        wait_for(lambda: target_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                 lambda value: value == "CONFIRMED|2", "matching RESULT acknowledgment")
        if not callback:
            status, view = delivery_status(restarted)
            expect(status, 200)
            expect(json.loads(view), dict(state="CONFIRMED", attempts=2, sendUntil=expiry + 600))
            expect_summary(restarted, confirmed=1)
            saved_wire = target_sql("SELECT wire FROM nd_async_result_outbox;")
            target_sql("""
                UPDATE nd_async_result_outbox SET wire=jsonb_set(wire::jsonb,
                    '{receipt,identity,messageId}',to_jsonb('different-message'::text))::text;
            """)
            expect(delivery_status(restarted), (503, b"UNKNOWN"))
            target_sql("UPDATE nd_async_result_outbox SET wire=:'wire';", wire=saved_wire)
            expect(delivery_status(restarted), (200, view))
        status, replay = request(restarted, accept_path, json.dumps(wire), token, traceparent=other_trace)
        expect(status, 200)
        expect(json.loads(replay)["receiptId"], receipt)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(receiver_sql("SELECT count(*) FROM nd_async_result_outbox;"), "1")
        expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
        expect(sender_sql("SELECT count(*) FROM nd_outbox;"), "0")
        expect(len(wires), 2)
        if trace:
            expect(target_sql(trace_select), receiver_trace)
            spans = []
            for header in trace_headers:
                match = re.fullmatch(rf"00-{root}-([0-9a-f]{{16}})-00", header or "")
                assert match, f"RESULT attempt did not propagate its persisted trace: {header!r}"
                spans.append(match[1])
            assert len(set(spans)) == 2 and parent not in spans and all(int(span, 16) for span in spans)
            assert set(effects).isdisjoint(spans)
            expect(effect_spans(restarted_process), [])
            print("N12-05 Inbox PASS: original trace, fresh local effect spans, RESULT replay without another effect")
            second_log = re.findall(r"^RESULT_ATTEMPT_LOG (.+)$", process_log(restarted_process.pid), re.MULTILINE)
            expect(first_log, [f"{root} {spans[0]}"])
            expect(second_log, [f"{root} {spans[1]}"])
            ends = completed_attempts(restarted_process)
            expect([(row[0], row[2], row[3]) for row in ends], [("MATCHED", root, spans[1])])
            if cancel:
                expect([(row[0], row[2], row[3]) for row in cancelled_ends], [("CANCELLED", root, spans[0])])
                lane = "CALLBACK" if callback else "ASYNC"
                print(f"{lane} RESULT cancellation PASS: worker join leaves original lease and exact replay recovers once")
            exports = wait_for(exported_result_spans, lambda rows: len(rows) >= 2, "second RESULT route export")
            expect(len(exports), 2)
            expect([row[0] for row in exports], [root, root])
            exported_ids = {row[1] for row in exports}
            assert len(exported_ids) == 2 and exported_ids.isdisjoint(spans) and parent not in exported_ids
            lane = "CALLBACK RESULT" if callback else "ASYNC RESULT"
            print(f"{lane} trace PASS: immutable Inbox trace survives restart and lost ACK; attempts use distinct spans")
            print(f"{lane} route export PASS: both committed observations correlate to the original trace")
        else:
            expect(trace_headers, [None, None])
        if migrate:
            expect(request(reopened_source, accept_path, envelope, token)[0], 503)
            if not callback:
                expect(delivery_status(reopened_source)[0], 503)
            expect(receiver_sql("SELECT state,attempts FROM nd_async_result_outbox;"), "LEASED|1")
            expect(receiver_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")
            expect(target_sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(target_sql("SELECT count(*) FROM nd_async_result_outbox;"), "1")
            print("DC-23/DC-30 cross-database RESULT PASS: target resumes original HTTP result, source fenced, no repeated effect")
            print("DC-27/DC-50 RESULT schema PASS: old target rolls back the batch; upgraded target resumes the original plan")
            if callback:
                expect(json.loads(sender_sql("SELECT query_wire FROM nd_result_target;")), wire)
                expect(target_sql("SELECT split_part(payload,':',1) FROM nd_async_inbox;"), operation)
                wrong = dict(wire, callbackOperationId="00000000-0000-4000-8000-000000000000")
                expect(request(restarted, lookup_path, json.dumps(wrong), token)[0], 400)
                print("DC-30/DC-41 CALLBACK cutover PASS: original operation binding and lost RESULT ACK survive receiver migration")
            if reserved_sink:
                print("DC-23/DC-50 ASYNC RESULT binding PASS: changed worker config and migration retain the original operation and deadline")
                print("DC-50 ASYNC RESULT migration fence PASS: inconsistent source or unfenced target cannot commit a batch")
        elif callback:
            expect(json.loads(sender_sql("SELECT query_wire FROM nd_result_target;")), wire)
            print("DC-30 CALLBACK worker PASS: registered wire dispatches automatically; lost RESULT ACK resumes exactly once")
        else:
            print("DC-23/DC-30 automatic RESULT PASS: durable intent, lost ACK restart, exact replay, no confirmation loop")


if __name__ == "__main__":
    binary = Path(sys.argv[1]).resolve(strict=True)
    run(binary)
    worker_fairness(binary)
    worker_sweep_fairness(binary)
    run(binary, migrate=True)
    run(binary, exhaust=True)
    run(binary, exhaust=True, client_timeout=True)
    run(binary, expired=True)
    run(binary, reserved_sink=True, pooled_sweep=True)
    run(binary, capacity=256)
    run(binary, capacity=4096)
    run(binary, capacity=256, catch_full=True)
    run(binary, capacity=4096, catch_full=True)
    run(binary, capacity=256, callback=True)
    run(binary, capacity=256, callback=True, pending_reserve=True)
    run(binary, capacity=4096, callback=True)
    run(binary, capacity=256, reserved_sink=True, pending_reserve=True)
    run(binary, capacity=4096, reserved_sink=True)
    run(binary, capacity=256, reserved_sink=True, compete=True)
    run(binary, capacity=256, reserved_sink=True, mixed=True)
    run(binary, capacity=4096, reserved_sink=True, mixed=True)
    run(binary, gate_timeout=True)
    run(binary, reserved_sink=True, preflight=True)
    run(binary, settle_wait=True)
    run(binary, settle_wait="after-update")
    run(binary, settle_wait="changed-wire")
    for fault in ("changed-claim", "changed-result", "changed-schedule", "concurrent-result"):
        run(binary, reserved_sink=True, settle_wait=fault)
    for fault in ("changed-claim", "changed-result"):
        run(binary, reserved_sink=True, settle_wait=fault, deferred=True)
    for fault in SETTLEMENT_EXIT_FAULTS:
        run(binary, reserved_sink=True, settle_wait=fault)
    for fault in ("claim", "success", "reject", "wire", "schedule", "confirmed", "deadline", "age", "parent"):
        run(binary, reserved_sink=True, inbox_fault=fault)
    run(binary, settle_wait="extended")
    run(binary, send_cutoff=True)
    run(binary, callback=True)
    run(binary, callback=True, cancel=True)
    for outcome in ("success", "reject"):
        run(binary, reserved_sink=True, cancel=True, inbox_stop=outcome)
    run(binary, migrate=True, callback=True)
    run(binary, migrate=True, reserved_sink=True)
    run(binary, reserved_sink=True, corrupt="malformed")
    run(binary, reserved_sink=True, corrupt="late")
    run(binary, reserved_sink=True, corrupt="binding")
    run(binary, reserved_sink=True, corrupt="legacy")
    run(binary, migrate=True, reserved_sink=True, corrupt="malformed")
    run(binary, migrate=True, reserved_sink=True, proof_mode=True)
    for phase in ("pending", "leased"):
        run(binary, reserved_sink=True, proof_mode=True, late_proof=phase)

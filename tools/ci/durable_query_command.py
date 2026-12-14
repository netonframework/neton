"""DC-30 QUERY command wire: real Neton sender/receiver and independent PostgreSQL."""
import hashlib
import json
import re
import secrets
import subprocess
import sys
import tempfile
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start, stop
from durable_outbox_backup import PREPARE, QUARANTINE
from durable_outbox_copy import wait_for
from saga_recovery_capacity import process_log


def run(binary, trace=False):
    with ExitStack() as stack:
        sender_db, _ = stack.enter_context(database("sender"))
        receiver_db, sql = stack.enter_context(database("receiver"))
        send_token, receive_token = secrets.token_hex(32), secrets.token_hex(32)
        readback = []
        if trace:
            sql((ROOT / "neton-durable/sql/postgresql/V037__callback_inbox_trace.sql").read_text())

        def receiver(worker, traced=trace):
            with patch.dict("os.environ", {"DC03_QUERY_COMMAND": "1", "DC03_QUERY_COMMAND_WORKER": str(int(worker)),
                                           "DC03_QUERY_AMBIENT_TRACE": str(int(worker)),
                                           "DC03_QUERY_EFFECT_TRACE": str(int(traced))}):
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
        if trace:
            lineage = "SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox;"
            original = sql(lineage)
            root, parent = original.split("|")
            assert re.fullmatch("[0-9a-f]{32}", root) and re.fullmatch("[0-9a-f]{16}", parent)
            other = "a" * 32 if root != "a" * 32 else "b" * 32
            duplicate = request(target, "/command/accept", raw, receive_token,
                                traceparent=f"00-{other}-{'c' * 16}-01")
            expect(duplicate, (202, value))
            expect(sql(lineage), original)

        process.kill()
        process.wait(timeout=5)
        worker, target = receiver(worker=True)
        wait_for(lambda: sql("SELECT balance,applies FROM ledger;"), lambda value: value == "7|1", "one command effect")
        status, value = request(sender, "/command/query", raw, send_token)
        expect(status, 200)
        terminal = json.loads(value)
        expect(terminal, dict(identity=identity, receiptId=received["receiptId"], state="SUCCEEDED", result="credited:7"))
        expect(request(sender, "/command/accept", raw, send_token), (200, value))
        expect(readback, [readback[0]] * 3)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        observed = []

        def expect_effect(trace_id=None, parent_id=None):
            lines = [line for line in process_log(worker.pid).splitlines() if line.startswith("INBOX_EFFECT_")]
            expect(lines[:len(observed)], observed)
            effect = lines[len(observed):]
            observed.extend(effect)
            if trace_id is None:
                expect(effect, ["INBOX_EFFECT_UNTRACED"])
                return
            logs = [line for line in effect if line.startswith("INBOX_EFFECT_LOG ")]
            expect(len(logs), 1)
            span = re.fullmatch(rf"INBOX_EFFECT_LOG {trace_id} ([0-9a-f]{{16}})", logs[0])
            assert span and span[1] != parent_id and int(span[1], 16), logs
            expect(sorted(effect), [logs[0], f"INBOX_EFFECT_PARENT {trace_id} {span[1]} {parent_id}"])
            return span[1]

        if trace:
            expect(sql(lineage), original)
            first_span = expect_effect(root, parent)
            # An old producer can still commit an untraced receipt to the same worker.
            _, legacy = receiver(worker=False, traced=False)
            older = dict(command, identity=dict(identity, messageId="legacy", invocationId="legacy"))
            expect(request(legacy, "/command/accept", json.dumps(older), receive_token)[0], 202)
            wait_for(lambda: sql("SELECT balance,applies FROM ledger;"), lambda value: value == "14|2",
                     "untraced work on the same worker")
            expect(sql("SELECT receiver_trace_id IS NULL AND receiver_parent_span_id IS NULL "
                       "FROM nd_async_inbox WHERE message_id='legacy';"), "t")
            expect_effect()

            later = dict(command, identity=dict(identity, messageId="after-legacy", invocationId="after-legacy"))
            later_root = "d" * 32 if root != "d" * 32 else "e" * 32
            upstream = "f" * 16
            expect(request(target, "/command/accept", json.dumps(later), receive_token,
                           traceparent=f"00-{later_root}-{upstream}-01")[0], 202)
            wait_for(lambda: sql("SELECT balance,applies FROM ledger;"), lambda value: value == "21|3",
                     "traced work after legacy on the same worker")
            stored_root, later_parent = sql("""
                SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox WHERE message_id='after-legacy';
            """).split("|")
            expect(stored_root, later_root)
            assert re.fullmatch("[0-9a-f]{16}", later_parent) and int(later_parent, 16)
            assert later_parent not in (upstream, parent, first_span)
            later_span = expect_effect(later_root, later_parent)
            assert later_span not in (upstream, parent, first_span)
            expect(sql("SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox "
                       "WHERE message_id='command-original';"), original)
            print("N12-05 QUERY effect PASS: first receiver trace survives duplicate admission and worker replacement")
        else:
            expect_effect()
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

        def enqueue(port, commands=commands, roll_back=False, local_effect=True, prepared=False, mutate=False):
            body = json.dumps(dict(key="original", commands=commands, retentionUntil=deadline + 600,
                                   localEffect=local_effect, rollBack=roll_back, prepared=prepared, lateMutation=mutate))
            return request(port, "/outbox/query-commands", body, token)

        sql("""
            CREATE FUNCTION fail_other() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.target_id='other' THEN RETURN NULL; END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER fail_other BEFORE INSERT ON nd_result_target FOR EACH ROW EXECUTE FUNCTION fail_other();
        """)
        expect(enqueue(port, prepared=True)[0], 500)
        for table in ("nd_submission", "nd_result_plan", "nd_result_target"):
            expect(sql(f"SELECT count(*) FROM {table};"), "0")
        sql("DROP TRIGGER fail_other ON nd_result_target;")
        sql("""
            CREATE FUNCTION drift_query() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_result_target SET query_wire='{}'
                WHERE operation_id=NEW.operation_id AND target_id='other';
                IF NOT FOUND THEN RAISE EXCEPTION 'missing second target'; END IF;
                RETURN NEW;
            END $$;
        """)
        for kind, timing in (("", ""), ("CONSTRAINT", "DEFERRABLE INITIALLY DEFERRED")):
            sql(f"""CREATE {kind} TRIGGER drift_query AFTER INSERT ON fixture_query_effect {timing}
                    FOR EACH ROW EXECUTE FUNCTION drift_query();""")
            for prepared in (False, True):
                expect(enqueue(port, prepared=prepared), (503, b"ADMISSION_REJECTED"))
                for table in ("fixture_query_effect", "nd_submission", "nd_result_plan", "nd_result_target"):
                    expect(sql(f"SELECT count(*) FROM {table};"), "0")
            sql("DROP TRIGGER drift_query ON fixture_query_effect;")
        sql("DROP FUNCTION drift_query();")
        sql((ROOT / "neton-durable/sql/postgresql/V050__sender_terminal_conflict.sql").read_text())
        sql("CREATE SEQUENCE evidence_written;")
        for mutation in ("""
            INSERT INTO nd_remote_result(operation_id,target_id,receipt_id,result_version,state,result)
            VALUES (NEW.operation_id,'other','00000000-0000-4000-8000-000000000001',1,'SUCCEEDED','7');
        """, """
            UPDATE nd_result_target SET terminal_conflict_digest=repeat('a',64),terminal_conflict_at_ms=1
            WHERE operation_id=NEW.operation_id AND target_id='other';
        """):
            sql(f"""
                CREATE FUNCTION drift_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    {mutation}
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing second target'; END IF;
                    PERFORM nextval('evidence_written');
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER drift_evidence AFTER INSERT ON fixture_query_effect
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION drift_evidence();
            """)
            for prepared in (False, True):
                # Sequence advances survive rollback, ruling out rejection before the deferred write.
                sql("SELECT setval('evidence_written',1,false);")
                expect(enqueue(port, prepared=prepared), (503, b"ADMISSION_REJECTED"))
                expect(sql("SELECT is_called FROM evidence_written;"), "t")
                for table in ("fixture_query_effect", "nd_submission", "nd_result_plan", "nd_result_target",
                              "nd_remote_result"):
                    expect(sql(f"SELECT count(*) FROM {table};"), "0")
            sql("DROP TRIGGER drift_evidence ON fixture_query_effect; DROP FUNCTION drift_evidence();")
        expect(enqueue(port, roll_back=True, prepared=True), (409, b"ROLLED_BACK"))
        for table in ("fixture_query_effect", "nd_submission", "nd_result_plan", "nd_result_target"):
            expect(sql(f"SELECT count(*) FROM {table};"), "0")
        status, original = enqueue(port, prepared=True)
        expect(status, 200)
        expect(sql("SELECT operation_id::text FROM nd_result_plan;"), original.decode())
        saved = json.loads(sql("SELECT json_agg(query_wire::json ORDER BY target_id) FROM nd_result_target;"))
        expect(saved, commands)
        process.kill()
        process.wait(timeout=5)
        _, port = boot()
        expect(enqueue(port, list(reversed(commands))), (200, original))
        expect(enqueue(port, prepared=True, mutate=True), (503, b"ADMISSION_REJECTED"))
        expect(enqueue(port, prepared=True), (200, original))
        expect(json.loads(sql("SELECT json_agg(query_wire::json ORDER BY target_id) FROM nd_result_target;")), commands)
        expect(enqueue(port, [dict(first, payload="8"), second])[0], 409)
        expect(enqueue(port, local_effect=False)[0], 409)
        expect(sql("SELECT operation_id::text FROM fixture_query_effect;"), original.decode())
        expect(sql("SELECT count(*) FROM nd_result_target;"), "2")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "0")
        print("DC-30 QUERY intent PASS: local effect, original wires and result plan commit once with the original key")


def cutover_single_plan(stack, binary, source, target, src, target_sql, origin, token, target_binding,
                        check_standby=None, upgrade_plan_schema=None, page_size=1, query_token=None):
    status, digest = request(origin, "/outbox/manifest", "", token)
    expect(status, 200)
    plan = dict(migration="query-result-worker", sourceResource="outbox-fixture", sourceEpoch=1,
                targetResource=target_binding[0], targetEpoch=target_binding[1], targetIncarnation=str(uuid.uuid4()),
                sourceSnapshotDigest=digest.decode(), outboxManaged=True)
    plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True).encode()).hexdigest()
    controller = "query-controller"
    for sql, resource in ((src, plan["sourceResource"]), (target_sql, plan["targetResource"])):
        sql("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
            VALUES (:'local',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
            VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true);
        """, local=resource, token=controller, **plan)

    def migration(uri, resource, peer=None):
        cfg = {"RESOURCE": resource}
        if peer is not None:
            cfg["PEER"] = f"http://127.0.0.1:{peer}"
        return start(stack, binary, "migration", uri, token, cutover=cfg)[1]

    reserve = migration(target, plan["targetResource"])
    retire = migration(source, plan["sourceResource"], reserve)
    importer = migration(target, plan["targetResource"], retire)

    def control(port, action, version):
        envelope = dict(plan=plan, token=controller, version=version, digest=digest.decode())
        return request(port, f"/migration/cutover/{action}", json.dumps(envelope), token)

    status, page = request(origin, "/outbox/export", json.dumps(dict(after=None, limit=page_size)), token)
    expect(status, 200)
    page = json.loads(page)
    expect(len(json.loads(page["rows"])), page_size)
    batch = dict(plan=plan, token=controller, id="query-page", expectedVersion=0, cursor=0, nextCursor=page_size, page=page)
    if upgrade_plan_schema is not None:
        expect(request(importer, "/migration/cutover/copy-outbox", json.dumps(batch), token)[0], 409)
        for table in ("nd_submission", "nd_result_plan", "nd_result_target", "nd_migration_batch"):
            expect(target_sql(f"SELECT count(*) FROM {table};"), "0")
        expect(target_sql("SELECT cursor_pos FROM nd_migration_control WHERE resource_id=:'resource';",
                          resource=plan["targetResource"]), "0")
        target_sql(upgrade_plan_schema)
    expect(request(importer, "/migration/cutover/copy-outbox", json.dumps(batch), token)[0], 200)
    expect(control(retire, "verify", 0), (200, b"VERIFIED"))
    expect(control(retire, "retire-outbox", 0)[0], 200)
    expect(control(importer, "verify", 1), (200, b"VERIFIED"))
    authority = dict(RESOURCE=plan["targetResource"], PEER=f"http://127.0.0.1:{retire}",
                     AUTHORITY_PLAN=json.dumps(plan), AUTHORITY_VERSION="1")
    if query_token:
        authority["QUERY_TOKEN"] = query_token
    if check_standby is not None:
        _, standby = start(stack, binary, "migration", target, token, cutover=authority)
        check_standby(standby)
    status, receipt = control(importer, "activate-outbox", 1)
    expect(status, 200)
    expect(control(importer, "activate-outbox", 1), (200, receipt))
    return authority


def verify_dispatch(binary, migrate=False, settle_wait=False, locked_expired=False, interrupt=None, restore=False,
                    accept_cutoff=False, retention_cutoff=False, integrity=False, claim_fault=False, routed=False,
                    fairness=False, sweep_fairness=False, claim_fairness=None, terminal_first=False):
    with ExitStack() as stack:
        sender_db, src = stack.enter_context(database("outbox_migration" if migrate else "outbox"))
        receiver_db, dst = stack.enter_context(database("receiver"))
        target_uri, target_sql = stack.enter_context(database("outbox_migration")) if migrate else (None, None)
        restored_uri, restored_sql = stack.enter_context(database("outbox")) if restore else (None, None)
        target_binding = ("query-standby", 2)
        for migration in ("V034__sender_query_command_intent.sql", "V035__sender_query_dispatch.sql",
                          "V036__sender_command_trace.sql"):
            schema = (ROOT / "neton-durable/sql/postgresql" / migration).read_text()
            src(schema)
            if migrate:
                target_sql(schema)
        if migrate:
            target_sql("UPDATE nd_outbox_writer SET resource_id=:'id',generation=2,writable=false;",
                       id=target_binding[0])
        send_token, receive_token, evidence_token = (secrets.token_hex(32) for _ in range(3))
        stop_token = secrets.token_hex(32)
        accepted, release = threading.Event(), threading.Event()
        second_accepted, release_second = threading.Event(), threading.Event()
        mismatch, allow_terminal = threading.Event(), threading.Event()
        held_terminal, release_terminal = threading.Event(), threading.Event()
        terminal_reply_attempted = threading.Event()
        proof_checks = []
        wires, receipts, lookups = [], [], []
        observed = []

        def boot_receiver(worker):
            with patch.dict("os.environ", {"DC03_QUERY_COMMAND": "1", "DC03_QUERY_COMMAND_WORKER": str(int(worker))}):
                return start(stack, binary, "receiver", receiver_db, receive_token)

        receiver, receiver_port = boot_receiver(worker=terminal_first)

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                held = False
                if routed and self.path == "/migration/cutover/retirement":
                    expect(self.headers["Authorization"], f"Bearer {send_token}")
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    if proof_checks:
                        status, payload = 503, b"UNKNOWN"
                    else:
                        status, payload = request(retirement_port, self.path, raw, send_token)
                    proof_checks.append(status)
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                    return
                expect(self.headers["Authorization"], f"Bearer {receive_token}")
                expect(self.headers["traceparent"], None)  # Local correlation does not opt into propagation.
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                if integrity or terminal_first or claim_fairness == "event-conflict":
                    observed.append((self.path, json.loads(raw)["identity"]["messageId"]))
                status, payload = request(receiver_port, self.path, raw, receive_token)
                if self.path == "/command/accept":
                    expect(status, 202)
                    wires.append(raw)
                    receipts.append(json.loads(payload)["receiptId"])
                    if len(wires) == 1:
                        accepted.set()
                        expect(release.wait(8), True)
                        if not any((claim_fault, settle_wait, locked_expired, accept_cutoff, retention_cutoff,
                                    integrity, fairness, sweep_fairness, claim_fairness, terminal_first)):
                            self.close_connection = True
                            return
                    elif settle_wait or interrupt:
                        second_accepted.set()
                        expect(release_second.wait(8), True)
                else:
                    expect(self.path, "/command/query")
                    lookups.append(raw)
                    if (status == 200 and (migrate or interrupt == "REVOKED")
                            and allow_terminal.is_set() and not held_terminal.is_set()):
                        held = True
                        held_terminal.set()
                        release_terminal.wait(8)
                    if status == 200 and not allow_terminal.is_set():
                        wrong = json.loads(payload)
                        wrong["receiptId"] = "00000000-0000-4000-8000-000000000000"
                        payload = json.dumps(wrong).encode()
                        mismatch.set()
                try:
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except OSError:
                    if not (retention_cutoff and held):
                        raise
                finally:
                    if held:
                        terminal_reply_attempted.set()

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(release.set)
        stack.callback(release_second.set)
        stack.callback(release_terminal.set)

        def boot_sender(uri=sender_db, binding=None, dispatch=True):
            with patch.dict("os.environ", {"DC03_QUERY_COMMAND_ENQUEUE": "1",
                                           "DC03_SENDER_EVIDENCE_POLICY": "1",
                                           "DC03_QUERY_DISPATCH_LOOKUP": f"http://127.0.0.1:{relay.server_port}/command/query",
                                           "DC03_QUERY_COMMAND_TOKEN": receive_token,
                                           "DC03_RESULT_NAMESPACE": "dc03-command",
                                           "DC03_RESULT_PEER_LEDGER": f"http://127.0.0.1:{relay.server_port}",
                                           "DC03_RESULT_PEER_AUDIT": f"http://127.0.0.1:{relay.server_port}",
                                           "DC03_RESULT_PUSH_TOKEN_LEDGER": evidence_token}
                            | ({"DC03_QUERY_DISPATCH_URL": f"http://127.0.0.1:{relay.server_port}/command/accept"} if dispatch else {})
                            | ({"DC03_EXPORT_RESULT_TRACE": "1"} if claim_fault and not dispatch else {})
                            | ({"DC03_COMMAND_STOP_TOKEN": stop_token}
                               if interrupt == "CANCELLED" or integrity or fairness or claim_fairness else {})
                            | ({"DC03_COMMAND_HTTP_TIMEOUT_MS": "2500"} if interrupt == "CLIENT_TIMEOUT" else {})):
                return start(stack, binary, "outbox", uri, send_token, outbox_drain=migrate, outbox_binding=binding,
                             trace={"COMMAND_LOG": "1"})

        sender, sender_port = boot_sender(dispatch=not (locked_expired or claim_fault or sweep_fairness or claim_fairness))
        deadline = int(src("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+:'seconds';",
                           seconds=6 if accept_cutoff or retention_cutoff else 600))
        digest = hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "7"]').hexdigest()
        identity = dict(protocolVersion=1, namespace="dc03-command", tenant="local", source="orders", target="ledger",
                        messageId="command-dispatch", invocationId="command-dispatch", requestDigest=digest)
        command = dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=deadline,
                       payload="7", kind="COMMAND", replyMode="QUERY")
        retention = deadline + (2 if retention_cutoff else 600)
        submission = json.dumps(dict(key="dispatch", commands=[command], retentionUntil=retention))
        trace_id = "1" * 32
        status, operation = request(sender_port, "/outbox/query-commands", submission, send_token,
                                    traceparent=f"00-{trace_id}-{'2' * 16}-01")
        expect(status, 200)

        def attempt_logs(worker):
            return re.findall(r"^COMMAND_HTTP_END (attempt|lookup) (\w+) (\d+) ([0-9a-f]{32}) ([0-9a-f]{16})$",
                              process_log(worker.pid), re.MULTILINE)

        if claim_fairness:
            if claim_fairness not in ("send", "poll", "event-conflict"):
                raise ValueError(claim_fairness)
            polling = claim_fairness == "poll"
            key = "command-peer"
            peer = dict(command, identity=dict(identity, messageId=key, invocationId=key))
            body = json.dumps(dict(key=key, commands=[peer], retentionUntil=retention))
            expect(request(sender_port, "/outbox/query-commands", body, send_token)[0], 200)
            release.set()
            if polling:
                # Obtain both receipts before enabling receiver effects or terminal responses.
                _, staging_port = boot_sender()
                wait_for(lambda: src("SELECT count(*) FROM nd_result_target WHERE query_dispatch->>'state'='HANDED_OFF';"),
                         lambda count: count == "2", "both QUERY handoffs before poll fault")
                expect(request(staging_port, "/fixture/command-worker/stop", "", stop_token), (200, b"stopped"))
                src("UPDATE nd_result_target SET query_dispatch=query_dispatch-'nextPollAt'-'token'-'leaseUntil';")
                lookups.clear()

            # Both due times coalesce to zero. Use the dispatcher's UUID tie-break, not enqueue order.
            broken, healthy = src("SELECT message_id FROM nd_result_target ORDER BY operation_id,target_id;").splitlines()
            snapshot = "SELECT to_jsonb(t) FROM nd_result_target t WHERE message_id=:'id';"
            original = src(snapshot, id=broken)
            if claim_fairness == "event-conflict":
                # Neither QUERY has a lease or retry schedule. Add an EVENT to the
                # first due operation without changing its valid plan or submission.
                expect(src("SELECT count(*) FROM nd_result_target WHERE query_dispatch IS NULL;"), "2")
                op = src("SELECT operation_id FROM nd_result_target WHERE message_id=:'id';", id=broken)
                expect(src("""
                    INSERT INTO nd_outbox(namespace,tenant,caller_scope,operation_id,destination,target_id,
                        subscription_version,operation_type,schema_version,kind,reply_mode,payload,accept_until,execute_until)
                    SELECT p.namespace,p.tenant,p.caller_scope,p.operation_id,'ledger',t.target_id,
                           1,'credit',1,'EVENT','NONE','7',t.accept_until,t.accept_until
                    FROM nd_result_plan p JOIN nd_result_target t USING(operation_id)
                    WHERE p.operation_id=:'op' RETURNING operation_id;
                """, op=op), op)
                # A provisional claim followed by rollback or PLAN_INTEGRITY
                # quarantine is not a skip. nextval survives either outcome.
                src("""
                    CREATE SEQUENCE conflicted_query_claim;
                    CREATE FUNCTION witness_query_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM nextval('conflicted_query_claim');
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER witness_query_claim BEFORE UPDATE OF query_dispatch ON nd_result_target
                        FOR EACH ROW WHEN (OLD.operation_id=:'op' AND OLD.query_dispatch IS NULL
                            AND NEW.query_dispatch->>'state'='LEASED') EXECUTE FUNCTION witness_query_claim();
                """, op=op)
                stop(receiver)
                _, receiver_port = boot_receiver(worker=True)
                allow_terminal.set()
                worker, worker_port = boot_sender()
                settled = """
                    SELECT r.receipt_id,r.state,r.result FROM nd_remote_result r
                    JOIN nd_result_target t USING(operation_id,target_id) WHERE t.message_id=:'id';
                """
                wait_for(lambda: src(settled, id=healthy), bool, "healthy QUERY settles past conflicting EVENT")
                expect(src("SELECT is_called FROM conflicted_query_claim;"), "f")
                expect(src(snapshot, id=broken), original)
                expect(src(settled, id=broken), "")
                expect({msg for _, msg in observed}, {healthy})
                expect([json.loads(raw)["identity"]["messageId"] for raw in wires], [healthy])
                expect(src(settled, id=healthy), f"{receipts[0]}|SUCCEEDED|credited:7")
                expect(dst("SELECT balance,applies FROM ledger;"), "7|1")

                expect(src("DELETE FROM nd_outbox WHERE operation_id=:'op' RETURNING operation_id;", op=op), op)
                wait_for(lambda: src(settled, id=broken), bool, "same dispatcher resumes original QUERY after EVENT removal")
                expect(request(worker_port, "/fixture/command-worker/stop", "", stop_token), (200, b"stopped"))
                expect(worker.poll(), None)
                expect(src("SELECT last_value,is_called FROM conflicted_query_claim;"), "1|t")
                expected = {item["identity"]["messageId"]: item for item in (command, peer)}
                expect([json.loads(raw) for raw in wires], [expected[healthy], expected[broken]])
                expect(src(settled, id=broken), f"{receipts[1]}|SUCCEEDED|credited:7")
                expect(src(settled, id=healthy), f"{receipts[0]}|SUCCEEDED|credited:7")
                expect(len(set(receipts)), 2)
                expect(src("SELECT count(*) FROM nd_remote_result;"), "2")
                expect(dst("SELECT balance,applies FROM ledger;"), "14|2")
                print("DC-30 QUERY PASS: conflicting EVENT blocks even provisional claim; repair restores original plan")
                return
            src("""
                CREATE SEQUENCE failed_query_claim;
                CREATE FUNCTION fail_query_head() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM nextval('failed_query_claim');
                    RAISE EXCEPTION 'persistent QUERY claim failure';
                END $$;
                CREATE TRIGGER fail_query_head BEFORE UPDATE OF query_dispatch ON nd_result_target
                    FOR EACH ROW WHEN (NEW.message_id=:'broken' AND NEW.query_dispatch->>'state'=:'state'
                        AND NEW.query_dispatch->>'token' IS NOT NULL)
                    EXECUTE FUNCTION fail_query_head();
            """, broken=broken, state="HANDED_OFF" if polling else "LEASED")
            stop(receiver)
            _, receiver_port = boot_receiver(worker=True)
            if polling:
                wait_for(lambda: dst("SELECT balance,applies FROM ledger;"), lambda row: row == "14|2",
                         "both terminal results ready before poll claims")
            allow_terminal.set()
            worker, worker_port = boot_sender()
            settled = """
                SELECT r.receipt_id,r.state,r.result FROM nd_remote_result r
                JOIN nd_result_target t USING(operation_id,target_id) WHERE t.message_id=:'id';
            """

            def messages(rows):
                return [json.loads(raw)["identity"]["messageId"] for raw in rows]

            def check_results(resolved):
                sent = [healthy, broken] if polling else resolved
                expect(sorted(messages(wires)), sorted(sent))
                expect(len(set(receipts)), len(sent))
                by_message = dict(zip(messages(wires), receipts, strict=True))
                for msg in resolved:
                    expect(src(settled, id=msg), f"{by_message[msg]}|SUCCEEDED|credited:7")
                expect(dst("SELECT balance,applies FROM ledger;"), f"{7 * len(sent)}|{len(sent)}")

            wait_for(lambda: src("SELECT last_value FROM failed_query_claim;"), lambda n: int(n) >= 2,
                     f"persistent first QUERY {claim_fairness} claim failure")
            wait_for(lambda: src(settled, id=healthy), bool, "later same-lane QUERY settles before repair")
            expect(src(snapshot, id=broken), original)
            expect(src(settled, id=broken), "")
            expect(set(messages(lookups)), {healthy})
            check_results([healthy])

            src("DROP TRIGGER fail_query_head ON nd_result_target;")
            wait_for(lambda: src(settled, id=broken), bool, "same QUERY worker settles repaired head")
            expect(request(worker_port, "/fixture/command-worker/stop", "", stop_token), (200, b"stopped"))
            expect(worker.poll(), None)
            expect(src("SELECT count(*) FROM nd_remote_result;"), "2")
            if polling:
                expect(messages(lookups), [healthy, broken])
            check_results([healthy, broken])
            print(f"QUERY {claim_fairness} PASS: same-lane progress before repair, both receipts settle once")
            return

        if sweep_fairness:
            # Stage every intent before the only dispatcher starts. UUID order, not
            # submission order, breaks the deadline tie between exhausted rows.
            for key in ("exhausted-a", "exhausted-b"):
                expired = dict(command, identity=dict(identity, messageId=key, invocationId=key))
                body = json.dumps(dict(key=key, commands=[expired], retentionUntil=retention))
                expect(request(sender_port, "/outbox/query-commands", body, send_token)[0], 200)
            broken, other = src("""
                UPDATE nd_result_target SET query_dispatch='{"state":"RETRY","attempts":8}'
                WHERE message_id LIKE 'exhausted-%';
                SELECT message_id FROM nd_result_target WHERE message_id LIKE 'exhausted-%'
                ORDER BY accept_until,operation_id,target_id;
            """).splitlines()
            src("""
                CREATE SEQUENCE broken_sweep_seen;
                CREATE TABLE leaked_sweep(message_id text);
                CREATE FUNCTION break_quarantine() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO leaked_sweep VALUES (NEW.message_id);
                    PERFORM nextval('broken_sweep_seen');
                    RAISE EXCEPTION 'persistent QUERY quarantine failure';
                END $$;
                CREATE TRIGGER break_quarantine BEFORE UPDATE OF query_dispatch ON nd_result_target
                    FOR EACH ROW WHEN (NEW.message_id=:'broken' AND NEW.query_dispatch->>'state'='NEEDS_ATTENTION')
                    EXECUTE FUNCTION break_quarantine();
            """, broken=broken)
            stop(receiver)
            _, receiver_port = boot_receiver(worker=True)
            release.set()
            allow_terminal.set()
            worker, _ = boot_sender()
            # The failed batch and failed singleton must both reach the trigger.
            wait_for(lambda: src("SELECT last_value FROM broken_sweep_seen;"), lambda n: int(n) >= 2,
                     "QUERY exhausted batch and isolated quarantine both failed")
            settled = "SELECT receipt_id,state,result FROM nd_remote_result WHERE operation_id=:'id';"
            wait_for(lambda: src(settled, id=operation.decode()), lambda value: value.endswith("|SUCCEEDED|credited:7"),
                     "healthy QUERY settles despite persistent quarantine failure")
            quarantined = """
                SELECT count(*) FROM nd_result_target WHERE message_id LIKE 'exhausted-%'
                  AND query_dispatch='{"state":"NEEDS_ATTENTION","attempts":8,"lastFailure":"ATTEMPTS_EXHAUSTED"}';
            """
            wait_for(lambda: src(quarantined), lambda count: count == "1", "later exhausted QUERY quarantined")
            expect(src("SELECT message_id FROM nd_result_target WHERE query_dispatch->>'state'='NEEDS_ATTENTION';"), other)
            expect(src("""SELECT query_dispatch='{"state":"RETRY","attempts":8}' FROM nd_result_target
                          WHERE message_id=:'broken';""", broken=broken), "t")
            expect(src("SELECT count(*) FROM leaked_sweep;"), "0")
            expect([json.loads(raw) for raw in wires], [command])
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")

            src("DROP TRIGGER break_quarantine ON nd_result_target;")
            wait_for(lambda: src(quarantined), lambda count: count == "2", "same QUERY worker revisits repaired row")
            expect(worker.poll(), None)
            expect(src(settled, id=operation.decode()), f"{receipts[0]}|SUCCEEDED|credited:7")
            expect(src("SELECT count(*) FROM nd_remote_result;"), "1")
            expect(src("SELECT count(*) FROM leaked_sweep;"), "0")
            expect([json.loads(raw) for raw in wires], [command])
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            print("QUERY sweep PASS: failed quarantine cannot starve healthy work; same worker revisits repaired row")
            return

        if claim_fault:
            src("""
                CREATE TABLE leaked_claim(state text);
                CREATE SEQUENCE query_claim_witness;
                CREATE SEQUENCE query_poll_witness;
                CREATE FUNCTION damage_query_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_ARGV[0]='skip' THEN
                        PERFORM nextval(CASE WHEN NEW.query_dispatch->>'state'='LEASED'
                            THEN 'query_claim_witness' ELSE 'query_poll_witness' END::regclass);
                        INSERT INTO leaked_claim VALUES (NEW.query_dispatch->>'state');
                        RETURN NULL;
                    ELSIF TG_WHEN='BEFORE' THEN
                        NEW.command_trace_id := NULL;
                        NEW.command_parent_span_id := NULL;
                        PERFORM nextval('query_claim_witness');
                    ELSE
                        UPDATE nd_result_target SET query_dispatch=jsonb_set(query_dispatch,'{receiptId}',
                            to_jsonb(gen_random_uuid()))
                            WHERE operation_id=NEW.operation_id AND target_id=NEW.target_id;
                        PERFORM nextval('query_poll_witness');
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER damage_send BEFORE UPDATE OF query_dispatch ON nd_result_target
                    FOR EACH ROW WHEN (NEW.query_dispatch->>'state'='LEASED') EXECUTE FUNCTION damage_query_claim(:'fault');
                CREATE TRIGGER damage_poll :timing UPDATE OF query_dispatch ON nd_result_target
                    FOR EACH ROW WHEN (OLD.query_dispatch->>'state'='HANDED_OFF'
                        AND OLD.query_dispatch->>'token' IS NULL AND NEW.query_dispatch->>'token' IS NOT NULL)
                    EXECUTE FUNCTION damage_query_claim(:'fault');
            """, fault=str(claim_fault), timing="BEFORE" if claim_fault == "skip" else "AFTER")
            snapshot = "SELECT query_dispatch,command_trace_id,command_parent_span_id FROM nd_result_target FOR UPDATE;"
            original = src(snapshot)
            expect(original.split("|")[1], trace_id)
            damaged, _ = boot_sender()
            wait_for(lambda: src("SELECT is_called FROM query_claim_witness;"), lambda seen: seen == "t",
                     "QUERY send claim trace changed")
            expect(src(snapshot), original)
            stop(damaged)
            expect(src("SELECT count(*) FROM leaked_claim;"), "0")
            expect((wires, lookups), ([], []))
            src("DROP TRIGGER damage_send ON nd_result_target;")
            release.set()
            worker, _ = boot_sender()
            wait_for(lambda: src("SELECT is_called FROM query_poll_witness;"), lambda seen: seen == "t",
                     "QUERY poll claim receipt changed")
            expect(src("SELECT query_dispatch->>'state',query_dispatch->>'receiptId',"
                       "query_dispatch->>'token' IS NULL,command_trace_id FROM nd_result_target FOR UPDATE;"),
                   f"HANDED_OFF|{receipts[0]}|t|{trace_id}")
            stop(worker)
            expect(src("SELECT count(*) FROM leaked_claim;"), "0")
            expect(lookups, [])
            expect(len(wires), 1)
            src("DROP TRIGGER damage_poll ON nd_result_target;")
            stop(receiver)
            _, receiver_port = boot_receiver(worker=True)
            allow_terminal.set()
            boot_sender()
            wait_for(lambda: src("SELECT state FROM nd_remote_result;"), lambda state: state == "SUCCEEDED",
                     "original QUERY handoff recovered")
            expect(len(wires), 1)
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            print("QUERY claim rollback PASS: original trace and receipt, one send and effect")
            return
        def reject_changed_isolation(field):
            snapshot = "SELECT to_jsonb(t) FROM nd_result_target t WHERE message_id='command-dispatch' FOR UPDATE;"
            before = src(snapshot)
            src("""
                CREATE SEQUENCE isolation_witness;
                CREATE FUNCTION change_isolation() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_result_target SET query_dispatch=query_dispatch-TG_ARGV[0]
                    WHERE operation_id=NEW.operation_id AND target_id=NEW.target_id;
                    PERFORM nextval('isolation_witness');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER change_isolation AFTER UPDATE ON nd_result_target
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (NEW.query_dispatch->>'state'='NEEDS_ATTENTION'
                          AND NEW.query_dispatch->>:'field' IS NOT NULL)
                    EXECUTE FUNCTION change_isolation(:'field');
            """, field=field)
            damaged, _ = boot_sender()
            wait_for(lambda: src("SELECT is_called FROM isolation_witness;"), lambda seen: seen == "t",
                     f"QUERY isolation reached deferred {field} change")
            expect(src(snapshot), before)
            stop(damaged)
            src("DROP TRIGGER change_isolation ON nd_result_target;")

        if locked_expired:
            src("""
                UPDATE nd_result_target SET query_dispatch='{"state":"RETRY","attempts":8}'
                WHERE message_id='command-dispatch';
            """)
            reject_changed_isolation("attempts")
            expect((wires, lookups), ([], []))
            live = dict(command, identity=dict(identity, messageId="unblocked", invocationId="unblocked"))
            body = json.dumps(dict(key="live", commands=[live], retentionUntil=deadline + 600))
            expect(request(sender_port, "/outbox/query-commands", body, send_token)[0], 200)
            snapshot = "SELECT to_jsonb(t) FROM nd_result_target t ORDER BY message_id FOR UPDATE;"
            before = src(snapshot)
            src("""
                CREATE SEQUENCE query_sweep_claim_witness;
                CREATE FUNCTION damage_query_sweep() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_result_target SET query_dispatch=query_dispatch-'attempts'
                    WHERE message_id='command-dispatch' AND query_dispatch->>'state'='NEEDS_ATTENTION'
                      AND query_dispatch->>'lastFailure'='ATTEMPTS_EXHAUSTED';
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing prior QUERY sweep'; END IF;
                    PERFORM nextval('query_sweep_claim_witness');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER damage_query_sweep AFTER UPDATE ON nd_result_target
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (NEW.message_id='unblocked' AND NEW.query_dispatch->>'state'='LEASED')
                    EXECUTE FUNCTION damage_query_sweep();
            """)
            damaged, _ = boot_sender()
            wait_for(lambda: src("SELECT is_called FROM query_sweep_claim_witness;"), lambda seen: seen == "t",
                     "QUERY claim changed the exhausted target in the same transaction")
            # Wait for the witnessed transaction to finish before stopping the worker.
            expect(src(snapshot), before)
            stop(damaged)
            expect((wires, lookups), ([], []))
            expect(dst("SELECT balance,applies FROM ledger;"), "0|0")
            src("DROP TRIGGER damage_query_sweep ON nd_result_target;")
            print("DC-05/DC-39 QUERY PASS: claim-trigger drift rolls back both targets before HTTP")
            with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM nd_result_target "
                                    "WHERE message_id='command-dispatch' FOR UPDATE;",
                                    "exhausted QUERY row"):
                boot_sender()
                expect(accepted.wait(4), True)
                expect(json.loads(wires[0])["identity"]["messageId"], "unblocked")
                release.set()
                wait_for(lambda: src("SELECT query_dispatch->>'state' FROM nd_result_target WHERE message_id='unblocked';"),
                         lambda state: state == "HANDED_OFF", "live QUERY handoff while exhausted row is locked")
                expect(src("SELECT query_dispatch->>'state' FROM nd_result_target WHERE message_id='command-dispatch';"),
                       "RETRY")
            wait_for(lambda: src("SELECT query_dispatch->>'state' FROM nd_result_target WHERE message_id='command-dispatch';"),
                     lambda state: state == "NEEDS_ATTENTION", "exhausted QUERY quarantined after lock release")
            boot_receiver(worker=True)
            wait_for(lambda: dst("SELECT balance,applies FROM ledger;"), lambda value: value == "7|1",
                     "only the live QUERY changes business state")
            expect(len(wires), 1)
            print("DC-11 QUERY cleanup PASS: locked exhausted row does not block live handoff; later quarantined")
            return
        if not accepted.wait(8):
            raise AssertionError(f"No durable receipt; dispatch={src('SELECT query_dispatch FROM nd_result_target;')!r}")
        expect(src("SELECT query_dispatch->>'state',query_dispatch->>'attempts' FROM nd_result_target;"), "LEASED|1")
        if terminal_first:
            # The single dispatcher is still waiting on the original 202. An exhausted
            # sentinel witnesses its next sweep without a second delivery or a sleep.
            sentinel = dict(command, identity=dict(identity, messageId="next-pass", invocationId="next-pass"))
            body = json.dumps(dict(key="next-pass", commands=[sentinel], retentionUntil=retention))
            expect(request(sender_port, "/outbox/query-commands", body, send_token)[0], 200)
            expect(src("""
                UPDATE nd_result_target SET query_dispatch='{"state":"RETRY","attempts":8}'
                WHERE message_id='next-pass' AND query_dispatch IS NULL RETURNING message_id;
            """), "next-pass")
            _, raw = wait_for(lambda: request(receiver_port, "/command/query", json.dumps(command), receive_token),
                              lambda reply: reply[0] == 200, "receiver terminal before first send reply")
            terminal = dict(identity=identity, receiptId=receipts[0], state="SUCCEEDED", result="credited:7")
            expect(json.loads(raw), terminal)
            evidence = dict(operationId=operation.decode(), receipt=terminal)

            def observe_terminal():
                return request(sender_port, "/outbox/results/observe", json.dumps(evidence), evidence_token)

            snapshot = """
                SELECT query_dispatch->>'state',query_dispatch->>'receiptId',query_dispatch->>'attempts',
                       query_dispatch->>'token' IS NULL,query_dispatch->>'leaseUntil' IS NULL,command_trace_id
                FROM nd_result_target WHERE message_id='command-dispatch';
            """
            settled = f"HANDED_OFF|{receipts[0]}|1|t|t|{trace_id}"
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            ack = observe_terminal()
            expect(ack[0], 200)
            expect(json.loads(ack[1]), dict(protocolVersion=1, result=evidence))
            expect(src(snapshot), settled)
            expect(attempt_logs(sender), [])
            release.set()
            logs = wait_for(lambda: attempt_logs(sender), bool, "delayed RECEIVED response processed")
            expect([(kind, outcome, trace) for kind, outcome, _, trace, _ in logs],
                   [("attempt", "RECEIVED_RESPONSE", trace_id)])
            wait_for(lambda: src("SELECT query_dispatch->>'state' FROM nd_result_target WHERE message_id='next-pass';"),
                     lambda state: state == "NEEDS_ATTENTION", "dispatcher passed delayed send settlement")
            expect(observe_terminal(), ack)
            expect(src(snapshot), settled)
            expect(src("SELECT operation_id,receipt_id,state,result FROM nd_remote_result;"),
                   f"{operation.decode()}|{receipts[0]}|SUCCEEDED|credited:7")
            expect(observed, [("/command/accept", identity["messageId"])])
            expect([json.loads(wire) for wire in wires], [command])
            expect(lookups, [])
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            print("DC-30 QUERY terminal first PASS: original receipt supersedes lease; delayed ACK cannot resend")
            return
        expect(dst("SELECT balance,applies FROM ledger;"), "0|0")
        if accept_cutoff == "leased":
            status, raw = request(receiver_port, "/command/query", json.dumps(command), receive_token)
            expect(status, 202)
            received = json.loads(raw)
            expect(received["receiptId"], receipts[0])
            body = json.dumps(dict(operationId=operation.decode(), receipt=received))
            expect(request(sender_port, "/outbox/results/handoff", body, evidence_token), (200, b"APPLIED"))
            query = """SELECT query_dispatch->>'state',query_dispatch->>'receiptId',query_dispatch->>'attempts'
                       FROM nd_result_target;"""
            expect(src(query), f"HANDED_OFF|{receipts[0]}|1")
            release.set()
            wait_for(lambda: attempt_logs(sender), lambda logs: any(log[0] == "attempt" for log in logs),
                     "original send attempt finished")
            wait_for(lambda: len(lookups), bool, "late handoff starts polling")
            expect(src(query), f"HANDED_OFF|{receipts[0]}|1")
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            expect([json.loads(wire) for wire in wires], [command])
            expect(dst("SELECT balance,applies FROM ledger;"), "0|0")
            print("DC-05/DC-39 QUERY handoff PASS: independent receipt supersedes live token without terminal ACK")
            return
        if fairness:
            release.set()
            wait_for(lambda: src("SELECT query_dispatch->>'state' FROM nd_result_target;"),
                     lambda state: state == "HANDED_OFF", "original QUERY handoff before send fault")
            expect(request(sender_port, "/fixture/command-worker/stop", "", stop_token), (200, b"stopped"))
            original_log = attempt_logs(sender)[0]
            expect((original_log[0], original_log[1], original_log[3]), ("attempt", "RECEIVED_RESPONSE", trace_id))
            fresh = dict(command, identity=dict(identity, messageId="fresh-send", invocationId="fresh-send"))
            fresh_trace = "3" * 32
            body = json.dumps(dict(key="fresh-send", commands=[fresh], retentionUntil=retention))
            status, fresh_op = request(sender_port, "/outbox/query-commands", body, send_token,
                                       traceparent=f"00-{fresh_trace}-{'4' * 16}-01")
            expect(status, 200)
            src("""
                UPDATE nd_result_target SET query_dispatch=query_dispatch-'nextPollAt'-'token'-'leaseUntil'
                WHERE message_id='command-dispatch';
                CREATE SEQUENCE suppressed_send;
                CREATE TABLE leaked_send(message_id text);
                CREATE FUNCTION suppress_fresh_send() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO leaked_send VALUES (NEW.message_id);
                    PERFORM nextval('suppressed_send');
                    RETURN NULL;
                END $$;
                CREATE TRIGGER suppress_fresh_send BEFORE UPDATE OF query_dispatch ON nd_result_target
                    FOR EACH ROW WHEN (NEW.message_id='fresh-send' AND NEW.query_dispatch->>'state'='LEASED')
                    EXECUTE FUNCTION suppress_fresh_send();
            """)
            stop(receiver)
            _, receiver_port = boot_receiver(worker=True)
            wait_for(lambda: dst("SELECT balance,applies FROM ledger;"), lambda value: value == "7|1",
                     "original QUERY terminal available before dispatcher restart")
            allow_terminal.set()
            # SKIP LOCKED keeps the terminal poll ineligible until a real send claim has failed.
            with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM nd_result_target "
                                    "WHERE message_id='command-dispatch' FOR UPDATE;", "original QUERY poll"):
                worker, _ = boot_sender()
                wait_for(lambda: src("SELECT is_called FROM suppressed_send;"), lambda seen: seen == "t",
                         "fresh QUERY send suppressed before terminal poll")
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            settled = "SELECT receipt_id,state,result FROM nd_remote_result WHERE operation_id=:'id';"
            wait_for(lambda: src(settled, id=operation.decode()),
                     lambda value: value == f"{receipts[0]}|SUCCEEDED|credited:7",
                     "handed-off QUERY settles while every new send claim still fails")
            expect(src("""
                SELECT query_dispatch->>'attempts',query_dispatch->>'receiptId',command_trace_id
                FROM nd_result_target WHERE message_id='command-dispatch';
            """), f"1|{receipts[0]}|{trace_id}")
            expect(src("SELECT query_dispatch IS NULL,command_trace_id FROM nd_result_target "
                       "WHERE message_id='fresh-send' FOR UPDATE;"), f"t|{fresh_trace}")
            expect(src("SELECT count(*) FROM leaked_send;"), "0")
            expect([json.loads(raw) for raw in wires], [command])
            expect(json.loads(lookups[-1]), command)
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            terminal_log, = [row for row in attempt_logs(worker) if row[:2] == ("lookup", "TERMINAL_RESPONSE")]
            expect(terminal_log[3], trace_id)
            assert terminal_log[4] != original_log[4], "terminal lookup reused the send span"

            src("DROP TRIGGER suppress_fresh_send ON nd_result_target;")
            wait_for(lambda: src(settled, id=fresh_op.decode()), lambda value: value.endswith("|SUCCEEDED|credited:7"),
                     "same QUERY worker resumes fresh delivery after fault removal")
            expect(worker.poll(), None)
            expect([json.loads(raw) for raw in wires], [command, fresh])
            expect(src(settled, id=fresh_op.decode()), f"{receipts[1]}|SUCCEEDED|credited:7")
            expect(len(set(receipts)), 2)
            expect(src("SELECT count(*) FROM nd_remote_result;"), "2")
            expect(src("SELECT count(*) FROM leaked_send;"), "0")
            expect(dst("SELECT balance,applies FROM ledger;"), "14|2")
            expect([row[3] for row in attempt_logs(worker) if row[0] == "attempt"], [fresh_trace])
            print("DC-05/DC-39 QUERY fairness PASS: failed sends do not starve terminal polls; same worker resumes once")
            return
        if integrity:
            release.set()
            wait_for(lambda: src("SELECT query_dispatch->>'state' FROM nd_result_target;"),
                     lambda state: state == "HANDED_OFF", "original receipt before integrity fault")
            stop_path = "/fixture/command-worker/stop"
            expect(request(sender_port, stop_path, "", stop_token), (200, b"stopped"))
            src("""
                UPDATE nd_submission SET request_digest='v1:sha256:'||repeat('0',64) WHERE submission_key='dispatch';
                UPDATE nd_result_target SET query_dispatch=query_dispatch-'nextPollAt'-'token'-'leaseUntil'
                    WHERE message_id='command-dispatch';
            """)
            reject_changed_isolation("receiptId")
            for key in ("broken-send", "healthy"):
                item = dict(command, identity=dict(identity, messageId=key, invocationId=key))
                body = json.dumps(dict(key=key, commands=[item], retentionUntil=retention))
                expect(request(sender_port, "/outbox/query-commands", body, send_token)[0], 200)
            src("""
                UPDATE nd_submission SET request_digest='v1:sha256:'||repeat('0',64)
                    WHERE submission_key='broken-send';
            """)
            observed.clear()
            worker, port = boot_sender()
            wait_for(lambda: src("""
                SELECT count(*) FROM nd_result_target
                WHERE query_dispatch->>'lastFailure'='PLAN_INTEGRITY'
                  AND query_dispatch->>'state'='NEEDS_ATTENTION'
                  AND query_dispatch->>'token' IS NULL AND query_dispatch->>'leaseUntil' IS NULL;
            """), lambda count: count == "2", "incomplete send and poll plans isolated")
            wait_for(lambda: src("SELECT query_dispatch->>'state' FROM nd_result_target WHERE message_id='healthy';"),
                     lambda state: state == "HANDED_OFF", "unrelated plan makes progress")
            expect(request(port, stop_path, "", stop_token), (200, b"stopped"))
            expect(src("""
                SELECT message_id,query_dispatch->>'attempts',coalesce(query_dispatch->>'receiptId','-')
                FROM nd_result_target WHERE message_id!='healthy' ORDER BY message_id;
            """), f"broken-send|0|-\ncommand-dispatch|1|{receipts[0]}")
            expect([json.loads(raw)["identity"]["messageId"] for raw in wires], ["command-dispatch", "healthy"])
            expect(process_log(worker.pid).count("QUERY_COMMAND_WORKER_PAUSED"), 2)
            stop(worker)
            src("UPDATE nd_result_target SET query_dispatch=query_dispatch-'nextPollAt'-'token'-'leaseUntil' "
                "WHERE message_id='healthy';")
            expect({msg for _, msg in observed}, {"healthy"})
            observed.clear()
            _, restarted = boot_sender()
            wait_for(lambda: list(observed), bool, "restarted worker polls healthy command")
            expect(request(restarted, stop_path, "", stop_token), (200, b"stopped"))
            expect(set(observed), {("/command/query", "healthy")})
            expect(src("SELECT count(*) FROM nd_result_target WHERE query_dispatch->>'lastFailure'='PLAN_INTEGRITY' "
                       "AND query_dispatch->>'state'='NEEDS_ATTENTION';"), "2")
            print("DC-30 QUERY integrity PASS: invalid send and poll isolated without wire, receipt loss or starvation")
            return
        if retention_cutoff:
            release.set()
            wait_for(lambda: src("SELECT query_dispatch->>'state' FROM nd_result_target;"),
                     lambda state: state == "HANDED_OFF", "handoff before retention cutoff")
            stop(receiver)
            allow_terminal.set()
            _, receiver_port = boot_receiver(worker=True)
            expect(held_terminal.wait(6), True)
            expect(src("""
                SELECT (t.query_dispatch->>'leaseUntil')::bigint=s.retention_until*1000,
                       (t.query_dispatch->>'nextPollAt')::bigint=s.retention_until*1000
                FROM nd_result_target t JOIN nd_submission s USING(operation_id);
            """), "t|t")
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            expect(request(sender_port, "/outbox/drain", "60000", send_token)[0], 200)
            expect(request(sender_port, "/outbox/freeze", "", send_token), (200, b"false"))
            src("SELECT pg_sleep_until(to_timestamp(retention_until)+interval '1 millisecond') FROM nd_submission;")
            expect(request(sender_port, "/outbox/freeze", "", send_token), (200, b"true"))
            release_terminal.set()
            expect(terminal_reply_attempted.wait(5), True)
            expect(src("SELECT writable FROM nd_outbox_writer;"), "f")
            expect(src("SELECT query_dispatch->>'state',query_dispatch->>'token' IS NULL FROM nd_result_target;"),
                   "HANDED_OFF|t")
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(len(wires), 1)
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            print("DC-05/DC-41 QUERY retention PASS: live lookup blocks freeze only until retention; no late source result or resend")
            return
        if accept_cutoff:
            with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM nd_result_target FOR UPDATE;",
                                    "COMMAND acceptance cutoff settlement row") as blocked:
                release.set()
                blocked(1)
                expect(src("SELECT to_timestamp(accept_until)>clock_timestamp() FROM nd_result_target;"), "t")
                src("SELECT pg_sleep_until(to_timestamp(accept_until)+interval '1 millisecond') FROM nd_result_target;")
            wait_for(lambda: src("""
                SELECT query_dispatch->>'state',query_dispatch->>'attempts',query_dispatch->>'lastFailure',
                       query_dispatch->>'receiptId' IS NULL FROM nd_result_target;
            """), lambda state: state == "NEEDS_ATTENTION|1|DEADLINE_ELAPSED|t",
                     "late command ACK must not settle handoff")
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(len(wires), 1)
            expect(lookups, [])
            if accept_cutoff == "handoff":
                stop(sender)
                quiet, quiet_port = boot_sender(dispatch=False)
                status, raw = request(receiver_port, "/command/query", json.dumps(command), receive_token)
                expect(status, 202)
                received = json.loads(raw)
                expect(received["state"], "RECEIVED")
                expect(received["identity"], identity)
                expect(received["receiptId"], receipts[0])

                def handoff(receipt):
                    body = json.dumps(dict(operationId=operation.decode(), receipt=receipt))
                    return request(quiet_port, "/outbox/results/handoff", body, evidence_token)

                snapshot = "SELECT to_jsonb(t) FROM nd_result_target t;"
                before = src(snapshot)
                expect(handoff(dict(received, identity=dict(identity, messageId="other-command"))), (409, b"CONFLICT"))
                expect(src(snapshot), before)
                if migrate:
                    path = "/outbox/authority-command-handoff"
                    body = json.dumps(dict(operationId=operation.decode(), receipt=received))
                    def closed(port):
                        expect(request(port, path, body, evidence_token), (503, b"UNKNOWN"))
                        expect(target_sql(snapshot), before)

                    expect(request(quiet_port, "/outbox/drain", "10000", send_token)[0], 200)
                    expect(request(quiet_port, "/outbox/freeze", "", send_token), (200, b"true"))
                    expect(handoff(received), (503, b"UNKNOWN"))
                    authority = cutover_single_plan(stack, binary, sender_db, target_uri, src, target_sql,
                                                    quiet_port, send_token, target_binding, check_standby=closed,
                                                    query_token=evidence_token)
                    expect(handoff(received), (503, b"UNKNOWN"))
                    _, blind = start(stack, binary, "migration", target_uri, send_token,
                                     cutover=dict(authority, PEER="http://127.0.0.1:1"))
                    closed(blind)
                    active, port = start(stack, binary, "migration", target_uri, send_token, cutover=authority)
                    expect(request(port, path, body, send_token)[0], 401)
                    expect(target_sql(snapshot), before)
                    expect(request(port, path, body, evidence_token), (200, b"APPLIED"))
                    stop(active)
                    _, port = start(stack, binary, "migration", target_uri, send_token, cutover=authority)
                    expect(request(port, path, body, evidence_token), (200, b"ALREADY_APPLIED"))
                    expect(target_sql("SELECT count(*) FROM nd_remote_result;"), "0")
                    expect(src(snapshot), before)
                    stop(receiver)
                    _, receiver_port = boot_receiver(worker=True)
                    allow_terminal.set()
                    release_terminal.set()
                    boot_sender(target_uri, target_binding)
                    wait_for(lambda: target_sql("SELECT receipt_id,state,result FROM nd_remote_result;"),
                             lambda value: value == f"{receipts[0]}|SUCCEEDED|credited:7", "migrated handoff polled")
                    expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
                    expect(src(snapshot), before)
                    expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                    expect([json.loads(wire) for wire in wires], [command])
                    print("DC-39/DC-40 QUERY handoff PASS: activated writer alone accepts and polls the original receipt")
                    return
                src("UPDATE nd_outbox_writer SET generation=generation+1;")
                try:
                    expect(handoff(received), (503, b"UNKNOWN"))
                finally:
                    src("UPDATE nd_outbox_writer SET generation=generation-1;")
                expect(src(snapshot), before)
                # A deferred mutation after the handoff UPDATE cannot replace the
                # original trace. The sequence witnesses the rolled-back attempt.
                src("""
                    CREATE SEQUENCE late_handoff_attempt;
                    CREATE FUNCTION drift_handoff() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE nd_result_target SET command_trace_id=repeat('f',32)
                        WHERE operation_id=NEW.operation_id AND target_id=NEW.target_id;
                        IF FOUND THEN PERFORM nextval('late_handoff_attempt'); END IF;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER drift_handoff AFTER UPDATE OF query_dispatch ON nd_result_target
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION drift_handoff();
                """)
                expect(handoff(received), (503, b"UNKNOWN"))
                expect(src("SELECT last_value,is_called FROM late_handoff_attempt;"), "1|t")
                expect(src(snapshot), before)
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                src("DROP TRIGGER drift_handoff ON nd_result_target; DROP FUNCTION drift_handoff();")
                src("""
                    CREATE TABLE handoff_writes(operation_id uuid);
                    CREATE FUNCTION record_handoff() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        INSERT INTO handoff_writes VALUES (NEW.operation_id);
                        RETURN NULL;
                    END $$;
                    CREATE TRIGGER record_handoff AFTER UPDATE OF query_dispatch ON nd_result_target
                        FOR EACH ROW EXECUTE FUNCTION record_handoff();
                """)
                with ThreadPoolExecutor(max_workers=2) as pool:
                    policy = "/fixture/sender-evidence-policy"
                    with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM nd_result_target FOR UPDATE;",
                                            "revoked late QUERY handoff") as blocked:
                        revoked = pool.submit(handoff, received)
                        blocked(1)
                        expect(request(quiet_port, policy, "deny", send_token), (200, b"updated"))
                    expect(revoked.result(), (403, b"FORBIDDEN"))
                    expect(src(snapshot), before)
                    expect(request(quiet_port, policy, "allow", send_token), (200, b"updated"))
                    submission_snapshot = "SELECT to_jsonb(s) FROM nd_submission s;"
                    original_submission = src(submission_snapshot)
                    src("CREATE SEQUENCE handoff_submission_drift;")
                    for attempt, mutation in enumerate(("retention_until=retention_until+1",
                                                        "submission_key='replaced-at-handoff'"), 1):
                        src(f"""
                            CREATE FUNCTION drift_handoff_submission() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN
                                UPDATE nd_submission SET {mutation}
                                WHERE operation_id=NEW.operation_id;
                                IF FOUND THEN PERFORM nextval('handoff_submission_drift'); END IF;
                                RETURN NULL;
                            END $$;
                            CREATE CONSTRAINT TRIGGER drift_handoff_submission AFTER UPDATE OF query_dispatch ON nd_result_target
                                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION drift_handoff_submission();
                        """)
                        expect(handoff(received), (503, b"UNKNOWN"))
                        expect(src("SELECT last_value,is_called FROM handoff_submission_drift;"), f"{attempt}|t")
                        expect(src(submission_snapshot), original_submission)
                        expect(request(quiet_port, "/outbox/find", json.dumps(dict(key="dispatch")), send_token),
                               (200, b"NOT_FOUND"))
                        expect(request(quiet_port, "/outbox/find-command", json.dumps(dict(key="dispatch")), send_token),
                               (200, operation))
                        expect(src(snapshot), before)
                        expect(src("SELECT count(*) FROM handoff_writes;"), "0")
                        expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                        src("DROP TRIGGER drift_handoff_submission ON nd_result_target; DROP FUNCTION drift_handoff_submission();")
                    with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM nd_result_target FOR UPDATE;",
                                            "concurrent late QUERY handoff") as blocked:
                        pending = [pool.submit(handoff, received) for _ in range(2)]
                        blocked(2)
                        expect(src(snapshot), before)
                    expect(sorted(f.result() for f in pending), [(200, b"ALREADY_APPLIED"), (200, b"APPLIED")])
                    expect(src(submission_snapshot), original_submission)
                    expect(request(quiet_port, "/outbox/find-command", json.dumps(dict(key="dispatch")), send_token),
                           (200, operation))
                pinned = src(snapshot)
                expect(src("""
                    SELECT query_dispatch->>'state',query_dispatch->>'attempts',query_dispatch->>'receiptId',
                           query_dispatch->>'token' IS NULL,query_dispatch->>'leaseUntil' IS NULL,command_trace_id
                    FROM nd_result_target;
                """), f"HANDED_OFF|1|{receipts[0]}|t|t|{trace_id}")
                wrong_id = "00000000-0000-4000-8000-000000000000"
                expect(src("SELECT operation_id FROM handoff_writes;"), operation.decode())
                expect(handoff(dict(received, receiptId=wrong_id)), (409, b"CONFLICT"))
                expect(handoff(dict(received, receiptId=wrong_id)), (409, b"CONFLICT"))
                expect(handoff(received), (200, b"ALREADY_APPLIED"))
                expected = json.loads(pinned)
                expected["query_dispatch"]["handoffConflict"] = hashlib.sha256(wrong_id.encode()).hexdigest()
                expect(json.loads(src(snapshot)), expected)
                expect(src("SELECT count(*) FROM handoff_writes;"), "2")
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                expect(dst("SELECT balance,applies FROM ledger;"), "0|0")
                expect(request(receiver_port, "/command/query", json.dumps(command), receive_token), (202, raw))
                expect([json.loads(wire) for wire in wires], [command])
                expect(lookups, [])
                stop(quiet)
                src("DROP TRIGGER record_handoff ON nd_result_target;")
            stop(receiver)
            _, receiver_port = boot_receiver(worker=True)
            wait_for(lambda: dst("SELECT balance,applies FROM ledger;"), lambda value: value == "7|1",
                     "the already accepted command executes once")
            status, result = request(receiver_port, "/command/query", json.dumps(command), receive_token)
            expect(status, 200)
            expect(json.loads(result)["receiptId"], receipts[0])
            expect(len(wires), 1)
            expect(lookups, [])
            if accept_cutoff == "handoff":
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                allow_terminal.set()
                restarted, _ = boot_sender()
                wait_for(lambda: src("SELECT operation_id,receipt_id,state,result FROM nd_remote_result;"),
                         lambda row: row == f"{operation.decode()}|{receipts[0]}|SUCCEEDED|credited:7",
                         "restarted QUERY dispatcher polls the original late handoff")
                expect(json.loads(lookups[-1]), command)
                expect([json.loads(wire) for wire in wires], [command])
                expect(src("SELECT query_dispatch->>'attempts',query_dispatch->>'receiptId' FROM nd_result_target;"),
                       f"1|{receipts[0]}")
                expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
                expect([log for log in attempt_logs(restarted) if log[0] == "attempt"], [])
                print("DC-30 QUERY late handoff PASS: concurrent RECEIVED evidence applied once; restart polls without resend")
                return
            print("DC-05/DC-30 COMMAND acceptance cutoff PASS: no late handoff confirmation or replay; original receiver receipt remains")
            return
        if interrupt:
            def renewed(poll=False):
                read = "SELECT query_dispatch FROM nd_result_target;"
                before = json.loads(src(read))
                expect(before["state"], "HANDED_OFF" if poll else "LEASED")
                after = wait_for(lambda: json.loads(src(read)),
                                 lambda row: row.get("leaseUntil", 0) > before["leaseUntil"],
                                 "QUERY renewed before HTTP response")
                before["leaseUntil"] = after["leaseUntil"]
                if poll:
                    before["nextPollAt"] = after["leaseUntil"]
                expect(after, before)

            if interrupt in ("CANCELLED", "REVOKED"):
                renewed()
            if interrupt == "REVOKED":
                replacement = json.loads(src("SELECT query_dispatch FROM nd_result_target;"))
                successor = src("SELECT gen_random_uuid();")
                replacement["token"] = successor
                with _hold_fixture_lock(src, f"""
                    UPDATE nd_result_target SET query_dispatch=query_dispatch ||
                        jsonb_build_object('token','{successor}'::uuid) RETURNING pg_backend_pid();
                """, "in-flight QUERY renewal", commit_on_release=True) as blocked:
                    blocked(1)
            if interrupt == "CANCELLED":
                path = "/fixture/command-worker/stop"
                expect(request(sender_port, path, "", send_token)[0], 401)
                claimed = src("SELECT query_dispatch FROM nd_result_target;")
                expect(request(sender_port, path, "", stop_token), (200, b"stopped"))
                src("SELECT pg_sleep(1.2);")
                expect(src("SELECT query_dispatch FROM nd_result_target;"), claimed)
                expect(len(wires), 1)
            first_log = wait_for(lambda: attempt_logs(sender), bool, f"command attempt {interrupt}")[0]
            outcome = "TIMEOUT" if interrupt == "CLIENT_TIMEOUT" else interrupt
            if interrupt == "REVOKED":
                outcome = "CANCELLED"
            expect((first_log[0], first_log[1], first_log[3]), ("attempt", outcome, trace_id))
            release.set()
            if interrupt == "REVOKED":
                expect(json.loads(src("SELECT query_dispatch FROM nd_result_target;")), replacement)
                expect(len(wires), 1)
                src("UPDATE nd_result_target SET query_dispatch=jsonb_set(query_dispatch,'{leaseUntil}','0');")
            if interrupt == "CANCELLED":
                sender.kill()
                sender.wait(timeout=5)
                src("SELECT pg_sleep_until(to_timestamp((query_dispatch->>'leaseUntil')::bigint / 1000.0)"
                    "+interval '1 millisecond') FROM nd_result_target;")
                sender, _ = boot_sender()
            expect(second_accepted.wait(8), True)
            expect(src("SELECT query_dispatch->>'state',query_dispatch->>'attempts',query_dispatch->>'receiptId' IS NULL "
                       "FROM nd_result_target;"), "LEASED|2|t")
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(wires, [wires[0], wires[0]])
            expect(receipts, [receipts[0], receipts[0]])
            if interrupt == "REVOKED":
                renewed()
            release_second.set()
            wait_for(lambda: src("SELECT query_dispatch->>'state',query_dispatch->>'attempts',query_dispatch->>'receiptId' "
                                 "FROM nd_result_target;"),
                     lambda value: value == f"HANDED_OFF|2|{receipts[0]}", "only the fresh attempt confirms the original receipt")
            replay_log, = [row for row in attempt_logs(sender) if row[:2] == ("attempt", "RECEIVED_RESPONSE")]
            expect(replay_log[3], trace_id)
            assert replay_log[4] != first_log[4], "The original and replay attempts must have different spans"
            allow_terminal.set()
            receiver.kill()
            receiver.wait(timeout=5)
            _, receiver_port = boot_receiver(worker=True)
            if interrupt == "REVOKED":
                expect(held_terminal.wait(8), True)
                renewed(poll=True)
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                release_terminal.set()
            wait_for(lambda: src("SELECT state FROM nd_remote_result;"), lambda value: value == "SUCCEEDED",
                     "replayed command settles the original result")
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            expect(len(wires), 2)
            print(f"N12-05 COMMAND {interrupt} PASS: no false handoff, same receipt and trace, one business effect")
            return
        if settle_wait:
            src("""
                UPDATE nd_result_target SET query_dispatch=jsonb_set(query_dispatch,'{leaseUntil}',
                    to_jsonb(floor(extract(epoch FROM clock_timestamp())*1000)::bigint+3000));
            """)
            corrupt = settle_wait in ("changed-receipt", "changed-trace", "changed-writer", "event-overlap", "skip")
            writer_sql = "SELECT to_jsonb(w) FROM nd_outbox_writer w FOR SHARE;"
            original_writer = src(writer_sql)
            if settle_wait == "in-flight":
                src("""
                    UPDATE nd_result_target SET command_trace_id=repeat('c',32);
                    CREATE SEQUENCE terminal_witness;
                    CREATE FUNCTION change_terminal_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE nd_result_target SET query_dispatch=jsonb_set(query_dispatch,'{attempts}','7'::jsonb)
                            WHERE operation_id=NEW.operation_id AND target_id=NEW.target_id;
                        PERFORM nextval('terminal_witness');
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER change_terminal_claim AFTER INSERT ON nd_remote_result
                        FOR EACH ROW EXECUTE FUNCTION change_terminal_claim();
                """)
                release.set()
            elif corrupt:
                src("""
                    CREATE TABLE leaked_settlement(state text);
                    CREATE FUNCTION overlap_event(op uuid) RETURNS void LANGUAGE sql AS $$
                        INSERT INTO nd_outbox(namespace,tenant,caller_scope,operation_id,destination,target_id,
                            subscription_version,operation_type,schema_version,kind,reply_mode,payload,accept_until,execute_until)
                        SELECT namespace,tenant,caller_scope,operation_id,'ledger','ledger',
                               1,'credit',1,'EVENT','NONE','7',retention_until,retention_until
                        FROM nd_submission WHERE operation_id=op;
                    $$;
                    CREATE SEQUENCE query_ack_witness;
                    CREATE FUNCTION change_query_ack() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM nextval('query_ack_witness');
                        IF TG_ARGV[0]='skip' THEN
                            INSERT INTO leaked_settlement VALUES ('ACK');
                            RETURN NULL;
                        END IF;
                        IF TG_ARGV[0]='changed-writer' THEN
                            UPDATE nd_outbox_writer SET generation=generation+1;
                        ELSIF TG_ARGV[0]='event-overlap' THEN
                            PERFORM overlap_event(NEW.operation_id);
                        ELSIF TG_ARGV[0]='changed-trace' THEN
                            NEW.command_trace_id := NULL;
                            NEW.command_parent_span_id := NULL;
                        ELSE
                            NEW.query_dispatch := jsonb_set(NEW.query_dispatch,'{receiptId}',to_jsonb(gen_random_uuid()));
                        END IF;
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER change_query_ack BEFORE UPDATE ON nd_result_target
                        FOR EACH ROW WHEN (OLD.query_dispatch->>'state'='LEASED'
                            AND OLD.query_dispatch->>'attempts'='1' AND NEW.query_dispatch->>'state'='HANDED_OFF')
                        EXECUTE FUNCTION change_query_ack(:'fault');
                    CREATE SEQUENCE query_poll_witness;
                    CREATE FUNCTION change_query_poll() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM nextval('query_poll_witness');
                        IF TG_ARGV[0]='skip' THEN
                            INSERT INTO leaked_settlement VALUES ('POLL');
                            RETURN NULL;
                        END IF;
                        IF TG_ARGV[0]='changed-writer' THEN
                            UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp();
                        ELSIF TG_ARGV[0]='event-overlap' THEN
                            PERFORM overlap_event(NEW.operation_id);
                        ELSE
                            NEW.query_dispatch := jsonb_set(NEW.query_dispatch,'{attempts}','99'::jsonb);
                        END IF;
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER change_query_poll BEFORE UPDATE ON nd_result_target
                        FOR EACH ROW WHEN (OLD.query_dispatch->>'state'='HANDED_OFF'
                            AND OLD.query_dispatch->>'token' IS NOT NULL AND NEW.query_dispatch->>'token' IS NULL)
                        EXECUTE FUNCTION change_query_poll(:'fault');
                """, fault=settle_wait)
                snapshot = "SELECT query_dispatch,command_trace_id,command_parent_span_id FROM nd_result_target FOR UPDATE;"
                original = src(snapshot)
                release.set()
                wait_for(lambda: src("SELECT is_called FROM query_ack_witness;"),
                         lambda called: called == "t", "first handoff reached the receipt trigger")
                expect(src(snapshot), original)
                expect(src("SELECT count(*) FROM leaked_settlement;"), "0")
                expect(src("SELECT count(*) FROM nd_outbox;"), "0")
                expect(src(writer_sql), original_writer)
                expect(lookups, [])
            elif settle_wait in ("after-update", "deferred"):
                src("""
                    CREATE SEQUENCE query_ack_witness;
                    CREATE FUNCTION stall_query_ack() RETURNS trigger LANGUAGE plpgsql AS $$
                    DECLARE cutoff timestamptz := to_timestamp((OLD.query_dispatch->>'leaseUntil')::bigint / 1000.0);
                    BEGIN
                        IF NEW.query_dispatch->>'state'='HANDED_OFF' AND OLD.query_dispatch->>'state'='LEASED'
                           AND OLD.query_dispatch->>'attempts'='1' AND cutoff>clock_timestamp() THEN
                            PERFORM nextval('query_ack_witness');
                            PERFORM pg_sleep_until(cutoff+interval '1 millisecond');
                        END IF;
                        RETURN NULL;
                    END $$;
                    CREATE :kind TRIGGER stall_query_ack AFTER UPDATE ON nd_result_target :timing
                        FOR EACH ROW EXECUTE FUNCTION stall_query_ack();
                """, kind="CONSTRAINT" if settle_wait == "deferred" else "",
                    timing="DEFERRABLE INITIALLY DEFERRED" if settle_wait == "deferred" else "")
                release.set()
                wait_for(lambda: src("SELECT is_called FROM query_ack_witness;"),
                         lambda called: called == "t", "handoff entered before lease expiry")
            else:
                with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM nd_result_target FOR UPDATE;",
                                        "QUERY handoff settlement row") as blocked:
                    release.set()
                    blocked(1)
                    expect(src("SELECT (query_dispatch->>'leaseUntil')::bigint>extract(epoch FROM clock_timestamp())*1000 "
                               "FROM nd_result_target;"), "t")
                    src("SELECT pg_sleep_until(to_timestamp((query_dispatch->>'leaseUntil')::bigint / 1000.0)"
                        "+interval '1 millisecond') FROM nd_result_target;")
            if not second_accepted.wait(8):
                raise AssertionError(f"No original replay: {src('SELECT query_dispatch FROM nd_result_target;')}")
            expect(src("SELECT query_dispatch->>'state',query_dispatch->>'attempts' FROM nd_result_target;"), "LEASED|2")
            expect(wires, [wires[0], wires[0]])
            expect(receipts, [receipts[0], receipts[0]])
            release_second.set()
            wait_for(lambda: src("SELECT query_dispatch->>'state',query_dispatch->>'attempts',query_dispatch->>'receiptId' "
                                 "FROM nd_result_target;"),
                     lambda value: value == f"HANDED_OFF|2|{receipts[0]}", "only the fresh QUERY claim confirms handoff")
            if corrupt:
                wait_for(lambda: src("SELECT is_called FROM query_poll_witness;"),
                         lambda called: called == "t", "poll reached the settlement trigger")
                expect(src("""
                    SELECT query_dispatch->>'receiptId',query_dispatch->>'attempts',
                           query_dispatch->>'token' IS NOT NULL,command_trace_id
                    FROM nd_result_target FOR UPDATE;
                """), f"{receipts[0]}|2|t|{trace_id}")
                expect(src(writer_sql), original_writer)
                stop(sender)
                expect(src("SELECT count(*) FROM leaked_settlement;"), "0")
                expect(src("SELECT count(*) FROM nd_outbox;"), "0")
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                src("""
                    DROP TRIGGER change_query_poll ON nd_result_target;
                    UPDATE nd_result_target SET query_dispatch=query_dispatch||'{"leaseUntil":0,"nextPollAt":0}'::jsonb;
                """)
            _, receiver_port = boot_receiver(worker=True)
            wait_for(lambda: dst("SELECT balance,applies FROM ledger;"), lambda value: value == "7|1",
                     "QUERY replay has one business effect")
            if settle_wait == "in-flight":
                allow_terminal.set()
                wait_for(lambda: src("SELECT is_called FROM terminal_witness;"), lambda seen: seen == "t",
                         "terminal write changed poll attempts")
                stop(sender)
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                expect(src("SELECT query_dispatch->>'attempts',query_dispatch->>'receiptId' "
                           "FROM nd_result_target;"), f"2|{receipts[0]}")
                src("""
                    DROP TRIGGER change_terminal_claim ON nd_remote_result;
                    UPDATE nd_result_target SET query_dispatch=query_dispatch||'{"leaseUntil":0,"nextPollAt":0}'::jsonb;
                """)
                boot_sender()
                wait_for(lambda: src("SELECT state FROM nd_remote_result;"), lambda state: state == "SUCCEEDED",
                         "clean poll commits original terminal result")
                expect(len(wires), 2)
                expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
                print("DC-05 QUERY PASS: changed in-flight trace and terminal poll claim cannot settle")
                return
            if corrupt:
                allow_terminal.set()
                boot_sender()
                wait_for(lambda: src("SELECT state FROM nd_remote_result;"), lambda state: state == "SUCCEEDED",
                         "restart resumed the original poll without resending the command")
                expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
                expect(len(wires), 2)
                print(f"DC-05/DC-30 QUERY {settle_wait} PASS: handoff and poll roll back; restart only queries the original")
                return
            phase = settle_wait if isinstance(settle_wait, str) else "waiting for the row"
            print(f"DC-05/DC-30 QUERY settlement PASS: expired {phase}; fresh original replay confirms once")
            return
        sender.kill()
        sender.wait(timeout=5)
        release.set()
        src("UPDATE nd_result_target SET query_dispatch=jsonb_set(query_dispatch,'{leaseUntil}','0');")
        source_worker, source_port = boot_sender()
        wait_for(lambda: src("SELECT query_dispatch->>'state',query_dispatch->>'attempts',query_dispatch->>'receiptId' "
                             "FROM nd_result_target;"), lambda value: value == f"HANDED_OFF|2|{receipts[0]}",
                 "same receipt acquired by restarted sender")
        expect(wires, [wires[0], wires[0]])
        expect(receipts, [receipts[0], receipts[0]])
        expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
        expect(src("SELECT command_trace_id FROM nd_result_target;"), trace_id)

        first_log = wait_for(lambda: attempt_logs(source_worker), bool, "restarted QUERY transport attempt")[0]
        expect((first_log[0], first_log[1], first_log[3]), ("attempt", "RECEIVED_RESPONSE", trace_id))
        receiver.kill()
        receiver.wait(timeout=5)
        _, receiver_port = boot_receiver(worker=True)
        wait_for(lambda: dst("SELECT balance,applies FROM ledger;"), lambda value: value == "7|1", "exactly one command effect")
        status, final = request(receiver_port, "/command/query", json.dumps(command), receive_token)
        expect(status, 200)
        expect(json.loads(final), dict(identity=identity, receiptId=receipts[0], state="SUCCEEDED", result="credited:7"))
        expect(mismatch.wait(8), True)
        wait_for(lambda: src("SELECT query_dispatch->>'token' IS NULL FROM nd_result_target;"),
                 lambda value: value == "t", "mismatched poll discarded")
        lookup_logs = [row for row in attempt_logs(source_worker) if row[:2] == ("lookup", "TERMINAL_RESPONSE")]
        assert lookup_logs, "well-formed response must be observed independently of pinned receipt verification"
        expect(lookup_logs[0][3], trace_id)
        assert lookup_logs[0][4] != first_log[4], "Each attempt needs a fresh span"
        wrong_receipt = dict(json.loads(final), receiptId="00000000-0000-4000-8000-000000000000")
        evidence = json.dumps(dict(operationId=operation.decode(), receipt=wrong_receipt))
        expect(request(source_port, "/outbox/results/observe", evidence, evidence_token), (409, b"CONFLICT"))
        expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
        if restore:
            stop(source_worker)
            _, quiet_port = boot_sender(dispatch=False)
            second = dict(command, identity=dict(identity, messageId="restored-unsent", invocationId="restored-unsent"))
            expect(request(quiet_port, "/outbox/query-commands", json.dumps(dict(
                key="restored-unsent", commands=[second], retentionUntil=deadline + 600)), send_token)[0], 200)
            snapshot_sql = "SELECT message_id,query_wire,query_dispatch FROM nd_result_target ORDER BY message_id;"
            snapshot = src(snapshot_sql)
            expect(src("SELECT query_dispatch->>'state',query_dispatch->>'attempts' FROM nd_result_target "
                       "WHERE message_id='command-dispatch';"), "HANDED_OFF|2")
            expect(src("SELECT query_dispatch IS NULL FROM nd_result_target WHERE message_id='restored-unsent';"), "t")
            work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            archive, script = work / "query.dump", work / "restore.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, sender_db], check=True)
            allow_terminal.set()
            original, _ = boot_sender()
            wait_for(lambda: src("SELECT count(*) FROM nd_remote_result WHERE state='SUCCEEDED';"),
                     lambda count: count == "2", "the original authority durably confirms both commands after backup")
            # Keep the dispatcher live while a valid terminal UUID disagrees with the pinned handoff.
            op_id = operation.decode()
            pinned = src(snapshot_sql)
            counts = (len(wires), len(lookups))
            expect(src("""
                SELECT t.query_dispatch->>'state',t.query_dispatch->>'receiptId',r.receipt_id,r.state
                FROM nd_result_target t JOIN nd_remote_result r USING(operation_id,target_id)
                WHERE t.operation_id=:'op' AND t.target_id='ledger';
            """, op=op_id), f"HANDED_OFF|{receipts[0]}|{receipts[0]}|SUCCEEDED")

            def check_terminal(consistent):
                for target in ("", "ledger"):
                    query = json.dumps(dict(operationId=op_id, target=target, waitMillis=0))
                    code, body = request(quiet_port, "/outbox/results/status", query, send_token)
                    expect(code, 200)
                    view = json.loads(body)
                    expect(view["type"].rsplit(".", 1)[-1], "Found" if consistent else "Unknown")
                    if consistent:
                        expect([item["terminal"] for item in view["targets"]], [json.loads(final)])
                expect(request(quiet_port, "/outbox/find-command", json.dumps(dict(key="dispatch")), send_token),
                       (200, operation if consistent else b"UNKNOWN"))

            replace_receipt = """
                UPDATE nd_remote_result SET receipt_id=:'replacement'
                WHERE operation_id=:'op' AND target_id='ledger' AND receipt_id=:'previous'
                RETURNING receipt_id;
            """
            substitute = wrong_receipt["receiptId"]
            expect(src(replace_receipt, op=op_id, previous=receipts[0], replacement=substitute), substitute)
            try:
                check_terminal(False)
            finally:
                expect(src(replace_receipt, op=op_id, previous=substitute, replacement=receipts[0]), receipts[0])
            check_terminal(True)
            expect(original.poll(), None)
            stop(original)
            # Collide only the second plan's message key. Its wire and submission
            # digest must still validate independently of the untouched first plan.
            second_wire = src("SELECT query_wire FROM nd_result_target WHERE message_id='restored-unsent';")

            def plan_values(message_id):
                wire = second_wire.replace('"messageId":"restored-unsent"', f'"messageId":"{message_id}"')
                expect(json.loads(wire)["identity"]["messageId"], message_id)
                member = ["ledger", message_id, digest, deadline, wire]
                canonical = json.dumps(["neton-query-intent-v1", "restored-unsent", retention, member],
                                       separators=(",", ":"))
                return dict(message=message_id, wire=wire,
                            plan_digest="v1:sha256:" + hashlib.sha256(canonical.encode()).hexdigest())

            unique = plan_values("restored-unsent")
            duplicate = plan_values("command-dispatch")
            second_digest = "SELECT request_digest FROM nd_submission WHERE submission_key='restored-unsent';"
            expect(src(second_digest), unique["plan_digest"])
            change_message = """
                UPDATE public.nd_result_target SET message_id=:'message', query_wire=:'wire'
                WHERE target_id='ledger' AND operation_id IN
                    (SELECT operation_id FROM public.nd_submission WHERE submission_key='restored-unsent');
                UPDATE public.nd_submission SET request_digest=:'plan_digest' WHERE submission_key='restored-unsent';
            """
            src("BEGIN;" + change_message + "COMMIT;", **duplicate)
            try:
                expect(src("""
                    SELECT count(DISTINCT p.operation_id) FROM nd_result_plan p JOIN nd_result_target t USING(operation_id)
                    WHERE t.target_id='ledger' AND t.message_id='command-dispatch'
                    GROUP BY p.namespace,p.tenant,p.caller_scope;
                """), "2")
                check_terminal(False)
            finally:
                src("BEGIN;" + change_message + "COMMIT;", **unique)
            expect(src(second_digest), unique["plan_digest"])
            check_terminal(True)
            expect(src(snapshot_sql), pinned)
            expect((len(wires), len(lookups)), counts)
            expect([json.loads(wire)["identity"]["messageId"] for wire in wires],
                   ["command-dispatch", "command-dispatch", "restored-unsent"])
            expect(dst("SELECT balance,applies FROM ledger;"), "14|2")
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, archive], check=True)
            # A rejected restore must roll back the archive's DROP/CREATE as well
            # as the generation change. Give the original target real data to lose.
            prior, prior_port = start(stack, binary, "outbox", restored_uri, send_token)
            status, prior_id = request(prior_port, "/outbox/submit", json.dumps(dict(
                key="prior-generation", payload="7", deadline=deadline)), send_token)
            expect(status, 200)
            stop(prior)
            prior_state = """
                SELECT to_jsonb(w), (SELECT jsonb_agg(s) FROM nd_submission s),
                       (SELECT jsonb_agg(o) FROM nd_outbox o), (SELECT count(*) FROM nd_result_plan),
                       (SELECT count(*) FROM nd_result_target), (SELECT count(*) FROM nd_remote_result)
                FROM nd_outbox_writer w;
            """
            expect(restored_sql("SELECT generation,writable FROM nd_outbox_writer;"), "1|t")
            expect(restored_sql("SELECT operation_id FROM nd_submission JOIN nd_outbox USING(operation_id);"),
                   prior_id.decode())
            before_restore = restored_sql(prior_state)
            restore_args = ["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-v", "restored_generation=2",
                            "-v", "restored_database=" + restored_sql("SELECT current_database();"),
                            "-v", "restored_resource=outbox-fixture", "--single-transaction",
                            "-d", restored_uri, "-f", PREPARE, "-f", script]
            for damage in (
                "UPDATE public.nd_submission SET details_compacted=true WHERE submission_key='restored-unsent';",
                """DELETE FROM public.nd_result_target WHERE operation_id IN
                       (SELECT operation_id FROM public.nd_submission WHERE submission_key='restored-unsent');
                   DELETE FROM public.nd_result_plan WHERE operation_id IN
                       (SELECT operation_id FROM public.nd_submission WHERE submission_key='restored-unsent');""",
                "UPDATE public.nd_result_target SET message_id='substituted' WHERE message_id='command-dispatch';",
                """INSERT INTO public.nd_outbox(namespace,tenant,caller_scope,operation_id,destination,target_id,
                       subscription_version,operation_type,schema_version,kind,reply_mode,payload,accept_until,execute_until)
                   SELECT p.namespace,p.tenant,p.caller_scope,p.operation_id,'ledger',t.target_id,
                          1,'credit',1,'EVENT','NONE','7',t.accept_until,t.accept_until
                   FROM public.nd_result_plan p JOIN public.nd_result_target t USING(operation_id)
                   WHERE t.message_id='restored-unsent';""",
            ):
                rejected = subprocess.run(restore_args + ["-c", damage, "-f", QUARANTINE],
                                          capture_output=True, text=True)
                assert rejected.returncode and "Inconsistent restored Outbox sender" in rejected.stderr, (
                    damage, rejected.stderr)
                expect(restored_sql(prior_state), before_restore)
            variables = [arg for key, value in duplicate.items() for arg in ("-v", f"{key}={value}")]
            rejected = subprocess.run(restore_args + variables + ["-f", "-", "-f", QUARANTINE],
                                      input=change_message, capture_output=True, text=True)
            assert rejected.returncode and "Duplicate restored Outbox sender message" in rejected.stderr, rejected.stderr
            expect(restored_sql(prior_state), before_restore)
            subprocess.run(restore_args + ["-f", QUARANTINE], check=True)
            expect(restored_sql(snapshot_sql), snapshot)
            expect(restored_sql("SELECT generation,writable FROM nd_outbox_writer;"), "2|f")
            expect(restored_sql("SELECT count(*) FROM nd_outbox;"), "0")
            expect(restored_sql("SELECT count(*) FROM nd_result_plan;"), "2")
            for table in ("nd_result_plan", "nd_result_target", "nd_remote_result"):
                # CASCADE avoids FK rejection; require the named table's own
                # statement-level seal as well, not just a dependent table's trigger.
                expect(restored_sql("""
                    SELECT tgenabled,tgtype FROM pg_trigger WHERE tgrelid=:'table'::regclass
                    AND tgname='nd_restored_outbox_quarantine' AND NOT tgisinternal;
                """, table=table), "A|62")
                for statement in (f"INSERT INTO public.{table} SELECT * FROM public.{table} WHERE false",
                                  f"UPDATE public.{table} SET operation_id=operation_id",
                                  f"DELETE FROM public.{table}", f"TRUNCATE public.{table} CASCADE"):
                    rejected = subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-d", restored_uri,
                                               "-c", statement], capture_output=True, text=True)
                    assert rejected.returncode and "Restored Outbox writer is quarantined" in rejected.stderr, (
                        statement, rejected.stderr)
            expect(restored_sql(snapshot_sql), snapshot)
            expect(restored_sql("SELECT count(*) FROM nd_remote_result;"), "0")

            # Both generations must reach the real worker loop and roll back a rejected
            # dispatch transaction, rather than pass by observing an idle or unstarted worker.
            rollbacks = "SELECT xact_rollback FROM pg_stat_database WHERE datname=current_database();"
            network_counts = (len(wires), len(lookups))
            for generation in (1, 2):
                worker, _ = boot_sender(restored_uri, ("outbox-fixture", generation))
                before = int(restored_sql(rollbacks))
                wait_for(lambda: int(restored_sql(rollbacks)), lambda actual: actual > before,
                         f"restored generation {generation} has run its fenced dispatcher")
                expect(worker.poll(), None)
                stop(worker)
                expect((len(wires), len(lookups)), network_counts)
                expect(restored_sql(snapshot_sql), snapshot)
                expect(restored_sql("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(dst("SELECT balance,applies FROM ledger;"), "14|2")
            # Restore a later snapshot containing both actual terminal receipts over the
            # sealed destination. A different, otherwise valid UUID cannot replace either.
            terminal_rows = """SELECT to_jsonb(r) FROM nd_remote_result r ORDER BY operation_id,target_id;"""
            terminal = src(terminal_rows)
            expect(len(terminal.splitlines()), 2)
            expect(src("""
                SELECT count(*) FROM nd_remote_result r JOIN nd_result_target t USING(operation_id,target_id)
                WHERE t.query_dispatch->>'receiptId'=r.receipt_id::text;
            """), "2")
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, sender_db], check=True)
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, archive], check=True)
            newer = restore_args.copy()
            newer[newer.index("restored_generation=2")] = "restored_generation=3"
            forged = subprocess.run(newer + [
                "-c", "UPDATE public.nd_remote_result SET receipt_id=gen_random_uuid()",
                "-f", QUARANTINE], capture_output=True, text=True)
            assert forged.returncode and "Inconsistent restored Outbox sender" in forged.stderr, forged.stderr
            expect(restored_sql("SELECT generation,writable FROM nd_outbox_writer;"), "2|f")
            expect(restored_sql(snapshot_sql), snapshot)
            expect(restored_sql(terminal_rows), "")
            subprocess.run(newer + ["-f", QUARANTINE], check=True)
            expect(restored_sql("SELECT generation,writable FROM nd_outbox_writer;"), "3|f")
            expect(restored_sql(terminal_rows), terminal)
            expect(restored_sql(snapshot_sql), src(snapshot_sql))
            print("DC-21 QUERY backup PASS: sealed pending and terminal plans, original receipts, no replay")
            return
        allow_terminal.set()
        if migrate:
            expect(held_terminal.wait(8), True)
            expect(request(source_port, "/outbox/drain", "10000", send_token)[0], 200)
            expect(request(source_port, "/outbox/freeze", "", send_token), (200, b"false"))
            src("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 second';")
            expect(request(source_port, "/outbox/freeze", "", send_token), (200, b"true"))
            expect(src("SELECT query_dispatch->>'state',query_dispatch->>'receiptId',query_dispatch->>'token' IS NULL "
                       "FROM nd_result_target;"), f"HANDED_OFF|{receipts[0]}|t")
            release_terminal.set()
            authority = cutover_single_plan(stack, binary, sender_db, target_uri, src, target_sql, source_port,
                                            send_token, target_binding)
            if routed:
                config = dict(authority, QUERY_LOOKUP=f"http://127.0.0.1:{receiver_port}/command/query",
                              QUERY_TOKEN=receive_token)
                path = "/outbox/authority-reconcile/query"
                body = json.dumps(dict(operationId=operation.decode(), command=command))
                _, blind = start(stack, binary, "migration", target_uri, send_token,
                                 cutover=dict(config, PEER="http://127.0.0.1:1"))
                expect(request(blind, path, body, send_token), (503, b"UNKNOWN"))
                retirement_port = int(authority["PEER"].rsplit(":", 1)[1])
                proxy = f"http://127.0.0.1:{relay.server_port}"
                _, lost = start(stack, binary, "migration", target_uri, send_token,
                                cutover=dict(config, PEER=proxy, QUERY_LOOKUP=proxy + "/command/query"))
                before = len(lookups)
                expect(request(lost, path, body, send_token), (503, b"UNKNOWN"))
                expect(proof_checks, [200, 503])
                expect(len(lookups), before + 1)
                expect(json.loads(lookups[-1]), command)
                expect(target_sql("SELECT count(*) FROM nd_remote_result;"), "0")
                process, port = start(stack, binary, "migration", target_uri, send_token, cutover=config)
                expect(request(port, path, body, receive_token)[0], 401)
                wrong = dict(command, acceptUntil=deadline-1)
                expect(request(port, path, json.dumps(dict(operationId=operation.decode(), command=wrong)),
                               send_token), (409, b"CONFLICT"))
                expect(target_sql("SELECT count(*) FROM nd_remote_result;"), "0")
                expect(request(port, path, body, send_token), (200, b"APPLIED"))
                stop(process)
                _, port = start(stack, binary, "migration", target_uri, send_token, cutover=config)
                expect(request(port, path, body, send_token), (200, b"ALREADY_APPLIED"))
                expect(target_sql("SELECT receipt_id,state,result FROM nd_remote_result;"),
                       f"{receipts[0]}|SUCCEEDED|credited:7")
                expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
                expect(wires, [wires[0], wires[0]])
                expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
                print("DC-29/DC-39 QUERY authority PASS: original Inbox receipt settled once after migration")
                return
            boot_sender(target_uri, target_binding)
        authoritative = target_sql if migrate else src
        wait_for(lambda: authoritative("SELECT receipt_id::text,state FROM nd_remote_result;"),
                 lambda value: value == f"{receipts[0]}|SUCCEEDED", "automatic authoritative result settlement")
        expect(wires, [wires[0], wires[0]])
        expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
        if migrate:
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(src("SELECT writable FROM nd_outbox_writer;"), "f")
            print("DC-41 QUERY lease PASS: active lookup blocks freeze; only the activated writer settles without resend")
        else:
            print("DC-30 QUERY worker PASS: lost ACK restart, matched handoff, then one automatic settlement without resend")
            print("N12-05 QUERY attempt PASS: stable trace, fresh spans, no propagation, response is not settlement")
            source_worker.kill()
            source_worker.wait(timeout=5)
            _, quiet_port = boot_sender(dispatch=False)
            early = dict(command, identity=dict(identity, invocationId="early-result", messageId="early-result"))
            control = dict(command, identity=dict(identity, invocationId="control-query", messageId="control-query"))

            def enqueue(key, wire):
                body = json.dumps(dict(key=key, commands=[wire], retentionUntil=deadline + 600))
                status, op_id = request(quiet_port, "/outbox/query-commands", body, send_token)
                expect(status, 200)
                return op_id.decode()

            early_op = enqueue("early", early)
            control_op = enqueue("control", control)
            expect(request(receiver_port, "/command/accept", json.dumps(early), receive_token)[0], 202)
            wait_for(lambda: dst("SELECT balance,applies FROM ledger;"), lambda value: value == "14|2", "early receiver terminal")
            status, terminal = request(receiver_port, "/command/query", json.dumps(early), receive_token)
            expect(status, 200)
            evidence = json.dumps(dict(operationId=early_op, receipt=json.loads(terminal)))
            expect(request(quiet_port, "/outbox/results/observe", evidence, evidence_token)[0], 200)
            boot_sender()
            wait_for(lambda: src("SELECT state FROM nd_remote_result WHERE operation_id=:'id';", id=control_op),
                     lambda value: value == "SUCCEEDED", "control command dispatched and settled")
            expect([json.loads(wire)["identity"]["messageId"] for wire in wires],
                   ["command-dispatch", "command-dispatch", "control-query"])
            expect(src("SELECT query_dispatch IS NULL FROM nd_result_target WHERE operation_id=:'id';", id=early_op), "t")
            print("DC-30 QUERY evidence PASS: wrong receipt is rejected across ingress; prior terminal suppresses delivery")


if __name__ == "__main__":
    executable = Path(sys.argv[1]).resolve(strict=True)
    run(executable)
    run(executable, trace=True)
    verify_intent(executable)
    verify_dispatch(executable)
    verify_dispatch(executable, claim_fault=True)
    verify_dispatch(executable, claim_fault="skip")
    verify_dispatch(executable, fairness=True)
    verify_dispatch(executable, sweep_fairness=True)
    verify_dispatch(executable, claim_fairness="send")
    verify_dispatch(executable, claim_fairness="poll")
    verify_dispatch(executable, claim_fairness="event-conflict")
    verify_dispatch(executable, settle_wait="skip")
    verify_dispatch(executable, migrate=True)
    verify_dispatch(executable, migrate=True, routed=True)
    verify_dispatch(executable, settle_wait=True)
    verify_dispatch(executable, settle_wait="after-update")
    verify_dispatch(executable, settle_wait="deferred")
    verify_dispatch(executable, settle_wait="changed-receipt")
    verify_dispatch(executable, settle_wait="changed-trace")
    verify_dispatch(executable, settle_wait="changed-writer")
    verify_dispatch(executable, settle_wait="event-overlap")
    verify_dispatch(executable, settle_wait="in-flight")
    verify_dispatch(executable, accept_cutoff=True)
    verify_dispatch(executable, accept_cutoff="leased")
    verify_dispatch(executable, terminal_first=True)
    verify_dispatch(executable, accept_cutoff="handoff")
    verify_dispatch(executable, accept_cutoff="handoff", migrate=True)
    verify_dispatch(executable, migrate=True, retention_cutoff=True)
    verify_dispatch(executable, locked_expired=True)
    verify_dispatch(executable, integrity=True)
    verify_dispatch(executable, interrupt="TIMEOUT")
    verify_dispatch(executable, interrupt="CLIENT_TIMEOUT")
    verify_dispatch(executable, interrupt="CANCELLED")
    verify_dispatch(executable, interrupt="REVOKED")
    verify_dispatch(executable, restore=True)

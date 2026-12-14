"""DC-30: independent CALLBACK targets, definitive rejection, out-of-order reports and lost ACK."""
import hashlib
import http.client
import json
import queue
import re
import secrets
import subprocess
import sys
import tempfile
import threading
from contextlib import ExitStack, closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start, stop
from durable_outbox_backup import PREPARE, QUARANTINE
from durable_outbox_copy import read_across_activation_change, reject_activation_drift, wait_for
from durable_query_command import cutover_single_plan
from saga_forward_cutover import unread_post
from saga_recovery_capacity import process_log


def run(binary):
    with ExitStack() as stack:
        sender_db, sender_sql = stack.enter_context(database("outbox_migration"))
        target_db, target_sql = stack.enter_context(database("outbox_migration"))
        target_binding = ("fanout-standby", 2)
        target_sql("UPDATE nd_outbox_writer SET resource_id=:'id',generation=2,writable=false;", id=target_binding[0])
        receivers = {name: stack.enter_context(database("receiver")) for name in ("audit", "ledger")}
        for migration in ("V034__sender_query_command_intent.sql", "V035__sender_query_dispatch.sql",
                          "V036__sender_command_trace.sql"):
            for sql in (sender_sql, target_sql):
                sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        for sql in (sender_sql, target_sql):
            sql("CREATE TABLE fixture_query_effect(operation_id uuid PRIMARY KEY);")
            sql("CREATE TABLE fixture_callback_effect(operation_id uuid PRIMARY KEY);")
        callback_effect_schema = (ROOT / "neton-durable/sql/postgresql/V049__callback_local_intent.sql").read_text()
        sender_sql(callback_effect_schema)
        for _, sql in receivers.values():
            for migration in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql",
                              "V037__callback_inbox_trace.sql"):
                sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())

        auth = secrets.token_hex(32)
        peer_auth = {name: secrets.token_hex(32) for name in receivers}
        base_env = {f"DC03_RESULT_PEER_{name.upper()}": "http://127.0.0.1:1" for name in receivers}
        base_env.update({f"DC03_RESULT_PUSH_TOKEN_{name.upper()}": token for name, token in peer_auth.items()})
        with patch.dict("os.environ", base_env):
            _, sender = start(stack, binary, "outbox", sender_db, auth)

        expiry = int(sender_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        invocation = "callback-two-targets"
        identities = {}
        for name, amount in (("audit", 13), ("ledger", 7)):
            canonical = f'["neton-command-callback-v1", "credit", 1, "{amount}"]'.encode()
            identities[name] = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target=name,
                                    messageId=f"callback-{name}", invocationId=invocation,
                                    requestDigest=hashlib.sha256(canonical).hexdigest())
        status, op = request(sender, "/outbox/results/register", json.dumps(dict(
            key=invocation, retentionUntil=expiry + 600,
            targets=[dict(identity=identity, acceptUntil=expiry) for identity in identities.values()])), auth)
        expect(status, 200)

        allow_audit, drop_audit = threading.Event(), threading.Event()
        audit_waiting, audit_committed = queue.Queue(), queue.Queue()
        wires = {name: [] for name in receivers}
        lock = threading.Lock()

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                name = self.path.removeprefix("/")
                expect(self.headers["Authorization"], f"Bearer {peer_auth[name]}")
                body = self.rfile.read(int(self.headers["Content-Length"]))
                with lock:
                    wires[name].append(body)
                    attempt = len(wires[name])
                if name == "audit" and attempt == 1:
                    audit_waiting.put(body)
                    if not allow_audit.wait(8):
                        raise AssertionError("audit callback was never released")
                status, ack = request(sender, "/outbox/results/observe", body, peer_auth[name])
                expect(status, 200)
                expect(json.loads(ack), dict(protocolVersion=1, result=json.loads(body)))
                if name == "audit" and attempt == 1:
                    audit_committed.put(body)
                    drop_audit.wait(8)
                    self.close_connection = True
                    return
                self.send_response(status)
                self.send_header("Content-Length", str(len(ack)))
                self.end_headers()
                self.wfile.write(ack)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(allow_audit.set)
        stack.callback(drop_audit.set)

        def receiver(name):
            with patch.dict("os.environ", {
                "DC03_CALLBACK_COMMAND": "1", "DC03_CALLBACK_COMMAND_INVOCATION": invocation,
                "DC03_ASYNC_RESULT_URL": f"http://127.0.0.1:{relay.server_port}/{name}",
                "DC03_ASYNC_RESULT_TOKEN": peer_auth[name], "DC03_ASYNC_RESULT_OPERATION": op.decode(),
                "DC03_ASYNC_RESULT_DEADLINE": str(expiry + 600),
            }):
                return start(stack, binary, "receiver", receivers[name][0], auth, target=name, async_reject=name == "audit")

        audit, audit_port = receiver("audit")
        _, ledger_port = receiver("ledger")
        commands = [dict(identity=identities[name], operationType="credit", schemaVersion=1, acceptUntil=expiry,
                         payload=amount, kind="COMMAND", replyMode="CALLBACK", callbackOperationId=op.decode())
                    for name, amount in (("audit", "13"), ("ledger", "7"))]
        with patch.dict("os.environ", {
            "DC03_CALLBACK_COMMAND_ENQUEUE": "1", "DC03_COMMAND_SCOPE": "dc03", "DC03_QUERY_COMMAND_TOKEN": auth,
            "DC03_QUERY_DISPATCH_URL": f"http://127.0.0.1:{ledger_port}/command/accept",
            "DC03_QUERY_DISPATCH_URL_AUDIT": f"http://127.0.0.1:{audit_port}/command/accept",
        }):
            _, worker = start(stack, binary, "outbox", sender_db, auth, outbox_drain=True)
        request_body = json.dumps(dict(operationId=op.decode(), commands=commands, localEffect=True))
        rollback_body = json.dumps(dict(json.loads(request_body), rollBack=True))
        expect(request(worker, "/outbox/callback-commands", rollback_body, auth), (409, b"ROLLED_BACK"))
        expect(sender_sql("SELECT count(*) FROM fixture_callback_effect;"), "0")
        expect(sender_sql("SELECT count(*) FROM nd_result_target WHERE query_wire IS NOT NULL;"), "0")
        audit_sql = receivers["audit"][1]
        audit_sql("""
            CREATE TABLE result_gate(id integer PRIMARY KEY);
            INSERT INTO result_gate VALUES(1);
            CREATE FUNCTION wait_before_audit_rejection() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM id FROM result_gate WHERE id=1 FOR UPDATE;
                RETURN NEW;
            END $$;
            CREATE TRIGGER wait_before_audit_rejection BEFORE UPDATE ON ledger
                FOR EACH ROW EXECUTE FUNCTION wait_before_audit_rejection();
        """)
        with ExitStack() as effect:
            effect_blocked = effect.enter_context(hold_table(audit_sql, "result_gate"))
            expect(request(worker, "/outbox/callback-commands", request_body, auth), (200, op))
            effect_blocked(1)
            expect(audit_sql("SELECT owner_token IS NOT NULL,rejection IS NULL FROM nd_async_inbox;"), "t|t")
            with _hold_fixture_lock(audit_sql, """
                SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended(jsonb_build_array(
                    'neton-result-outbox-v1','dc03','local','orders','audit')::text,0));
            """.strip(), "CALLBACK rejection RESULT queue gate") as blocked:
                # Admission and the claim are already committed; contend only with rejection settlement.
                effect.close()
                blocked(1)
                expect(audit_sql("SELECT owner_token IS NOT NULL,rejection IS NULL FROM nd_async_inbox;"), "t|t")
                expect(audit_sql("SELECT count(*) FROM nd_async_result_outbox;"), "0")
        audit_wire = audit_waiting.get(timeout=12)
        wait_for(lambda: sender_sql("SELECT target_id,state FROM nd_remote_result;"),
                 lambda value: value == "ledger|SUCCEEDED", "ledger settles while audit callback is held")
        expect(request(sender, "/outbox/results/observe", audit_wire, peer_auth["ledger"])[0], 403)
        expect(receivers["audit"][1]("SELECT balance,applies FROM ledger;"), "0|0")
        expect(receivers["ledger"][1]("SELECT balance,applies FROM ledger;"), "7|1")
        allow_audit.set()
        expect(audit_committed.get(timeout=8), audit_wire)
        audit.kill()
        audit.wait(timeout=5)
        drop_audit.set()
        audit_sql("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second';")
        receiver("audit")
        wait_for(lambda: audit_sql("SELECT state,attempts FROM nd_async_result_outbox;"),
                 lambda value: value == "CONFIRMED|2", "audit callback confirmed on exact replay")
        expect(wires["audit"], [audit_wire, audit_wire])
        expect(len(wires["ledger"]), 1)
        expect(sender_sql("SELECT target_id,state,coalesce(rejection,result) FROM nd_remote_result ORDER BY target_id;"),
               "audit|FAILED|CREDIT_POLICY\nledger|SUCCEEDED|credited:7")
        expect(sender_sql("SELECT count(DISTINCT receipt_id) FROM nd_remote_result;"), "2")
        lookup = json.dumps(dict(key=invocation))
        expect(request(sender, "/outbox/find", lookup, auth), (200, op))
        sender_sql("""
            CREATE TABLE saved_callback AS SELECT operation_id,target_id,query_wire FROM nd_result_target
                WHERE target_id='ledger';
            UPDATE nd_result_target SET query_wire=jsonb_set(query_wire::jsonb,'{payload}','"8"')::text
                WHERE target_id='ledger';
        """)
        expect(request(sender, "/outbox/find", lookup, auth), (200, b"UNKNOWN"))
        sender_sql("""
            UPDATE nd_result_target t SET query_wire=b.query_wire FROM saved_callback b
                WHERE (t.operation_id,t.target_id)=(b.operation_id,b.target_id);
            DROP TABLE saved_callback;
        """)
        expect(request(sender, "/outbox/find", lookup, auth), (200, op))
        expect(audit_sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(receivers["ledger"][1]("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-30 CALLBACK fanout PASS: independent targets, ordered settlement and rejected effect rollback")
        print("DC-30 CALLBACK rejection gate PASS: short contention does not wait for the durable claim to expire")
        expect(request(worker, "/outbox/drain", "1000", auth)[0], 200)
        expect(request(worker, "/outbox/freeze", "", auth), (200, b"true"))
        status_path = f"/outbox/authority-result-status/{op.decode()}"
        key_path = "/outbox/authority-find"
        key_wire = json.dumps(dict(key=invocation))
        command_path = "/outbox/authority-command/"
        observe = "/outbox/authority-observe"
        proof_path = "/outbox/authority-result-proof"

        def proof_for(name, **changes):
            receipt = json.loads(wires[name][-1])["receipt"]
            proof = dict(operationId=op.decode(), identity=receipt["identity"], receiptId=receipt["receiptId"])
            return json.dumps(dict(proof, **changes))
        prior_registration = json.dumps(dict(key=invocation, retentionUntil=expiry + 600,
                                             targets=[dict(identity=id, acceptUntil=expiry) for id in identities.values()]))
        query_key = "routed-query"
        query_ids = {name: dict(id, messageId=f"{query_key}-{name}", invocationId=query_key,
            requestDigest=hashlib.sha256(f'["neton-command-query-v1", "credit", 1, "{amount}"]'.encode()).hexdigest())
            for (name, id), amount in zip(identities.items(), ("13", "7"))}
        query_payload = dict(key=query_key, retentionUntil=expiry + 600, localEffect=True,
                             commands=[dict(identity=query_ids[name], operationType="credit", schemaVersion=1,
                                            acceptUntil=expiry, payload=amount, kind="COMMAND", replyMode="QUERY")
                                       for name, amount in (("audit", "13"), ("ledger", "7"))])

        def standby(port):
            expect(request(port, proof_path, proof_for("audit"), auth), (503, b"UNKNOWN"))
            expect(request(port, observe, audit_wire, auth), (503, b"UNKNOWN"))
            expect(request(port, status_path, "", auth)[0], 503)
            expect(request(port, key_path, key_wire, auth), (503, b"UNKNOWN"))
            for kind, wire in (("register", prior_registration), ("callback", request_body),
                               ("register-transaction", json.dumps(dict(plan=json.loads(prior_registration)))),
                               ("query", json.dumps(query_payload)), ("query-transaction", json.dumps(query_payload))):
                expect(request(port, command_path + kind, wire, auth), (503, b"UNKNOWN"))

        config = cutover_single_plan(stack, binary, sender_db, target_db, sender_sql, target_sql,
                                     worker, auth, target_binding, check_standby=standby,
                                     upgrade_plan_schema=callback_effect_schema)
        authority_process, port = start(stack, binary, "migration", target_db, auth, cutover=config)
        for path, body in ((status_path, ""), (proof_path, proof_for("audit"))):
            expect(read_across_activation_change(target_sql, lambda: request(port, path, body, auth))[0], 503)
        expect(request(port, status_path, "", peer_auth["audit"])[0], 401)
        expect(request(port, key_path, key_wire, auth), (200, op))
        with _hold_fixture_lock(target_sql, "SELECT pg_backend_pid() FROM nd_outbox_writer FOR UPDATE;",
                                "authority status writer fence"):
            expect(request(port, status_path, "", auth)[0], 503)
        status, body = request(port, status_path, "", auth)
        expect(status, 200)
        observations = json.loads(body)["targets"]
        expect(request(port, status_path, "wait", auth), (200, body))
        for name, item in zip(("audit", "ledger"), observations):
            code, selected = request(port, status_path, "wait:" + name, auth)
            expect(code, 200)
            expect(json.loads(selected)["targets"], [item])
        expect(request(port, status_path, "wait:absent", auth)[0], 404)
        expect([(item["target"]["identity"], item["terminal"]["state"]) for item in observations],
               [(identities["audit"], "FAILED"), (identities["ledger"], "SUCCEEDED")])
        for name, observation in zip(("audit", "ledger"), observations):
            expect(observation["terminal"], json.loads(wires[name][-1])["receipt"])
            wire = wires[name][-1]
            expect(request(port, proof_path, proof_for(name), peer_auth[name])[0], 401)
            other = "ledger" if name == "audit" else "audit"
            expect(request(port, proof_path, proof_for(name, identity=identities[other]), auth), (503, b"UNKNOWN"))
            code, proof = request(port, proof_path, proof_for(name), auth)
            expect(code, 200)
            expect(json.loads(proof), dict(protocolVersion=1, result=json.loads(wire)))
            expect(request(port, observe, wire, peer_auth[name])[0], 401)
            status, ack = request(port, observe, wire, auth)
            expect(status, 200)
            expect(json.loads(ack), dict(protocolVersion=1, result=json.loads(wire)))
        _, unproven = start(stack, binary, "migration", target_db, auth,
                            cutover=dict(config, PEER="http://127.0.0.1:1"))
        standby(unproven)
        expect(request(port, "/outbox/authority-result-status/00000000-0000-4000-8000-000000000000", "", auth)[0], 404)
        print("DC-29/DC-35 COMMAND authority PASS: same key, both original results, no stale or unproven reads")

        expect(request(port, command_path + "register", prior_registration, auth), (200, op))
        prepared = command_path + "register-transaction"
        expect(request(port, prepared, json.dumps(dict(plan=json.loads(prior_registration), commands=commands)), auth),
               (200, op))
        expect(request(port, command_path + "callback", request_body, auth), (200, op))
        expect(request(port, command_path + "callback", json.dumps(dict(json.loads(request_body), localEffect=False)),
                       auth), (409, b"CONFLICT"))
        expect(sender_sql("SELECT operation_id FROM fixture_callback_effect;"), op.decode())
        expect(target_sql("SELECT count(*) FROM fixture_callback_effect;"), "0")
        expect(request(port, command_path + "query-transaction", json.dumps(dict(query_payload, rollBack=True)), auth),
               (409, b"ROLLED_BACK"))
        query_lookup = json.dumps(dict(key=query_key))
        reject_activation_drift(target_sql, "fixture_query_effect",
                                lambda: request(port, command_path + "query", json.dumps(query_payload), auth))
        expect(request(port, key_path, query_lookup, auth), (404, b"NOT_FOUND"))
        expect(target_sql("SELECT count(*) FROM fixture_query_effect;"), "0")
        with unread_post(port, command_path + "query-transaction", json.dumps(query_payload), auth):
            query_id = wait_for(lambda: target_sql("SELECT operation_id FROM fixture_query_effect;"), bool,
                                "routed QUERY effect and command plan committed together")
        stop(authority_process)
        authority_process, port = start(stack, binary, "migration", target_db, auth, cutover=config)
        expect(request(port, key_path, query_lookup, auth), (200, query_id.encode()))
        revoked, hidden = request(port, f"/outbox/authority-result-status/{query_id}", "revoke", auth)
        expect(revoked, 403)
        expect(set(json.loads(hidden)), {"type"})
        for name in ("ledger", "audit"):
            revoked, hidden = request(port, f"/outbox/authority-result-status/{query_id}", "revoke:" + name, auth)
            expect(revoked, 403)
            expect(set(json.loads(hidden)), {"type"})
        expect(request(port, command_path + "query", json.dumps(query_payload), auth), (200, query_id.encode()))
        expect(request(port, command_path + "query-transaction", json.dumps(query_payload), auth), (200, query_id.encode()))
        changed = dict(query_payload, retentionUntil=expiry + 599)
        expect(request(port, command_path + "query", json.dumps(changed), auth), (409, b"CONFLICT"))
        expect(target_sql("SELECT operation_id FROM fixture_query_effect;"), query_id)
        expect(target_sql("SELECT count(*) FROM nd_result_target WHERE operation_id=:'id' AND query_wire IS NOT NULL;",
                          id=query_id), "2")

        callback_key = "routed-callback"
        callback_ids = {name: dict(id, messageId=f"{callback_key}-{name}", invocationId=callback_key)
                        for name, id in identities.items()}
        registration = json.dumps(dict(key=callback_key, retentionUntil=expiry + 600,
                                      targets=[dict(identity=id, acceptUntil=expiry) for id in callback_ids.values()]))
        reject_activation_drift(target_sql, "nd_result_target",
                                lambda: request(port, command_path + "register", registration, auth))
        expect(request(port, key_path, json.dumps(dict(key=callback_key)), auth), (404, b"NOT_FOUND"))
        status, callback_op = request(port, command_path + "register", registration, auth)
        expect(status, 200)
        new_commands = [dict(command, identity=callback_ids[command["identity"]["target"]],
                             callbackOperationId=callback_op.decode()) for command in commands]
        callback_wire = json.dumps(dict(operationId=callback_op.decode(), commands=new_commands, localEffect=True))
        # A replay may attach wires, but it cannot manufacture evidence for either original target.
        target_sql("""
            CREATE SEQUENCE callback_evidence_seen;
            CREATE FUNCTION inject_callback_result() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO nd_remote_result(operation_id,target_id,receipt_id,result_version,state,result)
                VALUES (NEW.operation_id,'ledger',gen_random_uuid(),1,'SUCCEEDED','7');
                PERFORM nextval('callback_evidence_seen');
                RETURN NEW;
            END $$;
            CREATE CONSTRAINT TRIGGER inject_callback_result AFTER INSERT ON fixture_callback_effect
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION inject_callback_result();
        """)
        for attempt, (path, body) in enumerate((
            (command_path + "callback", callback_wire),
            (prepared, json.dumps(dict(plan=json.loads(registration), commands=new_commands))),
        ), 1):
            expect(request(port, path, body, auth), (429, b"REJECTED"))
            expect(target_sql("SELECT last_value,is_called FROM callback_evidence_seen;"), f"{attempt}|t")
            expect(request(port, key_path, json.dumps(dict(key=callback_key)), auth), (200, callback_op))
            expect(target_sql("SELECT count(*) FROM nd_remote_result WHERE operation_id=:'id';",
                              id=callback_op.decode()), "0")
            expect(target_sql("SELECT count(*) FROM fixture_callback_effect;"), "0")
            expect(target_sql("SELECT count(*) FROM nd_result_target WHERE operation_id=:'id' AND query_wire IS NULL;",
                              id=callback_op.decode()), "2")
        target_sql("DROP TRIGGER inject_callback_result ON fixture_callback_effect;")
        reject_activation_drift(target_sql, "nd_result_target",
                                lambda: request(port, command_path + "callback",
                                                json.dumps(dict(json.loads(callback_wire), localEffect=False)), auth),
                                update=True)
        expect(request(port, command_path + "callback", json.dumps(dict(json.loads(callback_wire), rollBack=True)),
                       auth), (409, b"ROLLED_BACK"))
        expect(target_sql("SELECT count(*) FROM fixture_callback_effect;"), "0")
        expect(target_sql("SELECT count(*) FROM nd_result_target WHERE operation_id=:'id' AND query_wire IS NOT NULL;",
                          id=callback_op.decode()), "0")
        with unread_post(port, command_path + "callback", callback_wire, auth):
            wait_for(lambda: target_sql("SELECT operation_id FROM fixture_callback_effect;"),
                     lambda id: id == callback_op.decode(), "first CALLBACK attachment and effect commit together")
        stop(authority_process)
        authority_process, port = start(stack, binary, "migration", target_db, auth, cutover=config)
        expect(request(port, command_path + "callback", callback_wire, auth), (200, callback_op))
        expect(request(port, key_path, json.dumps(dict(key=callback_key)), auth), (200, callback_op))
        expect(target_sql("SELECT count(*) FROM nd_result_target WHERE operation_id=:'id' AND query_wire IS NOT NULL;",
                          id=callback_op.decode()), "2")
        expect(sender_sql("SELECT count(*) FROM nd_submission;"), "1")
        expect(sender_sql("SELECT count(*) FROM fixture_query_effect;"), "0")
        expect(target_sql("SELECT count(*) FROM nd_submission;"), "3")
        expect(target_sql("SELECT operation_id FROM fixture_callback_effect;"), callback_op.decode())
        joined = "joined-registration"
        bound = [dict(cmd, identity=dict(cmd["identity"], invocationId=joined,
                                        messageId=joined + "-" + cmd["identity"]["target"])) for cmd in commands]
        plan = dict(key=joined, retentionUntil=expiry + 600,
                    targets=[dict(identity=cmd["identity"], acceptUntil=expiry) for cmd in bound])
        payload = dict(plan=plan, commands=bound)
        lookup = json.dumps(dict(key=joined))
        target_sql("""
            CREATE FUNCTION drift_callback() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_result_target SET command_trace_id=repeat('c',32),command_parent_span_id=repeat('d',16)
                WHERE operation_id=NEW.operation_id;
                IF NOT FOUND THEN RAISE EXCEPTION 'missing callback targets'; END IF;
                RETURN NEW;
            END $$;
        """)
        for kind, timing in (("", ""), ("CONSTRAINT", "DEFERRABLE INITIALLY DEFERRED")):
            target_sql(f"""CREATE {kind} TRIGGER drift_callback AFTER INSERT ON fixture_callback_effect {timing}
                           FOR EACH ROW EXECUTE FUNCTION drift_callback();""")
            expect(request(port, prepared, json.dumps(payload), auth), (429, b"REJECTED"))
            expect(request(port, key_path, lookup, auth), (404, b"NOT_FOUND"))
            expect(target_sql("SELECT count(*) FROM nd_result_target;"), "6")
            expect(target_sql("SELECT operation_id FROM fixture_callback_effect;"), callback_op.decode())
            target_sql("DROP TRIGGER drift_callback ON fixture_callback_effect;")
        target_sql("DROP FUNCTION drift_callback();")
        expect(request(port, prepared, json.dumps(dict(payload, rollBack=True)), auth), (409, b"ROLLED_BACK"))
        expect(request(port, key_path, lookup, auth), (404, b"NOT_FOUND"))
        expect(target_sql("SELECT count(*) FROM nd_result_target;"), "6")
        expect(target_sql("SELECT operation_id FROM fixture_callback_effect;"), callback_op.decode())
        with unread_post(port, prepared, json.dumps(payload), auth):
            wait_for(lambda: target_sql("SELECT count(*) FROM fixture_callback_effect;"),
                     lambda n: n == "2", "registration, both wires and effect committed")
        stop(authority_process)
        _, port = start(stack, binary, "migration", target_db, auth, cutover=config)
        status, joined_op = request(port, key_path, lookup, auth)
        expect(status, 200)
        expect(request(port, prepared, json.dumps(payload), auth), (200, joined_op))
        expect(request(port, command_path + "register", json.dumps(plan), auth), (200, joined_op))
        changed = dict(payload, plan=dict(plan, retentionUntil=expiry + 599))
        expect(request(port, prepared, json.dumps(changed), auth), (409, b"CONFLICT"))
        expect(target_sql("""SELECT count(*) FROM nd_result_target JOIN fixture_callback_effect USING(operation_id)
                             WHERE operation_id=:'id' AND query_wire::jsonb->>'callbackOperationId'=:'id';""",
                          id=joined_op.decode()), "2")
        expect(sender_sql("SELECT count(*) FROM nd_submission;"), "1")
        print("DC-54 registration PASS: nested JOIN, outer rollback, lost ACK, replay and original authority")
        late = dict(operationId=callback_op.decode(), receipt=dict(identity=callback_ids["ledger"],
                    receiptId="00000000-0000-4000-8000-000000000123", state="SUCCEEDED", result="7"))
        late_wire = json.dumps(late)
        expect(request(unproven, observe, late_wire, auth), (503, b"UNKNOWN"))
        wrong = json.dumps(dict(late, operationId=joined_op.decode()))
        expect(read_across_activation_change(target_sql, lambda: request(port, observe, wrong, auth)),
               (503, b"UNKNOWN"))
        expect(request(port, observe, wrong, auth), (409, b"CONFLICT"))
        count = "SELECT count(*) FROM nd_remote_result WHERE operation_id=:'id';"
        reject_activation_drift(target_sql, "nd_remote_result", lambda: request(port, observe, late_wire, auth))
        expect(target_sql(count, id=callback_op.decode()), "0")
        with unread_post(port, observe, late_wire, auth):
            wait_for(lambda: target_sql(count, id=callback_op.decode()), lambda value: value == "1",
                     "late result committed before response loss")
        stop(authority_process)
        authority_process, port = start(stack, binary, "migration", target_db, auth, cutover=config)
        status, ack = request(port, observe, late_wire, auth)
        expect(status, 200)
        expect(json.loads(ack), dict(protocolVersion=1, result=late))
        expect(target_sql(count, id=callback_op.decode()), "1")
        expect(sender_sql(count, id=callback_op.decode()), "0")
        expect(request(port, key_path, json.dumps(dict(key=callback_key)), auth), (200, callback_op))
        print("DC-29/DC-41 routed RESULT PASS: proof required, lost response and exact replay after restart")
        target_sql("UPDATE nd_outbox_writer SET writable=false;")
        expect(request(port, observe, late_wire, auth), (503, b"UNKNOWN"))
        standby(port)
        expect(target_sql("SELECT count(*) FROM nd_submission;"), "4")
        expect(target_sql("SELECT operation_id FROM fixture_query_effect;"), query_id)
        expect(target_sql("SELECT operation_id FROM fixture_callback_effect ORDER BY operation_id;").splitlines(),
               sorted([callback_op.decode(), joined_op.decode()]))
        print("DC-29/DC-50/DC-54 CALLBACK local intent PASS: rollback, migration profile, lost ACK and no repeated effect")
        print("DC-29/DC-54 COMMAND write authority PASS: caught failure rolls back; original key survives lost ACK and JOIN")


def verify_sender_cutover(binary, restore=False):
    with ExitStack() as stack:
        source, src = stack.enter_context(database("outbox_migration"))
        target, tgt = stack.enter_context(database("outbox_migration"))
        receiver_db, dst = stack.enter_context(database("receiver"))
        for sql in (src, tgt):
            for migration in ("V034__sender_query_command_intent.sql", "V035__sender_query_dispatch.sql",
                              "V036__sender_command_trace.sql"):
                sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        for migration in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql",
                          "V037__callback_inbox_trace.sql"):
            dst((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        target_binding = ("callback-standby", 2)
        if not restore:
            tgt("UPDATE nd_outbox_writer SET resource_id=:'id',generation=2,writable=false;", id=target_binding[0])
        auth, push_auth = secrets.token_hex(32), secrets.token_hex(32)
        base_env = {"DC03_CALLBACK_COMMAND_ENQUEUE": "1", "DC03_COMMAND_SCOPE": "dc03",
                    "DC03_RESULT_PEER_LEDGER": "http://127.0.0.1:1", "DC03_RESULT_PEER_AUDIT": "http://127.0.0.1:1",
                    "DC03_RESULT_PUSH_TOKEN_LEDGER": push_auth}
        with patch.dict("os.environ", base_env):
            _, registrar = start(stack, binary, "outbox", source, auth, outbox_drain=True)
        expiry = int(src("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        invocation = "callback-sender-cutover"
        digest = hashlib.sha256(b'["neton-command-callback-v1", "credit", 1, "7"]').hexdigest()
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId=invocation, invocationId=invocation, requestDigest=digest)
        status, operation = request(registrar, "/outbox/results/register", json.dumps(dict(
            key=invocation, retentionUntil=expiry + 600, targets=[dict(identity=identity, acceptUntil=expiry)])), auth)
        expect(status, 200)
        wire = dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=expiry, payload="7",
                    kind="COMMAND", replyMode="CALLBACK", callbackOperationId=operation.decode())

        first, replay = queue.Queue(), queue.Queue()
        release_old, allow_result = threading.Event(), threading.Event()
        command_wires, command_receipts, command_headers = [], [], []
        active_sender = None

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                if self.path == "/command":
                    expect(self.headers["Authorization"], f"Bearer {auth}")
                    command_headers.append(dict((name.lower(), value) for name, value in self.headers.items()))
                    status, body = request(receiver, "/command/accept", raw, auth)
                    command_wires.append(raw)
                    command_receipts.append(json.loads(body)["receiptId"])
                    if len(command_wires) == 1:
                        expect(status, 202)
                        first.put(command_receipts[0])
                        release_old.wait(8)
                    else:
                        replay.put(command_receipts[-1])
                else:
                    expect(self.path, "/result")
                    expect(self.headers["Authorization"], f"Bearer {push_auth}")
                    if allow_result.is_set():
                        status, body = request(active_sender, "/outbox/results/observe", raw, push_auth)
                    else:
                        status, body = 503, b"UNKNOWN"
                self.send_response(status)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(release_old.set)
        base_url = f"http://127.0.0.1:{relay.server_port}"
        with patch.dict("os.environ", {
            "DC03_CALLBACK_COMMAND": "1", "DC03_CALLBACK_COMMAND_INVOCATION": invocation,
            "DC03_ASYNC_RESULT_URL": base_url + "/result", "DC03_ASYNC_RESULT_TOKEN": push_auth,
            "DC03_ASYNC_RESULT_OPERATION": operation.decode(), "DC03_ASYNC_RESULT_DEADLINE": str(expiry + 600),
        }):
            _, receiver = start(stack, binary, "receiver", receiver_db, auth)

        def start_writer(uri, binding=None):
            with patch.dict("os.environ", base_env | {
                "DC03_QUERY_COMMAND_TOKEN": auth, "DC03_QUERY_DISPATCH_URL": base_url + "/command",
            }):
                return start(stack, binary, "outbox", uri, auth, outbox_drain=True, outbox_binding=binding,
                             trace={"PROPAGATE": "1", "COMMAND_LOG": "1"})

        attach = json.dumps(dict(operationId=operation.decode(), commands=[wire]))
        trace_id, upstream_span = "1" * 32, "2" * 16

        def traced_attach(port, trace):
            with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=10)) as client:
                client.request("POST", "/outbox/callback-commands", attach, {
                    "Content-Type": "application/json", "Authorization": f"Bearer {auth}",
                    "traceparent": f"00-{trace}-{upstream_span}-01",
                    "tracestate": "private=do-not-forward", "baggage": "user=do-not-forward",
                })
                response = client.getresponse()
                return response.status, response.read()

        if restore:
            expect(traced_attach(registrar, trace_id), (200, operation))
            snapshot_sql = "SELECT message_id,query_wire,query_dispatch,command_trace_id FROM nd_result_target;"
            snapshot = src(snapshot_sql)
            expect(src("SELECT query_dispatch IS NULL FROM nd_result_target;"), "t")
            work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            archive, restore_sql = work / "callback.dump", work / "restore.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, source], check=True)

            original, active_sender = start_writer(source)
            receipt = first.get(timeout=12)
            release_old.set()
            allow_result.set()
            wait_for(lambda: dst("SELECT state FROM nd_async_result_outbox;"),
                     lambda state: state == "CONFIRMED", "original CALLBACK has a durably confirmed RESULT")
            result = dst("SELECT wire FROM nd_async_result_outbox;")
            expect(src("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            expect(len(command_wires), 1)
            expect(original.poll(), None)

            # Keep a real two-peer plan on the destination so a lost peer leaves a
            # nonempty roster, and every failed restore has live data to preserve.
            with patch.dict("os.environ", base_env):
                seed, port = start(stack, binary, "outbox", target, auth, outbox_drain=True)
            pair = invocation + "-pair"
            peers = [dict(identity, invocationId=pair, messageId=f"{pair}-{name}", target=name)
                     for name in ("audit", "ledger")]
            status, pair_op = request(port, "/outbox/results/register", json.dumps(dict(
                key=pair, retentionUntil=expiry + 600,
                targets=[dict(identity=peer, acceptUntil=expiry) for peer in peers])), auth)
            expect(status, 200)
            commands = [dict(wire, identity=peer, callbackOperationId=pair_op.decode()) for peer in peers]
            expect(request(port, "/outbox/callback-commands", json.dumps(dict(
                operationId=pair_op.decode(), commands=commands)), auth), (200, pair_op))
            stop(seed)
            expect(tgt("SELECT target_id FROM nd_result_target WHERE query_wire IS NOT NULL ORDER BY 1;"),
                   "audit\nledger")

            def target_state():
                return tgt("SELECT 'nd_result_target'::regclass::oid,"
                           "(SELECT jsonb_agg(w) FROM nd_outbox_writer w),"
                           "(SELECT jsonb_agg(s) FROM nd_submission s),"
                           "(SELECT jsonb_agg(p) FROM nd_result_plan p),"
                           "(SELECT jsonb_agg(t ORDER BY target_id) FROM nd_result_target t),"
                           "(SELECT jsonb_agg(r ORDER BY target_id) FROM nd_remote_result r);")

            before_restore = target_state()
            pair_archive = work / "pair.dump"
            subprocess.run(["pg_dump", "--format=custom", "--file", pair_archive, target], check=True)
            unpack = ["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                      "--file", restore_sql]
            psql = ["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-d", target]
            restore_cmd = psql + ["-v", "restored_generation=2",
                                  "-v", "restored_database=" + tgt("SELECT current_database();"),
                                  "-v", "restored_resource=outbox-fixture", "--single-transaction",
                                  "-f", PREPARE, "-f", restore_sql]
            subprocess.run(unpack + [pair_archive], check=True)
            for fault in (
                "DELETE FROM public.nd_result_target WHERE target_id='ledger'",
                "UPDATE public.nd_submission SET request_digest='v1:sha256:' || repeat('0',64)",
                "UPDATE public.nd_result_target SET query_wire=jsonb_set(query_wire::jsonb,"
                "'{payload}',to_jsonb('8'::text))::text WHERE target_id='ledger'",
                "UPDATE public.nd_result_target SET query_wire=jsonb_set(query_wire::jsonb,"
                f"'{{callbackOperationId}}',to_jsonb('{operation.decode()}'::text))::text WHERE target_id='ledger'",
            ):
                rejected = subprocess.run(restore_cmd + ["-c", fault, "-f", QUARANTINE],
                                          capture_output=True, text=True)
                if not rejected.returncode or "Inconsistent restored Outbox sender" not in rejected.stderr:
                    raise AssertionError((fault, rejected.stderr))
                expect(target_state(), before_restore)

            subprocess.run(unpack + [archive], check=True)
            subprocess.run(restore_cmd + ["-f", QUARANTINE], check=True)
            expect(tgt(snapshot_sql), snapshot)
            expect(tgt("SELECT generation,writable FROM nd_outbox_writer;"), "2|f")
            restored = target_state()
            original_result = src("SELECT to_jsonb(r) FROM nd_remote_result r;")
            for change in (
                "UPDATE nd_result_target SET query_wire=NULL WHERE target_id='ledger';",
                "INSERT INTO nd_remote_result SELECT * FROM jsonb_populate_record(NULL::nd_remote_result,"
                " :'original_result'::jsonb);",
                "UPDATE nd_remote_result SET state='SUCCEEDED';",
                "DELETE FROM nd_remote_result;",
            ):
                blocked = subprocess.run(psql + ["-v", "original_result=" + original_result],
                                         input=change, capture_output=True, text=True)
                if not blocked.returncode or "Restored Outbox writer is quarantined" not in blocked.stderr:
                    raise AssertionError((change, blocked.stderr))
                expect(target_state(), restored)
            rollbacks = "SELECT xact_rollback FROM pg_stat_database WHERE datname=current_database();"
            for generation in (1, 2):
                worker, restored_port = start_writer(target, ("outbox-fixture", generation))
                before = int(tgt(rollbacks))
                wait_for(lambda: int(tgt(rollbacks)), lambda count: count > before,
                         f"restored CALLBACK generation {generation} attempts a dispatch transaction")
                expect(request(restored_port, "/outbox/results/observe", result, push_auth), (503, b"UNKNOWN"))
                expect(worker.poll(), None)
                stop(worker)
                expect(len(command_wires), 1)
                expect(tgt(snapshot_sql), snapshot)
                expect(tgt("SELECT count(*) FROM nd_remote_result;"), "0")

            status, ack = request(active_sender, "/outbox/results/observe", result, push_auth)
            expect(status, 200)
            expect(json.loads(ack), dict(protocolVersion=1, result=json.loads(result)))
            expect(src("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
            print("DC-21 CALLBACK backup PASS: neither generation replays a command or confirms a late RESULT")
            return

        _, origin = start_writer(source)
        expect(traced_attach(origin, trace_id), (200, operation))
        expect(request(origin, "/outbox/callback-commands", json.dumps(dict(json.loads(attach), localEffect=True)), auth),
               (409, b"ID_CONFLICT"))
        receipt = first.get(timeout=12)
        original_trace = src("SELECT command_trace_id,command_parent_span_id FROM nd_result_target;")
        stored_trace, stored_span = original_trace.split("|")
        expect(stored_trace, trace_id)
        if len(stored_span) != 16 or stored_span == upstream_span:
            raise AssertionError("Expected the server operation span, not the inbound parent")
        expect(request(origin, "/outbox/drain", "10000", auth)[0], 200)
        expect(request(origin, "/outbox/freeze", "", auth), (200, b"false"))
        src("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 second';")
        expect(request(origin, "/outbox/freeze", "", auth), (200, b"true"))
        expect(src("SELECT query_dispatch->>'state',query_dispatch->>'attempts',query_dispatch->>'token' IS NULL "
                   "FROM nd_result_target;"), "RETRY|1|t")
        release_old.set()
        cutover_single_plan(stack, binary, source, target, src, tgt, origin, auth, target_binding)
        active_worker, active_sender = start_writer(target, target_binding)
        expect(replay.get(timeout=12), receipt)
        wait_for(lambda: tgt("SELECT query_dispatch->>'state',query_dispatch->>'receiptId' FROM nd_result_target;"),
                 lambda value: value == f"HANDED_OFF|{receipt}", "target obtains original handoff")
        expect(traced_attach(active_sender, "3" * 32), (200, operation))
        expect(tgt("SELECT command_trace_id,command_parent_span_id FROM nd_result_target;"), original_trace)
        allow_result.set()
        dst("UPDATE nd_async_result_outbox SET next_attempt_at=clock_timestamp() WHERE state='PENDING';")
        wait_for(lambda: tgt("SELECT receipt_id::text,state FROM nd_remote_result;"),
                 lambda value: value == f"{receipt}|SUCCEEDED", "target settles original callback")
        expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
        expect(src("SELECT writable FROM nd_outbox_writer;"), "f")
        expect(command_wires, [command_wires[0], command_wires[0]])
        traces = [headers["traceparent"].split("-") for headers in command_headers]
        expect([(parts[0], parts[1], parts[3]) for parts in traces], [("00", trace_id, "00")] * 2)
        if len({parts[2] for parts in traces} | {stored_span}) != 3:
            raise AssertionError("Each network attempt must have its own span")
        for headers in command_headers:
            expect({"tracestate", "baggage"} & headers.keys(), set())
        observations = re.findall(r"^COMMAND_HTTP_END attempt (?:RECEIVED|TERMINAL)_RESPONSE \d+ ([0-9a-f]{32}) ([0-9a-f]{16})$",
                                  process_log(active_worker.pid), re.MULTILINE)
        expect(observations, [(trace_id, traces[1][2])])
        expect(dst("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-41 CALLBACK sender cutover PASS: original command, result binding and trace survive cutover")


if __name__ == "__main__":
    executable = Path(sys.argv[1]).resolve(strict=True)
    run(executable)
    verify_sender_cutover(executable)
    verify_sender_cutover(executable, restore=True)

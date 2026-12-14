"""DC-30 sender observations against real Neton HTTP peers and PostgreSQL cutover."""

import argparse
import hashlib
import json
import secrets
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start, stop
from durable_outbox_copy import wait_for


def verify_terminal_push(sql, port, token, push_token, registration, receipt):
    status, operation = request(port, "/outbox/results/register", json.dumps(registration), token)
    expect(status, 200)
    command = dict(operationId=operation.decode(), receipt=json.loads(receipt))
    wire = json.dumps(command)
    policy = "/fixture/sender-evidence-policy"
    lock = f"""SELECT pg_backend_pid() FROM nd_result_target
               WHERE operation_id='{uuid.UUID(command["operationId"])}' AND target_id='ledger' FOR UPDATE;"""

    def push():
        return request(port, "/outbox/results/observe", wire, push_token)

    def revoke_while_blocked(label):
        with ThreadPoolExecutor(1) as pool:
            try:
                with _hold_fixture_lock(sql, lock, label) as waiting:
                    pending = pool.submit(push)
                    waiting(1)
                    expect(request(port, policy, "deny", token), (200, b"updated"))
                expect(pending.result(timeout=5), (403, b"FORBIDDEN"))
            finally:
                expect(request(port, policy, "allow", token), (200, b"updated"))

    targets = "SELECT to_jsonb(t) FROM nd_result_target t ORDER BY target_id;"
    terminals = "SELECT to_jsonb(r) FROM nd_remote_result r ORDER BY target_id;"
    original = sql(targets)
    revoke_while_blocked("first terminal push revocation")
    expect(sql(terminals), "")
    expect(sql(targets), original)

    # The sequence survives rollback and proves the deferred rewrite actually ran.
    sql("""
        CREATE SEQUENCE target_drift_seen;
        CREATE FUNCTION change_push_target() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            UPDATE nd_result_target SET message_id='substituted'
            WHERE operation_id=NEW.operation_id AND target_id=coalesce(TG_ARGV[0],NEW.target_id);
            IF FOUND THEN PERFORM nextval('target_drift_seen'); END IF;
            RETURN NULL;
        END $$;
        CREATE CONSTRAINT TRIGGER change_push_target AFTER INSERT ON nd_remote_result
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_push_target();
    """)
    expect(push(), (503, b"UNKNOWN"))
    expect(sql("SELECT last_value,is_called FROM target_drift_seen;"), "1|t")
    expect(sql(terminals), "")
    expect(sql(targets), original)
    # The ledger receipt still matches its own target; only its sibling changes.
    sql("""
        DROP TRIGGER change_push_target ON nd_remote_result;
        CREATE CONSTRAINT TRIGGER change_push_target AFTER INSERT ON nd_remote_result
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.target_id='ledger')
            EXECUTE FUNCTION change_push_target('audit');
    """)
    expect(push(), (503, b"UNKNOWN"))
    expect(sql("SELECT last_value,is_called FROM target_drift_seen;"), "2|t")
    expect(sql(terminals), "")
    expect(sql(targets), original)
    sql("DROP TRIGGER change_push_target ON nd_remote_result; DROP FUNCTION change_push_target();")

    accepted = push()
    expect(accepted[0], 200)
    expect(json.loads(accepted[1]), dict(protocolVersion=1, result=command))
    committed = sql(terminals)
    expect(json.loads(committed)["receipt_id"], command["receipt"]["receiptId"])
    revoke_while_blocked("exact terminal replay revocation")
    expect(sql(terminals), committed)
    expect(push(), accepted)
    expect(sql(terminals), committed)
    expect(sql(targets), original)
    print("DC-30 terminal push PASS: first and replay revocation withhold ACK; deferred target drift rolls back")


def run(binary):
    with ExitStack() as stack:
        source, src = stack.enter_context(database("outbox_migration"))
        target, dst = stack.enter_context(database("outbox_migration"))
        ledger, ledger_sql = stack.enter_context(database("receiver"))
        audit, audit_sql = stack.enter_context(database("receiver"))
        peers = {}
        overrides = {}
        token = secrets.token_hex(32)
        push_tokens = {name: secrets.token_hex(32) for name in ("ledger", "audit")}
        bindings = (("results-origin", 1), ("results-standby", 2))
        intent_schema = (ROOT / "neton-durable/sql/postgresql/V034__sender_query_command_intent.sql").read_text()
        conflict_schema = (ROOT / "neton-durable/sql/postgresql/V050__sender_terminal_conflict.sql").read_text()
        src(intent_schema)
        for sql, binding, opened in ((src, bindings[0], "true"), (dst, bindings[1], "false")):
            sql("UPDATE nd_outbox_writer SET resource_id=:'resource', generation=:'epoch', writable=:'opened';",
                resource=binding[0], epoch=binding[1], opened=opened)
        for sql in (ledger_sql, audit_sql):
            sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")

        class ResultRelay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/async/result")
                expect(self.headers["Authorization"], "Bearer " + token)
                body = self.rfile.read(int(self.headers["Content-Length"]))
                receiver = json.loads(body)["identity"]["target"]
                actual = request(peers[receiver], self.path, body, token)
                status, reply = overrides.get(receiver, actual)
                self.send_response(status)
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), ResultRelay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)

        def observer(uri, binding, push_port=None):
            outbound = {} if push_port is None else {
                "DC03_RESULT_PUSH_URL_LEDGER": f"http://127.0.0.1:{push_port}/send"
            }
            with patch.dict("os.environ", {
                f"DC03_RESULT_PEER_{name.upper()}": f"http://127.0.0.1:{relay.server_port}" for name in push_tokens
            } | {f"DC03_RESULT_PUSH_TOKEN_{name.upper()}": proof for name, proof in push_tokens.items()}
                | {"DC03_QUERY_COMMAND_ENQUEUE": "1", "DC03_SENDER_EVIDENCE_POLICY": "1"} | outbound):
                return start(stack, binary, "outbox", uri, token, outbox_drain=True, outbox_binding=binding)

        def call(port, route, value):
            return request(port, route, json.dumps(value), token)

        def result(port, op, value):
            return call(port, "/outbox/results/" + op, value)

        def view(port, kind="Found"):
            status, body = result(port, "status", q)
            expect(status, 200)
            decoded = json.loads(body)
            expect(decoded.pop("type").rsplit(".", 1)[-1], kind)
            return decoded

        _, origin = observer(source, bindings[0])
        expiry = int(src("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        invocation = "same-command-for-two-targets"
        envelopes = {}
        for name, amount in (("ledger", 7), ("audit", 13)):
            identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders",
                            target=name, messageId="externally-dispatched", invocationId=invocation,
                            requestDigest=hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest())
            envelopes[name] = dict(identity=identity, amount=amount, expiresAt=expiry)
        register = dict(key="original", retentionUntil=expiry + 600,
                        targets=[dict(identity=e["identity"], acceptUntil=expiry) for e in envelopes.values()])

        def register_other(message):
            identity = dict(envelopes["ledger"]["identity"], invocationId="other-invocation", messageId=message)
            other = dict(register, key="other-plan", targets=[dict(identity=identity, acceptUntil=expiry)])
            code, body = result(origin, "register", other)
            expect(code, 200)
            return body.decode()

        def remove_other(op):
            src("""
                BEGIN;
                DELETE FROM nd_result_target WHERE operation_id=:'id';
                DELETE FROM nd_result_plan WHERE operation_id=:'id';
                DELETE FROM nd_submission WHERE operation_id=:'id' AND submission_key='other-plan';
                COMMIT;
            """, id=op)

        def pending_record(op):
            return json.loads(src("""
                SELECT jsonb_build_object('submission',to_jsonb(s),'result_plan',jsonb_strip_nulls(to_jsonb(p)),
                    'targets',(SELECT jsonb_agg(jsonb_build_object(
                        'target',jsonb_strip_nulls(to_jsonb(t)),'terminal',NULL) ORDER BY t.target_id)
                        FROM nd_result_target t WHERE t.operation_id=p.operation_id))
                FROM nd_submission s JOIN nd_result_plan p USING(operation_id) WHERE p.operation_id=:'id';
            """, id=op))

        # Register separately so both plans have genuine digests for the same ledger message.
        other_id = register_other("externally-dispatched")
        other_record = pending_record(other_id)
        remove_other(other_id)
        expect(request(origin, "/outbox/results/register", json.dumps(register))[0], 401)
        status, raw = result(origin, "register", register)
        expect(status, 200)
        operation = raw.decode()
        q = dict(operationId=operation)
        expect(call(origin, "/outbox/find", dict(key="original")), (200, raw))
        src("""
            CREATE TABLE saved_target AS SELECT * FROM nd_result_target WHERE target_id='audit';
            DELETE FROM nd_result_target WHERE target_id='audit';
        """)
        expect(result(origin, "register", register), (503, b"UNKNOWN"))
        expect(call(origin, "/outbox/find", dict(key="original")), (200, b"UNKNOWN"))
        view(origin, "Unknown")
        for name in ("audit", "ledger"):
            expect(result(origin, "status", dict(q, target=name)), result(origin, "status", q))
        src("UPDATE nd_result_target SET message_id='substitute' WHERE target_id='ledger';")
        src("INSERT INTO nd_result_target SELECT * FROM saved_target; DROP TABLE saved_target;")
        expect(call(origin, "/outbox/find", dict(key="original")), (200, b"UNKNOWN"))
        view(origin, "Unknown")
        # Freeze the key read after snapshot acquisition, then repair the plan in another session.
        src("""
            ALTER TABLE nd_submission RENAME TO snapshot_keys;
            CREATE FUNCTION pause_key() RETURNS boolean LANGUAGE plpgsql VOLATILE AS $$
            BEGIN
                PERFORM pg_advisory_xact_lock_shared(30047);
                RETURN true;
            END $$;
            CREATE VIEW nd_submission AS SELECT * FROM snapshot_keys WHERE pause_key();
        """)
        with ThreadPoolExecutor(1) as pool:
            with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(30047);",
                                    "sender key snapshot") as blocked:
                observing = pool.submit(call, origin, "/outbox/find", dict(key="original"))
                blocked(1)
                src("UPDATE nd_result_target SET message_id='externally-dispatched' WHERE target_id='ledger';")
            expect(observing.result(timeout=5), (200, b"UNKNOWN"))
        src("DROP VIEW nd_submission; DROP FUNCTION pause_key(); ALTER TABLE snapshot_keys RENAME TO nd_submission;")
        expect(call(origin, "/outbox/find", dict(key="original")), (200, raw))
        print("DC-30 sender key PASS: a later target repair cannot change an earlier key observation")
        expect(result(origin, "register", dict(register, targets=register["targets"][::-1])), (200, raw))
        expect(result(origin, "register", dict(register, targets=register["targets"][:1]))[0], 409)
        expect(src("SELECT count(*) FROM nd_outbox;"), "0")
        expect([item.get("terminal") for item in view(origin)["targets"]], [None, None])

        original_view = view(origin)
        original_record = pending_record(operation)
        other_id = register_other("other-message")
        expect(view(origin), original_view)
        expect(call(origin, "/outbox/find", dict(key="original")), (200, raw))
        change_message = """
            UPDATE nd_result_target SET message_id=:'message' WHERE operation_id=:'id' AND target_id='ledger'
            RETURNING target_id;
        """
        expect(src(change_message, id=other_id, message="externally-dispatched"), "ledger")
        expect(pending_record(operation), original_record)
        view(origin, "Unknown")
        expect(call(origin, "/outbox/find", dict(key="original")), (200, b"UNKNOWN"))
        expect(src(change_message, id=other_id, message="other-message"), "ledger")
        expect(view(origin), original_view)
        expect(call(origin, "/outbox/find", dict(key="original")), (200, raw))
        remove_other(other_id)

        # A surviving key with neither representation is not a missing operation.
        submission = "SELECT to_jsonb(s) FROM nd_submission s WHERE operation_id=:'id';"
        original_key = src(submission, id=operation)
        expect(json.loads(original_key)["submission_key"], "original")
        src("""
            BEGIN;
            CREATE TABLE saved_plan AS SELECT * FROM nd_result_plan WHERE operation_id=:'id';
            CREATE TABLE saved_targets AS SELECT * FROM nd_result_target WHERE operation_id=:'id';
            DELETE FROM nd_result_target WHERE operation_id=:'id';
            DELETE FROM nd_result_plan WHERE operation_id=:'id';
            COMMIT;
        """, id=operation)
        expect(src(submission, id=operation), original_key)
        expect(src("SELECT (SELECT count(*) FROM saved_plan),(SELECT count(*) FROM saved_targets);"), "1|2")
        view(origin, "Unknown")
        src("""
            BEGIN;
            INSERT INTO nd_result_plan SELECT * FROM saved_plan;
            INSERT INTO nd_result_target SELECT * FROM saved_targets;
            DROP TABLE saved_targets,saved_plan;
            COMMIT;
        """)
        expect(view(origin), original_view)

        # Both foreign keys can be valid while EVENT and result-plan ownership conflict.
        expect(src("""
            INSERT INTO nd_outbox(namespace,tenant,caller_scope,operation_id,destination,target_id,
                subscription_version,operation_type,schema_version,kind,reply_mode,payload,accept_until,execute_until)
            SELECT namespace,tenant,caller_scope,operation_id,'ledger','ledger',
                   1,'credit',1,'EVENT','NONE','7',:'expiry',:'expiry'
            FROM nd_result_plan WHERE operation_id=:'id' RETURNING operation_id;
        """, id=operation, expiry=expiry), operation)
        view(origin, "Unknown")
        expect(src("DELETE FROM nd_outbox WHERE operation_id=:'id' RETURNING operation_id;", id=operation), operation)
        expect(src(submission, id=operation), original_key)
        expect(view(origin), original_view)
        expect(src("SELECT count(*) FROM nd_remote_result;"), "0")

        def reconcile(port, name, outcome):
            expect(result(port, "reconcile", dict(q, target=name)), (200, outcome.encode()))

        def push(port, name, receipt):
            return request(port, "/outbox/results/observe", json.dumps(dict(q, receipt=json.loads(receipt))),
                           push_tokens.get(name, token))

        def ack(receipt):
            return dict(protocolVersion=1, result=dict(q, receipt=json.loads(receipt)))

        def diagnostic(sql, target_name):
            return sql("""
                SELECT terminal_conflict_digest,terminal_conflict_at_ms FROM nd_result_target
                WHERE operation_id=:'id' AND target_id=:'target';
            """, id=operation, target=target_name)

        def read_remote(name, code):
            _, body = wait_for(lambda: call(peers[name], "/async/result", envelopes[name]),
                               lambda pair: pair[0] == code, f"{name} receipt")
            return body

        with hold_table(ledger_sql, "receipt_gate") as reached:
            _, peers["ledger"] = start(stack, binary, "receiver", ledger, token, target="ledger", async_inbox=True)
            reached(1)
            _, peers["audit"] = start(stack, binary, "receiver", audit, token, target="audit",
                                      async_inbox=True, async_reject=True)
            expect(call(peers["ledger"], "/async/accept", envelopes["ledger"])[0], 202)
            pending = read_remote("ledger", 202)
            reconcile(origin, "ledger", "NON_TERMINAL")
            expect(push(origin, "ledger", pending), (409, b"NON_TERMINAL"))
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(call(peers["audit"], "/async/accept", envelopes["audit"])[0], 202)
            failure = read_remote("audit", 200)
            expect(json.loads(failure)["state"], "FAILED")
            expect(push(origin, "ledger", failure), (403, b"FORBIDDEN"))
            expect(push(origin, "admin", failure), (401, b"unauthorized"))
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            src("""
                CREATE FUNCTION change_terminal() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_remote_result SET rejection='SUBSTITUTED'
                    WHERE operation_id=NEW.operation_id AND target_id=NEW.target_id;
                    RETURN NULL;
                END $$;
                CREATE TRIGGER change_terminal AFTER INSERT ON nd_remote_result
                    FOR EACH ROW EXECUTE FUNCTION change_terminal();
            """)
            expect(push(origin, "audit", failure), (503, b"UNKNOWN"))
            expect(src("SELECT count(*) FROM nd_remote_result;"), "0")
            src("DROP TRIGGER change_terminal ON nd_remote_result; DROP FUNCTION change_terminal();")
            with ThreadPoolExecutor(max_workers=2) as pool:
                audit_query = dict(q, target="audit")
                with _hold_fixture_lock(src, f"""
                    SELECT pg_backend_pid() FROM nd_result_target
                    WHERE operation_id='{uuid.UUID(operation)}' AND target_id='audit' FOR UPDATE;
                """.strip(), "sender target result") as waiting:
                    attempts = [pool.submit(result, origin, "reconcile", audit_query),
                                pool.submit(push, origin, "audit", failure)]
                    waiting(2)
                queried, pushed = [attempt.result() for attempt in attempts]
                expect(queried[0], 200)
                assert queried[1] in (b"APPLIED", b"ALREADY_APPLIED"), queried
                expect(pushed[0], 200)
                expect(json.loads(pushed[1]), ack(failure))
            reconcile(origin, "audit", "ALREADY_APPLIED")
            contradiction = json.dumps(dict(json.loads(failure), rejection="CONTRADICTORY_TERMINAL"),
                                       separators=(",", ":")).encode()
            # Old schemas continue serving exact outcomes, but cannot claim to have retained evidence.
            expect(push(origin, "audit", contradiction), (503, b"UNKNOWN"))
            expect(push(origin, "audit", failure)[0], 200)
            src(conflict_schema)
            expect(push(origin, "ledger", contradiction), (403, b"FORBIDDEN"))
            mismatched = json.dumps(dict(json.loads(contradiction), receiptId=str(uuid.uuid4())))
            expect(push(origin, "audit", mismatched), (409, b"CONFLICT"))
            expect(diagnostic(src, "audit"), "|")
            src("""
                CREATE FUNCTION change_diagnostic() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN NEW.terminal_conflict_digest=repeat('a',64); RETURN NEW; END $$;
                CREATE TRIGGER change_diagnostic BEFORE UPDATE OF terminal_conflict_digest ON nd_result_target
                    FOR EACH ROW EXECUTE FUNCTION change_diagnostic();
            """)
            expect(push(origin, "audit", contradiction), (503, b"UNKNOWN"))
            expect(diagnostic(src, "audit"), "|")
            src("DROP TRIGGER change_diagnostic ON nd_result_target; DROP FUNCTION change_diagnostic();")
            saved_rows = """SELECT to_jsonb(t),to_jsonb(r) FROM nd_result_target t
                            LEFT JOIN nd_remote_result r USING(operation_id,target_id)
                            WHERE t.operation_id=:'id' ORDER BY t.target_id;"""
            original_rows = src(saved_rows, id=operation)
            src("CREATE SEQUENCE deferred_conflict_seen;")
            for attempt, mutation in enumerate(("terminal_conflict_at_ms=1", "accept_until=accept_until-1"), 1):
                # Only the initial diagnostic write queues the trigger. nextval survives rollback.
                src(f"""
                    CREATE FUNCTION drift_conflict() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE nd_result_target SET {mutation}
                        WHERE operation_id=NEW.operation_id AND target_id=NEW.target_id;
                        IF FOUND THEN PERFORM nextval('deferred_conflict_seen'); END IF;
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER drift_conflict AFTER UPDATE OF terminal_conflict_digest ON nd_result_target
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                        WHEN (OLD.terminal_conflict_digest IS NULL AND NEW.terminal_conflict_digest IS NOT NULL)
                        EXECUTE FUNCTION drift_conflict();
                """)
                expect(push(origin, "audit", contradiction), (503, b"UNKNOWN"))
                expect(src("SELECT last_value,is_called FROM deferred_conflict_seen;"), f"{attempt}|t")
                expect(diagnostic(src, "audit"), "|")
                expect(src(saved_rows, id=operation), original_rows)
                src("DROP TRIGGER drift_conflict ON nd_result_target; DROP FUNCTION drift_conflict();")
            src("DROP SEQUENCE deferred_conflict_seen;")
            lock = f"""
                SELECT pg_backend_pid() FROM nd_result_target
                WHERE operation_id='{uuid.UUID(operation)}' AND target_id='audit' FOR UPDATE;
            """.strip()
            policy = "/fixture/sender-evidence-policy"
            with ThreadPoolExecutor(max_workers=2) as pool:
                with _hold_fixture_lock(src, lock, "sender terminal conflict revocation") as waiting:
                    revoked = pool.submit(push, origin, "audit", contradiction)
                    waiting(1)
                    expect(request(origin, policy, "deny", token), (200, b"updated"))
                expect(revoked.result(), (403, b"FORBIDDEN"))
                expect(diagnostic(src, "audit"), "|")
                expect(request(origin, policy, "allow", token), (200, b"updated"))
                with _hold_fixture_lock(src, lock, "sender terminal conflict") as waiting:
                    observations = [pool.submit(push, origin, "audit", contradiction) for _ in range(2)]
                    waiting(2)
                for observed in observations:
                    expect(observed.result(), (409, b"CONFLICT"))
            original_diagnostic = diagnostic(src, "audit")
            fingerprint, at_ms = original_diagnostic.split("|")
            expect(fingerprint, hashlib.sha256(b"neton-sender-terminal-conflict-v1:" + contradiction).hexdigest())
            assert int(at_ms) > 0, original_diagnostic
            expect(int(at_ms) == 1, False)
            again = json.dumps(dict(json.loads(contradiction), rejection="ANOTHER_CONTRADICTION"))
            expect(push(origin, "audit", again), (409, b"CONFLICT"))
            expect(diagnostic(src, "audit"), original_diagnostic)
            overrides["ledger"] = (200, failure)
            reconcile(origin, "ledger", "CONFLICT")
            del overrides["ledger"]
            before = view(origin)
            expect(before["targets"][0]["terminalConflict"], dict(digest=fingerprint, observedAtEpochMillis=int(at_ms)))
            expect([item["terminal"]["state"] if item.get("terminal") else None for item in before["targets"]],
                   ["FAILED", None])
        success = read_remote("ledger", 200)
        expect(json.loads(success)["state"], "SUCCEEDED")
        expect(ledger_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(audit_sql("SELECT balance,applies FROM ledger;"), "0|0")

        # A conflict is evidence of an existing terminal, not an empty target.
        intact = src(saved_rows, id=operation)
        expect(call(origin, "/outbox/find", dict(key="original")), (200, raw))
        expect(src("""
            CREATE TABLE saved_terminal AS SELECT * FROM nd_remote_result
                WHERE operation_id=:'id' AND target_id='audit';
            DELETE FROM nd_remote_result WHERE operation_id=:'id' AND target_id='audit' RETURNING target_id;
        """, id=operation), "audit")
        expect(diagnostic(src, "audit"), original_diagnostic)
        view(origin, "Unknown")
        expect(call(origin, "/outbox/find", dict(key="original")), (200, b"UNKNOWN"))
        src("INSERT INTO nd_remote_result SELECT * FROM saved_terminal; DROP TABLE saved_terminal;")
        expect(src(saved_rows, id=operation), intact)
        expect(view(origin), before)
        expect(call(origin, "/outbox/find", dict(key="original")), (200, raw))

        isolated_uri, isolated = stack.enter_context(database("outbox"))
        isolated(intent_schema)
        isolated(conflict_schema)
        probe, probe_port = observer(isolated_uri, ("outbox-fixture", 1))
        verify_terminal_push(isolated, probe_port, token, push_tokens["ledger"], register, success)
        stop(probe)

        status, none = call(origin, "/outbox/submit", dict(key="event-none", payload="9", deadline=expiry))
        expect(status, 200)
        status, payload = call(origin, "/outbox/await-result", dict(operationId=none.decode()))
        expect(status, 200)
        expect(json.loads(payload)["type"].rsplit(".", 1)[-1], "ResultNotRequested")
        command_digest = hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "7"]').hexdigest()
        intents = [
            dict(identity=dict(protocolVersion=1, namespace="dc03-command", tenant="local", source="orders",
                               target=name, messageId=f"migrate-{name}", invocationId="migrate-query", requestDigest=command_digest),
                 operationType="credit", schemaVersion=1, acceptUntil=expiry, payload="7", kind="COMMAND", replyMode="QUERY")
            for name in ("audit", "ledger")
        ]
        intent_input = dict(key="migrating-query", commands=intents, retentionUntil=expiry + 600)
        status, intent_id = call(origin, "/outbox/query-commands", intent_input)
        expect(status, 200)
        saved_wires = src("SELECT json_agg(query_wire ORDER BY target_id) FROM nd_result_target WHERE query_wire IS NOT NULL;")
        expect([json.loads(wire) for wire in json.loads(saved_wires)], intents)
        # Witness an actual INSERT before the cutoff and hold it until after the cutoff.
        # The nontransactional sequence proves the rejection was not an early admission failure.
        src("""
            CREATE SEQUENCE terminal_wait_witness;
            CREATE FUNCTION wait_for_drain() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE cutoff timestamptz;
            BEGIN
                SELECT drain_deadline INTO STRICT cutoff FROM nd_outbox_writer WHERE singleton;
                IF cutoff > clock_timestamp() THEN
                    PERFORM nextval('terminal_wait_witness');
                    PERFORM pg_sleep_until(cutoff + interval '1 millisecond');
                END IF;
                RETURN NULL;
            END $$;
            CREATE TRIGGER wait_for_drain AFTER INSERT ON nd_remote_result
                FOR EACH ROW EXECUTE FUNCTION wait_for_drain();
        """)
        status, cutoff = request(origin, "/outbox/drain", "1000", token)
        expect(status, 200)
        expect(push(origin, "ledger", success), (503, b"UNKNOWN"))
        expect(src("SELECT last_value,is_called FROM terminal_wait_witness;"), "1|t")
        expect(src("SELECT target_id FROM nd_remote_result;"), "audit")
        expect(request(origin, "/outbox/drain", "1000", token), (200, cutoff))
        src("DROP TRIGGER wait_for_drain ON nd_remote_result; DROP FUNCTION wait_for_drain();")
        expect(request(origin, "/outbox/freeze", "", token), (200, b"true"))
        reconcile(origin, "ledger", "UNKNOWN")
        expect(push(origin, "ledger", success), (503, b"UNKNOWN"))
        expect(push(origin, "audit", again), (503, b"UNKNOWN"))
        expect(diagnostic(src, "audit"), original_diagnostic)
        expect(src("SELECT count(*) FROM nd_remote_result;"), "1")

        result_code, frozen = request(origin, "/outbox/manifest", "", token)
        expect(result_code, 200)
        digest = frozen.decode()
        src("""
            CREATE TABLE saved_intent AS SELECT * FROM nd_result_target WHERE message_id='migrate-audit';
            DELETE FROM nd_result_target WHERE message_id='migrate-audit';
        """)
        expect(request(origin, "/outbox/manifest", "", token), (409, b"CONFLICT"))
        src("INSERT INTO nd_result_target SELECT * FROM saved_intent; DROP TABLE saved_intent;")
        expect(request(origin, "/outbox/manifest", "", token), (200, frozen))
        plan = dict(migration="sender-results-copy", sourceResource=bindings[0][0], sourceEpoch=bindings[0][1],
                    targetResource=bindings[1][0], targetIncarnation=str(uuid.uuid4()), targetEpoch=bindings[1][1],
                    sourceSnapshotDigest=digest, outboxManaged=True)
        plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True).encode()).hexdigest()
        controller = "controller"
        for sql, binding in ((src, bindings[0]), (dst, bindings[1])):
            sql("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:'local',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                    :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true);
            """, local=binding[0], token=controller, **plan)

        def migration(uri, binding, peer=None):
            config = {"RESOURCE": binding[0]}
            if peer is not None:
                config["PEER"] = f"http://127.0.0.1:{peer}"
            return start(stack, binary, "migration", uri, token, cutover=config)

        def control(port, op, version):
            return call(port, "/migration/cutover/" + op, dict(plan=plan, token=controller, version=version, digest=digest))

        def export(after):
            status, page = call(origin, "/outbox/export", dict(after=after, limit=1))
            expect(status, 200)
            return json.loads(page)

        first = export(None)
        second = export(first["last"])
        third = export(second["last"])
        intent_cursor = "s:" + intent_id.decode()
        expect({second["last"], third["last"]}, {"s:" + operation, intent_cursor})

        def copy(port, index, page, size=1):
            return call(port, "/migration/cutover/copy-outbox", dict(plan=plan, token=controller, id=f"page-{index}",
                        expectedVersion=index, cursor=index, nextCursor=index + size, page=page))

        def reject_plan_page(port, index, page, records):
            # Recompute the transport digest so rejection must come from the plan itself.
            rows = json.dumps(records)
            payload = f"neton-outbox-page-v2:{page.get('after') or ''}:{page['last']}:{rows}"
            damaged = dict(page, rows=rows, digest=hashlib.sha256(payload.encode()).hexdigest())
            expect_page_rollback(port, index, damaged, records, len(records))

        def expect_page_rollback(port, index, page, records, size):
            state = """
                SELECT cursor_pos,manifest_version,
                    (SELECT count(*) FROM nd_migration_batch),
                    (SELECT count(*) FROM nd_migration_batch_payload),
                    (SELECT count(*) FROM nd_submission),(SELECT count(*) FROM nd_outbox),
                    (SELECT count(*) FROM nd_result_plan),(SELECT count(*) FROM nd_result_target),
                    (SELECT count(*) FROM nd_remote_result)
                FROM nd_migration_control;
            """
            checkpoint = dst(state)
            expect(copy(port, index, page, size), (409, b"CONFLICT"))
            expect(dst(state), checkpoint)
            for record in records:
                expect(dst("SELECT count(*) FROM nd_submission WHERE operation_id=:'id';",
                           id=record["submission"]["operation_id"]), "0")
            expect(dst("SELECT count(*) FROM nd_migration_batch WHERE batch_id=:'id';", id=f"page-{index}"), "0")

        _, reserve = migration(target, bindings[1])
        _, source_control = migration(source, bindings[0], reserve)
        importer, dest_control = migration(target, bindings[1], source_control)
        status, checkpoint = copy(dest_control, 0, first)
        expect(status, 200)
        stop(importer)
        _, dest_control = migration(target, bindings[1], source_control)
        expect(copy(dest_control, 0, first), (200, checkpoint))
        expect(control(source_control, "verify", 0), (200, b"VERIFIED"))
        expect(control(source_control, "retire-outbox", 0)[0], 200)
        expect(control(dest_control, "verify", 1), (200, b"VERIFIED"))
        expect(control(dest_control, "activate-outbox", 1), (409, b"CONFLICT"))
        expect(dst("SELECT writable FROM nd_outbox_writer;"), "f")
        # Before either plan page, retry the same checkpoint with two individually valid plans.
        collision = sorted([original_record, other_record], key=lambda row: row["result_plan"]["operation_id"])
        last = "s:" + collision[-1]["result_plan"]["operation_id"]
        reject_plan_page(dest_control, 1, dict(second, last=last), collision)
        for index, page in enumerate((second, third), start=1):
            if page["last"] == "s:" + operation:
                before_fail = dst("SELECT cursor_pos,manifest_version FROM nd_migration_control;")
                expect(copy(dest_control, index, page), (409, b"CONFLICT"))
                expect(dst("SELECT cursor_pos,manifest_version FROM nd_migration_control;"), before_fail)
                expect(dst("SELECT count(*) FROM nd_result_target WHERE operation_id=:'id';", id=operation), "0")
                expect(dst("SELECT count(*) FROM nd_migration_batch WHERE batch_id=:'id';", id=f"page-{index}"), "0")
                dst(conflict_schema)
            if page["last"] == intent_cursor:
                before_fail = dst("SELECT cursor_pos,manifest_version FROM nd_migration_control;")
                expect(copy(dest_control, index, page), (409, b"CONFLICT"))
                expect(dst("SELECT cursor_pos,manifest_version FROM nd_migration_control;"), before_fail)
                expect(dst("SELECT count(*) FROM nd_submission WHERE submission_key='migrating-query';"), "0")
                expect(dst("SELECT count(*) FROM nd_migration_batch WHERE batch_id=:'id';", id=f"page-{index}"), "0")
                dst(intent_schema)
            # Both plan types now have their required destination columns. A
            # changed second member must not leave the first member or its result.
            records = json.loads(page["rows"])
            members = records[0]["targets"]
            expect([m["target"]["target_id"] for m in members], ["audit", "ledger"])
            members[1]["target"]["message_id"] = "substituted"
            reject_plan_page(dest_control, index, page, records)
            if page["last"] == "s:" + operation:
                records = json.loads(page["rows"])
                audit_member = records[0]["targets"][0]
                expect(audit_member["target"]["terminal_conflict_digest"], fingerprint)
                expect(audit_member["terminal"]["state"], "FAILED")
                audit_member["terminal"] = None
                reject_plan_page(dest_control, index, page, records)

                # Import the unmodified page. Only the deferred INSERT introduces the duplicate ledger key.
                dst("""
                    CREATE SEQUENCE plan_collision_seen;
                    CREATE FUNCTION inject_plan_collision() RETURNS trigger LANGUAGE plpgsql AS $$
                    DECLARE rival jsonb := TG_ARGV[0]::jsonb;
                    BEGIN
                        INSERT INTO nd_submission SELECT * FROM jsonb_populate_record(
                            NULL::nd_submission,rival->'submission');
                        INSERT INTO nd_result_plan SELECT * FROM jsonb_populate_record(
                            NULL::nd_result_plan,rival->'result_plan');
                        INSERT INTO nd_result_target SELECT * FROM jsonb_populate_record(
                            NULL::nd_result_target,rival->'targets'->0->'target');
                        PERFORM nextval('plan_collision_seen');
                        RETURN NULL;
                    END $$;
                    CREATE CONSTRAINT TRIGGER inject_plan_collision AFTER INSERT ON nd_result_plan
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.operation_id=:'id'::uuid)
                        EXECUTE FUNCTION inject_plan_collision(:'rival');
                """, id=operation, rival=json.dumps(other_record))
                expect_page_rollback(dest_control, index, page, [original_record, other_record], 1)
                expect(dst("SELECT last_value,is_called FROM plan_collision_seen;"), "1|t")
                dst("DROP TRIGGER inject_plan_collision ON nd_result_plan; DROP FUNCTION inject_plan_collision();")
            expect(copy(dest_control, index, page)[0], 200)
        expect(control(dest_control, "verify", 3), (200, b"VERIFIED"))
        status, activation = control(dest_control, "activate-outbox", 3)
        expect(status, 200)
        expect(control(dest_control, "activate-outbox", 3), (200, activation))

        worker, destination = observer(target, bindings[1])
        expect(view(destination), before)
        for name, item in zip(("audit", "ledger"), before["targets"]):
            expect(item["target"]["identity"]["target"], name)
            code, selected = result(destination, "status", dict(q, target=name, waitMillis=0))
            expect(code, 200)
            expect(json.loads(selected)["targets"], [item])
        code, missing = result(destination, "status", dict(q, target="absent"))
        expect(code, 200)
        expect(json.loads(missing)["type"].endswith("NotFound"), True)
        expect(diagnostic(dst, "audit"), original_diagnostic)
        expect(result(destination, "register", register), (200, raw))
        expect(call(destination, "/outbox/find", dict(key="original")), (200, raw))
        expect(call(destination, "/outbox/query-commands", intent_input), (200, intent_id))
        expect(dst("SELECT json_agg(query_wire ORDER BY target_id) FROM nd_result_target WHERE query_wire IS NOT NULL;"), saved_wires)
        mode = "drop"
        wires = []

        class AckRelay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/send")
                expect(self.headers["Authorization"], "Bearer " + push_tokens["ledger"])
                body = self.rfile.read(int(self.headers["Content-Length"]))
                wires.append(body)
                status, response = request(destination, "/outbox/results/observe", body, push_tokens["ledger"])
                expect(status, 200)
                expect(json.loads(response), ack(success))
                if mode == "drop":
                    self.close_connection = True
                    return
                if mode == "bare":
                    response = b"APPLIED"
                elif mode == "wrong":
                    wrong = json.loads(response)
                    wrong["result"]["receipt"]["result"] = "wrong result"
                    response = json.dumps(wrong).encode()
                self.send_response(status)
                self.send_header("Content-Length", str(len(response) + (mode == "truncated")))
                self.end_headers()
                self.wfile.write(response)

        ack_relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), AckRelay))
        ack_thread = threading.Thread(target=ack_relay.serve_forever, daemon=True)
        ack_thread.start()
        stack.callback(ack_thread.join, 5)
        stack.callback(ack_relay.shutdown)
        _, publisher = observer(source, bindings[0], ack_relay.server_port)
        with ThreadPoolExecutor(max_workers=2) as pool:
            waiting = pool.submit(result, destination, "status", dict(q, waitMillis=5000))
            expect(result(destination, "snapshot", {}), (200, raw))
            completed = pool.submit(result, destination, "status", dict(q, target="audit", waitMillis=5000))
            expect(json.loads(completed.result(timeout=2)[1])["targets"], [before["targets"][0]])
            expect(waiting.done(), False)
            expect(result(publisher, "transmit", dict(q, receipt=json.loads(success))), (503, b"UNKNOWN"))
            expect(waiting.result(timeout=6), result(destination, "status", q))
            expect(dst("SELECT count(*) FROM nd_remote_result;"), "2")
        for mode in ("bare", "wrong", "truncated", "matching"):
            transmitted = result(publisher, "transmit", dict(q, receipt=json.loads(success)))
            expect(transmitted, (200, b"CONFIRMED") if mode == "matching" else (503, b"UNKNOWN"))
            expect(dst("SELECT count(*) FROM nd_remote_result;"), "2")
        expect(len(wires), 5)
        expect(len(set(wires)), 1)
        stop(worker)
        _, destination = observer(target, bindings[1])
        pushed = push(destination, "ledger", success)
        expect(pushed[0], 200)
        expect(json.loads(pushed[1]), ack(success))
        expect(push(destination, "ledger", pending), (409, b"NON_TERMINAL"))
        reconcile(destination, "ledger", "ALREADY_APPLIED")
        overrides["ledger"] = (202, pending)
        reconcile(destination, "ledger", "NON_TERMINAL")
        overrides["ledger"] = (200, json.dumps(dict(json.loads(success), result="different")).encode())
        reconcile(destination, "ledger", "CONFLICT")
        expect(push(destination, "ledger", overrides["ledger"][1]), (409, b"CONFLICT"))
        assert diagnostic(dst, "ledger").split("|")[0], "trusted query contradiction must record evidence"
        expect(push(destination, "audit", again), (409, b"CONFLICT"))
        expect(diagnostic(dst, "audit"), original_diagnostic)
        expect(diagnostic(src, "audit"), original_diagnostic)
        after = view(destination)["targets"]
        expect(after[0], before["targets"][0])
        expect(after[1]["terminal"], json.loads(success))
        expect(after[1]["terminalConflict"]["digest"], diagnostic(dst, "ledger").split("|")[0])
        expect(src("SELECT count(*) FROM nd_remote_result;"), "1")
        expect(dst("SELECT count(*) FROM nd_remote_result;"), "2")
        expect(ledger_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(audit_sql("SELECT balance,applies FROM ledger;"), "0|0")
        print("DC-39 sender terminal evidence PASS: authenticated contradiction is durable, bounded and survives cutover")
        print("DC-23 RESULT HTTP PASS: lost and mismatched ACK stay unknown; only exact committed reply confirms")
        print("DC-30 push result PASS: receiver-bound auth, shared settlement with queries, frozen source and restart replay")
        print("DC-30 sender results PASS: terminal-only matching, original key, ordered independent facts, resumable cutover")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

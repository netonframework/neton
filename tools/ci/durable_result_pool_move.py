"""Move a full RESULT pool through real Neton HTTP and independent PostgreSQL writers."""
import hashlib
import json
import os
import secrets
import sys
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, reject_async_commit, request, start
from durable_outbox_copy import wait_for
from result_evidence_immutability import verify as verify_audit
from saga_forward_cutover import kill, unread_post


def run(binary, successor=False, audited=False, active_lease=False):
    assert not active_lease or audited
    assert not audited or successor
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("receiver"))
        target_uri, target = stack.enter_context(database("receiver"))
        if successor:
            third_uri, third = stack.enter_context(database("receiver"))
        sender_uri, sender = stack.enter_context(database("outbox"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for sql in ((source, target, third) if successor else (source, target)):
            for file in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql",
                         "V037__callback_inbox_trace.sql", "V044__async_inbox_result_binding.sql",
                         "V045__async_inbox_result_terminal_fence.sql", "V048__async_result_reservation_capacity.sql",
                         "V057__async_result_outstanding_pool.sql", "V059__async_result_pool_transfer.sql"):
                sql((migrations / file).read_text())
            if successor:
                sql((migrations / "V069__result_pool_successor.sql").read_text())
            if audited:
                sql((migrations / "V047__async_result_recovery_audit.sql").read_text())
                if active_lease:
                    sql((migrations / "V076__result_evidence_immutability.sql").read_text())
            sql((migrations / "V075__result_pool_checked_release.sql").read_text())
            sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
        a, b, empty = "dc03", "dc03-alt", "dc03-empty"
        source("""
            INSERT INTO nd_async_result_pool VALUES ('outcomes',2);
            INSERT INTO nd_async_result_pool_member VALUES ('dc03','local','orders','ledger','outcomes'),
              ('dc03-alt','local','orders','ledger','outcomes'),('dc03-empty','local','orders','ledger','outcomes');
        """)
        auth, push_auth = secrets.token_hex(32), secrets.token_hex(32)
        expiry = int(source("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        scopes = {ns: dict(namespace=ns, tenant="local", source="orders", target="ledger") for ns in (a, b, empty)}
        senders, operations, envelopes = {}, {}, {}
        for ns in ((a, b, empty) if audited else (a, b)):
            with patch.dict(os.environ, DC03_RESULT_NAMESPACE=ns,
                            DC03_RESULT_PEER_LEDGER="http://127.0.0.1:1", DC03_RESULT_PEER_AUDIT="http://127.0.0.1:1",
                            DC03_RESULT_PUSH_TOKEN_LEDGER=push_auth):
                _, senders[ns] = start(stack, binary, "outbox", sender_uri, auth)
            identity = dict(scopes[ns], protocolVersion=1, messageId=f"{ns}-message", invocationId=f"{ns}-call",
                            requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
            envelopes[ns] = dict(identity=identity, amount=7, expiresAt=expiry)
            status, operation = request(senders[ns], "/outbox/results/register", json.dumps(dict(
                key="pool-transfer", retentionUntil=expiry + 600, targets=[dict(identity=identity, acceptUntil=expiry)])), auth)
            expect(status, 200)
            operations[ns] = operation.decode()

        observed = Queue()
        release_lost = threading.Event()
        allow_ack = threading.Event()
        release_audit = threading.Event()
        proofs = []
        proof_ready, release_proof = threading.Event(), threading.Event()
        ack_sent = threading.Event()
        first = True
        relay_lock = threading.Lock()

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                nonlocal first
                expect(self.headers["Authorization"], "Bearer " + push_auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                if self.path == "/proof":
                    proof = json.loads(raw)
                    proofs.append(proof)
                    ns = proof["identity"]["namespace"]
                    status, body = request(senders[ns], "/outbox/results/proof", raw, push_auth)
                    if ns == a and active_lease:
                        expect(status, 200)
                        expect(json.loads(body), dict(protocolVersion=1, result=json.loads(first_wire)))
                        proof_ready.set()
                        assert release_proof.wait(5)
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                expect(self.path, "/result")
                wire = json.loads(raw)
                ns = wire["receipt"]["identity"]["namespace"]
                status, ack = request(senders[ns], "/outbox/results/observe", raw, push_auth)
                expect(status, 200)
                expect(json.loads(ack), dict(protocolVersion=1, result=wire))
                if ns == empty and not release_audit.is_set():
                    observed.put((ns, raw))
                    assert release_audit.wait(45)
                    return
                with relay_lock:
                    loses_ack, first = first, False
                observed.put((ns, raw))
                if loses_ack:
                    assert release_lost.wait(45)
                    return
                assert allow_ack.wait(45)
                self.send_response(200)
                self.send_header("Content-Length", str(len(ack)))
                self.end_headers()
                self.wfile.write(ack)
                if ns == a:
                    ack_sent.set()

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(release_lost.set)
        stack.callback(allow_ack.set)
        stack.callback(release_audit.set)
        stack.callback(release_proof.set)

        def boot(db, ns):
            proof = dict(DC03_ASYNC_RESULT_STATUS_TOKEN=auth,
                         DC03_ASYNC_RESULT_PROOF_URL=f"http://127.0.0.1:{relay.server_port}/proof") if ns == empty else {}
            with patch.dict(os.environ, DC03_RESULT_NAMESPACE=ns, DC03_RESULT_HTTP_TIMEOUT_MS="45000",
                            **proof,
                            DC03_RESULT_SCAN_GATE="1",
                            DC03_ASYNC_RESULT_URL=f"http://127.0.0.1:{relay.server_port}/result",
                            DC03_ASYNC_RESULT_TOKEN=push_auth, DC03_ASYNC_RESULT_OPERATION=operations[ns],
                            DC03_ASYNC_RESULT_DEADLINE=str(expiry + 600), DC03_ASYNC_RESULT_POOL="outcomes"):
                return start(stack, binary, "receiver", db, auth, async_inbox=True)

        def start_control():
            with patch.dict(os.environ, DC03_RESULT_POOL_TARGET_DB=target_uri):
                return start(stack, binary, "control", source_uri, auth)

        def accept(port, ns, op="accept", envelope=None):
            return request(port, f"/async/{op}", json.dumps(envelope or envelopes[ns]), auth)

        def charges(sql):
            return sql("SELECT receipt_id FROM nd_async_result_pool_charge ORDER BY receipt_id;").splitlines()

        control, port = start_control()

        def call(op, data):
            return request(port, f"/pool/{op}", json.dumps(data), auth)

        def ok(op, data):
            status, body = call(op, data)
            assert status == 200, (op, status, body)
            return body

        move = dict(poolId="outcomes", outstandingLimit=2, scopes=list(scopes.values()), offerId=str(uuid.uuid4()),
                    migration="pooled-result-http", sourceResource="result-pool-source", sourceEpoch=1,
                    targetResource="result-pool-target", targetEpoch=2, targetIncarnation="8ccaab66-2096-4d8b-9e70-e4116257b588")
        gate = "SELECT pg_backend_pid() FROM receipt_gate WHERE id=1 FOR UPDATE;"
        source_ledger = "14|2" if audited else "7|1"
        if audited:
            with _hold_fixture_lock(source, gate, "admit audited receipt before both scans") as waiting:
                process, receiver = boot(source_uri, empty)
                waiting(2)
                status, body = accept(receiver, empty)
                expect(status, 202)
                original = json.loads(body)["receiptId"]
            ns, sent = observed.get(timeout=12)
            expect(ns, empty)
            expect(json.loads(sent)["receipt"]["receiptId"], original)
            if active_lease:
                expect(source("""
                    SELECT attempts FROM nd_async_result_outbox WHERE receipt_id=:'id' AND state='LEASED'
                      AND lease_until>clock_timestamp() AND lease_token IS NOT NULL;
                """, id=original), "1")
            else:
                kill(process)
                release_audit.set()
                # Inject an exhausted local lease only after the sender committed its actual observation.
                expect(source("""
                    UPDATE nd_async_result_outbox SET state='NEEDS_ATTENTION',lease_token=NULL,lease_until=NULL
                    WHERE receipt_id=:'id' AND state='LEASED' RETURNING attempts;
                """, id=original), "1")
                process, receiver = boot(source_uri, empty)
            expect(charges(source), [original])
            command = dict(receiptId=original, commandId="pool-proof", expectedAttempts=1, reasonCode="LOST_ACK")
            if active_lease:
                with unread_post(receiver, "/async/delivery-reconcile", json.dumps(command), auth):
                    saved = wait_for(lambda: source("""
                        SELECT recovery_audit FROM nd_async_result_outbox WHERE receipt_id=:'id';
                    """, id=original), bool, "commit before dropping reply")
                    kill(process)
                release_audit.set()
                process, receiver = boot(source_uri, empty)
                status, decision = request(receiver, "/async/delivery-decision", json.dumps(command), auth)
                expect(status, 200)
                expect(json.loads(decision), json.loads(saved))
                verify_audit(source, original)
            else:
                status, decision = request(receiver, "/async/delivery-reconcile", json.dumps(command), auth)
            expect(status, 200)
            expect(json.loads(decision)["command"], command)
            def read_decision(token=auth, **changes):
                return request(receiver, "/async/delivery-decision", json.dumps(dict(command, **changes)), token)

            expect(read_decision(), (200, decision))
            expect(read_decision("wrong")[0], 401)
            expect(read_decision(commandId="other"), (404, b"NOT_FOUND"))
            expect(read_decision(reasonCode="OTHER"), (409, b"ID_CONFLICT"))
            expect(json.loads(decision)["operationId"], operations[empty])
            expect(charges(source), [])
            expect(source("""
                SELECT state,lease_token IS NULL,lease_until IS NULL FROM nd_async_result_outbox WHERE receipt_id=:'id';
            """, id=original), "CONFIRMED|t|t")
            release_audit.set()
            kill(process)
        with _hold_fixture_lock(source, gate, "first admission before either worker scans") as waiting:
            old_a, old_a_port = boot(source_uri, a)
            waiting(2)
            result_a = accept(old_a_port, a)
            expect(result_a[0], 202)
            receipt_a = json.loads(result_a[1])["receiptId"]
        ns, first_wire = observed.get(timeout=12)
        expect(ns, a)
        expect(json.loads(first_wire)["receipt"]["receiptId"], receipt_a)
        expect(source("SELECT balance,applies FROM ledger;"), source_ledger)
        with _hold_fixture_lock(source, gate, "stop B after admission and before business SQL") as waiting:
            old_b, old_b_port = boot(source_uri, b)
            waiting(2)
            result_b = accept(old_b_port, b)
            expect(result_b[0], 202)
            receipt_b = json.loads(result_b[1])["receiptId"]
            kill(old_b)
        original_charges = sorted((receipt_a, receipt_b))
        expect(charges(source), original_charges)
        expect(source("SELECT (result IS NULL) FROM nd_async_inbox WHERE receipt_id=:'id';", id=receipt_b), "t")
        expect(source("SELECT count(*) FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=receipt_b), "0")
        expect(source("SELECT state FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=receipt_a), "LEASED")
        ok("reserve", move)
        standby, standby_port = boot(target_uri, a)
        expect(accept(standby_port, a), (503, b"UNKNOWN"))
        expect(target("SELECT count(*) FROM nd_async_inbox;"), "0")
        kill(standby)
        expect(call("reserve", dict(move, scopes=[scopes[a], scopes[b]])), (409, b"REFUSED"))
        assert call("freeze", move)[0] in (409, 503), "live RESULT lease allowed source freeze"
        expect(source("SELECT count(*) FROM nd_result_pool_move_scope;"), "0")
        expect(source("SELECT count(*) FROM nd_inbox_cutover;"), "0")
        kill(old_a)
        release_lost.set()
        source("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE receipt_id=:'id';", id=receipt_a)
        if audited and not active_lease:
            # V047 accepts any JSON object. A self-inconsistent decision must not
            # become the first trusted snapshot just because it can be copied.
            source("""
                UPDATE nd_async_result_outbox SET recovery_audit=jsonb_set(recovery_audit,
                    '{command,expectedAttempts}', '2'::jsonb) WHERE receipt_id=:'id';
            """, id=original)
            expect(call("freeze", move), (409, b"REFUSED"))
            expect(source("SELECT count(*) FROM nd_result_pool_move;"), "0")
            expect(source("SELECT count(*) FROM nd_inbox_cutover;"), "0")
            source("UPDATE nd_async_result_outbox SET recovery_audit=:'audit'::jsonb WHERE receipt_id=:'id';",
                   audit=decision.decode(), id=original)
        reject_async_commit(source, "nd_result_pool_move", lambda: call("freeze", move))
        expect(charges(source), original_charges)
        expect(source("SELECT count(*) FROM nd_inbox_cutover;"), "0")
        expect(source("SELECT count(*) FROM nd_migration_control;"), "0")
        plan = json.loads(ok("freeze", move))
        expect(plan["snapshot"]["chargeIds"], original_charges)
        expect([x["rows"] for x in plan["snapshot"]["scopes"]], [1, 1, int(audited)])
        expect(json.loads(ok("freeze", move)), plan)
        version = int(ok("copy", dict(plan=plan)))
        expect(version, 2 + int(audited))
        expect(int(ok("copy", dict(plan=plan))), version)
        bindings = dict(plan=plan, version=version)
        lookup = dict(bindings, scope=scopes[a], receipt=receipt_a)
        if audited:
            history = dict(bindings, scope=scopes[empty], receipt=original)
            by_id = dict(history, commandId=command["commandId"])
            expect(ok("decision-key", by_id), b"UNKNOWN")
            expect(ok("audit", history), b"UNKNOWN")
            decision_key = dict(bindings, scope=scopes[empty], command=command)
            expect(ok("decision", decision_key), b"UNKNOWN")
        expect(ok("lookup", lookup), b"UNKNOWN")
        expect(call("open", bindings), (409, b"REFUSED"))
        def refused_retirement(db, operation="retire"):
            expect(call(operation, bindings), (409, b"REFUSED"))
            expect(db("SELECT phase FROM nd_migration_control WHERE resource_id=:'id';",
                      id=bindings["plan"]["cutover"]["sourceResource"]), "FROZEN")
            expect(db("SELECT count(*) FROM nd_migration_retirement;"), "0")
            expect(charges(db), original_charges)

        target("UPDATE nd_migration_control SET verified_version=NULL,verified_digest=NULL;")
        refused_retirement(source)
        expect(int(ok("copy", dict(plan=plan))), version)
        refused_retirement(source, "retire-plan-only")
        with _hold_fixture_lock(target, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock_shared("
                                "hashtextextended('neton-durable:result-pool-target',0));", "pool target gate"):
            refused_retirement(source)
        for db in (target, source):
            # Simulate archive drift after verification without changing the checkpoint.
            for root in ("repeat('c',32)", "NULL"):
                db(f"""
                    ALTER TABLE nd_async_inbox DISABLE TRIGGER nd_guard_result_pool_move_async;
                    UPDATE nd_async_inbox SET receiver_trace_id={root},
                        receiver_parent_span_id=left({root},16) WHERE receipt_id=:'id';
                    ALTER TABLE nd_async_inbox ENABLE TRIGGER nd_guard_result_pool_move_async;
                """, id=receipt_b)
                if root != "NULL":
                    refused_retirement(source)
        retired = ok("retire", bindings)
        expect(ok("lookup", lookup), b"UNKNOWN")
        expect(target("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "0")
        expect(charges(target), [])
        target("""
            CREATE FUNCTION fixture_reject_pool_charge() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
                RAISE EXCEPTION 'activation fault after all memberships'; END $$;
            CREATE TRIGGER fixture_reject_pool_charge BEFORE INSERT ON nd_async_result_pool_charge
                FOR EACH ROW EXECUTE FUNCTION fixture_reject_pool_charge();
        """)
        expect(call("open", bindings)[0], 500)
        expect(target("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "0")
        expect(target("SELECT count(*) FROM nd_async_result_pool_member;"), "0")
        expect(ok("activation", bindings), b"UNKNOWN")
        target("DROP TRIGGER fixture_reject_pool_charge ON nd_async_result_pool_charge;")
        with unread_post(port, "/pool/open", json.dumps(bindings), auth):
            wait_for(lambda: target("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"),
                     lambda value: value == "3", "all target fences open in one committed activation")
            kill(control)
        _, port = start_control()
        committed = ok("activation", bindings)
        assert committed != b"UNKNOWN"
        expect(ok("open", bindings), committed)
        expect(ok("retire", bindings), retired)
        print("DC-18/DC-40 RESULT retirement PASS: both snapshots, verification, gate and typed reservation required")
        expect(ok("lookup", lookup), b"PENDING")
        expect(ok("lookup", dict(lookup, group="0" * 64)), b"UNKNOWN")
        if audited:
            expect(ok("audit", history), decision)
            expect(ok("decision-key", by_id), decision)
            expect(ok("decision-key", dict(by_id, commandId="other")), b"NOT_FOUND")
            expect(ok("audit", dict(history, group="0" * 64)), b"UNKNOWN")
            expect(ok("audit", dict(history, scope=scopes[a])), b"NOT_FOUND")
            expect(ok("decision", decision_key), decision)
            expect(ok("decision", dict(decision_key, group="0" * 64)), b"UNKNOWN")
            expect(ok("decision", dict(decision_key, scope=scopes[a])), b"NOT_FOUND")
            expect(ok("decision", dict(decision_key, command=dict(command, commandId="other"))), b"NOT_FOUND")
            expect(call("decision", dict(decision_key, command=dict(command, expectedAttempts=2))),
                   (409, b"ID_CONFLICT"))
        expect(charges(target), original_charges)
        expect(target("SELECT outstanding_limit FROM nd_async_result_pool;"), "2")
        expect(target("SELECT count(*) FROM nd_async_result_pool_member;"), "3")
        expect(target("SELECT result IS NULL FROM nd_async_inbox WHERE receipt_id=:'id';", id=receipt_b), "t")
        expect(target("SELECT count(*) FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=receipt_b), "0")
        expect(target("SELECT balance,applies FROM ledger;"), "0|0")
        _, old_port = boot(source_uri, b)
        expect(accept(old_port, b), (503, b"UNKNOWN"))
        expect(source("SELECT balance,applies FROM ledger;"), source_ledger)
        if successor:
            middle, middle_uri, first_port = target, target_uri, port
            previous = json.loads(committed)
            next_move = dict(move, migration="pooled-result-next", offerId=str(uuid.uuid4()),
                             sourceResource="pool-next:" + previous["receiptId"], sourceEpoch=2,
                             targetResource="result-pool-third", targetEpoch=3,
                             targetIncarnation="7817dc15-68e2-48b0-8a4b-340e18c501e3")

            def next_control():
                with patch.dict(os.environ, DC03_RESULT_POOL_TARGET_DB=third_uri,
                                DC03_ASYNC_RESULT_PROOF_URL=f"http://127.0.0.1:{relay.server_port}/proof",
                                DC03_ASYNC_RESULT_TOKEN=push_auth,
                                DC03_POOL_PREVIOUS_ACTIVATION=committed.decode()):
                    return start(stack, binary, "control", middle_uri, auth)

            controller, port = next_control()
            ok("reserve", next_move)
            if audited and not active_lease:
                def first_read(op, data):
                    return request(first_port, "/pool/" + op, json.dumps(data), auth)

                for replacement in (None, dict(json.loads(decision), actor="different-operator"),
                                    dict(json.loads(decision), command=dict(command, commandId="substituted"))):
                    middle("""
                        UPDATE nd_async_result_outbox SET recovery_audit=NULLIF(:'audit','')::jsonb
                        WHERE receipt_id=:'id';
                    """, id=original, audit=json.dumps(replacement) if replacement else "")
                    for op, data in (("audit", history), ("decision", decision_key), ("decision-key", by_id),
                                     ("decision-key", dict(by_id, commandId="substituted")), ("lookup", history)):
                        expect(first_read(op, data), (200, b"UNKNOWN"))
                    expect(call("freeze", next_move), (409, b"REFUSED"))
                    expect(middle("SELECT count(*) FROM nd_result_pool_successor;"), "0")
                    expect(middle("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "3")
                    expect(charges(middle), original_charges)
                    middle("UPDATE nd_async_result_outbox SET recovery_audit=:'audit'::jsonb WHERE receipt_id=:'id';",
                           audit=decision.decode(), id=original)
                    expect(first_read("decision-key", by_id), (200, decision))
                print("DC-31/DC-39 PASS: missing or replaced decision cannot become an authoritative miss or successor")
            middle("""
                CREATE FUNCTION skip_close() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN IF OLD.namespace='dc03-alt' THEN RETURN NULL; END IF; RETURN NEW; END $$;
                CREATE TRIGGER zz_skip_close BEFORE UPDATE ON nd_inbox_cutover
                    FOR EACH ROW EXECUTE FUNCTION skip_close();
            """)
            expect(call("freeze", next_move)[0], 500)
            expect(middle("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "3")
            expect(middle("SELECT count(*) FROM nd_result_pool_successor;"), "0")
            expect(middle("SELECT count(*) FROM nd_migration_control;"), "1")
            middle("DROP TRIGGER zz_skip_close ON nd_inbox_cutover; DROP FUNCTION skip_close();")
            with unread_post(port, "/pool/freeze", json.dumps(next_move), auth):
                wait_for(lambda: middle("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"),
                         lambda value: value == "0", "atomic second freeze")
                kill(controller)
            controller, port = next_control()
            next_plan = json.loads(ok("freeze", next_move))
            expect(next_plan["snapshot"]["chargeIds"], original_charges)
            expect(json.loads(ok("freeze", next_move)), next_plan)
            expect(call("freeze", dict(next_move, offerId=str(uuid.uuid4()))), (409, b"REFUSED"))
            expect(request(first_port, "/pool/lookup", json.dumps(lookup), auth), (200, b"UNKNOWN"))
            if audited:
                expect(request(first_port, "/pool/audit", json.dumps(history), auth), (200, b"UNKNOWN"))
                expect(request(first_port, "/pool/decision-key", json.dumps(by_id), auth), (200, b"UNKNOWN"))
                expect(request(first_port, "/pool/decision", json.dumps(decision_key), auth), (200, b"UNKNOWN"))
            expect(middle("SELECT receipt_id FROM nd_migration_activation;"), previous["receiptId"])
            with _hold_fixture_lock(middle, gate, "park both old scans during successor retirement") as waiting:
                _, closed = boot(middle_uri, b)
                waiting(2)
                expect(accept(closed, b), (503, b"UNKNOWN"))
                next_version = int(ok("copy", dict(plan=next_plan)))
                expect(next_version, 2 + int(audited))
                bindings = dict(plan=next_plan, version=next_version)
                lookup = dict(bindings, scope=scopes[a], receipt=receipt_a)
                expect(call("open", bindings), (409, b"REFUSED"))
                refused_retirement(middle, "retire-plan-only")
                ok("retire", bindings)
                active = ok("open", bindings)
            expect(ok("activation", bindings), active)
            expect(ok("lookup", lookup), b"PENDING")
            expect(charges(third), original_charges)
            if audited:
                history = dict(bindings, scope=scopes[empty], receipt=original)
                expect(ok("decision-key", dict(history, commandId=command["commandId"])), decision)
                expect(ok("decision-key", dict(history, commandId="substituted")), b"NOT_FOUND")
                expect(ok("audit", history), decision)
                decision_key = dict(bindings, scope=scopes[empty], command=command)
                expect(ok("decision", decision_key), decision)
                if active_lease:
                    verify_audit(third, original)
            expect(middle("SELECT balance,applies FROM ledger;"), "0|0")
            target_uri, target = third_uri, third
        with _hold_fixture_lock(target, gate, "check transferred reservations before any claims") as waiting:
            _, new_a = boot(target_uri, a)
            _, new_b = boot(target_uri, b)
            waiting(4)
            pending = dict(envelopes[a], identity=dict(envelopes[a]["identity"], messageId="new", invocationId="new"))
            expect(accept(new_a, a, envelope=pending), (503, b"RESULT_CAPACITY"))
            expect(json.loads(accept(new_b, b)[1])["receiptId"], receipt_b)
            expect(target("SELECT balance,applies FROM ledger;"), "0|0")
        wires = dict(observed.get(timeout=12) for _ in range(2))
        expect(wires[a], first_wire)
        expect(json.loads(wires[b])["receipt"]["receiptId"], receipt_b)
        expect(charges(target), original_charges)
        if active_lease:
            proof_empty = dict(operationId=operations[empty], identity=envelopes[empty]["identity"], receiptId=original)
            proof_a = dict(operationId=operations[a], identity=envelopes[a]["identity"], receiptId=receipt_a)
            expect(proofs, [proof_empty])
            live_a = """
                SELECT attempts FROM nd_async_result_outbox WHERE receipt_id=:'id' AND state='LEASED'
                  AND lease_token IS NOT NULL AND lease_until>clock_timestamp() AND recovery_audit IS NULL;
            """
            expect(third(live_a, id=receipt_a), "2")
            settle_a = dict(receiptId=receipt_a, commandId="third-proof", expectedAttempts=2, reasonCode="LOST_ACK")
            request_a = dict(bindings, scope=scopes[a], command=settle_a)
            key_a = dict(lookup, commandId=settle_a["commandId"])
            busy = (503, b"BUSY")
            conflict = (409, b"ID_CONFLICT")
            expect(call("reconcile", dict(request_a, group="0" * 64)), busy)
            expect(call("reconcile", decision_key), (200, decision))
            expect(call("reconcile", dict(decision_key, command=dict(command, reasonCode="OTHER"))), conflict)
            expect(proofs, [proof_empty])

            # The sender has proven A, but its reply cannot authorize settlement if the
            # second hop's source retirement becomes unavailable during the HTTP exchange.
            with ThreadPoolExecutor(1) as pool:
                pending_proof = pool.submit(call, "reconcile", request_a)
                try:
                    expect(proof_ready.wait(5), True)
                    middle("ALTER TABLE nd_migration_retirement RENAME TO fixture_hidden_retirement;")
                    try:
                        release_proof.set()
                        expect(pending_proof.result(timeout=6), busy)
                    finally:
                        middle("ALTER TABLE fixture_hidden_retirement RENAME TO nd_migration_retirement;")
                finally:
                    release_proof.set()
            expect(proofs, [proof_empty, proof_a])
            expect(third(live_a, id=receipt_a), "2")
            expect(charges(third), original_charges)
            expect(ok("decision-key", key_a), b"NOT_FOUND")
            # Never read the settlement reply. Only independent durable evidence
            # may tell the replacement controller which decision committed.
            with unread_post(port, "/pool/reconcile", json.dumps(request_a), auth):
                saved_a = wait_for(lambda: third("""
                    SELECT recovery_audit FROM nd_async_result_outbox WHERE receipt_id=:'id'
                      AND state='CONFIRMED' AND recovery_audit IS NOT NULL;
                """, id=receipt_a), bool, "routed decision committed before controller death")
                expect(charges(third), [receipt_b])
                kill(controller)
            _, port = next_control()
            audit_a = ok("decision-key", key_a)
            decoded = json.loads(audit_a)
            expect(decoded, json.loads(saved_a))
            expect(decoded["command"], settle_a)
            expect(decoded["operationId"], operations[a])
            expect(decoded["actor"], "fixture-result-operator")
            expect(charges(third), [receipt_b])
            expect(ok("lookup", lookup), b"CONFIRMED")
            expect(ok("decision-key", key_a), audit_a)
            expect(ok("decision", request_a), audit_a)
            expect(ok("reconcile", request_a), audit_a)
            expect(call("reconcile", dict(request_a, command=dict(settle_a, expectedAttempts=1))), conflict)
            expect(proofs, [proof_empty, proof_a, proof_a])
            settled_a = "SELECT to_jsonb(r) FROM nd_async_result_outbox r WHERE receipt_id=:'id';"
            before_ack = third(settled_a, id=receipt_a)
            expect(json.loads(before_ack)["recovery_audit"], decoded)
        allow_ack.set()
        wait_for(lambda: charges(target), lambda value: value == [], "the same two original receipts release both transferred permits")
        if active_lease:
            expect(ack_sent.wait(5), True)
            expect(third(settled_a, id=receipt_a), before_ack)
            expect(ok("decision-key", key_a), audit_a)
            expect(ok("audit", lookup), audit_a)
            expect(proofs, [proof_empty, proof_a, proof_a])
            expect(observed.empty(), True)
            print("DC-31/DC-39 routed RESULT PASS: authority rechecked after proof; restart and late ACK preserve original audit")
        expect(ok("lookup", lookup), b"CONFIRMED")
        expect(accept(new_a, a, "result")[0], 200)
        expect(accept(new_b, b, "result")[0], 200)
        expect(source("SELECT balance,applies FROM ledger;"), source_ledger)
        expect(target("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sender("SELECT count(*) FROM nd_remote_result;"), str(2 + int(audited)))
        if successor:
            expect(charges(middle), original_charges)
            expect(middle("SELECT balance,applies FROM ledger;"), "0|0")
            expect(accept(closed, b), (503, b"UNKNOWN"))
            from result_pool_restore import restore_pool
            archived_uri, archived = restore_pool(stack, middle_uri, middle, original_charges, True,
                                                  successor=True, audited=audited)
            _, offline = boot(archived_uri, b)
            expect(accept(offline, b), (503, b"UNKNOWN"))
            expect(archived("SELECT count(*) FROM nd_migration_retirement;"), "1")
            expect(archived("SELECT balance,applies FROM ledger;"), "0|0")
            if audited:
                _, isolated = boot(archived_uri, empty)
                expect(request(isolated, "/async/delivery-audit", original, auth), (503, b"UNKNOWN"))
                expect(request(isolated, "/async/delivery-decision", json.dumps(command), auth), (503, b"UNKNOWN"))
                # A new accepted operation proves the same worker actually scanned and sent from this scope.
                identity = dict(envelopes[empty]["identity"], messageId="after-move", invocationId="after-move")
                status, operation = request(senders[empty], "/outbox/results/register", json.dumps(dict(
                    key="after-move", retentionUntil=expiry + 600, targets=[dict(identity=identity, acceptUntil=expiry)])), auth)
                expect(status, 200)
                operations[empty] = operation.decode()
                with _hold_fixture_lock(target, gate, "admission after two cutovers") as waiting:
                    _, live = boot(target_uri, empty)
                    waiting(2)
                    expect(request(live, "/async/delivery-audit", original, auth), (200, decision))
                    expect(request(live, "/async/delivery-decision", json.dumps(command), auth), (200, decision))
                    status, body = accept(live, empty, envelope=dict(envelopes[empty], identity=identity))
                    expect(status, 202)
                    fresh = json.loads(body)["receiptId"]
                    assert fresh != original
                    expect(charges(target), [fresh])
                ns, sent = observed.get(timeout=12)
                expect(ns, empty)
                expect(json.loads(sent)["receipt"]["receiptId"], fresh)
                wait_for(lambda: charges(target), lambda value: value == [], "new operation releases its own permit")
                expect(target("SELECT state,attempts FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=original),
                       "CONFIRMED|1")
                expect(target("SELECT balance,applies FROM ledger;"), "14|2")
                expect(sender("SELECT count(*) FROM nd_remote_result;"), "4")
                expect(ok("audit", history), decision)
                expect(observed.empty(), True)
                from result_pool_restore import restore_current_pool
                _, current = restore_current_pool(stack, target_uri, target)
                expect(charges(current), [])
                expect(json.loads(current("SELECT snapshot FROM nd_result_pool_move;"))["chargeIds"], original_charges)
                print("DC-18/DC-39 RESULT pool audit PASS: two moves, original decision, no extra charge or restored authority")
                if active_lease:
                    print("DC-39 leased RESULT cutover PASS: settlement before ACK survives two moves and restore")
            print("DC-41 RESULT successor PASS: three writers, atomic refreeze, activation history and no stale lookup")
        print("DC-18/DC-40 pooled RESULT transfer PASS: original full roster and charges activate together; both original effects execute once")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))
    run(Path(sys.argv[1]).resolve(strict=True), successor=True)
    run(Path(sys.argv[1]).resolve(strict=True), successor=True, audited=True)
    run(Path(sys.argv[1]).resolve(strict=True), successor=True, audited=True, active_lease=True)

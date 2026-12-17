"""DC-13/DC-27 bounded same-database legacy cutover against PostgreSQL and Neton HTTP."""

import argparse
import hashlib
import json
import secrets
import os
import signal
import subprocess
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start, stop
from durable_outbox_copy import wait_for


INSTALL = ROOT / "neton-durable/sql/postgresql/maintenance/legacy_outbox_cutover.sql"
PLAN = "e1230000-0000-4000-8000-000000000001"
MID = "e1230000-0000-4000-8000-000000000002"
IID = "e1230000-0000-4000-8000-000000000003"
EVIDENCE = "dc13 fixture: old receiver stopped; replacement rejects retired sender on original event"


def run(binary):
    with ExitStack() as stack:
        source, sql = stack.enter_context(database("outbox"))
        receiver_uri, receiver_sql = stack.enter_context(database("receiver"))
        role = "dc13_legacy_" + uuid.uuid4().hex
        sql('CREATE ROLE :"role" NOLOGIN;', role=role)

        def drop_role():
            sql('DROP OWNED BY :"role"; DROP ROLE :"role";', role=role)

        stack.callback(drop_role)

        def rejects(statement, reason, **values):
            args = ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose", "-d", source]
            for key, value in values.items():
                args.extend(["-v", f"{key}={value}"])
            result = subprocess.run(args, input=statement, capture_output=True, text=True, timeout=10)
            assert result.returncode and reason in result.stderr, result.stderr

        def interrupt_before_commit(operation, **values):
            args = ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-d", source]
            for key, value in values.items():
                args.extend(["-v", f"{key}={value}"])
            with ThreadPoolExecutor(1) as reader, subprocess.Popen(
                    args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as client:
                try:
                    # The result proves the function finished. Keep stdin open so COMMIT is never sent.
                    client.stdin.write(f"BEGIN; SELECT pg_backend_pid(),{operation};\n")
                    client.stdin.flush()
                    pid, result = reader.submit(client.stdout.readline).result(timeout=10).strip().split("|")
                    rejects(f"SELECT {operation};", "55P03", **values)
                    expect(client.poll(), None)
                finally:
                    client.kill()
                    client.wait(timeout=5)
                expect(client.returncode, 1 if os.name == "nt" else -signal.SIGKILL)
            wait_for(lambda: sql("SELECT count(*) FROM pg_stat_activity WHERE pid=:'pid';", pid=pid),
                     lambda count: count == "0", "interrupted cutover backend disconnected")
            return result

        sql("DELETE FROM nd_outbox_writer;")
        sql(INSTALL.read_text())
        sql("""
            INSERT INTO nd_legacy_outbox.plan(id,resource,epoch,legacy_role,namespace,tenant,listener,
                destination,target,event_type,schema_version,subscription_version)
            VALUES (:'p','outbox-fixture',1,:'role','dc03','local','orders','notifications','ledger','order-created',1,1);
            INSERT INTO nd_outbox_writer(resource_id,generation,writable) VALUES ('outbox-fixture',1,false);
            GRANT USAGE ON SCHEMA nd_legacy_outbox TO :"role";
            GRANT SELECT, INSERT, UPDATE, DELETE ON nd_legacy_outbox.source_event TO :"role";
            SET ROLE :"role";
            INSERT INTO nd_legacy_outbox.source_event(old_id,listener,tenant,state,attempts,event_type,schema_version,
                message_id,invocation_id,submission_key,payload,ready_at,accept_until,execute_until,retention_until,
                dedupe_until,legacy_receipt) VALUES
              ('invoice/49','orders','local','READY',0,'order-created',1,:'mid',:'iid','old-credit-49','7',
                extract(epoch FROM now())::bigint-60,extract(epoch FROM now())::bigint+600,
                extract(epoch FROM now())::bigint+600,extract(epoch FROM now())::bigint+3600,
                extract(epoch FROM now())::bigint+3600,null),
              ('invoice/50','orders','local','UNKNOWN',3,null,null,null,null,'old-unknown','9',null,null,null,null,null,null),
              ('invoice/51','orders',null,'READY',0,'order-created',1,null,null,'unmapped','11',null,null,null,null,null,null),
              ('invoice/52','orders','local','DELIVERED',1,null,null,null,null,'old-terminal','13',null,null,null,null,null,'receipt-v1');
        """, p=PLAN, role=role, mid=MID, iid=IID)

        accept, execute = map(int, sql("""
            SELECT accept_until,execute_until FROM nd_legacy_outbox.source_event WHERE message_id=:'mid';
        """, mid=MID).split("|"))
        canonical = ["neton-outbox-event-v1", "EVENT", "NONE", "dc03", "local", "orders", "ledger",
                     IID, "notifications", 1, "order-created", 1, "7", accept, execute]
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId=MID, invocationId=IID,
                        requestDigest=hashlib.sha256(json.dumps(canonical, separators=(",", ":")).encode()).hexdigest())
        event = json.dumps(dict(identity=identity, destination="notifications", subscriptionVersion=1,
                                operationType="order-created", schemaVersion=1, payload="7",
                                acceptUntil=accept, executeUntil=execute))
        retired = secrets.token_hex(32)
        old, old_port = start(stack, binary, "receiver", receiver_uri, retired)
        expect(request(old_port, "/outbox/lookup", event, retired), (404, b"UNKNOWN"))
        stop(old)
        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, token)
        expect(request(receiver, "/outbox/receive", event, retired), (401, b"unauthorized"))
        expect(request(receiver, "/outbox/lookup", event, token), (404, b"UNKNOWN"))
        _, stale = start(stack, binary, "outbox", source, token, receiver, outbox_drain=True,
                         outbox_binding=("outbox-fixture", 1))
        poll = lambda port: request(port, "/outbox/await-poll", "", token)
        expect(poll(stale), (200, b"POLLED"))
        expect(receiver_sql("SELECT applies FROM ledger;"), "0")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "0")
        rejects("UPDATE nd_outbox_writer SET writable=true;", "target is not activated")
        rejects("SELECT nd_legacy_outbox.freeze(:'p',' ');", "drain evidence required", p=PLAN)

        # Independent old worker holds its business transaction open. The control
        # operation refuses to wait; rollback leaves the original writer enabled.
        locker = subprocess.Popen(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", f"role={role}", "-d", source],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        try:
            locker.stdin.write('BEGIN; SET ROLE :"role"; UPDATE nd_legacy_outbox.source_event SET state=state; SELECT 1;\n')
            locker.stdin.flush()
            expect(locker.stdout.readline().strip(), "1")
            rejects("SELECT nd_legacy_outbox.freeze(:'p',:'e');", "55P03", p=PLAN, e=EVIDENCE)
        finally:
            locker.communicate("ROLLBACK;\n", timeout=10)
        expect(locker.returncode, 0)
        expect(sql("SELECT phase FROM nd_legacy_outbox.plan;"), "COEXIST")

        rejects("""
            BEGIN;
            INSERT INTO nd_legacy_outbox.source_event(old_id,listener,state,attempts)
            SELECT 'over-limit-' || n,'orders','UNKNOWN',1 FROM generate_series(1,125) n;
            SELECT nd_legacy_outbox.freeze(:'p',:'e');
            SELECT nd_legacy_outbox.copy_batch(:'p');
        """, "legacy batch exceeds 128 rows", p=PLAN, e=EVIDENCE)
        expect(sql("SELECT phase FROM nd_legacy_outbox.plan;"), "COEXIST")
        expect(sql("SELECT count(*) FROM nd_legacy_outbox.entry;"), "0")

        sql("GRANT UPDATE (state) ON nd_legacy_outbox.source_event TO PUBLIC;")
        rejects("SELECT nd_legacy_outbox.freeze(:'p',:'e');", "retains a write path", p=PLAN, e=EVIDENCE)
        sql('SET ROLE :"role"; UPDATE nd_legacy_outbox.source_event SET state=state;', role=role)
        sql("REVOKE UPDATE (state) ON nd_legacy_outbox.source_event FROM PUBLIC;")
        # A connection established before freeze can retain a prepared write plan.
        # Exercise that plan once before revocation, then reuse the same session.
        with ThreadPoolExecutor(1) as reader, subprocess.Popen(
            ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose",
             "-v", f"role={role}", "-d", source], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, text=True,
        ) as stale:
            try:
                stale.stdin.write("""
                    SET ROLE :"role";
                    PREPARE old_write AS UPDATE nd_legacy_outbox.source_event SET state=state WHERE false;
                    EXECUTE old_write;
                    SELECT 'ready';
                """.strip() + "\n")
                stale.stdin.flush()
                expect(reader.submit(stale.stdout.readline).result(timeout=10).strip(), "ready")
                sql("SELECT nd_legacy_outbox.freeze(:'p',:'e');", p=PLAN, e=EVIDENCE)
                _, error = stale.communicate("EXECUTE old_write;\n", timeout=10)
                expect(stale.returncode, 3)
                expect("42501" in error, True)
            finally:
                if stale.poll() is None:
                    stale.kill()
        print("DC-13/DC-27 prepared writer PASS: the pre-freeze PostgreSQL session lost its cached write path")
        rejects('SET ROLE :"role"; UPDATE nd_legacy_outbox.source_event SET state=state;', "42501", role=role)
        rejects("UPDATE nd_legacy_outbox.source_event SET state=state;", "legacy Outbox is not writable")
        rejects("SELECT nd_legacy_outbox.freeze(:'p','other evidence');", "drain evidence changed", p=PLAN)

        interrupted_digest = interrupt_before_commit("nd_legacy_outbox.copy_batch(:'p')", p=PLAN)
        expect(sql("SELECT phase,manifest IS NULL FROM nd_legacy_outbox.plan;"), "FROZEN|t")
        expect(sql("SELECT count(*) FROM nd_legacy_outbox.entry;"), "0")
        rejects('SET ROLE :"role"; UPDATE nd_legacy_outbox.source_event SET state=state;', "42501", role=role)
        digest = sql("SELECT nd_legacy_outbox.copy_batch(:'p');", p=PLAN)
        expect(digest, interrupted_digest)
        expect(sql("SELECT nd_legacy_outbox.copy_batch(:'p');", p=PLAN), digest)
        expect(sql("""
            SELECT old_id, snapshot->>'state', snapshot->>'attempts', coalesce(quarantine,'-'),
                coalesce(snapshot->>'legacy_receipt','-')
            FROM nd_legacy_outbox.entry ORDER BY old_id;
        """), "invoice/49|READY|0|-|-\ninvoice/50|UNKNOWN|3|REQUIRES_RECONCILIATION|-\n"
               "invoice/51|READY|0|UNMAPPED_IDENTITY_OR_SCHEMA|-\ninvoice/52|DELIVERED|1|REQUIRES_RECONCILIATION|receipt-v1")
        rejects("SELECT nd_legacy_outbox.verify(:'p','bad');", "manifest mismatch", p=PLAN)
        rejects("""
            UPDATE nd_legacy_outbox.entry SET snapshot=jsonb_set(snapshot,'{payload}','"wrong"') WHERE old_id='invoice/49';
        """, "migration history is immutable")
        sql("SELECT nd_legacy_outbox.verify(:'p',:'d');", p=PLAN, d=digest)

        # Workers bound to the next generation may start early but cannot claim.
        early, candidate = start(stack, binary, "outbox", source, token, receiver, outbox_drain=True,
                                 outbox_binding=("outbox-fixture", 2))
        expect(poll(candidate), (200, b"POLLED"))
        sql("BEGIN; SELECT nd_legacy_outbox.activate(:'p',:'d'); ROLLBACK;", p=PLAN, d=digest)
        expect(sql("SELECT phase,activation_receipt IS NULL FROM nd_legacy_outbox.plan;"), "VERIFIED|t")
        expect(sql("SELECT generation,writable FROM nd_outbox_writer;"), "1|f")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "0")
        expect(receiver_sql("SELECT applies FROM ledger;"), "0")

        interrupted_receipt = interrupt_before_commit("nd_legacy_outbox.activate(:'p',:'d')", p=PLAN, d=digest)
        expect(sql("SELECT phase,manifest,activation_receipt IS NULL FROM nd_legacy_outbox.plan;"),
               f"VERIFIED|{digest}|t")
        expect(sql("SELECT generation,writable FROM nd_outbox_writer;"), "1|f")
        expect(sql("SELECT (SELECT count(*) FROM nd_submission),count(*) FROM nd_outbox;"), "0|0")
        expect(receiver_sql("SELECT applies FROM ledger;"), "0")
        rejects('SET ROLE :"role"; DELETE FROM nd_legacy_outbox.source_event;', "42501", role=role)
        early.kill()
        early.wait(timeout=5)

        def publisher(proof, generation=2, plan=PLAN):
            with patch.dict(os.environ, DC03_LEGACY_PLAN=plan, DC03_LEGACY_MANIFEST=digest,
                            DC03_LEGACY_RECEIPT=proof):
                return start(stack, binary, "outbox", source, token, outbox_binding=("outbox-fixture", generation))

        def publish(port, event_id, payload="7", route="legacy"):
            return request(port, "/outbox/" + route, json.dumps(dict(key=event_id, payload=payload,
                           deadline=accept, retentionDeadline=retention)), token)

        writer = dict(resourceId="outbox-fixture", generation=2)

        def observe(port, route, event_id="invoice/49", **options):
            # No submission key, generated UUID, payload or deadline is available to the reader.
            return request(port, "/outbox/legacy-" + route, json.dumps(dict(key=event_id, **options)), token)

        def decoded(response):
            code, body = response
            expect(code, 200)
            data = json.loads(body)
            kind = data.pop("type").rsplit(".", 1)[-1].replace("_", "").lower()
            if "view" in data:
                data["view"].setdefault("receiptId", None)
            return kind, data

        def found(operation, message, handoff=None):
            return "found", dict(view=dict(operationId=operation, messageId=message, targetId="ledger",
                deliveryState="READY" if handoff is None else "HANDED_OFF", receiptId=handoff,
                attempts=0 if handoff is None else 1, writer=writer))

        def unknown(port, event_id="invoice/49"):
            expect(observe(port, "lookup", event_id), (200, b"UNKNOWN"))
            for route in ("status", "await"):
                expect(decoded(observe(port, route, event_id)), ("unknown", {}))

        # Keep the process with the uncommitted receipt alive across the real takeover.
        retention = int(sql("SELECT retention_until FROM nd_legacy_outbox.source_event WHERE message_id=:'mid';", mid=MID))
        _, interrupted = publisher(interrupted_receipt)
        unknown(interrupted)
        expect(publish(interrupted, "invoice/49", route="legacy-find"), (200, b"UNKNOWN"))
        expect(publish(interrupted, "invoice/53"), (503, b"UNKNOWN"))
        expect(publish(interrupted, "invoice/53", route="legacy-store"), (503, b"UNKNOWN"))
        expect(sql("SELECT (SELECT count(*) FROM nd_submission),count(*) FROM nd_outbox;"), "0|0")

        sql("""
            CREATE FUNCTION damage_import() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_WHEN='BEFORE' THEN RETURN NULL; END IF;
                UPDATE public.nd_outbox SET payload='wrong' WHERE operation_id=NEW.operation_id;
                RETURN NEW;
            END $$;
        """)
        for mode, timing in (("TRIGGER damage BEFORE", ""), ("CONSTRAINT TRIGGER damage AFTER",
                                                              "DEFERRABLE INITIALLY DEFERRED")):
            sql(f"CREATE {mode} INSERT ON nd_outbox {timing} FOR EACH ROW EXECUTE FUNCTION damage_import();")
            rejects("SELECT nd_legacy_outbox.activate(:'p',:'d');", "legacy activation evidence mismatch", p=PLAN, d=digest)
            expect(sql("SELECT phase,activation_receipt IS NULL FROM nd_legacy_outbox.plan;"), "VERIFIED|t")
            expect(sql("SELECT generation,writable FROM nd_outbox_writer;"), "1|f")
            expect(sql("SELECT (SELECT count(*) FROM nd_submission),count(*) FROM nd_outbox;"), "0|0")
            sql("DROP TRIGGER damage ON nd_outbox;")

        sql("""
            CREATE SEQUENCE import_conflict_seen;
            CREATE FUNCTION conflict_import() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_ARGV[0]='plan' THEN
                    INSERT INTO public.nd_result_plan(operation_id,namespace,tenant,caller_scope,invocation_id)
                    VALUES (NEW.operation_id,NEW.namespace,NEW.tenant,NEW.caller_scope,NEW.operation_id::text);
                ELSE
                    UPDATE public.nd_outbox SET fanout_invocation_id=NEW.operation_id
                    WHERE operation_id=NEW.operation_id;
                END IF;
                IF FOUND THEN PERFORM nextval('public.import_conflict_seen'); END IF;
                RETURN NULL;
            END $$;
        """)
        for attempt, (fault, timing, reason) in enumerate((
            ("plan", "", "legacy event also owns a sender plan"),
            ("fanout", "DEFERRABLE INITIALLY DEFERRED", "legacy activation evidence mismatch"),
        ), start=1):
            sql(f"""
                CREATE CONSTRAINT TRIGGER conflict_import AFTER INSERT ON nd_outbox {timing}
                    FOR EACH ROW EXECUTE FUNCTION conflict_import(:'fault');
            """, fault=fault)
            rejects("SELECT nd_legacy_outbox.activate(:'p',:'d');", reason, p=PLAN, d=digest)
            expect(sql("SELECT last_value,is_called FROM import_conflict_seen;"), f"{attempt}|t")
            expect(sql("SELECT phase,manifest,activation_receipt IS NULL FROM nd_legacy_outbox.plan;"),
                   f"VERIFIED|{digest}|t")
            expect(sql("SELECT generation,writable FROM nd_outbox_writer;"), "1|f")
            expect(sql("""
                SELECT (SELECT count(*) FROM nd_submission),(SELECT count(*) FROM nd_outbox),
                       (SELECT count(*) FROM nd_result_plan);
            """), "0|0|0")
            expect(receiver_sql("SELECT applies FROM ledger;"), "0")
            sql("DROP TRIGGER conflict_import ON nd_outbox;")
        receipt = sql("SELECT nd_legacy_outbox.activate(:'p',:'d');", p=PLAN, d=digest)
        expect(receipt != interrupted_receipt, True)
        rejects("UPDATE nd_legacy_outbox.plan SET phase='VERIFIED',activation_receipt=NULL;", "history is immutable")
        rejects("INSERT INTO nd_legacy_outbox.entry SELECT plan_id,'extra',listener,snapshot,NULL "
                "FROM nd_legacy_outbox.entry LIMIT 1;", "history is immutable")
        rejects("TRUNCATE nd_legacy_outbox.plan CASCADE;", "history is immutable")
        expect(sql("SELECT nd_legacy_outbox.activate(:'p',:'d');", p=PLAN, d=digest), receipt)
        rejects("SELECT nd_legacy_outbox.activate(:'p','bad');", "verify the legacy Outbox first", p=PLAN)
        expect(sql("SELECT generation,writable FROM nd_outbox_writer;"), "2|t")
        rejects('SET ROLE :"role"; DELETE FROM nd_legacy_outbox.source_event;', "42501", role=role)

        # Give a revived stale worker an uncontested poll of the committed, ready row.
        _, revived = start(stack, binary, "outbox", source, token, receiver, outbox_drain=True,
                           outbox_binding=("outbox-fixture", 1))
        expect(poll(revived), (200, b"POLLED"))
        expect(sql("SELECT message_id,operation_id,attempts FROM nd_outbox;"), f"{MID}|{IID}|0")
        expect(receiver_sql("SELECT applies FROM ledger;"), "0")
        proc, live = publisher(receipt)
        expect(observe(live, "lookup"), (200, IID.encode()))
        expect(observe(live, "lookup", "missing"), (200, b"NOT_FOUND"))
        for limit in (0, 1):
            expect(observe(live, "lookup", grantLimit=limit), (403, b"FORBIDDEN"))
        for route in ("status", "await"):
            expect(decoded(observe(live, route, grantLimit=2)), found(IID, MID))
            expect(decoded(observe(live, route, "missing")), ("notfound", dict(writer=writer)))
            for limit in (0, 1):
                expect(decoded(observe(live, route, grantLimit=limit)), ("forbidden", {}))

        # The dispatcher skips the locked row while both readers observe READY.
        # Keep process startup outside the per-read authorization timeout.
        with ThreadPoolExecutor(2) as readers:
            with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM nd_outbox FOR UPDATE;", "legacy handoff"):
                _, candidate = start(stack, binary, "outbox", source, token, receiver, outbox_drain=True,
                                     outbox_binding=("outbox-fixture", 2))
                waits = {name: readers.submit(observe, live, "await", waitMillis=8000, checkpoint=name)
                         for name in ("handoff", "revoked")}
                try:
                    for name in waits:
                        expect(request(live, "/outbox/status-checkpoint/" + name, "", token), (200, b"REACHED"))
                    expect(sql("SELECT delivery_state,attempts FROM nd_outbox;"), "READY|0")
                finally:
                    for name in waits:
                        expect(request(live, "/outbox/status-resume/" + name, "", token), (200, b"RESUMED"))
                expect(decoded(waits["revoked"].result(timeout=9)), ("forbidden", {}))
            status, raw = request(candidate, "/outbox/await-relay", "", token)
            expect(status, 200)
            delivery_receipt = raw.decode()
            handed_off = found(IID, MID, delivery_receipt)
            expect(decoded(waits["handoff"].result(timeout=9)), handed_off)
        expect(decoded(observe(live, "status")), handed_off)
        expect(decoded(request(live, "/outbox/await-result", json.dumps(dict(operationId=IID)), token)),
               ("resultnotrequested", {}))
        expect(sql("SELECT message_id,operation_id,delivery_state,attempts,receipt_id FROM nd_outbox;"),
               f"{MID}|{IID}|HANDED_OFF|1|{delivery_receipt}")
        expect(receiver_sql("SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'mid';", mid=MID), delivery_receipt)
        expect(request(receiver, "/outbox/receive", event, retired), (401, b"unauthorized"))
        status, observed = request(receiver, "/outbox/lookup", event, token)
        expect(status, 200)
        expect(json.loads(observed)["identity"], identity)
        expect(json.loads(observed)["receiptId"], delivery_receipt)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
        deadline, imported_retention = map(int, sql("""
            SELECT o.accept_until,s.retention_until FROM nd_outbox o JOIN nd_submission s USING (operation_id);
        """).split("|"))
        expect((deadline, imported_retention), (accept, retention))
        expect(request(candidate, "/outbox/submit", json.dumps({"key": "old-credit-49", "payload": "7",
                       "deadline": deadline, "retentionDeadline": retention}), token), (200, IID.encode()))
        expect(sql("SELECT count(*) FROM nd_outbox;"), "1")
        expect(sql("SELECT count(*) FROM nd_legacy_outbox.source_event;"), "4")

        for port in (interrupted, publisher(interrupted_receipt)[1], publisher(receipt, generation=1)[1],
                     publisher(receipt, plan="e1230000-0000-4000-8000-000000000099")[1]):
            unknown(port)
            unknown(port, "missing")
            expect(publish(port, "invoice/49", route="legacy-find"), (200, b"UNKNOWN"))
            expect(publish(port, "invoice/53"), (503, b"UNKNOWN"))
        expect(publish(live, "invoice/49"), (200, IID.encode()))
        expect(publish(live, "invoice/49", route="legacy-find"), (200, IID.encode()))
        expect(publish(live, "invoice/49", "8"), (409, b"CONFLICT"))

        # A late incompatible writer preserves both UUIDs and even recomputes a matching digest.
        def submission_digest(payload):
            fields = ["neton-outbox-v1", "EVENT", "NONE", "notifications", "ledger", 1, "order-created", 1,
                      payload, accept, execute, retention]
            return "v1:sha256:" + hashlib.sha256(json.dumps(fields, separators=(",", ":")).encode()).hexdigest()

        def rewrite_import(payload, request_digest, target="ledger"):
            expect(sql("""
                BEGIN;
                UPDATE nd_submission SET request_digest=:'digest' WHERE operation_id=:'iid' RETURNING submission_key;
                UPDATE nd_outbox SET payload=:'payload',target_id=:'target' WHERE operation_id=:'iid' RETURNING message_id;
                COMMIT;
            """, iid=IID, digest=request_digest, payload=payload, target=target), f"old-credit-49\n{MID}")

        original = submission_digest("7")
        expect(sql("SELECT request_digest FROM nd_submission;"), original)
        changed = submission_digest("8")
        for payload, saved_digest, target, retry in (("7", original, "other-ledger", "7"),
                                                      ("7", changed, "ledger", "8"),
                                                      ("8", changed, "ledger", "8")):
            rewrite_import(payload, saved_digest, target)
            try:
                unknown(live)
                expect(publish(live, "invoice/49", route="legacy-find"), (200, b"UNKNOWN"))
                expect(publish(live, "invoice/49", retry), (503, b"UNKNOWN"))
                expect(sql("SELECT operation_id,attempts,delivery_state,receipt_id FROM nd_outbox;"),
                       f"{IID}|1|HANDED_OFF|{delivery_receipt}")
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
            finally:
                rewrite_import("7", original)
            expect(decoded(observe(live, "status")), handed_off)
            expect(publish(live, "invoice/49", route="legacy-find"), (200, IID.encode()))
            expect(publish(live, "invoice/49"), (200, IID.encode()))
        print("DC-27 bridge PASS: interrupted publisher fenced across activation; substituted import refused")
        for old in ("invoice/50", "invoice/51", "invoice/52"):
            unknown(live, old)
            expect(publish(live, old, route="legacy-find"), (200, b"UNKNOWN"))
            expect(publish(live, old), (503, b"UNKNOWN"))
        expect(publish(live, "invoice/53", route="legacy-rollback"), (409, b"ROLLED_BACK"))
        expect(publish(live, "invoice/49", route="legacy-store"), (200, b"APPENDED"))
        expect(publish(live, "invoice/49", "8", "legacy-store"), (409, b"CONFLICT"))
        expect(publish(live, "invoice/53", route="legacy-store-other"), (409, b"CONFLICT"))
        expect(publish(live, "invoice/53", route="legacy-store-caught"), (409, b"ROLLED_BACK"))
        expect(publish(live, "invoice/53", route="legacy-store-rollback"), (409, b"ROLLED_BACK"))
        expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
        expect(publish(live, "invoice/53", route="legacy-find"), (200, b"NOT_FOUND"))
        _, peer = publisher(receipt)
        with ThreadPoolExecutor(2) as pool:
            first, second = pool.map(lambda p: publish(p, "invoice/53"), (live, peer))
        expect(first[0], 200)
        expect(second, first)
        stop(proc)
        _, restarted = publisher(receipt)
        expect(publish(restarted, "invoice/49", route="legacy-find"), (200, IID.encode()))
        expect(publish(restarted, "invoice/53", route="legacy-find"), first)
        expect(publish(restarted, "invoice/53", "9"), (409, b"CONFLICT"))
        expect(publish(restarted, "invoice/53"), first)
        wait_for(lambda: receiver_sql("SELECT balance,applies FROM ledger;"), lambda x: x == "14|2",
                 "one additional bridge effect")
        fresh_id = first[1].decode()
        fresh_row = """SELECT message_id,delivery_state,attempts,receipt_id FROM nd_outbox
                       WHERE operation_id=:'id';"""
        saved = wait_for(lambda: sql(fresh_row, id=fresh_id), lambda row: "|HANDED_OFF|1|" in row,
                         "fresh publisher handoff settled once")
        message, _, _, ack = saved.split("|")
        expect(receiver_sql("SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'mid';", mid=message), ack)
        expect(observe(restarted, "lookup", "invoice/53"), first)
        expect(decoded(observe(restarted, "status")), handed_off)
        for route in ("status", "await"):
            expect(decoded(observe(restarted, route, "invoice/53")), found(fresh_id, message, ack))

        def check_handoffs():
            for event_id, operation, expected in (("invoice/49", IID, handed_off),
                                                   ("invoice/53", fresh_id, found(fresh_id, message, ack))):
                expect(observe(restarted, "lookup", event_id), (200, operation.encode()))
                for route in ("status", "await"):
                    expect(decoded(observe(restarted, route, event_id)), expected)

        # Legacy EVENT-only installations need not have V030.
        sql("ALTER TABLE nd_result_plan RENAME TO hidden_result_plan;")
        try:
            check_handoffs()
        finally:
            sql("ALTER TABLE hidden_result_plan RENAME TO nd_result_plan;")

        # Exercise the imported and freshly registered keys independently.
        for event_id, operation in (("invoice/49", IID), ("invoice/53", fresh_id)):
            expect(sql("""
                INSERT INTO nd_result_plan(operation_id,namespace,tenant,caller_scope,invocation_id)
                SELECT operation_id,namespace,tenant,caller_scope,operation_id::text
                FROM nd_outbox WHERE operation_id=:'id' AND kind='EVENT' RETURNING operation_id;
            """, id=operation), operation)
            try:
                unknown(restarted, event_id)
            finally:
                expect(sql("DELETE FROM nd_result_plan WHERE operation_id=:'id' RETURNING operation_id;",
                           id=operation), operation)
            check_handoffs()

        sql("UPDATE nd_outbox SET payload='changed' WHERE operation_id=:'id';", id=fresh_id)
        try:
            unknown(restarted, "invoice/53")
        finally:
            sql("UPDATE nd_outbox SET payload='7' WHERE operation_id=:'id';", id=fresh_id)
        expect(decoded(observe(restarted, "status", "invoice/53")), found(fresh_id, message, ack))
        expect(sql(fresh_row, id=fresh_id), saved)
        expect(sql(fresh_row, id=IID), f"{MID}|HANDED_OFF|1|{delivery_receipt}")
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "14|2")
        print("DC-29/DC-35 legacy reads PASS: original IDs, fenced waits, handoff only and no replay after restart")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "2")
        expect(sql("SELECT count(*) FROM nd_legacy_outbox.source_event;"), "4")
        expect(sql("SELECT count(*) FROM nd_submission WHERE submission_key LIKE 'event-v1:%';"), "1")
        expect(publish(restarted, "invoice/54", route="legacy-store"), (200, b"APPENDED"))
        appended = publish(restarted, "invoice/54", route="legacy-find")
        expect(appended[0], 200)
        if appended[1] in (first[1], IID.encode()) or str(uuid.UUID(appended[1].decode())).encode() != appended[1]:
            raise AssertionError(appended)
        _, replacement = publisher(receipt)
        expect(publish(replacement, "invoice/54", route="legacy-store"), (200, b"APPENDED"))
        expect(publish(replacement, "invoice/54"), appended)
        wait_for(lambda: receiver_sql("SELECT balance,applies FROM ledger;"), lambda x: x == "21|3",
                 "one new DomainEventStore effect")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "3")
        print("DC-13 publisher store PASS: rollback, retired claims, stable ID and one Durable effect")
        sql("CREATE TABLE fixture_retained_event(event_id text PRIMARY KEY, payload text NOT NULL);")
        expect(publish(restarted, "invoice/55", route="legacy-bus-duplicate"), (400, b"INVALID"))
        expect(publish(restarted, "invoice/55", route="legacy-bus-caught"), (409, b"ROLLED_BACK"))
        expect(publish(interrupted, "invoice/55", route="legacy-bus-reverse"), (503, b"UNKNOWN"))
        expect(publish(restarted, "invoice/49", "9", "legacy-bus-reverse"), (409, b"CONFLICT"))
        expect(sql("SELECT count(*) FROM fixture_retained_event;"), "0")
        expect(sql("SELECT count(*) FROM outbox_fixture_business;"), "0")
        expect(publish(restarted, "invoice/55", route="legacy-find"), (200, b"NOT_FOUND"))
        expect(sql("SELECT count(*) FROM nd_outbox;"), "3")
        expect(publish(restarted, "invoice/55", route="legacy-bus"), (200, b"PUBLISHED"))
        original = publish(restarted, "invoice/55", route="legacy-find")
        expect(original[0], 200)
        uuid.UUID(original[1].decode())
        _, again = publisher(receipt)
        expect(publish(again, "invoice/55", route="legacy-bus-reverse"), (200, b"PUBLISHED"))
        expect(publish(again, "invoice/55"), original)
        wait_for(lambda: receiver_sql("SELECT balance,applies FROM ledger;"), lambda x: x == "28|4",
                 "exactly one effect from the sealed DomainEventBus")
        expect(sql("SELECT event_id,payload FROM fixture_retained_event;"), "invoice/55|7")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "4")
        expect(sql("SELECT count(*) FROM nd_legacy_outbox.source_event;"), "4")
        print("DC-13/54 sealed bus PASS: both append orders roll back; restart retains one effect per listener")
        print("DC-13 bridge PASS: original and quarantined identities preserved; rollback, restart, one new effect")
    print("DC-13 PASS: DC-27 copy/activation interruption, same-plan recovery, stale worker fenced, one HTTP effect")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

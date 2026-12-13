"""DC-18: two Neton Inbox scopes share one PostgreSQL outstanding RESULT permit."""

import argparse
import hashlib
import json
import os
import secrets
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start
from durable_outbox_copy import wait_for
from saga_forward_cutover import kill


def scope_quota_boundary(binary, auth, schema, move):
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("receiver"))
        target_uri, target = stack.enter_context(database("receiver"))
        for sql in (source, target):
            for file in schema + ("V059__async_result_pool_transfer.sql", "V075__result_pool_checked_release.sql"):
                sql((ROOT / "neton-durable/sql/postgresql" / file).read_text())
        with patch.dict(os.environ, DC03_RESULT_POOL_TARGET_DB=target_uri):
            _, port = start(stack, binary, "control", source_uri, auth)
        source("""
            INSERT INTO nd_async_result_pool VALUES ('outcomes',257);
            INSERT INTO nd_async_result_pool_member VALUES
                ('dc03','local','orders','ledger','outcomes'),('dc03-alt','local','orders','ledger','outcomes');
            INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,
                    accept_until,payload,result_operation_id,result_send_until)
            SELECT 'dc03','local','orders','ledger','quota-'||n,'invoke-'||n,repeat('a',64),
                   4102444800,'7',gen_random_uuid(),4102444900 FROM generate_series(1,257) n;
        """)
        expect(source("SELECT count(*) FROM nd_async_result_pool_charge;"), "257")
        body = json.dumps(dict(move, outstandingLimit=257, offerId=str(uuid.uuid4())))
        expect(request(port, "/pool/reserve", body, auth)[0], 200)
        expect(request(port, "/pool/freeze", body, auth), (409, b"REFUSED"))
        expect(source("SELECT count(*) FROM nd_inbox_cutover;"), "0")
        expect(source("SELECT count(*) FROM nd_result_pool_move;"), "0")
        # Keep the same aggregate charge set but put the 257th receipt in the other scope.
        source("""
            ALTER TABLE nd_async_inbox DISABLE TRIGGER nd_keep_async_inbox_pool_binding;
            UPDATE nd_async_inbox SET namespace='dc03-alt' WHERE message_id='quota-257';
            ALTER TABLE nd_async_inbox ENABLE TRIGGER nd_keep_async_inbox_pool_binding;
        """)
        code, plan = request(port, "/pool/freeze", body, auth)
        expect(code, 200)
        expect(len(json.loads(plan)["snapshot"]["chargeIds"]), 257)
        print("DC-18 PASS: 257 in one scope refused; 256 + 1 with identical pool charges freezes")


def migrate_full_pool(stack, binary, source_uri, source, auth, receipt, alias, schema, probe):
    target_uri, target = stack.enter_context(database("receiver"))
    target("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
    migrations = ROOT / "neton-durable/sql/postgresql"
    for file in schema:
        target((migrations / file).read_text())
    for sql in (source, target):
        for file in ("V059__async_result_pool_transfer.sql", "V075__result_pool_checked_release.sql"):
            sql((migrations / file).read_text())
    with patch.dict(os.environ, DC03_RESULT_POOL_TARGET_DB=target_uri):
        _, port = start(stack, binary, "control", source_uri, auth)

    def call(op, data, status=200):
        code, body = request(port, f"/pool/{op}", json.dumps(data), auth)
        expect(code, status)
        if status == 409:
            expect(body, b"REFUSED")
        return body

    scopes = [dict(namespace=ns, tenant="local", source="orders", target="ledger")
              for ns in ("dc03", "dc03-alt")]
    move = dict(poolId="outcomes", outstandingLimit=1, scopes=scopes, offerId=str(uuid.uuid4()),
                migration="full-pool", sourceResource="result-pool-source", sourceEpoch=1,
                targetResource="result-pool-target", targetEpoch=2,
                targetIncarnation="8ccaab66-2096-4d8b-9e70-e4116257b588")
    scope_quota_boundary(binary, auth, schema, move)
    call("reserve", move)
    source("ALTER TABLE nd_async_result_pool_charge DISABLE TRIGGER nd_guard_async_result_pool_charge;")
    call("freeze", move, 409)
    expect(source("SELECT count(*) FROM nd_result_pool_move;"), "0")
    source("ALTER TABLE nd_async_result_pool_charge ENABLE TRIGGER nd_guard_async_result_pool_charge;")
    plan = json.loads(call("freeze", move))
    expect(plan["snapshot"]["chargeIds"], [receipt])
    args = dict(plan=plan, version=int(call("copy", dict(plan=plan))))

    def refuse_retirement(status=409):
        body = call("retire", args, status)
        if status == 503:
            expect(body, b"BUSY")
        expect(source("SELECT phase FROM nd_migration_control;"), "FROZEN")
        expect(source("SELECT count(*) FROM nd_migration_retirement;"), "0")
        expect(source("SELECT receipt_id FROM nd_async_result_pool_charge;"), receipt)

    with _hold_fixture_lock(target, """
        SELECT pg_backend_pid() FROM pg_advisory_xact_lock(
          hashtextextended(jsonb_build_array('neton-result-pool-v1','outcomes')::text,0));
    """.strip(), "target pool contention must not strand the source"):
        refuse_retirement(503)
    target("ALTER TABLE nd_async_result_outbox DISABLE TRIGGER nd_release_confirmed_async_result_pool_charge;")
    refuse_retirement()
    target("ALTER TABLE nd_async_result_outbox ENABLE TRIGGER nd_release_confirmed_async_result_pool_charge;")
    # Same trigger name, function, event mask and WHEN; a state-only ACK cannot fire it.
    target("""
        ALTER TRIGGER nd_release_confirmed_async_result_pool_charge ON nd_async_result_outbox RENAME TO saved_release;
        CREATE TRIGGER nd_release_confirmed_async_result_pool_charge AFTER UPDATE OF wire ON nd_async_result_outbox
            FOR EACH ROW WHEN (OLD.state<>'CONFIRMED' AND NEW.state='CONFIRMED')
            EXECUTE FUNCTION nd_release_confirmed_async_result_pool_charge();
    """)
    refuse_retirement()
    target("""
        DROP TRIGGER nd_release_confirmed_async_result_pool_charge ON nd_async_result_outbox;
        ALTER TRIGGER saved_release ON nd_async_result_outbox RENAME TO nd_release_confirmed_async_result_pool_charge;
    """)
    target("""
        ALTER TABLE nd_async_result_pool DISABLE TRIGGER nd_async_result_pool_config_insert;
        INSERT INTO nd_async_result_pool VALUES ('outcomes',1);
        ALTER TABLE nd_async_result_pool ENABLE TRIGGER nd_async_result_pool_config_insert;
    """)
    refuse_retirement()
    target("""
        ALTER TABLE nd_async_result_pool DISABLE TRIGGER nd_keep_async_result_pool;
        DELETE FROM nd_async_result_pool WHERE pool_id='outcomes';
        ALTER TABLE nd_async_result_pool ENABLE TRIGGER nd_keep_async_result_pool;
    """)
    call("retire", args)
    target("ALTER TABLE nd_async_inbox DISABLE TRIGGER nd_async_inbox_pool_accept;")
    call("open", args, 409)
    expect(target("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "0")
    expect(target("SELECT count(*) FROM nd_migration_activation;"), "0")
    target("ALTER TABLE nd_async_inbox ENABLE TRIGGER nd_async_inbox_pool_accept;")
    committed = call("open", args)
    expect(committed, call("activation", args))

    target("""
        ALTER TABLE nd_async_result_pool_charge DISABLE TRIGGER nd_guard_async_result_pool_charge;
        DELETE FROM nd_async_result_pool_charge WHERE receipt_id=:'receipt';
        ALTER TABLE nd_async_result_pool_charge ENABLE TRIGGER nd_guard_async_result_pool_charge;
    """, receipt=receipt)
    call("activation", args, 409)
    call("open", args, 409)
    target("INSERT INTO nd_async_result_pool_charge VALUES (:'receipt','outcomes');", receipt=receipt)
    expect(call("activation", args), committed)

    def set_limit(value):
        target("""
            ALTER TABLE nd_async_result_pool DISABLE TRIGGER nd_keep_async_result_pool;
            UPDATE nd_async_result_pool SET outstanding_limit=:bound WHERE pool_id='outcomes';
            ALTER TABLE nd_async_result_pool ENABLE TRIGGER nd_keep_async_result_pool;
        """, bound=value)

    set_limit(2)
    probe(target_uri)
    for op in ("activation", "open"):
        call(op, args, 409)
    set_limit(1)
    expect(call("open", args), committed)
    expect(target("SELECT receipt_id FROM nd_async_result_pool_charge;"), receipt)
    expect(target("SELECT receipt_id FROM nd_async_inbox WHERE canonical_message_id IS NOT NULL;"), alias)
    expect(target("SELECT count(*) FROM nd_async_result_pool_member;"), "2")
    print("DC-18/DC-42 full RESULT pool PASS: guard loss and occupied standby refused; original permit moved once")
    return target_uri, target, lambda: expect(call("open", args), committed)


def run(binary, cancel_effect=False, fault=None, migrate=False):
    with ExitStack() as stack:
        sender_uri, sender = stack.enter_context(database("outbox"))
        receiver_uri, receiver = stack.enter_context(database("receiver"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        schema = ("V032__async_result_outbox.sql", "V033__async_result_failure.sql", "V037__callback_inbox_trace.sql",
                  "V044__async_inbox_result_binding.sql", "V045__async_inbox_result_terminal_fence.sql",
                  "V048__async_result_reservation_capacity.sql", "V057__async_result_outstanding_pool.sql")
        for file in schema:
            receiver((migrations / file).read_text())
        receiver("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            INSERT INTO nd_async_result_pool VALUES ('outcomes',1);
            INSERT INTO nd_async_result_pool_member VALUES
              ('dc03','local','orders','ledger','outcomes'),
              ('dc03-alt','local','orders','ledger','outcomes');
        """)
        auth, push_auth = secrets.token_hex(32), secrets.token_hex(32)
        stop_auth = secrets.token_hex(32)
        expiry = int(receiver("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        senders, operations, envelopes = {}, {}, {}
        for namespace in ("dc03", "dc03-alt"):
            with patch.dict(os.environ, DC03_RESULT_NAMESPACE=namespace,
                            DC03_RESULT_PEER_LEDGER="http://127.0.0.1:1", DC03_RESULT_PEER_AUDIT="http://127.0.0.1:1",
                            DC03_RESULT_PUSH_TOKEN_LEDGER=push_auth):
                _, port = start(stack, binary, "outbox", sender_uri, auth)
            senders[namespace] = port
            identity = dict(protocolVersion=1, namespace=namespace, tenant="local", source="orders", target="ledger",
                            messageId=f"{namespace}-msg", invocationId=f"{namespace}-call",
                            requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
            status, operation = request(port, "/outbox/results/register", json.dumps(dict(
                key="pooled-result", retentionUntil=expiry + 600, targets=[dict(identity=identity, acceptUntil=expiry)])), auth)
            expect(status, 200)
            operations[namespace] = operation.decode()
            envelopes[namespace] = dict(identity=identity, amount=7, expiresAt=expiry)

        received = Queue()
        release_lost_ack = threading.Event()
        wire_count = 0
        wire_lock = threading.Lock()

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                nonlocal wire_count
                expect(self.path, "/result")
                expect(self.headers["Authorization"], "Bearer " + push_auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                wire = json.loads(raw)
                namespace = wire["receipt"]["identity"]["namespace"]
                status, ack = request(senders[namespace], "/outbox/results/observe", raw, push_auth)
                expect(status, 200)
                expect(json.loads(ack), dict(protocolVersion=1, result=wire))
                with wire_lock:
                    wire_count += 1
                    lost = wire_count == 1
                received.put(raw)
                if lost:
                    assert release_lost_ack.wait(10), "the first ACK did not reach its crash barrier"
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
        stack.callback(release_lost_ack.set)

        def boot(namespace, reserved=True, pause=False, primary=None):
            with patch.dict(os.environ, DC03_RESULT_NAMESPACE=namespace,
                            DC03_ASYNC_RESULT_URL=f"http://127.0.0.1:{relay.server_port}/result",
                            DC03_ASYNC_RESULT_TOKEN=push_auth,
                            DC03_ASYNC_RESULT_STATUS_TOKEN=stop_auth,
                            DC03_INBOX_CANCEL_FIXTURE="1" if pause else "0",
                            DC03_ASYNC_RESULT_OPERATION=operations[namespace],
                            DC03_ASYNC_RESULT_DEADLINE=str(expiry + 600),
                            DC03_ASYNC_RESERVE_RESULT="1" if reserved else "0",
                            **({"DC03_ASYNC_RESULT_POOL": "outcomes"} if reserved else {})):
                return start(stack, binary, "receiver", primary or receiver_uri, auth, async_inbox=True)

        def accept(namespace, port, message=None):
            return request(port, "/async/accept", json.dumps(message or envelopes[namespace]), auth)

        def charges():
            return receiver("SELECT receipt_id FROM nd_async_result_pool_charge ORDER BY receipt_id;")

        def no_acceptance(namespace):
            expect(receiver("SELECT count(*) FROM nd_async_inbox WHERE namespace=:'ns';", ns=namespace), "0")
            expect(receiver("SELECT count(*) FROM nd_async_result_outbox WHERE namespace=:'ns';", ns=namespace), "0")

        paused = (503, b"RESULT_CAPACITY")
        legacy, legacy_port = boot("dc03", reserved=False)
        expect(accept("dc03", legacy_port), paused)
        if not cancel_effect and fault is None:
            receiver("ALTER TABLE nd_async_inbox DISABLE TRIGGER nd_async_inbox_pool_accept;")
            expect(accept("dc03", legacy_port), paused)
            receiver("ALTER TABLE nd_async_inbox ENABLE TRIGGER nd_async_inbox_pool_accept;")
        no_acceptance("dc03")
        expect(charges(), "")
        kill(legacy)
        workers = {namespace: boot(namespace, pause=cancel_effect) for namespace in operations}
        if not cancel_effect and fault is None:
            for guard in ("nd_guard_async_result_pool_materialization", "nd_release_confirmed_async_result_pool_charge"):
                receiver(f"ALTER TABLE nd_async_result_outbox DISABLE TRIGGER {guard};")
                expect(accept("dc03", workers["dc03"][1]), paused)
                no_acceptance("dc03")
                expect(charges(), "")
                receiver(f"ALTER TABLE nd_async_result_outbox ENABLE TRIGGER {guard};")
            receiver("""
                CREATE SEQUENCE admission_witness;
                CREATE FUNCTION damage_admission() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM nextval('admission_witness');
                    IF TG_ARGV[0]='skip' THEN RETURN NULL;
                    ELSIF TG_ARGV[0]='operation' THEN NEW.result_operation_id := gen_random_uuid();
                    ELSE NEW.result_send_until := NEW.result_send_until+1;
                    END IF;
                    RETURN NEW;
                END $$;
            """)
            for mode in ("skip", "operation", "deadline", "disabled"):
                table = "nd_async_result_pool_charge" if mode == "skip" else "nd_async_inbox"
                if mode == "disabled":
                    receiver("ALTER TABLE nd_async_result_pool_charge DISABLE TRIGGER nd_guard_async_result_pool_charge;")
                else:
                    receiver(f"""
                        ALTER SEQUENCE admission_witness RESTART;
                        CREATE TRIGGER zz_damage BEFORE INSERT ON {table}
                        FOR EACH ROW EXECUTE FUNCTION damage_admission(:'mode');
                    """, mode=mode)
                expect(accept("dc03", workers["dc03"][1]), paused)
                if mode == "disabled":
                    receiver("ALTER TABLE nd_async_result_pool_charge ENABLE TRIGGER nd_guard_async_result_pool_charge;")
                else:
                    expect(receiver("SELECT is_called FROM admission_witness;"), "t")
                    receiver(f"DROP TRIGGER zz_damage ON {table};")
                no_acceptance("dc03")
                expect(charges(), "")
                expect(receiver("SELECT balance,applies FROM ledger;"), "0|0")
            print("DC-18 admission PASS: skipped charge, changed binding and missing pool guard reject without effects")
            receiver("""
                ALTER TABLE nd_async_result_pool DISABLE TRIGGER nd_keep_async_result_pool;
                ALTER SEQUENCE admission_witness RESTART;
                CREATE FUNCTION change_pool_limit() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_async_result_pool SET outstanding_limit=2 WHERE pool_id=NEW.pool_id;
                    PERFORM nextval('admission_witness');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER change_pool_limit AFTER INSERT ON nd_async_result_pool_charge
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_pool_limit();
            """)
            expect(accept("dc03", workers["dc03"][1]), paused)
            expect(receiver("SELECT last_value,is_called FROM admission_witness;"), "1|t")
            expect(receiver("SELECT outstanding_limit FROM nd_async_result_pool;"), "1")
            no_acceptance("dc03")
            expect(charges(), "")
            receiver("""
                DROP TRIGGER change_pool_limit ON nd_async_result_pool_charge;
                DROP FUNCTION change_pool_limit();
                ALTER TABLE nd_async_result_pool ENABLE TRIGGER nd_keep_async_result_pool;
            """)
            print("DC-18 PASS: deferred quota drift rolls back both the receipt and the pool charge")
        barrier = threading.Barrier(2, timeout=5)
        with _hold_fixture_lock(receiver, "SELECT pg_backend_pid() FROM ledger FOR UPDATE;",
                                "hold both business workers until the winning alias is inspected"):
            def race(namespace):
                barrier.wait()
                return accept(namespace, workers[namespace][1])

            with ThreadPoolExecutor(max_workers=2) as workers_pool:
                replies = dict(zip(operations, workers_pool.map(race, operations)))
            expect(sorted(result[0] for result in replies.values()), [202, 503])
            winner = next(ns for ns, reply in replies.items() if reply[0] == 202)
            loser = next(ns for ns in operations if ns != winner)
            expect(replies[loser], paused)
            winner_receipt = json.loads(replies[winner][1])["receiptId"]
            expect(charges(), winner_receipt)
            no_acceptance(loser)
            alias = dict(envelopes[winner], identity=dict(envelopes[winner]["identity"], messageId="winning-alias"))
            status, accepted = accept(winner, workers[winner][1], alias)
            expect(status, 202)
            alias_receipt = json.loads(accepted)["receiptId"]
            assert alias_receipt != winner_receipt
            expect(receiver("""
                SELECT canonical_message_id FROM nd_async_inbox WHERE receipt_id=:'receipt';
            """, receipt=alias_receipt), envelopes[winner]["identity"]["messageId"])
            expect(accept(winner, workers[winner][1], alias), (status, accepted))
            expect(accept(winner, workers[winner][1]), replies[winner])
            expect(charges(), winner_receipt)
            expect(receiver("SELECT balance,applies FROM ledger;"), "0|0")

        if cancel_effect:
            expect(request(workers[winner][1], "/fixture/inbox-worker/stop", "{}", stop_auth), (200, b"stopped"))
            expect(receiver("SELECT balance,applies FROM ledger;"), "0|0")
            expect(receiver("SELECT count(*) FROM nd_async_result_outbox;"), "0")
            expect(sender("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(accept(winner, workers[winner][1]), replies[winner])
            expect(accept(winner, workers[winner][1], alias), (status, accepted))
            expect(accept(loser, workers[loser][1]), paused)
            no_acceptance(loser)
            expect(charges(), winner_receipt)
            for process, _ in workers.values():
                kill(process)
            expect(charges(), winner_receipt)
            # Simulate a damaged restore: the pending canonical receipt survived, its
            # charge did not. Re-enable every guard before trying the fresh writer.
            receiver("""
                ALTER TABLE nd_async_result_pool_charge DISABLE TRIGGER nd_guard_async_result_pool_charge;
                DELETE FROM nd_async_result_pool_charge WHERE receipt_id=:'original';
                ALTER TABLE nd_async_result_pool_charge ENABLE TRIGGER nd_guard_async_result_pool_charge;
            """, original=winner_receipt)
            expect(charges(), "")
            probe_process, probe_port = boot(loser)
            expect(accept(loser, probe_port), paused)
            no_acceptance(loser)
            expect(charges(), "")
            expect(receiver("SELECT balance,applies FROM ledger;"), "0|0")
            kill(probe_process)
            receiver("INSERT INTO nd_async_result_pool_charge VALUES (:'original','outcomes');",
                     original=winner_receipt)
            expect(charges(), winner_receipt)
            print("DC-18 PASS: missing peer charge cannot create a spare permit after restart")
            if migrate:
                source_uri, source = receiver_uri, receiver

                def probe(primary):
                    process, port = boot(loser, primary=primary)
                    expect(accept(loser, port), paused)
                    kill(process)

                receiver_uri, receiver, replay = migrate_full_pool(
                    stack, binary, source_uri, source, auth, winner_receipt, alias_receipt, schema, probe)
                _, retired = boot(loser, primary=source_uri)
                expect(accept(loser, retired), (503, b"UNKNOWN"))
                with _hold_fixture_lock(receiver, "SELECT pg_backend_pid() FROM ledger FOR UPDATE;",
                                        "keep the migrated reservation pending during target admission"):
                    workers = {namespace: boot(namespace) for namespace in operations}
                    expect(accept(loser, workers[loser][1]), paused)
                    expect(accept(winner, workers[winner][1]), replies[winner])
                    expect(accept(winner, workers[winner][1], alias), (status, accepted))
                    no_acceptance(loser)
                    expect(charges(), winner_receipt)
        if cancel_effect and not migrate:
            # Lose the charge after the materialization guard has already approved
            # INSERT. The business mutation and terminal receipt must roll back too.
            receiver("""
                ALTER TABLE nd_async_result_pool_charge DISABLE TRIGGER nd_guard_async_result_pool_charge;
                CREATE SEQUENCE materialization_witness;
                CREATE FUNCTION lose_charge() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    DELETE FROM nd_async_result_pool_charge WHERE receipt_id=NEW.receipt_id;
                    IF FOUND THEN PERFORM nextval('materialization_witness'); END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER zz_lose_charge AFTER INSERT ON nd_async_result_outbox
                    FOR EACH ROW EXECUTE FUNCTION lose_charge();
            """)
            damaged, _ = boot(winner)
            wait_for(lambda: receiver("SELECT is_called FROM materialization_witness;"), lambda seen: seen == "t",
                     "materialized RESULT lost its charge inside the owner transaction")
            expect(receiver("SELECT balance,applies FROM ledger FOR UPDATE;"), "0|0")
            kill(damaged)
            expect(receiver("SELECT result IS NULL AND rejection IS NULL FROM nd_async_inbox WHERE receipt_id=:'id';",
                            id=winner_receipt), "t")
            expect(receiver("SELECT count(*) FROM nd_async_result_outbox;"), "0")
            expect(charges(), winner_receipt)
            expect(wire_count, 0)
            receiver("""
                DROP TRIGGER zz_lose_charge ON nd_async_result_outbox;
                DROP FUNCTION lose_charge();
                DROP SEQUENCE materialization_witness;
                ALTER TABLE nd_async_result_pool_charge ENABLE TRIGGER nd_guard_async_result_pool_charge;
            """)
            workers = {namespace: boot(namespace) for namespace in operations}

        first = received.get(timeout=10)
        expect(json.loads(first)["receipt"]["receiptId"], winner_receipt)
        expect(charges(), winner_receipt)
        expect(sender("SELECT count(*) FROM nd_remote_result;"), "1")
        kill(workers[winner][0])
        release_lost_ack.set()
        if cancel_effect and not migrate:
            from result_pool_restore import restore_current_pool
            archived, reader = restore_current_pool(stack, receiver_uri, receiver)
            expect(reader("SELECT receipt_id FROM nd_async_result_pool_charge;"), winner_receipt)
            _, sealed = boot(winner, primary=archived)
            expect(accept(winner, sealed), (503, b"UNKNOWN"))
            expect(reader("SELECT state,attempts FROM nd_async_result_outbox;"), "LEASED|1")
            print("DC-21 V057 pool restore PASS: lost ACK preserves the original permit without authority")
        expect(accept(loser, workers[loser][1]), paused)
        no_acceptance(loser)
        expect(charges(), winner_receipt)
        if not fault and not cancel_effect:
            for timing, damage in (("AFTER", "expired"), ("BEFORE", "suppressed"), ("BEFORE", "attempts"), ("AFTER", "trace"),
                                   ("BEFORE", "schedule"), ("BEFORE", "failure"), ("AFTER", "charge")):
                if damage == "charge":
                    receiver("ALTER TABLE nd_async_result_pool_charge DISABLE TRIGGER nd_guard_async_result_pool_charge;")
                receiver(f"""
                    CREATE SEQUENCE result_claim_witness;
                    CREATE FUNCTION damage_claim() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF TG_ARGV[0]='suppressed' THEN
                            UPDATE nd_async_result_outbox SET state='CONFIRMED',last_failure=NULL,
                                lease_token=NULL,lease_until=NULL WHERE receipt_id=OLD.receipt_id;
                            IF NOT FOUND OR EXISTS (SELECT FROM nd_async_result_pool_charge
                                                    WHERE receipt_id=OLD.receipt_id) THEN
                                RAISE EXCEPTION 'suppressed claim did not release its charge';
                            END IF;
                            PERFORM nextval('result_claim_witness');
                            RETURN NULL;
                        ELSIF TG_ARGV[0]='expired' THEN
                            UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second'
                            WHERE receipt_id=NEW.receipt_id AND lease_token=NEW.lease_token;
                            IF NOT FOUND THEN RAISE EXCEPTION 'missing installed claim'; END IF;
                        ELSIF TG_ARGV[0]='schedule' THEN
                            NEW.next_attempt_at := OLD.next_attempt_at + interval '1 day';
                        ELSIF TG_ARGV[0]='failure' THEN
                            NEW.last_failure := 'ATTEMPTS_EXHAUSTED';
                        ELSIF TG_ARGV[0]='charge' THEN
                            DELETE FROM nd_async_result_pool_charge WHERE receipt_id=NEW.receipt_id;
                            IF NOT FOUND THEN RAISE EXCEPTION 'missing original charge'; END IF;
                        ELSIF TG_WHEN='BEFORE' THEN
                            NEW.attempts := 7;
                        ELSE
                            UPDATE nd_async_inbox SET receiver_trace_id=repeat('c',32),
                                receiver_parent_span_id=repeat('d',16) WHERE receipt_id=NEW.receipt_id;
                        END IF;
                        PERFORM nextval('result_claim_witness');
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER zz_damage_claim {timing} UPDATE OF state ON nd_async_result_outbox
                        FOR EACH ROW WHEN (OLD.state='LEASED' AND NEW.state='LEASED' AND OLD.attempts=1)
                        EXECUTE FUNCTION damage_claim('{damage}');
                    UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second'
                        WHERE receipt_id=:'id';
                """, id=winner_receipt)
                snapshot = ("SELECT to_jsonb(o),i.receiver_trace_id,i.receiver_parent_span_id "
                            "FROM nd_async_result_outbox o JOIN nd_async_inbox i USING(receipt_id) FOR UPDATE OF o;")
                original = receiver(snapshot)
                damaged, _ = boot(winner)
                wait_for(lambda: receiver("SELECT is_called FROM result_claim_witness;"), lambda seen: seen == "t",
                         f"{timing} RESULT claim {damage} fault reached")
                expect(receiver(snapshot), original)
                kill(damaged)
                expect(wire_count, 1)
                expect(charges(), winner_receipt)
                if damage == "charge":
                    receiver("ALTER TABLE nd_async_result_pool_charge ENABLE TRIGGER nd_guard_async_result_pool_charge;")
                expect(accept(loser, workers[loser][1]), paused)
                no_acceptance(loser)
                receiver("DROP TRIGGER zz_damage_claim ON nd_async_result_outbox; "
                         "DROP FUNCTION damage_claim(); DROP SEQUENCE result_claim_witness;")
        if fault == "release":
            # V057 alone does not check the DELETE count. The worker must reject
            # a successful ACK update if the original reservation survived it.
            receiver("""
                CREATE SEQUENCE settlement_witness;
                CREATE FUNCTION skip_release() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM nextval('settlement_witness');
                    RETURN NULL;
                END $$;
                CREATE TRIGGER zz_skip_release BEFORE DELETE ON nd_async_result_pool_charge
                    FOR EACH ROW EXECUTE FUNCTION skip_release();
            """)
        elif fault:
            # AFTER triggers run in name order. Witness the release inside the transaction,
            # then corrupt one independent field before the worker can verify its decision.
            receiver("""
                CREATE SEQUENCE settlement_witness;
                CREATE FUNCTION damage_settlement() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF EXISTS (SELECT 1 FROM nd_async_result_pool_charge WHERE receipt_id=NEW.receipt_id) THEN
                        RAISE EXCEPTION 'charge was not released';
                    END IF;
                    IF TG_ARGV[0]='attempts' THEN
                        UPDATE nd_async_result_outbox SET attempts=99 WHERE receipt_id=NEW.receipt_id;
                    ELSIF TG_ARGV[0]='trace' THEN
                        UPDATE nd_async_inbox SET receiver_trace_id=repeat('a',32),receiver_parent_span_id=repeat('b',16)
                            WHERE receipt_id=NEW.receipt_id;
                    ELSE
                        RAISE EXCEPTION 'unknown fault';
                    END IF;
                    PERFORM nextval('settlement_witness');
                    RETURN NULL;
                END $$;
                CREATE TRIGGER zz_damage_settlement AFTER UPDATE OF state ON nd_async_result_outbox
                    FOR EACH ROW WHEN (NEW.state='CONFIRMED' AND NEW.attempts=2)
                    EXECUTE FUNCTION damage_settlement(:'fault');
            """, fault=fault)
        if fault:
            original = receiver("SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox WHERE receipt_id=:'id';",
                                id=winner_receipt)
            receiver("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp() WHERE receipt_id=:'id';",
                     id=winner_receipt)
            damaged, _ = boot(winner)
            expect(received.get(timeout=10), first)
            wait_for(lambda: receiver("SELECT is_called FROM settlement_witness;"), lambda seen: seen == "t",
                     "trigger witnessed the RESULT settlement fault")
            expect(receiver("""
                SELECT state,attempts,lease_token IS NOT NULL,lease_until>clock_timestamp()
                FROM nd_async_result_outbox WHERE receipt_id=:'id' FOR UPDATE;
            """, id=winner_receipt), "LEASED|2|t|t")
            kill(damaged)
            expect(receiver("SELECT receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox WHERE receipt_id=:'id';",
                            id=winner_receipt), original)
            expect(charges(), winner_receipt)
            expect(accept(loser, workers[loser][1]), paused)
            no_acceptance(loser)
            expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
            if fault == "release":
                receiver("DROP TRIGGER zz_skip_release ON nd_async_result_pool_charge;")
            else:
                receiver("DROP TRIGGER zz_damage_settlement ON nd_async_result_outbox;")
        receiver("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE receipt_id=:'id';",
                 id=winner_receipt)
        with _hold_fixture_lock(receiver, """
            SELECT pg_backend_pid() FROM pg_advisory_xact_lock(
              hashtextextended(jsonb_build_array('neton-result-pool-v1','outcomes')::text,0));
        """.strip(), "admission lock must not block original RESULT settlement"):
            _, restarted = boot(winner)
            expect(received.get(timeout=10), first)
            wait_for(charges, lambda result: result == "", "same RESULT ACK releases the one durable charge")
            if migrate:
                expect(accept(loser, workers[loser][1]), paused)
                no_acceptance(loser)
                expect(charges(), "")
                replay()
        expect(request(restarted, "/async/result", json.dumps(envelopes[winner]), auth)[0], 200)
        def retry_original():
            reply = accept(loser, workers[loser][1])
            if reply[0] != 202:
                expect(reply, paused)
                no_acceptance(loser)
            return reply

        _, accepted = wait_for(retry_original, lambda reply: reply[0] == 202,
                               "the original rejected key acquires the freed permit")
        loser_receipt = json.loads(accepted)["receiptId"]
        expect(json.loads(received.get(timeout=10))["receipt"]["receiptId"], loser_receipt)
        wait_for(charges, lambda result: result == "", "second original RESULT confirms")
        expect(receiver("SELECT balance,applies FROM ledger;"), "14|2")
        expect(sender("SELECT count(*) FROM nd_remote_result;"), "2")
        expect(receiver("SELECT count(*) FROM nd_async_result_outbox WHERE state='CONFIRMED';"), "2")
        expect(wire_count, 4 if fault else 3)
        if migrate:
            replay()
            expect(source("SELECT balance,applies FROM ledger;"), "0|0")
            expect(source("SELECT receipt_id FROM nd_async_result_pool_charge;"), winner_receipt)
            print("DC-18/DC-40/DC-41 PASS: retired source fenced; target ACK frees original quota under contention")
        if fault:
            expect(receiver("SELECT attempts FROM nd_async_result_outbox WHERE receipt_id=:'id';",
                            id=winner_receipt), "3")
            print(f"DC-05/DC-18 RESULT {fault} PASS: failed verification restores permit; same wire releases once")
        if cancel_effect:
            print("DC-05/DC-18 PASS: shutdown preserves the shared charge through alias replay and lost ACK")
        print("DC-18 shared RESULT pool PASS: two scopes, legacy refusal, one charge through restart and original-key recovery")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary)
    run(binary, cancel_effect=True)
    run(binary, fault="attempts")
    run(binary, fault="trace")
    run(binary, fault="release")
    run(binary, cancel_effect=True, migrate=True)

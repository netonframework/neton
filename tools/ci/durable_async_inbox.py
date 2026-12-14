"""DC-14: recover a committed RECEIVED after killing the real Neton receiver."""
import argparse
import hashlib
import json
import os
import secrets
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start, stop


def run(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        uri, sql = stack.enter_context(database("receiver"))
        sql("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE fixture_result_intent(receipt_id uuid PRIMARY KEY,receipt jsonb NOT NULL);
        """)
        identity = {
            "protocolVersion": 1, "namespace": "dc03", "tenant": "local", "source": "orders", "target": "ledger",
            "messageId": "async-order-14", "invocationId": "credit-14",
            "requestDigest": hashlib.sha256(b"credit:v1:7").hexdigest(),
        }
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint + 3600;"))

        def envelope(amount, **binding):
            key = dict(identity, requestDigest=hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest(), **binding)
            return json.dumps({"identity": key, "amount": amount, "expiresAt": expiry}).encode()

        wire = envelope(7)

        def boot():
            return start(stack, binary, "receiver", uri, token, async_inbox=True, async_terminal_intent=True)

        def untouched():
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(sql("SELECT receipt_id,payload,result IS NULL FROM nd_async_inbox;"), f"{receipt_id}|credit:v1:7|t")

        with hold_table(sql, "receipt_gate") as blocked:
            first, port = boot()
            blocked(1)
            expect(request(port, "/async/result", wire, token), (404, b"UNKNOWN"))
            expect(request(port, "/async/accept", wire), (401, b"unauthorized"))
            expect(sql("SELECT count(*) FROM nd_async_inbox;"), "0")
            status, body = request(port, "/async/accept", wire, token)
            expect(status, 202)
            receipt_id = json.loads(body)["receiptId"]
            received = {"identity": identity, "receiptId": receipt_id, "state": "RECEIVED", "result": None}
            expect(json.loads(body), received)
            untouched()
            first.kill()
            first.wait(timeout=5)
        untouched()

        # Even ON CONFLICT DO NOTHING runs BEFORE INSERT. A deferred effect
        # must not change the canonical request after a replay reads its receipt.
        sql("""
            CREATE TABLE replay_probe(message_id text PRIMARY KEY);
            CREATE TABLE replay_marker(message_id text PRIMARY KEY);
            CREATE SEQUENCE replay_witness;
            CREATE FUNCTION stage_replay() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO replay_marker SELECT message_id FROM replay_probe WHERE message_id=NEW.message_id;
                RETURN NEW;
            END $$;
            CREATE TRIGGER stage_replay BEFORE INSERT ON nd_async_inbox FOR EACH ROW EXECUTE FUNCTION stage_replay();
            CREATE FUNCTION damage_replay() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_async_inbox SET payload='changed'
                WHERE message_id=(SELECT coalesce(canonical_message_id,message_id) FROM nd_async_inbox
                                  WHERE message_id=NEW.message_id);
                IF NOT FOUND THEN RAISE EXCEPTION 'missing replay subject'; END IF;
                PERFORM nextval('replay_witness');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER damage_replay AFTER INSERT ON replay_marker
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION damage_replay();
        """)

        def replay_fault(port, message, attempts):
            sql("INSERT INTO replay_probe VALUES (:'msg');", msg=json.loads(message)["identity"]["messageId"])
            expect(request(port, "/async/accept", message, token), (503, b"UNKNOWN"))
            expect(sql("SELECT last_value FROM replay_witness WHERE is_called;"), str(attempts))
            expect(sql("SELECT count(*) FROM replay_marker;"), "0")
            sql("DELETE FROM replay_probe;")

        with hold_table(sql, "receipt_gate") as blocked:
            left, port_a = boot()
            right, port_b = boot()
            blocked(2)
            replay_fault(port_a, wire, 1)
            untouched()
            with ThreadPoolExecutor(max_workers=2) as pool:
                replies = list(pool.map(lambda port: request(port, "/async/accept", wire, token), (port_a, port_b)))
            for status, body in replies:
                expect(status, 202)
                expect(json.loads(body), received)
            status, body = request(port_a, "/async/result", wire, token)
            expect(status, 202)
            expect(json.loads(body), received)
            expect(request(port_b, "/async/accept", envelope(8), token), (409, b"ID_CONFLICT"))
            expect(request(port_a, "/async/wait", wire)[0], 401)
            status, body = request(port_a, "/async/wait", wire, token)
            expect(status, 202)
            expect(json.loads(body), received)
            untouched()

        deadline = time.monotonic() + 7
        while time.monotonic() < deadline:
            status, body = request(port_a, "/async/result", wire, token)
            if status == 200:
                break
            expect(status, 202)
            expect(json.loads(body), received)
            time.sleep(.02)
        else:
            raise AssertionError("workers did not recover the persisted envelope")

        completed = dict(received, state="SUCCEEDED", result="credited:7")
        wait_status, wait_body = request(port_a, "/async/wait", wire, token)
        expect(wait_status, 200)
        expect(json.loads(wait_body), completed)
        expect(json.loads(body), completed)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sql("SELECT receipt_id,payload,result FROM nd_async_inbox;"), f"{receipt_id}|credit:v1:7|credited:7")
        expect(json.loads(sql("SELECT receipt FROM fixture_result_intent;")), completed)
        stop(left)
        stop(right)
        final_worker, port = boot()
        replay_fault(port, wire, 2)
        for path in ("/async/accept", "/async/result"):
            status, body = request(port, path, wire, token)
            expect(status, 200)
            expect(json.loads(body), completed)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")

        # Block the intent after the business write, before its common commit with the terminal.
        sql("""
            CREATE TABLE result_gate(id integer PRIMARY KEY);
            INSERT INTO result_gate VALUES (1);
            CREATE FUNCTION wait_before_result() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM id FROM result_gate WHERE id=1 FOR UPDATE;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER result_barrier BEFORE INSERT ON fixture_result_intent
            FOR EACH ROW EXECUTE FUNCTION wait_before_result();
        """)
        next_wire = envelope(5, messageId="commit-14", invocationId="credit-commit-14")
        alias_wire = envelope(5, messageId="commit-14-alias", invocationId="credit-commit-14")
        with hold_table(sql, "result_gate") as blocked:
            status, body = request(port, "/async/accept", next_wire, token)
            expect(status, 202)
            pending_result = json.loads(body)
            blocked(1)
            expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sql("SELECT count(*) FROM fixture_result_intent;"), "1")
            status, body = request(port, "/async/result", next_wire, token)
            expect(status, 202)
            expect(json.loads(body), pending_result)
            # The running worker holds its canonical row lock; a new alias must still return RECEIVED.
            status, body = request(port, "/async/accept", alias_wire, token)
            expect(status, 202)
            alias_pending = json.loads(body)
            expect(alias_pending["identity"], json.loads(alias_wire)["identity"])
            expect(alias_pending["state"], "RECEIVED")
            expect(alias_pending["receiptId"] != pending_result["receiptId"], True)
            conflict = envelope(6, messageId="commit-14-conflict", invocationId="credit-commit-14")
            expect(request(port, "/async/accept", conflict, token), (409, b"ID_CONFLICT"))
            final_worker.kill()
            final_worker.wait(timeout=5)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sql("SELECT result IS NULL FROM nd_async_inbox WHERE message_id='commit-14';"), "t")
        expect(sql("SELECT count(*) FROM fixture_result_intent;"), "1")
        _, port = boot()
        deadline = time.monotonic() + 7
        while time.monotonic() < deadline:
            status, body = request(port, "/async/result", next_wire, token)
            if status == 200:
                break
            expect(status, 202)
            expect(json.loads(body), pending_result)
            time.sleep(.02)
        else:
            raise AssertionError("worker did not recover the rolled-back transaction")
        expect(json.loads(body), dict(pending_result, state="SUCCEEDED", result="credited:5"))
        replay_fault(port, alias_wire, 3)
        # The foreign key alone allows a different committed message in this same scope.
        expect(sql("""
            UPDATE nd_async_inbox SET canonical_message_id='async-order-14'
            WHERE message_id='commit-14-alias' RETURNING receipt_id;
        """), alias_pending["receiptId"])
        for path in ("/async/accept", "/async/result"):
            expect(request(port, path, alias_wire, token), (503, b"UNKNOWN"))
        expect(sql("""
            UPDATE nd_async_inbox SET canonical_message_id='commit-14'
            WHERE message_id='commit-14-alias' RETURNING receipt_id;
        """), alias_pending["receiptId"])
        for path in ("/async/accept", "/async/result"):
            status, body = request(port, path, alias_wire, token)
            expect(status, 200)
            expect(json.loads(body), dict(alias_pending, state="SUCCEEDED", result="credited:5"))
        expect(sql("SELECT count(*) FROM nd_async_inbox WHERE canonical_message_id='commit-14' AND result IS NULL;"), "1")
        expect(sql("SELECT balance,applies FROM ledger;"), "12|2")
        expect(sql("SELECT count(*) FROM fixture_result_intent;"), "2")
        expect(json.loads(sql("SELECT receipt FROM fixture_result_intent WHERE receipt_id=:'id';",
                              id=pending_result["receiptId"])), dict(pending_result, state="SUCCEEDED", result="credited:5"))
        print("DC-23/DC-30 terminal intent PASS: successful effect and result intent share commit and crash recovery")
        print("DC-14/DC-25 PASS: worker crash, stable 202, message alias shares canonical result, one effect")


def async_insert_effects(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        sql("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE inbox_business_write(
                attempt bigserial PRIMARY KEY, message_id text NOT NULL, canonical_message_id text, receipt_id uuid NOT NULL
            );
            CREATE FUNCTION witness_inbox_insert() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO inbox_business_write(message_id,canonical_message_id,receipt_id)
                VALUES (NEW.message_id,NEW.canonical_message_id,NEW.receipt_id);
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_inbox_insert BEFORE INSERT ON nd_async_inbox
                FOR EACH ROW EXECUTE FUNCTION witness_inbox_insert();
        """)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+300;"))
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="original", invocationId="credit-witness",
                        requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())

        def accept(message):
            key = dict(identity, messageId=message)
            wire = json.dumps(dict(identity=key, amount=7, expiresAt=expiry))
            status, body = request(port, "/async/accept", wire, token)
            expect(status, 202)
            receipt = json.loads(body)
            expect(receipt["identity"], key)
            expect(receipt["state"], "RECEIVED")
            return receipt

        def witnessed(attempts, committed):
            # Sequence increments survive savepoint rollback; the business rows must not.
            expect(sql("SELECT last_value FROM inbox_business_write_attempt_seq WHERE is_called;"), str(attempts))
            expect(sql("SELECT attempt,message_id,canonical_message_id,receipt_id "
                       "FROM inbox_business_write ORDER BY attempt;"), committed)

        with hold_table(sql, "receipt_gate") as blocked:
            worker, port = start(stack, binary, "receiver", uri, token, async_inbox=True)
            blocked(1)
            original = accept("original")
            first = f"1|original||{original['receiptId']}"
            witnessed(1, first)
            expect(accept("original"), original)
            witnessed(2, first)
            # Attempt 3 loses the invocation conflict; only attempt 4 inserts the alias.
            alias = accept("alias")
            expect(alias["receiptId"] != original["receiptId"], True)
            pair = first + f"\n4|alias|original|{alias['receiptId']}"
            witnessed(4, pair)
            expect(accept("alias"), alias)
            witnessed(5, pair)
            expect(sql("SELECT count(*) FROM nd_async_inbox;"), "2")
            stop(worker)
        print("DC-54 PASS: only fresh async Inbox messages and aliases commit BEFORE INSERT business writes")


def suppressed_join(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, port = start(stack, binary, "receiver", uri, token)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+300;"))

        def credit(message, invocation):
            identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                            messageId=message, invocationId=invocation, requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
            return json.dumps(dict(identity=identity, amount=7, expiresAt=expiry))

        original = credit("original", "canonical")
        status, receipt = request(port, "/receive", original, token)
        expect(status, 200)
        sql("""
            CREATE TABLE fixture_inbox_expiry_commit(message_id text PRIMARY KEY);
            CREATE SEQUENCE suppressed_inserts;
            CREATE FUNCTION suppress_join() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('suppressed_inserts');
                UPDATE ledger SET applies=applies+1;
                RETURN NULL;
            END $$;
            CREATE TRIGGER suppress_join BEFORE INSERT ON nd_dc03_inbox FOR EACH ROW
                WHEN (NEW.message_id='new' OR NEW.is_alias IS TRUE) EXECUTE FUNCTION suppress_join();
        """)
        for index, body in enumerate((credit("new", "fresh"), credit("alias", "canonical")), 1):
            expect(request(port, "/nested-expiry", body, token), (503, b"UNKNOWN"))
            expect(sql("SELECT last_value,is_called FROM suppressed_inserts;"), f"{index}|t")
            expect(sql("SELECT count(*) FROM fixture_inbox_expiry_commit;"), "0")
            expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(request(port, "/lookup", body, token), (404, b"UNKNOWN"))
            expect(request(port, "/lookup", original, token), (200, receipt))
        print("DC-54 PASS: suppressed canonical and alias inserts cannot commit trigger effects as expiry")


def deadline_on_insert(binary, async_profile):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        table = "nd_async_inbox" if async_profile else "nd_dc03_inbox"
        alias_test = "NEW.canonical_message_id IS NOT NULL" if async_profile else "NEW.is_alias IS TRUE"
        sql(f"""
            CREATE TABLE command_commit_gate(id int PRIMARY KEY);
            INSERT INTO command_commit_gate VALUES (1);
            CREATE TABLE receipt_gate(id int PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE fixture_inbox_expiry_commit(message_id text PRIMARY KEY);
            CREATE TABLE late_insert_marker(message_id text PRIMARY KEY);
            CREATE FUNCTION stall_inbox_insert() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.message_id IN ('deadline-new','deadline-joined') OR ({alias_test}) THEN
                    INSERT INTO late_insert_marker VALUES (NEW.message_id);
                    PERFORM id FROM command_commit_gate WHERE id=1 FOR UPDATE;
                END IF;
                RETURN NEW;
            END; $$;
            CREATE TRIGGER stall_inbox_insert BEFORE INSERT ON {table}
                FOR EACH ROW EXECUTE FUNCTION stall_inbox_insert();
        """)
        _, port = start(stack, binary, "receiver", uri, token, async_inbox=async_profile)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+4;"))
        accept = "/async/accept" if async_profile else "/outbox/receive"
        lookup = "/async/result" if async_profile else "/outbox/lookup"

        def envelope(message, invocation):
            identity = dict(protocolVersion=1, namespace="dc03", tenant="local",
                            source="orders", target="ledger", messageId=message, invocationId=invocation)
            if async_profile:
                identity["requestDigest"] = hashlib.sha256(b"credit:v1:7").hexdigest()
                return json.dumps(dict(identity=identity, amount=7, expiresAt=expiry))
            digest = ["neton-outbox-event-v1", "EVENT", "NONE", "dc03", "local", "orders", "ledger",
                      invocation, "notifications", 1, "order-created", 1, "7", expiry, expiry]
            identity["requestDigest"] = hashlib.sha256(json.dumps(digest, separators=(",", ":")).encode()).hexdigest()
            return json.dumps(dict(identity=identity, destination="notifications", subscriptionVersion=1,
                                   operationType="order-created", schemaVersion=1, payload="7",
                                   acceptUntil=expiry, executeUntil=expiry))

        sql(f"""
            CREATE SEQUENCE wal_inbox_seen;
            CREATE FUNCTION wal_inbox() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                SET LOCAL synchronous_commit = off;
                PERFORM nextval('wal_inbox_seen');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER wal_inbox AFTER INSERT ON {table}
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION wal_inbox();
        """)
        original = envelope("deadline-original", "deadline-credit")
        expect(request(port, accept, original, token), (503, b"UNKNOWN"))
        expect(sql("SELECT last_value,is_called FROM wal_inbox_seen;"), "1|t")
        expect(sql(f"SELECT count(*) FROM {table};"), "0")
        expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(request(port, lookup, original, token), (404, b"UNKNOWN"))
        sql(f"DROP TRIGGER wal_inbox ON {table}; DROP FUNCTION wal_inbox();")
        fresh = envelope("deadline-new", "deadline-other-credit")
        alias = envelope("deadline-alias", "deadline-credit")
        expect(request(port, accept, original, token)[0], 202 if async_profile else 200)
        cutoff = "SELECT extract(epoch FROM clock_timestamp())>=:'deadline'::bigint;"
        targets = [(accept, fresh), (accept, alias)]
        if not async_profile:
            joined_id = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                             messageId="deadline-joined", invocationId="deadline-nested",
                             requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
            targets.append(("/nested-expiry", json.dumps(dict(identity=joined_id, amount=7, expiresAt=expiry))))
        with ThreadPoolExecutor(len(targets)) as workers:
            with hold_table(sql, "command_commit_gate") as blocked:
                attempts = [workers.submit(request, port, path, body, token) for path, body in targets]
                blocked(len(targets))
                expect(sql(cutoff, deadline=expiry), "f")
                wait_until = time.monotonic() + 6
                while sql(cutoff, deadline=expiry) != "t":
                    assert time.monotonic() < wait_until, "database admission deadline did not advance"
                    time.sleep(.025)
            for attempt in attempts:
                expect(attempt.result(timeout=8), (410, b"EXPIRED"))
        expect(sql(f"SELECT message_id FROM {table};"), "deadline-original")
        expect(sql("SELECT count(*) FROM late_insert_marker;"), "0")
        if not async_profile:
            expect(sql("SELECT message_id FROM fixture_inbox_expiry_commit;"), "deadline-joined")
            expect(request(port, "/lookup", targets[-1][1], token), (404, b"UNKNOWN"))
        for body in (fresh, alias):
            expect(request(port, lookup, body, token), (404, b"UNKNOWN"))
        deadline = time.monotonic() + 8
        while True:
            status, proof = request(port, lookup, original, token)
            if status == 200:
                break
            expect(status, 202)
            assert time.monotonic() < deadline, "accepted operation never completed"
            time.sleep(.03)
        expect(request(port, accept, original, token), (200, proof))
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        print(f"DC-17 Inbox PASS ({table}): blocked inserts expired without new messages or aliases; stable original receipt")


def worker_recovers_in_place(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        sql("""
            CREATE TABLE receipt_gate(id int PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE result_gate(id int PRIMARY KEY);
            INSERT INTO result_gate VALUES (1);
            -- A row lock cannot fence SQL in the effect's own transaction.
            CREATE SEQUENCE fixture_effect_attempt;
            CREATE FUNCTION fixture_replace_grant() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NOT (SELECT is_called FROM fixture_effect_attempt) THEN
                    UPDATE nd_async_inbox SET owner_token=gen_random_uuid(),owner_until=clock_timestamp()+interval '1 minute'
                    WHERE message_id='in-place' AND owner_token IS NULL;
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing locked receipt'; END IF;
                END IF;
                PERFORM nextval('fixture_effect_attempt');
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_replace_grant AFTER UPDATE ON ledger
                FOR EACH ROW EXECUTE FUNCTION fixture_replace_grant();
            CREATE SEQUENCE fixture_inbox_result_attempt;
            CREATE FUNCTION fixture_fail_first_inbox_result() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF nextval('fixture_inbox_result_attempt') = 1 THEN
                    RAISE EXCEPTION 'fixture rolls back first Inbox result';
                END IF;
                PERFORM id FROM result_gate WHERE id=1 FOR UPDATE;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER fixture_first_inbox_result BEFORE UPDATE OF result ON nd_async_inbox
                FOR EACH ROW EXECUTE FUNCTION fixture_fail_first_inbox_result();
        """)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+120;"))
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="in-place", invocationId="in-place",
                        requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
        wire = json.dumps(dict(identity=identity, amount=7, expiresAt=expiry))
        worker, port = start(stack, binary, "receiver", uri, token, async_inbox=True)
        with hold_table(sql, "result_gate") as retry:
            status, accepted = request(port, "/async/accept", wire, token)
            expect(status, 202)
            retry(1)
            # Changed grant skips terminal UPDATE; next UPDATE fails; only the third effect reaches the gate.
            expect(sql("SELECT last_value FROM fixture_effect_attempt;"), "3")
            expect(sql("SELECT last_value FROM fixture_inbox_result_attempt;"), "2")
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(request(port, "/async/result", wire, token), (202, accepted))
        end = time.monotonic() + 8
        while True:
            status, result = request(port, "/async/result", wire, token)
            if status == 200:
                break
            expect((status, result), (202, accepted))
            assert time.monotonic() < end, "Inbox worker did not commit the original message"
            time.sleep(.025)
        expect(json.loads(result), dict(json.loads(accepted), state="SUCCEEDED", result="credited:7"))
        expect(request(port, "/async/accept", wire, token), (200, result))
        expect(worker.poll(), None)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sql("SELECT last_value FROM fixture_inbox_result_attempt;"), "2")
        print("DC-14 Inbox PASS: same worker recovered from transaction failure; canonical effect committed once")


def worker_fairness(binary):
    for deciding, abort in ((False, False), (True, False), (True, True)):
        with ExitStack() as stack:
            uri, sql = stack.enter_context(database("receiver"))
            token = secrets.token_hex(32)
            # Suppress the grant itself in deciding mode: a committed lease would
            # let the next candidate through even without fair worker scheduling.
            column = "owner_token" if deciding else "result"
            sql(f"""
                CREATE TABLE receipt_gate(id integer PRIMARY KEY);
                INSERT INTO receipt_gate VALUES (1);
                CREATE TABLE fixture_result_intent(receipt_id uuid PRIMARY KEY,receipt jsonb NOT NULL);
                CREATE SEQUENCE blocked_first;
                CREATE SEQUENCE blocked_second;
                CREATE TABLE fairness_log(message_id text, both_seen boolean);
                CREATE FUNCTION suppress_oldest() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fairness_log SELECT NEW.message_id,a.is_called AND b.is_called
                        FROM blocked_first a CROSS JOIN blocked_second b;
                    IF NEW.message_id='fair-01' THEN
                        PERFORM nextval('blocked_first');
                        IF TG_ARGV[0]='abort' THEN RAISE EXCEPTION 'failed first grant'; END IF;
                        RETURN NULL;
                    ELSIF NEW.message_id='fair-02' THEN
                        PERFORM nextval('blocked_second');
                        IF TG_ARGV[0]='abort' THEN RAISE EXCEPTION 'failed second grant'; END IF;
                        RETURN NULL;
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER suppress_oldest BEFORE UPDATE OF {column} ON nd_async_inbox
                    FOR EACH ROW WHEN (NEW.{column} IS NOT NULL)
                    EXECUTE FUNCTION suppress_oldest('{"abort" if abort else "suppress"}');
            """)
            expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+120;"))
            amounts = {"fair-01": 2, "fair-02": 5, "fair-03": 11}
            wires, pending, completed = {}, {}, {}
            with hold_table(sql, "receipt_gate") as blocked:
                worker, port = start(stack, binary, "receiver", uri, token, async_inbox=True,
                                     async_reject=deciding, async_terminal_intent=True)
                blocked(1)
                # Reverse insertion order so the tied timestamps require the message_id tie-break.
                for message, amount in reversed(amounts.items()):
                    identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders",
                                    target="ledger", messageId=message, invocationId="credit-" + message,
                                    requestDigest=hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest())
                    wires[message] = json.dumps(dict(identity=identity, amount=amount, expiresAt=expiry))
                    status, body = request(port, "/async/accept", wires[message], token)
                    expect(status, 202)
                    pending[message] = dict(identity=identity, receiptId=json.loads(body)["receiptId"],
                                            state="RECEIVED", result=None)
                    expect(json.loads(body), pending[message])
                    completed[message] = dict(pending[message], state="SUCCEEDED", result=f"credited:{amount}")
                sql("UPDATE nd_async_inbox SET received_at=statement_timestamp();")
                expect(sql("""SELECT count(*),count(DISTINCT received_at),count(DISTINCT receipt_id)
                              FROM nd_async_inbox WHERE canonical_message_id IS NULL;"""), "3|1|3")

            def await_success(message):
                end = time.monotonic() + 10
                while True:
                    status, body = request(port, "/async/result", wires[message], token)
                    if status == 200:
                        expect(json.loads(body), completed[message])
                        return
                    expect(status, 202)
                    expect(json.loads(body), pending[message])
                    assert time.monotonic() < end, f"{column} worker starved {message}"
                    time.sleep(.025)

            await_success("fair-03")
            # Sequence advancement survives rollback; failed trigger writes must not.
            expect(sql("SELECT message_id,both_seen FROM fairness_log;"), "fair-03|t")
            expect(sql("SELECT balance,applies FROM ledger;"), "11|1")
            expect(json.loads(sql("SELECT receipt FROM fixture_result_intent;")), completed["fair-03"])
            expect(sql("""SELECT count(*) FROM nd_async_inbox WHERE result IS NULL AND rejection IS NULL
                          AND owner_token IS NULL AND owner_until IS NULL;"""), "2")
            for message in ("fair-01", "fair-02"):
                status, body = request(port, "/async/result", wires[message], token)
                expect(status, 202)
                expect(json.loads(body), pending[message])

            sql("DROP TRIGGER suppress_oldest ON nd_async_inbox;")
            for message in amounts:
                await_success(message)
                status, body = request(port, "/async/accept", wires[message], token)
                expect(status, 200)
                expect(json.loads(body), completed[message])
            expect(worker.poll(), None)
            expect(sql("SELECT balance,applies FROM ledger;"), "18|3")
            expect(sql("SELECT count(*) FROM nd_async_inbox;"), "3")
            intents = sql("SELECT jsonb_agg(receipt ORDER BY receipt->'identity'->>'messageId') FROM fixture_result_intent;")
            expect(json.loads(intents), [completed[message] for message in amounts])
            print(f"DC-14 Inbox fairness PASS: two failed {column} writes (abort={abort}), healthy progress and same-worker recovery")


def witness_sink(sql):
    sql("""
        CREATE SEQUENCE sink_attempt;
        CREATE FUNCTION witness_sink() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN PERFORM nextval('sink_attempt'); RETURN NEW; END $$;
        CREATE TRIGGER witness_sink BEFORE INSERT ON fixture_result_intent FOR EACH ROW EXECUTE FUNCTION witness_sink();
    """)


def unfinished_child(binary, phase):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        sql("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE fixture_result_intent(receipt_id uuid PRIMARY KEY,receipt jsonb NOT NULL);
            CREATE TABLE fixture_child(active boolean);
            INSERT INTO fixture_child VALUES (true);
            CREATE SEQUENCE child_seen;
            CREATE SEQUENCE child_flush;
            CREATE FUNCTION witness_child_flush() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('child_flush'); RETURN NULL; END $$;
            CREATE CONSTRAINT TRIGGER child_flush AFTER UPDATE ON ledger DEFERRABLE INITIALLY DEFERRED
                FOR EACH ROW EXECUTE FUNCTION witness_child_flush();
        """)
        witness_sink(sql)
        worker, port = start(stack, binary, "receiver", uri, token, async_inbox=True,
                             async_terminal_intent=True, control={"INBOX_CHILD": phase})
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="child", invocationId="child", requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+120;"))
        wire = json.dumps(dict(identity=identity, amount=7, expiresAt=expiry))
        status, receipt = request(port, "/async/accept", wire, token)
        expect(status, 202)
        # Two entries prove the first attempt exited and the same worker retried the original row.
        end = time.monotonic() + 10
        while sql("SELECT last_value>=2 FROM child_seen;") != "t":
            assert time.monotonic() < end, f"unfinished {phase} trapped the worker"
            time.sleep(.025)
        expect(sql("SELECT is_called FROM sink_attempt;"), "t" if phase == "sink" else "f")
        expect(sql("SELECT is_called FROM child_flush;"), "f")
        expect(sql("SELECT balance,applies,(SELECT count(*) FROM fixture_result_intent) FROM ledger;"), "0|0|0")
        expect(request(port, "/async/result", wire, token), (202, receipt))
        sql("DELETE FROM fixture_child;")
        end = time.monotonic() + 10
        while True:
            status, result = request(port, "/async/result", wire, token)
            if status == 200:
                break
            expect((status, result), (202, receipt))
            assert time.monotonic() < end, f"unfinished {phase} did not recover"
            time.sleep(.025)
        expect(worker.poll(), None)
        expect(json.loads(result)["receiptId"], json.loads(receipt)["receiptId"])
        expect(request(port, "/async/accept", wire, token), (200, result))
        expect(sql("SELECT balance,applies,(SELECT count(*) FROM fixture_result_intent) FROM ledger;"), "7|1|1")
        expect(sql("SELECT last_value,is_called FROM child_flush;"), "1|t")
        expect(json.loads(sql("SELECT receipt FROM fixture_result_intent;")), json.loads(result))
        print(f"DC-14/DC-54 unfinished {phase} PASS: RECEIVED retained; same worker commits original RESULT once")


def interrupted_effect(binary, mode):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token, control = secrets.token_hex(32), secrets.token_hex(32)
        deciding = mode != "row-lock"
        sql("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE fixture_result_intent(receipt_id uuid PRIMARY KEY,receipt jsonb NOT NULL);
            CREATE SEQUENCE effect_seen;
            CREATE FUNCTION mark_effect() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('effect_seen'); RETURN NEW; END $$;
            CREATE TRIGGER mark_effect AFTER UPDATE ON ledger FOR EACH ROW EXECUTE FUNCTION mark_effect();
        """)
        witness_sink(sql)
        if mode == "drain":
            sql("""
                CREATE SEQUENCE retry_seen;
                CREATE FUNCTION drain_grant() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_async_inbox SET owner_until=clock_timestamp()+interval '1 second'
                    WHERE receipt_id=NEW.receipt_id AND owner_until>clock_timestamp()+interval '20 seconds';
                    IF NOT FOUND THEN RAISE EXCEPTION 'expected original long grant'; END IF;
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER drain_grant AFTER UPDATE ON nd_async_inbox
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                    WHEN (OLD.owner_token IS NULL AND NEW.owner_token IS NOT NULL) EXECUTE FUNCTION drain_grant();
                CREATE FUNCTION park_retry() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM nextval('retry_seen'); RETURN NULL; END $$;
                CREATE TRIGGER park_retry BEFORE UPDATE OF owner_token ON nd_async_inbox FOR EACH ROW
                    WHEN (OLD.owner_token IS NOT NULL AND NEW.owner_token IS NOT NULL) EXECUTE FUNCTION park_retry();
            """)

        def boot():
            return start(stack, binary, "receiver", uri, token, async_inbox=True,
                         async_reject=deciding, async_terminal_intent=True)

        with patch.dict(os.environ, DC03_INBOX_CANCEL_FIXTURE="1", DC03_ASYNC_RESULT_STATUS_TOKEN=control,
                        DC03_SHORT_DECISION_LEASE="0"):
            _, port = boot()
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+3;"))
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="interrupted", invocationId="original-credit",
                        requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())

        def wire(**change):
            return json.dumps(dict(identity=dict(identity, **change), amount=7, expiresAt=expiry))

        status, pending = request(port, "/async/accept", wire(), token)
        expect(status, 202)
        receipt = json.loads(pending)["receiptId"]
        if mode == "drain":
            # The handler awaits cancellation after UPDATE ledger. Require a new claim
            # attempt before sending stop, well before the original grant or idle timeout.
            end = time.monotonic() + 7
            while sql("SELECT is_called FROM retry_seen;") != "t":
                assert time.monotonic() < end, "shortened lease did not release the suspended handler"
                time.sleep(.025)
            expect(sql("SET lock_timeout='1s'; SELECT owner_until<=clock_timestamp() FROM nd_async_inbox FOR UPDATE;"), "t")
        expect(request(port, "/fixture/inbox-worker/stop", "{}", control), (200, b"stopped"))
        expect(sql("SELECT last_value,is_called FROM effect_seen;"), "1|t")
        expect(sql("SELECT balance,applies FROM ledger FOR UPDATE NOWAIT;"), "0|0")
        expect(sql("SELECT is_called FROM sink_attempt;"), "f")
        expect(sql("SELECT count(*) FROM fixture_result_intent;"), "0")
        expect(sql("SELECT receipt_id,result IS NULL,rejection IS NULL,owner_token IS NOT NULL "
                   "FROM nd_async_inbox FOR UPDATE NOWAIT;"), f"{receipt}|t|t|{'t' if deciding else 'f'}")
        if mode == "drain":
            sql("DROP TRIGGER park_retry ON nd_async_inbox; DROP TRIGGER drain_grant ON nd_async_inbox;")
        sql("SELECT pg_sleep_until(to_timestamp(:expiry));", expiry=expiry)
        expect(request(port, "/async/accept", wire(), token), (202, pending))
        for expired in (wire(messageId="late-alias"), wire(messageId="late", invocationId="late-credit")):
            expect(request(port, "/async/accept", expired, token), (410, b"EXPIRED"))
            expect(request(port, "/async/result", expired, token), (404, b"UNKNOWN"))
        _, successor = boot()
        if mode == "shutdown":
            expect(sql("SELECT owner_until>clock_timestamp() FROM nd_async_inbox;"), "t")
            expect(request(successor, "/async/result", wire(), token), (202, pending))
            sql("UPDATE nd_async_inbox SET owner_until=clock_timestamp()-interval '1 second';")
        end = time.monotonic() + 7
        while True:
            status, body = request(successor, "/async/result", wire(), token)
            if status == 200:
                break
            expect((status, body), (202, pending))
            assert time.monotonic() < end, "replacement did not complete the accepted invocation"
            time.sleep(.025)
        terminal = dict(json.loads(pending), state="SUCCEEDED", result="credited:7")
        expect(json.loads(body), terminal)
        expect(request(port, "/async/accept", wire(), token), (200, body))
        expect(sql("SELECT receipt_id,owner_token IS NULL,owner_until IS NULL FROM nd_async_inbox;"), f"{receipt}|t|t")
        expect(sql("SELECT last_value FROM effect_seen;"), "2")
        expect(sql("SELECT last_value,is_called FROM sink_attempt;"), "1|t")
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(json.loads(sql("SELECT receipt FROM fixture_result_intent;")), terminal)
        print(f"DC-05/DC-17 {mode} PASS: interrupted effect rolled back; original receipt alone settled after expiry")


def grant_rollback(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        # Sequences witness attempts across rollbacks; the log must contain committed grants only.
        sql("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE fixture_result_intent(receipt_id uuid PRIMARY KEY,receipt jsonb NOT NULL);
            CREATE TABLE grant_log(attempt bigint PRIMARY KEY, token uuid NOT NULL);
            CREATE SEQUENCE grant_attempt;
            CREATE SEQUENCE effect_attempt;
            CREATE FUNCTION intercept_grant() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE n bigint := nextval('grant_attempt');
            BEGIN
                INSERT INTO grant_log VALUES (n,NEW.owner_token);
                IF n=1 THEN RETURN NULL; END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER intercept_grant BEFORE UPDATE OF owner_token ON nd_async_inbox
                FOR EACH ROW WHEN (NEW.owner_token IS NOT NULL) EXECUTE FUNCTION intercept_grant();
            CREATE FUNCTION expire_grant() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF currval('grant_attempt')=2 THEN
                    UPDATE nd_async_inbox SET owner_until=clock_timestamp()-interval '1 second'
                    WHERE receipt_id=NEW.receipt_id;
                END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER expire_grant AFTER UPDATE ON nd_async_inbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.owner_token IS NOT NULL AND NEW.owner_token IS DISTINCT FROM OLD.owner_token)
                EXECUTE FUNCTION expire_grant();
            CREATE FUNCTION intercept_effect() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF nextval('effect_attempt')=1 THEN
                    UPDATE nd_async_inbox SET owner_until=clock_timestamp()-interval '1 second';
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER intercept_effect AFTER UPDATE ON ledger FOR EACH ROW EXECUTE FUNCTION intercept_effect();
        """)
        witness_sink(sql)
        with patch.dict(os.environ, DC03_SHORT_DECISION_LEASE="0"):
            worker, port = start(stack, binary, "receiver", uri, token, async_inbox=True,
                                 async_reject=True, async_terminal_intent=True)
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="grant", invocationId="grant-credit",
                        requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
        wire = json.dumps(dict(identity=identity, amount=7,
                               expiresAt=int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+120;"))))
        status, pending = request(port, "/async/accept", wire, token)
        expect(status, 202)
        receipt = json.loads(pending)["receiptId"]
        end = time.monotonic() + 8
        while sql("SELECT is_called FROM effect_attempt;") != "t":
            assert time.monotonic() < end, "worker did not retry the rolled-back grants"
            time.sleep(.025)
        # Wait on the worker's row lock before inspecting the failed effect.
        expect(sql("""SET lock_timeout='2s';
            SELECT receipt_id,owner_until>clock_timestamp(),result IS NULL,rejection IS NULL
            FROM nd_async_inbox FOR UPDATE;"""), f"{receipt}|t|t|t")
        expect(sql("SELECT attempt FROM grant_log;"), "3")
        expect(sql("SELECT is_called FROM sink_attempt;"), "f")
        expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(request(port, "/async/result", wire, token), (202, pending))
        sql("UPDATE nd_async_inbox SET owner_until=clock_timestamp()-interval '1 second';")
        end = time.monotonic() + 8
        while True:
            status, body = request(port, "/async/result", wire, token)
            if status == 200:
                break
            expect((status, body), (202, pending))
            assert time.monotonic() < end, "original receipt did not recover"
            time.sleep(.025)
        expect(worker.poll(), None)
        expect(json.loads(body), dict(json.loads(pending), state="SUCCEEDED", result="credited:7"))
        expect(sql("SELECT string_agg(attempt::text,',' ORDER BY attempt),count(DISTINCT token) FROM grant_log;"), "3,4|2")
        expect(sql("SELECT last_value FROM effect_attempt;"), "2")
        expect(sql("SELECT last_value,is_called FROM sink_attempt;"), "1|t")
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(json.loads(sql("SELECT receipt FROM fixture_result_intent;")), json.loads(body))
        print("DC-42/DC-54 PASS: suppressed and expired grants rolled back; only the live retry entered the sink")


def decision_deadline(binary, shortened=False, during_sink=False):
    for amount in (7, 13):
        with ExitStack() as stack:
            uri, sql = stack.enter_context(database("receiver"))
            sql("""
                CREATE TABLE receipt_gate(id integer PRIMARY KEY);
                INSERT INTO receipt_gate VALUES (1);
                CREATE TABLE fixture_result_intent(receipt_id uuid PRIMARY KEY,receipt jsonb NOT NULL);
                CREATE SEQUENCE crossed;
                CREATE FUNCTION hold_decision() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.owner_token IS NOT NULL THEN
                        IF OLD.owner_token IS NOT NULL THEN RETURN NULL; END IF;
                    ELSIF OLD.owner_token IS NOT NULL THEN
                        PERFORM pg_sleep_until(OLD.owner_until + interval '10 milliseconds');
                        PERFORM nextval('crossed');
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER hold_decision BEFORE UPDATE OF owner_token ON nd_async_inbox
                    FOR EACH ROW EXECUTE FUNCTION hold_decision();
            """)
            if during_sink:
                # The sink runs after the worker has locked the deadline. The old
                # terminal predicate accepted any shorter live deadline and then
                # checked the original, longer one after hold_decision returned.
                sql("""
                    CREATE FUNCTION shorten_in_sink() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE nd_async_inbox SET owner_until=clock_timestamp()+interval '1 second'
                        WHERE receipt_id=NEW.receipt_id AND owner_until>clock_timestamp()+interval '20 seconds';
                        IF NOT FOUND THEN RAISE EXCEPTION 'expected live grant'; END IF;
                        PERFORM nextval('crossed');
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER shorten_in_sink AFTER INSERT ON fixture_result_intent
                        FOR EACH ROW EXECUTE FUNCTION shorten_in_sink();
                """)
            if shortened:
                # Shorten at claim commit, after the worker has verified its original grant.
                sql("""
                    CREATE FUNCTION shorten_decision() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE nd_async_inbox SET owner_until=clock_timestamp()+interval '1 second'
                        WHERE receipt_id=NEW.receipt_id AND owner_token=NEW.owner_token
                          AND owner_until>clock_timestamp()+interval '20 seconds';
                        IF NOT FOUND THEN RAISE EXCEPTION 'long lease not found'; END IF;
                        RETURN NEW;
                    END $$;
                    CREATE CONSTRAINT TRIGGER shorten_decision AFTER UPDATE ON nd_async_inbox
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                        WHEN (OLD.owner_token IS NULL AND NEW.owner_token IS NOT NULL)
                        EXECUTE FUNCTION shorten_decision();
                """)
            token = secrets.token_hex(32)
            identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                            messageId="decision-timeout", invocationId="credit-timeout",
                            requestDigest=hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest())
            wire = json.dumps(dict(identity=identity, amount=amount,
                                   expiresAt=int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+120;"))))

            def boot():
                return start(stack, binary, "receiver", uri, token, async_inbox=True,
                             async_reject=True, async_terminal_intent=True)

            with patch.dict(os.environ, DC03_SHORT_DECISION_LEASE="0" if shortened or during_sink else "1"):
                worker, port = boot()
            status, pending = request(port, "/async/accept", wire, token)
            expect(status, 202)
            receipt = json.loads(pending)["receiptId"]
            end = time.monotonic() + 10
            # A sequence survives rollback; the row lock waits for the original decision to finish.
            while sql("SELECT is_called FROM crossed;") != "t":
                assert time.monotonic() < end, "terminal update never crossed the lease"
                time.sleep(.025)
            expect(sql("SELECT receipt_id,owner_until<=clock_timestamp(),result IS NULL,rejection IS NULL "
                       "FROM nd_async_inbox FOR UPDATE;"), f"{receipt}|{'f' if during_sink else 't'}|t|t")
            expect(request(port, "/async/result", wire, token), (202, pending))
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(sql("SELECT count(*) FROM fixture_result_intent;"), "0")
            stop(worker)
            sql("DROP TRIGGER hold_decision ON nd_async_inbox;")
            if during_sink:
                sql("""
                    DROP TRIGGER shorten_in_sink ON fixture_result_intent;
                    UPDATE nd_async_inbox SET owner_until=clock_timestamp()-interval '1 second';
                """)
            if shortened:
                sql("DROP TRIGGER shorten_decision ON nd_async_inbox;")
            _, port = boot()
            end = time.monotonic() + 10
            while True:
                status, body = request(port, "/async/result", wire, token)
                if status == 200:
                    break
                expect((status, body), (202, pending))
                assert time.monotonic() < end, "successor did not settle the original receipt"
                time.sleep(.025)
            terminal = json.loads(body)
            expect(terminal["receiptId"], receipt)
            expect(terminal["state"], "FAILED" if amount == 13 else "SUCCEEDED")
            if amount == 13:
                expect(terminal["rejection"], "CREDIT_POLICY")
            else:
                expect(terminal["result"], "credited:7")
            expect(request(port, "/async/accept", wire, token), (200, body))
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0" if amount == 13 else "7|1")
            expect(sql("SELECT receipt_id FROM fixture_result_intent;"), receipt)
            expect(json.loads(sql("SELECT receipt FROM fixture_result_intent;")), terminal)
            print("DC-14/DC-26 Inbox decision lease PASS:", "sink" if during_sink else "shortened" if shortened else "original",
                  terminal["state"], "one original receipt")


def fan_out_targets(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1),(2);")
        token = secrets.token_hex(32)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+120;"))

        def boot(target, rejects, gate):
            return start(stack, binary, "receiver", uri, token, target=target, async_inbox=True,
                         async_reject=rejects, async_receipt_gate=gate)

        def wire(target, message="fan-out-original", amount=13):
            identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target=target,
                            messageId=message, invocationId="fan-out-shared",
                            requestDigest=hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest())
            return json.dumps(dict(identity=identity, amount=amount, expiresAt=expiry))

        def result(port, body):
            return request(port, "/async/result", body, token)

        def terminal(port, body):
            end = time.monotonic() + 8
            while True:
                status, response = result(port, body)
                if status == 200:
                    return response
                expect(status, 202)
                assert time.monotonic() < end, "target never completed"
                time.sleep(.025)

        left, right = wire("ledger-a"), wire("ledger-b")
        with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM receipt_gate WHERE id=1 FOR UPDATE;", "target A startup") as waiting:
            first, port_a = boot("ledger-a", False, 1)
            waiting(1)
            status, pending_a = request(port_a, "/async/accept", left, token)
            expect(status, 202)
            second, port_b = boot("ledger-b", True, 2)
            expect(request(port_b, "/async/accept", right, token)[0], 202)
            failed = terminal(port_b, right)
            failed_view = json.loads(failed)
            expect((failed_view["state"], failed_view["rejection"]), ("FAILED", "CREDIT_POLICY"))
            expect(result(port_a, left), (202, pending_a))
            assert failed_view["receiptId"] != json.loads(pending_a)["receiptId"]
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(request(port_b, "/async/accept", right, token), (200, failed))
            expect(request(port_b, "/async/accept", wire("ledger-b", amount=14), token), (409, b"ID_CONFLICT"))
            expect(result(port_a, right)[0], 400)

        success = terminal(port_a, left)
        expect(json.loads(success), dict(json.loads(pending_a), state="SUCCEEDED", result="credited:13"))
        stop(first)
        stop(second)
        _, port_a = boot("ledger-a", False, 1)
        _, port_b = boot("ledger-b", True, 2)
        for port, original, target, original_result in ((port_a, left, "ledger-a", success), (port_b, right, "ledger-b", failed)):
            expect(request(port, "/async/accept", original, token), (200, original_result))
            status, alias = request(port, "/async/accept", wire(target, "fan-out-alias"), token)
            expect(status, 200)
            expect(result(port, wire(target, "fan-out-alias")), (200, alias))
            original_view, alias_view = json.loads(original_result), json.loads(alias)
            for field in ("state", "result", "rejection"):
                expect(alias_view.get(field), original_view.get(field))
            expect(alias_view["identity"], dict(original_view["identity"], messageId="fan-out-alias"))
        expect(sql("SELECT balance,applies FROM ledger;"), "13|1")
        expect(sql("SELECT count(*) FROM nd_async_inbox WHERE canonical_message_id IS NULL;"), "2")
        print("DC-30 Inbox PASS: distinct consumers share invocation, failed-first terminal, stable replay after restart")


def native(binary):
    with database("receiver") as (uri, sql):
        for migration in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql",
                          "V037__callback_inbox_trace.sql", "V044__async_inbox_result_binding.sql",
                          "V045__async_inbox_result_terminal_fence.sql", "V048__async_result_reservation_capacity.sql",
                          "V057__async_result_outstanding_pool.sql"):
            sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        sql("""
            INSERT INTO nd_async_result_pool VALUES ('single',1);
            INSERT INTO nd_async_result_pool_member VALUES ('reserved-boundary','local','sender','receiver','single');
            CREATE FUNCTION fixture_deferred_committed_change() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_dc03_inbox SET receipt_id=gen_random_uuid() WHERE receipt_id=NEW.receipt_id;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER fixture_committed_at_commit AFTER INSERT ON nd_dc03_inbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.namespace='prepared-sync' AND NEW.message_id='defer-sync')
                EXECUTE FUNCTION fixture_deferred_committed_change();
            CREATE TABLE joined_writes(kind text NOT NULL, tx xid8 NOT NULL DEFAULT pg_current_xact_id());
            -- A SAVEPOINT gives the inserted tuple its own xmin. Capture both that exact
            -- tuple and the top-level transaction at INSERT, before either ledger write.
            CREATE TABLE sync_insert_witness(receipt uuid PRIMARY KEY, writer xid NOT NULL, tx xid8 NOT NULL);
            CREATE FUNCTION witness_sync_insert() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO sync_insert_witness VALUES (NEW.receipt_id, NEW.xmin, pg_current_xact_id());
                RETURN NULL;
            END $$;
            CREATE TRIGGER witness_sync_insert AFTER INSERT ON nd_dc03_inbox FOR EACH ROW
                WHEN (NEW.namespace='prepared-sync' AND NEW.message_id='original')
                EXECUTE FUNCTION witness_sync_insert();
            -- Immediate sequences survive rollback. The deferred one must stay untouched
            -- even if a later validation or the transaction runner would also abort.
            CREATE SEQUENCE sync_after_catch;
            CREATE SEQUENCE async_conflict;
            CREATE SEQUENCE result_sink_write;
            CREATE SEQUENCE doomed_inbox_flush;
            CREATE TABLE inbox_exit_probe(kind text PRIMARY KEY);
            CREATE FUNCTION witness_inbox_exit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.kind <> 'result-3' THEN
                    PERFORM nextval('doomed_inbox_flush');
                    RAISE EXCEPTION 'unexpected deferred Inbox write: %', NEW.kind;
                END IF;
                INSERT INTO joined_writes(kind) VALUES (NEW.kind);
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER witness_inbox_exit AFTER INSERT ON inbox_exit_probe
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION witness_inbox_exit();
            CREATE FUNCTION witness_caught_inbox_write() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                -- The nested sync credit and the post-catch credit run in one transaction.
                -- Exclude the separate deferred alias corruption case, which also credits twice.
                IF NEW.applies <> OLD.applies AND EXISTS (
                    SELECT FROM nd_dc03_inbox i JOIN sync_insert_witness w ON w.receipt=i.receipt_id
                    WHERE i.namespace='prepared-sync' AND i.message_id='original'
                        AND i.xmin=w.writer AND w.tx=pg_current_xact_id()
                ) AND NOT EXISTS (
                    SELECT FROM nd_dc03_inbox WHERE namespace='prepared-sync' AND message_id='defer-sync'
                ) THEN
                    IF current_setting('fixture.sync_credit',true)='seen' THEN
                        PERFORM nextval('sync_after_catch');
                        INSERT INTO inbox_exit_probe VALUES ('sync');
                    END IF;
                    PERFORM set_config('fixture.sync_credit','seen',true);
                END IF;
                -- Same receipt: caught invalid RESULT then valid enqueue, cancelled sink,
                -- finally a successful retry. Each sink writes the ledger after enqueue.
                IF NEW.balance <> OLD.balance AND EXISTS (
                    SELECT FROM nd_async_result_outbox WHERE namespace='inbox-boundary'
                        AND xmin=pg_current_xact_id()::xid
                ) THEN
                    INSERT INTO inbox_exit_probe VALUES ('result-'||nextval('result_sink_write'));
                END IF;
                RETURN NULL;
            END $$;
            CREATE TRIGGER witness_caught_inbox_write AFTER UPDATE ON ledger
                FOR EACH ROW EXECUTE FUNCTION witness_caught_inbox_write();
            -- BEFORE INSERT also runs for the conflicting ON CONFLICT DO NOTHING attempt.
            CREATE FUNCTION witness_async_conflict() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('async_conflict');
                INSERT INTO inbox_exit_probe VALUES ('async');
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_async_conflict BEFORE INSERT ON nd_async_inbox
                FOR EACH ROW WHEN (NEW.namespace='prepared-boundary' AND NEW.message_id='prepared'
                    AND NEW.payload='changed') EXECUTE FUNCTION witness_async_conflict();
            CREATE FUNCTION witness_joined_credit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN INSERT INTO joined_writes(kind) VALUES ('credit'); RETURN NEW; END $$;
            CREATE TRIGGER witness_joined_credit AFTER UPDATE OF balance ON ledger
                FOR EACH ROW EXECUTE FUNCTION witness_joined_credit();
            CREATE FUNCTION fixture_deferred_inbox_change() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_OP='INSERT' THEN
                    INSERT INTO joined_writes(kind) VALUES (NEW.message_id);
                END IF;
                IF NEW.result = 'defer-terminal' THEN
                    UPDATE nd_async_inbox SET result='changed' WHERE receipt_id=NEW.receipt_id;
                ELSIF NEW.result = 'defer-result' THEN
                    UPDATE nd_async_result_outbox SET next_attempt_at=next_attempt_at+interval '1 hour'
                    WHERE receipt_id=NEW.receipt_id;
                ELSIF NEW.payload = 'defer-accept' OR (NEW.payload = 'payload' AND NEW.owner_token IS NOT NULL) THEN
                    UPDATE nd_async_inbox SET payload='changed' WHERE receipt_id=NEW.receipt_id;
                END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER fixture_inbox_at_commit AFTER INSERT OR UPDATE ON nd_async_inbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.namespace='prepared-boundary')
                EXECUTE FUNCTION fixture_deferred_inbox_change();
        """)
        result = subprocess.run([str(binary), "--ktest_filter=*InboxTransactionPostgresTest*", "--ktest_logger=GTEST"],
                                env=dict(os.environ, NETON_INBOX_TEST_URI=uri), text=True, capture_output=True, timeout=60)
        print(result.stdout, end="")
        result.check_returncode()
        expect(sql("SELECT last_value,is_called FROM sync_after_catch;"), "1|t")
        expect(sql("SELECT count(*) FROM sync_insert_witness;"), "1")
        expect(sql("SELECT last_value,is_called FROM async_conflict;"), "1|t")
        expect(sql("SELECT last_value,is_called FROM result_sink_write;"), "3|t")
        expect(sql("SELECT is_called FROM doomed_inbox_flush;"), "f")
        expect(sql("SELECT kind FROM inbox_exit_probe;"), "result-3")
        expect(sql("SELECT kind FROM joined_writes WHERE kind LIKE 'result-%';"), "result-3")
        # Only the committed prepared pair survives. Both rows and the owner credit share one physical transaction.
        expect(sql("""
            SELECT count(*),count(DISTINCT tx),count(DISTINCT kind),
                   count(*) FILTER (WHERE EXISTS (SELECT FROM joined_writes c WHERE c.kind='credit' AND c.tx=i.tx))
            FROM joined_writes i WHERE kind IN ('prepared','prepared-alias');
        """), "2|1|2|2")
        for marker in ("NETON_INBOX_POSTGRES_COMMITTED_EXECUTED", "NETON_INBOX_POSTGRES_ASYNC_EXECUTED",
                       "NETON_INBOX_POSTGRES_PREPARED_COMMITTED_EXECUTED",
                       "NETON_INBOX_POSTGRES_PREPARED_RECOVERY_EXECUTED",
                       "NETON_INBOX_POSTGRES_RESERVATION_EXECUTED", "NETON_INBOX_POSTGRES_EXIT_LEASE_EXECUTED",
                       "[  PASSED  ] 4 tests."):
            expect(marker in result.stdout.splitlines(), True)

        # The shared pool has room for 257. It must be the original scope's
        # 256-slot limit, not a pool rejection, that rolls the outer transaction back.
        sql("""
            INSERT INTO nd_async_result_pool VALUES ('bridge',257);
            INSERT INTO nd_async_result_pool_member VALUES ('bridge-reserve','local','sender','receiver','bridge');
            INSERT INTO nd_async_result_pool VALUES ('stop',1);
            INSERT INTO nd_async_result_pool_member VALUES ('bridge-stop','local','sender','receiver','stop');
            -- Sequence advances survive rollback. Only the replacement may attempt the terminal UPDATE.
            CREATE SEQUENCE stop_terminal_attempt;
            CREATE FUNCTION witness_stop_terminal() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('stop_terminal_attempt');
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_stop_terminal BEFORE UPDATE OF result,rejection ON nd_async_inbox
                FOR EACH ROW WHEN (NEW.namespace='bridge-stop' AND (NEW.result IS NOT NULL OR NEW.rejection IS NOT NULL))
                EXECUTE FUNCTION witness_stop_terminal();
            CREATE SEQUENCE bridge_witness;
            CREATE FUNCTION bridge_late_write() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE mode text := current_setting('fixture.reservation');
            BEGIN
                IF mode='premature' THEN
                    INSERT INTO nd_async_result_outbox(receipt_id,namespace,tenant,source_id,target_id,wire,send_until)
                    VALUES (NEW.receipt_id,NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id,
                            jsonb_build_object('operationId',NEW.result_operation_id)::text,NEW.result_send_until);
                ELSIF mode IN ('overflow','exact') THEN
                    INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,
                                               digest,accept_until,payload,result_operation_id,result_send_until,received_at)
                    SELECT NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id,'filler-'||n,'filler-'||n,
                           NEW.digest,NEW.accept_until,NEW.payload,gen_random_uuid(),NEW.result_send_until,
                           NEW.received_at+interval '1 second'
                    FROM generate_series(1,CASE WHEN mode='overflow' THEN 256 ELSE 255 END) n;
                ELSE
                    RAISE EXCEPTION 'unexpected bridge mode';
                END IF;
                PERFORM nextval('bridge_witness');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER bridge_late_write AFTER INSERT ON nd_async_inbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.namespace='bridge-reserve' AND NEW.message_id='original')
                EXECUTE FUNCTION bridge_late_write();
            CREATE TABLE bridge_replay_fault(mode text PRIMARY KEY);
            CREATE SEQUENCE bridge_replay_witness;
            CREATE FUNCTION bridge_replay_change() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE original nd_async_inbox%ROWTYPE;
            BEGIN
                SELECT * INTO STRICT original FROM nd_async_inbox
                    WHERE namespace='bridge-reserve' AND message_id='original';
                IF NEW.mode='overflow' THEN
                    INSERT INTO nd_async_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,
                                               digest,accept_until,payload,result_operation_id,result_send_until)
                    VALUES (original.namespace,original.tenant,original.source_id,original.target_id,'extra','extra',
                            original.digest,original.accept_until,original.payload,gen_random_uuid(),original.result_send_until);
                ELSIF NEW.mode='released' THEN
                    INSERT INTO nd_async_result_outbox(receipt_id,namespace,tenant,source_id,target_id,wire,send_until)
                    VALUES (original.receipt_id,original.namespace,original.tenant,original.source_id,original.target_id,
                            jsonb_build_object('operationId',original.result_operation_id)::text,original.result_send_until);
                    UPDATE nd_async_result_outbox SET state='CONFIRMED' WHERE receipt_id=original.receipt_id;
                    IF EXISTS (SELECT FROM nd_async_result_pool_charge WHERE receipt_id=original.receipt_id) THEN
                        RAISE EXCEPTION 'premature confirmation did not release the charge';
                    END IF;
                ELSIF NEW.mode='trace' THEN
                    UPDATE nd_async_inbox SET receiver_trace_id=repeat('a',32),receiver_parent_span_id=repeat('b',16)
                        WHERE receipt_id=original.receipt_id;
                ELSIF NEW.mode='terminal' THEN
                    UPDATE nd_async_inbox SET result='replaced' WHERE receipt_id=original.receipt_id AND result='credited';
                ELSE
                    RAISE EXCEPTION 'unexpected replay fault';
                END IF;
                IF NOT FOUND THEN RAISE EXCEPTION 'replay fault missed original'; END IF;
                PERFORM nextval('bridge_replay_witness');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER bridge_replay_change AFTER INSERT ON bridge_replay_fault
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bridge_replay_change();
        """)
        bridge = subprocess.run([str(binary), "--ktest_filter=*AsyncInboxReservationPostgresTest*", "--ktest_logger=GTEST"],
                                env=dict(os.environ, NETON_INBOX_TEST_URI=uri), text=True, capture_output=True, timeout=60)
        print(bridge.stdout, end="")
        bridge.check_returncode()
        expect("NETON_INBOX_RESERVATION_EXIT_EXECUTED" in bridge.stdout.splitlines(), True)
        expect("NETON_INBOX_REPLAY_EXIT_EXECUTED" in bridge.stdout.splitlines(), True)
        expect(sql("SELECT last_value,is_called FROM bridge_replay_witness;"), "4|t")
        expect(sql("SELECT count(*) FROM bridge_replay_fault;"), "0")
        expect("NETON_INBOX_RESULT_STOP_RECOVERY_EXECUTED" in bridge.stdout.splitlines(), True)
        expect([line for line in bridge.stdout.splitlines() if line.startswith("[  PASSED  ]")],
               ["[  PASSED  ] 2 tests."])
        expect(sql("SELECT last_value,is_called FROM stop_terminal_attempt;"), "1|t")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--native-tests", type=Path)
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    worker_recovers_in_place(binary)
    worker_fairness(binary)
    for phase in ("effect", "sink"):
        unfinished_child(binary, phase)
    grant_rollback(binary)
    for mode in ("row-lock", "shutdown", "drain"):
        interrupted_effect(binary, mode)
    decision_deadline(binary)
    decision_deadline(binary, shortened=True)
    decision_deadline(binary, during_sink=True)
    fan_out_targets(binary)
    suppressed_join(binary)
    async_insert_effects(binary)
    run(binary)
    for async_profile in (False, True):
        deadline_on_insert(binary, async_profile)
    if args.native_tests:
        native(args.native_tests.resolve(strict=True))

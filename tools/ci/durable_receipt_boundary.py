"""Real Neton HTTP and PostgreSQL acceptance for authoritative receipts and nested rollback."""
import argparse
import hashlib
import json
import secrets
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import _hold_fixture_lock, database, expect, hold_table, install_target_timeout_checks, request, start, stop


def bounded_admission(binary, async_profile):
    with ExitStack() as stack, ThreadPoolExecutor(1) as executor:
        uri, sql = stack.enter_context(database("receiver"))
        sql("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE receipt_outbox(message_id text PRIMARY KEY);
            ALTER DATABASE :"DBNAME" SET lock_timeout = 0;
            ALTER DATABASE :"DBNAME" SET statement_timeout = 0;
        """)
        table = "nd_async_inbox" if async_profile else "nd_dc03_inbox"
        if async_profile:
            install_target_timeout_checks(sql, table)
            sql("""
                CREATE FUNCTION block_accept() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM id FROM ledger WHERE id=1 FOR UPDATE;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER wait_before_accept BEFORE INSERT ON nd_async_inbox
                    FOR EACH ROW EXECUTE FUNCTION block_accept();
            """)
        token = secrets.token_hex(32)
        _, port = start(stack, binary, "receiver", uri, token, async_inbox=async_profile)
        wire = json.dumps(dict(identity=dict(protocolVersion=1, namespace="dc03", tenant="local",
            source="orders", target="ledger", messageId="bounded", invocationId="bounded",
            requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest()), amount=7,
            expiresAt=int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint + 3600;"))))
        send, lookup = ("/async/accept", "/async/result") if async_profile else ("/receive", "/lookup")
        with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM ledger WHERE id=1 FOR UPDATE;", "credit") as blocked:
            paths = [send] if async_profile else ["/nested", send]
            for path in paths:
                pending = executor.submit(request, port, path, wire, token)
                blocked(1)
                expect(pending.result(timeout=3 if async_profile else 7), (503, b"INBOX_LOCK_TIMEOUT"))
                expect(request(port, lookup, wire, token), (404, b"UNKNOWN"))
                expect(sql(f"SELECT count(*) FROM {table};"), "0")
                expect(sql("SELECT count(*) FROM receipt_outbox;"), "0")
                expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
        status, body = request(port, send, wire, token)
        expect(status, 202 if async_profile else 200)
        original = json.loads(body)
        deadline = time.monotonic() + 10
        while True:
            status, body = request(port, lookup, wire, token)
            expect(json.loads(body)["receiptId"], original["receiptId"])
            if status == 200:
                break
            expect(status, 202)
            if time.monotonic() >= deadline:
                raise AssertionError("no terminal Inbox result after releasing the ledger")
            time.sleep(.02)
        expect(request(port, send, wire, token), (200, body))
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sql(f"SELECT count(*) FROM {table};"), "1")
        print(f"DC-42 {table} PASS: bounded wait, no premature receipt, one effect after retry")


def run(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        uri, sql = stack.enter_context(database("receiver"))
        foreign, foreign_sql = stack.enter_context(database("receiver"))
        sql("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
            CREATE TABLE receipt_outbox(message_id text PRIMARY KEY);
        """)
        receiver, port = start(stack, binary, "receiver", uri, token, receipt_foreign_db=foreign)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint + 3600;"))

        def credit(message_id, amount=7, expires_at=expiry, **identity_changes):
            return json.dumps({"identity": {
                "protocolVersion": 1, "namespace": "dc03", "tenant": "local", "source": "orders",
                "target": "ledger", "messageId": message_id, "invocationId": message_id,
                "requestDigest": hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest(),
                **identity_changes,
            }, "amount": amount, "expiresAt": expires_at}).encode()

        def call(path, body, credential=token):
            return request(port, path, body, credential)

        def untouched():
            expect(sql("SELECT count(*) FROM nd_dc03_inbox;"), "0")
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(sql("SELECT count(*) FROM receipt_outbox;"), "0")

        wire = credit("nested")
        sql("""
            CREATE SEQUENCE child_effect;
            CREATE SEQUENCE child_outbox;
            CREATE SEQUENCE child_flush;
            CREATE FUNCTION child_witness() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval(TG_ARGV[0]::regclass); RETURN NULL; END $$;
            CREATE TRIGGER child_effect AFTER UPDATE ON ledger
                FOR EACH ROW EXECUTE FUNCTION child_witness('child_effect');
            CREATE TRIGGER child_outbox AFTER INSERT ON receipt_outbox
                FOR EACH ROW EXECUTE FUNCTION child_witness('child_outbox');
            CREATE CONSTRAINT TRIGGER child_flush AFTER INSERT ON nd_dc03_inbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION child_witness('child_flush');
        """)
        for phase, seen in (("guard", "1|f|f|f"), ("effect", "1|t|f|f"), ("owner", "2|t|t|f")):
            expect(call("/unfinished-" + phase, wire), (409, b"UNFINISHED_CHILD"))
            expect(sql("""SELECT e.last_value,e.is_called,o.is_called,f.is_called
                          FROM child_effect e,child_outbox o,child_flush f;"""), seen)
            expect(call("/lookup", wire), (404, b"UNKNOWN"))
            untouched()
        sql("""
            DROP TRIGGER child_effect ON ledger;
            DROP TRIGGER child_outbox ON receipt_outbox;
            DROP TRIGGER child_flush ON nd_dc03_inbox;
            DROP FUNCTION child_witness();
        """)
        print("DC-54 Inbox PASS: unfinished guard, effect and owner abort before deferred flush")
        expect(call("/caught-effect", wire), (409, b"ROLLED_BACK"))
        expect(call("/lookup", wire), (404, b"UNKNOWN"))
        untouched()
        print("DC-54 Inbox PASS: caught effect failure rolls back the receipt, ledger and subsequent outer write")
        sql("""
            CREATE SEQUENCE altered_receipt;
            CREATE SEQUENCE outer_write;
            CREATE FUNCTION damage_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_ARGV[0]='replace' THEN
                    UPDATE nd_dc03_inbox SET receipt_id=gen_random_uuid() WHERE message_id='nested';
                ELSIF TG_ARGV[0]='remove' THEN
                    DELETE FROM nd_dc03_inbox WHERE message_id='nested';
                ELSE
                    UPDATE nd_dc03_inbox SET digest=repeat('b',64) WHERE message_id='nested';
                END IF;
                IF NOT FOUND THEN RAISE EXCEPTION 'receipt not found'; END IF;
                PERFORM nextval('altered_receipt');
                RETURN NEW;
            END $$;
            CREATE FUNCTION witness_outer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('outer_write');
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_outer AFTER INSERT ON receipt_outbox
                FOR EACH ROW EXECUTE FUNCTION witness_outer();
        """)
        for phase, table, event in (("insert", "nd_dc03_inbox", "INSERT"), ("effect", "ledger", "UPDATE")):
            for mode in ("replace", "remove", "digest"):
                sql(f"""
                    CREATE TRIGGER damage_receipt AFTER {event} ON {table}
                    FOR EACH ROW EXECUTE FUNCTION damage_receipt(:'mode');
                """, mode=mode)
                for path in ("/receive", "/caught-receipt"):
                    sql("ALTER SEQUENCE altered_receipt RESTART; ALTER SEQUENCE outer_write RESTART;")
                    expect(call(path, wire), (503, b"UNKNOWN"))
                    expect(sql("SELECT is_called FROM altered_receipt;"), "t")
                    expect(sql("SELECT is_called FROM outer_write;"), "t" if path == "/caught-receipt" else "f")
                    expect(call("/lookup", wire), (404, b"UNKNOWN"))
                    untouched()
                sql(f"DROP TRIGGER damage_receipt ON {table};")
            print(f"DC-54 Inbox {phase} PASS: replaced, removed and changed receipts abort standalone and caught JOIN")
        sql("DROP TRIGGER witness_outer ON receipt_outbox;")
        expect(call("/nested-ack", wire), (409, b"WRONG_TRANSACTION"))
        expect(call("/unprepared", wire), (409, b"WRONG_TRANSACTION"))
        untouched()
        expect(call("/no-transaction", wire), (409, b"WRONG_TRANSACTION"))
        expect(call("/foreign-transaction", wire), (409, b"WRONG_TRANSACTION"))
        expect(call("/different-session", wire), (409, b"WRONG_TRANSACTION"))
        expect(foreign_sql("SELECT count(*) FROM nd_dc03_inbox;"), "0")
        expect(foreign_sql("SELECT balance,applies FROM ledger;"), "0|0")
        untouched()
        with ThreadPoolExecutor(max_workers=1) as executor:
            with hold_table(sql, "receipt_gate") as blocked:
                pending = executor.submit(call, "/nested", wire)
                blocked(1)
                expect(pending.done(), False)
                expect(call("/lookup", wire), (404, b"UNKNOWN"))
                untouched()
            expect(pending.result(), (409, b"ROLLED_BACK"))
        expect(call("/lookup", wire), (404, b"UNKNOWN"))
        untouched()

        # Do not read the response. Kill the receiver only after an independent SQL connection proves commit.
        with socket.create_connection(("127.0.0.1", port), timeout=10) as connection:
            connection.sendall((f"POST /receive HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {token}\r\n"
                                f"Content-Type: application/json\r\nContent-Length: {len(wire)}\r\n\r\n").encode() + wire)
            deadline = time.monotonic() + 7
            while time.monotonic() < deadline:
                receipt_id = sql("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id='nested';")
                if receipt_id:
                    break
            else:
                raise AssertionError("receiver did not commit")
            expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
            stop(receiver)

        _, port = start(stack, binary, "receiver", uri, token)
        status, receipt = call("/lookup", wire)
        expect(status, 200)
        expect(json.loads(receipt), {"identity": json.loads(wire)["identity"], "receiptId": receipt_id,
                                    "state": "SUCCEEDED", "resultVersion": 1})
        expect(call("/lookup", wire, "invalid"), (401, b"unauthorized"))
        expect(call("/lookup", credit("nested", tenant="other")), (400, b"INVALID"))
        expect(call("/lookup", credit("nested", amount=8)), (409, b"ID_CONFLICT"))
        expect(call("/lookup", credit("not-seen")), (404, b"UNKNOWN"))
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")

        short_expiry = int(sql("SELECT ceil(extract(epoch FROM clock_timestamp()))::bigint + 2;"))
        short_wire = credit("short-lived", expires_at=short_expiry)
        status, original = call("/receive", short_wire)
        expect(status, 200)
        deadline = time.monotonic() + 6
        while sql("SELECT :'expiry'::bigint <= extract(epoch FROM clock_timestamp());", expiry=short_expiry) != "t":
            if time.monotonic() >= deadline:
                raise AssertionError("database clock did not reach the envelope deadline")
            time.sleep(.02)
        expect(call("/receive", short_wire), (200, original))
        expect(call("/receive", credit("never-seen", expires_at=short_expiry)), (410, b"EXPIRED"))
        expect(sql("SELECT balance,applies FROM ledger;"), "14|2")
        print("DC-20: nested JOIN is invisible and outer rollback leaves no durable ACK or event")
        print("DC-15 PASS: stable receipt after restart; unbound, foreign database and different session rejected without effects")
        print("DC-04 partial: expired replay returns its original receipt, never-seen expired envelope is rejected")


def tenant_isolation(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        sql("""CREATE TABLE tenant_ledger (tenant text PRIMARY KEY, balance integer NOT NULL, applies integer NOT NULL);
               INSERT INTO tenant_ledger VALUES ('alpha',0,0), ('beta',0,0);""")
        tenants = {tenant: secrets.token_hex(32) for tenant in ("alpha", "beta")}
        expires = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint + 3600;"))

        def boot(tenant):
            return start(stack, binary, "receiver", uri, tenants[tenant], receipt_tenant=tenant)

        replicas = {tenant: boot(tenant) for tenant in tenants}

        def envelope(tenant, amount, message="same-key"):
            return json.dumps({"identity": {"protocolVersion": 1, "namespace": "dc03", "tenant": tenant,
                "source": "orders", "target": "ledger", "messageId": message, "invocationId": "same-invocation",
                "requestDigest": hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest()},
                "amount": amount, "expiresAt": expires}).encode()

        def call(tenant, op, body, token=None):
            return request(replicas[tenant][1], "/" + op, body, token or tenants[tenant])

        wires = {"alpha": envelope("alpha", 7), "beta": envelope("beta", 11)}
        status, alpha = call("alpha", "receive", wires["alpha"])
        expect(status, 200)
        expect(call("beta", "lookup", wires["beta"]), (404, b"UNKNOWN"))

        with ThreadPoolExecutor(max_workers=4) as workers:
            actions = [(tenant, workers.submit(call, tenant, "receive", wires[tenant]))
                       for tenant in ("alpha", "beta", "alpha", "beta")]
            responses = {"alpha": (200, alpha)}
            for tenant, future in actions:
                actual = future.result()
                expect(actual[0], 200)
                expect(actual, responses.setdefault(tenant, actual))

        receipt_ids = {}
        for tenant, other, amount in (("alpha", "beta", 7), ("beta", "alpha", 11)):
            expect(call(tenant, "lookup", wires[other]), (400, b"INVALID"))
            expect(call(tenant, "receive", wires[other]), (400, b"INVALID"))
            expect(call(tenant, "lookup", wires[tenant], tenants[other]), (401, b"unauthorized"))
            expect(call(tenant, "receive", envelope(tenant, amount + 1)), (409, b"ID_CONFLICT"))
            receipt = json.loads(responses[tenant][1])
            expect(receipt["identity"], json.loads(wires[tenant])["identity"])
            receipt_ids[tenant] = receipt["receiptId"]
            alias = envelope(tenant, amount, "alias-key")
            status, raw = call(tenant, "receive", alias)
            expect(status, 200)
            assert json.loads(raw)["receiptId"] != receipt_ids[tenant], "alias shares the original receipt identity"
            expect(call(tenant, "lookup", alias), (200, raw))
            stop(replicas[tenant][0])
            replicas[tenant] = boot(tenant)
            expect(call(tenant, "lookup", wires[tenant]), responses[tenant])
            expect(call(tenant, "lookup", alias), (200, raw))

        assert len(set(receipt_ids.values())) == 2, "two tenants received the same receipt identity"
        expect(sql("SELECT tenant,balance,applies FROM tenant_ledger ORDER BY tenant;"), "alpha|7|1\nbeta|11|1")
        expect(sql("SELECT tenant,receipt_id::text FROM nd_dc03_inbox WHERE message_id='same-key' ORDER BY tenant;"),
               f"alpha|{receipt_ids['alpha']}\nbeta|{receipt_ids['beta']}")
        expect(sql("SELECT tenant,count(*) FROM nd_dc03_inbox GROUP BY tenant ORDER BY tenant;"), "alpha|2\nbeta|2")
        print("DC-04 PASS: separately authenticated tenants share one PostgreSQL without sharing keys, effects, or receipts")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    bounded_admission(binary, False)
    bounded_admission(binary, True)
    run(binary)
    tenant_isolation(binary)

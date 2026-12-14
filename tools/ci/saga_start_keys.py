"""DC-25 / DC-29 Saga side: real Neton HTTP with a scoped PostgreSQL start key."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
from pathlib import Path
import secrets
import socket
import time

from durable_dc03 import _hold_fixture_lock, database, expect, hold_table, request, start


def joined_writes(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("coordinator"))
        auth = secrets.token_hex(32)
        sql("""
            CREATE TABLE fixture_join_marker(kind text);
            CREATE SEQUENCE join_fault_seen;
        """)
        _, port = start(stack, binary, "coordinator", uri, auth,
                        control={"JOIN_FIXTURE": "1", "START_CALLER": "orders"})

        def submit(kind):
            return request(port, "/saga/join-fixture", kind, auth)

        cases = {
            "member": ("ns_compensation", "NEW.id='fixture-single'",
                       "UPDATE ns_compensation SET max_attempts=9 WHERE id=NEW.id"),
            # The last link can damage a member already verified earlier in the same JOIN.
            "snapshot": ("ns_saga_compensation_member", "NEW.command_id='fixture-b'",
                         "UPDATE ns_compensation SET max_attempts=9 WHERE id='fixture-a'"),
            "binding": ("ns_saga_start", "NEW.start_key='fixture-start'",
                        "UPDATE ns_saga_start SET input_digest=repeat('c',64) WHERE saga_id=NEW.saga_id"),
        }
        modes = (("TRIGGER", "BEFORE", ""), ("TRIGGER", "AFTER", ""),
                 ("CONSTRAINT TRIGGER", "AFTER", "DEFERRABLE INITIALLY DEFERRED"))
        witness = 0
        for kind, (table, predicate, drift) in cases.items():
            sql(f"""
                CREATE OR REPLACE FUNCTION fail_join_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF TG_WHEN='BEFORE' THEN
                        PERFORM nextval('join_fault_seen');
                        RETURN NULL;
                    END IF;
                    {drift};
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing JOIN drift target'; END IF;
                    PERFORM nextval('join_fault_seen');
                    RETURN NEW;
                END $$;
            """)
            for trigger, phase, timing in modes:
                sql(f"""
                    CREATE {trigger} fail_join_write {phase} INSERT ON {table} {timing}
                        FOR EACH ROW WHEN ({predicate}) EXECUTE FUNCTION fail_join_write();
                """)
                expect(submit(kind), (503, b"ROLLED_BACK"))
                witness += 1
                expect(sql("SELECT last_value,is_called FROM join_fault_seen;"), f"{witness}|t")
                expect(sql("""
                    SELECT (SELECT count(*) FROM fixture_join_marker),
                           (SELECT count(*) FROM ns_compensation),
                           (SELECT count(*) FROM ns_saga_snapshot),
                           (SELECT count(*) FROM ns_saga_compensation_member),
                           (SELECT count(*) FROM ns_saga_start);
                """), "0|0|0|0|0")
                sql(f"DROP TRIGGER fail_join_write ON {table};")

        for kind in cases:
            expect(submit(kind), (200, b"OK"))
        expect(sql("SELECT kind FROM fixture_join_marker ORDER BY kind;"), "binding\nmember\nsnapshot")
        expect(sql("""
            SELECT id,max_attempts,generation,state,lease_until IS NULL,retired
            FROM ns_compensation ORDER BY id;
        """), "fixture-a|3|0|READY|t|f\nfixture-b|4|0|READY|t|f\nfixture-single|3|0|READY|t|f")
        expect(sql("SELECT saga_id,phase FROM ns_saga_snapshot;"), "fixture-group|OWNED")
        expect(sql("SELECT saga_id,command_id FROM ns_saga_compensation_member ORDER BY command_id;"),
               "fixture-group|fixture-a\nfixture-group|fixture-b")
        expect(sql("""
            SELECT namespace,tenant,caller_scope,flow_name,start_key,replace(saga_id::text,'-',''),flow_version,input_digest
            FROM ns_saga_start;
        """), f"checkout|local|orders|checkout|fixture-start|{'a' * 32}|1|{'b' * 64}")
        print("DC-54 Saga JOIN PASS: suppression and immediate/deferred drift roll back owner; exact retries commit")


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("coordinator"))
        auth = secrets.token_hex(32)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+3600;"))

        def boot(caller="orders", credential=auth):
            return start(stack, binary, "coordinator", uri, credential, control={"START_CALLER": caller})

        worker, port = boot()
        _, second = boot()

        def call(where, path, body, token=auth):
            return request(where, f"/saga/{path}", body, token)

        def counts():
            return sql("SELECT (SELECT count(*) FROM ns_saga_start),(SELECT count(*) FROM saga_state),(SELECT count(*) FROM saga_queue);")

        wire = f"first|1|{expiry}"
        expect(call(port, "start-status", "first"), (404, b"NOT_FOUND"))
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "saga_queue") as blocked:
                pending = pool.submit(call, port, "start", f"aborted|1|{expiry}")
                blocked(1)
                worker.kill()
                worker.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except OSError:
                    pass
                else:
                    raise AssertionError("an uncommitted start returned a receipt")
        expect(counts(), "0|0|0")
        expect(call(second, "start-status", "aborted"), (404, b"NOT_FOUND"))
        # The sequence sees even rolled-back attempts. The independent table must
        # retain only the winner's business write, never an ON CONFLICT loser's.
        sql("""
            CREATE SEQUENCE start_insert_attempt;
            CREATE TABLE start_business_witness(start_key text NOT NULL, saga_id uuid NOT NULL);
            CREATE FUNCTION witness_start_insert() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_LEVEL='STATEMENT' THEN
                    PERFORM nextval('start_insert_attempt');
                    RETURN NULL;
                END IF;
                INSERT INTO start_business_witness VALUES (NEW.start_key,NEW.saga_id);
                RETURN NEW;
            END $$;
            CREATE TRIGGER start_statement BEFORE INSERT ON ns_saga_start
                FOR EACH STATEMENT EXECUTE FUNCTION witness_start_insert();
            CREATE TRIGGER start_business BEFORE INSERT ON ns_saga_start
                FOR EACH ROW EXECUTE FUNCTION witness_start_insert();
        """)
        attempts = "SELECT last_value,is_called FROM start_insert_attempt;"
        business = "SELECT start_key,replace(saga_id::text,'-','') FROM start_business_witness;"
        worker, port = boot()
        with ThreadPoolExecutor(max_workers=3) as pool:
            with hold_table(sql, "saga_queue") as blocked:
                pending = pool.submit(call, port, "start", wire)
                blocked(1)
                same = pool.submit(call, second, "start", wire)
                conflict = pool.submit(call, second, "start", f"first|1|{expiry + 1}")
                blocked(3)
                expect(counts(), "0|0|0")
                expect(call(port, "start-status", "first"), (404, b"NOT_FOUND"))
            status, receipt = pending.result()
            if status != 200:
                raise AssertionError(f"winning start returned {status}: {receipt!r}")
            expect(same.result(), (200, receipt))
            expect(conflict.result(), (409, b"ID_CONFLICT"))
        winner = "first|" + json.loads(receipt)["sagaId"]
        expect(sql(business), winner)
        attempted = sql(attempts)
        expect(attempted.split("|")[1], "t")
        expect(call(second, "start", wire), (200, receipt))
        expect(sql(attempts), attempted)
        expect(call(second, "start", f"first|1|{expiry + 1}"), (409, b"ID_CONFLICT"))
        expect(sql(attempts), attempted)
        expect(call(second, "start", f"first|2|{expiry}"), (409, b"ID_CONFLICT"))
        expect(sql(attempts), attempted)
        expect(sql(business), winner)
        sql("""
            DROP TRIGGER start_statement ON ns_saga_start;
            DROP TRIGGER start_business ON ns_saga_start;
            DROP FUNCTION witness_start_insert();
            DROP TABLE start_business_witness;
            DROP SEQUENCE start_insert_attempt;
        """)
        expect(call(second, "start-status", "first"), (200, receipt))
        expect(counts(), "1|1|1")

        for bad, status in (("expired|1|0", 410), (f"unavailable|2|{expiry}", 400)):
            expect(call(second, "start", bad)[0], status)
            expect(call(second, "start-status", bad.split("|")[0]), (404, b"NOT_FOUND"))
        expect(counts(), "1|1|1")

        lost = f"lost|1|{expiry}".encode()
        with socket.create_connection(("127.0.0.1", port), timeout=10) as conn:
            headers = (f"POST /saga/start HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {auth}\r\n"
                       f"Content-Length: {len(lost)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(headers + lost)
            deadline = time.monotonic() + 7
            while counts() != "2|2|2":
                if time.monotonic() >= deadline:
                    raise AssertionError("start key, state and outbox did not all commit")
                time.sleep(.03)
            worker.kill()
            worker.wait(timeout=5)
        _, port = boot()
        status, recovered = call(port, "start-status", "lost")
        expect(status, 200)
        saga_id = sql("SELECT replace(saga_id::text,'-','') FROM ns_saga_start WHERE start_key='lost';")
        expect(json.loads(recovered), {"sagaId": saga_id, "flowVersion": 1})
        expect(call(port, "start", lost), (200, recovered))
        expect(sql("SELECT wire::jsonb->>'saga' FROM saga_queue WHERE message_id=:'id';", id=f"{saga_id}:reserve:command"), saga_id)
        expect(counts(), "2|2|2")

        other_token = secrets.token_hex(32)
        _, isolated = boot("other-orders", other_token)
        expect(call(port, "start-status", "lost", other_token)[0], 401)
        expect(call(isolated, "start-status", "lost", other_token), (404, b"NOT_FOUND"))
        status, alternative = call(isolated, "start", lost, other_token)
        expect(status, 200)
        if json.loads(alternative)["sagaId"] == saga_id:
            raise AssertionError("different scope reused the first caller's Saga")
        expect(counts(), "3|3|3")

        # Disposable store only: an unavailable writer must never be presented as an authoritative miss.
        sql("ALTER TABLE ns_saga_start RENAME TO ns_saga_start_unavailable;")
        try:
            expect(call(port, "start-status", "lost")[0], 500)
        finally:
            sql("ALTER TABLE ns_saga_start_unavailable RENAME TO ns_saga_start;")
        expect(call(port, "start-status", "lost"), (200, recovered))
        expect(counts(), "3|3|3")
        print("Saga start keys PASS: atomic start, concurrent replay, scope isolation, lost receipt and read failure")

        with ThreadPoolExecutor(max_workers=2) as pool:
            retry = f"busy|1|{expiry}"
            barrier = "LOCK TABLE ns_saga_start IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();"
            with _hold_fixture_lock(sql, barrier, "Saga start lookup") as blocked:
                known = pool.submit(call, port, "start-status", "lost")
                missing = pool.submit(call, second, "start-status", "busy")
                blocked(2)
                for lookup in (known, missing):
                    expect(lookup.result(timeout=4), (503, b"START_AUTHORITY_UNKNOWN"))
                creating = pool.submit(call, second, "start", retry)
                blocked(1)
                expect(creating.result(timeout=6), (503, b"START_AUTHORITY_UNKNOWN"))
            expect(call(port, "start-status", "lost"), (200, recovered))
            expect(call(second, "start-status", "busy"), (404, b"NOT_FOUND"))
            expect(counts(), "3|3|3")
            with hold_table(sql, "saga_queue") as blocked:
                writing = pool.submit(call, port, "start", retry)
                blocked(1)
                expect(writing.result(timeout=6), (503, b"RECOVERY_QUEUE_PAUSED:GATE_BUSY"))
                expect(call(second, "start-status", "busy"), (404, b"NOT_FOUND"))
        expect(counts(), "3|3|3")
        status, resumed = call(second, "start", retry)
        expect(status, 200)
        expect(call(port, "start", retry), (200, resumed))
        expect(call(port, "start-status", "busy"), (200, resumed))
        expect(counts(), "4|4|4")
        print("DC-29/DC-42 Saga start PASS: bounded reads return unknown; locked intent rolls back; original key retries once")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    joined_writes(binary)
    run(binary)

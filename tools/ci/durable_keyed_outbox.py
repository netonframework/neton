"""DC-29/DC-54: real HTTP, scoped PostgreSQL recovery and a prepared local transaction."""
import argparse
import http.client
import json
import secrets
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import database, expect, hold_table, request, start


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        token = secrets.token_hex(32)
        worker, port = start(stack, binary, "outbox", uri, token)

        def deadline(seconds):
            return int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint;")) + seconds

        def body(key, **fields):
            return json.dumps({"key": key, **fields}).encode()

        def call(op, data, on=None):
            return request(on or port, f"/outbox/{op}", data, token)

        def counts():
            return sql("""
                SELECT (SELECT count(*) FROM outbox_fixture_business),
                       (SELECT count(*) FROM nd_submission), (SELECT count(*) FROM nd_outbox);
            """)

        def stored_id(key):
            return sql("""
                SELECT s.operation_id::text FROM nd_submission s
                JOIN nd_outbox o USING (operation_id,namespace,tenant,caller_scope)
                WHERE s.caller_scope='orders' AND s.submission_key=:'key';
            """, key=key)

        end = deadline(600)
        blocked = body("killed-before", deadline=end, payload="before")
        expect(request(port, "/outbox/submit", blocked), (401, b"unauthorized"))
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "nd_outbox") as wait_for:
                pending = pool.submit(call, "join", blocked, port)
                wait_for(1)
                expect(counts(), "0|0|0")
                worker.kill()
                worker.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("an uncommitted response escaped")
        expect(counts(), "0|0|0")
        _, port = start(stack, binary, "outbox", uri, token)
        expect(call("find", body("killed-before")), (200, b"NOT_FOUND"))
        expect(call("rollback", body("rollback", deadline=end)), (409, b"ROLLED_BACK"))
        expect(call("find", body("rollback")), (200, b"NOT_FOUND"))
        expect(call("misuse", body("misuse", deadline=end)), (200, b"REJECTED"))
        expect(counts(), "0|0|0")

        # Let the real HTTP request commit but do not read the response.
        worker, second = start(stack, binary, "outbox", uri, token)
        original = body("killed-after", deadline=end, payload="after")
        sql("""
            CREATE FUNCTION fixture_skip_event() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RETURN NULL; END $$;
            CREATE TRIGGER fixture_skip_event BEFORE INSERT ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION fixture_skip_event();
        """)
        response = call("caught-admission", original, second)
        expect(counts(), "0|0|0")
        expect(response, (409, b"ADMISSION_REJECTED"))
        expect(call("find", body("killed-after")), (200, b"NOT_FOUND"))
        sql("DROP TRIGGER fixture_skip_event ON nd_outbox; DROP FUNCTION fixture_skip_event();")
        print("DC-54 Outbox PASS: a suppressed event cannot leave a submitted key or business write")
        expect(call("caught-join", original, second), (409, b"ROLLED_BACK"))
        expect(call("find", body("killed-after")), (200, b"NOT_FOUND"))
        expect(counts(), "0|0|0")
        print("DC-54 Outbox PASS: caught JOIN failure cannot commit an envelope or subsequent business write")
        with socket.create_connection(("127.0.0.1", second), timeout=10) as conn:
            head = (f"POST /outbox/join HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {token}\r\n"
                    f"Content-Type: application/json\r\nContent-Length: {len(original)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(head + original)
            cutoff = time.monotonic() + 7
            while counts() != "1|1|1":
                if time.monotonic() >= cutoff:
                    raise AssertionError("business row, submission and Outbox did not commit together")
                time.sleep(.03)
            operation = stored_id("killed-after").encode()
            worker.kill()
            worker.wait(timeout=5)
        _, second = start(stack, binary, "outbox", uri, token)
        expect(call("find", body("killed-after"), second), (200, operation))
        expect(call("submit", original, second), (200, operation))
        sql("""
            CREATE TABLE saved_event AS SELECT * FROM nd_outbox;
            DELETE FROM nd_outbox;
        """)
        expect(call("find", body("killed-after")), (200, b"UNKNOWN"))
        expect(call("submit", original, second), (503, b"UNKNOWN"))
        expect(counts(), "1|1|0")
        sql("INSERT INTO nd_outbox SELECT * FROM saved_event; DROP TABLE saved_event;")
        expect(call("find", body("killed-after")), (200, operation))
        expect(call("submit", original, second), (200, operation))
        expect(counts(), "1|1|1")
        expect(call("find-other", body("killed-after")), (200, b"NOT_FOUND"))
        expect(call("find-tenant", body("killed-after")), (200, b"NOT_FOUND"))
        for field, value in {"payload": "changed", "target": "changed", "destination": "changed",
                             "schemaVersion": 2, "subscriptionVersion": 2, "deadline": end + 1}.items():
            fields = {"deadline": end, "payload": "after", field: value}
            expect(call("submit", body("killed-after", **fields)), (409, b"CONFLICT"))
        status, other = call("submit-other", original)
        expect(status, 200)
        if other == operation:
            raise AssertionError("scoped clients were incorrectly deduplicated")
        expect(call("find-other", body("killed-after")), (200, other))

        race = body("race", deadline=end, payload="raced")
        with ThreadPoolExecutor(max_workers=6) as pool:
            futures = [pool.submit(call, "submit", race, to) for to in (port, second) * 3]
            status, result = futures[0].result()
            expect(status, 200)
            for future in futures[1:]:
                expect(future.result(), (200, result))
        expect(counts(), "1|3|3")
        expect(sql("""
            SELECT destination,target_id,subscription_version,schema_version,kind,reply_mode,payload,delivery_state
            FROM nd_outbox JOIN nd_submission USING (operation_id,namespace,tenant,caller_scope)
            WHERE submission_key='race';
        """), "notifications|ledger|1|1|EVENT|NONE|raced|READY")

        expiry = deadline(5)
        expiring = body("expire", deadline=expiry)
        expect(call("submit", expiring)[0], 200)
        cutoff = time.monotonic() + 8
        while deadline(0) < expiry:
            if time.monotonic() >= cutoff:
                raise AssertionError("expiry deadline did not arrive")
            time.sleep(.05)
        expect(call("find", body("expire")), (200, b"EXPIRED"))
        expect(call("submit", expiring), (409, b"EXPIRED"))
        expect(call("submit", body("expire", deadline=end)), (409, b"CONFLICT"))
        expect(call("submit", body("past", deadline=expiry)), (409, b"ADMISSION_REJECTED"))
        expect(call("submit", body("too-far", deadline=deadline(2_592_010))), (409, b"ADMISSION_REJECTED"))
        expect(call("submit", body("too-large", deadline=end, payload="é" * 8193)), (400, b"INVALID"))
        expect(counts(), "1|4|4")

        # Unavailable storage and a stale or fenced primary cannot claim absence.
        sql("ALTER TABLE nd_submission RENAME TO fixture_submission_unavailable;")
        expect(call("find", body("never")), (200, b"UNKNOWN"))
        sql("ALTER TABLE fixture_submission_unavailable RENAME TO nd_submission;")
        sql("UPDATE nd_outbox_writer SET writable=false;")
        expect(call("find", body("never")), (200, b"UNKNOWN"))
        expect(call("join", body("wrong-writer", deadline=end)), (503, b"UNKNOWN"))
        expect(counts(), "1|4|4")
        sql("UPDATE nd_outbox_writer SET writable=true,generation=2;")
        expect(call("find", body("killed-after")), (200, b"UNKNOWN"))
        expect(call("find-next", body("killed-after")), (200, operation))
        expect(call("find-next", body("never")), (200, b"NOT_FOUND"))
        sql("UPDATE nd_outbox_writer SET generation=1;")

        # Fill the remaining key budget with fixture tombstones, then verify a replay still works.
        sql("""
            INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
            SELECT 'fixture','capacity','fixture',n::text,'v1:sha256:' || repeat('a',64),1
            FROM generate_series(1,4092) n;
        """)
        expect(call("submit", body("over-capacity", deadline=end)), (409, b"ADMISSION_REJECTED"))
        expect(call("submit", original), (200, operation))
        expect(counts(), "1|4096|4")
        print("DC-29 bounded Outbox PASS: lost response, isolated recovery, replay, conflicts, expiry and unknown")
        print("DC-54 bounded Outbox PASS: prepared JOIN, atomic rollback and crash, escaped and child scope rejection")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(str(parser.parse_args().binary.resolve()))

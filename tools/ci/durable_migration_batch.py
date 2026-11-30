"""DC-50 target transaction: real Neton HTTP and PostgreSQL crash/replay."""
import argparse
import hashlib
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
        uri, sql = stack.enter_context(database("migration"))
        auth = secrets.token_hex(32)
        worker, port = start(stack, binary, "migration", uri, auth)

        def call(op, body, at=None):
            return request(at or port, f"/migration/{op}", body, auth)

        def snapshot():
            return sql("""
                SELECT cursor_pos,manifest_version,coalesce(verified_version::text,'-'),phase,
                    (SELECT count(*) FROM nd_migration_batch), (SELECT count(*) FROM fixture_import)
                FROM nd_migration_control;
            """)

        first = "controller|first|0|0|1|one"
        initial = "0|0|-|FROZEN|0|0"
        expect(request(port, "/migration/batch", first), (401, b"unauthorized"))
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "migration_commit_gate") as blocked:
                pending = pool.submit(call, "batch", first, port)
                blocked(1)
                expect(snapshot(), initial)
                worker.kill()
                worker.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("uncommitted receipt escaped the target")
        expect(snapshot(), initial)

        _, port = start(stack, binary, "migration", uri, auth)
        second_worker, other_port = start(stack, binary, "migration", uri, auth)
        with ThreadPoolExecutor(max_workers=3) as pool:
            with hold_table(sql, "migration_commit_gate") as blocked:
                winning = pool.submit(call, "batch", first, port)
                blocked(1)
                replay = pool.submit(call, "batch", first, other_port)
                competing = pool.submit(call, "batch", "controller|competing|0|0|2|other", other_port)
                blocked(3)
                expect(snapshot(), initial)
            status, original = winning.result()
            expect(status, 200)
            expect(replay.result(), (200, original))
            expect(competing.result(), (409, b"CONFLICT"))
        receipt = json.loads(original)
        expect(receipt["receiptId"], sql("SELECT receipt_id::text FROM nd_migration_batch WHERE batch_id='first';"))
        expect(snapshot(), "1|1|-|FROZEN|1|1")
        expect(call("batch", "controller|first|0|0|1|changed"), (409, b"CONFLICT"))
        digest_one = hashlib.sha256(b"1:one").hexdigest()
        expect(call("verify", f"controller|1|{digest_one}"), (200, b"VERIFIED"))
        expect(snapshot(), "1|1|1|FROZEN|1|1")

        # Deliberately never consume the HTTP response. Prove the commit via PostgreSQL, then kill and restart the endpoint.
        second = b"controller|second|1|1|2|two"
        with socket.create_connection(("127.0.0.1", other_port), timeout=10) as conn:
            head = (f"POST /migration/batch HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {auth}\r\n"
                    f"Content-Length: {len(second)}\r\nConnection: close\r\n\r\n").encode()
            conn.sendall(head + second)
            deadline = time.monotonic() + 7
            while snapshot() != "2|2|-|FROZEN|2|2":
                if time.monotonic() >= deadline:
                    raise AssertionError("second commit not visible as a single checkpoint")
                time.sleep(.03)
            second_worker.kill()
            second_worker.wait(timeout=5)
        _, other_port = start(stack, binary, "migration", uri, auth)
        status, body = call("batch", second, other_port)
        expect(status, 200)
        expect(json.loads(body), {"id": "second", "cursor": 2, "manifestVersion": 2,
                                  "receiptId": sql("SELECT receipt_id::text FROM nd_migration_batch WHERE batch_id='second';")})
        expect(snapshot(), "2|2|-|FROZEN|2|2")
        expect(call("verify", f"controller|1|{digest_one}"), (409, b"CONFLICT"))
        expect(call("activate", f"controller|1|{digest_one}"), (409, b"CONFLICT"))
        contents = sql("SELECT string_agg(source_id::text || ':' || value,',' ORDER BY source_id) FROM fixture_import;")
        expect(contents, "1:one,2:two")
        digest = hashlib.sha256(contents.encode()).hexdigest()
        expect(call("verify", f"controller|2|{digest}"), (200, b"VERIFIED"))
        expect(call("activate", f"controller|2|{digest}"), (200, b"ACTIVATED"))
        expect(call("batch", "controller|third|2|2|3|three"), (409, b"CONFLICT"))
        expect(snapshot(), "2|2|2|ACTIVATED|2|2")
        print("DC-50 PASS: no partial checkpoint, concurrent replay, commit recovery, stale manifest cannot activate")


def controller_recovery(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("migration"))
        auth = secrets.token_hex(32)
        old_worker, port_a = start(stack, binary, "migration", uri, auth)
        _, port_b = start(stack, binary, "migration", uri, auth)

        def call(op, body, port=port_b):
            return request(port, f"/migration/{op}", body, auth)

        def phase():
            return sql("SELECT phase,cursor_pos,manifest_version,coalesce(verified_version::text,'-') FROM nd_migration_control;")

        initial = hashlib.sha256(b"").hexdigest()
        expect(call("verify", f"controller|0|{initial}"), (200, b"VERIFIED"))
        expect(call("takeover", "controller"), (409, b"CONFLICT"))
        expect(call("misuse", "controller"), (409, b"CONFLICT"))
        expect(phase(), "FROZEN|0|0|0")

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "migration_commit_gate") as blocked:
                sql("UPDATE nd_migration_control SET controller_until=clock_timestamp()+interval '2 seconds';")
                pending = pool.submit(call, "batch", "controller|locked|0|0|1|locked", port_a)
                blocked(1)
                # Shared gate has been acquired. Both maintenance paths must return rather than wait on the row.
                expect(call("renew", "controller"), (409, b"CONFLICT"))
                expect(call("activate", f"controller|0|{initial}"), (409, b"CONFLICT"))
                deadline = time.monotonic() + 4
                while sql("SELECT controller_until<=clock_timestamp() FROM nd_migration_control;") != "t":
                    if time.monotonic() >= deadline:
                        raise AssertionError("controller did not expire while holding the gate")
                    time.sleep(.03)
                expect(call("takeover", "controller"), (409, b"CONFLICT"))
                expect(phase(), "FROZEN|0|0|0")
            status, receipt = pending.result()
            expect(status, 200)
        expect(phase(), "FROZEN|1|1|-")
        status, body = call("takeover", "controller")
        expect(status, 200)
        token = body.decode()
        if token == "controller":
            raise AssertionError("takeover reused the old controller token")
        expect(call("takeover", "controller"), (409, b"CONFLICT"))
        expect(call("batch", "controller|old|1|1|2|stale", port_a), (409, b"CONFLICT"))
        expect(call("verify", f"controller|1|{initial}", port_a), (409, b"CONFLICT"))
        expect(call("batch", f"{token}|locked|0|0|1|locked"), (200, receipt))
        expect(call("verify", f"{token}|0|{initial}"), (409, b"CONFLICT"))
        expect(call("activate", f"{token}|0|{initial}"), (409, b"CONFLICT"))
        expect(call("renew", token), (200, b"RENEWED"))
        old_worker.kill()
        old_worker.wait(timeout=5)
        _, port_a = start(stack, binary, "migration", uri, auth)
        expect(call("batch", "controller|old|1|1|2|stale", port_a), (409, b"CONFLICT"))
        expect(phase(), "FROZEN|1|1|-")
        expect(sql("SELECT source_id,value FROM fixture_import;"), "1|locked")
        print("DC-46/DC-47/DC-49 target PASS: bounded gate, valid locked batch survives expiry, old token fenced, no automatic activation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary)
    controller_recovery(binary)

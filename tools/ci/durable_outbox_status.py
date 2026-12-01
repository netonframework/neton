"""DC-35: real Neton operation reads and handoff polling on PostgreSQL."""
import argparse
import json
import os
import secrets
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from pathlib import Path
from urllib.parse import unquote, urlsplit

from durable_dc03 import database, expect, request, start


@contextmanager
def outbox_transition(uri, sql, operation, assignments):
    # Stage a new revision, but don't commit until a real reader is queued on the relation.
    pg = urlsplit(uri)
    with subprocess.Popen(
        ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", f"id={operation}"],
        env=dict(os.environ, PGHOST=pg.hostname, PGPORT=str(pg.port), PGUSER=unquote(pg.username),
                 PGPASSWORD=unquote(pg.password), PGDATABASE=pg.path[1:]),
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
    ) as locker:
        try:
            locker.stdin.write(f"""
                BEGIN;
                LOCK TABLE nd_outbox IN ACCESS EXCLUSIVE MODE;
                {assignments}
                SELECT pg_backend_pid();
            """)
            locker.stdin.flush()
            pid = int(locker.stdout.readline())

            def commit_when_blocked(reader):
                cutoff = time.monotonic() + 4
                while sql("SELECT count(*) FROM pg_stat_activity WHERE :'pid'::int = ANY(pg_blocking_pids(pid));",
                          pid=pid) == "0":
                    if reader.done():
                        raise AssertionError(f"read did not reach the PostgreSQL lock: {reader.result()!r}")
                    if time.monotonic() >= cutoff:
                        raise AssertionError("operation read never reached the PostgreSQL lock")
                    time.sleep(.02)
                locker.communicate("COMMIT;\n", timeout=5)
                expect(locker.returncode, 0)

            yield commit_when_blocked
        finally:
            if locker.poll() is None:
                locker.communicate("ROLLBACK;\n", timeout=5)


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        token = secrets.token_hex(32)
        worker, port = start(stack, binary, "outbox", uri, token)
        pool = stack.enter_context(ThreadPoolExecutor(max_workers=1))
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        writer = {"resourceId": "outbox-fixture", "generation": 1}
        missing = "00000000-0000-0000-0000-000000000001"

        def call(route, **data):
            status, body = request(port, f"/outbox/{route}", json.dumps(data).encode(), token)
            expect((route, status, body if status != 200 else b""), (route, 200, b""))
            return body

        def submit(key, route="submit", **fields):
            operation = call(route, key=key, deadline=expiry, payload=key, **fields).decode()
            message = sql("SELECT message_id FROM nd_outbox WHERE operation_id=:'id';", id=operation)
            if not message:
                raise AssertionError("submit did not persist an outbox message")
            return operation, message

        def read(route, operation, **data):
            result = json.loads(call(route, operationId=operation, **data))
            kind = result.pop("type").rsplit(".", 1)[-1].replace("_", "").lower()
            return kind, result

        def found(operation, message, state="READY", attempts=0, receipt=None, binding=writer, target="ledger"):
            return "found", {"view": {
                "operationId": operation, "messageId": message, "targetId": target,
                "deliveryState": state, "attempts": attempts, "receiptId": receipt, "writer": binding,
            }}

        def view(result, wanted):
            kind, body = result
            expect(kind, wanted[0])
            body["view"].setdefault("receiptId", None)
            expect(body, wanted[1])

        not_found = ("notfound", {"writer": writer})
        forbidden = ("forbidden", {})
        unknown = ("unknown", {})
        expired = ("expired", {})
        no_result = ("resultnotrequested", {})

        operation, message = submit("query")
        view(read("status", operation), found(operation, message))
        for route in ("status-other", "status-tenant"):
            expect(read(route, operation), not_found)
        other, other_message = submit("query", route="submit-other", target="archive")
        view(read("status-other", other), found(other, other_message, target="archive"))
        expect(read("status", other), not_found)
        expect(read("status", missing), not_found)
        expect(read("await-result", missing), not_found)
        expect(read("status-denied", operation), forbidden)
        expect(read("status-denied", missing), forbidden)
        expect(read("await-result-denied", operation), forbidden)
        expect(read("await-result", operation), no_result)

        # A generation mismatch (even for absence) and a fenced primary cannot claim authority.
        expect(read("status-next", operation), unknown)
        sql("UPDATE nd_outbox_writer SET generation=2;")
        expect(read("status", operation), unknown)
        expect(read("status", missing), unknown)
        expect(read("await-result", operation), unknown)
        new_writer = dict(writer, generation=2)
        view(read("status-next", operation), found(operation, message, binding=new_writer))
        expect(read("status-next", missing), ("notfound", {"writer": new_writer}))
        sql("UPDATE nd_outbox_writer SET generation=1,writable=false;")
        expect(read("status", operation), unknown)
        expect(read("status-denied", operation), forbidden)
        sql("UPDATE nd_outbox_writer SET writable=true;")

        view(read("await-handoff", operation, waitMillis=500), found(operation, message))
        view(read("status", operation), found(operation, message))

        receipt = "15000000-0000-0000-0000-000000000035"
        settlement = f"""
            UPDATE nd_outbox SET delivery_state='HANDED_OFF', attempts=1,
                receipt_id='{receipt}'
            WHERE operation_id=:'id';
        """
        # No relay or notification is running: waits have to re-observe durable state.
        for checkpoint, wanted in (("handoff", "found"), ("revoked", "forbidden")):
            pending_id, pending_message = submit(checkpoint)
            view(read("status", pending_id), found(pending_id, pending_message))
            pending = pool.submit(read, "await-handoff", pending_id, waitMillis=5_000, checkpoint=checkpoint)
            try:
                expect(call(f"status-checkpoint/{checkpoint}"), b"REACHED")
                sql(settlement, id=pending_id)
            finally:
                expect(call(f"status-resume/{checkpoint}"), b"RESUMED")
            handed_off = found(pending_id, pending_message, "HANDED_OFF", 1, receipt)
            if wanted == "found":
                view(pending.result(timeout=8), handed_off)
            else:
                expect(pending.result(timeout=8), forbidden)
            view(read("status", pending_id), handed_off)
            expect(read("await-result", pending_id), no_result)

        # Read across a commit and verify that the receipt, attempt count, and state agree.
        with outbox_transition(uri, sql, operation, settlement) as commit_when_blocked:
            pending = pool.submit(read, "status", operation)
            commit_when_blocked(pending)
        handed_off = found(operation, message, "HANDED_OFF", 1, receipt)
        observed = pending.result(timeout=8)
        if observed[1].get("view", {}).get("deliveryState") == "READY":
            view(observed, found(operation, message))
        else:
            view(observed, handed_off)
        view(read("status", operation), handed_off)
        view(read("await-handoff", operation, waitMillis=1_000), handed_off)
        expect(read("await-result", operation), no_result)

        # Expiry itself hides existing detail; cleanup must preserve the scoped identity tombstone.
        expiring, _ = submit("retention")
        sql("UPDATE nd_submission SET retention_until=1 WHERE operation_id=:'id';", id=expiring)
        expect(read("status", expiring), expired)
        cleanup = """
            UPDATE nd_submission SET retention_until=1 WHERE operation_id=:'id';
            DELETE FROM nd_outbox WHERE operation_id=:'id';
        """
        with outbox_transition(uri, sql, operation, cleanup) as commit_when_blocked:
            pending = pool.submit(read, "status", operation)
            commit_when_blocked(pending)
        observed = pending.result(timeout=8)
        if observed != expired:
            view(observed, handed_off)
        expect(read("status", operation), expired)
        expect(read("await-handoff", operation, waitMillis=1_000), expired)
        expect(read("await-result", operation), expired)
        expect(read("status-other", operation), not_found)
        expect(read("status-denied", operation), forbidden)
        expect(sql("""
            SELECT EXISTS(SELECT FROM nd_submission WHERE operation_id=:'id'),
                   EXISTS(SELECT FROM nd_outbox WHERE operation_id=:'id');
        """, id=operation), "t|f")
        expect(worker.poll(), None)
        print("DC-35 PASS: scoped status, writer authority, coherent receipt and expiry, polling and revocation, EVENT/NONE")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

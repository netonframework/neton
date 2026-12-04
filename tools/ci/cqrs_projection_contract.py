"""Run the ordered read-model fixture against real Neton HTTP and PostgreSQL."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import time
from urllib.parse import urlsplit

from durable_dc03 import database, expect, request, start, stop


@contextmanager
def lock_main_partition(uri, sql):
    connection = urlsplit(uri)
    with subprocess.Popen(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-h", connection.hostname, "-p", str(connection.port),
                           "-d", connection.path[1:]], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          text=True) as locker:
        locker.stdin.write("BEGIN; SELECT generation FROM projection_head "
                           "WHERE partition_key='main' FOR UPDATE; SELECT pg_backend_pid();\n")
        locker.stdin.flush()
        int(locker.stdout.readline())  # generation
        pid = int(locker.stdout.readline())

        def wait_for_poison():
            deadline = time.monotonic() + 7
            while sql(f"SELECT count(*) FROM pg_stat_activity WHERE {pid}=ANY(pg_blocking_pids(pid))") != "1":
                if time.monotonic() >= deadline:
                    raise AssertionError("poison request did not reach its partition lock")
                time.sleep(.02)

        try:
            yield wait_for_poison
        finally:
            locker.communicate("ROLLBACK;\n", timeout=5)


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("projection"))
        token = secrets.token_hex(32)
        active, port = start(stack, binary, "projection", uri, token)

        def event(gen, version, delta, schema=1, partition="main", *, operation=None, tamper=False):
            operation = operation or f"{gen}-{version}"
            target = f"generation-{gen}" if partition == "main" else f"partition-{partition}:generation-{gen}"
            canonical = (f"projection:v1:{gen}:{version}:{delta}" if partition == "main" and (schema == 1 or tamper)
                         else f"projection:event:{partition}:{schema}:{gen}:{version}:{delta}")
            return json.dumps({"schema": schema, "generation": gen, "version": version, "delta": delta, "partition": partition,
                               "identity": {"protocolVersion": 1, "namespace": "projection", "tenant": "local",
                                            "source": "ledger", "target": target, "messageId": operation,
                                            "invocationId": operation,
                                            "requestDigest": hashlib.sha256(canonical.encode()).hexdigest()},
                               "expiresAt": int(time.time()) + 300})

        def write(action, body, status):
            code, result = request(port, f"/projection/{action}", body, token)
            expect(code, status)
            return result

        sql("UPDATE projection_authority SET version=2,balance=3 WHERE partition_key='main'")
        first, second = event(1, 1, 1), event(1, 2, 2)
        expect(request(port, "/projection/event", first)[0], 403)
        write("event", event(1, 1, 1, schema=2, tamper=True), 400)
        expect(sql("SELECT count(*) FROM projection_quarantine"), "0")
        write("event", second, 409)
        expect(sql("SELECT count(*) FROM nd_dc03_inbox"), "0")
        expect(request(port, "/projection?minVersion=2"), (409, b"1|0|0"))
        receipt = write("event", first, 200)
        expect(write("event", first, 200), receipt)
        write("event", event(1, 1, 9), 409)
        write("event", second, 200)
        expect(request(port, "/projection?minVersion=2"), (200, b"1|2|3"))

        write("rebuild", "2", 200)
        sql("UPDATE projection_authority SET version=3,balance=7 WHERE partition_key='main'")
        write("activate", "2", 409)
        third = event(2, 3, 4)
        third_receipt = write("event", third, 200)
        expect(request(port, "/projection?minVersion=3"), (409, b"1|2|3"))
        # The rebuilt model is durable but invisible across a restart until cutover.
        stop(active)
        active, port = start(stack, binary, "projection", uri, token)
        expect(request(port, "/projection"), (200, b"1|2|3"))
        write("activate", "2", 200)
        expect(request(port, "/projection?minVersion=3"), (200, b"2|3|7"))
        write("event", event(1, 3, 4), 409)
        expect(sql("SELECT count(*) FROM nd_dc03_inbox"), "3")
        expect(request(port, "/projection?minVersion=4"), (409, b"2|3|7"))

        write("rebuild?partition=other", "2", 200)
        write("activate?partition=other", "2", 200)
        # Poison is only quarantined at the next sequence and must not reuse a committed key.
        write("event", event(2, 4, 4, schema=2, operation="2-3"), 409)
        write("event", event(2, 5, 4, schema=2), 409)
        inspect = "/projection/quarantine?generation=2"
        expect(request(port, inspect, token=token)[0], 404)
        poison = event(2, 4, 1001)
        with ThreadPoolExecutor(max_workers=1) as executor:
            with lock_main_partition(uri, sql) as wait_for_poison:
                pending = executor.submit(write, "event", poison, 422)
                wait_for_poison()
                # Same generation number, separate partition; this commits before the blocked request.
                write("event", event(2, 1, 8, partition="other", operation="2-4"), 200)
                expect(request(port, "/projection?partition=other&minVersion=1"), (200, b"2|1|8"))
                expect(pending.done(), False)
            expect(pending.result(timeout=10), b"QUARANTINED")
        expect(request(port, inspect)[0], 403)
        diagnostic = request(port, inspect, token=token)
        expect(diagnostic[0], 200)
        expect(json.loads(diagnostic[1]), {"messageId": "2-4", "version": "4", "reason": "INVALID_DELTA"})
        expect(write("event", poison, 422), b"QUARANTINED")
        expect(write("event", third, 200), third_receipt)
        write("event", event(2, 4, 9, schema=2), 409)
        write("event", event(2, 4, 4), 409)
        write("event", event(2, 4, 4, operation="replacement"), 409)
        write("event", event(2, 5, 4), 409)
        expect(request(port, "/projection?minVersion=4"), (409, b"2|3|7"))
        expect(sql("SELECT count(*) FROM nd_dc03_inbox WHERE target_id='generation-2'"), "1")
        expect(sql("SELECT count(*) FROM projection_quarantine"), "1")

        stop(active)
        _, port = start(stack, binary, "projection", uri, token)
        expect(write("event", poison, 422), b"QUARANTINED")
        expect(request(port, inspect, token=token), diagnostic)
        write("event", event(2, 5, 4), 409)
        write("event", event(2, 2, 2, partition="other"), 200)
        expect(request(port, "/projection?partition=other&minVersion=2"), (200, b"2|2|10"))
        write("event", event(2, 3, 1, schema=2, partition="other"), 422)
        code, body = request(port, inspect + "&partition=other", token=token)
        expect(code, 200)
        expect(json.loads(body), {"messageId": "2-3", "version": "3", "reason": "UNSUPPORTED_SCHEMA"})
        expect(request(port, "/projection?partition=other&minVersion=3"), (409, b"2|2|10"))
        write("rebuild", "3", 200)
        write("activate", "3", 409)  # Rebuilding from the same checkpoint must not bypass poison.
        sql("UPDATE projection_authority SET version=4,balance=11 WHERE partition_key='main'")
        write("rebuild", "4", 200)
        write("activate", "4", 200)
        expect(request(port, "/projection?minVersion=4"), (200, b"4|4|11"))
        expect(request(port, inspect, token=token), diagnostic)
    print("CQRS_NETON_PROJECTION_OK")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("executable", type=Path)
    run(str(parser.parse_args().executable.resolve(strict=True)))

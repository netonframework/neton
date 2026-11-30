"""Run the ordered read-model fixture against real Neton HTTP and PostgreSQL."""
import argparse
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import secrets
import time

from durable_dc03 import database, expect, request, start, stop


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("projection"))
        token = secrets.token_hex(32)
        active, port = start(stack, binary, "projection", uri, token)

        def event(gen, version, delta, schema=1):
            operation = f"{gen}-{version}"
            return json.dumps({"schema": schema, "generation": gen, "version": version, "delta": delta,
                               "identity": {"protocolVersion": 1, "namespace": "projection", "tenant": "local",
                                            "source": "ledger", "target": f"generation-{gen}", "messageId": operation,
                                            "invocationId": operation,
                                            "requestDigest": hashlib.sha256(
                                                f"projection:v1:{gen}:{version}:{delta}".encode()).hexdigest()},
                               "expiresAt": int(time.time()) + 300})

        def write(action, body, status):
            code, result = request(port, f"/projection/{action}", body, token)
            expect(code, status)
            return result

        sql("UPDATE projection_authority SET version=2,balance=3")
        first, second = event(1, 1, 1), event(1, 2, 2)
        expect(request(port, "/projection/event", first)[0], 403)
        write("event", event(1, 1, 1, schema=2), 400)
        write("event", second, 409)
        expect(sql("SELECT count(*) FROM nd_dc03_inbox"), "0")
        expect(request(port, "/projection?minVersion=2"), (409, b"1|0|0"))
        receipt = write("event", first, 200)
        expect(write("event", first, 200), receipt)
        write("event", event(1, 1, 9), 409)
        write("event", second, 200)
        expect(request(port, "/projection?minVersion=2"), (200, b"1|2|3"))

        write("rebuild", "2", 200)
        sql("UPDATE projection_authority SET version=3,balance=7")
        write("activate", "2", 409)
        write("event", event(2, 3, 4), 200)
        expect(request(port, "/projection?minVersion=3"), (409, b"1|2|3"))
        # The rebuilt model is durable but invisible across a restart until cutover.
        stop(active)
        _, port = start(stack, binary, "projection", uri, token)
        expect(request(port, "/projection"), (200, b"1|2|3"))
        write("activate", "2", 200)
        expect(request(port, "/projection?minVersion=3"), (200, b"2|3|7"))
        write("event", event(1, 3, 4), 409)
        expect(sql("SELECT count(*) FROM nd_dc03_inbox"), "3")
        expect(request(port, "/projection?minVersion=4"), (409, b"2|3|7"))
    print("CQRS_NETON_PROJECTION_OK")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("executable", type=Path)
    run(str(parser.parse_args().executable.resolve(strict=True)))

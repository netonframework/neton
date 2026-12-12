"""DC-18: preclaimed child keys and concurrent redemption at the V055 writer limit."""
import argparse
import json
import os
import secrets
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
from threading import Barrier
from unittest.mock import patch

from durable_dc03 import ROOT, database, expect, request, start


def run(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox_migration"))
        sql((ROOT / "neton-durable/sql/postgresql/V055__outbox_continuation_admission.sql").read_text())
        sql("""
            INSERT INTO nd_outbox_continuation_profile
            SELECT singleton,resource_id,generation,4,1 FROM nd_outbox_writer WHERE singleton;
            CREATE TABLE fixture_continuation_workflow(
                namespace text NOT NULL,parent uuid PRIMARY KEY,child_key text NOT NULL,
                body text NOT NULL,deadline bigint NOT NULL
            );
            CREATE TABLE fixture_continuation_effect(id uuid PRIMARY KEY);
        """)
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+600;"))
        auth = secrets.token_hex(32)
        with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_FIXTURE="1"):
            _, first = start(stack, binary, "outbox", uri, auth)
            _, second = start(stack, binary, "outbox", uri, auth)

        def call(port, namespace, op, **fields):
            body = json.dumps(dict(deadline=deadline, **fields))
            return request(port, f"/continuation/{namespace}/{op}", body, auth)

        def accepted(port, namespace, op, **fields):
            status, body = call(port, namespace, op, **fields)
            expect(status, 200)
            return body.decode()

        def counts():
            return sql("""
                SELECT (SELECT count(*) FROM nd_submission),(SELECT count(*) FROM nd_outbox),
                       (SELECT count(*) FROM nd_outbox_continuation),
                       (SELECT count(*) FROM fixture_continuation_workflow),
                       (SELECT count(*) FROM fixture_continuation_effect);
            """)

        paused = (503, b"ADMISSION_REJECTED")
        rolled_back = (409, b"ROLLED_BACK")
        # Collision occurs after the parent append, while both quotas still have room.
        ordinary = accepted(first, "alpha", "normal", key="order:next")
        expect(call(second, "alpha", "begin", key="order"), paused)
        expect(accepted(first, "alpha", "find", key="order"), "NOT_FOUND")
        expect(accepted(second, "alpha", "find", key="order:next"), ordinary)
        expect(counts(), "1|1|0|0|0")

        expect(call(first, "beta", "parent-rollback", key="order"), rolled_back)
        expect(counts(), "1|1|0|0|0")
        parent = accepted(second, "beta", "begin", key="order")
        child = sql("""
            SELECT child_operation_id FROM nd_outbox_continuation
            WHERE parent_operation_id=:'parent' AND namespace='beta' AND child_key='order:next';
        """, parent=parent)
        expect(bool(child), True)
        # The last ordinary slot cannot finance another reservation.
        expect(call(first, "alpha", "begin", key="last"), paused)
        expect(accepted(second, "alpha", "find", key="last"), "NOT_FOUND")
        expect(counts(), "2|2|1|1|0")
        last = accepted(first, "alpha", "normal", key="last")
        expect(call(second, "beta", "child-rollback", parent=parent), rolled_back)
        expect(accepted(first, "beta", "find", key="order:next"), "NOT_FOUND")
        expect(call(first, "alpha", "normal", key="overflow"), paused)
        expect(counts(), "3|3|1|1|0")

        barrier = Barrier(2, timeout=5)

        def redeem(port):
            barrier.wait()
            return accepted(port, "beta", "redeem", parent=parent)

        with ThreadPoolExecutor(max_workers=2) as pool:
            expect(list(pool.map(redeem, (first, second))), [child, child])
        expect(accepted(first, "beta", "begin", key="order"), parent)
        expect(accepted(second, "beta", "find", key="order:next"), child)
        expect(accepted(first, "alpha", "find", key="order:next"), ordinary)
        expect(accepted(second, "alpha", "normal", key="last"), last)
        expect(call(first, "beta", "wrong-body", parent=parent), (409, b"ID_CONFLICT"))
        expect(call(second, "alpha", "normal", key="overflow"), paused)
        expect(counts(), "4|4|1|1|1")
        expect(sql("""
            SELECT e.id FROM nd_outbox_continuation c
            JOIN nd_submission s ON (s.namespace,s.tenant,s.caller_scope,s.submission_key,s.request_digest,s.operation_id)
                = (c.namespace,c.tenant,c.caller_scope,c.child_key,c.child_digest,c.child_operation_id)
            JOIN nd_outbox o ON o.operation_id=s.operation_id
            JOIN fixture_continuation_effect e ON e.id=s.operation_id
            WHERE c.parent_operation_id=:'parent';
        """, parent=parent), child)
        print("DC-18 Outbox reservation PASS: preclaimed key rollback, full writer, concurrent original-ID redemption once")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

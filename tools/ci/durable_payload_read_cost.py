"""DC-45: simultaneous verified reads of one MinIO object through Neton and PostgreSQL."""
import argparse
import json
import secrets
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import database, expect, hold_table, request, start
from durable_payload import minio


READER_LIMIT = 16


def reader_stats(sql):
    # Exclude the fixture's own observations without resetting shared counters.
    return json.loads(sql(r"""
        SELECT row_to_json(totals) FROM (
            SELECT coalesce(sum(calls),0) AS calls, coalesce(sum(rows),0) AS rows,
                   coalesce(sum(wal_bytes),0) AS statement_wal_bytes,
                   coalesce(sum(shared_blks_hit),0) AS shared_blks_hit,
                   coalesce(sum(shared_blks_read),0) AS shared_blks_read,
                   coalesce(sum(shared_blks_dirtied),0) AS shared_blks_dirtied
            FROM pg_stat_statements
            WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
              AND query ~* '\mnd_payload_reader\M' AND query NOT ILIKE '%dc45_probe%'
        ) totals;
    """))


def run(binary):
    with ExitStack() as stack:
        config, exists = minio(stack)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)
        # Each blocked storage callback occupies a connection in its fixture pool.
        ports = [start(stack, binary, "payload", uri, auth, payload=config)[1] for _ in range(4)]

        def call(op, body="", port=ports[0]):
            return request(port, f"/payload/{op}", body, auth)

        status, upload = call("begin")
        expect(status, 200)
        key, upload_token = upload.decode().split("|")
        contents = "dc45-hot-object"
        owner = f"{key}|owner"
        expect(call("put", f"{key}|{contents}"), (200, b"STORED"))
        expect(call("stage", f"{key}|{upload_token}"), (200, b"STAGED"))
        expect(call("attach", owner), (200, b"ATTACHED"))
        sql("""
            UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp()
            WHERE object_key=:'key';
        """, key=key)

        tokens = [str(uuid.uuid4()) for _ in range(READER_LIMIT)]

        def check_leases():
            rows = sql("""
                SELECT token, tenant='local' AND object_key=:'key' AND NOT available
                       AND reserved_owner IS NULL AND version=0
                       AND expires_at>statement_timestamp() AND expires_at<=statement_timestamp()+interval '8 seconds'
                       AND hard_until=expires_at+interval '22 seconds' AS dc45_probe
                FROM nd_payload_reader ORDER BY token;
            """, key=key)
            expect(rows.splitlines(), [f"{token}|t" for token in sorted(tokens)])

        stats_enabled = sql("""
            SELECT to_regclass('pg_stat_statements') IS NOT NULL
               AND current_setting('shared_preload_libraries') LIKE '%pg_stat_statements%';
        """) == "t"
        before = reader_stats(sql) if stats_enabled else None
        with ThreadPoolExecutor(max_workers=READER_LIMIT) as pool:
            with hold_table(sql, "payload_read_gate") as blocked:
                readers = [pool.submit(call, "read", f"{owner}|{token}", ports[i % len(ports)])
                           for i, token in enumerate(tokens)]
                try:
                    blocked(READER_LIMIT)
                except AssertionError as failure:
                    # Sample before releasing the gate, without logging keys, bodies or tokens.
                    outcomes = Counter()
                    for reader in readers:
                        if not reader.done():
                            outcomes["pending"] += 1
                        elif reader.exception() is not None:
                            outcomes[type(reader.exception()).__name__] += 1
                        else:
                            outcomes[f"http-{reader.result()[0]}"] += 1
                    live = sql("""
                        SELECT count(*) AS dc45_probe FROM nd_payload_reader
                        WHERE object_key=:'key' AND expires_at>clock_timestamp();
                    """, key=key)
                    raise AssertionError(f"{failure}; live leases={live}, readers={dict(outcomes)}") from failure
                check_leases()
                expect(call("read", f"{owner}|{uuid.uuid4()}"), (409, b"REFUSED"))
                expect(call("detach", owner), (200, b"DETACHED"))
                expect(sql("SELECT count(*) FROM nd_payload_ref;"), "0")
                expect(call("collect", key), (409, b"REFUSED"))
                expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "LIVE")
                expect(exists(key), True)
                check_leases()
            for reader in readers:
                expect(reader.result(), (200, contents.encode()))

        expect(sql("SELECT count(*) AS dc45_probe FROM nd_payload_reader;"), "0")
        expect(call("collect", key), (200, b"DELETED"))
        expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "DELETED")
        expect(exists(key), False)
        if before is not None:
            after = reader_stats(sql)
            delta = {field: after[field] - value for field, value in before.items()}
            if delta["calls"] <= 0 or min(delta.values()) < 0:
                raise AssertionError(f"Missing or reset reader statistics: {delta}")
            print("DC-45 pg_stat_statements nd_payload_reader deltas (reads, refusal and GC):",
                  json.dumps(delta, sort_keys=True))
        print(f"DC-45 payload PASS: {READER_LIMIT} distinct live readers, overflow refused, "
              "GC fenced until release, verified contents and cleanup")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

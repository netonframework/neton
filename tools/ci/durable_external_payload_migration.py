"""DC-51/DC-53 slice: real PostgreSQL and separate disposable source/target MinIO stores."""

import argparse
import hashlib
import http.client
import json
import secrets
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from pathlib import Path

from durable_dc03 import ROOT, database, expect, hold_table, request, start, stop
from durable_payload import minio


def run(binary):
    with ExitStack() as stack:
        source, source_exists, overwrite_source = minio(stack, fault_writer=True)
        target, target_exists, overwrite_target = minio(stack, fault_writer=True)
        source_uri, source_sql = stack.enter_context(database("payload"))
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        config = source | {"TARGET_" + key: value for key, value in target.items()} | {"TARGET_DB": uri}
        auth = secrets.token_hex(32)
        proc, port = start(stack, binary, "payload", source_uri, auth, payload=config)

        def call(op, body=""):
            return request(port, "/external-payload/" + op, body, auth)

        def source_call(op, body):
            status, result = request(port, "/payload/" + op, body.encode(), auth)
            expect(status, 200)
            return result.decode()

        key, token = source_call("begin", "managed").split("|")
        text = "copy-\u03c0"
        content = text.encode()
        digest = hashlib.sha256(content).hexdigest()
        expect(source_call("managed-put", f"{key}|{token}|{text}"), "STORED")
        expect(source_call("stage", f"{key}|{token}"), "STAGED")
        expect(source_call("attach", f"{key}|owner"), "ATTACHED")

        def inputs(batch="first", controller="controller", version=0, owner="owner"):
            return f"{controller}|{batch}|{version}|{version}|{version + 1}|{key}|{owner}|{digest}|{len(content)}|{uuid.uuid4()}"

        def recover(**kwargs):
            return call("copy", inputs(**kwargs).rsplit("|", 1)[0])

        def checkpoint():
            return sql("""
                SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch_payload),
                       (SELECT count(*) FROM fixture_import),
                       (SELECT count(*) FROM nd_payload_ref WHERE tenant='migration-target')
                FROM nd_migration_control;
            """)

        expect(call("copy", inputs(owner="unknown")), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM nd_payload WHERE tenant='migration-target';"), "0")
        overwrite_source(key, b"!" * len(content))
        expect(call("copy", inputs()), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM nd_payload WHERE tenant='migration-target';"), "0")
        overwrite_source(key, content)
        status, raw = call("prepare", inputs())
        expect(status, 200)
        staged = json.loads(raw)["objectKey"]
        expect(checkpoint(), "0|0|0|0|0")
        expect(target_exists(staged), True)
        expect(source_exists(staged), False)
        expect(call("rollback", inputs()), (409, b"REFUSED"))
        expect(checkpoint(), "0|0|0|0|0")
        expect(sql("SELECT count(*) FROM nd_payload WHERE tenant='migration-target' AND state='STAGED';"), "2")

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_renew_gate") as waiting:
                bad = pool.submit(call, "copy", inputs())
                waiting(1)
                corrupt = sql("SELECT object_key FROM nd_payload WHERE tenant='migration-target' AND state='UPLOADING';")
                overwrite_target(corrupt, b"!" * len(content))
            expect(bad.result(), (409, b"REFUSED"))
        expect(checkpoint(), "0|0|0|0|0")

        with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=10)) as lost:
            lost.request("POST", "/external-payload/copy", inputs(), {
                "Authorization": "Bearer " + auth, "Content-Type": "application/json",
            })
            deadline = time.monotonic() + 7
            while checkpoint() != "1|1|1|1|1":
                if time.monotonic() >= deadline:
                    raise AssertionError("batch did not commit before dropping its HTTP response")
                time.sleep(.02)
        stop(proc)
        overwrite_source(key, None)
        expect(source_exists(key), False)
        _, port = start(stack, binary, "payload", source_uri, auth, payload=config)
        winner = sql("SELECT object_key FROM nd_migration_batch_payload;")
        before = sql("SELECT object_key,state,upload_phase FROM nd_payload ORDER BY object_key;")
        # Any object read by the copy path would wait on one of these barriers.
        with hold_table(source_sql, "payload_read_gate"), hold_table(sql, "payload_renew_gate"):
            status, raw = recover()
        expect(status, 200)
        recovered = json.loads(raw)
        expect(recovered["receiptId"], sql("SELECT receipt_id FROM nd_migration_batch;"))
        expect(recovered["bindings"], [dict(slot="body", tenant="migration-target", objectKey=winner,
                                            digest=digest, sizeBytes=len(content))])
        expect(recover(owner="different"), (409, b"REFUSED"))
        expect(recover(controller="stale"), (409, b"REFUSED"))
        expect(recover(batch="not-committed", version=1), (200, b"null"))
        expect(sql("SELECT object_key,state,upload_phase FROM nd_payload ORDER BY object_key;"), before)
        expect(checkpoint(), "1|1|1|1|1")
        print("DC-53 PASS: restart recovers the original binding while the source object is missing, without staging a copy")
        overwrite_source(key, content)
        status, raw = call("copy", inputs())
        expect(status, 200)
        receipt = json.loads(raw)
        expect(receipt, recovered)
        expect(receipt["receiptId"], sql("SELECT receipt_id FROM nd_migration_batch;"))
        expect(receipt["bindings"], [dict(slot="body", tenant="migration-target", objectKey=winner,
                                          digest=digest, sizeBytes=len(content))])
        expect(checkpoint(), "1|1|1|1|1")

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_prepare_gate") as waiting:
                stale = pool.submit(call, "copy", inputs("second", version=1))
                waiting(1)
                sql("UPDATE nd_migration_control SET controller_until=clock_timestamp();")
                status, new_controller = call("takeover", "controller")
                expect(status, 200)
            expect(stale.result(), (409, b"REFUSED"))
        status, _ = call("copy", inputs("second", new_controller.decode(), version=1))
        expect(status, 200)
        expect(checkpoint(), "2|2|2|2|2")
        orphans = sql("""UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp()
                         WHERE tenant='migration-target' AND state<>'LIVE' RETURNING object_key;""").splitlines()
        expect(len(orphans), 5)
        expect(call("collect"), (200, b"5"))
        for orphan in orphans:
            expect(target_exists(orphan), False)
        expect(source_exists(key), True)
        expect(target_exists(key), False)
        for live in sql("SELECT object_key FROM nd_migration_batch_payload;").splitlines():
            expect(target_exists(live), True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

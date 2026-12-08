"""DC-41 joint payload guard: real Neton HTTP, independent PostgreSQL and MinIO."""
import argparse
import hashlib
import json
import secrets
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import ROOT, database, expect, hold_table, request, start, stop
from durable_payload import minio


def run(binary):
    with ExitStack() as stack:
        source, source_exists = minio(stack)
        target, target_exists = minio(stack)
        source_uri, source_sql = stack.enter_context(database("payload"))
        target_uri, target_sql = stack.enter_context(database("migration"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for filename in ("V005__migration_batches.sql", "V014__migration_cutover.sql",
                         "V016__outbox_cutover_profile.sql", "V020__migration_activation_group.sql",
                         "V027__payload_io_drain.sql", "V031__payload_migration_quiescence.sql"):
            source_sql((migrations / filename).read_text())
        target_sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        config = source | {"TARGET_" + key: value for key, value in target.items()} | {
            "TARGET_DB": target_uri, "IO_DRAIN": "1",
        }
        token = secrets.token_hex(32)

        def service():
            return start(stack, binary, "payload", source_uri, token, payload=config)

        proc, port = service()

        def call(op, body=""):
            return request(port, "/" + op, body, token)

        def ok(op, body=""):
            status, response = call(op, body)
            expect(status, 200)
            return response.decode()

        def endpoint(op):
            return "external-payload/joint-" + op

        cutover = """
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES (:'resource','plan','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,
                repeat('c',64),NULLIF(:'profile',''));
        """
        profile = ok(endpoint("profile"))
        target_sql(cutover, resource="target", profile=profile)
        source_sql("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,
                phase,verified_version,verified_digest)
            VALUES ('origin','plan',repeat('a',64),'origin-controller',clock_timestamp()+interval '1 hour',
                'FROZEN',0,repeat('c',64));
        """)
        source_sql(cutover, resource="origin", profile="")

        key, upload = ok("payload/begin", "managed").split("|")
        value = "joint-proof"
        expect(ok("payload/managed-put", f"{key}|{upload}|{value}"), "STORED")
        expect(ok("payload/stage", f"{key}|{upload}"), "STAGED")
        expect(ok("payload/attach", f"{key}|owner"), "ATTACHED")
        digest = hashlib.sha256(value.encode()).hexdigest()
        copied = json.loads(ok("external-payload/copy", f"controller|first|0|0|1|{key}|owner|{digest}|{len(value)}|{uuid.uuid4()}"))
        target_key = copied["bindings"][0]["objectKey"]
        expect(source_exists(key), True)
        expect(target_exists(target_key), True)
        target_sql("UPDATE nd_migration_control SET verified_version=1,verified_digest=repeat('d',64);")

        def assert_closed():
            expect(target_sql("SELECT phase FROM nd_migration_control;"), "FROZEN")
            expect(target_sql("SELECT count(*) FROM nd_migration_activation;"), "0")

        def refused(op):
            expect(call(endpoint(op), "controller"), (409, b"REFUSED"))
            assert_closed()

        def sealed():
            return source_sql("""
                SELECT retirement_id,tenant,drain_id,proved_at,deadline FROM nd_payload_migration_quiescence;
            """)

        refused("activate")  # no source retirement
        reader = str(uuid.uuid4())
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(source_sql, "payload_read_gate") as waiting:
                read = pool.submit(call, "payload/read", f"{key}|owner|{reader}")
                waiting(1)
                expect(ok("payload/io-drain/start", "plan|45000"), "WAITING")
                retirement = ok(endpoint("retire"), "origin-controller")
                refused("activate")
                expect(sealed(), "")
                source_sql("UPDATE nd_payload_reader SET expires_at=clock_timestamp() WHERE token=CAST(:'token' AS uuid);",
                           token=reader)
                expect(ok("payload/io-drain/status", "plan"), "QUIESCENT")
                refused("activate")
                expect(sealed(), "")  # status is not proof; the reader has not released
                refused("generic")
            expect(read.result(), (200, value.encode()))

        refused("activate")  # DB seal now exists, independent external isolation still absent
        proof = sealed()
        expect(proof.split("|")[:3], [retirement, "local", "plan"])
        stop(proc)
        _, port = service()
        refused("activate")
        refused("generic")
        expect(sealed(), proof)
        expect(source_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")
        expect(target_exists(target_key), True)
        print("DC-41 joint payload guard PASS: restart recovers source seal; missing external proof never opens target")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

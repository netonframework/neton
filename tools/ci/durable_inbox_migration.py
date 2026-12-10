"""Run the native Inbox migration harness across two disposable PostgreSQL databases."""

import json
import os
import secrets
import subprocess
import sys
import tempfile
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import ROOT, database, expect, request, start


def verify_restored_control_proofs(binary, source, source_sql, target, target_sql):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        scripts = ROOT / "neton-durable/sql/postgresql/backup"
        for uri, read_sql, resource, operations in (
            (source, source_sql, "source-ASYNC", ("retirement", "retire")),
            (target, target_sql, "target-ASYNC", ("activation", "activate")),
        ):
            body = read_sql("""
                SELECT json_build_object('plan',json_build_object(
                    'migration',c.migration_id,'planDigest',c.plan_digest,'sourceResource',p.source_resource,
                    'sourceEpoch',p.source_epoch,'targetResource',p.target_resource,'targetEpoch',p.target_epoch,
                    'targetIncarnation',p.target_incarnation,'sourceSnapshotDigest',p.source_snapshot_digest),
                    'token',c.controller_token,'digest',p.source_snapshot_digest,'version',c.manifest_version)
                FROM nd_migration_control c JOIN nd_migration_cutover p USING(resource_id,migration_id)
                WHERE c.resource_id=:'resource';
            """, resource=resource)
            table = "nd_migration_retirement" if resource == "source-ASYNC" else "nd_migration_activation"
            binding = {"RESOURCE": resource}
            _, live = start(stack, binary, "migration", uri, token, cutover=binding)
            expected = read_sql(f"SELECT receipt_id::text FROM {table} WHERE resource_id=:'resource';", resource=resource)
            for operation in operations:
                code, receipt = request(live, f"/migration/cutover/{operation}", body, token)
                expect(code, 200)
                expect(json.loads(receipt)["receiptId"], expected)
            restored_uri, restored_sql = stack.enter_context(database("receiver"))
            name = restored_sql("SELECT current_database();")
            archive, script = work / f"{resource}.dump", work / f"{resource}.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, uri], check=True)
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, archive], check=True)
            subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", restored_uri,
                            "-v", f"restored_database={name}", "-v", "restored_generation=11",
                            "-f", scripts / "prepare_inbox_restore.sql", "-f", script,
                            "-f", scripts / "quarantine_restored_inbox.sql"], check=True)
            _, restored = start(stack, binary, "migration", restored_uri, token, cutover=binding)
            for operation in operations:
                expect(request(restored, f"/migration/cutover/{operation}", body, token), (409, b"CONFLICT"))
            expect(restored_sql(f"SELECT receipt_id::text FROM {table} WHERE resource_id=:'resource';", resource=resource),
                   expected)
            rejected = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", restored_uri,
                "-c", f"UPDATE {table} SET receipt_id=receipt_id"], capture_output=True, text=True)
            assert rejected.returncode and "Restored Inbox is quarantined" in rejected.stderr, rejected.stderr
        print("DC-21 restore cutover proof PASS: historical receipts kept, restored read and replay rejected")


if __name__ == "__main__":
    binary = Path(sys.argv[1]).resolve(strict=True)
    with database("receiver") as (source, source_sql), database("receiver") as (target, target_sql):
        migration = (ROOT / "neton-durable/sql/postgresql/V032__async_result_outbox.sql").read_text()
        source_sql(migration)
        target_sql(migration)
        subprocess.run([binary, "--verify-inbox-migration"], check=True, timeout=45,
                       env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))
        verify_restored_control_proofs(binary, source, source_sql, target, target_sql)
    with database("migration") as (source, _), database("migration") as (target, _):
        subprocess.run([binary, "--verify-migration-group"], check=True, timeout=45,
                       env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))

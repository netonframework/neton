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


def verify_restored_control_proofs(binary, source, source_sql, target, target_sql, *, outbox=False):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        scripts = ROOT / "neton-durable/sql/postgresql/backup"
        family = "outbox" if outbox else "inbox"
        origin, destination = ("outbox-origin", "outbox-destination") if outbox else ("source-ASYNC", "target-ASYNC")
        suffix = "-outbox" if outbox else ""
        for uri, read_sql, resource, operations in (
            (source, source_sql, origin, ("retirement", "retire" + suffix)),
            (target, target_sql, destination, ("activation", "activate" + suffix)),
        ):
            body = read_sql("""
                SELECT json_build_object('plan',json_build_object(
                    'migration',c.migration_id,'planDigest',c.plan_digest,'sourceResource',p.source_resource,
                    'sourceEpoch',p.source_epoch,'targetResource',p.target_resource,'targetEpoch',p.target_epoch,
                    'targetIncarnation',p.target_incarnation,'sourceSnapshotDigest',p.source_snapshot_digest,
                    'outboxManaged',p.outbox_managed),
                    'token',c.controller_token,'digest',p.source_snapshot_digest,'version',c.manifest_version)
                FROM nd_migration_control c JOIN nd_migration_cutover p USING(resource_id,migration_id)
                WHERE c.resource_id=:'resource';
            """, resource=resource)
            table = "nd_migration_retirement" if resource == origin else "nd_migration_activation"
            binding = {"RESOURCE": resource}
            _, live = start(stack, binary, "migration", uri, token, cutover=binding)
            expected = read_sql(f"SELECT receipt_id::text FROM {table} WHERE resource_id=:'resource';", resource=resource)
            for operation in operations:
                code, receipt = request(live, f"/migration/cutover/{operation}", body, token)
                expect(code, 200)
                expect(json.loads(receipt)["receiptId"], expected)
            restored_uri, restored_sql = stack.enter_context(database("outbox_migration" if outbox else "receiver"))
            if outbox:
                # Provision an empty target of this resource, rather than overwriting a different writer.
                restored_sql("UPDATE nd_outbox_writer SET resource_id=:'resource',writable=false;", resource=resource)
            name = restored_sql("SELECT current_database();")
            archive, script = work / f"{resource}.dump", work / f"{resource}.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, uri], check=True)
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, archive], check=True)
            subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", restored_uri,
                            "-v", f"restored_database={name}", "-v", "restored_generation=11",
                            *(["-v", f"restored_resource={resource}"] if outbox else []),
                            "-f", scripts / f"prepare_{family}_restore.sql", "-f", script,
                            "-f", scripts / f"quarantine_restored_{family}.sql"], check=True)
            _, restored = start(stack, binary, "migration", restored_uri, token, cutover=binding)
            for operation in operations:
                expect(request(restored, f"/migration/cutover/{operation}", body, token), (409, b"CONFLICT"))
            expect(restored_sql(f"SELECT receipt_id::text FROM {table} WHERE resource_id=:'resource';", resource=resource),
                   expected)
            rejected = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", restored_uri,
                "-c", f"UPDATE {table} SET receipt_id=receipt_id"], capture_output=True, text=True)
            reason = "Restored Outbox writer is quarantined" if outbox else "Restored Inbox is quarantined"
            assert rejected.returncode and reason in rejected.stderr, rejected.stderr
        print(f"DC-21 {family} restore cutover proof PASS: historical receipts kept, restored read and replay rejected")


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

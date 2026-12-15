"""Verify the broker against disposable loopback PostgreSQL and MinIO."""
import json
import os
import signal
import subprocess
import sys
import time
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory
from xml.etree import ElementTree

from durable_dc03 import ROOT, database, expect, stop
from durable_payload_external_closure import Minio


def multipart_command(task):
    runner = ROOT / "neton-durable/build/bin" / task.removesuffix("Test") / "debugTest/test.kexe"
    return [str(runner), "--ktest_gradle_filter=neton.durable.PayloadMultipartMinioTest.realMultipartDrainClosureAndOwnerBinding"]


def crash_recovery(task, env, sql, minio):
    sql("CREATE TABLE multipart_crash_barrier (replied boolean NOT NULL)")
    command = multipart_command(task)
    with ExitStack() as stack:
        seed = subprocess.Popen(command, cwd=ROOT, env=dict(env, NETON_MULTIPART_CRASH_PHASE="seed"))
        stack.callback(stop, seed)
        deadline = time.monotonic() + 30
        while sql("SELECT replied FROM multipart_crash_barrier") != "t":
            assert seed.poll() is None and time.monotonic() < deadline, "crash fixture did not reach abort reply"
            time.sleep(.1)
        seed.kill()
        assert seed.wait(timeout=10) == -signal.SIGKILL

    def upload(owner, step):
        return sql("""SELECT object_key, multipart_id FROM nd_payload
            WHERE tenant='multipart-crash-proof' AND multipart_owner=:'owner' AND multipart_step=:'step'""",
                   owner=owner, step=step).split("|")

    open_key, open_id = upload("owner-a", "OPEN")
    uncertain_key, uncertain_id = upload("unknown-owner", "ABORTING")
    listing = minio.aws("list-parts", "--key", open_key, "--upload-id", open_id, "--output", "json", check=True)
    assert [part["PartNumber"] for part in json.loads(listing.stdout)["Parts"]] == [1]
    absent = minio.aws("list-parts", "--key", uncertain_key, "--upload-id", uncertain_id)
    assert absent.returncode and "NoSuchUpload" in absent.stderr, absent.stderr
    print("SIGKILL confirmed after MinIO abort reply; PostgreSQL retained OPEN and ABORTING", flush=True)
    result = subprocess.run(command, cwd=ROOT, env=dict(env, NETON_MULTIPART_CRASH_PHASE="recover"),
                            check=True, timeout=30, stdout=subprocess.PIPE, text=True)
    print(result.stdout, end="")
    assert "NETON_PAYLOAD_MULTIPART_CRASH_RECOVERY_EXECUTED" in result.stdout
    absent = minio.aws("list-parts", "--key", open_key, "--upload-id", open_id)
    assert absent.returncode and "NoSuchUpload" in absent.stderr, absent.stderr
    print("MinIO independently confirmed the recovered upload ID no longer exists", flush=True)

    # Keep the legacy crash fixture unversioned until all its assertions have completed.
    with database("payload") as (cancel_uri, catalog):
        migrations = ROOT / "neton-durable/sql/postgresql"
        for number in (5, 14, 16, 20, 27, 31, 38, 40, 41, 42, 43, 52, 58, 60, 61):
            migration, = migrations.glob(f"V{number:03d}__*.sql")
            catalog(migration.read_text())
        minio.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        result = subprocess.run(command, cwd=ROOT, check=True, timeout=60, stdout=subprocess.PIPE, text=True,
                                env=dict(env, NETON_MULTIPART_TEST_URI=cancel_uri,
                                         NETON_MULTIPART_CRASH_PHASE="cancel-delete"))
        print(result.stdout, end="")
        assert "NETON_PAYLOAD_CANCEL_DELETE_EXECUTED" in result.stdout
        receipts = catalog("""
            SELECT tenant,object_key,version_id FROM nd_payload JOIN nd_payload_version_delete USING (tenant,object_key)
            WHERE state='DELETED' AND cleanup_final AND settled_at IS NOT NULL ORDER BY tenant;
        """).splitlines()
        expect([row.split("|")[0] for row in receipts], ["cancel-direct", "cancel-multipart"])
        expect(catalog("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        for row in receipts:
            _, key, version = row.split("|")
            missing = minio.aws("head-object", "--key", key, "--version-id", version)
            assert missing.returncode and "(404)" in missing.stderr, missing.stderr
        print("DC-05/DC-33/DC-38 cancelled DELETE PASS: both workers stopped before GET; exact recovery without retry")

        for number in (65, 68, 80, 81):
            migration, = migrations.glob(f"V{number:03d}__*.sql")
            catalog(migration.read_text())
        result = subprocess.run(command, cwd=ROOT, check=True, timeout=60, stdout=subprocess.PIPE, text=True,
                                env=dict(env, NETON_MULTIPART_TEST_URI=cancel_uri,
                                         NETON_MULTIPART_CRASH_PHASE="cancel-part"))
        print(result.stdout, end="")
        assert "NETON_PAYLOAD_CANCEL_PART_EXECUTED" in result.stdout
        key, upload_id = catalog("""
            SELECT p.object_key,p.multipart_id FROM nd_payload p
            JOIN nd_payload_multipart_part_proof part USING (tenant,object_key)
            JOIN nd_payload_multipart_lifecycle_proof lifecycle USING (tenant,object_key)
            WHERE p.tenant='cancel-part' AND p.multipart_step='ABORTED' AND p.state='DELETED' AND p.cleanup_final
              AND p.multipart_receipts='{}'::jsonb AND p.multipart_completed_version IS NULL
              AND part.multipart_nonce=p.multipart_nonce AND part.multipart_store=p.multipart_store
              AND part.upload_id=p.multipart_id AND part.part_number=1 AND part.evidence_id='part-joined'
              AND lifecycle.operation='ABORT' AND lifecycle.upload_id=p.multipart_id AND lifecycle.evidence_id='abort-joined';
        """).split("|")
        expect(catalog("SELECT kind FROM nd_multipart_probe_drain WHERE tenant='cancel-part' ORDER BY kind;").splitlines(),
               ["MULTIPART_EXPIRED_PART", "MULTIPART_LIFECYCLE_ABORT"])
        expect(catalog("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        absent = minio.aws("list-parts", "--key", key, "--upload-id", upload_id)
        assert absent.returncode and "NoSuchUpload" in absent.stderr, absent.stderr
        print("DC-05/DC-33/DC-38 PART recovery PASS: cancelled receipts and proofs fenced; original upload aborted once")


def run(task, gradle_args):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                          "V041__payload_multipart_part_receipts.sql"):
            sql((migrations / migration).read_text())
        minio = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        access, secret = minio.credentials
        env = dict(os.environ, NETON_MULTIPART_TEST_URI=uri,
                   NETON_MULTIPART_TEST_ENDPOINT=f"http://127.0.0.1:{minio.port}",
                   NETON_MULTIPART_TEST_ACCESS=access, NETON_MULTIPART_TEST_SECRET=secret)
        env.pop("NETON_MULTIPART_CRASH_PHASE", None)
        if gradle_args == ["--prebuilt"]:
            result = subprocess.run(multipart_command(task), cwd=ROOT, env=env, check=True,
                                    timeout=300, stdout=subprocess.PIPE, text=True)
            print(result.stdout, end="")
            output = result.stdout
        else:
            subprocess.run([str(ROOT / "gradlew"), f":neton-durable:{task}", "--console=plain",
                            "--tests", "neton.durable.PayloadMultipartMinioTest", *gradle_args], cwd=ROOT,
                           check=True, timeout=300, env=env)
            report = ROOT / "neton-durable/build/test-results" / task / f"TEST-{task}.neton.durable.PayloadMultipartMinioTest.xml"
            output = "".join(ElementTree.parse(report).getroot().itertext())
        if "NETON_PAYLOAD_MULTIPART_MINIO_EXECUTED" not in output:
            raise RuntimeError("Multipart integration test did not execute")
        crash_recovery(task, env, sql, minio)


if __name__ == "__main__":
    run(sys.argv[1] if len(sys.argv) > 1 else "macosArm64Test", sys.argv[2:])

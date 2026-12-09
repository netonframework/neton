"""Verify the broker against disposable loopback PostgreSQL and MinIO."""
import os
import subprocess
import sys
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory
from xml.etree import ElementTree

from durable_dc03 import ROOT, database
from durable_payload_external_closure import Minio


def run(task, gradle_args):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql"):
            sql((migrations / migration).read_text())
        minio = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        access, secret = minio.credentials
        subprocess.run([str(ROOT / "gradlew"), f":neton-durable:{task}", "--console=plain",
                        "--tests", "neton.durable.PayloadMultipartMinioTest", *gradle_args], cwd=ROOT, check=True, timeout=300,
                       env=dict(os.environ, NETON_MULTIPART_TEST_URI=uri,
                                NETON_MULTIPART_TEST_ENDPOINT=f"http://127.0.0.1:{minio.port}",
                                NETON_MULTIPART_TEST_ACCESS=access, NETON_MULTIPART_TEST_SECRET=secret))
        report = ROOT / "neton-durable/build/test-results" / task / f"TEST-{task}.neton.durable.PayloadMultipartMinioTest.xml"
        assert "NETON_PAYLOAD_MULTIPART_MINIO_EXECUTED" in "".join(ElementTree.parse(report).getroot().itertext())


if __name__ == "__main__":
    run(sys.argv[1] if len(sys.argv) > 1 else "macosArm64Test", sys.argv[2:])

"""Run the payload closure gate against disposable loopback PostgreSQL and MinIO."""
import hashlib
import os
import secrets
import socket
import subprocess
import sys
import time
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory

from durable_dc03 import ROOT, database, expect, request, stop


class Minio:
    def __init__(self, stack, directory):
        self.stack, self.directory = stack, directory
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            self.port = sock.getsockname()[1]
        self.old = self.credentials = self.new_credentials()
        self.grants = set()
        self.body = directory / "body"
        self.body.write_bytes(b"immutable payload")
        self.log = stack.enter_context((directory / "minio.log").open("wb"))
        self.proc = self.launch()
        self.aws("create-bucket", check=True)

    @staticmethod
    def new_credentials():
        return secrets.token_hex(12), secrets.token_hex(24)

    def launch(self):
        proc = subprocess.Popen(["minio", "server", "--address", f"127.0.0.1:{self.port}",
                                 "--console-address", "127.0.0.1:0", str(self.directory / "objects")],
                                env=dict(os.environ, MINIO_ROOT_USER=self.credentials[0],
                                         MINIO_ROOT_PASSWORD=self.credentials[1]), stdout=self.log, stderr=self.log)
        self.stack.callback(stop, proc)
        deadline = time.monotonic() + 10
        while proc.poll() is None and time.monotonic() < deadline:
            try:
                if request(self.port, "/minio/health/ready")[0] == 200:
                    return proc
            except OSError:
                pass
            time.sleep(.05)
        raise AssertionError("MinIO failed to become ready")

    def aws(self, op, *args, creds=None, check=False):
        access, secret = creds or self.credentials
        return subprocess.run(["aws", "--endpoint-url", f"http://127.0.0.1:{self.port}", "s3api", op,
                               "--bucket", "neton-payload-proof", *args], check=check, capture_output=True,
                              text=True, timeout=8, env=dict(os.environ, AWS_ACCESS_KEY_ID=access,
                              AWS_SECRET_ACCESS_KEY=secret, AWS_DEFAULT_REGION="us-east-1", AWS_PAGER="",
                              AWS_MAX_ATTEMPTS="1", AWS_SESSION_TOKEN=""))

    def call(self, op, *args):
        if op == "rotate":
            self.proc.terminate()
            expect(self.proc.wait(timeout=10), 0)
            self.credentials = self.new_credentials()
            self.proc = self.launch()
            return "rotated"
        if op in ("put", "verify"):
            tenant, key, token = args
            expect(tenant, "payload-external-proof")
            if op == "verify" and tuple(args) not in self.grants:
                return "unproved"
            result = self.aws("put-object", "--key", key, "--body", str(self.body),
                              "--if-none-match", "*", creds=self.old)
            if op == "put":
                expect(result.returncode, 0)
                self.grants.add(tuple(args))
                return "stored"
            if self.credentials == self.old:
                assert result.returncode != 0 and "PreconditionFailed" in result.stderr, result.stderr
                return "unproved"
            # Graceful stop drained the old isolated server. Probe the exact key with the old
            # credential and establish that the restarted server still serves the original bytes.
            assert result.returncode != 0 and "InvalidAccessKeyId" in result.stderr, result.stderr
            self.aws("head-object", "--key", key, check=True)
            return "closed"
        key, = args
        if op == "delete":
            self.aws("delete-object", "--key", key, check=True)
            return "deleted"
        if op == "exists":
            result = self.aws("head-object", "--key", key)
            assert not result.returncode or "(404)" in result.stderr, result.stderr
            return "missing" if result.returncode else "present"
        expect(op, "digest")
        path = self.directory / "download"
        self.aws("get-object", "--key", key, str(path), check=True)
        expect(path.read_bytes(), self.body.read_bytes())
        return hashlib.sha256(path.read_bytes()).hexdigest()


def run(gradle_args):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                          "V042__payload_direct_owner.sql"):
            sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        sql("CREATE TABLE payload_minio_request (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, request text, response text);")
        directory = Path(stack.enter_context(TemporaryDirectory()))
        minio = Minio(stack, directory)
        prebuilt = gradle_args[:1] == ["--prebuilt"]
        if prebuilt:
            _, binary = gradle_args
            command = [str(Path(binary).resolve(strict=True)),
                       "--ktest_gradle_filter=neton.durable.PayloadExternalReclamationTest.durableClosureAndLastOwnerBackpressure"]
        else:
            command = [str(ROOT / "gradlew"), *gradle_args]
        proc = subprocess.Popen(command, cwd=ROOT, env=dict(os.environ, NETON_PAYLOAD_TEST_URI=uri))
        stack.callback(stop, proc)
        sequence = 1
        deadline = time.monotonic() + 300
        while proc.poll() is None:
            assert time.monotonic() < deadline, "payload test timed out"
            pending = sql("SELECT request FROM payload_minio_request WHERE id=:'id' AND response IS NULL;", id=sequence)
            if not pending:
                time.sleep(.1)
                continue
            response = minio.call(*pending.split("|"))
            sql("UPDATE payload_minio_request SET response=:'response' WHERE id=:'id';", response=response, id=sequence)
            sequence += 1
        expect(proc.returncode, 0)
        assert sequence > 10, "Runner did not execute the MinIO integration gate"


if __name__ == "__main__":
    run(sys.argv[1:] or [":neton-durable:macosArm64Test", "--console=plain"])

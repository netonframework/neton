"""Recover lost one-shot multipart Create and Abort receipts against real MinIO and PostgreSQL."""
import json
import secrets
import sys
import uuid
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from urllib.parse import parse_qs, urlsplit

from durable_dc03 import ROOT, database, expect, request, start
from durable_external_payload_migration import object_relay
from durable_outbox_copy import wait_for
from durable_payload_external_closure import Minio
from saga_forward_cutover import kill, unread_post


def run(binary):
    with ExitStack() as stack:
        store = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        activities = []
        held_kind = "INITIATE"
        committed, release, drained = Event(), Event(), Event()
        fake_404, suppress_init = Event(), Event()

        def operation(method, path):
            query = parse_qs(urlsplit(path).query, keep_blank_values=True)
            if method == "POST" and "uploads" in query:
                return "INITIATE"
            if method == "DELETE" and "uploadId" in query:
                return "ABORT"
            if method == "GET" and ("uploads" in query or "uploadId" in query):
                return "LOOKUP"
            return None

        def after(method, path, response):
            if operation(method, path) != held_kind:
                return False
            expect(response.status, 200 if held_kind == "INITIATE" else 204)
            committed.set()
            assert release.wait(8), "provider reply barrier did not release"
            drained.set()
            return True

        def inject(method, path):
            if fake_404.is_set() and operation(method, path) == "LOOKUP":
                return 404
            if suppress_init.is_set() and operation(method, path) == "INITIATE":
                return 503
            return None

        endpoint, _ = object_relay(stack, f"http://127.0.0.1:{store.port}",
                                   lambda method, path: activities.append((operation(method, path), path)), after, inject)
        stack.callback(release.set)
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for number in (27, 31, 38, 40, 41, 42, 43, 52, 58, 60, 65):
            file, = migrations.glob(f"V{number:03d}__*.sql")
            sql(file.read_text())
        sql("""
            CREATE TABLE fixture_multipart_quiescence(tenant text,object_key uuid,nonce uuid,storage_id text,
                operation text,upload_id text,evidence_id text);
        """)
        auth = secrets.token_hex(32)

        def boot(auto=False):
            access, secret = store.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "CLOSED_EXTERNAL_DRAIN": "1", "VERSIONED_MULTIPART": "1", "MULTIPART_LIFECYCLE_RECOVERY": "1",
                "AUTO": "1" if auto else "0",
            })

        proc, port = boot()

        def call(op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        def ok(op, body=""):
            status, raw = call(op, body)
            assert status == 200, (op, status, raw)
            return raw.decode()

        def evidence(key, kind, *, wrong=False):
            sql("""
                INSERT INTO fixture_multipart_quiescence
                SELECT tenant,object_key,CASE WHEN :'wrong'='t' THEN gen_random_uuid() ELSE multipart_nonce END,
                    multipart_store,:'op',multipart_id,'isolated-worker-drained'
                FROM nd_payload WHERE object_key=:'key';
            """, key=key, op=kind, wrong="t" if wrong else "f")

        def unresolved_init():
            return sql("""
                SELECT object_key,upload_token FROM nd_payload WHERE multipart_step='CREATING';
            """)

        def step(key):
            return sql("SELECT multipart_step FROM nd_payload WHERE object_key=:'key';", key=key)

        refused = (409, b"REFUSED")
        with unread_post(port, "/payload/multipart-begin", "", auth):
            assert committed.wait(8), "MinIO never committed Create"
            upload = unresolved_init()
            key, _ = upload.split("|")
            expect(call("multipart-recover-init", upload), refused)
            expect(call("io-drain/start", "failed-drain|10000"), refused)
            expect([x for x, _ in activities], ["INITIATE"])
            kill(proc)
        release.set()
        assert drained.wait(5), "original Create reply was not drained"
        held_kind = None
        proc, port = boot()
        evidence(key, "INITIATE", wrong=True)
        expect(call("multipart-recover-init", upload), refused)
        expect([x for x, _ in activities], ["INITIATE"])
        ids = lambda: [x["UploadId"] for x in json.loads(store.aws("list-multipart-uploads", "--prefix", key,
                                                                    check=True).stdout)["Uploads"] if x["Key"] == key]
        original_id, = ids()
        duplicate = json.loads(store.aws("create-multipart-upload", "--key", key, check=True).stdout)["UploadId"]
        evidence(key, "INITIATE")
        expect(call("multipart-recover-init", upload), refused)
        expect(step(key), "CREATING")
        store.aws("abort-multipart-upload", "--key", key, "--upload-id", duplicate, check=True)
        kill(proc)
        proc, port = boot(auto=True)
        wait_for(lambda: step(key), lambda phase: phase == "OPEN", "boot worker adopts the one original upload ID")
        expect(sql("SELECT multipart_id FROM nd_payload WHERE object_key=:'key';", key=key), original_id)
        expect(ok("multipart-recover-init", upload), "RECOVERED")
        expect([x for x, _ in activities].count("INITIATE"), 1)

        held_kind = "ABORT"
        committed.clear()
        release.clear()
        drained.clear()
        before = [x for x, _ in activities].count("LOOKUP")
        with unread_post(port, "/payload/multipart-abort", upload, auth):
            assert committed.wait(8), "MinIO never committed Abort"
            expect(step(key), "ABORTING")
            expect(call("multipart-recover-abort", upload), refused)
            expect(call("multipart-abort", upload), refused)
            expect([x for x, _ in activities].count("LOOKUP"), before)
            kill(proc)
        release.set()
        assert drained.wait(5), "original Abort reply was not drained"
        held_kind = None
        proc, port = boot()
        evidence(key, "ABORT")
        fake_404.set()
        expect(call("multipart-recover-abort", upload), refused)
        expect(step(key), "ABORTING")
        fake_404.clear()
        unrelated = ok("multipart-begin")
        expect(ok("multipart-abort", unrelated), "ABORTED")
        expect(step(key), "ABORTING")
        kill(proc)
        proc, port = boot(auto=True)
        wait_for(lambda: step(key), lambda phase: phase == "ABORTED", "boot worker recognizes exact upload absence")
        expect(ok("multipart-recover-abort", upload), "RECOVERED")
        expect(sql("SELECT operation,upload_id FROM nd_payload_multipart_lifecycle_proof WHERE object_key=:'key' ORDER BY operation;",
                   key=key), f"ABORT|{original_id}\nINITIATE|{original_id}")
        expect([x for x, _ in activities].count("ABORT"), 2)  # One each for the original and unrelated upload.

        suppress_init.set()
        expect(call("multipart-begin")[0], 500)
        suppress_init.clear()
        unused = unresolved_init()
        absent_key, _ = unused.split("|")
        assert absent_key != key
        evidence(absent_key, "INITIATE")
        wait_for(lambda: step(absent_key), lambda phase: phase == "CREATE_CLOSED", "complete negative listing closes once")
        expect(sql("SELECT (multipart_id IS NULL),state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=absent_key), "t|DELETED|t")
        expect([x for x, _ in activities].count("INITIATE"), 3)  # Includes the request stopped at the proxy.
        print("DC-33/DC-38 multipart lifecycle recovery PASS: original Create and Abort settle once; no blind replay")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

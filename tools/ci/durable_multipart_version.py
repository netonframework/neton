"""Recover a brokered completion whose MinIO reply was lost, without completing twice."""
import hashlib
import json
import secrets
import sys
import uuid
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from urllib.parse import parse_qs, urlsplit

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_external_payload_migration import object_relay
from durable_outbox_copy import wait_for
from durable_payload_external_closure import Minio
from multipart_probe_fault import release_after_exit, suppress_release
from durable_payload import verify_attach_atomicity
from saga_forward_cutover import kill, unread_post


def run(binary):
    with ExitStack() as stack:
        store = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        committed, release_response = Event(), Event()
        stack.callback(release_response.set)
        provider_versions, completions, deletes = [], [], []

        def completed(method, path):
            return method == "POST" and "uploadId" in parse_qs(urlsplit(path).query)

        def observe(method, path):
            if completed(method, path):
                completions.append(path)
            if method == "DELETE":
                deletes.append(parse_qs(urlsplit(path).query))

        def drop_response(method, path, response):
            if not completed(method, path) or committed.is_set():
                return False
            provider_versions.append((response.status, response.getheader("x-amz-version-id")))
            committed.set()
            assert release_response.wait(8), "the post-commit response barrier did not release"
            return True

        endpoint, hold = object_relay(stack, f"http://127.0.0.1:{store.port}", observe, drop_response)
        stack.callback(release_response.set)
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for name in ("V027__payload_io_drain.sql", "V031__payload_migration_quiescence.sql",
                     "V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                     "V041__payload_multipart_part_receipts.sql", "V042__payload_direct_owner.sql",
                     "V043__payload_external_drain_exclusion.sql", "V052__payload_closed_external_drain.sql",
                     "V058__payload_provider_version.sql", "V060__payload_multipart_version.sql"):
            sql((migrations / name).read_text())
        auth = secrets.token_hex(32)

        def boot(auto=False, versioned=True):
            access, secret = store.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "CLOSED_EXTERNAL_DRAIN": "1", "VERSIONED_MULTIPART": "1" if versioned else "0",
                "MULTIPART": "1", "AUTO": "1" if auto else "0",
            })

        proc, port = boot()

        def call(op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        def ok(op, body=""):
            status, raw = call(op, body)
            assert status == 200, (op, status, raw)
            return raw.decode()

        upload = ok("multipart-begin")
        key, _ = upload.split("|")
        content = store.body.read_bytes()
        digest = hashlib.sha256(content).hexdigest()
        etag = ok("multipart-part", f"{upload}|{content.decode()}")
        completion = f"{upload}|{etag}"
        refused = (409, b"REFUSED")
        sock = None
        try:
            with hold("POST") as at_provider:
                sock = unread_post(port, "/payload/multipart-complete", completion, auth)
                expect(at_provider(), key)
                expect(sql("SELECT multipart_step FROM nd_payload WHERE object_key=:'key';", key=key), "COMPLETING")
                pinned = sql("SELECT multipart_completion_manifest FROM nd_payload WHERE object_key=:'key';", key=key)
                expect(json.loads(pinned), [dict(number=1, etag=etag)])
                expect(call("multipart-recover-version", upload), refused)
                expect(call("multipart-complete", completion), refused)
                expect(call("multipart-collect", key), refused)
            assert committed.wait(8), "the original completion never committed at MinIO"
            status, original = provider_versions[0]
            expect(status, 200)
            assert original and original != "null"
            kill(proc)
        finally:
            release_response.set()
            if sock is not None:
                sock.close()
        expect(sql("SELECT multipart_step FROM nd_payload WHERE object_key=:'key';", key=key), "COMPLETING")
        alternate = json.loads(store.aws("put-object", "--key", key, "--body", str(store.body), check=True).stdout)["VersionId"]
        assert original != alternate
        nonce = sql("SELECT multipart_nonce FROM nd_payload WHERE object_key=:'key';", key=key)
        duplicate = json.loads(store.aws("put-object", "--key", key, "--body", str(store.body),
                                         "--metadata", f"neton-upload-nonce={nonce}", check=True).stdout)["VersionId"]
        proc, port = boot()
        expect(call("multipart-recover-version", upload), refused)
        expect(sql("SELECT multipart_step FROM nd_payload WHERE object_key=:'key';", key=key), "COMPLETING")
        stop(proc)
        store.aws("delete-object", "--key", key, "--version-id", duplicate, check=True)
        sql((migrations / "V065__payload_multipart_lifecycle_recovery.sql").read_text())
        suppress_release(sql, "MULTIPART_FIND_VERSION", "COMPLETE")
        proc, port = boot()
        expect(call("multipart-recover-version", upload)[0], 500)
        stop(proc)
        expect(sql("SELECT multipart_step,multipart_completed_version IS NULL FROM nd_payload WHERE object_key=:'key';",
                   key=key), "COMPLETING|t")
        release_after_exit(sql, key, "MULTIPART_FIND_VERSION")
        proc, port = boot(auto=True)
        wait_for(lambda: sql("SELECT multipart_completed_version FROM nd_payload WHERE object_key=:'key';", key=key),
                 lambda version: version == original, "restart janitor pins original MinIO completion")
        expect(len(completions), 1)
        expect(ok("multipart-recover-version", upload), "RECOVERED")
        legacy, legacy_port = boot(versioned=False)
        expect(request(legacy_port, "/payload/multipart-stage", f"{upload}|{digest}", auth), refused)
        expect(request(legacy_port, "/payload/multipart-collect", key, auth), refused)
        stop(legacy)
        expect(call("multipart-stage", f"{upload}|{'a' * 64}"), refused)
        expect(ok("multipart-stage", f"{upload}|{digest}"), "STAGED")
        verify_attach_atomicity(sql, call, "multipart-attach", upload)
        expect(ok("multipart-attach", upload), "ATTACHED")
        expect(ok("multipart-attach", upload), "ATTACHED")
        expect(sql("SELECT provider_version,digest FROM nd_payload WHERE object_key=:'key';", key=key), f"{original}|{digest}")
        expect(ok("multipart-read-version", f"{upload}|{uuid.uuid4()}"), content.decode())
        expect(call("multipart-read-version", f"{key}|{uuid.uuid4()}|{uuid.uuid4()}"), refused)
        expect(ok("multipart-detach", upload), "DETACHED")
        expect(call("multipart-read-version", f"{upload}|{uuid.uuid4()}"), refused)

        # The actual janitor may collect immediately after the test expires the retention clock.
        sql("UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp() WHERE object_key=:'key';", key=key)
        wait_for(lambda: sql("SELECT cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key),
                 lambda value: value == "t", "janitor verifies absence of the original version")
        missing = store.aws("head-object", "--key", key, "--version-id", original)
        assert missing.returncode != 0 and "(404)" in missing.stderr, missing.stderr
        store.aws("head-object", "--key", key, "--version-id", alternate, check=True)
        expect(len(completions), 1)
        expect(deletes, [dict(versionId=[original])])

        normal = ok("multipart-begin")
        normal_key, _ = normal.split("|")
        normal_etag = ok("multipart-part", f"{normal}|{content.decode()}")
        expect(ok("multipart-complete", f"{normal}|{normal_etag}"), "COMPLETED")
        normal_receipt = sql("SELECT multipart_completed_version FROM nd_payload WHERE object_key=:'key';", key=normal_key)
        assert normal_receipt
        expect(ok("multipart-stage", f"{normal}|{digest}"), "STAGED")
        stop(proc)
        print("DC-33/DC-38 versioned multipart PASS: one Complete; restart recovered exact version and reclaimed it without deleting its replacement")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

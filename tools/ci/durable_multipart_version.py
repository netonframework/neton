"""Recover a brokered completion whose MinIO reply was lost, without completing twice."""
import hashlib
import json
import secrets
import sys
import uuid
from concurrent.futures import ThreadPoolExecutor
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
from durable_payload import verify_attach_atomicity, verify_attach_replay
from saga_forward_cutover import kill, unread_post


def run(binary):
    with ExitStack() as stack:
        store = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        committed, release_response = Event(), Event()
        stack.callback(release_response.set)
        provider_versions, completions, deletes = [], [], []
        conflict_version = None
        conflicting_responses = []
        hold_delete, deleted, release_delete, drained = Event(), Event(), Event(), Event()

        def completed(method, path):
            return method == "POST" and "uploadId" in parse_qs(urlsplit(path).query)

        def observe(method, path):
            if completed(method, path):
                completions.append(path)
            if method == "DELETE":
                deletes.append(parse_qs(urlsplit(path).query))

        def drop_response(method, path, response):
            if method == "GET" and response.status == 404 and conflict_version is not None and (
                    parse_qs(urlsplit(path).query).get("versionId") == [conflict_version]):
                # Retain MinIO's real NoSuchVersion XML but contradict the requested version.
                del response.headers["x-amz-version-id"]
                response.headers["x-amz-version-id"] = "another-version"
                conflicting_responses.append(path)
            if method == "DELETE" and hold_delete.is_set():
                expect(response.status, 204)
                deleted.set()
                assert release_delete.wait(8), "exact DELETE response not released"
                drained.set()
                return True
            if not completed(method, path) or committed.is_set():
                return False
            provider_versions.append((response.status, response.getheader("x-amz-version-id")))
            committed.set()
            assert release_response.wait(8), "the post-commit response barrier did not release"
            return True

        endpoint, hold = object_relay(stack, f"http://127.0.0.1:{store.port}", observe, drop_response)
        stack.callback(release_delete.set)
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

        def boot(auto=False, versioned=True, recover_delete=False):
            access, secret = store.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "CLOSED_EXTERNAL_DRAIN": "1", "VERSIONED_MULTIPART": "1" if versioned else "0",
                "MULTIPART": "1", "AUTO": "1" if auto else "0",
                "VERSION_DELETE_RECOVERY": "1" if recover_delete else "0",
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
        sql("""
            CREATE FUNCTION fixture_undo_owner() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_OP='UPDATE' THEN
                    DELETE FROM nd_payload_ref WHERE tenant=NEW.tenant AND object_key=NEW.object_key;
                ELSE
                    INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (OLD.tenant,OLD.object_key,OLD.owner);
                END IF;
                RETURN NULL;
            END $$;
            CREATE TRIGGER fixture_undo_attach AFTER UPDATE OF state ON nd_payload
                FOR EACH ROW WHEN (NEW.state='LIVE') EXECUTE FUNCTION fixture_undo_owner();
        """)
        expect(call("multipart-attach", upload), refused)
        expect(sql("""
            SELECT state,(SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key')
            FROM nd_payload WHERE object_key=:'key';
        """, key=key), "STAGED|0")
        sql("DROP TRIGGER fixture_undo_attach ON nd_payload;")
        expect(ok("multipart-attach", upload), "ATTACHED")
        expect(ok("multipart-attach", upload), "ATTACHED")
        verify_attach_replay(sql, call, "multipart-attach", upload, version=original)
        expect(sql("SELECT provider_version,digest FROM nd_payload WHERE object_key=:'key';", key=key), f"{original}|{digest}")
        expect(ok("multipart-read-version", f"{upload}|{uuid.uuid4()}"), content.decode())
        expect(call("multipart-read-version", f"{key}|{uuid.uuid4()}|{uuid.uuid4()}"), refused)
        sql("""
            CREATE TRIGGER fixture_undo_detach AFTER DELETE ON nd_payload_ref
                FOR EACH ROW EXECUTE FUNCTION fixture_undo_owner();
        """)
        expect(call("multipart-detach", upload), refused)
        sql("DROP TRIGGER fixture_undo_detach ON nd_payload_ref; DROP FUNCTION fixture_undo_owner();")
        expect(ok("multipart-read-version", f"{upload}|{uuid.uuid4()}"), content.decode())
        expect(ok("multipart-detach", upload), "DETACHED")
        expect(call("multipart-read-version", f"{upload}|{uuid.uuid4()}"), refused)

        # Reattaching a LIVE object needs a new reference, not another promotion.
        # Match the reference transaction so the concurrent janitor cannot pollute the witness.
        binding = """
            SELECT state,provider_version,digest,
                   ARRAY(SELECT owner FROM nd_payload_ref WHERE object_key=:'key' ORDER BY owner)
            FROM nd_payload WHERE object_key=:'key';
        """
        expect(sql(binding, key=key), f"LIVE|{original}|{digest}|{{}}")
        sql("""
            CREATE TABLE fixture_reattach_effect(tx xid8, action text);
            CREATE FUNCTION witness_reattach() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_reattach_effect VALUES (pg_current_xact_id(), TG_OP);
                RETURN NULL;
            END $$;
            CREATE TRIGGER witness_reattach_ref AFTER INSERT ON nd_payload_ref
                FOR EACH ROW WHEN (NEW.object_key=:'key') EXECUTE FUNCTION witness_reattach();
            CREATE TRIGGER witness_reattach_state BEFORE UPDATE OF state ON nd_payload
                FOR EACH STATEMENT EXECUTE FUNCTION witness_reattach();
        """, key=key)
        try:
            expect(ok("multipart-attach", upload), "ATTACHED")
            expect(sql("""
                SELECT action FROM fixture_reattach_effect
                WHERE tx IN (SELECT tx FROM fixture_reattach_effect WHERE action='INSERT');
            """), "INSERT")
            expect(sql(binding, key=key), f"LIVE|{original}|{digest}|{{owner}}")
        finally:
            sql("""
                DROP TRIGGER witness_reattach_ref ON nd_payload_ref;
                DROP TRIGGER witness_reattach_state ON nd_payload;
                DROP FUNCTION witness_reattach();
                DROP TABLE fixture_reattach_effect;
            """)
        expect(ok("multipart-read-version", f"{upload}|{uuid.uuid4()}"), content.decode())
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
        proc, port = boot()
        conflict_version = normal_receipt
        sql("UPDATE nd_payload SET retain_until=now(),upload_until=now() WHERE object_key=:'key';", key=normal_key)
        expect(call("multipart-collect", normal_key)[0], 500)
        expect(len(conflicting_responses), 1)
        expect(sql("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=normal_key), "RETIRING|f")
        expect(call("multipart-attach", normal), refused)
        stop(proc)

        migration, = migrations.glob("V061__*.sql")
        sql(migration.read_text())
        sql("CREATE TABLE fixture_delete_quiescence(tenant text,object_key uuid,attempt_id uuid,storage_id text,version_id text);")
        proc, port = boot(recover_delete=True)
        expect(call("multipart-recover-delete", normal_key), refused)
        recovered = ok("multipart-begin")
        object_key, _ = recovered.split("|")
        part = ok("multipart-part", f"{recovered}|{content.decode()}")
        expect(ok("multipart-complete", f"{recovered}|{part}"), "COMPLETED")
        expect(ok("multipart-stage", f"{recovered}|{digest}"), "STAGED")
        expect(ok("multipart-attach", recovered), "ATTACHED")
        version = sql("SELECT provider_version FROM nd_payload WHERE object_key=:'key';", key=object_key)
        sql("UPDATE nd_payload SET retain_until=now(),upload_until=now() WHERE object_key=:'key';", key=object_key)
        expect(call("multipart-collect", object_key), refused)
        with ThreadPoolExecutor(1) as executor:
            with hold("GET") as blocked:
                read = executor.submit(call, "multipart-read-version", f"{recovered}|{uuid.uuid4()}")
                expect(blocked(), object_key)
                expect(ok("multipart-detach", recovered), "DETACHED")
                expect(call("multipart-read-version", f"{recovered}|{uuid.uuid4()}"), refused)
                expect(sql("SELECT count(*) FROM nd_payload_reader WHERE object_key=:'key';", key=object_key), "1")
                expect(call("multipart-collect", object_key), refused)
                expect(sql("SELECT count(*) FROM nd_payload_version_delete;"), "0")
            expect(read.result(timeout=8), (200, content))
        expect(sql("SELECT count(*) FROM nd_payload_reader WHERE object_key=:'key';", key=object_key), "0")
        hold_delete.set()
        with unread_post(port, "/payload/multipart-collect", object_key, auth):
            assert deleted.wait(8), "MinIO did not commit the admitted DELETE"
            attempt = sql("SELECT attempt_id FROM nd_payload_version_delete WHERE object_key=:'key';", key=object_key)
            uuid.UUID(attempt)
            expect(call("multipart-attach", recovered), refused)
            expect(call("multipart-recover-delete", object_key), refused)
            kill(proc)
        release_delete.set()
        assert drained.wait(5), "old DELETE executor not drained"
        hold_delete.clear()
        proc, port = boot(recover_delete=True)
        expect(call("multipart-attach", recovered), refused)
        expect(call("multipart-collect", object_key), refused)
        sql("""
            INSERT INTO fixture_delete_quiescence SELECT tenant,object_key,gen_random_uuid(),storage_id,version_id
            FROM nd_payload_version_delete;
        """)
        expect(call("multipart-recover-delete", object_key), refused)
        expect(sql("""
            SELECT state,cleanup_final,settled_at IS NULL,version_id,attempt_id FROM nd_payload
            JOIN nd_payload_version_delete USING (tenant,object_key);
        """), f"RETIRING|f|t|{version}|{attempt}")
        sql("""
            INSERT INTO fixture_delete_quiescence SELECT tenant,object_key,attempt_id,storage_id,version_id
            FROM nd_payload_version_delete;
        """)
        expect(ok("multipart-recover-delete", object_key), "COLLECTED")
        expect(ok("multipart-recover-delete", object_key), "COLLECTED")
        expect(sql("""
            SELECT state,cleanup_final,settled_at IS NOT NULL,attempt_id FROM nd_payload
            JOIN nd_payload_version_delete USING (tenant,object_key);
        """), f"DELETED|t|t|{attempt}")
        expect(call("multipart-attach", recovered), refused)
        expect(sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=object_key), "0")
        expect(deletes, [dict(versionId=[v]) for v in (original, normal_receipt, version)])
        expect(len(completions), 3)
        stop(proc)
        print("DC-33/DC-38 versioned multipart PASS: owner rollback, reader exclusion, exact absence and one-shot restart recovery")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

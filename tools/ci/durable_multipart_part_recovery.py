"""Recover an expired, unresolved Part with real Neton HTTP, PostgreSQL and MinIO."""
import http.client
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
from durable_payload_external_closure import Minio
from multipart_probe_fault import release_after_exit, suppress_release
from saga_forward_cutover import kill, unread_post


def run(binary):
    with ExitStack() as stack:
        store = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        wire = []
        committed, release, drained = Event(), Event(), Event()
        held = "PART"
        drop_held = True
        fenced_part = None
        bare_404 = Event()

        def identify(method, path):
            url = urlsplit(path)
            query = parse_qs(url.query, keep_blank_values=True)
            key = url.path.rsplit("/", 1)[-1]
            upload_id = query.get("uploadId", [None])[0]
            part_number = query.get("partNumber", [None])[0]
            if method == "POST" and "uploads" in query:
                return "CREATE", key, None, None
            if method == "PUT" and upload_id is not None and part_number is not None:
                return "PART", key, upload_id, part_number
            if method == "DELETE" and upload_id is not None:
                return "ABORT", key, upload_id, None
            if method == "GET" and upload_id is not None:
                return "PROBE", key, upload_id, None
            return method, key, upload_id, part_number

        def after(method, path, response):
            operation, _, _, _ = identify(method, path)
            if operation != held:
                return False
            expect(response.status, 200 if operation == "PART" else 204)
            drop = drop_held
            committed.set()
            assert release.wait(30), f"held MinIO {operation} reply was not released"
            drained.set()
            return drop

        def inject(method, path):
            request_id = identify(method, path)
            if request_id == fenced_part:
                return 403
            if bare_404.is_set() and request_id[0] == "PROBE":
                return 404
            return None

        endpoint, _ = object_relay(stack, f"http://127.0.0.1:{store.port}",
                                   lambda method, path: wire.append(identify(method, path)), after, inject)
        stack.callback(release.set)
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for number in (27, 31, 38, 40, 41, 42, 43, 52, 58, 60, 65, 68):
            file, = migrations.glob(f"V{number:03d}__*.sql")
            sql(file.read_text())
        sql("""
            CREATE TABLE fixture_multipart_quiescence(tenant text,object_key uuid,nonce uuid,storage_id text,
                operation text,upload_id text,evidence_id text);
            CREATE TABLE fixture_payload_part_quiescence(tenant text,object_key uuid,nonce uuid,storage_id text,
                upload_id text,attempt_id uuid,part_number integer,evidence_id text);
        """)
        auth = secrets.token_hex(32)

        def boot():
            access, secret = store.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "CLOSED_EXTERNAL_DRAIN": "1", "VERSIONED_MULTIPART": "1", "MULTIPART_LIFECYCLE_RECOVERY": "1",
                "MULTIPART_PART_RECOVERY": "1", "AUTO": "0",
            })

        proc, port = boot()

        def call(op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        def ok(op, body=""):
            status, raw = call(op, body)
            expect(status, 200)
            return raw.decode()

        def arm_part_reply():
            nonlocal held, drop_held
            committed.clear()
            release.clear()
            drained.clear()
            drop_held = False
            held = "PART"

        def read_reply(sock):
            with http.client.HTTPResponse(sock) as reply:
                reply.begin()
                return reply.status, reply.read()

        def upload_facts(key):
            return sql("""
                SELECT tenant,multipart_nonce,multipart_store,multipart_id FROM nd_payload
                WHERE object_key=:'key' AND multipart_part_recovery AND multipart_lifecycle_recovery
                  AND multipart_step='OPEN';
            """, key=key).split("|")

        upload = ok("multipart-begin")
        key, _ = upload.split("|")
        tenant, nonce, storage_id, upload_id = upload_facts(key)
        create = ("CREATE", key, None, None)
        part = ("PART", key, upload_id, "1")
        abort = ("ABORT", key, upload_id, None)
        probe = ("PROBE", key, upload_id, None)
        refused = (409, b"REFUSED")
        contents = "MinIO committed this part; Neton never saw the reply"
        part_route = "multipart-abort-expired-part"

        def state():
            return sql("""
                SELECT multipart_step,coalesce(multipart_part_attempt::text,'-'),
                    coalesce(multipart_part_number::text,'-'),multipart_receipts::text
                FROM nd_payload WHERE object_key=:'key';
            """, key=key)

        def proof():
            return sql("""
                SELECT tenant,object_key,multipart_nonce,multipart_store,upload_id,attempt_id,part_number,evidence_id
                FROM nd_payload_multipart_part_proof WHERE object_key=:'key';
            """, key=key)

        with unread_post(port, "/payload/multipart-part", f"{upload}|{contents}", auth):
            try:
                assert committed.wait(8), "MinIO never returned success for the Part"
                phase, attempt_id, number, receipts = state().split("|")
                expect((phase, number, receipts), ("PART", "1", "{}"))
                assert attempt_id != "-"
                listed = json.loads(store.aws("list-parts", "--key", key, "--upload-id", upload_id, check=True).stdout)
                provider_part, = listed["Parts"]
                expect((provider_part["PartNumber"], provider_part["Size"]), (1, len(contents.encode())))
                expect(call(part_route, upload), refused)
                expect(call("multipart-abort", upload), refused)
                expect(wire, [create, part])
                kill(proc)
            finally:
                release.set()
        assert drained.wait(5), "original Part reply did not leave the relay"
        held = None
        proc, port = boot()
        expect(call(part_route, upload), refused)
        # Move only the durable expiry clock edge. Record the provider attempt unchanged.
        expect(sql("""
            UPDATE nd_payload SET upload_until=clock_timestamp()-interval '1 second'
            WHERE object_key=:'key' AND multipart_step='PART' AND multipart_part_attempt=:'attempt'
            RETURNING upload_until<clock_timestamp();
        """, key=key, attempt=attempt_id), "t")
        expect(call(part_route, upload), refused)
        expect(call("multipart-abort", upload), refused)
        sql("""
            INSERT INTO fixture_payload_part_quiescence VALUES
                (:'tenant',:'key',:'nonce',:'store',:'id',gen_random_uuid(),1,'wrong-attempt'),
                (:'tenant',:'key',:'nonce',:'store',:'id',:'attempt',2,'wrong-part');
        """, tenant=tenant, key=key, nonce=nonce, store=storage_id, id=upload_id, attempt=attempt_id)
        expect(call(part_route, upload), refused)
        expect(state(), f"PART|{attempt_id}|1|{{}}")
        expect(proof(), "")
        expect(wire, [create, part])

        sql("""
            INSERT INTO fixture_payload_part_quiescence VALUES
                (:'tenant',:'key',:'nonce',:'store',:'id',:'attempt',1,'original-part-executor-drained');
        """, tenant=tenant, key=key, nonce=nonce, store=storage_id, id=upload_id, attempt=attempt_id)
        suppress_release(sql, "MULTIPART_EXPIRED_PART", "ABORTING")
        expect(call(part_route, upload)[0], 500)
        kill(proc)
        expect(state(), f"PART|{attempt_id}|1|{{}}")
        expect(proof(), "")
        expect(wire, [create, part])
        release_after_exit(sql, key, "MULTIPART_EXPIRED_PART")
        proc, port = boot()
        held = "ABORT"
        committed.clear()
        release.clear()
        drained.clear()
        original_proof = "|".join((tenant, key, nonce, storage_id, upload_id, attempt_id, "1", "original-part-executor-drained"))
        with unread_post(port, f"/payload/{part_route}", upload, auth):
            try:
                assert committed.wait(8), "MinIO never returned success for the authorized Abort"
                expect(state(), "ABORTING|-|-|{}")
                expect(proof(), original_proof)
                expect(call(part_route, upload), refused)
                expect(call("multipart-recover-abort", upload), refused)
                expect(wire, [create, part, abort])
                kill(proc)
            finally:
                release.set()
        assert drained.wait(5), "original Abort reply did not leave the relay"
        held = None
        proc, port = boot()
        sql("""
            INSERT INTO fixture_multipart_quiescence VALUES
                (:'tenant',:'key',:'nonce',:'store','ABORT',:'id','original-abort-executor-drained');
        """, tenant=tenant, key=key, nonce=nonce, store=storage_id, id=upload_id)
        bare_404.set()
        try:
            expect(call("multipart-recover-abort", upload), refused)
            expect(state(), "ABORTING|-|-|{}")
        finally:
            bare_404.clear()
        expect(ok("multipart-recover-abort", upload), "RECOVERED")
        expect(state(), "ABORTED|-|-|{}")
        expect(proof(), original_proof)
        expect(sql("""
            SELECT operation,upload_id,evidence_id FROM nd_payload_multipart_lifecycle_proof
            WHERE object_key=:'key';
        """, key=key), f"ABORT|{upload_id}|original-abort-executor-drained")
        expect(ok("multipart-recover-abort", upload), "RECOVERED")
        expect(call(part_route, upload), refused)
        expect(wire, [create, part, abort, probe, probe])
        print("DC-33/DC-38 V068 multipart Part recovery PASS: exact expired attempt, one Abort, no Part replay or receipt")

        # Keep the writer alive: only the provider-side write is over, not the local receipt path.
        recovery_proc, recovery_port = boot()
        before = len(wire)
        upload = ok("multipart-begin")
        key, _ = upload.split("|")
        tenant, nonce, storage_id, upload_id = upload_facts(key)
        create = ("CREATE", key, None, None)
        part = ("PART", key, upload_id, "1")
        abort = ("ABORT", key, upload_id, None)
        arm_part_reply()
        with unread_post(port, "/payload/multipart-part", f"{upload}|{contents}", auth) as old_call:
            try:
                assert committed.wait(8), "MinIO did not finish the live writer's Part"
                phase, attempt_id, number, receipts = state().split("|")
                expect((phase, number, receipts), ("PART", "1", "{}"))
                expect(str(uuid.UUID(attempt_id)), attempt_id)
                expect(wire[before:], [create, part])
                # The complete provider response has reached the relay. Refuse any further
                # PUT for this upload/part while keeping the original success reply held.
                fenced_part = part
                expect(sql("""
                    UPDATE nd_payload SET upload_until=clock_timestamp()-interval '1 second'
                    WHERE object_key=:'key' AND multipart_step='PART' AND multipart_part_attempt=:'attempt'
                    RETURNING upload_until<clock_timestamp();
                """, key=key, attempt=attempt_id), "t")
                sql("""
                    INSERT INTO fixture_payload_part_quiescence VALUES
                        (:'tenant',:'key',:'nonce',:'store',:'id',:'attempt',1,'provider-part-complete-ingress-fenced');
                """, tenant=tenant, key=key, nonce=nonce, store=storage_id, id=upload_id, attempt=attempt_id)
                expect(request(recovery_port, f"/payload/{part_route}", upload, auth), (200, b"ABORTED"))
                expect(state(), "ABORTED|-|-|{}")
                live_proof = "|".join((tenant, key, nonce, storage_id, upload_id, attempt_id, "1",
                                      "provider-part-complete-ingress-fenced"))
                expect(proof(), live_proof)
                expect(proc.poll(), None)
                expect(recovery_proc.poll(), None)
                expect(drained.is_set(), False)
            finally:
                release.set()
            expect(read_reply(old_call), refused)
        assert drained.wait(5), "the successful stale Part reply was not released"
        held = None
        expect(state(), "ABORTED|-|-|{}")
        expect(proof(), live_proof)
        expect(wire[before:], [create, part, abort])
        print("DC-33/DC-38 V068 late Part receipt PASS: stale writer refused without reopening the upload")

        # The tracked fast path still writes normal receipts, with a fresh UUID per use of part 1.
        before = len(wire)
        upload = ok("multipart-begin")
        key, _ = upload.split("|")
        _, _, _, upload_id = upload_facts(key)
        attempts = []
        accepted = {}
        for value in ("original part 1", "replacement bytes for part 1"):
            arm_part_reply()
            with unread_post(port, "/payload/multipart-part", f"{upload}|{value}", auth) as happy_call:
                try:
                    assert committed.wait(8), "MinIO did not commit the normal tracked Part"
                    phase, attempt_id, number, prior = state().split("|")
                    expect((phase, number, json.loads(prior)), ("PART", "1", accepted))
                    expect(str(uuid.UUID(attempt_id)), attempt_id)
                    assert attempt_id not in attempts, "part number reuse inherited the old attempt"
                    attempts.append(attempt_id)
                finally:
                    release.set()
                status, etag = read_reply(happy_call)
                expect(status, 200)
            assert drained.wait(5), "normal Part reply was not released"
            held = None
            phase, attempt_id, number, receipts = state().split("|")
            expect((phase, attempt_id, number), ("OPEN", "-", "-"))
            assert etag
            accepted = {"1": {"etag": etag.decode(), "size": len(value.encode())}}
            expect(json.loads(receipts), accepted)
            expect(proof(), "")
        expect(ok("multipart-abort", upload), "ABORTED")
        expect(wire[before:], [("CREATE", key, None, None), ("PART", key, upload_id, "1"),
                              ("PART", key, upload_id, "1"), ("ABORT", key, upload_id, None)])
        print("V068 tracked multipart Part PASS: normal receipts and a fresh attempt for a reused part number")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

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
        failed_abort = None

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
            if operation(method, path) == "ABORT" and urlsplit(path).path.endswith(f"/{failed_abort}"):
                return 503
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
        for number in (27, 31, 38, 40, 41, 42, 43, 52, 58, 60, 65, 80):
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
        expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        # Isolate the lost Abort from a concurrent probe crash, injected separately below.
        kill(proc)
        proc, port = boot()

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
        sql("""
            CREATE SEQUENCE delete_witness;
            CREATE FUNCTION suppress_probe_release() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF EXISTS (SELECT FROM nd_payload WHERE object_key=OLD.object_key AND multipart_step='ABORTED') THEN
                    PERFORM nextval('delete_witness');
                    RETURN NULL;
                END IF;
                RETURN OLD;
            END $$;
            CREATE TRIGGER suppress_probe_release BEFORE DELETE ON nd_payload_external_probe
                FOR EACH ROW EXECUTE FUNCTION suppress_probe_release();
        """)
        expect(call("multipart-recover-abort", upload)[0], 500)
        expect(sql("SELECT is_called FROM delete_witness;"), "t")
        expect(step(key), "ABORTING")
        expect(sql("SELECT count(*) FROM nd_payload_multipart_lifecycle_proof WHERE operation='ABORT';"), "0")
        token = sql("SELECT token FROM nd_payload_external_probe WHERE object_key=:'key' "
                    "AND kind='MULTIPART_LIFECYCLE_ABORT';", key=key)
        uuid.UUID(token)
        kill(proc)
        proc, port = boot()
        before = len(activities)
        expect(call("multipart-recover-abort", upload), refused)
        expect(len(activities), before)
        unlock = "SELECT nd_release_multipart_probe('payload-external-proof',:'key',:'token');"
        expect(sql(unlock, key=key, token=token), "f")
        # The old process exited after the relay completed the lookup. Its exact
        # probe can now be attested independently of the original Abort proof.
        sql("""
            DROP TRIGGER suppress_probe_release ON nd_payload_external_probe;
            INSERT INTO nd_multipart_probe_drain(tenant,object_key,store,nonce,kind,token,evidence_id)
            SELECT p.tenant,p.object_key,p.multipart_store,p.multipart_nonce,x.kind,x.token,'lookup-drained'
            FROM nd_payload p JOIN nd_payload_external_probe x USING(tenant,object_key)
            WHERE x.token=:'token';
        """, token=token)
        expect(sql(unlock, key=key, token=uuid.uuid4()), "f")
        expect(sql(unlock.replace("payload-external-proof", "local"), key=key, token=token), "f")
        expect(sql("BEGIN; CREATE TABLE nd_payload_restore_quarantine(id int); " + unlock + " ROLLBACK;",
                   key=key, token=token), "f")
        expect(sql(unlock, key=key, token=token), "t")
        expect(sql(unlock, key=key, token=token), "f")
        expect(step(key), "ABORTING")
        kill(proc)
        proc, port = boot(auto=True)
        wait_for(lambda: step(key), lambda phase: phase == "ABORTED", "boot worker recognizes exact upload absence")
        expect(sql("SELECT evidence_id FROM nd_multipart_probe_drain WHERE token=:'token';", token=token), "lookup-drained")
        expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        print("DC-38 multipart probe PASS: atomic settlement, isolated restart and exact audited release")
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

        kill(proc)
        proc, port = boot()
        failed_upload = ok("multipart-begin")
        failed_abort, _ = failed_upload.split("|")
        failed_id = sql("SELECT multipart_id FROM nd_payload WHERE object_key=:'key';", key=failed_abort)
        healthy = [ok("multipart-begin").split("|")[0] for _ in range(10)]
        live = ok("multipart-begin").split("|")[0]
        kill(proc)
        # The first Abort fails before MinIO. Keep its recovery phase failing across
        # polls; sequence advances survive rollback of the failed scheduling UPDATE.
        sql("""
            UPDATE nd_payload SET upload_until=now()-CASE WHEN object_key=:'failed'
                THEN interval '2 seconds' ELSE interval '1 second' END,
                retain_until=now(),next_cleanup_at=now()
            WHERE object_key=:'failed' OR object_key=ANY(:'healthy'::uuid[]);
            CREATE SEQUENCE fixture_lookup_failures;
            CREATE FUNCTION fixture_fail_lookup() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval('fixture_lookup_failures');
                RAISE EXCEPTION 'injected multipart lookup failure';
            END $$;
            CREATE TRIGGER fixture_fail_lookup BEFORE UPDATE OF next_cleanup_at ON nd_payload
                FOR EACH ROW WHEN (OLD.multipart_step='ABORTING' AND OLD.object_key=:'failed')
                EXECUTE FUNCTION fixture_fail_lookup();
        """, failed=failed_abort, healthy="{" + ",".join(healthy) + "}")
        before = len(activities)
        proc, port = boot(auto=True)

        def collected():
            return sql("""
                SELECT count(*) FROM nd_payload WHERE object_key=ANY(:'healthy'::uuid[])
                  AND multipart_step='ABORTED' AND state='DELETED' AND cleanup_final;
            """, healthy="{" + ",".join(healthy) + "}")

        wait_for(collected, lambda count: count == str(len(healthy)), "healthy uploads reclaimed during lookup failures")
        assert int(sql("SELECT last_value FROM fixture_lookup_failures;")) >= 2
        kill(proc)
        sql("DROP TRIGGER fixture_fail_lookup ON nd_payload;")
        failed_abort_key = failed_abort
        failed_abort = None
        proc, port = boot(auto=True)
        wait_for(lambda: sql("""
            SELECT multipart_step,upload_phase,cleanup_final,next_cleanup_at>now()
            FROM nd_payload WHERE object_key=:'key';
        """, key=failed_abort_key), lambda row: row == "ABORTING|EXTERNAL_CLAIMED|f|t",
                 "restart retries lookup without closing an unproved Abort")
        expect(call("multipart-abort", failed_upload), refused)
        expect(call("multipart-collect", failed_abort_key), refused)
        expect(step(live), "OPEN")
        aborted = [urlsplit(path).path.rsplit("/", 1)[-1] for op, path in activities[before:] if op == "ABORT"]
        expect(aborted[0], failed_abort_key)
        expect(sorted(aborted[1:]), sorted(healthy))
        remaining = json.loads(store.aws("list-multipart-uploads", check=True).stdout)["Uploads"]
        expect(sorted(x["Key"] for x in remaining), sorted([failed_abort_key, live]))
        expect([x["UploadId"] for x in remaining if x["Key"] == failed_abort_key], [failed_id])
        print("DC-38 multipart cleanup PASS: restart isolates failed Abort and recurring lookup faults without replay")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

"""Verify a direct upload's pinned provider version over real Neton HTTP, PostgreSQL and MinIO."""
import json
import secrets
import sys
import uuid
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_payload_external_closure import Minio
from durable_payload import verify_attach_atomicity, verify_attach_replay
from direct_probe_fault import block_release, reconcile


def run(binary):
    with ExitStack() as stack:
        store = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for name in ("V027__payload_io_drain.sql", "V031__payload_migration_quiescence.sql",
                     "V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                     "V041__payload_multipart_part_receipts.sql", "V042__payload_direct_owner.sql",
                     "V043__payload_external_drain_exclusion.sql", "V052__payload_closed_external_drain.sql",
                     "V058__payload_provider_version.sql", "V060__payload_multipart_version.sql",
                     "V061__payload_exact_delete_recovery.sql", "V082__direct_probe_reconciliation.sql",
                     "V083__direct_probe_attestation.sql"):
            sql((migrations / name).read_text())
        sql("""
            CREATE TABLE fixture_external_closure (tenant text,object_key uuid,token uuid);
            CREATE TABLE fixture_external_version (object_key uuid,token uuid,version text,PRIMARY KEY(object_key,token));
        """)
        auth = secrets.token_hex(32)
        tenant = "payload-external-proof"

        def boot():
            access, secret = store.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": f"http://127.0.0.1:{store.port}", "BUCKET": "neton-payload-proof",
                "ACCESS": access, "SECRET": secret, "DIRECT": "1", "DIRECT_TENANT": tenant,
                "CLOSED_EXTERNAL_DRAIN": "1", "VERSIONED_DIRECT": "1", "AUTO": "0",
            })

        proc, port = boot()

        def call(op, body):
            return request(port, f"/payload/{op}", body, auth)

        def ok(op, body=""):
            code, raw = call(op, body)
            if code != 200:
                failed = sql("""
                    SELECT p.state,p.upload_phase,COALESCE(p.provider_version,''),
                      COALESCE((SELECT x.kind FROM nd_payload_external_probe x WHERE x.object_key=p.object_key),'')
                    FROM nd_payload p;
                """)
                raise AssertionError((op, code, raw, failed))
            return raw.decode()

        def retry_after_worker_exit(op, kind, phase):
            nonlocal proc, port
            block_release(sql, kind)
            expect(call(op, upload)[0], 500)
            stop(proc)
            probe = sql("SELECT token FROM nd_payload_external_probe WHERE kind=:'kind';", kind=kind)
            uuid.UUID(probe)
            sql("DROP TRIGGER block_direct_probe ON nd_payload_external_probe; DROP FUNCTION block_direct_probe();")
            attest = """
                INSERT INTO nd_direct_probe_attestation(tenant,object_key,direct_owner,upload_digest,kind,token,evidence_id)
                SELECT tenant,object_key,direct_owner,encode(sha256(convert_to(upload_token::text,'UTF8')),'hex'),
                       :'kind',:'probe','exit-witness' FROM nd_payload WHERE object_key=:'key';
            """
            sql(attest, key=key, kind=kind, probe=str(uuid.uuid4()))
            proc, port = boot()
            expect(ok("direct-release-probes"), "0")
            expect(call(op, upload), refused)
            expect(sql("SELECT token FROM nd_payload_external_probe;"), probe)
            sql(attest, key=key, kind=kind, probe=probe)
            sql("""
                CREATE FUNCTION skip_release_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RETURN NULL; END $$;
                CREATE TRIGGER skip_release_receipt BEFORE INSERT ON nd_direct_probe_drain
                    FOR EACH ROW EXECUTE FUNCTION skip_release_receipt();
            """)
            expect(call("direct-release-probes", "")[0], 500)
            expect(sql("SELECT token FROM nd_payload_external_probe;"), probe)
            stop(proc)
            sql("DROP TRIGGER skip_release_receipt ON nd_direct_probe_drain; DROP FUNCTION skip_release_receipt();")
            proc, port = boot()
            expect(ok("direct-release-probes"), "1")
            expect(ok("direct-release-probes"), "0")
            expect(sql("SELECT evidence_id FROM nd_direct_probe_drain WHERE token=:'probe';", probe=probe), "exit-witness")
            expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
            expect(sql("SELECT state,provider_version IS NULL,upload_phase FROM nd_payload;"), "UPLOADING|t|" + phase)

        upload = ok("direct-begin")
        key, token = upload.split("|")
        expect(ok("direct-claim", upload), "CLAIMED")
        original = ok("direct-put-version", f"{key}|immutable payload")
        assert original and original != "null"
        alternate = json.loads(store.aws("put-object", "--key", key, "--body", str(store.body), check=True).stdout)["VersionId"]
        assert original != alternate
        stop(proc)
        expect(store.call("rotate"), "rotated")
        rejected = store.aws("put-object", "--key", key, "--body", str(store.body), creds=store.old)
        assert rejected.returncode != 0 and "InvalidAccessKeyId" in rejected.stderr, rejected.stderr
        proc, port = boot()
        sql("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',:'token');",
            tenant=tenant, key=key, token=token)
        block_release(sql, "DIRECT_CLOSE")
        expect(call("direct-close", upload)[0], 500)
        stop(proc)
        expect(sql("SELECT upload_phase FROM nd_payload;"), "EXTERNAL_CLAIMED")
        reconcile(stack, uri, sql, upload, "DIRECT_CLOSE", restore=True)
        proc, port = boot()
        refused = (409, b"REFUSED")
        retry_after_worker_exit("direct-close", "DIRECT_CLOSE", "EXTERNAL_CLAIMED")
        expect(ok("direct-close", upload), "CLOSED")
        expect(call("direct-stage", upload), refused)
        expect(call("direct-stage-version", upload), refused)
        sql("INSERT INTO fixture_external_version VALUES (:'key',:'token',:'version');", key=key, token=token, version=original)
        block_release(sql, "DIRECT_VERIFY")
        expect(call("direct-stage-version", upload)[0], 500)
        stop(proc)
        expect(sql("SELECT state,provider_version IS NULL FROM nd_payload;"), "UPLOADING|t")
        reconcile(stack, uri, sql, upload, "DIRECT_VERIFY", restore=True)
        proc, port = boot()
        retry_after_worker_exit("direct-stage-version", "DIRECT_VERIFY", "EXTERNAL_CLOSED")
        expect(ok("direct-stage-version", upload), "STAGED")
        verify_attach_atomicity(sql, call, "direct-attach", upload)
        expect(ok("direct-attach", upload), "ATTACHED")
        expect(ok("direct-attach", upload), "ATTACHED")
        verify_attach_replay(sql, call, "direct-attach", upload, version=original)
        expect(sql("SELECT provider_version FROM nd_payload WHERE object_key=:'key';", key=key), original)
        sql("""
            DO $$ BEGIN
                UPDATE nd_payload SET provider_version='replacement' WHERE provider_version IS NOT NULL;
                RAISE EXCEPTION 'provider version rewrite was accepted';
            EXCEPTION WHEN raise_exception THEN
                IF SQLERRM <> 'verified payload version is immutable' THEN RAISE; END IF;
            END $$;
        """)
        stop(proc)
        _, port = boot()
        expect(call("direct-read-version", f"{key}|{alternate}|{uuid.uuid4()}"), refused)
        expect(call("read", f"{key}|owner|{uuid.uuid4()}"), refused)
        expect(ok("direct-read-version", f"{key}|{original}|{uuid.uuid4()}"), "immutable payload")
        expect(ok("direct-detach", upload), "DETACHED")
        sql("UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp() WHERE object_key=:'key';", key=key)
        expect(call("direct-collect", key), refused)
        expect(ok("direct-collect-version", key), "COLLECTED")
        expect(ok("direct-collect-version", key), "COLLECTED")
        missing = store.aws("head-object", "--key", key, "--version-id", original)
        assert missing.returncode != 0 and "(404)" in missing.stderr, missing.stderr
        store.aws("head-object", "--key", key, "--version-id", alternate, check=True)
        expect(sql("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key), "DELETED|t")
        print("DC-33/DC-38 direct provider version PASS: original receipt survives restart; same-byte newer version cannot replace it and is not deleted")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve())

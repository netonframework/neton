"""Exact-version DELETE recovery over real PostgreSQL, Neton HTTP and MinIO."""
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

from durable_dc03 import ROOT, database, expect, request, start
from durable_external_payload_migration import object_relay
from durable_outbox_copy import wait_for
from durable_payload import verify_reference_binding
from durable_payload_external_closure import Minio
from saga_forward_cutover import kill, unread_post
from direct_probe_fault import block_release, reconcile


def run(binary, multipart):
    with ExitStack() as stack:
        store = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        extra = (65, 80, 81) if multipart else ()
        for number in (27, 31, 38, 40, 41, 42, 43, 52, 58, 60, 61, *extra, 82, 83):
            migration, = migrations.glob(f"V{number:03d}__*.sql")
            sql(migration.read_text())
        sql("""
            CREATE TABLE fixture_external_closure (tenant text,object_key uuid,token uuid);
            CREATE TABLE fixture_external_version (object_key uuid,token uuid,version text,PRIMARY KEY(object_key,token));
            CREATE TABLE fixture_delete_quiescence (tenant text,object_key uuid,attempt_id uuid,storage_id text,version_id text);
            CREATE TABLE probe_commits(kind text PRIMARY KEY);
            CREATE SEQUENCE delete_probe_attempts;
            CREATE FUNCTION witness_delete_probe() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('delete_probe_attempts'); RETURN NEW; END $$;
            CREATE TRIGGER witness_delete_probe BEFORE INSERT ON nd_payload_external_probe
                FOR EACH ROW WHEN (NEW.kind='VERSION_DELETE_PROOF') EXECUTE FUNCTION witness_delete_probe();
            CREATE FUNCTION observe_probe_commit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                -- A negative observation may retire a probe without changing the catalog.
                INSERT INTO probe_commits SELECT OLD.kind FROM nd_payload p
                WHERE p.tenant=OLD.tenant AND p.object_key=OLD.object_key
                  AND p.xmin=pg_current_xact_id()::xid
                  AND CASE OLD.kind
                    WHEN 'DIRECT_CLOSE' THEN p.upload_phase='EXTERNAL_CLOSED'
                    WHEN 'DIRECT_VERIFY' THEN p.state='STAGED'
                    WHEN 'MULTIPART_VERIFY' THEN p.state='STAGED'
                    WHEN 'VERSION_DELETE_PROOF' THEN p.cleanup_final AND EXISTS (
                        SELECT FROM nd_payload_version_delete d WHERE d.tenant=p.tenant AND d.object_key=p.object_key
                            AND d.settled_at IS NOT NULL AND d.xmin=p.xmin)
                    ELSE false END;
                RETURN OLD;
            END $$;
            CREATE TRIGGER observe_probe_commit AFTER DELETE ON nd_payload_external_probe
                FOR EACH ROW EXECUTE FUNCTION observe_probe_commit();
        """)
        tenant = "payload-external-proof"
        committed, release, exited, fake_404 = Event(), Event(), Event(), Event()
        creates, deletes, probes = [], [], []
        change_owner = Event()
        original = None

        def pinned(path):
            return original is not None and parse_qs(urlsplit(path).query).get("versionId") == [original]

        def observe(method, path):
            if method == "POST" and "uploads" in parse_qs(urlsplit(path).query, keep_blank_values=True):
                creates.append(path)
            if method == "DELETE":
                deletes.append(path)
            if method == "GET" and pinned(path):
                probes.append(path)

        def inject(method, path):
            return 404 if fake_404.is_set() and method == "GET" and pinned(path) else None

        def hold_reply(method, path, reply):
            if change_owner.is_set() and method == "GET" and pinned(path):
                expect(reply.status, 404)
                sql(f"UPDATE nd_payload SET {prefix}_owner='other-owner' WHERE object_key=:'key';", key=key)
                change_owner.clear()
            if method != "DELETE" or not pinned(path):
                return False
            expect(reply.status, 204)
            expect(urlsplit(path).path.rsplit("/", 1)[-1], key)
            committed.set()
            assert release.wait(8), "DELETE response barrier did not release"
            exited.set()
            return True

        endpoint, _ = object_relay(stack, f"http://127.0.0.1:{store.port}", observe, hold_reply, inject)
        stack.callback(release.set)
        auth = secrets.token_hex(32)

        def boot(auto=False):
            access, secret = store.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "CLOSED_EXTERNAL_DRAIN": "1", "VERSION_DELETE_RECOVERY": "1",
                "DIRECT_PROBE_RECOVERY": "0" if multipart else "1",
                "MULTIPART_PROBE_RECOVERY": "1" if multipart else "0",
                "VERSIONED_MULTIPART": "1" if multipart else "0", "VERSIONED_DIRECT": "0" if multipart else "1",
                "DIRECT": "0" if multipart else "1", "AUTO": "1" if auto else "0",
            })

        proc, port = boot()

        def call(op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        def ok(op, body=""):
            status, raw = call(op, body)
            assert status == 200, (op, status, raw)
            return raw.decode()

        def abandoned_probe(kind):
            probe = sql("SELECT token FROM nd_payload_external_probe WHERE kind=:'kind';", kind=kind)
            uuid.UUID(probe)
            sql("DROP TRIGGER block_direct_probe ON nd_payload_external_probe; DROP FUNCTION block_direct_probe();")
            return probe

        def attest(probe):
            sql("""
                INSERT INTO nd_multipart_probe_drain(tenant,object_key,store,nonce,kind,token,evidence_id)
                SELECT tenant,object_key,multipart_store,multipart_nonce,kind,CAST(:'probe' AS uuid),'executor-drained'
                FROM nd_payload JOIN nd_payload_external_probe USING(tenant,object_key) WHERE object_key=:'key';
            """, probe=probe, key=key)

        content = store.body.read_bytes()
        digest = hashlib.sha256(content).hexdigest()
        prefix = "multipart" if multipart else "direct"
        sql(f"""
            CREATE SEQUENCE owner_fault_seen;
            CREATE FUNCTION replace_upload_owner() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_payload SET {prefix}_owner='other-owner'
                    WHERE tenant=NEW.tenant AND object_key=NEW.object_key AND {prefix}_owner='owner';
                IF FOUND THEN PERFORM nextval('owner_fault_seen'); END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER replace_upload_owner AFTER INSERT ON nd_payload
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION replace_upload_owner();
        """)
        expect(call(f"{prefix}-begin"), (503, b"PAYLOAD_UPLOAD_PAUSED"))
        expect(sql("SELECT is_called FROM owner_fault_seen;"), "t")
        expect(sql("SELECT count(*) FROM nd_payload;"), "0")
        expect(len(creates), 0)
        sql("DROP TRIGGER replace_upload_owner ON nd_payload;")
        upload = ok(f"{prefix}-begin")
        expect(len(creates), 1 if multipart else 0)
        key, token = upload.split("|")
        if multipart:
            etag = ok("multipart-part", f"{upload}|{content.decode()}")
            expect(ok("multipart-complete", f"{upload}|{etag}"), "COMPLETED")
            block_release(sql, "MULTIPART_VERIFY")
            expect(call("multipart-stage", f"{upload}|{digest}")[0], 500)
            kill(proc)
            verification = abandoned_probe("MULTIPART_VERIFY")
            proc, port = boot()
            expect(call("multipart-stage", f"{upload}|{digest}"), (409, b"REFUSED"))
            expect(ok("multipart-release-probes"), "0")
            attest(verification)
            expect(ok("multipart-release-probes"), "1")
            expect(ok("multipart-release-probes"), "0")
            expect(sql("SELECT state,multipart_step,digest IS NULL FROM nd_payload;"), "UPLOADING|COMPLETE|t")
            expect(call("multipart-stage", f"{upload}|{'0' * 64}"), (409, b"REFUSED"))
            expect(ok("multipart-stage", f"{upload}|{digest}"), "STAGED")
        else:
            expect(ok("direct-claim", upload), "CLAIMED")
            receipt = ok("direct-put-version", f"{key}|{content.decode()}")
            sql("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',:'token');", tenant=tenant, key=key, token=token)
            sql("INSERT INTO fixture_external_version VALUES (:'key',:'token',:'version');", key=key, token=token, version=receipt)
            expect(ok("direct-close", upload), "CLOSED")
            expect(ok("direct-stage-version", upload), "STAGED")
        expect(ok(f"{prefix}-attach", upload), "ATTACHED")
        verify_reference_binding(sql, call, f"{prefix}-detach", upload)
        expect(ok(f"{prefix}-detach", upload), "DETACHED")
        original = sql("SELECT provider_version FROM nd_payload WHERE object_key=:'key';", key=key)
        assert original
        alternate = json.loads(store.aws("put-object", "--key", key, "--body", str(store.body), check=True).stdout)["VersionId"]
        assert alternate != original
        # An independent writer starts before retirement but completes only after the DELETE executor dies.
        late_upload = json.loads(store.aws("create-multipart-upload", "--key", key, check=True).stdout)["UploadId"]
        late_part = json.loads(store.aws("upload-part", "--key", key, "--upload-id", late_upload,
                                         "--part-number", "1", "--body", str(store.body), check=True).stdout)["ETag"]
        sql("UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp() WHERE object_key=:'key';", key=key)
        collect = "multipart-collect" if multipart else "direct-collect-version"
        recover = f"{prefix}-recover-delete"
        refused = (409, b"REFUSED")
        # PostgreSQL resolves the compact spelling to this row; MinIO would see a different key.
        alias = uuid.UUID(key).hex
        expect(sql("SELECT object_key FROM nd_payload WHERE object_key=:'alias'::uuid;", alias=alias), key)
        expect(call(collect, alias), refused)
        expect(sql("SELECT count(*) FROM nd_payload_version_delete;"), "0")
        expect((len(deletes), len(probes)), (0, 0))
        before = sql("SELECT to_jsonb(p) FROM nd_payload p;")
        sql("""
            CREATE CONSTRAINT TRIGGER replace_upload_owner AFTER INSERT ON nd_payload_version_delete
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION replace_upload_owner();
            CREATE FUNCTION replace_delete_store() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                NEW.storage_id := NEW.storage_id || '-other';
                PERFORM nextval('owner_fault_seen');
                RETURN NEW;
            END $$;
        """)
        for seen, trigger in ((2, "replace_upload_owner"), (3, "zz_replace_delete_store")):
            if seen == 3:
                sql("""
                    CREATE TRIGGER zz_replace_delete_store BEFORE INSERT ON nd_payload_version_delete
                        FOR EACH ROW EXECUTE FUNCTION replace_delete_store();
                """)
            expect(call(collect, key), refused)
            expect(sql("SELECT last_value FROM owner_fault_seen;"), str(seen))
            expect(sql("SELECT to_jsonb(p) FROM nd_payload p;"), before)
            expect(sql("SELECT count(*) FROM nd_payload_version_delete;"), "0")
            expect((len(deletes), len(probes)), (0, 0))
            store.aws("head-object", "--key", key, "--version-id", original, check=True)
            sql(f"DROP TRIGGER {trigger} ON nd_payload_version_delete;")
        print(f"DC-33/DC-38 {prefix} PASS: owner and delete-store drift roll back before provider I/O")
        with unread_post(port, f"/payload/{collect}", key, auth):
            assert committed.wait(8), "MinIO never committed the exact DELETE"
            attempt, storage_id, version = sql("""
                SELECT attempt_id,storage_id,version_id FROM nd_payload_version_delete WHERE object_key=:'key' AND settled_at IS NULL;
            """, key=key).split("|")
            expect(version, original)
            expect(call(f"{prefix}-attach", upload), refused)
            expect(call(recover, key), refused)
            expect(call(collect, key), refused)
            expect(call("io-drain/start", "test-cut|10000"), refused)
            expect(len(probes), 0)
            kill(proc)
        release.set()
        assert exited.wait(5), "original executor response is not drained"
        late = json.loads(store.aws("complete-multipart-upload", "--key", key, "--upload-id", late_upload,
                                    "--multipart-upload", json.dumps({"Parts": [{"PartNumber": 1, "ETag": late_part}]}),
                                    check=True).stdout)["VersionId"]
        assert late not in (original, alternate)
        proc, port = boot()
        expect(call(f"{prefix}-attach", upload), refused)
        expect(sql("SELECT state,provider_version,cleanup_final FROM nd_payload;"), f"RETIRING|{original}|f")
        sql("INSERT INTO fixture_delete_quiescence VALUES (:'tenant',:'key',:'attempt',:'store',:'version');",
            tenant=tenant, key=key, attempt=str(uuid.uuid4()), store=storage_id, version=original)
        expect(call(recover, key), refused)
        expect(len(probes), 0)
        sql("INSERT INTO fixture_delete_quiescence VALUES (:'tenant',:'key',:'attempt',:'store',:'version');",
            tenant=tenant, key=key, attempt=attempt, store=storage_id, version=original)
        fake_404.set()
        # The correct executor proof must not authorize a probe against an alias after restart.
        attempts = sql("SELECT last_value,is_called FROM delete_probe_attempts;")
        assert attempts.endswith("|t")
        expect(call(recover, alias), refused)
        expect(sql("SELECT last_value,is_called FROM delete_probe_attempts;"), attempts)
        expect(len(probes), 0)
        expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        expect(call(recover, key), refused)
        expect(len(probes), 1)
        expect(sql("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key), "RETIRING|f")
        fake_404.clear()
        # The provider answered for the original owner. Change the binding before forwarding the real 404.
        change_owner.set()
        expect(call(recover, key), refused)
        expect(change_owner.is_set(), False)
        expect(len(probes), 2)
        expect(sql(f"""
            SELECT {prefix}_owner,state,cleanup_final,attempt_id,settled_at IS NULL
            FROM nd_payload JOIN nd_payload_version_delete USING (tenant,object_key);
        """), f"other-owner|RETIRING|f|{attempt}|t")
        expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        sql(f"UPDATE nd_payload SET {prefix}_owner='owner' WHERE object_key=:'key';", key=key)
        # The provider is already absent. Restore a reference only after both settlement
        # writes and probe consumption; row counts alone cannot detect this late change.
        sql("""
            CREATE SEQUENCE fixture_late_reference_seen;
            CREATE FUNCTION fixture_late_reference() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (NEW.tenant,NEW.object_key,'owner');
                PERFORM nextval('fixture_late_reference_seen');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER fixture_late_reference AFTER UPDATE ON nd_payload_version_delete
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.settled_at IS NOT NULL)
                EXECUTE FUNCTION fixture_late_reference();
        """)
        expect(call(recover, key), refused)
        expect(sql("SELECT is_called FROM fixture_late_reference_seen;"), "t")
        expect(len(probes), 3)
        kill(proc)
        expect(sql("""
            SELECT state,cleanup_final,attempt_id,settled_at IS NULL,
                   (SELECT count(*) FROM nd_payload_ref),
                   (SELECT count(*) FROM probe_commits WHERE kind='VERSION_DELETE_PROOF')
            FROM nd_payload JOIN nd_payload_version_delete USING (tenant,object_key);
        """), f"RETIRING|f|{attempt}|t|0|0")
        stranded = sql("SELECT token FROM nd_payload_external_probe WHERE kind='VERSION_DELETE_PROOF';")
        uuid.UUID(stranded)
        sql("DROP TRIGGER fixture_late_reference ON nd_payload_version_delete; DROP FUNCTION fixture_late_reference(); "
            "DROP SEQUENCE fixture_late_reference_seen;")
        proc, port = boot()
        expect(call(collect, key), refused)
        expect(call(recover, key), refused)
        expect(len(deletes), 1)
        expect(len(probes), 3)
        if multipart:
            attest(stranded)
            expect(ok("multipart-release-probes"), "1")
        else:
            expect(sql("""
                SELECT nd_release_direct_probe(:'tenant',:'key','owner',:'digest','VERSION_DELETE_PROOF',
                    :'probe',:'attempt','late-reference-executor-drained');
            """, tenant=tenant, key=key, digest=hashlib.sha256(token.encode()).hexdigest(),
                       probe=stranded, attempt=attempt), "t")
        expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        block_release(sql, "VERSION_DELETE_PROOF")
        expect(call(recover, key)[0], 500)
        expect(len(probes), 4)
        kill(proc)
        expect(sql("SELECT state,cleanup_final FROM nd_payload;"), "RETIRING|f")
        expect(sql("SELECT settled_at IS NULL FROM nd_payload_version_delete;"), "t")
        if not multipart:
            reconcile(stack, uri, sql, upload, "VERSION_DELETE_PROOF", attempt)
            proc, port = boot()
            block_release(sql, "VERSION_DELETE_PROOF")
            expect(call(recover, key)[0], 500)
            expect(len(probes), 5)
            kill(proc)
            probe = abandoned_probe("VERSION_DELETE_PROOF")
            sql("DELETE FROM fixture_delete_quiescence;")
            sql("""
                INSERT INTO nd_direct_probe_attestation(tenant,object_key,direct_owner,upload_digest,kind,token,
                    delete_attempt,evidence_id)
                SELECT tenant,object_key,direct_owner,encode(sha256(convert_to(upload_token::text,'UTF8')),'hex'),
                    kind,token,:'attempt','verified-exit'
                FROM nd_payload JOIN nd_payload_external_probe USING(tenant,object_key) WHERE token=:'probe';
            """, attempt=attempt, probe=probe)
        else:
            probe = abandoned_probe("VERSION_DELETE_PROOF")
            proc, port = boot()
            expect(ok("multipart-release-probes"), "0")
            attest(str(uuid.uuid4()))
            expect(ok("multipart-release-probes"), "0")
            expect(call(recover, key), refused)
            expect(call("io-drain/start", "test-cut|10000"), refused)
            expect(sql("SELECT token FROM nd_payload_external_probe;"), probe)
            expect(len(probes), 4)
            kill(proc)
            # Independent proof for the abandoned GET is not proof for the original DELETE.
            sql("DELETE FROM fixture_delete_quiescence;")
            attest(probe)
        _, port = boot(auto=True)
        if not multipart:
            wait_for(lambda: sql("SELECT evidence_id FROM nd_direct_probe_drain WHERE token=:'probe';", probe=probe),
                     lambda value: value == "verified-exit", "direct worker releases witnessed GET")
            expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
            expect(sql("SELECT state,cleanup_final FROM nd_payload;"), "RETIRING|f")
            expect(sql("SELECT settled_at IS NULL FROM nd_payload_version_delete;"), "t")
            expect(len(probes), 5)
            sql("INSERT INTO fixture_delete_quiescence VALUES (:'tenant',:'key',:'attempt',:'store',:'version');",
                tenant=tenant, key=key, attempt=attempt, store=storage_id, version=original)
        if multipart:
            wait_for(lambda: sql("SELECT count(*) FROM nd_payload_external_probe WHERE token=:'probe';", probe=probe),
                     lambda value: value == "0", "worker releases only the independently drained GET")
            expect(ok("multipart-release-probes"), "0")
            expect(sql("SELECT evidence_id FROM nd_multipart_probe_drain WHERE token=:'probe';", probe=probe), "executor-drained")
            expect(sql("SELECT state,cleanup_final FROM nd_payload;"), "RETIRING|f")
            expect(sql("SELECT settled_at IS NULL FROM nd_payload_version_delete;"), "t")
            expect(len(probes), 4)
            sql("INSERT INTO fixture_delete_quiescence VALUES (:'tenant',:'key',:'attempt',:'store',:'version');",
                tenant=tenant, key=key, attempt=attempt, store=storage_id, version=original)
        wait_for(lambda: sql("SELECT settled_at IS NOT NULL FROM nd_payload_version_delete WHERE attempt_id=:'id';", id=attempt),
                 lambda value: value == "t", "restart worker finalizes original exact deletion")
        # Neither fast path may report success from one half of an inconsistent receipt.
        sql("INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES (:'tenant',:'key','owner');", tenant=tenant, key=key)
        expect(call(recover, key), refused)
        expect(call(collect, key), refused)
        expect(sql("DELETE FROM nd_payload_ref WHERE object_key=:'key' RETURNING owner;", key=key), "owner")
        expect(ok(recover, key), "COLLECTED")
        expect(ok(collect, key), "COLLECTED")
        expect(call(recover, alias), refused)
        expect(call(collect, alias), refused)
        expect(call(f"{prefix}-attach", upload), refused)
        expect(len(deletes), 1)
        expect(len(probes), 5 if multipart else 6)
        for path in deletes + probes:
            expect(urlsplit(path).path.rsplit("/", 1)[-1], key)
            expect(pinned(path), True)
        expect(sql("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key), "DELETED|t")
        stages = ["MULTIPART_VERIFY"] if multipart else ["DIRECT_CLOSE", "DIRECT_VERIFY"]
        expect(sql("SELECT kind FROM probe_commits ORDER BY kind;").splitlines(), stages + ["VERSION_DELETE_PROOF"])
        store.aws("head-object", "--key", key, "--version-id", alternate, check=True)
        expect(json.loads(store.aws("head-object", "--key", key, check=True).stdout)["VersionId"], late)
        wait_for(lambda: call("io-drain/start", "test-cut|10000"), lambda response: response == (200, b"QUIESCENT"),
                 "ordinary drain only opens after the recovery probe retires")
        print(f"DC-33/DC-38 exact DELETE recovery PASS: {prefix}; one DELETE, original tombstone settled, newer version intact")


if __name__ == "__main__":
    fixture = Path(sys.argv[1]).resolve(strict=True)
    run(fixture, multipart=False)
    run(fixture, multipart=True)

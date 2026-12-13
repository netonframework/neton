"""Freeze and copy exact versions and immutable managed keys across real stores."""
import argparse
import hashlib
import json
import secrets
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event, Thread
from urllib.parse import parse_qs, urlsplit

from durable_dc03 import ROOT, database, expect, reject_async_commit, request, start, stop
from durable_external_payload_migration import archive_target, object_relay, restore_quarantined_target
from durable_outbox_copy import wait_for
from durable_payload import verify_reference_binding
from durable_payload_external_closure import Minio
from saga_forward_cutover import kill, unread_post


def run(binary, grouped_outbox=None, *, mixed=False, grouped_pool=None, onward=None, reclaim_middle=False):
    if grouped_pool is not None and grouped_outbox is None:
        raise ValueError("the pool contract requires a grouped Outbox")
    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        source_dir, target_dir = work / "source", work / "target"
        source_dir.mkdir()
        target_dir.mkdir()
        store, target = Minio(stack, source_dir), Minio(stack, target_dir)
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        source_wire = []
        blocked_version = None

        def exact_get_fault(method, path):
            if method != "GET" or blocked_version is None:
                return None
            url = urlsplit(path)
            if (url.path.rsplit("/", 1)[1], parse_qs(url.query).get("versionId")) == blocked_version:
                return 404
            return None

        endpoint, hold_object = object_relay(stack, f"http://127.0.0.1:{store.port}",
                                             lambda method, path: source_wire.append((method, path)),
                                             inject_status=exact_get_fault)
        target_wire = []
        target_endpoint, hold_target = object_relay(stack, f"http://127.0.0.1:{target.port}",
                                                     lambda method, path: target_wire.append((method, path)))
        uri, source = stack.enter_context(database("migration"))
        target_uri, dest = stack.enter_context(database("migration"))
        source((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        dest((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for number in ((27, 31, 38, 40, 41, 42, 43) + ((51,) if mixed else ()) +
                       (52, 58, 60) + ((61, 62, 66) if mixed else (62,))):
            file, = migrations.glob(f"V{number:03d}__*.sql")
            source(file.read_text())
        for number in (27, 31, 38, 40, 41, 42, 43, 51, 52, 53, 54, 58, 60, 62, 63, 64) + ((66, 67) if mixed else ()):
            file, = migrations.glob(f"V{number:03d}__*.sql")
            dest(file.read_text())
        tenant = "payload-external-proof"
        auth = secrets.token_hex(32) if grouped_outbox is None else grouped_outbox[2]
        plan = dict(migration="frozen-versions", planDigest="a" * 64, sourceResource="origin", sourceEpoch=1,
                    targetResource="target", targetEpoch=2, sourceSnapshotDigest="c" * 64,
                    targetIncarnation="8ccaab66-2096-4d8b-9e70-e4116257b588")
        scope = dict(plan=plan, sourceTenant=tenant, targetTenant="migration-target", directStore="source-direct-store")
        managed_store = f"{endpoint}/neton-payload-proof/true"
        if mixed:
            scope["managedStore"] = managed_store
        old_controller = dict(migration=plan["migration"], planDigest=plan["planDigest"], controllerToken="origin-controller")
        target_controller = dict(old_controller, controllerToken="target-controller")
        source("""
            CREATE TABLE fixture_external_closure (tenant text,object_key uuid,token uuid);
            CREATE TABLE fixture_external_version (object_key uuid,token uuid,version text,PRIMARY KEY(object_key,token));
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,
                phase,verified_version,verified_digest)
            VALUES ('origin','frozen-versions',repeat('a',64),'origin-controller',clock_timestamp()+interval '5 min',
                'FROZEN',0,repeat('c',64));
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest)
            VALUES ('origin','frozen-versions','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,repeat('c',64));
        """)
        dest("""
            CREATE TABLE fixture_frozen_copy (batch_id text PRIMARY KEY,object_key uuid UNIQUE NOT NULL);
            CREATE TABLE fixture_installed_payload_owner (owner text PRIMARY KEY,object_key uuid UNIQUE NOT NULL);
            UPDATE nd_migration_control SET migration_id='frozen-versions',plan_digest=repeat('a',64),
              controller_token='target-controller',controller_until=clock_timestamp()+interval '5 min',phase='FROZEN'
              WHERE resource_id='target';
        """)
        source_facts = {}
        attested = Event()
        wrong_attestation = Event()
        hold_proof, proof_arrived, release_proof = Event(), Event(), Event()
        decisions = []

        class IsolationVerifier(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                proposal = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                document = proposal["document"]
                identities = {x["objectKey"]: (x.get("providerVersion"), x["digest"], x["profile"], x.get("kind"),
                                               x["store"], x["owner"]) for x in document["entries"]}
                scope_with_defaults = dict(scope, plan=dict(plan, outboxManaged=False))
                admitted = (self.path == "/proof" and self.headers["Authorization"] == "Bearer " + auth
                            and document["scope"] in (scope, scope_with_defaults)
                            and document.get("inventoryProfile") == ("MIXED_IMMUTABLE" if mixed else None)
                            and len(document["entries"]) == len(source_facts) and identities == source_facts and attested.is_set())
                decisions.append((proposal, admitted))
                if admitted and hold_proof.is_set():
                    proof_arrived.set()
                    assert release_proof.wait(4), "controller takeover barrier did not release"
                returned_digest = ("0" if proposal["inventoryDigest"][0] != "0" else "1") + proposal["inventoryDigest"][1:]
                response = json.dumps(dict(inventoryDigest=returned_digest if wrong_attestation.is_set()
                                           else proposal["inventoryDigest"], evidenceId="revoked-source-writer")).encode()
                self.send_response(200 if admitted else 409)
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)

        verifier = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), IsolationVerifier))
        thread = Thread(target=verifier.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(verifier.shutdown)
        stack.callback(release_proof.set)
        peer_unreachable = False

        def boot(destination=target_uri):
            access, secret = store.credentials
            target_access, target_secret = target.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "DIRECT": "1", "CLOSED_EXTERNAL_DRAIN": "1", "VERSIONED_DIRECT": "1", "VERSIONED_MULTIPART": "1",
                "AUTO": "0", "FROZEN_SCOPE": json.dumps(scope),
                "FROZEN_ISOLATION_VERIFIER": f"http://127.0.0.1:{verifier.server_port}/proof",
                "TARGET_DB": destination, "TARGET_ENDPOINT": target_endpoint, "TARGET_BUCKET": "neton-payload-proof",
                "TARGET_ACCESS": target_access, "TARGET_SECRET": target_secret,
                **({"FROZEN_PEER_MEMBER": json.dumps(grouped_outbox[0]),
                    "FROZEN_PEER_RETIREMENT": "http://127.0.0.1:1" if peer_unreachable else grouped_outbox[1]}
                   if grouped_outbox is not None else {}),
                **({"FROZEN_POOL_MEMBER": json.dumps(grouped_pool[0]),
                    "FROZEN_POOL_RETIREMENT": "http://127.0.0.1:1" if peer_unreachable else grouped_pool[1]}
                   if grouped_pool is not None else {}),
            })

        proc, port = boot()

        def call(op, body):
            return request(port, "/" + op, body, auth)

        def ok(op, body=""):
            status, raw = call(op, body)
            assert status == 200, (op, status, raw)
            return raw.decode()

        def command(op, controller):
            return call(f"frozen-versions/{op}", json.dumps(controller))

        def assert_published(controller):
            return json.loads(ok("frozen-versions/publish", json.dumps(controller)))

        profile = ok("frozen-versions/profile")
        roster = ok("frozen-versions/roster") if grouped_outbox is not None else ""
        mixed_column, mixed_value = (",frozen_version_mixed_managed_store", ",:'managed_store'") if mixed else ("", "")
        dest(f"""
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,frozen_version_profile_digest,
                frozen_version_group_roster_digest{mixed_column})
            VALUES ('target','frozen-versions','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,repeat('c',64),:'profile',
                NULLIF(:'roster',''){mixed_value});
        """, profile=profile, roster=roster, managed_store=managed_store)

        direct_text, multipart_text = "original direct bytes", "original multipart bytes"
        direct, broker = ok("payload/direct-begin"), ok("payload/multipart-begin")
        direct_key, token = direct.split("|")
        broker_key, _ = broker.split("|")
        expect(ok("payload/direct-claim", direct), "CLAIMED")
        direct_version = ok("payload/direct-put-version", f"{direct_key}|{direct_text}")
        source("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',:'token');", tenant=tenant, key=direct_key, token=token)
        source("INSERT INTO fixture_external_version VALUES (:'key',:'token',:'version');", key=direct_key, token=token, version=direct_version)
        expect(ok("payload/direct-close", direct), "CLOSED")
        expect(ok("payload/direct-stage-version", direct), "STAGED")
        expect(ok("payload/direct-attach", direct), "ATTACHED")
        etag = ok("payload/multipart-part", f"{broker}|{multipart_text}")
        expect(ok("payload/multipart-complete", f"{broker}|{etag}"), "COMPLETED")
        multipart_digest = hashlib.sha256(multipart_text.encode()).hexdigest()
        expect(ok("payload/multipart-stage", f"{broker}|{multipart_digest}"), "STAGED")
        expect(ok("payload/multipart-attach", broker), "ATTACHED")
        broker_version = source("SELECT provider_version FROM nd_payload WHERE object_key=:'key';", key=broker_key)
        exact_kind = "PINNED_PROVIDER_VERSION" if mixed else None
        source_facts.update({
            direct_key: (direct_version, hashlib.sha256(direct_text.encode()).hexdigest(), "OWNER_DIRECT",
                         exact_kind, scope["directStore"], "owner"),
            broker_key: (broker_version, multipart_digest, "BROKER_MULTIPART", exact_kind, managed_store, "owner"),
        })
        if mixed:
            managed_text = "immutable managed bytes"
            managed = ok("payload/begin", "managed")
            managed_key, _ = managed.split("|")
            expect(ok("payload/managed-put", f"{managed}|{managed_text}"), "STORED")
            expect(ok("payload/stage", managed), "STAGED")
            expect(ok("payload/attach", f"{managed_key}|owner"), "ATTACHED")
            source_facts[managed_key] = (None, hashlib.sha256(managed_text.encode()).hexdigest(), "MANAGED_IMMUTABLE",
                                         "MANAGED_IMMUTABLE_KEY", managed_store, "owner")
            expect(source("""
                SELECT state,upload_phase,provider_version IS NULL
                FROM nd_payload WHERE object_key=:'key';
            """, key=managed_key), "LIVE|SETTLED|t")
        alternate = json.loads(store.aws("put-object", "--key", direct_key, "--body", str(store.body), check=True).stdout)["VersionId"]
        assert alternate != direct_version
        refused = (409, b"REFUSED")
        expect(ok("frozen-versions/pin-source", json.dumps(old_controller)), "PINNED")
        expect(command("plain-retire", old_controller), refused)
        expect(command("target-pin", target_controller), refused)
        expect(command("publish", old_controller), refused)
        expect(decisions, [])
        expect(ok("payload/io-drain/start", f"{plan['migration']}|120000"), "QUIESCENT")
        expect(command("publish", old_controller), refused)
        expect(source("SELECT count(*) FROM nd_frozen_version_inventory;"), "0")
        stop(proc)
        expect(store.call("rotate"), "rotated")
        revoked = store.aws("put-object", "--key", direct_key, "--body", str(store.body), creds=store.old)
        assert revoked.returncode != 0 and "InvalidAccessKeyId" in revoked.stderr, revoked.stderr
        revoked_delete = store.aws("delete-object", "--key", direct_key, "--version-id", direct_version, creds=store.old)
        assert revoked_delete.returncode != 0 and "InvalidAccessKeyId" in revoked_delete.stderr, revoked_delete.stderr
        if mixed:
            revoked_managed = store.aws("delete-object", "--key", managed_key, creds=store.old)
            assert revoked_managed.returncode != 0 and "InvalidAccessKeyId" in revoked_managed.stderr, revoked_managed.stderr
        attested.set()
        proc, port = boot()
        if mixed:
            wrong_attestation.set()
            try:
                expect(command("publish", old_controller), refused)
                expect(decisions[-1][1], True)
                expect(source("SELECT count(*) FROM nd_frozen_version_inventory;"), "0")
                expect(command("target-pin", target_controller), refused)
            finally:
                wrong_attestation.clear()
        with ThreadPoolExecutor(max_workers=1) as executor:
            hold_proof.set()
            pending = executor.submit(command, "publish", old_controller)
            try:
                assert proof_arrived.wait(3), "proposal did not reach independent storage verifier"
                source("UPDATE nd_migration_control SET controller_until=clock_timestamp()-interval '1 second' WHERE resource_id='origin';")
                source_controller = json.loads(ok("frozen-versions/source-takeover", json.dumps(old_controller)))
            finally:
                hold_proof.clear()
                release_proof.set()
            expect(pending.result(timeout=5), refused)
        expect(source("SELECT count(*) FROM nd_frozen_version_inventory;"), "0")
        reject_async_commit(source, "nd_frozen_version_inventory", lambda: command("publish", source_controller))
        proof = assert_published(source_controller)
        expect(proof["isolationEvidenceId"], "revoked-source-writer")
        if mixed:
            entry = next(x for x in proof["inventory"]["document"]["entries"] if x["objectKey"] == managed_key)
            expect(entry["providerVersion"], None)
            expect(entry["store"], managed_store)
        expect(assert_published(source_controller), proof)
        expect(command("proof", old_controller), refused)
        expect(source("SELECT phase,(SELECT count(*) FROM nd_migration_retirement) FROM nd_migration_control WHERE resource_id='origin';"),
               "FROZEN|0")
        expect(target_wire, [])
        wire_count = len(source_wire)
        expect(call("payload/direct-read-version", f"{direct_key}|{direct_version}|{uuid.uuid4()}"), refused)
        expect(len(source_wire), wire_count)
        stop(proc)
        proc, port = boot()
        expect(assert_published(source_controller), proof)
        expect(json.loads(ok("frozen-versions/target-pin", json.dumps(target_controller))), proof)
        expect(command("retire", source_controller), refused)
        expect(command("activate", target_controller), refused)
        print("DC-44/DC-51 frozen version inventory PASS: source seal before retirement; original provider versions and takeover proof persist")

        def payload(index, source_key, contents, owner):
            return dict(authority=target_controller, batch=dict(id=f"frozen-page-{index}", requestDigest="b" * 64,
                        expectedVersion=index, cursor=index, nextCursor=index + 1),
                        inventoryDigest=proof["inventory"]["inventoryDigest"], sourceKey=source_key,
                        slot="body", sizeBytes=len(contents.encode()), targetOwner=owner)

        first = payload(0, direct_key, direct_text, "target-direct-owner")
        second = payload(1, broker_key, multipart_text, "target-multipart-owner")
        before = (len(source_wire), len(target_wire))
        expect(call("frozen-versions/copy", json.dumps(dict(first, inventoryDigest="f" * 64))), refused)
        expect(call("frozen-versions/copy", json.dumps(dict(first, sourceKey=str(uuid.uuid4())))), refused)
        expect((len(source_wire), len(target_wire)), before)
        if mixed:
            # The latest object still exists. A failure of the signed exact GET may not use it.
            latest = work / "latest"
            store.aws("get-object", "--key", direct_key, str(latest), check=True)
            expect(latest.read_bytes(), store.body.read_bytes())
            blocked_version = (direct_key, [direct_version])
            try:
                expect(call("frozen-versions/copy", json.dumps(first)), refused)
            finally:
                blocked_version = None
            failed_reads = [(urlsplit(path).path.rsplit("/", 1)[1], parse_qs(urlsplit(path).query).get("versionId"))
                            for method, path in source_wire[before[0]:] if method == "GET"]
            expect(failed_reads, [(direct_key, [direct_version])])
            expect(len(target_wire), before[1])
            expect(dest("SELECT count(*) FROM nd_migration_batch;"), "0")
            before = (len(source_wire), len(target_wire))
        with ThreadPoolExecutor(max_workers=1) as executor:
            with hold_object("GET") as blocked:
                stale = executor.submit(call, "frozen-versions/copy", json.dumps(first))
                expect(blocked(), direct_key)
                dest("UPDATE nd_migration_control SET controller_until=clock_timestamp()-interval '1 second';")
                target_controller = json.loads(ok("frozen-versions/target-takeover", json.dumps(target_controller)))
            expect(stale.result(timeout=8), refused)
        expect(len(target_wire), before[1])
        expect(dest("SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch) FROM nd_migration_control;"), "0|0|0")

        def attempt(key):
            return dest("""
                SELECT state,upload_phase,cleanup_final,digest IS NULL,migration_bound_owner IS NULL,
                       (SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key')
                FROM nd_payload WHERE object_key=:'key';
            """, key=key)

        def expire_attempt(key):
            dest("""
                UPDATE nd_payload SET upload_until=now(),retain_until=now(),next_cleanup_at=now()
                WHERE object_key=:'key';
            """, key=key)

        # Lose authority inside verification, not merely before the source GET returns.
        with ThreadPoolExecutor(1) as executor:
            with hold_target("GET") as blocked:
                stale_get = dict(first, authority=target_controller)
                pending = executor.submit(command, "copy", stale_get)
                abandoned = blocked()
                dest("UPDATE nd_migration_control SET controller_until=clock_timestamp()-interval '1 second';")
                target_controller = json.loads(ok("frozen-versions/target-takeover", json.dumps(target_controller)))
            expect(pending.result(timeout=8), refused)
        expect(attempt(abandoned), "UPLOADING|SETTLED|f|t|t|0")
        expire_attempt(abandoned)
        expect(ok("frozen-versions/cleanup"), "1")
        expect(target.call("exists", abandoned), "missing")

        # A DELETE before the old PUT reaches MinIO cannot finalize the tombstone.
        with ThreadPoolExecutor(1) as executor:
            with hold_target("PUT") as blocked:
                stale_put = dict(first, authority=target_controller)
                pending = executor.submit(command, "copy", stale_put)
                late = blocked()
                expect(attempt(late), "UPLOADING|IN_FLIGHT|f|t|t|0")
                dest("UPDATE nd_migration_control SET controller_until=clock_timestamp()-interval '1 second';")
                target_controller = json.loads(ok("frozen-versions/target-takeover", json.dumps(target_controller)))
                expire_attempt(late)
                expect(ok("frozen-versions/cleanup"), "1")
                expect(attempt(late), "DELETED|IN_FLIGHT|f|t|t|0")
            expect(pending.result(timeout=8), refused)
        expect(target.call("exists", late), "present")
        expect(attempt(late), "DELETED|SETTLED|f|t|t|0")
        kill(proc)
        proc, port = boot()
        expect(attempt(late), "DELETED|SETTLED|f|t|t|0")
        first, second = dict(first, authority=target_controller), dict(second, authority=target_controller)
        dest("""
            CREATE FUNCTION fixture_refuse_frozen_write() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
                RAISE EXCEPTION 'injected frozen migration failure'; END $$;
            CREATE TRIGGER fixture_refuse_frozen_copy BEFORE INSERT ON fixture_frozen_copy
                FOR EACH ROW EXECUTE FUNCTION fixture_refuse_frozen_write();
        """)
        expect(call("frozen-versions/copy", json.dumps(first))[0], 500)
        expect(dest("""
            SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch),
                (SELECT count(*) FROM nd_migration_batch_payload),(SELECT count(*) FROM fixture_frozen_copy)
            FROM nd_migration_control;
        """), "0|0|0|0|0")
        dest("DROP TRIGGER fixture_refuse_frozen_copy ON fixture_frozen_copy;")
        failed = dest("SELECT object_key FROM nd_payload WHERE state='UPLOADING';")
        expect(attempt(failed), "UPLOADING|SETTLED|f|t|t|0")
        with ThreadPoolExecutor(1) as executor:
            with hold_target("DELETE") as blocked:
                cleanup = executor.submit(ok, "frozen-versions/cleanup")
                expect(blocked(), late)
                r1 = json.loads(ok("frozen-versions/copy", json.dumps(first)))
                winner = r1["bindings"][0]["objectKey"]
                expect(len({abandoned, late, failed, winner}), 4)
                expect(attempt(winner), "STAGED|SETTLED|f|f|f|1")
            expect(cleanup.result(timeout=8), "1")
        expect(attempt(late), "DELETED|SETTLED|t|t|t|0")
        expect(target.call("exists", late), "missing")
        expect(target.call("exists", winner), "present")
        kill(proc)
        proc, port = boot()
        replay_wire = len(source_wire), len(target_wire)
        expect(command("copy", stale_put), refused)
        expect(command("copy", stale_get), refused)
        expect(json.loads(ok("frozen-versions/copy", json.dumps(first))), r1)
        expect((len(source_wire), len(target_wire)), replay_wire)
        expect(attempt(winner), "STAGED|SETTLED|f|f|f|1")
        seal_op = "seal" if grouped_outbox is None else "seal-grouped"
        expect(command(seal_op, target_controller), refused)
        expect(command("retire", source_controller), refused)
        faults = [
            "UPDATE nd_payload SET retain_until=retain_until+interval '1 second' WHERE object_key=v_key;",
            "DELETE FROM nd_payload_ref WHERE object_key=v_key;",
        ]
        for fault in faults:
            dest(f"""
                CREATE FUNCTION fixture_checkpoint_fault() RETURNS trigger LANGUAGE plpgsql AS $$
                DECLARE v_key uuid;
                BEGIN
                    SELECT p.object_key INTO STRICT v_key FROM nd_migration_batch_payload p
                    JOIN nd_migration_batch b USING(resource_id,migration_id,batch_id)
                    WHERE b.manifest_version=NEW.manifest_version;
                    {fault}
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing checkpoint payload'; END IF;
                    RETURN NEW;
                END $$;
                CREATE CONSTRAINT TRIGGER fixture_checkpoint_fault AFTER UPDATE ON nd_migration_control
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.cursor_pos>OLD.cursor_pos)
                    EXECUTE FUNCTION fixture_checkpoint_fault();
            """)
            expect(command("copy", second), refused)
            dest("DROP TRIGGER fixture_checkpoint_fault ON nd_migration_control; DROP FUNCTION fixture_checkpoint_fault();")
            expect(dest("""
                SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch),
                    (SELECT count(*) FROM nd_migration_batch_payload),(SELECT count(*) FROM fixture_frozen_copy)
                FROM nd_migration_control;
            """), "1|1|1|1|1")
            orphan = dest("SELECT object_key FROM nd_payload WHERE state='UPLOADING' AND object_key<>:'failed';", failed=failed)
            expect(attempt(orphan), "UPLOADING|SETTLED|f|t|t|0")
            expire_attempt(orphan)
            expect(ok("frozen-versions/cleanup"), "1")
            expect(target.call("exists", orphan), "missing")
            expect(attempt(winner), "STAGED|SETTLED|f|f|f|1")
        r2 = json.loads(ok("frozen-versions/copy", json.dumps(second)))
        copied = [(first, direct_key, direct_text, direct_version, r1),
                  (second, broker_key, multipart_text, broker_version, r2)]
        if mixed:
            expect(command(seal_op, target_controller), refused)
            expect(command("retire", source_controller), refused)
            third = payload(2, managed_key, managed_text, "target-managed-owner")
            r3 = json.loads(ok("frozen-versions/copy", json.dumps(third)))
            copied.append((third, managed_key, managed_text, None, r3))
        known_gets = [(urlsplit(path).path.rsplit("/", 1)[1], parse_qs(urlsplit(path).query).get("versionId"))
                      for method, path in source_wire[before[0]:] if method == "GET"]
        expect(known_gets, [(direct_key, [direct_version])] * 5 +
               [(broker_key, [broker_version])] * len(faults) +
               [(key, [version] if version is not None else None) for _, key, _, version, _ in copied[1:]])
        expect(dest("""
            SELECT source_object_key,source_profile,coalesce(frozen_source_version,'<none>'),frozen_source_store
            FROM nd_migration_batch_payload ORDER BY batch_id;
        """).splitlines(), ["|".join((key, source_facts[key][2], version or "<none>", source_facts[key][4]))
                           for _, key, _, version, _ in copied])
        for entry, source_key, contents, _, receipt in copied:
            expect(receipt["id"], entry["batch"]["id"])
            binding, = receipt["bindings"]
            assert binding["objectKey"] not in source_facts
            expect(binding["digest"], source_facts[source_key][1])
            expect(binding["sizeBytes"], len(contents.encode()))
        expect(len({row[-1]["bindings"][0]["objectKey"] for row in copied}), len(copied))
        # Drift after reading the candidate but before committing the seal must roll back both.
        dest("""
            CREATE FUNCTION fixture_drift_on_seal() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_payload SET retain_until=retain_until+interval '1 second' WHERE migration_owner_pending;
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_drift_on_seal AFTER INSERT ON nd_frozen_version_target_seal
                FOR EACH ROW EXECUTE FUNCTION fixture_drift_on_seal();
        """)
        retention = dest("SELECT object_key,retain_until FROM nd_payload WHERE migration_owner_pending ORDER BY object_key;")
        expect(command(seal_op, target_controller), refused)
        expect(dest("SELECT object_key,retain_until FROM nd_payload WHERE migration_owner_pending ORDER BY object_key;"), retention)
        expect(dest("""
            SELECT verified_version IS NULL,verified_digest IS NULL,(SELECT count(*) FROM nd_frozen_version_target_seal)
            FROM nd_migration_control;
        """), "t|t|0")
        dest("DROP TRIGGER fixture_drift_on_seal ON nd_frozen_version_target_seal; DROP FUNCTION fixture_drift_on_seal();")
        checkpoint = json.loads(ok(f"frozen-versions/{seal_op}", json.dumps(target_controller)))
        count = len(copied)
        expect(checkpoint["manifestVersion"], count)
        before = (len(source_wire), len(target_wire))
        dest("UPDATE nd_payload SET retain_until=retain_until+interval '1 second' WHERE object_key=:'key';", key=winner)
        kill(proc)
        proc, port = boot()
        expect(command(seal_op, target_controller), refused)
        if grouped_outbox is None:
            expect(command("retire", source_controller), refused)
        expect(source("SELECT phase,(SELECT count(*) FROM nd_migration_retirement) FROM nd_migration_control WHERE resource_id='origin';"),
               "FROZEN|0")
        dest("UPDATE nd_payload SET retain_until=retain_until-interval '1 second' WHERE object_key=:'key';", key=winner)
        expect(json.loads(ok(f"frozen-versions/{seal_op}", json.dumps(target_controller))), checkpoint)
        expect(call("frozen-versions/copy", json.dumps(dict(second, batch=dict(second["batch"], id="extra",
                        expectedVersion=count, cursor=count, nextCursor=count + 1)))), refused)
        expect(command("activate", target_controller), refused)
        expect(len(source_wire), before[0])
        expect(len(target_wire), before[1])
        group_request = None
        if grouped_outbox is None:
            ready = checkpoint
            ok("frozen-versions/retire", json.dumps(source_controller))
            expect(command("plain-activate", target_controller), refused)
        else:
            member, peer = checkpoint, grouped_outbox[0]
            extra = [grouped_pool[0]] if grouped_pool is not None else []
            actual = [member, peer, *extra]
            expected_group = ok("frozen-versions/group-digest", json.dumps(actual))
            group_request = dict(authority=target_controller, member=member, members=actual, expectedGroup=expected_group)
            retirement_request = dict(authority=source_controller, expectedGroup=expected_group)
            # Local seal is insufficient even after both copy and verification have completed.
            expect(command("retire-grouped", retirement_request), refused)
            expect(command("seal", target_controller), refused)
            wrong_peer = dict(peer, plan=dict(peer["plan"], targetIncarnation=str(uuid.uuid4())))
            bad_roster = [member, wrong_peer, *extra]
            if extra:
                reduced = [member, peer]
                reduced_group = ok("frozen-versions/group-digest", json.dumps(reduced))
                expect(command("pin-grouped", dict(group_request, members=reduced, expectedGroup=reduced_group)), refused)
            wrong_group = ok("frozen-versions/group-digest", json.dumps(bad_roster))
            expect(command("pin-grouped", dict(group_request, members=bad_roster, expectedGroup=wrong_group)), refused)
            expect(dest("SELECT count(*) FROM nd_migration_cutover WHERE activation_group IS NOT NULL;"), "0")
            ready = json.loads(ok("frozen-versions/pin-grouped", json.dumps(group_request)))
            expect(json.loads(ok("frozen-versions/pin-grouped", json.dumps(group_request))), ready)
            expect(command("retire", source_controller), refused)
            expect(command("retire-grouped", dict(retirement_request, expectedGroup=wrong_group)), refused)
            expect(command("activate-grouped", group_request), refused)
            _, origin_control = start(stack, binary, "migration", uri, auth, cutover={"RESOURCE": "origin"})
            retire_outbox, read_outbox, activate_outbox, *other_dependencies = grouped_outbox[3](
                expected_group, member, f"http://127.0.0.1:{origin_control}")
            expect([dep[0] for dep in other_dependencies], extra)
            ok("frozen-versions/retire-grouped", json.dumps(retirement_request))
            expect(command("activate-grouped", group_request), refused)
            retire_outbox()
            expect(command("plain-activate-grouped", group_request), refused)
            expect(command("activate", target_controller), refused)
            expect(command("activate-grouped", dict(group_request, expectedGroup=wrong_group)), refused)
            expect(command("activate-grouped", dict(group_request, members=bad_roster, expectedGroup=wrong_group)), refused)
            archive = work / "grouped-ready.pgdump"
            archive_target(target_uri, dest, archive, profile="payload")
            restored_uri, restored = restore_quarantined_target(stack, archive, profile="payload")
            restored_proc, restored_port = boot(restored_uri)
            expect(request(restored_port, "/frozen-versions/activate-grouped", json.dumps(group_request), auth), refused)
            expect(request(restored_port, "/frozen-versions/activation-grouped", json.dumps(group_request), auth), refused)
            expect(restored("SELECT phase,(SELECT count(*) FROM nd_migration_activation) FROM nd_migration_control;"), "FROZEN|0")
            expect(restored("""
                SELECT count(*) FROM pg_trigger WHERE tgrelid IN ('nd_frozen_version_target_pin'::regclass,
                    'nd_frozen_version_target_seal'::regclass,'nd_frozen_version_group_pin_work'::regclass)
                AND tgname IN ('nd_restored_payload_seal','nd_restored_payload_truncate_seal') AND tgenabled='A';
            """), "6")
            stop(restored_proc)
        expect(ready["inventoryDigest"], proof["inventory"]["inventoryDigest"])
        activation_op = "activate" if group_request is None else "activate-grouped"
        activation_request = target_controller if group_request is None else group_request
        dest("""
            CREATE TRIGGER fixture_refuse_frozen_owner BEFORE INSERT ON fixture_installed_payload_owner
                FOR EACH ROW WHEN (NEW.owner='target-multipart-owner') EXECUTE FUNCTION fixture_refuse_frozen_write();
        """)
        expect(command(activation_op, activation_request)[0], 500)
        expect(dest("""
            SELECT phase,(SELECT count(*) FROM nd_migration_activation),(SELECT count(*) FROM fixture_installed_payload_owner),
                (SELECT count(*) FROM nd_payload_ref WHERE owner IN ('target-direct-owner','target-multipart-owner','target-managed-owner'))
            FROM nd_migration_control;
        """), "FROZEN|0|0|0")
        dest("DROP TRIGGER fixture_refuse_frozen_owner ON fixture_installed_payload_owner;")
        original_activation_receipt = None

        def activate_payload():
            nonlocal proc, port, peer_unreachable, original_activation_receipt
            with unread_post(port, f"/frozen-versions/{activation_op}", json.dumps(activation_request), auth):
                original_activation_receipt = wait_for(lambda: dest("SELECT receipt_id FROM nd_migration_activation;"), bool,
                                                       "original frozen-version target commits without its reply")
                kill(proc)
            peer_unreachable = group_request is not None
            proc, port = boot()
            return original_activation_receipt

        if group_request is not None:
            from serial_saga_runtime import run as serial_saga

            verify_collection = None
            reclaimed = {}

            def prepare_next():
                from frozen_payload_successor import prepare
                previous = json.loads(ok("frozen-versions/activate-grouped", json.dumps(group_request)))
                expect(previous["receiptId"], original_activation_receipt)
                code, raw = request(origin_control, "/migration/cutover/retirement", json.dumps(dict(plan=plan)), auth)
                expect(code, 200)
                # Only expire the abandoned copy from the failed application transaction.
                orphan = dest("""
                    UPDATE nd_payload p SET retain_until=now(),upload_until=now()
                    WHERE state='UPLOADING' AND upload_phase='SETTLED' AND NOT cleanup_final
                      AND NOT EXISTS (SELECT FROM nd_payload_ref r WHERE r.object_key=p.object_key)
                    RETURNING object_key;
                """)
                expect(len(orphan.splitlines()), 1)
                expect(ok("frozen-versions/cleanup"), "1")
                expect(target.call("exists", orphan), "missing")
                expect(dest("SELECT count(*) FROM fixture_installed_payload_owner;"), str(count))
                if reclaim_middle:
                    entry, _, _, _, binding = copied[-1]
                    key = binding["bindings"][0]["objectKey"]
                    batch = entry["batch"]["id"]
                    req = dict(batch=batch, slot="body", token=str(uuid.uuid4()),
                               owner=entry["targetOwner"], expectedGroup=expected_group)
                    dest("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=key)
                    expect(command("collect", req), refused)
                    expect(command("detach", req), (200, b"DETACHED"))
                    expect(command("collect", req), (200, b"COLLECTED"))
                    expect(target.call("exists", key), "missing")
                    reclaimed[key] = batch

                def drain(channel):
                    key = copied[0][-1]["bindings"][0]["objectKey"]
                    req = dict(batch=first["batch"]["id"], slot="body", token=str(uuid.uuid4()),
                               owner=first["targetOwner"], expectedGroup=expected_group)
                    with ThreadPoolExecutor(max_workers=1) as pool:
                        with hold_target("GET") as blocked:
                            reading = pool.submit(command, "lookup", req)
                            expect(blocked(), key)
                            expect(request(channel, "/payload/io-drain/start", "serial-next|120000", auth),
                                   (200, b"WAITING"))
                            expect(dest("SELECT count(*) FROM nd_payload_reader WHERE NOT available;"), "1")
                            expect(command("lookup", dict(req, token=str(uuid.uuid4()))), (200, b"UNKNOWN"))
                        expect(reading.result(timeout=8), (200, b"UNKNOWN"))
                    expect(dest("SELECT count(*) FROM nd_payload_reader;"), "0")
                    expect(request(channel, "/payload/io-drain/start", "serial-next|120000", auth), (200, b"QUIESCENT"))

                def forward(proof, next_peer, peer_url, pool_url, next_pool):
                    nonlocal verify_collection
                    resource, url, bind, verify_collection = prepare(
                        stack, binary, work, auth, target_uri, dest, target, target_endpoint,
                        previous, proof, next_peer, peer_url, pool_url, next_pool, drain, reclaimed)
                    return resource, url, bind
                return onward(previous, json.loads(raw), forward)

            serial_saga(binary, migrate=True, dependency_group=expected_group, first_dependency_status=404, dependencies=(
                (member, lambda _: command("activation-grouped", group_request), activate_payload),
                (peer, read_outbox, activate_outbox),
                *other_dependencies,
            ), next_hop=onward is not None, prepare_successor=prepare_next if onward else None)
            expect(dest("SELECT frozen_version_activation_group_digest FROM nd_migration_activation;"), expected_group)
            if onward:
                before_old_reads = len(target_wire)
                for entry, _, _, _, receipt in copied:
                    req = dict(batch=entry["batch"]["id"], slot="body", token=str(uuid.uuid4()),
                               owner=entry["targetOwner"], expectedGroup=expected_group)
                    expect(command("lookup", req), (200, b"UNKNOWN"))
                    key = receipt["bindings"][0]["objectKey"]
                    expect(target.call("exists", key), "missing" if key in reclaimed else "present")
                expect(len(target_wire), before_old_reads)
                expect(dest("SELECT count(*) FROM fixture_installed_payload_owner;"), str(count - len(reclaimed)))
                expect(dest("SELECT count(*) FROM nd_frozen_payload_successor;"), "1")
                archive = work / "middle.pgdump"
                archive_target(target_uri, dest, archive, profile="payload")
                restored_uri, restored = restore_quarantined_target(stack, archive, profile="payload")
                for table in ("nd_frozen_payload_successor", "nd_frozen_version_inventory", "nd_migration_retirement",
                              "nd_migration_activation", "nd_migration_batch_payload"):
                    query = f"SELECT to_jsonb(t) FROM {table} t ORDER BY 1;"
                    expect(restored(query), dest(query))
                expect(restored("""
                    SELECT count(*) FROM pg_trigger WHERE tgrelid='nd_frozen_payload_successor'::regclass
                        AND tgname IN ('nd_restored_payload_seal','nd_restored_payload_truncate_seal') AND tgenabled='A';
                """), "2")
                restored_proc, restored_port = boot(restored_uri)
                expect(request(restored_port, "/frozen-versions/activation-grouped", json.dumps(group_request), auth), refused)
                stop(restored_proc)
                verify_collection()
                print("DC-41/DC-51 payload successor PASS: original objects fenced, independent third owner and audit")
                return
        else:
            activate_payload()
        activation = json.loads(ok(f"frozen-versions/{activation_op}", json.dumps(activation_request)))
        assert original_activation_receipt is not None
        expect(activation["receiptId"], original_activation_receipt)
        expect(activation["manifestDigest"], ready["manifestDigest"])
        for entry, _, _, _, receipt in copied:
            expect(json.loads(ok("frozen-versions/copy", json.dumps(entry))), receipt)
        expect((len(source_wire), len(target_wire)), before)
        expect(dest("SELECT count(*) FROM fixture_frozen_copy;"), str(count))
        expect(dest("SELECT count(*) FROM fixture_installed_payload_owner;"), str(count))
        for entry, _, contents, _, receipt in copied:
            binding, = receipt["bindings"]
            expect(dest("""
                SELECT i.object_key,p.state,p.upload_phase,p.provider_version IS NULL,r.owner
                FROM fixture_installed_payload_owner i JOIN nd_payload p USING (object_key)
                JOIN nd_payload_ref r USING (tenant,object_key)
                WHERE i.owner=:'owner';
            """, owner=entry["targetOwner"]), f"{binding['objectKey']}|LIVE|SETTLED|t|{entry['targetOwner']}")
            expect(ok("frozen-versions/lookup", json.dumps(dict(batch=entry["batch"]["id"], slot="body",
                                                            token=str(uuid.uuid4()), owner=entry["targetOwner"],
                                                            expectedGroup=None if group_request is None else expected_group))), contents)
        def owner_request(entry):
            return dict(batch=entry["batch"]["id"], slot=entry["slot"], token=str(uuid.uuid4()),
                        owner=entry["targetOwner"], expectedGroup=None if group_request is None else expected_group)

        if group_request is not None:
            archive = work / "grouped-activated.pgdump"
            archive_target(target_uri, dest, archive, profile="payload")
            restored_uri, restored = restore_quarantined_target(stack, archive, profile="payload")
            restored_proc, restored_port = boot(restored_uri)
            original_receipt = dest("SELECT receipt_id FROM nd_migration_activation;")
            expect(restored("SELECT receipt_id FROM nd_migration_activation;"), original_receipt)
            expect(restored("SELECT count(*) FROM fixture_installed_payload_owner;"), str(count))
            before_restore_request = (len(source_wire), len(target_wire))
            for op, data in (("activation-grouped", group_request), ("activate-grouped", group_request),
                             ("detach", owner_request(first)), ("collect", owner_request(first)),
                             ("lookup", dict(batch=first["batch"]["id"], slot="body", token=str(uuid.uuid4()),
                                             owner=first["targetOwner"], expectedGroup=expected_group))):
                expect(request(restored_port, f"/frozen-versions/{op}", json.dumps(data), auth), refused)
            expect((len(source_wire), len(target_wire)), before_restore_request)
            stop(restored_proc)
            print("DC-21/DC-41 frozen version grouped restore PASS: ready and active backups preserve evidence without authority")

        def audit():
            return dest("""
                SELECT to_jsonb(a),to_jsonb(b),to_jsonb(p)
                FROM nd_migration_activation a JOIN nd_migration_batch b USING(resource_id,migration_id)
                JOIN nd_migration_batch_payload p USING(resource_id,migration_id,batch_id)
                ORDER BY b.batch_id,p.slot;
            """)

        saved_audit = audit()
        expect(len(saved_audit.splitlines()), count)
        # Suppress the catalog delete after the application owner was removed.
        # A failed detach must roll both changes back in the owner transaction.
        dest("""
            CREATE FUNCTION fixture_skip_detach() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RETURN NULL; END $$;
            CREATE TRIGGER fixture_skip_detach BEFORE DELETE ON nd_payload_ref
                FOR EACH ROW WHEN (OLD.owner='target-direct-owner') EXECUTE FUNCTION fixture_skip_detach();
        """)
        expect(command("detach", owner_request(first)), refused)
        dest("DROP TRIGGER fixture_skip_detach ON nd_payload_ref; DROP FUNCTION fixture_skip_detach();")
        original_key = dest("SELECT object_key FROM fixture_installed_payload_owner WHERE owner=:'owner';",
                            owner=first["targetOwner"])
        verify_reference_binding(dest, command, "detach", owner_request(first), migrated_key=original_key)
        expect(audit(), saved_audit)
        expect(dest("""
            SELECT count(*) FROM fixture_installed_payload_owner i JOIN nd_payload_ref r USING(object_key,owner)
            WHERE r.tenant=:'tenant';
        """, tenant=scope["targetTenant"]), str(count))
        expect(command("lookup", owner_request(first)), (200, direct_text.encode()))
        before_cleanup = len(source_wire), len(target_wire)
        for entry, source_key, contents, version, receipt in copied:
            key = receipt["bindings"][0]["objectKey"]
            req = owner_request(entry)
            wrong = dict(req, owner=second["targetOwner"] if entry == first else first["targetOwner"])
            expect(command("detach", wrong), refused)
            expect(command("collect", wrong), refused)
            # Advance only this target's retention clock. Both the owner and a live GET
            # must independently prevent collection even after retention has expired.
            dest("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=key)
            expect(command("collect", req), refused)
            with ThreadPoolExecutor(1) as pool:
                with hold_target("GET") as blocked:
                    reading = pool.submit(command, "lookup", req)
                    expect(blocked(), key)
                    expect(command("detach", req), (200, b"DETACHED"))
                    expect(command("collect", req), refused)
                    expect(dest("""
                        SELECT (SELECT count(*) FROM nd_payload_reader WHERE object_key=:'key'),
                               (SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key'),
                               (SELECT count(*) FROM fixture_installed_payload_owner WHERE object_key=:'key');
                    """, key=key), "1|0|0")
                expect(reading.result(timeout=8), (200, b"UNKNOWN"))
            expect(dest("SELECT count(*) FROM nd_payload_reader WHERE object_key=:'key';", key=key), "0")
            expect(command("detach", req), refused)
            expect(command("lookup", owner_request(entry)), (200, b"UNKNOWN"))
            expect(target.call("exists", key), "present")
            expect(command("collect", req), (200, b"COLLECTED"))
            expect(target.call("exists", key), "missing")
            expect(dest("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "DELETED")
            original = work / source_key
            exact = ("--version-id", version) if version is not None else ()
            store.aws("get-object", "--key", source_key, *exact, str(original), check=True)
            expect(original.read_bytes(), contents.encode())
        expect(len(source_wire), before_cleanup[0])
        expect([urlsplit(path).path.rsplit("/", 1)[1] for method, path in target_wire[before_cleanup[1]:]
                if method == "DELETE"], [row[-1]["bindings"][0]["objectKey"] for row in copied])
        store.aws("get-object", "--key", direct_key, str(work / "latest-after-gc"), check=True)
        expect((work / "latest-after-gc").read_bytes(), store.body.read_bytes())

        # Receipts remain queryable after physical deletion, but replay must not
        # repeat installation, fetch source bytes or resurrect a detached owner.
        kill(proc)
        proc, port = boot()
        before_replay = len(source_wire), len(target_wire)
        expect(json.loads(ok(f"frozen-versions/{activation_op}", json.dumps(activation_request))), activation)
        for entry, _, _, _, receipt in copied:
            expect(json.loads(ok("frozen-versions/copy", json.dumps(entry))), receipt)
            expect(command("lookup", owner_request(entry)), (200, b"UNKNOWN"))
        expect((len(source_wire), len(target_wire)), before_replay)
        expect(audit(), saved_audit)
        expect(dest("""
            SELECT (SELECT count(*) FROM fixture_installed_payload_owner),
                   (SELECT count(*) FROM nd_payload_ref JOIN fixture_frozen_copy USING(object_key));
        """), "0|0")
        print("DC-51 frozen owner PASS: in-flight GET revoked, target-only GC, exact sources and audit survive replay")
        print("DC-44/DC-51 frozen version cross-store PASS: exact GET after seal, stale controller fenced, original activation and owners recover")
        if mixed:
            print("DC-41/DC-51 mixed inventory PASS: managed immutable key and exact versions retain original bindings after restart")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--mixed", action="store_true")
    args = parser.parse_args()
    run(args.binary.resolve(strict=True), mixed=args.mixed)

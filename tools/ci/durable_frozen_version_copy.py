"""Freeze source version inventory before copying exact versions across real stores."""
import hashlib
import json
import secrets
import sys
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event, Thread
from urllib.parse import parse_qs, urlsplit

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_external_payload_migration import object_relay
from durable_outbox_copy import wait_for
from durable_payload_external_closure import Minio
from saga_forward_cutover import kill, unread_post


def run(binary):
    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        source_dir, target_dir = work / "source", work / "target"
        source_dir.mkdir()
        target_dir.mkdir()
        store, target = Minio(stack, source_dir), Minio(stack, target_dir)
        store.aws("put-bucket-versioning", "--versioning-configuration", "Status=Enabled", check=True)
        source_wire = []
        endpoint, hold_object = object_relay(stack, f"http://127.0.0.1:{store.port}",
                                             lambda method, path: source_wire.append((method, path)))
        target_wire = []
        target_endpoint, _ = object_relay(stack, f"http://127.0.0.1:{target.port}",
                                           lambda method, path: target_wire.append((method, path)))
        uri, source = stack.enter_context(database("migration"))
        target_uri, dest = stack.enter_context(database("migration"))
        source((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        dest((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for number in (27, 31, 38, 40, 41, 42, 43, 52, 58, 60, 62):
            file, = migrations.glob(f"V{number:03d}__*.sql")
            source(file.read_text())
        for number in (27, 31, 38, 40, 41, 42, 43, 51, 52, 53, 54, 58, 60, 62, 63):
            file, = migrations.glob(f"V{number:03d}__*.sql")
            dest(file.read_text())
        tenant = "payload-external-proof"
        auth = secrets.token_hex(32)
        plan = dict(migration="frozen-versions", planDigest="a" * 64, sourceResource="origin", sourceEpoch=1,
                    targetResource="target", targetEpoch=2, sourceSnapshotDigest="c" * 64,
                    targetIncarnation="8ccaab66-2096-4d8b-9e70-e4116257b588")
        scope = dict(plan=plan, sourceTenant=tenant, targetTenant="migration-target", directStore="source-direct-store")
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
        versions = {}
        attested = Event()
        hold_proof, proof_arrived, release_proof = Event(), Event(), Event()
        decisions = []

        class IsolationVerifier(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                proposal = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                document = proposal["document"]
                identities = {x["objectKey"]: (x["providerVersion"], x["digest"], x["profile"]) for x in document["entries"]}
                scope_with_defaults = dict(scope, plan=dict(plan, outboxManaged=False))
                admitted = (self.path == "/proof" and self.headers["Authorization"] == "Bearer " + auth
                            and document["scope"] in (scope, scope_with_defaults) and identities == versions and attested.is_set())
                decisions.append((proposal, admitted))
                if admitted and hold_proof.is_set():
                    proof_arrived.set()
                    assert release_proof.wait(4), "controller takeover barrier did not release"
                response = json.dumps(dict(inventoryDigest=proposal["inventoryDigest"], evidenceId="revoked-source-writer")).encode()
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

        def boot():
            access, secret = store.credentials
            target_access, target_secret = target.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "DIRECT": "1", "CLOSED_EXTERNAL_DRAIN": "1", "VERSIONED_DIRECT": "1", "VERSIONED_MULTIPART": "1",
                "AUTO": "0", "FROZEN_SCOPE": json.dumps(scope),
                "FROZEN_ISOLATION_VERIFIER": f"http://127.0.0.1:{verifier.server_port}/proof",
                "TARGET_DB": target_uri, "TARGET_ENDPOINT": target_endpoint, "TARGET_BUCKET": "neton-payload-proof",
                "TARGET_ACCESS": target_access, "TARGET_SECRET": target_secret,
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
        dest("""
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,frozen_version_profile_digest)
            VALUES ('target','frozen-versions','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,repeat('c',64),:'profile');
        """, profile=profile)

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
        versions.update({direct_key: (direct_version, hashlib.sha256(direct_text.encode()).hexdigest(), "OWNER_DIRECT"),
                         broker_key: (broker_version, multipart_digest, "BROKER_MULTIPART")})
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
        attested.set()
        proc, port = boot()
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
        proof = assert_published(source_controller)
        expect(proof["isolationEvidenceId"], "revoked-source-writer")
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
        with ThreadPoolExecutor(max_workers=1) as executor:
            with hold_object("GET") as blocked:
                stale = executor.submit(call, "frozen-versions/copy", json.dumps(first))
                expect(blocked(), direct_key)
                dest("UPDATE nd_migration_control SET controller_until=clock_timestamp()-interval '1 second';")
                target_controller = json.loads(ok("frozen-versions/target-takeover", json.dumps(target_controller)))
            expect(stale.result(timeout=8), refused)
        expect(len(target_wire), before[1])
        expect(dest("SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch) FROM nd_migration_control;"), "0|0|0")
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
        r1 = json.loads(ok("frozen-versions/copy", json.dumps(first)))
        expect(command("seal", target_controller), refused)
        expect(command("retire", source_controller), refused)
        r2 = json.loads(ok("frozen-versions/copy", json.dumps(second)))
        known_gets = [(urlsplit(path).path.rsplit("/", 1)[1], parse_qs(urlsplit(path).query).get("versionId"))
                      for method, path in source_wire[before[0]:] if method == "GET"]
        expect(known_gets, [(direct_key, [direct_version])] * 3 + [(broker_key, [broker_version])])
        expect(dest("SELECT frozen_source_version FROM nd_migration_batch_payload ORDER BY batch_id;").splitlines(),
               [direct_version, broker_version])
        ready = json.loads(ok("frozen-versions/seal", json.dumps(target_controller)))
        expect(ready["manifestVersion"], 2)
        expect(ready["inventoryDigest"], proof["inventory"]["inventoryDigest"])
        before = (len(source_wire), len(target_wire))
        expect(call("frozen-versions/copy", json.dumps(dict(second, batch=dict(second["batch"], id="extra", expectedVersion=2,
                                                                           cursor=2, nextCursor=3)))), refused)
        expect(command("activate", target_controller), refused)
        expect(len(source_wire), before[0])
        expect(len(target_wire), before[1])
        ok("frozen-versions/retire", json.dumps(source_controller))
        expect(command("plain-activate", target_controller), refused)
        dest("""
            CREATE TRIGGER fixture_refuse_frozen_owner BEFORE INSERT ON fixture_installed_payload_owner
                FOR EACH ROW WHEN (NEW.owner='target-multipart-owner') EXECUTE FUNCTION fixture_refuse_frozen_write();
        """)
        expect(command("activate", target_controller)[0], 500)
        expect(dest("""
            SELECT phase,(SELECT count(*) FROM nd_migration_activation),(SELECT count(*) FROM fixture_installed_payload_owner),
                (SELECT count(*) FROM nd_payload_ref WHERE owner IN ('target-direct-owner','target-multipart-owner'))
            FROM nd_migration_control;
        """), "FROZEN|0|0|0")
        dest("DROP TRIGGER fixture_refuse_frozen_owner ON fixture_installed_payload_owner;")
        with unread_post(port, "/frozen-versions/activate", json.dumps(target_controller), auth):
            wait_for(lambda: dest("SELECT phase FROM nd_migration_control;"), lambda phase: phase == "ACTIVATED",
                     "original frozen-version target activation commits")
            kill(proc)
        _, port = boot()
        activation = json.loads(ok("frozen-versions/activate", json.dumps(target_controller)))
        expect(activation["manifestDigest"], ready["manifestDigest"])
        expect(json.loads(ok("frozen-versions/copy", json.dumps(first))), r1)
        expect(json.loads(ok("frozen-versions/copy", json.dumps(second))), r2)
        expect((len(source_wire), len(target_wire)), before)
        expect(dest("SELECT count(*) FROM fixture_frozen_copy;"), "2")
        expect(dest("SELECT count(*) FROM fixture_installed_payload_owner;"), "2")
        for entry, contents in ((first, direct_text), (second, multipart_text)):
            expect(ok("frozen-versions/lookup", json.dumps(dict(batch=entry["batch"]["id"], slot="body",
                                                            token=str(uuid.uuid4()), owner=entry["targetOwner"]))), contents)
        print("DC-44/DC-51 frozen version cross-store PASS: exact GET after seal, stale controller fenced, original activation and owners recover")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True))

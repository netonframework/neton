"""Move the activated mixed payload inventory to a third store for serial-next."""
import hashlib
import json
import uuid
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_external_payload_migration import object_relay
from durable_outbox_copy import wait_for
from durable_payload_external_closure import Minio
from saga_forward_cutover import kill, unread_post


def prepare(stack, binary, work, auth, middle_uri, middle, middle_store, middle_endpoint,
            previous, proof, next_peer, next_peer_origin, pool_origin, next_pool, drain, reclaimed):
    tenant = "migration-target"
    bucket = "neton-payload-proof"
    receipt = previous["receiptId"]
    plan = dict(migration="serial-next", planDigest=hashlib.sha256(f"plan:{receipt}".encode()).hexdigest(),
                sourceResource=f"payload-next:{receipt}", sourceEpoch=2, targetResource="third-payload",
                targetEpoch=3, targetIncarnation=str(uuid.uuid4()),
                sourceSnapshotDigest=hashlib.sha256(f"snapshot:{receipt}".encode()).hexdigest())
    managed = f"{middle_endpoint}/{bucket}/true"
    scope = dict(plan=plan, sourceTenant=tenant, targetTenant=tenant, managedStore=managed)
    source = dict(migration=plan["migration"], planDigest=plan["planDigest"], controllerToken="middle-controller")
    target = dict(source, controllerToken="third-controller")

    # V066 includes every non-finalized row, not just the previous migration's bindings.
    rows = middle("""
        SELECT p.object_key,i.owner,p.digest,b.batch_id FROM nd_payload p
        JOIN fixture_installed_payload_owner i USING(object_key)
        JOIN nd_payload_ref r USING(tenant,object_key,owner)
        JOIN nd_migration_batch_payload b ON b.tenant=p.tenant AND b.object_key=p.object_key AND b.target_owner=i.owner
        JOIN nd_migration_activation a ON a.resource_id=b.resource_id AND a.migration_id=b.migration_id
        WHERE a.receipt_id=:'receipt' AND p.tenant=:'tenant' AND p.state='LIVE'
          AND p.upload_phase='SETTLED' AND p.provider_version IS NULL AND NOT p.cleanup_final
        ORDER BY p.object_key;
    """, receipt=receipt, tenant=tenant).splitlines()
    facts, original_batches = {}, {}
    for row in rows:
        key, owner, digest, batch_id = row.split("|")
        facts[key] = (owner, digest)
        original_batches[key] = batch_id
    expect(len(facts) + len(reclaimed), previous["manifestVersion"])
    for key, batch in reclaimed.items():
        expect(middle("""
            SELECT b.batch_id FROM nd_migration_batch_payload b JOIN nd_payload p USING(tenant,object_key)
            JOIN nd_migration_activation a USING(resource_id,migration_id)
            WHERE a.receipt_id=:'receipt' AND b.object_key=:'key' AND p.cleanup_final AND p.state='DELETED'
              AND p.migration_bound_owner=b.target_owner AND p.digest=b.digest;
        """, key=key, receipt=receipt), batch)
    keys = middle("""
        SELECT object_key FROM nd_payload WHERE tenant=:'tenant' AND NOT cleanup_final ORDER BY object_key;
    """, tenant=tenant).splitlines()
    if keys != sorted(facts):
        raise AssertionError(f"Clean unrelated middle catalog keys before serial-next: {sorted(set(keys) - facts.keys())}")

    migrations = ROOT / "neton-durable/sql/postgresql"
    version_delete, = migrations.glob("V061__*.sql")
    middle(version_delete.read_text())
    middle((migrations / "V073__frozen_payload_successor.sql").read_text())
    middle((migrations / "V074__frozen_payload_finalized_lineage.sql").read_text())
    third_uri, third = stack.enter_context(database("migration"))
    third((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
    for number in (27, 31, 38, 40, 41, 42, 43, 51, 52, 53, 54, 58, 60, 62, 63, 64, 66, 67):
        file, = migrations.glob(f"V{number:03d}__*.sql")
        third(file.read_text())
    third("""
        CREATE TABLE fixture_frozen_copy (batch_id text PRIMARY KEY,object_key uuid UNIQUE NOT NULL);
        CREATE TABLE fixture_installed_payload_owner (owner text PRIMARY KEY,object_key uuid UNIQUE NOT NULL);
        UPDATE nd_migration_control SET resource_id=:'resource',migration_id=:'migration',plan_digest=:'digest',
            controller_token=:'token',controller_until=clock_timestamp()+interval '5 min',phase='FROZEN'
        WHERE resource_id='target';
    """, resource=plan["targetResource"], migration=plan["migration"], digest=plan["planDigest"],
          token=target["controllerToken"])
    directory = work / "third-payload"
    directory.mkdir()
    store = Minio(stack, directory)
    wire = []
    endpoint, hold = object_relay(stack, f"http://127.0.0.1:{store.port}",
                               lambda method, path: wire.append((method, path)))
    isolated = False

    class IsolationVerifier(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            proposal = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            document = proposal["document"]
            entries = document["entries"]
            admitted = (isolated and self.path == "/proof" and self.headers.get("Authorization") == "Bearer " + auth
                        and document["scope"] in (scope, dict(scope, plan=dict(plan, outboxManaged=False)))
                        and document.get("inventoryProfile") == "MIXED_IMMUTABLE"
                        and len(entries) == len(facts)
                        and {e["objectKey"]: (e["owner"], e["digest"]) for e in entries} == facts
                        and all(e.get("providerVersion") is None and e["store"] == managed
                                and e["profile"] == "MANAGED_IMMUTABLE" and e["kind"] == "MANAGED_IMMUTABLE_KEY"
                                for e in entries))
            response = json.dumps(dict(inventoryDigest=proposal["inventoryDigest"],
                                       evidenceId="revoked-middle-writer")).encode()
            self.send_response(200 if admitted else 409)
            self.send_header("Content-Length", str(len(response)))
            self.end_headers()
            self.wfile.write(response)

    verifier = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), IsolationVerifier))
    thread = Thread(target=verifier.serve_forever, daemon=True)
    thread.start()
    stack.callback(thread.join, 5)
    stack.callback(verifier.shutdown)

    def boot(completion=proof, replay=False):
        access, secret = middle_store.credentials
        target_access, target_secret = store.credentials
        unreachable = "http://127.0.0.1:1"
        return start(stack, binary, "payload", middle_uri, auth, payload={
            "ENDPOINT": middle_endpoint, "BUCKET": bucket, "ACCESS": access, "SECRET": secret,
            "DIRECT": "1", "DIRECT_TENANT": "migration-target", "CLOSED_EXTERNAL_DRAIN": "1",
            "VERSIONED_DIRECT": "1", "VERSIONED_MULTIPART": "1", "AUTO": "0",
            "PREVIOUS_ACTIVATION": json.dumps(previous), "COMPLETION": json.dumps(completion),
            "FROZEN_SCOPE": json.dumps(scope),
            "FROZEN_ISOLATION_VERIFIER": f"http://127.0.0.1:{verifier.server_port}/proof",
            "TARGET_DB": third_uri, "TARGET_ENDPOINT": endpoint, "TARGET_BUCKET": bucket,
            "TARGET_ACCESS": target_access, "TARGET_SECRET": target_secret,
            "FROZEN_PEER_MEMBER": json.dumps(next_peer), "FROZEN_POOL_MEMBER": json.dumps(next_pool),
            "FROZEN_PEER_RETIREMENT": unreachable if replay else next_peer_origin,
            "FROZEN_POOL_RETIREMENT": unreachable if replay else pool_origin,
        })

    def command(op, body=None):
        return request(port, "/frozen-versions/" + op, "" if body is None else json.dumps(body), auth)

    def ok(op, body=None):
        status, raw = command(op, body)
        assert status == 200, (op, status, raw)
        return raw.decode()

    proc, port = boot(dict(proof, activations=proof["activations"][:-1]))
    expect(command("prepare-successor", source), (409, b"REFUSED"))
    expect(middle("SELECT count(*) FROM nd_migration_control WHERE resource_id=:'id';", id=plan["sourceResource"]), "0")
    stop(proc)
    proc, port = boot()
    third("""
        INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
            target_incarnation,target_epoch,source_snapshot_digest,frozen_version_profile_digest,
            frozen_version_group_roster_digest,frozen_version_mixed_managed_store)
        VALUES (:'resource',:'migration',:'source',2,:'resource',:'incarnation',3,:'snapshot',:'profile',:'roster',:'store');
    """, resource=plan["targetResource"], migration=plan["migration"], source=plan["sourceResource"],
          incarnation=plan["targetIncarnation"], snapshot=plan["sourceSnapshotDigest"],
          profile=ok("profile"), roster=ok("roster"), store=managed)
    with unread_post(port, "/frozen-versions/prepare-successor", json.dumps(source), auth):
        wait_for(lambda: middle("SELECT count(*) FROM nd_frozen_payload_successor;"), lambda n: n == "1",
                 "commit payload successor before controller restart")
        kill(proc)
    proc, port = boot()
    expect(ok("prepare-successor", source), "PREPARED")
    drain(port)
    stop(proc)
    old = middle_store.credentials
    expect(middle_store.call("rotate"), "rotated")
    denied = middle_store.aws("head-object", "--key", keys[0], creds=old)
    assert denied.returncode != 0, "previous middle credentials still work"
    isolated = True
    proc, port = boot()
    published = json.loads(ok("publish", source))
    middle("""
        CREATE TEMP TABLE lineage_probe(resource_id text, document jsonb);
        CREATE TRIGGER verify_binding BEFORE INSERT ON lineage_probe
            FOR EACH ROW EXECUTE FUNCTION nd_check_frozen_payload_lineage();
        DO $$ BEGIN
            INSERT INTO lineage_probe SELECT resource_id,document #- '{entries,0}'
                FROM nd_frozen_version_inventory WHERE resource_id LIKE 'payload-next:%';
            RAISE EXCEPTION 'accepted missing live predecessor';
        EXCEPTION WHEN check_violation THEN
            IF SQLERRM <> 'Frozen successor lost an activated payload binding' THEN RAISE; END IF;
        END $$;
    """)
    expect(published["isolationEvidenceId"], "revoked-middle-writer")
    expect(json.loads(ok("target-pin", target)), published)
    inventory = published["inventory"]["inventoryDigest"]
    copies = []
    for index, key in enumerate(keys):
        owner, digest = facts[key]
        original = directory / key
        middle_store.aws("get-object", "--key", key, str(original), check=True)
        contents = original.read_bytes()
        expect(hashlib.sha256(contents).hexdigest(), digest)
        batch = dict(id=original_batches[key], requestDigest=hashlib.sha256(f"{inventory}:{key}".encode()).hexdigest(),
                     expectedVersion=index, cursor=index, nextCursor=index + 1)
        entry = dict(authority=target, batch=batch, inventoryDigest=inventory, sourceKey=key,
                     slot="body", sizeBytes=len(contents), targetOwner=owner)
        binding, = json.loads(ok("copy", entry))["bindings"]
        expect((binding["digest"], binding["sizeBytes"]), (digest, len(contents)))
        assert binding["objectKey"] not in facts
        copies.append((batch["id"], key, binding["objectKey"], owner, contents))
    member = json.loads(ok("seal-grouped", target))
    expect(member["manifestVersion"], len(copies))
    _, origin = start(stack, binary, "migration", middle_uri, auth, cutover={"RESOURCE": plan["sourceResource"]})

    activation_request = None

    def bind(members, group):
        nonlocal activation_request
        expect(ok("group-digest", members), group)
        data = dict(authority=target, member=member, members=members, expectedGroup=group)
        activation_request = data
        ready = json.loads(ok("pin-grouped", data))
        expect(ready["inventoryDigest"], inventory)
        ok("retire-grouped", dict(authority=source, expectedGroup=group))

        def lookup(_):
            return command("activation-grouped", data)

        def activate():
            nonlocal proc, port
            with unread_post(port, "/frozen-versions/activate-grouped", json.dumps(data), auth):
                committed = wait_for(lambda: third("SELECT receipt_id FROM nd_migration_activation;"), bool,
                                     "third payload activation commits without its reply")
                kill(proc)
            proc, port = boot(replay=True)
            before = len(wire)
            activation = json.loads(ok("activate-grouped", data))
            expect(activation["receiptId"], committed)
            expect(activation["manifestDigest"], member["manifestDigest"])
            expect(activation["activationGroup"], group)
            status, raw = lookup(None)
            expect(status, 200)
            expect(json.loads(raw), activation)
            expect(len(wire), before)
            expect(third("SELECT count(*) FROM fixture_installed_payload_owner;"), str(len(copies)))
            for batch, key, new_key, owner, contents in copies:
                expect(third("""
                    SELECT b.source_object_key,b.source_profile,b.object_key,p.state,p.upload_phase,
                           p.provider_version IS NULL,r.owner
                    FROM nd_migration_batch_payload b JOIN nd_payload p USING(tenant,object_key)
                    JOIN nd_payload_ref r USING(tenant,object_key)
                    JOIN fixture_installed_payload_owner i USING(object_key,owner)
                    WHERE b.tenant=:'tenant' AND b.batch_id=:'batch' AND b.target_owner=i.owner;
                """, tenant=tenant, batch=batch), f"{key}|MANAGED_IMMUTABLE|{new_key}|LIVE|SETTLED|t|{owner}")
                lookup_body = dict(batch=batch, slot="body", token=str(uuid.uuid4()), owner=owner, expectedGroup=group)
                expect(command("lookup", lookup_body), (200, contents))
            return committed

        return lookup, activate

    def verify_collection():
        nonlocal proc, port
        audit = """
            SELECT to_jsonb(a),to_jsonb(b),to_jsonb(p)
            FROM nd_migration_activation a JOIN nd_migration_batch b USING(resource_id,migration_id)
            JOIN nd_migration_batch_payload p USING(resource_id,migration_id,batch_id)
            ORDER BY b.batch_id,p.slot;
        """
        saved = third(audit)
        expect(len(saved.splitlines()), len(copies))
        activation = json.loads(ok("activation-grouped", activation_request))
        refused = (409, b"REFUSED")
        requests = []
        with ThreadPoolExecutor(1) as pool:
            for batch, old_key, key, owner, _ in copies:
                req = dict(batch=batch, slot="body", token=str(uuid.uuid4()), owner=owner,
                           expectedGroup=activation["activationGroup"])
                requests.append(req)
                third("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=key)
                expect(command("collect", req), refused)
                with hold("GET") as blocked:
                    reading = pool.submit(command, "lookup", req)
                    expect(blocked(), key)
                    expect(command("detach", req), (200, b"DETACHED"))
                    expect(command("collect", req), refused)
                    expect(third("SELECT count(*) FROM nd_payload_reader WHERE object_key=:'key';", key=key), "1")
                expect(reading.result(timeout=8), (200, b"UNKNOWN"))
                expect(command("collect", req), (200, b"COLLECTED"))
                expect(store.call("exists", key), "missing")
                expect(middle_store.call("exists", old_key), "present")
        kill(proc)
        proc, port = boot(replay=True)
        before = len(wire)
        expect(json.loads(ok("activate-grouped", activation_request)), activation)
        for req in requests:
            expect(command("lookup", dict(req, token=str(uuid.uuid4()))), (200, b"UNKNOWN"))
        expect(len(wire), before)
        expect(third(audit), saved)
        expect(third("SELECT count(*) FROM fixture_installed_payload_owner;"), "0")
        expect(third("SELECT count(*) FROM nd_payload_ref;"), "0")
        for key, batch in reclaimed.items():
            expect(middle_store.call("exists", key), "missing")
            expect(third("SELECT count(*) FROM nd_migration_batch WHERE batch_id=:'id';", id=batch), "0")
            expect(middle("SELECT batch_id FROM nd_migration_batch_payload WHERE object_key=:'key';", key=key), batch)
        if reclaimed:
            print("DC-33/DC-41 finalized lineage PASS: original audit retained, no resurrection or live omission")
        print("DC-33/DC-51 successor GC PASS: leased reads fenced, only third copies deleted, audit survives restart")

    return member, f"http://127.0.0.1:{origin}", bind, verify_collection

"""DC-41 joint payload guard and DC-51 owner handoff on real HTTP, PostgreSQL and MinIO."""
import argparse
import hashlib
import json
import secrets
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start, stop
from durable_payload import minio
from saga_forward_cutover import kill, unread_post
from durable_outbox_copy import wait_for


def run(binary, exhaust=None, with_saga=False):
    assert not (exhaust and with_saga)
    with ExitStack() as stack:
        source, source_exists, rotate = minio(stack, credential_rotation=True)
        target, target_exists, overwrite_target = minio(stack, fault_writer=True)
        source_uri, source_sql = stack.enter_context(database("payload"))
        target_uri, target_sql = stack.enter_context(database("migration"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for filename in ("V005__migration_batches.sql", "V014__migration_cutover.sql",
                         "V016__outbox_cutover_profile.sql", "V020__migration_activation_group.sql",
                         "V027__payload_io_drain.sql", "V031__payload_migration_quiescence.sql"):
            source_sql((migrations / filename).read_text())
        target_sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        token = secrets.token_hex(32)
        verify_store = None
        verified = []

        class IsolationVerifier(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                expected = {
                    "first": "local",
                    "second": {"manifestVersion": 1, "manifestDigest": "d" * 64, "plan": {
                        "migration": "plan", "planDigest": "a" * 64, "sourceResource": "origin", "sourceEpoch": 1,
                        "targetResource": "target", "targetEpoch": 2, "sourceSnapshotDigest": "c" * 64,
                        "targetIncarnation": "8ccaab66-2096-4d8b-9e70-e4116257b588",
                    }},
                }
                ok = (self.path == "/proof" and self.headers["Authorization"] == "Bearer " + token
                      and body == expected and verify_store is not None and verify_store(key))
                if ok:
                    verified.append(body)
                response = b"ISOLATED" if ok else b"UNVERIFIED"
                self.send_response(200 if ok else 409)
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)

        verifier = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), IsolationVerifier))
        thread = threading.Thread(target=verifier.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(verifier.shutdown)
        config = source | {"TARGET_" + key: value for key, value in target.items()} | {
            "TARGET_DB": target_uri, "IO_DRAIN": "1",
            "ISOLATION_VERIFIER": f"http://127.0.0.1:{verifier.server_port}/proof",
        }

        def service():
            return start(stack, binary, "payload", source_uri, token, payload=config)

        proc, port = service()

        def call(op, body=""):
            return request(port, "/" + op, body, token)

        def ok(op, body=""):
            status, response = call(op, body)
            expect(status, 200)
            return response.decode()

        def endpoint(op):
            return "external-payload/joint-" + op

        cutover = """
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES (:'resource','plan','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,
                repeat('c',64),NULLIF(:'profile',''));
        """
        profile = ok(endpoint("profile"))
        target_sql(cutover, resource="target", profile=profile)
        source_sql("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,
                phase,verified_version,verified_digest)
            VALUES ('origin','plan',repeat('a',64),'origin-controller',clock_timestamp()+interval '1 hour',
                'FROZEN',0,repeat('c',64));
        """)
        source_sql(cutover, resource="origin", profile="")
        source_sql("INSERT INTO fixture_payload_owner VALUES ('before-cutover'), ('after-cutover');")

        key, upload = ok("payload/begin", "managed").split("|")
        value = "joint-proof"
        expect(ok("payload/managed-put", f"{key}|{upload}|{value}"), "STORED")
        expect(ok("payload/stage", f"{key}|{upload}"), "STAGED")
        expect(ok("payload/attach", f"{key}|owner"), "ATTACHED")
        digest = hashlib.sha256(value.encode()).hexdigest()
        logical_copy = f"controller|first|0|0|1|{key}|owner|{digest}|{len(value)}"
        failed_copies = []
        if exhaust is not None:
            target_sql("""
                CREATE TABLE fixture_batch_checkpoint(version bigint NOT NULL);
                CREATE FUNCTION fixture_record_batch_checkpoint() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_batch_checkpoint VALUES (NEW.manifest_version);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fixture_batch_checkpoint AFTER UPDATE OF manifest_version ON nd_migration_control
                    FOR EACH ROW WHEN (OLD.manifest_version<>NEW.manifest_version)
                    EXECUTE FUNCTION fixture_record_batch_checkpoint();
            """)
            for table in ("nd_migration_batch_payload", "fixture_batch_checkpoint"):
                exhaust(target_sql, proc, table, "MIGRATION",
                        lambda: call("external-payload/copy", f"{logical_copy}|{uuid.uuid4()}"))
                expect(ok("external-payload/copy", logical_copy), "null")
                expect(target_sql("""
                    SELECT cursor_pos,manifest_version,phase,(SELECT count(*) FROM nd_migration_batch),
                        (SELECT count(*) FROM fixture_import),(SELECT count(*) FROM nd_payload_ref)
                    FROM nd_migration_control;
                """), "0|0|FROZEN|0|0|0")
                failed_copies = target_sql("SELECT object_key FROM nd_payload WHERE state='STAGED';").splitlines()
                expect(len(failed_copies), 1 if table == "nd_migration_batch_payload" else 2)
                for orphan in failed_copies:
                    expect(target_exists(orphan), True)
            stop(proc)
            proc, port = service()
        copied = json.loads(ok("external-payload/copy", f"{logical_copy}|{uuid.uuid4()}"))
        target_key = copied["bindings"][0]["objectKey"]
        def lookup(batch="first", slot="body"):
            return call(endpoint("lookup"), f"{batch}|{slot}|{uuid.uuid4()}")
        expect(lookup(), (503, b"UNKNOWN"))
        expect(source_exists(key), True)
        expect(target_exists(target_key), True)
        if with_saga:
            orphan = json.loads(ok("external-payload/prepare", f"{logical_copy}|{uuid.uuid4()}"))["objectKey"]
            assert orphan != target_key
            expect(target_exists(orphan), True)
        if exhaust is not None:
            expect(target_sql("SELECT version FROM fixture_batch_checkpoint;"), "1")
            expect(json.loads(ok("external-payload/copy", logical_copy)), copied)
            assert target_key not in failed_copies
            for orphan in failed_copies:
                target_sql("UPDATE nd_payload SET retain_until=now(),upload_until=now() WHERE object_key=:'key';", key=orphan)
            expect(ok("external-payload/collect"), "2")
            for orphan in failed_copies:
                expect(target_exists(orphan), False)
            expect(target_exists(target_key), True)
            print("DC-18/DC-50/DC-53 payload batch disk-full PASS: original batch commits once; only failed copy attempts are collected")
        target_sql("UPDATE nd_migration_control SET verified_version=1,verified_digest=repeat('d',64);")

        def assert_closed():
            expect(target_sql("SELECT phase FROM nd_migration_control;"), "FROZEN")
            expect(target_sql("SELECT count(*) FROM nd_migration_activation;"), "0")

        def refused(op):
            expect(call(endpoint(op), "controller"), (409, b"REFUSED"))
            assert_closed()

        def sealed():
            return source_sql("""
                SELECT retirement_id,tenant,drain_id,proved_at,deadline FROM nd_payload_migration_quiescence;
            """)

        refused("activate")  # no source retirement
        if exhaust is not None:
            exhaust(source_sql, proc, "nd_payload_io_drain", "DRAIN",
                    lambda: call("payload/io-drain/start", "plan|45000"))
            expect(call("payload/io-drain/status", "plan"), (409, b"REFUSED"))
            expect(source_sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")
            assert_closed()
        pending_key, pending_token = ok("payload/begin", "managed").split("|")
        reader = str(uuid.uuid4())
        with ThreadPoolExecutor(max_workers=2) as pool:
            with hold_table(source_sql, "payload_attach_gate") as attaching:
                attachment = pool.submit(call, "payload/attach", f"{key}|before-cutover")
                attaching(1)
                expect(call("payload/io-drain/start", "plan|45000"), (409, b"REFUSED"))
                expect(source_sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")
            expect(attachment.result(), (200, b"ATTACHED"))

            with ExitStack() as upload_gate, hold_table(source_sql, "payload_read_gate") as waiting:
                writing = upload_gate.enter_context(hold_table(source_sql, "payload_put_gate"))
                pending_put = pool.submit(call, "payload/managed-put", f"{pending_key}|{pending_token}|in-flight")
                writing(1)
                read = pool.submit(call, "payload/read", f"{key}|owner|{reader}")
                waiting(1)
                expect(ok("payload/io-drain/start", "plan|45000"), "WAITING")
                expect(call("payload/attach", f"{key}|after-cutover"), (409, b"REFUSED"))
                expect(call("payload/detach", f"{key}|before-cutover"), (409, b"REFUSED"))
                retirement = ok(endpoint("retire"), "origin-controller")
                refused("activate")
                expect(sealed(), "")
                source_sql("UPDATE nd_payload_reader SET expires_at=clock_timestamp() WHERE token=CAST(:'token' AS uuid);",
                           token=reader)
                source_sql("UPDATE nd_payload SET upload_until=clock_timestamp() WHERE object_key=CAST(:'key' AS uuid);",
                           key=pending_key)
                expect(ok("payload/io-drain/status", "plan"), "WAITING")
                refused("activate")
                expect(sealed(), "")  # an expired upload token does not stop an in-flight PUT
                upload_gate.close()
                expect(pending_put.result(), (200, b"STORED"))
                expect(ok("payload/io-drain/status", "plan"), "QUIESCENT")
                refused("activate")
                expect(sealed(), "")  # status is not proof; the reader has not released
                refused("generic")
            expect(read.result(), (200, value.encode()))
        expect(source_exists(pending_key), True)
        expect(source_sql("SELECT string_agg(owner,',' ORDER BY owner) FROM nd_payload_ref;"), "before-cutover,owner")

        if exhaust is not None:
            cutoff = source_sql("SELECT deadline FROM nd_payload_io_drain;")
            exhaust(source_sql, proc, "nd_payload_migration_quiescence", "MIGRATION",
                    lambda: call(endpoint("activate"), "controller"))
            expect(sealed(), "")
            expect(source_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")
            assert_closed()
            expect(verified, [])
            expect(source_exists(key), True)
            expect(target_exists(target_key), True)
            stop(proc)
            proc, port = service()
            expect(source_sql("SELECT deadline FROM nd_payload_io_drain;"), cutoff)
        refused("activate")  # DB seal now exists, independent external isolation still absent
        proof = sealed()
        expect(proof.split("|")[:3], [retirement, "local", "plan"])
        stop(proc)
        proc, port = service()
        refused("activate")
        refused("generic")
        expect(sealed(), proof)
        expect(source_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")
        expect(target_exists(target_key), True)
        print("DC-41 joint payload guard PASS: restart recovers source seal; missing external proof never opens target")

        verify_store = rotate()
        expect(verify_store(key), True)
        refused("activate-rollback")
        expect(len(verified), 1)
        expect(target_sql("SELECT count(*) FROM fixture_import WHERE source_id=0;"), "0")
        if exhaust is not None:
            target_sql("""
                CREATE TABLE fixture_activation_phase(phase text NOT NULL);
                CREATE FUNCTION fixture_record_activation_phase() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_activation_phase VALUES (NEW.phase);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fixture_activation_phase AFTER UPDATE OF phase ON nd_migration_control
                    FOR EACH ROW WHEN (NEW.phase='ACTIVATED') EXECUTE FUNCTION fixture_record_activation_phase();
            """)
            for table in ("nd_migration_activation", "fixture_activation_phase"):
                before = len(verified)
                exhaust(target_sql, proc, table, "MIGRATION",
                        lambda: call(endpoint("activate"), "controller"))
                expect(len(verified), before + 1)
                assert_closed()
                expect(target_sql("SELECT count(*) FROM fixture_import WHERE source_id=0;"), "0")
                expect(source_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")
                expect(sealed(), proof)
                stop(proc)
                proc, port = service()
        before = len(verified)
        if with_saga:
            from serial_saga_runtime import run as serial_saga
            from saga_joint_business import prepare_business
            from saga_joint_inbox import prepare_inbox
            from saga_joint_outbox import prepare_outbox
            from saga_joint_timer import prepare_timer
            member = verified[-1]["second"]
            corrupt_next = False

            def read_dependency(wire):
                nonlocal corrupt_next
                status, body = call(endpoint("activation"), wire)
                if status == 200 and corrupt_next:
                    corrupt_next = False
                    body = json.dumps(dict(json.loads(body), manifestDigest="0" * 64)).encode()
                return status, body

            def activate_dependency():
                nonlocal proc, port, corrupt_next, verify_store
                with unread_post(port, "/" + endpoint("activate"), "controller", token):
                    wait_for(lambda: target_sql("SELECT phase FROM nd_migration_control;"),
                             lambda state: state == "ACTIVATED", "payload commits without a consumed activation reply")
                    kill(proc)
                proc, port = service()
                verify_store = None
                corrupt_next = True

            inbox_member, read_inbox, activate_inbox, verify_inbox = prepare_inbox(
                stack, binary, member["plan"]["migration"])
            outbox_member, read_outbox, activate_outbox, verify_outbox = prepare_outbox(
                stack, binary, member["plan"]["migration"])
            business_member, read_business, activate_business, verify_business = prepare_business(
                stack, binary, member["plan"]["migration"])
            timer_move, read_timer, activate_timer, verify_timer = prepare_timer(
                stack, binary, member["plan"]["migration"])
            serial_saga(binary, migrate=True, business_start=True, linked_business=True, dependencies=(
                (member, read_dependency, activate_dependency),
                (inbox_member, read_inbox, activate_inbox),
                (outbox_member, read_outbox, activate_outbox),
                (business_member, read_business, activate_business),
            ), timer_dependency=(timer_move, read_timer, activate_timer))
            verify_inbox()
            verify_outbox()
            verify_business()
            verify_timer()
            activation = json.loads(ok(endpoint("activation"), json.dumps(member)))["receiptId"]
        else:
            activation = ok(endpoint("activate"), "controller")
        expect(len(verified), before + 1)
        expect(target_sql("SELECT receipt_id,retirement_id FROM nd_migration_activation;"), f"{activation}|{retirement}")
        expect(target_sql("SELECT phase FROM nd_migration_control;"), "ACTIVATED")
        stop(proc)
        # Pin the profile selected before activation, not a value read back from the destination.
        for pin in (None, "0" * 64):
            if pin is not None:
                config["AUTHORITY_GROUP"] = pin
            proc, port = service()
            expect(lookup(), (503, b"UNKNOWN"))
            expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            expect(target_sql("SELECT count(*) FROM fixture_verified_get;"), "0")
            stop(proc)
        config["AUTHORITY_GROUP"] = profile
        proc, port = service()
        verify_store = None
        expect(ok(endpoint("activate"), "controller"), activation)
        expect(len(verified), before + 1)
        expect(target_sql("SELECT count(*) FROM fixture_import WHERE source_id=0 AND value='activated';"), "1")
        if exhaust is not None:
            expect(target_sql("SELECT phase FROM fixture_activation_phase;"), "ACTIVATED")
        expect(source_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")
        expect(sealed(), proof)
        expect(target_exists(target_key), True)
        expect(request(port, "/" + endpoint("lookup"), f"first|body|{uuid.uuid4()}")[0], 401)
        with _hold_fixture_lock(target_sql,
                                "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(hashtextextended('neton-durable:target',0));",
                                "payload target authority fence"):
            expect(lookup(), (503, b"UNKNOWN"))
            expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(lookup(), (200, value.encode()))
        expect(lookup(batch="missing"), (404, b"NOT_FOUND"))
        expect(lookup(slot="missing"), (404, b"NOT_FOUND"))
        expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        with ThreadPoolExecutor(1) as pool:
            with _hold_fixture_lock(target_sql, "SELECT pg_backend_pid() FROM payload_renew_gate FOR UPDATE;",
                                    "completed bounded MinIO read") as blocked:
                in_flight = pool.submit(lookup)
                blocked(1)
                expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "1")
                target_sql("UPDATE fixture_payload_lookup_policy SET allowed=false;")
            expect(in_flight.result(timeout=5), (403, b"FORBIDDEN"))
        expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(lookup(slot="missing"), (403, b"FORBIDDEN"))
        target_sql("UPDATE fixture_payload_lookup_policy SET allowed=true;")
        expect(lookup(), (200, value.encode()))
        if with_saga:
            expect(json.loads(ok("external-payload/copy", logical_copy)), copied)
            target_sql("UPDATE nd_payload SET retain_until=now(),upload_until=now() WHERE object_key=:'key';",
                       key=orphan)
            expect(ok("external-payload/collect-key", orphan), "COLLECTED")
            expect(target_exists(orphan), False)
            expect(target_exists(target_key), True)
            expect(target_sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=target_key), "1")
            expect(lookup(), (200, value.encode()))
        print("DC-29/DC-35 payload authority PASS: original batch and slot read only from the active target")
        print("DC-35/DC-43 payload authority revocation PASS: bytes and existence withheld; reader released")
        print("DC-41 joint activation PASS: old MinIO credentials rejected; rollback and restart retain one target activation")
        if exhaust is None:
            gets = "SELECT count(*) FROM fixture_verified_get;"
            before_bad = int(target_sql(gets))
            overwrite_target(target_key, b"x" * len(value))
            expect(lookup(), (503, b"UNKNOWN"))
            expect(target_sql("SELECT integrity_problem FROM nd_payload WHERE object_key=:'key';", key=target_key),
                   "DIGEST_MISMATCH")
            expect(int(target_sql(gets)), before_bad + 1)
            stop(proc)
            proc, port = service()
            overwrite_target(target_key, value.encode())
            expect(lookup(), (503, b"UNKNOWN"))
            expect(int(target_sql(gets)), before_bad + 1)
            expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            expect(target_sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=target_key), "1")
            expect(target_exists(target_key), True)
            print("DC-19 payload authority integrity PASS: corrupted bytes quarantine the original target without repeat GET")
        if with_saga:
            print("DC-39/DC-41 joint Saga PASS: Inbox, Outbox, business rows, payload and timer receipts gate recovery")


def run_owned(binary):
    with ExitStack() as stack:
        source, source_exists, rotate = minio(stack, credential_rotation=True)
        target, target_exists = minio(stack)
        source_uri, source_sql = stack.enter_context(database("payload"))
        target_uri, target_sql = stack.enter_context(database("migration"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for filename in ("V005__migration_batches.sql", "V014__migration_cutover.sql",
                         "V016__outbox_cutover_profile.sql", "V020__migration_activation_group.sql",
                         "V027__payload_io_drain.sql", "V031__payload_migration_quiescence.sql"):
            source_sql((migrations / filename).read_text())
        target_sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        target_sql((migrations / "V027__payload_io_drain.sql").read_text())
        target_sql((migrations / "V051__payload_owner_handoff.sql").read_text())
        target_sql("""
            CREATE TABLE fixture_installed_payload_owner (owner text PRIMARY KEY, object_key uuid UNIQUE NOT NULL);
            CREATE SEQUENCE fixture_owned_install_attempt;
        """)
        token = secrets.token_hex(32)
        expected_proof = verify_store = source_key = None
        decisions = []

        class IsolationVerifier(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                ok = (self.path == "/proof" and self.headers.get("Authorization") == "Bearer " + token
                      and body == expected_proof and verify_store is not None and verify_store(source_key))
                decisions.append(ok)
                response = b"ISOLATED" if ok else b"UNVERIFIED"
                self.send_response(200 if ok else 409)
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)

        verifier = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), IsolationVerifier))
        thread = threading.Thread(target=verifier.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(verifier.shutdown)
        config = source | {"TARGET_" + name: value for name, value in target.items()} | {
            "TARGET_DB": target_uri, "IO_DRAIN": "1",
            "ISOLATION_VERIFIER": f"http://127.0.0.1:{verifier.server_port}/proof",
        }

        def service():
            return start(stack, binary, "payload", source_uri, token, payload=config)

        proc, port = service()

        def call(path, body=""):
            return request(port, "/" + path, body, token)

        def ok(path, body=""):
            status, response = call(path, body)
            if status != 200:
                raise AssertionError(f"{path}: HTTP {status}: {response!r}")
            return response.decode()

        def endpoint(op):
            return "external-payload/joint-" + op

        cutover = """
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES (:'resource','plan','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,
                repeat('c',64),NULLIF(:'profile',''));
        """
        placeholder = "d" * 64
        profile = ok(endpoint("profile"), "owned|profile|" + placeholder)
        expect(ok(endpoint("profile"), "owned|profile|" + "e" * 64), profile)
        assert profile != ok(endpoint("profile"))
        target_sql(cutover, resource="target", profile=profile)
        source_sql("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,
                phase,verified_version,verified_digest)
            VALUES ('origin','plan',repeat('a',64),'origin-controller',clock_timestamp()+interval '1 hour',
                'FROZEN',0,repeat('c',64));
        """)
        source_sql(cutover, resource="origin", profile="")

        source_key, upload = ok("payload/begin", "managed").split("|")
        value = "owned-handoff"
        expect(ok("payload/managed-put", f"{source_key}|{upload}|{value}"), "STORED")
        expect(ok("payload/stage", f"{source_key}|{upload}"), "STAGED")
        expect(ok("payload/attach", f"{source_key}|owner"), "ATTACHED")
        sha = hashlib.sha256(value.encode()).hexdigest()
        batch = "owned-first"
        copy = f"controller|{batch}|0|0|1|{source_key}|owner|{sha}|{len(value)}"
        copied = json.loads(ok("external-payload/copy", f"owned-copy|owner-a|{copy}|{uuid.uuid4()}"))
        binding, = copied["bindings"]
        target_key = binding["objectKey"]
        pin = "neton-migration:" + copied["receiptId"]
        expect(binding, {"slot": "body", "tenant": "migration-target", "objectKey": target_key,
                         "digest": sha, "sizeBytes": len(value)})
        assert target_key != source_key
        expect(source_exists(source_key), True)
        expect(target_exists(target_key), True)
        expect(call("external-payload/copy", f"owned-copy|owner-b|{copy}"), (409, b"REFUSED"))

        # Make collection due before signing: retention is part of the immutable owner manifest.
        target_sql("UPDATE nd_payload SET retain_until=now(),upload_until=now() WHERE object_key=:'key';", key=target_key)
        record = target_sql("""
            SELECT b.request_digest,extract(epoch FROM o.retain_until)::text,p.target_owner
            FROM nd_migration_batch_payload p
            JOIN nd_migration_batch b USING (resource_id,migration_id,batch_id)
            JOIN nd_payload o USING (tenant,object_key);
        """)
        request_digest, retention, owner = record.split("|")
        expect(owner, "owner-a")

        def expected_manifest(physical_key, target_owner):
            rows = [{"payload": {"binding": binding | {"objectKey": physical_key}, "owner": target_owner},
                     "batch": batch, "receipt": copied["receiptId"], "version": copied["manifestVersion"],
                     "inputDigest": request_digest, "retention": retention}]
            wire = "neton-owned-payload-manifest-v1:" + json.dumps(rows, separators=(",", ":"))
            return hashlib.sha256(wire.encode()).hexdigest()

        manifest = ok(endpoint("profile"), "owned|controller|" + placeholder)
        expect(manifest, expected_manifest(target_key, "owner-a"))
        assert manifest != expected_manifest(source_key, "owner-a")
        assert manifest != expected_manifest(target_key, "owner-b")
        expected_proof = {
            "first": "local",
            "second": {"manifestVersion": 1, "manifestDigest": manifest, "plan": {
                "migration": "plan", "planDigest": "a" * 64, "sourceResource": "origin", "sourceEpoch": 1,
                "targetResource": "target", "targetEpoch": 2, "sourceSnapshotDigest": "c" * 64,
                "targetIncarnation": "8ccaab66-2096-4d8b-9e70-e4116257b588",
            }},
        }
        target_sql("UPDATE nd_migration_control SET verified_version=1,verified_digest=:'digest';", digest=manifest)
        wire = "owned|controller|" + manifest

        def lookup(owner_name=None, original_batch=batch, slot="body"):
            route = f"plain:{slot}:-:{manifest}" if owner_name is None else f"owned:{slot}:{owner_name}:{manifest}"
            return call(endpoint("lookup"), f"{original_batch}|{route}|{uuid.uuid4()}")

        def probe(operation, owner_name, key=target_key):
            return call("external-payload/prepare", f"owned-target|{operation}|{key}|{owner_name}")

        def routed_detach(original_batch=batch, slot="body", digest=manifest, owner_name="owner-a", *, corrupt=False):
            operation = "route-corrupt" if corrupt else "route-detach"
            return probe(operation, owner_name, f"{original_batch}:{slot}:{digest}")

        def target_state():
            return target_sql("""
                SELECT state,upload_phase,migration_owner_pending,migration_bound_owner,
                    (SELECT string_agg(owner,',' ORDER BY owner) FROM nd_payload_ref WHERE object_key=o.object_key)
                FROM nd_payload o WHERE object_key=:'key';
            """, key=target_key)

        def witness():
            return target_sql("SELECT last_value,is_called FROM fixture_owned_install_attempt;")

        def pending():
            expect(target_state(), f"STAGED|SETTLED|t|owner-a|{pin}")
            expect(target_sql("SELECT phase FROM nd_migration_control;"), "FROZEN")
            expect(target_sql("SELECT count(*) FROM fixture_installed_payload_owner;"), "0")
            expect(target_sql("SELECT count(*) FROM nd_migration_activation;"), "0")

        target_sql("UPDATE nd_payload SET retain_until=retain_until+interval '1 second' WHERE object_key=:'key';",
                   key=target_key)
        expect(call("external-payload/copy", f"owned-copy|owner-a|{copy}"), (409, b"REFUSED"))
        target_sql("UPDATE nd_payload SET retain_until=retain_until-interval '1 second' WHERE object_key=:'key';",
                   key=target_key)
        expect(json.loads(ok("external-payload/copy", f"owned-copy|owner-a|{copy}")), copied)
        expect(lookup(), (503, b"UNKNOWN"))
        expect(lookup("owner-a"), (503, b"UNKNOWN"))
        for name in (pin, "owner-a", "owner-b"):
            expect(probe("read", name), (409, b"REFUSED"))
            expect(probe("attach", name), (409, b"REFUSED"))
        pending()
        expect(ok("payload/io-drain/start", "plan|45000"), "QUIESCENT")
        retirement = ok(endpoint("retire"), "origin-controller")
        expect(call(endpoint("generic"), wire), (409, b"REFUSED"))
        expect(call(endpoint("activate"), wire), (409, b"REFUSED"))
        expect(decisions, [False])
        expect(source_sql("SELECT retirement_id,tenant,drain_id FROM nd_payload_migration_quiescence;"),
               f"{retirement}|local|plan")
        expect(witness(), "1|f")
        pending()

        verify_store = rotate()
        expect(call(endpoint("activate-rollback"), wire), (409, b"REFUSED"))
        expect(decisions, [False, True])
        expect(witness(), "1|t")
        pending()
        expect(target_exists(target_key), True)
        expect(lookup("owner-a"), (503, b"UNKNOWN"))

        # Both faults run after the last pending-manifest check. The sequence is
        # nontransactional so a refused request alone cannot satisfy the regression.
        target_sql("""
            CREATE SEQUENCE fixture_publication_fault;
            CREATE FUNCTION fixture_drift_on_publish() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF nextval('fixture_publication_fault')=1 THEN
                    UPDATE nd_payload SET retain_until=retain_until+interval '1 second'
                    WHERE (tenant,object_key)=(NEW.tenant,NEW.object_key);
                ELSE
                    INSERT INTO nd_payload_ref(tenant,object_key,owner)
                    SELECT NEW.tenant,NEW.object_key,'neton-migration:'||b.receipt_id::text
                    FROM nd_migration_batch b JOIN nd_migration_batch_payload p USING(resource_id,migration_id,batch_id)
                    WHERE (p.tenant,p.object_key)=(NEW.tenant,NEW.object_key);
                END IF;
                IF NOT FOUND THEN RAISE EXCEPTION 'missing owner publication'; END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER fixture_drift_on_publish AFTER INSERT ON nd_payload_ref
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.owner='owner-a')
                EXECUTE FUNCTION fixture_drift_on_publish();
        """)
        expect(call(endpoint("activate-child"), wire), (409, b"UNFINISHED_CHILD"))
        expect(witness(), "2|t")
        expect(target_sql("SELECT is_called FROM fixture_publication_fault;"), "f")
        pending()
        for fault in (1, 2):
            expect(call(endpoint("activate"), wire), (409, b"REFUSED"))
            expect(target_sql("SELECT last_value,is_called FROM fixture_publication_fault;"), f"{fault}|t")
            expect(witness(), f"{fault + 2}|t")
            pending()
            expect(target_sql("""
                SELECT manifest_version,verified_version,verified_digest,cursor_pos FROM nd_migration_control;
            """), f"1|1|{manifest}|1")
            expect(target_sql("SELECT extract(epoch FROM retain_until)::text FROM nd_payload WHERE object_key=:'key';",
                              key=target_key), retention)
            expect(call("external-payload/collect-key", target_key), (409, b"REFUSED"))
            expect(target_exists(target_key), True)
        target_sql("DROP TRIGGER fixture_drift_on_publish ON nd_payload_ref; "
                   "DROP FUNCTION fixture_drift_on_publish(); DROP SEQUENCE fixture_publication_fault;")
        target_sql("""
            CREATE SEQUENCE fixture_receipt_fault;
            CREATE FUNCTION drift_on_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_payload SET retain_until=retain_until+interval '1 second'
                    WHERE migration_bound_owner='owner-a' AND NOT migration_owner_pending;
                IF FOUND THEN PERFORM nextval('fixture_receipt_fault'); END IF;
                RETURN NULL;
            END $$;
            CREATE TRIGGER drift_on_receipt AFTER INSERT ON nd_migration_activation
                FOR EACH ROW EXECUTE FUNCTION drift_on_receipt();
        """)
        expect(call(endpoint("activate"), wire), (409, b"REFUSED"))
        expect(target_sql("SELECT is_called FROM fixture_receipt_fault;"), "t")
        expect(witness(), "5|t")
        pending()
        expect(target_exists(target_key), True)
        target_sql("DROP TRIGGER drift_on_receipt ON nd_migration_activation;")
        kill(proc)
        proc, port = service()
        pending()
        expect(json.loads(ok("external-payload/copy", f"owned-copy|owner-a|{copy}")), copied)
        expect(ok(endpoint("profile"), wire), manifest)
        expect(decisions, [False] + [True] * 5)

        with unread_post(port, "/" + endpoint("activate"), wire, token):
            committed = wait_for(lambda: target_sql("SELECT receipt_id FROM nd_migration_activation;"),
                                 bool, "owned activation committed before HTTP response is discarded")
            expect(target_state(), "LIVE|SETTLED|f|owner-a|owner-a")
            expect(target_sql("SELECT owner,object_key FROM fixture_installed_payload_owner;"), f"owner-a|{target_key}")
            expect(witness(), "6|t")
            kill(proc)
        expect(decisions, [False] + [True] * 6)

        verify_original = verify_store
        verify_store = None
        for pin_digest in (None, "0" * 64):
            if pin_digest is not None:
                config["AUTHORITY_GROUP"] = pin_digest
            proc, port = service()
            expect(lookup("owner-a"), (503, b"UNKNOWN"))
            expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            expect(target_sql("SELECT count(*) FROM fixture_verified_get;"), "0")
            stop(proc)
        config["AUTHORITY_GROUP"] = profile
        proc, port = service()
        expect(call(endpoint("activate"), "owned|controller|" + placeholder), (409, b"REFUSED"))
        expect(ok(endpoint("activate"), wire), committed)
        expect(ok(endpoint("activate-rollback"), wire), committed)  # would fail if install ran again
        expect(witness(), "6|t")
        expect(decisions, [False] + [True] * 6)
        print("DC-47/DC-51 owner publication PASS: deferred retention and pin drift roll back; original plan recovers")
        receipt = json.loads(ok(endpoint("activation"), wire))
        expect(receipt["receiptId"], committed)
        expect(receipt["retirementId"], retirement)
        expect(receipt["manifestDigest"], manifest)
        expect(json.loads(ok("external-payload/copy", f"owned-copy|owner-a|{copy}")), copied)
        expect(call("external-payload/copy", f"owned-copy|owner-b|{copy}"), (409, b"REFUSED"))
        expect(source_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")

        expect(lookup("owner-a"), (200, value.encode()))
        expect(lookup("owner-b"), (403, b"FORBIDDEN"))
        expect(lookup(), (403, b"FORBIDDEN"))
        expect(lookup(original_batch="absent"), (404, b"NOT_FOUND"))
        expect(lookup(slot="absent"), (404, b"NOT_FOUND"))
        # A renamed slot must neither manufacture a new authorized key nor prove the original absent.
        def rename_slot(old, new):
            expect(target_sql("UPDATE nd_migration_batch_payload SET slot=:'new' WHERE batch_id=:'batch' "
                              "AND slot=:'old' RETURNING object_key;", old=old, new=new, batch=batch), target_key)

        rename_slot("body", "alias")
        try:
            expect(lookup("owner-a", slot="alias"), (503, b"UNKNOWN"))
            expect(lookup(), (503, b"UNKNOWN"))
            expect(call("external-payload/copy", f"owned-copy|owner-a|{copy}"), (409, b"REFUSED"))
        finally:
            rename_slot("alias", "body")
        # The request digest and the live owner reference still match a forged batch receipt.
        expect(target_sql("UPDATE nd_migration_batch SET receipt_id=gen_random_uuid() WHERE batch_id=:'batch' "
                          "RETURNING request_digest;", batch=batch), request_digest)
        try:
            expect(lookup("owner-a"), (503, b"UNKNOWN"))
            for suffix in ("", f"|{uuid.uuid4()}"):
                expect(call("external-payload/copy", f"owned-copy|owner-a|{copy}{suffix}"), (409, b"REFUSED"))
        finally:
            target_sql("UPDATE nd_migration_batch SET receipt_id=:'receipt' WHERE batch_id=:'batch';",
                       receipt=copied["receiptId"], batch=batch)
        # A matching request digest alone cannot authenticate a different persisted source.
        for column, original in (("owner_source_resource", "origin"), ("owner_source_tenant", "local")):
            expect(target_sql(f"UPDATE nd_migration_batch_payload SET {column}='other' WHERE batch_id=:'batch' "
                              "AND slot='body' RETURNING target_owner;", batch=batch), "owner-a")
            try:
                expect(call("external-payload/copy", f"owned-copy|owner-a|{copy}"), (409, b"REFUSED"))
                expect(call("external-payload/copy", f"owned-copy|owner-a|{copy}|{uuid.uuid4()}"), (409, b"REFUSED"))
                expect(lookup("owner-a"), (503, b"UNKNOWN"))
            finally:
                target_sql(f"UPDATE nd_migration_batch_payload SET {column}=:'original' WHERE batch_id=:'batch';",
                           original=original, batch=batch)
        expect(json.loads(ok("external-payload/copy", f"owned-copy|owner-a|{copy}")), copied)
        # A surviving ref cannot stand in for the catalog's immutable owner binding.
        target_sql("UPDATE nd_payload SET migration_bound_owner=NULL WHERE object_key=:'key';", key=target_key)
        try:
            expect(lookup("owner-a"), (503, b"UNKNOWN"))
        finally:
            target_sql("UPDATE nd_payload SET migration_bound_owner='owner-a' WHERE object_key=:'key';", key=target_key)
        expect(target_sql("SELECT count(*) FROM fixture_verified_get;"), "1")
        expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(probe("read", "owner-a"), (200, value.encode()))
        expect(probe("read", pin), (409, b"REFUSED"))
        expect(probe("attach", "owner-b"), (409, b"REFUSED"))
        expect(call("external-payload/collect-key", target_key), (409, b"REFUSED"))
        expect(probe("detach", "owner-b"), (409, b"REFUSED"))
        with ThreadPoolExecutor(1) as reader:
            with _hold_fixture_lock(target_sql, "SELECT pg_backend_pid() FROM payload_renew_gate FOR UPDATE;",
                                    "original slot replaced and restored after MinIO GET") as reached:
                replaced = reader.submit(lookup, "owner-a")
                reached(1)
                rename_slot("body", "alias")
                rename_slot("alias", "body")
            expect(replaced.result(timeout=8), (503, b"UNKNOWN"))
            expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            expect(target_sql("SELECT count(*) FROM fixture_verified_get;"), "2")
            expect(json.loads(ok("external-payload/copy", f"owned-copy|owner-a|{copy}")), copied)
            print("DC-29/DC-47 owner manifest PASS: renamed slot, substituted receipt and slot ABA after GET")
            with _hold_fixture_lock(target_sql, "SELECT pg_backend_pid() FROM payload_renew_gate FOR UPDATE;",
                                    "owner revoked and restored after MinIO GET") as reached:
                stale = reader.submit(lookup, "owner-a")
                reached(1)
                expect(probe("detach", "owner-a"), (200, b"DETACHED"))
                expect(call("external-payload/collect-key", target_key), (409, b"REFUSED"))
                # Restore both records atomically, with identical logical values but a new grant.
                target_sql("""
                    BEGIN;
                    INSERT INTO fixture_installed_payload_owner VALUES ('owner-a',:'key');
                    INSERT INTO nd_payload_ref(tenant,object_key,owner) VALUES ('migration-target',:'key','owner-a');
                    COMMIT;
                """, key=target_key)
                expect(target_state(), "LIVE|SETTLED|f|owner-a|owner-a")
            expect(stale.result(timeout=8), (503, b"UNKNOWN"))
            expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            # The sequence survives rollback. Only a committed detach may leave a business effect.
            target_sql("""
                CREATE TABLE fixture_routed_delete(seq bigserial PRIMARY KEY, owner text, object_key uuid);
                CREATE FUNCTION witness_routed_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_routed_delete(owner,object_key) VALUES (OLD.owner,OLD.object_key);
                    RETURN NULL;
                END $$;
                CREATE TRIGGER witness_routed_delete AFTER DELETE ON fixture_installed_payload_owner
                    FOR EACH ROW EXECUTE FUNCTION witness_routed_delete();
            """)
            owner_proof = """
                SELECT (SELECT to_jsonb(o) FROM fixture_installed_payload_owner o),
                       (SELECT to_jsonb(r) FROM nd_payload_ref r),
                       (SELECT to_jsonb(p) FROM nd_migration_batch_payload p),
                       (SELECT to_jsonb(b) FROM nd_migration_batch b),
                       (SELECT to_jsonb(c) FROM nd_migration_control c),
                       (SELECT to_jsonb(a) FROM nd_migration_activation a);
            """
            before_detach = target_sql(owner_proof)
            attempts = "SELECT last_value,is_called FROM fixture_routed_delete_seq_seq;"
            wrong_digest = ("0" if manifest[0] != "0" else "1") + manifest[1:]
            for invalid in (dict(original_batch="absent"), dict(slot="absent"),
                            dict(owner_name="owner-b"), dict(digest=wrong_digest)):
                expect(routed_detach(**invalid), (409, b"REFUSED"))
                expect(target_sql(owner_proof), before_detach)
            expect(target_sql(attempts), "1|f")
            source_sql("ALTER TABLE nd_migration_retirement RENAME TO fixture_unavailable_retirement;")
            try:
                expect(routed_detach(), (409, b"REFUSED"))
                expect(target_sql(attempts), "1|f")
                expect(target_sql(owner_proof), before_detach)
            finally:
                source_sql("ALTER TABLE fixture_unavailable_retirement RENAME TO nd_migration_retirement;")
            expect(routed_detach(corrupt=True), (409, b"REFUSED"))
            expect(target_sql(attempts), "1|t")
            target_sql("""
                CREATE SEQUENCE fixture_deferred_detach;
                CREATE FUNCTION invalidate_detach() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM nextval('fixture_deferred_detach');
                    UPDATE nd_migration_control SET verified_digest=repeat('a',64)
                        WHERE phase='ACTIVATED';
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER invalidate_detach AFTER DELETE ON nd_payload_ref
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION invalidate_detach();
            """)
            expect(routed_detach(), (409, b"REFUSED"))
            expect(target_sql("SELECT last_value,is_called FROM fixture_deferred_detach;"), "1|t")
            expect(target_sql(attempts), "2|t")
            target_sql("DROP TRIGGER invalidate_detach ON nd_payload_ref;")
            target_sql("""
                CREATE TABLE fixture_cleanup_slots AS
                WITH pending AS (
                    INSERT INTO nd_payload(tenant,upload_until,retain_until,state,digest)
                    SELECT 'migration-target',now(),now()+interval '1 hour','LIVE',repeat('a',64)
                    FROM generate_series(1,100) RETURNING object_key
                ) SELECT object_key FROM pending;
            """)
            pending = """SELECT count(*) FROM nd_payload p WHERE tenant='migration-target' AND NOT cleanup_final
                         AND NOT EXISTS (SELECT FROM nd_payload_ref r WHERE r.tenant=p.tenant AND r.object_key=p.object_key);"""
            expect(target_sql(pending), "100")
            expect(routed_detach(), (409, b"REFUSED"))
            expect(target_sql(attempts), "3|t")
            expect(target_sql(pending), "100")
            target_sql("""DELETE FROM nd_payload WHERE tenant='migration-target' AND object_key IN
                          (SELECT object_key FROM fixture_cleanup_slots LIMIT 1);""")
            expect(target_sql(pending), "99")
            expect(target_sql("SELECT count(*) FROM fixture_routed_delete;"), "0")
            expect(target_sql(owner_proof), before_detach)
            expect(target_state(), "LIVE|SETTLED|f|owner-a|owner-a")
            expect(target_sql("SELECT owner,object_key FROM fixture_installed_payload_owner;"), f"owner-a|{target_key}")
            expect(lookup("owner-a"), (200, value.encode()))
            expect(target_sql("SELECT count(*) FROM fixture_verified_get;"), "4")
            with _hold_fixture_lock(target_sql, "SELECT pg_backend_pid() FROM payload_renew_gate FOR UPDATE;",
                                    "owned payload verified GET") as reached:
                in_flight = reader.submit(lookup, "owner-a")
                reached(1)
                expect(routed_detach(), (200, b"DETACHED"))
                expect(call("external-payload/collect-key", target_key), (409, b"REFUSED"))
                expect(target_exists(target_key), True)
            expect(in_flight.result(timeout=8), (503, b"UNKNOWN"))
        expect(target_sql("SELECT count(*) FROM fixture_verified_get;"), "5")
        expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(routed_detach(), (409, b"REFUSED"))
        expect(target_sql(attempts), "4|t")
        expect(target_sql(pending), "100")
        target_sql("""DELETE FROM nd_payload WHERE tenant='migration-target' AND object_key IN
                      (SELECT object_key FROM fixture_cleanup_slots);""")
        expect(target_sql(pending), "1")
        print("DC-38/DC-51/DC-54 routed detach PASS: original owner, retirement, deferred rollback and final cleanup slot")
        expect(target_sql("SELECT owner,object_key FROM fixture_routed_delete;"), f"owner-a|{target_key}")
        expect(probe("detach", "owner-a"), (409, b"REFUSED"))
        expect(lookup("owner-a"), (503, b"UNKNOWN"))
        expect(target_sql("SELECT count(*) FROM fixture_installed_payload_owner;"), "0")
        expect(target_sql("SELECT count(*) FROM nd_payload_ref;"), "0")
        expect(ok("external-payload/collect-key", target_key), "COLLECTED")
        expect(target_exists(target_key), False)
        expect(verify_original(source_key), True)
        expect(target_sql("SELECT receipt_id FROM nd_migration_activation;"), committed)
        # A subsequent outbound drain closes even negative lookups. Neither restart nor
        # deadline expiry restores read authority, but the historical batch is recoverable.
        target_sql("""
            INSERT INTO nd_payload_io_drain(tenant,drain_id,timeout_ms,deadline)
            VALUES ('migration-target','onward',1000,clock_timestamp()-interval '1 second');
        """)
        kill(proc)
        proc, port = service()
        expect(lookup(slot="absent"), (503, b"UNKNOWN"))
        expect(lookup("owner-a"), (503, b"UNKNOWN"))
        expect(target_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(target_sql("SELECT count(*) FROM fixture_verified_get;"), "5")
        expect(json.loads(ok("external-payload/copy", f"owned-copy|owner-a|{copy}")), copied)
        expect(target_sql("SELECT count(*) FROM nd_payload_ref;"), "0")
        expect(target_exists(target_key), False)
        print("DC-29/DC-35/DC-41 owned lookup PASS: source scope, replaced grant and restart after drain")
        print("DC-51 owned payload handoff PASS: pending pin, verified manifest, atomic publication, restart and owner detach")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--with-saga", action="store_true")
    mode.add_argument("--owned-only", action="store_true")
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    if not args.owned_only:
        run(binary, with_saga=args.with_saga)
    run_owned(binary)

"""DC-41 joint payload guard: real Neton HTTP, independent PostgreSQL and MinIO."""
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
            serial_saga(binary, migrate=True, dependencies=(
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


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--with-saga", action="store_true")
    args = parser.parse_args()
    run(args.binary.resolve(strict=True), with_saga=args.with_saga)

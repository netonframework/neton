"""Run the native Inbox migration harness across two disposable PostgreSQL databases."""

import hashlib
import json
import os
import secrets
import subprocess
import sys
import tempfile
import uuid
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start


def atomic_verification(binary):
    from durable_outbox_copy import wait_for

    with ExitStack() as stack:
        source, src = stack.enter_context(database("receiver"))
        target, dst = stack.enter_context(database("receiver"))
        for sql in (src, dst):
            for number in (32, 33, 37, 47):
                migration, = (ROOT / "neton-durable/sql/postgresql").glob(f"V{number:03d}__*.sql")
                sql(migration.read_text())
            sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1),(2);")
        token = secrets.token_hex(32)
        expiry = int(src("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+3600;"))
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="original", invocationId="credit", requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
        envelope = json.dumps(dict(identity=identity, amount=7, expiresAt=expiry))
        # Let the business worker commit a real terminal, but never let the RESULT leave the source.
        with _hold_fixture_lock(src, "SELECT pg_backend_pid() FROM receipt_gate WHERE id=2 FOR UPDATE;",
                                "standby RESULT scanner") as blocked:
            with patch.dict(os.environ, DC03_RESULT_SCAN_GATE="2", DC03_ASYNC_RESULT_OPERATION=str(uuid.uuid4()),
                            DC03_ASYNC_RESULT_DEADLINE=str(expiry+600), DC03_ASYNC_RESULT_TOKEN=secrets.token_hex(32),
                            DC03_ASYNC_RESULT_URL="http://127.0.0.1:1/result"):
                worker, port = start(stack, binary, "receiver", source, token, async_inbox=True)
            blocked(1)
            code, accepted = request(port, "/async/accept", envelope, token)
            expect(code, 202)
            receipt = json.loads(accepted)["receiptId"]
            wait_for(lambda: src("SELECT receipt_id,state,attempts FROM nd_async_result_outbox;"),
                     lambda row: row == f"{receipt}|PENDING|0", "source terminal and original RESULT")
            original = request(port, "/async/result", envelope, token)
            expect(original[0], 200)
            worker.kill()
            worker.wait(timeout=5)

        def cutover(stage, reject=False):
            result = subprocess.run([binary, f"--{stage}-result-cutover"], timeout=30, capture_output=True, text=True,
                                    env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))
            if reject:
                assert result.returncode and "neton.durable.MigrationBatchConflict" in result.stderr, result.stderr
            else:
                result.check_returncode()

        dst("""
            CREATE SEQUENCE drift_seen;
            CREATE FUNCTION drift_page() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_ARGV[0]='age' THEN
                    UPDATE nd_async_inbox SET received_at=received_at+interval '1 microsecond';
                ELSIF TG_ARGV[0]='owner' THEN
                    UPDATE nd_async_inbox SET result=NULL,owner_token=gen_random_uuid(),owner_until=clock_timestamp();
                ELSE
                    UPDATE nd_async_result_outbox SET attempts=attempts+1;
                END IF;
                IF FOUND THEN PERFORM nextval('drift_seen'); END IF;
                RETURN NULL;
            END $$;
            CREATE FUNCTION drift_key() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_async_inbox SET message_id='substituted' WHERE message_id='original';
                IF FOUND THEN PERFORM nextval('drift_seen'); END IF;
                RETURN NULL;
            END $$;
        """)
        for fault in ("age", "attempts", "owner"):
            dst("""
                ALTER SEQUENCE drift_seen RESTART;
                CREATE CONSTRAINT TRIGGER drift_page AFTER UPDATE OF cursor_pos ON nd_migration_control
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION drift_page(:'fault');
            """, fault=fault)
            cutover("prepare", reject=True)
            expect(dst("SELECT last_value,is_called FROM drift_seen;"), "1|t")
            expect(dst("""SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch),
                          (SELECT count(*) FROM nd_async_inbox),(SELECT count(*) FROM nd_async_result_outbox)
                          FROM nd_migration_control;"""), "0|0|0|0|0")
            dst("DROP TRIGGER drift_page ON nd_migration_control;")
        print("DC-50 Inbox PASS: delayed receipt, age and ownership drift leave no committed batch")
        for stage, event, condition in (
                ("prepare", "verified_version", "NEW.verified_version IS NOT NULL"),
                ("activate", "phase", "NEW.phase='ACTIVATED'")):
            dst(f"""
                ALTER SEQUENCE drift_seen RESTART;
                CREATE CONSTRAINT TRIGGER drift_key AFTER UPDATE OF {event} ON nd_migration_control
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN ({condition}) EXECUTE FUNCTION drift_key();
            """)
            cutover(stage, reject=True)
            expect(dst("SELECT last_value,is_called FROM drift_seen;"), "1|t")
            expect(dst("SELECT message_id,receipt_id,result FROM nd_async_inbox;"), f"original|{receipt}|credited:7")
            expect(dst("SELECT receipt_id,state,attempts FROM nd_async_result_outbox;"), f"{receipt}|PENDING|0")
            expect(dst("SELECT phase,cursor_pos,manifest_version,verified_version,verified_digest IS NULL "
                       "FROM nd_migration_control;"), "FROZEN|1|1||t" if stage == "prepare" else "FROZEN|1|1|1|f")
            expect(dst("SELECT opened FROM nd_inbox_cutover;"), "f")
            expect(dst("SELECT count(*) FROM nd_migration_activation;"), "0")
            expect(src("SELECT count(*) FROM nd_migration_retirement;"), "0" if stage == "prepare" else "1")
            dst("DROP TRIGGER drift_key ON nd_migration_control;")
            cutover(stage)
        _, port = start(stack, binary, "receiver", target, token, async_inbox=True)
        for path in ("/async/result", "/async/accept"):
            expect(request(port, path, envelope, token), original)
        expect(src("SELECT balance,applies FROM ledger;"), "7|1")
        expect(dst("SELECT balance,applies FROM ledger;"), "0|0")
        expect(dst("SELECT count(*) FROM nd_migration_batch;"), "1")
        expect(dst("SELECT count(*) FROM nd_migration_activation;"), "1")
        print("DC-47/49/54 Inbox PASS: deferred key drift rolls back verification and opening; original receipt resumes")


def migrated_keys(binary):
    with ExitStack() as stack:
        src_uri, src = stack.enter_context(database("receiver"))
        dst_uri, dst = stack.enter_context(database("receiver"))
        for sql in (src, dst):
            for name in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql",
                         "V037__callback_inbox_trace.sql", "V044__async_inbox_result_binding.sql",
                         "V045__async_inbox_result_terminal_fence.sql", "V048__async_result_reservation_capacity.sql",
                         "V057__async_result_outstanding_pool.sql", "V059__async_result_pool_transfer.sql",
                         "V075__result_pool_checked_release.sql"):
                sql((ROOT / "neton-durable/sql/postgresql" / name).read_text())
            sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
        src("""
            INSERT INTO nd_async_result_pool VALUES ('outcomes',1);
            INSERT INTO nd_async_result_pool_member VALUES ('dc03','local','orders','ledger','outcomes');
        """)
        token = secrets.token_hex(32)
        scope = dict(namespace="dc03", tenant="local", source="orders", target="ledger")
        expiry = int(src("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        move = dict(poolId="outcomes", outstandingLimit=1, scopes=[scope], offerId=str(uuid.uuid4()),
                    migration="inbox-original-keys", sourceResource="result-pool-source", sourceEpoch=1,
                    targetResource="result-pool-target", targetEpoch=2,
                    targetIncarnation="8ccaab66-2096-4d8b-9e70-e4116257b588")
        with patch.dict(os.environ, DC03_RESULT_POOL_TARGET_DB=dst_uri):
            _, control = start(stack, binary, "control", src_uri, token)

        def call(op, data, expected=200):
            status, body = request(control, "/pool/" + op, json.dumps(data), token)
            expect(status, expected)
            return body

        def read(port, message, amount=7, action="result"):
            identity = dict(scope, protocolVersion=1, messageId=message, invocationId="original-invocation",
                            requestDigest=hashlib.sha256(f"credit:v1:{amount}".encode()).hexdigest())
            return request(port, "/async/" + action, json.dumps(dict(identity=identity, amount=amount, expiresAt=expiry)), token)

        # Both business workers and both RESULT scanners stay behind a separate SQL gate.
        gate = "SELECT pg_backend_pid() FROM receipt_gate WHERE id=1 FOR UPDATE;"
        ports = []
        operation = str(uuid.uuid4())
        for uri, sql in ((src_uri, src), (dst_uri, dst)):
            waiting = stack.enter_context(_hold_fixture_lock(sql, gate, "inbox migration readers"))
            with patch.dict(os.environ, DC03_RESULT_SCAN_GATE="1", DC03_ASYNC_RESULT_POOL="outcomes",
                            DC03_ASYNC_RESULT_URL="http://127.0.0.1:1/result", DC03_ASYNC_RESULT_TOKEN=secrets.token_hex(32),
                            DC03_ASYNC_RESULT_OPERATION=operation, DC03_ASYNC_RESULT_DEADLINE=str(expiry+600)):
                worker, port = start(stack, binary, "receiver", uri, token, async_inbox=True)
            waiting(2)
            ports.append(port)
            stack.callback(worker.kill)
        old, new = ports
        keys = ("z-original", "a-alias")
        replies = {key: read(old, key, action="accept") for key in keys}
        for status, _ in replies.values():
            expect(status, 202)
        ids = [json.loads(replies[key][1])["receiptId"] for key in keys]
        expect(len(set(ids)), 2)
        call("reserve", move)
        plan = json.loads(call("freeze", move))
        args = dict(plan=plan, version=int(call("copy", dict(plan=plan))))
        lookup = dict(args, scope=scope, receipt=ids[0])
        staged = [dict(args, scope=scope, identity=json.loads(replies[key][1])["identity"],
                       deadline=expiry, payload="credit:v1:7") for key in keys]
        # A new alias would fit even with the pool full. A failed post-commit lookup
        # must not conceal an enqueue that actually committed under invalid authority.
        probe = dict(staged[0], identity=dict(staged[0]["identity"], messageId="routed-probe"))
        dst("""
            CREATE TABLE fixture_enqueue_effect(message_id text);
            CREATE FUNCTION witness_enqueue() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_enqueue_effect VALUES (NEW.message_id);
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_enqueue BEFORE INSERT ON nd_async_inbox
                FOR EACH ROW EXECUTE FUNCTION witness_enqueue();
        """)

        def unchanged():
            expect(dst("SELECT count(*) FROM nd_async_inbox;"), "2")
            expect(dst("SELECT count(*) FROM fixture_enqueue_effect;"), "0")
            expect(dst("SELECT balance,applies FROM ledger;"), "0|0")

        def refused_enqueue(**changes):
            before = dst("SELECT receipt_id FROM nd_async_result_pool_charge ORDER BY receipt_id;")
            for data in (*staged, probe):
                expect(call("enqueue", dict(data, **changes), 503), b"BUSY")
            unchanged()
            expect(dst("SELECT receipt_id FROM nd_async_result_pool_charge ORDER BY receipt_id;"), before)

        def unavailable(port):
            for key in (*keys, "missing"):
                expect(read(port, key), (503, b"UNKNOWN"))
            expect(read(port, keys[1], amount=8), (503, b"UNKNOWN"))

        def available():
            for key in keys:
                expect(read(new, key), replies[key])
                expect(read(new, key, action="accept"), replies[key])
                expect(read(new, key, amount=8), (409, b"ID_CONFLICT"))
            expect(read(new, "missing"), (404, b"UNKNOWN"))
            expect(call("lookup", lookup), b"NOT_FOUND")
            for data, receipt in zip(staged, ids):
                expect(call("enqueue", data), receipt.encode())
            unchanged()
            expect(dst("SELECT receipt_id FROM nd_async_result_pool_charge;"), ids[0])

        unavailable(old)
        unavailable(new)
        refused_enqueue()
        # Snapshot JSON omits ownership. Even an expired token must not survive on standby.
        def owner(assignments):
            dst(f"""
                ALTER TABLE nd_async_inbox DISABLE TRIGGER nd_guard_result_pool_move_async;
                UPDATE nd_async_inbox SET {assignments} WHERE receipt_id=:'id';
                ALTER TABLE nd_async_inbox ENABLE TRIGGER nd_guard_result_pool_move_async;
            """, id=ids[0])

        owner("owner_token=gen_random_uuid(),owner_until=clock_timestamp()-interval '1 minute'")
        expect(call("retire", args, 409), b"REFUSED")
        expect(src("SELECT count(*) FROM nd_migration_retirement;"), "0")
        owner("owner_token=NULL,owner_until=NULL")
        call("retire", args)
        refused_enqueue()
        call("open", args)
        unavailable(old)
        refused_enqueue(group="0" * 64)
        available()

        def incomplete_pool():
            unavailable(new)
            expect(read(new, keys[1], action="accept"), (503, b"UNKNOWN"))
            expect(call("lookup", lookup), b"UNKNOWN")
            refused_enqueue()

        # Keep activation and the Inbox fence intact. A different tenant's roster
        # must not authorize this key, even when the number of members is unchanged.
        def roster(tenant):
            dst("""
                ALTER TABLE nd_result_pool_move_scope DISABLE TRIGGER nd_keep_result_pool_move_scope;
                UPDATE nd_result_pool_move_scope SET tenant=:'tenant';
                ALTER TABLE nd_result_pool_move_scope ENABLE TRIGGER nd_keep_result_pool_move_scope;
            """, tenant=tenant)

        roster("other")
        incomplete_pool()
        roster(scope["tenant"])
        available()

        def pooled_marker(enabled):
            dst("""
                ALTER TABLE nd_inbox_cutover DISABLE TRIGGER nd_inbox_keep_cutover;
                ALTER TABLE nd_inbox_cutover DISABLE TRIGGER nd_keep_result_pool_fence;
                UPDATE nd_inbox_cutover SET result_pool_managed=:'enabled'::boolean;
                ALTER TABLE nd_inbox_cutover ENABLE TRIGGER nd_keep_result_pool_fence;
                ALTER TABLE nd_inbox_cutover ENABLE TRIGGER nd_inbox_keep_cutover;
            """, enabled=enabled)

        pooled_marker("false")
        incomplete_pool()
        pooled_marker("true")
        available()

        # Same scope, counts and offer, but not the snapshot that was verified.
        def snapshot(digest):
            dst("""
                ALTER TABLE nd_result_pool_move DISABLE TRIGGER nd_keep_result_pool_move;
                UPDATE nd_result_pool_move SET snapshot=jsonb_set(snapshot,'{scopes,0,digest}',to_jsonb(:'digest'::text));
                ALTER TABLE nd_result_pool_move ENABLE TRIGGER nd_keep_result_pool_move;
            """, digest=digest)

        original = plan["snapshot"]["scopes"][0]["digest"]
        snapshot(("0" if original[0] != "0" else "1") + original[1:])
        incomplete_pool()
        snapshot(original)
        available()
        dst("UPDATE nd_migration_control SET cursor_pos=cursor_pos+1;")
        incomplete_pool()
        dst("UPDATE nd_migration_control SET cursor_pos=cursor_pos-1;")
        available()
        # Preserve final cursor, row count, signed snapshot and activation. A broken first page
        # cannot authorize a hit, miss, conflict or duplicate acceptance on the new writer.
        expect(dst("UPDATE nd_migration_batch SET cursor_before=-1 WHERE manifest_version=1 "
                   "AND cursor_before=0 RETURNING batch_id IS NOT NULL;"), "t")
        try:
            incomplete_pool()
            expect(dst("SELECT count(*) FROM nd_async_inbox;"), "2")
            expect(dst("SELECT receipt_id FROM nd_async_result_pool_charge;"), ids[0])
        finally:
            expect(dst("UPDATE nd_migration_batch SET cursor_before=0 WHERE manifest_version=1 "
                       "AND cursor_before=-1 RETURNING batch_id IS NOT NULL;"), "t")
        available()
        dst("UPDATE nd_migration_control SET verified_version=NULL,verified_digest=NULL;")
        unavailable(new)
        expect(call("lookup", lookup), b"UNKNOWN")
        refused_enqueue()
        dst("""UPDATE nd_migration_control c SET verified_version=c.manifest_version,verified_digest=p.source_snapshot_digest
               FROM nd_migration_cutover p WHERE c.resource_id=p.resource_id;""")
        available()
        dst("""
            CREATE TABLE saved_activation AS TABLE nd_migration_activation;
            ALTER TABLE nd_migration_activation DISABLE TRIGGER nd_migration_keep_activation;
            DELETE FROM nd_migration_activation;
            ALTER TABLE nd_migration_activation ENABLE TRIGGER nd_migration_keep_activation;
        """)
        unavailable(new)
        expect(call("lookup", lookup), b"UNKNOWN")
        refused_enqueue()
        dst("INSERT INTO nd_migration_activation SELECT * FROM saved_activation;")
        available()
        for sql in (src, dst):
            expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
            expect(sql("SELECT count(*) FROM nd_async_inbox;"), "2")
            expect(sql("SELECT receipt_id FROM nd_async_result_pool_charge;"), ids[0])
        print("DC-29/DC-35/DC-40/DC-47 PASS: original and alias retain distinct receipts; incomplete authority fails closed")


def verify_restored_control_proofs(binary, source, source_sql, target, target_sql, *, outbox=False):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        scripts = ROOT / "neton-durable/sql/postgresql/backup"
        family = "outbox" if outbox else "inbox"
        origin, destination = ("outbox-origin", "outbox-destination") if outbox else ("source-ASYNC", "target-ASYNC")
        suffix = "-outbox" if outbox else ""
        for uri, read_sql, resource, operations in (
            (source, source_sql, origin, ("retirement", "retire" + suffix)),
            (target, target_sql, destination, ("activation", "activate" + suffix)),
        ):
            body = read_sql("""
                SELECT json_build_object('plan',json_build_object(
                    'migration',c.migration_id,'planDigest',c.plan_digest,'sourceResource',p.source_resource,
                    'sourceEpoch',p.source_epoch,'targetResource',p.target_resource,'targetEpoch',p.target_epoch,
                    'targetIncarnation',p.target_incarnation,'sourceSnapshotDigest',p.source_snapshot_digest,
                    'outboxManaged',p.outbox_managed),
                    'token',c.controller_token,'digest',p.source_snapshot_digest,'version',c.manifest_version)
                FROM nd_migration_control c JOIN nd_migration_cutover p USING(resource_id,migration_id)
                WHERE c.resource_id=:'resource';
            """, resource=resource)
            table = "nd_migration_retirement" if resource == origin else "nd_migration_activation"
            binding = {"RESOURCE": resource}
            _, live = start(stack, binary, "migration", uri, token, cutover=binding)
            expected = read_sql(f"SELECT receipt_id::text FROM {table} WHERE resource_id=:'resource';", resource=resource)
            for operation in operations:
                code, receipt = request(live, f"/migration/cutover/{operation}", body, token)
                expect(code, 200)
                expect(json.loads(receipt)["receiptId"], expected)
            restored_uri, restored_sql = stack.enter_context(database("outbox_migration" if outbox else "receiver"))
            if outbox:
                # Provision an empty target of this resource, rather than overwriting a different writer.
                restored_sql("UPDATE nd_outbox_writer SET resource_id=:'resource',writable=false;", resource=resource)
            name = restored_sql("SELECT current_database();")
            archive, script = work / f"{resource}.dump", work / f"{resource}.sql"
            subprocess.run(["pg_dump", "--format=custom", "--file", archive, uri], check=True)
            subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                            "--file", script, archive], check=True)
            subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", restored_uri,
                            "-v", f"restored_database={name}", "-v", "restored_generation=11",
                            *(["-v", f"restored_resource={resource}"] if outbox else []),
                            "-f", scripts / f"prepare_{family}_restore.sql", "-f", script,
                            "-f", scripts / f"quarantine_restored_{family}.sql"], check=True)
            _, restored = start(stack, binary, "migration", restored_uri, token, cutover=binding)
            for operation in operations:
                expect(request(restored, f"/migration/cutover/{operation}", body, token), (409, b"CONFLICT"))
            expect(restored_sql(f"SELECT receipt_id::text FROM {table} WHERE resource_id=:'resource';", resource=resource),
                   expected)
            rejected = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", restored_uri,
                "-c", f"UPDATE {table} SET receipt_id=receipt_id"], capture_output=True, text=True)
            reason = "Restored Outbox writer is quarantined" if outbox else "Restored Inbox is quarantined"
            assert rejected.returncode and reason in rejected.stderr, rejected.stderr
        print(f"DC-21 {family} restore cutover proof PASS: historical receipts kept, restored read and replay rejected")


if __name__ == "__main__":
    binary = Path(sys.argv[1]).resolve(strict=True)
    atomic_verification(binary)
    migrated_keys(binary)
    with database("receiver") as (source, source_sql), database("receiver") as (target, target_sql):
        migration = (ROOT / "neton-durable/sql/postgresql/V032__async_result_outbox.sql").read_text()
        source_sql(migration)
        target_sql(migration)
        subprocess.run([binary, "--verify-inbox-migration"], check=True, timeout=45,
                       env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))
        verify_restored_control_proofs(binary, source, source_sql, target, target_sql)
    with database("migration") as (source, _), database("migration") as (target, _):
        subprocess.run([binary, "--verify-migration-group"], check=True, timeout=45,
                       env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))

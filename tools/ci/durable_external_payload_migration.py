"""DC-44/DC-51/DC-53 slices: real PostgreSQL and independent disposable MinIO stores."""

import argparse
import hashlib
import http.client
import json
import secrets
import signal
import subprocess
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event, Lock, Thread
from urllib.parse import urlsplit

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start, stop
from durable_outbox_copy import wait_for
from durable_payload import minio
from durable_payload_external_closure import Minio
from saga_forward_cutover import kill, unread_post


def archive_target(original, sql, archive, profile="inbox"):
    if profile == "inbox":
        migrations = ROOT / "neton-durable/sql/postgresql"
        sql((migrations / "V001__dc03_inbox.sql").read_text())
    subprocess.run(["pg_dump", "-h", "127.0.0.1", "--format=custom", "--file", archive, original], check=True)


def restore_quarantined_target(stack, archive, profile="inbox", *, empty=False):
    migrations = ROOT / "neton-durable/sql/postgresql"
    restored, restored_sql = stack.enter_context(database("empty_restore" if empty else "migration"))
    with TemporaryDirectory() as work:
        statements = Path(work) / "restore.sql"
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", statements, archive], check=True)
        command = ["psql", "-h", "127.0.0.1", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", restored]
        prepare = migrations / f"backup/prepare_{profile}_restore.sql"
        seal = migrations / f"backup/quarantine_restored_{profile}.sql"
        if profile == "payload":
            checks = (
                (["-f", statements, "-f", seal], "must be prepared"),
                (["-v", "restored_database=not_the_target", "-f", prepare, "-f", statements, "-f", seal],
                 "does not match reservation"),
            )
            for args, message in checks:
                rejected = subprocess.run(command + args, capture_output=True, text=True)
                assert rejected.returncode and message in rejected.stderr, rejected.stderr
                expect(restored_sql("SELECT to_regclass('public.fixture_external_closure') IS NULL;"), "t")
        result = subprocess.run(command + [
                        "-v", f"restored_database={restored_sql('SELECT current_database();')}",
                        "-v", "restored_generation=1", "-f", prepare, "-f", statements, "-f", seal],
                       capture_output=True, text=True)
        if result.returncode:
            raise AssertionError(f"Quarantined fixture restore failed: {result.stderr.strip()}")
    return restored, restored_sql


def object_relay(stack, endpoint, observe=None, after_response=None, inject_status=None):
    """Pause one signed request per verb; optionally intercept a committed response."""
    upstream = urlsplit(endpoint)
    armed = {}
    guard = Lock()

    class Relay(BaseHTTPRequestHandler):
        def forward(self):
            if self.headers.get("Transfer-Encoding") is not None:
                self.send_error(501, "Fixture expects fixed-length object requests")
                return
            body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            with guard:
                gate = armed.pop(self.command, None)
                if observe is not None:
                    observe(self.command, self.path)
            if inject_status is not None:
                status = inject_status(self.command, self.path)
                if status is not None:
                    self.send_error(status, "Injected object relay status")
                    return
            if gate is not None:
                arrived, release, paths = gate
                paths.append(self.path)
                arrived.set()
                if not release.wait(8):
                    self.send_error(504, "Object fault barrier did not release")
                    return
            # Host is signed by the storage client; preserve it even though the relay dials MinIO directly.
            with closing(http.client.HTTPConnection(upstream.hostname, upstream.port, timeout=5)) as conn:
                conn.request(self.command, self.path, body if body else None, dict(self.headers))
                reply = conn.getresponse()
                data = reply.read()
                if after_response is not None and after_response(self.command, self.path, reply):
                    return
                self.send_response_only(reply.status)
                for name, value in reply.getheaders():
                    if name.lower() not in {"connection", "transfer-encoding"}:
                        self.send_header(name, value)
                try:
                    self.end_headers()
                    if data:
                        self.wfile.write(data)
                except (BrokenPipeError, ConnectionResetError):
                    if gate is None:
                        raise

        do_PUT = do_POST = do_DELETE = do_HEAD = do_GET = forward

        def log_message(self, *args):
            pass

    relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
    Thread(target=relay.serve_forever, daemon=True).start()
    stack.callback(relay.shutdown)

    @contextmanager
    def hold(verb):
        arrived, release, paths = Event(), Event(), []
        with guard:
            if verb in armed:
                raise AssertionError(f"already holding {verb}")
            armed[verb] = (arrived, release, paths)

        def wait_for_request():
            if not arrived.wait(6):
                raise AssertionError(f"signed {verb} did not reach the MinIO relay")
            return urlsplit(paths[0]).path.rsplit("/", 1)[-1]

        try:
            yield wait_for_request
        finally:
            with guard:
                armed.pop(verb, None)
            release.set()

    return f"http://127.0.0.1:{relay.server_port}", hold


def run(binary):
    with ExitStack() as stack:
        source, source_exists, overwrite_source = minio(stack, fault_writer=True)
        target, target_exists, overwrite_target = minio(stack, fault_writer=True)
        target["ENDPOINT"], hold_object = object_relay(stack, target["ENDPOINT"])
        source_uri, source_sql = stack.enter_context(database("payload"))
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        config = source | {"TARGET_" + key: value for key, value in target.items()} | {"TARGET_DB": uri}
        auth = secrets.token_hex(32)
        proc, port = start(stack, binary, "payload", source_uri, auth, payload=config)

        def call(op, body=""):
            return request(port, "/external-payload/" + op, body, auth)

        def source_call(op, body):
            status, result = request(port, "/payload/" + op, body.encode(), auth)
            expect(status, 200)
            return result.decode()

        key, token = source_call("begin", "managed").split("|")
        text = "copy-\u03c0"
        content = text.encode()
        digest = hashlib.sha256(content).hexdigest()
        expect(source_call("managed-put", f"{key}|{token}|{text}"), "STORED")
        expect(source_call("stage", f"{key}|{token}"), "STAGED")
        expect(source_call("attach", f"{key}|owner"), "ATTACHED")

        def inputs(batch="first", controller="controller", version=0, owner="owner"):
            return f"{controller}|{batch}|{version}|{version}|{version + 1}|{key}|{owner}|{digest}|{len(content)}|{uuid.uuid4()}"

        def recover(**kwargs):
            return call("copy", inputs(**kwargs).rsplit("|", 1)[0])

        def checkpoint():
            return sql("""
                SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch_payload),
                       (SELECT count(*) FROM fixture_import),
                       (SELECT count(*) FROM nd_payload_ref WHERE tenant='migration-target')
                FROM nd_migration_control;
            """)

        expect(call("copy", inputs(owner="unknown")), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM nd_payload WHERE tenant='migration-target';"), "0")
        overwrite_source(key, b"!" * len(content))
        expect(call("copy", inputs()), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM nd_payload WHERE tenant='migration-target';"), "0")
        overwrite_source(key, content)
        status, raw = call("prepare", inputs())
        expect(status, 200)
        staged = json.loads(raw)["objectKey"]
        expect(checkpoint(), "0|0|0|0|0")
        expect(target_exists(staged), True)
        expect(source_exists(staged), False)
        expect(call("rollback", inputs()), (409, b"REFUSED"))
        expect(checkpoint(), "0|0|0|0|0")
        expect(sql("SELECT count(*) FROM nd_payload WHERE tenant='migration-target' AND state='STAGED';"), "2")

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_renew_gate") as waiting:
                bad = pool.submit(call, "copy", inputs())
                waiting(1)
                corrupt = sql("SELECT object_key FROM nd_payload WHERE tenant='migration-target' AND state='UPLOADING';")
                overwrite_target(corrupt, b"!" * len(content))
            expect(bad.result(), (409, b"REFUSED"))
        expect(checkpoint(), "0|0|0|0|0")

        with closing(http.client.HTTPConnection("127.0.0.1", port, timeout=10)) as lost:
            lost.request("POST", "/external-payload/copy", inputs(), {
                "Authorization": "Bearer " + auth, "Content-Type": "application/json",
            })
            deadline = time.monotonic() + 7
            while checkpoint() != "1|1|1|1|1":
                if time.monotonic() >= deadline:
                    raise AssertionError("batch did not commit before dropping its HTTP response")
                time.sleep(.02)
        stop(proc)
        overwrite_source(key, None)
        expect(source_exists(key), False)
        proc, port = start(stack, binary, "payload", source_uri, auth, payload=config)
        winner = sql("SELECT object_key FROM nd_migration_batch_payload;")
        before = sql("SELECT object_key,state,upload_phase FROM nd_payload ORDER BY object_key;")
        # Any object read by the copy path would wait on one of these barriers.
        with hold_table(source_sql, "payload_read_gate"), hold_table(sql, "payload_renew_gate"):
            status, raw = recover()
            expect(call("copy", inputs()), (200, raw))
            expect(call("copy", inputs(owner="different")), (409, b"REFUSED"))
            expect(call("copy", inputs(batch="wrong-cursor")), (409, b"REFUSED"))
        expect(status, 200)
        recovered = json.loads(raw)
        expect(recovered["receiptId"], sql("SELECT receipt_id FROM nd_migration_batch;"))
        expect(recovered["bindings"], [dict(slot="body", tenant="migration-target", objectKey=winner,
                                            digest=digest, sizeBytes=len(content))])
        expect(recover(owner="different"), (409, b"REFUSED"))
        expect(recover(controller="stale"), (409, b"REFUSED"))
        expect(recover(batch="not-committed", version=1), (200, b"null"))
        expect(sql("SELECT object_key,state,upload_phase FROM nd_payload ORDER BY object_key;"), before)
        expect(checkpoint(), "1|1|1|1|1")
        print("DC-53 PASS: restart recovers the original binding while the source object is missing, without staging a copy")
        overwrite_source(key, content)
        status, raw = call("copy", inputs())
        expect(status, 200)
        receipt = json.loads(raw)
        expect(receipt, recovered)
        expect(receipt["receiptId"], sql("SELECT receipt_id FROM nd_migration_batch;"))
        expect(receipt["bindings"], [dict(slot="body", tenant="migration-target", objectKey=winner,
                                          digest=digest, sizeBytes=len(content))])
        expect(checkpoint(), "1|1|1|1|1")

        with ThreadPoolExecutor(max_workers=2) as pool:
            # Retire only the earlier unreferenced attempt. Its old DELETE must not affect either winner.
            sql("""UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp()
                   WHERE object_key=:'key';""", key=staged)
            with hold_object("PUT") as held_put, hold_object("DELETE") as held_delete:
                stale = pool.submit(call, "copy", inputs("second", version=1))
                stale_key = held_put()
                expect(sql("SELECT upload_phase FROM nd_payload WHERE object_key=:'key';", key=stale_key), "IN_FLIGHT")
                expect(target_exists(stale_key), False)
                deleting = pool.submit(call, "collect")
                expect(held_delete(), staged)
                expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=staged), "RETIRING")
                expect(target_exists(staged), True)
                expect(call("takeover", "controller"), (409, b"REFUSED"))
                sql("UPDATE nd_migration_control SET controller_until=clock_timestamp();")
                status, raw = call("takeover", "controller")
                expect(status, 200)
                new_controller = raw.decode()
                expect(call("takeover", "controller"), (409, b"REFUSED"))
                expect(recover(), (409, b"REFUSED"))
                expect(sql("SELECT phase,plan_digest FROM nd_migration_control;"), "FROZEN|" + "a" * 64)
                status, raw = recover(controller=new_controller)
                expect(status, 200)
                expect(json.loads(raw), receipt)
                expect(recover(batch="second", version=1, controller=new_controller), (200, b"null"))
                status, raw = call("copy", inputs("second", new_controller, version=1))
                expect(status, 200)
                second_receipt = json.loads(raw)
                second_key = second_receipt["bindings"][0]["objectKey"]
                expect(len({winner, staged, stale_key, second_key}), 4)
                expect(checkpoint(), "2|2|2|2|2")
            expect(stale.result(), (409, b"REFUSED"))
            expect(deleting.result(), (200, b"1"))
        expect(target_exists(stale_key), True)
        expect(target_exists(staged), False)
        expect(target_exists(second_key), True)
        expect(sql("SELECT count(*) FROM nd_payload_ref WHERE object_key IN (:'stale',:'deleted');",
                   stale=stale_key, deleted=staged), "0")
        expect(checkpoint(), "2|2|2|2|2")

        stop(proc)
        proc, port = start(stack, binary, "payload", source_uri, auth, payload=config)
        before = sql("SELECT object_key,state,upload_phase FROM nd_payload ORDER BY object_key;")
        with hold_table(source_sql, "payload_read_gate"), hold_table(sql, "payload_renew_gate"):
            for batch, version, expected in (("first", 0, receipt), ("second", 1, second_receipt)):
                status, raw = recover(batch=batch, version=version, controller=new_controller)
                expect(status, 200)
                expect(json.loads(raw), expected)
        expect(sql("SELECT object_key,state,upload_phase FROM nd_payload ORDER BY object_key;"), before)
        expect(checkpoint(), "2|2|2|2|2")
        expect(sql("SELECT source_id,value FROM fixture_import ORDER BY source_id;"), f"1|{winner}\n2|{second_key}")
        expect(recover(batch="second", version=1), (409, b"REFUSED"))
        orphans = sql("""UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp()
                         WHERE tenant='migration-target' AND state<>'LIVE' AND NOT cleanup_final
                         RETURNING object_key;""").splitlines()
        expect(len(orphans), 3)
        expect(call("collect"), (200, b"3"))
        for orphan in orphans:
            expect(target_exists(orphan), False)
        expect(source_exists(key), True)
        expect(target_exists(key), False)
        for live in sql("SELECT object_key FROM nd_migration_batch_payload;").splitlines():
            expect(target_exists(live), True)
        print("DC-44 subset PASS: expired controller fenced while old MinIO PUT/DELETE held; original batch receipts survive takeover and restart")

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_object("PUT") as held_put:
                inflight = pool.submit(call, "copy", inputs("third", new_controller, version=2))
                crashed_key = held_put()
                expect(target_exists(crashed_key), False)
                proc.kill()
                proc.wait(timeout=5)
                try:
                    inflight.result(timeout=5)
                except (ConnectionResetError, http.client.RemoteDisconnected):
                    pass
                else:
                    raise AssertionError("the killed controller returned an HTTP response")
                expect(checkpoint(), "2|2|2|2|2")

        _, port = start(stack, binary, "payload", source_uri, auth, payload=config)
        # The relay still delivered the admitted PUT after the process died. Its
        # object is not evidence that the batch ever committed or may be opened.
        deadline = time.monotonic() + 5
        while not target_exists(crashed_key):
            if time.monotonic() >= deadline:
                raise AssertionError("held PUT did not reach MinIO after controller crash")
            time.sleep(.02)
        expect(call("takeover", new_controller), (409, b"REFUSED"))
        sql("UPDATE nd_migration_control SET controller_until=clock_timestamp();")
        status, raw = call("takeover", new_controller)
        expect(status, 200)
        successor = raw.decode()
        expect(sql("SELECT phase,plan_digest FROM nd_migration_control;"), "FROZEN|" + "a" * 64)
        expect(recover(batch="third", version=2, controller=successor), (200, b"null"))
        expect(call("copy", inputs("third", new_controller, version=2)), (409, b"REFUSED"))
        status, raw = call("copy", inputs("third", successor, version=2))
        expect(status, 200)
        third_key = json.loads(raw)["bindings"][0]["objectKey"]
        assert third_key != crashed_key
        expect(recover(batch="third", version=2, controller=successor), (200, raw))
        expect(checkpoint(), "3|3|3|3|3")
        expect(sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=crashed_key), "0")
        expect(target_exists(third_key), True)
        print("DC-44 PASS: controller killed before PUT returned; late object remains unbound; original batch commits only under successor")

        archive_dir = Path(stack.enter_context(TemporaryDirectory()))
        archive = archive_dir / "committed.dump"
        archive_target(uri, sql, archive)
        restored, restored_sql = restore_quarantined_target(stack, archive)
        expect(restored_sql("SELECT generation FROM nd_inbox_restore_quarantine;"), "1")
        expect(restored_sql("SELECT count(*) FROM nd_migration_batch;"), "3")
        _, restored_port = start(stack, binary, "payload", source_uri, auth, payload=dict(config, TARGET_DB=restored))
        replay = inputs("third", successor, version=2)
        catalog = "SELECT object_key,state,upload_phase FROM nd_payload ORDER BY object_key;"
        before = restored_sql(catalog)
        with hold_table(source_sql, "payload_read_gate"), hold_table(restored_sql, "payload_renew_gate"):
            for body in (replay, replay.rsplit("|", 1)[0]):
                expect(request(restored_port, "/external-payload/copy", body, auth), (409, b"REFUSED"))
            expect(recover(batch="third", version=2, controller=successor), (200, raw))
        expect(restored_sql(catalog), before)
        expect(checkpoint(), "3|3|3|3|3")
        print("DC-21/DC-53 PASS: a sealed PostgreSQL backup cannot return an authoritative migration receipt or start a copy")

        capacity_target, capacity_sql = stack.enter_context(database("migration"))
        capacity_sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        capacity_sql("""
            INSERT INTO nd_payload(tenant,upload_until,retain_until,upload_phase)
            SELECT 'migration-target',now()+interval '1 hour',now()+interval '1 hour','UNCLAIMED'
            FROM generate_series(1,100);
        """)
        _, capacity_port = start(stack, binary, "payload", source_uri, auth, payload=dict(config, TARGET_DB=capacity_target))
        original = inputs()
        paused = (503, b"PAYLOAD_UPLOAD_PAUSED")

        def capacity_call(op, body=""):
            return request(capacity_port, "/external-payload/" + op, body, auth)

        with hold_table(source_sql, "payload_read_gate"):
            expect(capacity_call("copy", original), paused)
        expect(source_sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        freed = capacity_sql("""
            UPDATE nd_payload SET upload_until=now(),retain_until=now()
            WHERE object_key=(SELECT object_key FROM nd_payload ORDER BY object_key LIMIT 1) RETURNING object_key;
        """)
        expect(capacity_call("collect"), (200, b"1"))
        expect(target_exists(freed), False)

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(source_sql, "payload_read_gate") as reading:
                pending = pool.submit(capacity_call, "copy", original)
                reading(1)
                expect(capacity_sql("SELECT count(*) FROM nd_payload WHERE upload_phase='UNCLAIMED' AND NOT cleanup_final;"), "100")
                expect(capacity_call("copy", inputs(batch="competing")), paused)
                expect(capacity_sql("SELECT count(*) FROM nd_migration_batch;"), "0")
            status, raw = pending.result()
        expect(status, 200)
        expect(capacity_call("copy", original), (200, raw))
        winning = json.loads(raw)["bindings"][0]["objectKey"]
        expect(target_exists(winning), True)
        expect(capacity_sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=winning), "1")
        expect(capacity_sql("SELECT count(*) FROM nd_migration_batch;"), "1")
        expect(capacity_sql("SELECT count(*) FROM nd_payload WHERE upload_phase='UNCLAIMED' AND NOT cleanup_final;"), "99")
        print("DC-18/DC-51 PASS: a durable target slot precedes source I/O; capacity recovery uses the original batch")

        capacity_sql("""
            CREATE FUNCTION fixture_hold_payload_binding() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM id FROM payload_prepare_gate WHERE id=1 FOR UPDATE; RETURN NEW; END $$;
            CREATE TRIGGER fixture_hold_payload_binding AFTER INSERT ON nd_migration_batch
                FOR EACH ROW EXECUTE FUNCTION fixture_hold_payload_binding();
        """)
        stale_archive = archive_dir / "before-binding.dump"
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(capacity_sql, "payload_prepare_gate") as binding:
                pending = pool.submit(capacity_call, "copy", inputs("later", version=1))
                binding(1)
                candidate = capacity_sql("SELECT object_key FROM nd_payload WHERE state='STAGED';")
                expect(target_exists(candidate), True)
                archive_target(capacity_target, capacity_sql, stale_archive)
            status, raw = pending.result()
        expect(status, 200)
        expect(json.loads(raw)["bindings"][0]["objectKey"], candidate)
        expect(capacity_sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=candidate), "LIVE")

        stale_db, stale_sql = restore_quarantined_target(stack, stale_archive)
        stale_sql("UPDATE nd_payload SET upload_until=now(),retain_until=now(),next_cleanup_at=now() WHERE object_key=:'key';",
                  key=candidate)
        expect(stale_sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=candidate), "STAGED")
        _, stale_port = start(stack, binary, "payload", source_uri, auth, payload=dict(config, TARGET_DB=stale_db))
        expect(request(stale_port, "/external-payload/collect", "", auth), (200, b"0"))
        expect(request(stale_port, "/external-payload/collect-key", candidate, auth), (409, b"REFUSED"))
        expect(stale_sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=candidate), "STAGED")
        expect(target_exists(candidate), True)
        expect(capacity_sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=candidate), "1")
        expect(capacity_call("copy", inputs("later", version=1)), (200, raw))
        print("DC-21/DC-33/DC-51 PASS: a sealed pre-binding backup cannot delete the object now referenced by the original target")


def run_external_evidence(binary):
    with ExitStack() as stack:
        workspace = Path(stack.enter_context(TemporaryDirectory()))
        source_dir, target_dir = workspace / "source", workspace / "target"
        source_dir.mkdir()
        target_dir.mkdir()
        source_store, target_store = Minio(stack, source_dir), Minio(stack, target_dir)
        source, origin = stack.enter_context(database("migration"))
        target, destination = stack.enter_context(database("migration"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for sql in (origin, destination):
            sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
            for name in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                         "V041__payload_multipart_part_receipts.sql", "V042__payload_direct_owner.sql"):
                sql((migrations / name).read_text())
        origin("CREATE TABLE fixture_external_closure(tenant text, object_key uuid, token uuid);")
        target_requests = []
        endpoint, _ = object_relay(stack, f"http://127.0.0.1:{target_store.port}",
                                   observe=lambda method, path: target_requests.append((method, path)))
        auth = secrets.token_hex(32)

        def boot():
            access, secret = source_store.credentials
            target_access, target_secret = target_store.credentials
            return start(stack, binary, "payload", source, auth, payload=dict(
                ENDPOINT=f"http://127.0.0.1:{source_store.port}", BUCKET="neton-payload-proof",
                ACCESS=access, SECRET=secret, DIRECT="1", DIRECT_TENANT="local", MULTIPART="1",
                TARGET_ENDPOINT=endpoint, TARGET_BUCKET="neton-payload-proof", TARGET_ACCESS=target_access,
                TARGET_SECRET=target_secret, TARGET_DB=target))

        process, port = boot()

        def call(route, body=""):
            return request(port, "/" + route, body, auth)

        def ok(route, body=""):
            status, raw = call(route, body)
            expect(status, 200)
            return raw.decode()

        def horizon(key, extend=False):
            if extend:
                # Use a fractional millisecond and a deadline longer than the
                # old 60-second target reservation to exercise ceiling and retention.
                origin("""
                    UPDATE nd_payload SET retain_until=date_trunc('milliseconds',clock_timestamp())
                        + interval '5 minutes' + interval '701 microseconds' WHERE object_key=:'key';
                """, key=key)
            return int(origin("SELECT ceil(extract(epoch FROM retain_until)*1000)::bigint "
                              "FROM nd_payload WHERE object_key=:'key';", key=key))

        def copy(batch, version, key, content, *, owner="owner", evidence=None, recover=False):
            fields = ["controller", batch, str(version), str(version), str(version + 1), key,
                      owner, hashlib.sha256(content).hexdigest(), str(len(content))]
            if not recover:
                fields.append(str(uuid.uuid4()))
            if evidence is not None:
                profile, retain, store = evidence
                fields.extend((profile, str(retain), store or ""))
            return call("external-payload/copy", "|".join(fields))

        def denied(*args, **kwargs):
            before = len(target_requests)
            expect(copy(*args, **kwargs), (409, b"REFUSED"))
            expect(len(target_requests), before)

        direct = ok("payload/direct-begin")
        direct_key, direct_token = direct.split("|")
        direct_body = source_store.body.read_bytes()
        expect(ok("payload/direct-claim", direct), "CLAIMED")
        source_store.aws("put-object", "--key", direct_key, "--body", str(source_store.body),
                         "--if-none-match", "*", check=True)
        denied("direct", 0, direct_key, direct_body, evidence=("OWNER_DIRECT", horizon(direct_key), None))
        expect(call("payload/direct-close", direct), (409, b"REFUSED"))
        stop(process)
        expect(source_store.call("rotate"), "rotated")
        rejected = source_store.aws("put-object", "--key", direct_key, "--body", str(source_store.body),
                                    "--if-none-match", "*", creds=source_store.old)
        assert rejected.returncode and "InvalidAccessKeyId" in rejected.stderr, rejected.stderr
        source_store.aws("head-object", "--key", direct_key, check=True)
        origin("INSERT INTO fixture_external_closure VALUES ('local',:'key',:'token');",
               key=direct_key, token=direct_token)
        process, port = boot()
        expect(ok("payload/direct-close", direct), "CLOSED")
        expect(ok("payload/direct-stage", direct), "STAGED")
        denied("direct", 0, direct_key, direct_body, evidence=("OWNER_DIRECT", horizon(direct_key), None))
        expect(ok("payload/direct-attach", direct), "ATTACHED")
        direct_evidence = ("OWNER_DIRECT", horizon(direct_key, extend=True), None)

        multipart = ok("payload/multipart-begin")
        multipart_key, multipart_token = multipart.split("|")
        part = "brokered-copy"
        multipart_body = part.encode()
        upload_id, store = origin("""
            SELECT multipart_id,multipart_store FROM nd_payload WHERE object_key=:'key';
        """, key=multipart_key).split("|")
        etag = ok("payload/multipart-part", f"{multipart}|{part}")
        expect(ok("payload/multipart-complete", f"{multipart}|{etag}"), "COMPLETED")
        # Closing the storage upload does not by itself establish bytes or an owner reference.
        denied("multipart", 0, multipart_key, multipart_body,
               evidence=("BROKER_MULTIPART", horizon(multipart_key), store))
        expect(ok("external-payload/prepare",
                  f"multipart-source-attach|{multipart}|{hashlib.sha256(multipart_body).hexdigest()}"), "ATTACHED")
        multipart_evidence = ("BROKER_MULTIPART", horizon(multipart_key, extend=True), store)
        expect(origin("SELECT multipart_step,multipart_owner FROM nd_payload WHERE object_key=:'key';",
                      key=multipart_key), "VERIFIED|owner")
        expect(origin("SELECT direct_owner FROM nd_payload WHERE object_key=:'key';", key=direct_key), "owner")
        gone = source_store.aws("list-parts", "--key", multipart_key, "--upload-id", upload_id)
        assert gone.returncode and "NoSuchUpload" in gone.stderr, gone.stderr

        cases = (("direct", 0, direct_key, direct_token, direct_body, direct_evidence),
                 ("multipart", 1, multipart_key, multipart_token, multipart_body, multipart_evidence))

        def wrong_evidence(evidence):
            profile, retain, store = evidence
            return (profile, retain - 1, store), (profile, retain + 1, store)

        receipts = {}
        for kind, version, key, source_token, content, evidence in cases:
            expect(origin("SELECT state,upload_phase FROM nd_payload WHERE object_key=:'key';", key=key),
                   "LIVE|EXTERNAL_CLOSED")
            expect(origin("SELECT owner FROM nd_payload_ref WHERE object_key=:'key';", key=key), "owner")
            denied(kind, version, key, content, evidence=None)
            denied(kind, version, key, content, owner="wrong", evidence=evidence)
            for wrong in wrong_evidence(evidence):
                denied(kind, version, key, content, evidence=wrong)
            alt_profile = multipart_evidence[0] if kind == "direct" else direct_evidence[0]
            denied(kind, version, key, content,
                   evidence=(alt_profile, evidence[1], store if kind == "direct" else None))
            if kind == "multipart":
                denied(kind, version, key, content, evidence=(evidence[0], evidence[1], "wrong-store"))
            expect(destination("SELECT cursor_pos,manifest_version FROM nd_migration_control;"), f"{version}|{version}")
            before_puts = sum(method == "PUT" for method, _ in target_requests)
            status, raw = copy(kind, version, key, content, evidence=evidence)
            expect(status, 200)
            expect(sum(method == "PUT" for method, _ in target_requests), before_puts + 1)
            result = json.loads(raw)
            binding, = result["bindings"]
            copied = binding["objectKey"]
            assert copied != key, binding
            expect((binding["digest"], binding["sizeBytes"]), (hashlib.sha256(content).hexdigest(), len(content)))
            target_store.aws("get-object", "--key", copied, str(target_dir / kind), check=True)
            expect((target_dir / kind).read_bytes(), content)
            expect(source_store.call("exists", key), "present")
            expect(source_store.call("exists", copied), "missing")
            expect(target_store.call("exists", key), "missing")
            expect(destination("""
                SELECT state,upload_phase,retain_until>=to_timestamp(CAST(:'horizon' AS numeric)/1000),
                  upload_token::text<>:'token',direct_owner IS NULL,multipart_owner IS NULL,
                  multipart_id IS NULL,multipart_store IS NULL
                FROM nd_payload WHERE object_key=:'key';
            """, horizon=evidence[1], token=source_token, key=copied), "LIVE|SETTLED|t|t|t|t|t|t")
            expect(destination("SELECT owner FROM nd_payload_ref WHERE object_key=:'key';", key=copied),
                   "neton-migration:" + result["receiptId"])
            receipts[kind] = raw

        stop(process)
        _, port = boot()
        with hold_table(origin, "payload_read_gate"), hold_table(destination, "payload_renew_gate"):
            before = len(target_requests)
            for kind, version, key, _, content, evidence in cases:
                expect(copy(kind, version, key, content, evidence=evidence, recover=True), (200, receipts[kind]))
                expect(copy(kind, version, key, content, evidence=evidence), (200, receipts[kind]))
                denied(kind, version, key, content, owner="wrong", evidence=evidence)
                denied(kind, version, key, content)
                for wrong in wrong_evidence(evidence):
                    denied(kind, version, key, content, evidence=wrong, recover=True)
                if kind == "multipart":
                    denied(kind, version, key, content, evidence=(evidence[0], evidence[1], "wrong-store"))
            expect(len(target_requests), before)
        expect(destination("SELECT cursor_pos,manifest_version,phase FROM nd_migration_control;"), "2|2|FROZEN")
        expect(destination("SELECT count(*) FROM nd_migration_batch_payload;"), "2")
        expect(destination("SELECT count(*) FROM nd_payload WHERE tenant='migration-target';"), "2")
        expect(destination("SELECT count(*) FROM nd_migration_activation;"), "0")
        print("DC-51 external source evidence PASS: direct and multipart copied once; original proof and retention pinned")


def run_upload_restore(binary):
    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        store = Minio(stack, work)
        original, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                          "V041__payload_multipart_part_receipts.sql", "V042__payload_direct_owner.sql"):
            sql((migrations / migration).read_text())
        sql("CREATE TABLE fixture_external_closure(tenant text, object_key uuid, token uuid);")
        access, secret = store.credentials
        config = dict(ENDPOINT=f"http://127.0.0.1:{store.port}", BUCKET="neton-payload-proof",
                      ACCESS=access, SECRET=secret, MULTIPART="1", DIRECT="1", DIRECT_TENANT="local")
        auth = secrets.token_hex(32)
        _, live = start(stack, binary, "payload", original, auth, payload=config)

        def call(port, op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        def ok(port, op, body=""):
            status, result = call(port, op, body)
            expect(status, 200)
            return result.decode()

        part = ok(live, "multipart-begin")
        key = part.split("|")[0]
        etag = ok(live, "multipart-part", f"{part}|original")
        upload_id = sql("SELECT multipart_id FROM nd_payload WHERE object_key=:'key';", key=key)
        direct = ok(live, "direct-begin")
        managed = ok(live, "begin", "managed")
        readable = ok(live, "begin", "managed")
        read_key, _ = readable.split("|")
        expect(ok(live, "managed-put", f"{readable}|original-read"), "STORED")
        expect(ok(live, "stage", readable), "STAGED")
        expect(ok(live, "attach", f"{read_key}|owner"), "ATTACHED")
        prepared = f"{read_key}|owner|{uuid.uuid4()}"
        expect(ok(live, "prepare-read", prepared), "PREPARED")
        sql("""
            UPDATE nd_payload_reader SET expires_at=clock_timestamp()+interval '1 minute',
                hard_until=clock_timestamp()+interval '2 minutes' WHERE object_key=:'key';
        """, key=read_key)
        original_deadlines = sql("SELECT upload_until,retain_until FROM nd_payload WHERE object_key=:'key';", key=key)
        upload_until, retain_until = original_deadlines.split("|")
        sql("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=key)
        archive = work / "upload.dump"
        archive_target(original, sql, archive, profile="payload")
        sql("""
            UPDATE nd_payload SET upload_until=:'upload_until',retain_until=:'retain_until' WHERE object_key=:'key';
        """, key=key, upload_until=upload_until, retain_until=retain_until)
        expect(ok(live, "detach", f"{read_key}|owner"), "DETACHED")
        restored, restored_sql = restore_quarantined_target(stack, archive, profile="payload")
        expect(restored_sql("""
            SELECT to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
              AND to_regclass('public.nd_dc03_inbox') IS NULL
              AND to_regclass('public.nd_inbox_restore_quarantine') IS NULL
              AND to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NULL;
        """), "t")
        restored_process, clone = start(stack, binary, "payload", restored, auth, payload=config)
        paused, refused = (503, b"PAYLOAD_UPLOAD_PAUSED"), (409, b"REFUSED")

        for op, body in (("multipart-begin", ""), ("direct-begin", ""), ("begin", "managed")):
            expect(call(clone, op, body), paused)
        for op, body in (("multipart-part", f"{part}|replacement"), ("multipart-complete", f"{part}|{etag}"),
                         ("multipart-abort", part), ("direct-claim", direct), ("managed-put", f"{managed}|replacement")):
            expect(call(clone, op, body), refused)

        for statement in ("DELETE FROM nd_payload_restore_quarantine;", "TRUNCATE nd_payload_restore_quarantine;",
                          "UPDATE nd_payload_reader SET expires_at=clock_timestamp();",
                          "DELETE FROM nd_payload_ref;", "TRUNCATE nd_payload_reader;"):
            attempt = subprocess.run(
                ["psql", "-h", "127.0.0.1", "-Xq", "-v", "ON_ERROR_STOP=1", "-d", restored,
                 "-c", "SET session_replication_role=replica;", "-c", statement],
                capture_output=True, text=True)
            assert attempt.returncode and "Restored payload catalog is quarantined" in attempt.stderr, attempt.stderr
        read_state = "SELECT token,version,available FROM nd_payload_reader WHERE object_key=:'key';"
        original_reader = restored_sql(read_state, key=read_key)
        expect(original_reader.split("|")[-1], "t")
        expect(restored_sql("SELECT owner FROM nd_payload_ref WHERE object_key=:'key';", key=read_key), "owner")
        fresh = f"{read_key}|owner|{uuid.uuid4()}"
        with hold_table(restored_sql, "payload_read_gate"), hold_table(restored_sql, "payload_renew_gate"):
            for op, body in (("read", fresh), ("renew-read", fresh), ("prepare-read", fresh),
                             ("read-prepared", prepared), ("attach", f"{read_key}|owner"),
                             ("detach", f"{read_key}|owner")):
                expect(call(clone, op, body), refused)
        expect(restored_sql(read_state, key=read_key), original_reader)
        expect(restored_sql("SELECT count(*) FROM fixture_verified_get;"), "0")
        expect(restored_sql("SELECT owner FROM nd_payload_ref WHERE object_key=:'key';", key=read_key), "owner")
        expect(call(live, "read", fresh), refused)
        expect(ok(live, "attach", f"{read_key}|owner"), "ATTACHED")
        expect(ok(live, "read", fresh), "original-read")
        print("DC-21/DC-35/DC-43 PASS: restored references cannot authorize reads or reference changes")

        stop(restored_process)
        _, clone = start(stack, binary, "payload", restored, auth, payload=config)
        expect(call(clone, "multipart-abort-expired"), (200, b"0"))
        expect(restored_sql("SELECT multipart_step FROM nd_payload WHERE object_key=:'key';", key=key), "OPEN")
        uploads = json.loads(store.aws("list-multipart-uploads", check=True).stdout or "{}")
        expect([(item["Key"], item["UploadId"]) for item in uploads.get("Uploads", [])], [(key, upload_id)])
        parts = json.loads(store.aws("list-parts", "--key", key, "--upload-id", upload_id, check=True).stdout)
        expect([(item["PartNumber"], item["ETag"]) for item in parts["Parts"]], [(1, etag)])
        expect(store.call("exists", key), "missing")
        expect(store.call("exists", managed.split("|")[0]), "missing")
        expect(ok(live, "direct-claim", direct), "CLAIMED")
        expect(ok(live, "managed-put", f"{managed}|original"), "STORED")
        expect(ok(live, "multipart-complete", f"{part}|{etag}"), "COMPLETED")
        output = work / "completed"
        store.aws("get-object", "--key", key, str(output), check=True)
        expect(output.read_bytes(), b"original")
        print("DC-21/DC-38 standalone restore PASS: restored handles cannot mutate MinIO; the original broker can still finish")


def run_direct_http_closure(binary):
    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        store = Minio(stack, work)
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                          "V041__payload_multipart_part_receipts.sql", "V042__payload_direct_owner.sql"):
            sql((migrations / migration).read_text())
        sql("CREATE TABLE fixture_external_closure(tenant text, object_key uuid, token uuid);")
        tenant = "payload-external-proof"
        auth = secrets.token_hex(32)

        def boot(auto=False, database_uri=uri):
            access, secret = store.credentials
            config = dict(ENDPOINT=f"http://127.0.0.1:{store.port}", BUCKET="neton-payload-proof",
                          ACCESS=access, SECRET=secret, DIRECT="1", DIRECT_TENANT=tenant, AUTO=str(int(auto)))
            return start(stack, binary, "payload", database_uri, auth, payload=config)

        def call(op, body="", credential=auth):
            return request(port, f"/payload/direct-{op}", body, credential)

        live, port = boot()
        status, body = call("begin")
        expect(status, 200)
        handle = body.decode()
        key, token = handle.split("|")
        expect(call("claim", handle, "wrong"), (401, b"unauthorized"))
        expect(call("claim", handle), (200, b"CLAIMED"))
        status, body = call("begin")
        expect(status, 200)
        fresh = body.decode()
        fresh_key, fresh_token = fresh.split("|")
        expect(call("claim", fresh), (200, b"CLAIMED"))
        expect(store.call("put", tenant, fresh_key, fresh_token), "stored")
        status, body = call("begin")
        expect(status, 200)
        unproved = body.decode()
        unproved_key, unproved_token = unproved.split("|")
        expect(call("claim", unproved), (200, b"CLAIMED"))
        expect(store.call("put", tenant, unproved_key, unproved_token), "stored")
        sql("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=key)
        sql("""
            UPDATE nd_payload SET upload_until=now(),retain_until=now(),next_cleanup_at='-infinity' WHERE object_key=:'unproved';
            UPDATE nd_payload SET next_cleanup_at=now() WHERE object_key=:'key';
        """, unproved=unproved_key, key=key)
        expect(store.call("put", tenant, key, token), "stored")
        expect(call("close", handle), (409, b"REFUSED"))
        expect(call("collect", key), (409, b"REFUSED"))
        expect(store.call("exists", key), "present")
        live.kill()
        expect(live.wait(timeout=10), -signal.SIGKILL)

        expect(store.call("rotate"), "rotated")
        active, port = boot(auto=True)
        expect(call("close", handle), (409, b"REFUSED"))
        row = "SELECT upload_phase,cleanup_final FROM nd_payload WHERE object_key=:'key';"
        deadline = time.monotonic() + 10
        while sql("SELECT next_cleanup_at>clock_timestamp() FROM nd_payload WHERE object_key=:'key';", key=key) != "t":
            assert time.monotonic() < deadline, "restarted worker did not reserve a closure probe"
            time.sleep(.05)
        expect(sql(row, key=key), "EXTERNAL_CLAIMED|f")
        expect(sql("SELECT next_cleanup_at>clock_timestamp() FROM nd_payload WHERE object_key=:'key';", key=unproved_key), "t")
        expect(call("collect", key), (409, b"REFUSED"))
        expect(store.call("exists", key), "present")
        stop(active)
        for object_key, upload_token in ((key, token), (fresh_key, fresh_token)):
            expect(store.call("verify", tenant, object_key, upload_token), "closed")
            sql("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',:'token');",
                tenant=tenant, key=object_key, token=upload_token)
        archive = work / "direct.dump"
        archive_target(uri, sql, archive)
        restored, restored_sql = restore_quarantined_target(stack, archive)
        # Make the copied record due without waiting for the original's probe cooldown.
        restored_sql("UPDATE nd_payload SET next_cleanup_at='-infinity' WHERE object_key=:'key';", key=key)
        _, port = boot(database_uri=restored)
        expect(restored_sql("SELECT count(*) FROM fixture_external_closure WHERE object_key=:'key' AND token=:'token';",
                            key=key, token=token), "1")
        expect(call("reconcile"), (200, b"0"))
        expect(call("close", handle), (409, b"REFUSED"))
        expect(call("collect", key), (409, b"REFUSED"))
        expect(restored_sql(row, key=key), "EXTERNAL_CLAIMED|f")
        expect(restored_sql("SELECT next_cleanup_at FROM nd_payload WHERE object_key=:'key';", key=key), "-infinity")
        expect(store.call("exists", key), "present")
        print("DC-21/DC-38 direct restore PASS: copied closure proof cannot schedule a probe or delete from sealed PostgreSQL")

        _, port = boot(auto=True)
        expect(call("attach", handle), (409, b"REFUSED"))
        deadline = time.monotonic() + 20
        while sql(row, key=key) != "EXTERNAL_CLOSED|t":
            assert time.monotonic() < deadline, "restarted worker did not close and reclaim the proved upload"
            time.sleep(.05)
        expect(call("close", handle), (200, b"CLOSED"))
        expect(call("collect", key), (200, b"COLLECTED"))
        expect(store.call("exists", key), "missing")
        expect(sql(row, key=unproved_key), "EXTERNAL_CLAIMED|f")
        expect(store.call("exists", unproved_key), "present")
        expect(sql("SELECT state, cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key), "DELETED|t")
        expect(sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=key), "0")
        expect(call("close", fresh), (200, b"CLOSED"))
        expect(call("stage", fresh), (200, b"STAGED"))
        expect(call("attach", fresh), (200, b"ATTACHED"))
        expect(call("attach", fresh), (200, b"ATTACHED"))
        expect(sql("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key' AND owner='owner';", key=fresh_key), "1")
        expect(store.call("exists", fresh_key), "present")
        print("DC-38 direct HTTP PASS: late owner-bound PUT stays fenced across restart and is reclaimed only after closure")


def run_closed_external_drain(binary):
    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        store = Minio(stack, work)
        storage_calls = []
        endpoint, hold_object = object_relay(stack, f"http://127.0.0.1:{store.port}",
                                            lambda verb, path: storage_calls.append((verb, path)))
        uri, sql = stack.enter_context(database("migration"))
        sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
        migrations = ROOT / "neton-durable/sql/postgresql"
        for migration in ("V027__payload_io_drain.sql", "V031__payload_migration_quiescence.sql",
                          "V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                          "V041__payload_multipart_part_receipts.sql", "V042__payload_direct_owner.sql",
                          "V043__payload_external_drain_exclusion.sql"):
            sql((migrations / migration).read_text())
        sql((migrations / "V052__payload_closed_external_drain.sql").read_text())
        sql("""
            CREATE TABLE fixture_external_closure (
                tenant text NOT NULL, object_key uuid NOT NULL, token uuid NOT NULL,
                PRIMARY KEY (tenant,object_key,token)
            );
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,
                phase,verified_version,verified_digest)
            VALUES ('external-origin','closed-external',repeat('a',64),'controller',
                clock_timestamp()+interval '1 hour','FROZEN',0,repeat('c',64));
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest)
            VALUES ('external-origin','closed-external','external-origin',1,'external-target',
                '8ccaab66-2096-4d8b-9e70-e4116257b588',2,repeat('c',64));
        """)
        tenant = "payload-external-proof"
        auth = secrets.token_hex(32)
        plan = "closed-external|120000"
        refused = (409, b"REFUSED")

        def boot():
            access, secret = store.credentials
            return start(stack, binary, "payload", uri, auth, payload={
                "ENDPOINT": endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "DIRECT": "1", "DIRECT_TENANT": tenant, "MULTIPART": "1", "CLOSED_EXTERNAL_DRAIN": "1",
                "IO_DRAIN": "0", "AUTO": "0",
            })

        proc, port = boot()

        def call(op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        def ok(op, body=""):
            status, raw = call(op, body)
            if status != 200:
                raise AssertionError(f"{op}: HTTP {status}: {raw!r}")
            return raw.decode()

        def start_refused():
            expect(call("io-drain/start", plan), refused)
            expect(sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")

        def expire(key):
            sql("""
                UPDATE nd_payload SET upload_until=now(),retain_until=now(),next_cleanup_at='-infinity'
                WHERE tenant=:'tenant' AND object_key=:'key';
            """, tenant=tenant, key=key)

        def keep_live_window(key):
            sql("""
                UPDATE nd_payload SET upload_until=now()+interval '5 minutes',retain_until=now()+interval '5 minutes'
                WHERE tenant=:'tenant' AND object_key=:'key';
            """, tenant=tenant, key=key)

        def phase(key):
            return sql("""
                SELECT tenant,state,upload_phase,coalesce(multipart_step,'-'),cleanup_final
                FROM nd_payload WHERE object_key=:'key';
            """, key=key)

        direct_expired = ok("direct-begin")
        expired_key, expired_token = direct_expired.split("|")
        expect(phase(expired_key), f"{tenant}|UPLOADING|EXTERNAL_RESERVED|-|f")
        start_refused()
        expect(ok("direct-claim", direct_expired), "CLAIMED")
        expire(expired_key)
        start_refused()  # Expiry does not settle a committed direct grant.
        expect(store.call("put", tenant, expired_key, expired_token), "stored")
        expect(call("direct-close", direct_expired), refused)
        expect(call("direct-collect", expired_key), refused)
        expect(store.call("exists", expired_key), "present")

        direct = ok("direct-begin")
        direct_key, direct_token = direct.split("|")
        keep_live_window(direct_key)
        expect(ok("direct-claim", direct), "CLAIMED")
        expect(store.call("put", tenant, direct_key, direct_token), "stored")
        stop(proc)
        expect(store.call("rotate"), "rotated")
        proc, port = boot()
        start_refused()  # Rotation alone is not a per-grant catalog closure receipt.
        sql("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',gen_random_uuid());",
            tenant=tenant, key=direct_key)
        expect(call("direct-close", direct), refused)
        for key, upload_token in ((expired_key, expired_token), (direct_key, direct_token)):
            expect(store.call("verify", tenant, key, upload_token), "closed")
            sql("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',:'token');",
                tenant=tenant, key=key, token=upload_token)
        expect(ok("direct-reconcile"), "1")
        expect(ok("direct-collect", expired_key), "COLLECTED")
        expect(phase(expired_key), f"{tenant}|DELETED|EXTERNAL_CLOSED|-|t")
        expect(store.call("exists", expired_key), "missing")

        expect(ok("direct-close", direct), "CLOSED")
        expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        direct_digest = hashlib.sha256(store.body.read_bytes()).hexdigest()
        expect(call("direct-stage-legacy", f"{direct}|{direct_digest}"), refused)
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_object("GET") as arrived:
                staging = pool.submit(call, "direct-stage", direct)
                expect(arrived(), direct_key)
                expect(phase(direct_key), f"{tenant}|UPLOADING|EXTERNAL_CLOSED|-|f")
                expect(sql("SELECT kind FROM nd_payload_external_probe WHERE tenant=:'tenant' AND object_key=:'key';",
                           tenant=tenant, key=direct_key), "DIRECT_VERIFY")
                expect(call("direct-stage", direct), refused)
                start_refused()
            expect(staging.result(timeout=10), (200, b"STAGED"))
        expect(sql("SELECT count(*) FROM nd_payload_external_probe;"), "0")
        start_refused()  # Staged, verified bytes without a live reference are not eligible.
        expect(ok("direct-attach", direct), "ATTACHED")

        abandoned = ok("multipart-begin")
        abandoned_key = abandoned.split("|")[0]
        expect(phase(abandoned_key), f"{tenant}|UPLOADING|EXTERNAL_CLAIMED|OPEN|f")
        abandoned_id = sql("SELECT multipart_id FROM nd_payload WHERE object_key=:'key';", key=abandoned_key)
        assert ok("multipart-part", f"{abandoned}|abandoned")
        expire(abandoned_key)
        start_refused()
        uploads = json.loads(store.aws("list-multipart-uploads", check=True).stdout)
        expect([(entry["Key"], entry["UploadId"]) for entry in uploads.get("Uploads", [])],
               [(abandoned_key, abandoned_id)])
        expect(ok("multipart-abort-expired"), "1")
        expect(ok("multipart-collect", abandoned_key), "COLLECTED")
        expect(phase(abandoned_key), f"{tenant}|DELETED|EXTERNAL_CLOSED|ABORTED|t")
        uploads = json.loads(store.aws("list-multipart-uploads", check=True).stdout)
        expect(uploads.get("Uploads", []), [])

        broker = ok("multipart-begin")
        broker_key = broker.split("|")[0]
        keep_live_window(broker_key)
        body = "verified-broker-payload"
        etag = ok("multipart-part", f"{broker}|{body}")
        complete = f"{broker}|{etag}"
        expect(ok("multipart-complete", complete), "COMPLETED")
        expect(store.call("exists", broker_key), "present")
        start_refused()  # MinIO Complete does not verify bytes or establish a business reference.
        broker_digest = hashlib.sha256(body.encode()).hexdigest()
        expect(ok("multipart-stage", f"{broker}|{broker_digest}"), "STAGED")
        expect(ok("multipart-attach", broker), "ATTACHED")
        expect(phase(direct_key), f"{tenant}|LIVE|EXTERNAL_CLOSED|-|f")
        expect(phase(broker_key), f"{tenant}|LIVE|EXTERNAL_CLOSED|VERIFIED|f")

        reader = str(uuid.uuid4())
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_object("GET") as arrived:
                reading = pool.submit(call, "read", f"{broker_key}|owner|{reader}")
                expect(arrived(), broker_key)
                sql("UPDATE nd_payload_reader SET expires_at=now() WHERE token=:'token';", token=reader)
                expect(ok("sweep"), "0")
                expect(sql("SELECT available FROM nd_payload_reader WHERE token=:'token';", token=reader), "f")
                expect(ok("io-drain/start", plan), "WAITING")
                expect(call("io-drain/seal"), refused)  # No retirement yet.
                retirement = sql("""
                    BEGIN;
                    INSERT INTO nd_migration_retirement(resource_id,migration_id)
                    VALUES ('external-origin','closed-external') RETURNING receipt_id;
                    UPDATE nd_migration_control SET phase='RETIRED' WHERE resource_id='external-origin';
                    COMMIT;
                """)
                expect(call("io-drain/seal"), refused)  # Expired, claimed GET still in flight.
                expect(sql("SELECT count(*) FROM nd_payload_migration_quiescence;"), "0")
            expect(reading.result(timeout=10), (200, body.encode()))
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")

        expect(ok("io-drain/start", plan), "QUIESCENT")
        expect(ok("io-drain/seal"), "SEALED")
        seal = sql("""
            SELECT retirement_id,tenant,drain_id,profile FROM nd_payload_migration_quiescence;
        """)
        expect(seal, f"{retirement}|{tenant}|closed-external|CLOSED_EXTERNAL")
        sql("""
            CREATE SEQUENCE seal_replay_attempt;
            CREATE FUNCTION observe_seal_replay() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('seal_replay_attempt'); RETURN NEW; END $$;
            CREATE TRIGGER observe_replay BEFORE INSERT ON nd_payload_migration_quiescence
                FOR EACH ROW EXECUTE FUNCTION observe_seal_replay();
        """)
        expect(ok("io-drain/seal"), "SEALED")
        expect(sql("SELECT is_called FROM seal_replay_attempt;"), "f")
        deadline = sql("SELECT deadline FROM nd_payload_io_drain WHERE tenant=:'tenant';", tenant=tenant)
        assert deadline
        before = sql("SELECT object_key,to_jsonb(p) FROM nd_payload p ORDER BY object_key;")
        refs = sql("SELECT object_key,owner FROM nd_payload_ref WHERE tenant=:'tenant' ORDER BY object_key;", tenant=tenant)
        expect(set(refs.splitlines()), {f"{direct_key}|owner", f"{broker_key}|owner"})

        def fenced():
            count = len(storage_calls)
            expect(ok("io-drain/status", "closed-external"), "QUIESCENT")
            expect(ok("io-drain/start", plan), "QUIESCENT")
            expect(ok("io-drain/seal"), "SEALED")
            expect(call("io-drain/start", "different|120000"), refused)
            for op in ("direct-begin", "multipart-begin", "begin"):
                expect(call(op, "managed" if op == "begin" else ""), (503, b"PAYLOAD_UPLOAD_PAUSED"))
            for op, input_ in (
                ("direct-claim", direct), ("direct-stage", direct), ("direct-attach", direct),
                ("direct-detach", direct), ("multipart-part", f"{broker}|late"), ("multipart-complete", complete),
                ("multipart-abort", broker), ("multipart-stage", f"{broker}|{broker_digest}"),
                ("multipart-attach", broker), ("multipart-detach", broker),
                ("read", f"{broker_key}|owner|{uuid.uuid4()}"),
                ("direct-collect", expired_key), ("multipart-collect", abandoned_key),
                ("direct-collect", direct_key), ("multipart-collect", broker_key),
            ):
                expect(call(op, input_), refused)
            for op in ("sweep", "direct-reconcile", "multipart-abort-expired", "multipart-sweep"):
                expect(ok(op), "0")
            expect(ok("direct-close", direct), "CLOSED")  # Read-only receipt replay, no new verifier.
            expect(len(storage_calls), count)
            expect(sql("SELECT object_key,to_jsonb(p) FROM nd_payload p ORDER BY object_key;"), before)
            expect(sql("SELECT object_key,owner FROM nd_payload_ref WHERE tenant=:'tenant' ORDER BY object_key;", tenant=tenant),
                   refs)
            expect(sql("SELECT deadline FROM nd_payload_io_drain WHERE tenant=:'tenant';", tenant=tenant), deadline)
            expect(store.call("exists", direct_key), "present")
            expect(store.call("exists", broker_key), "present")

        fenced()
        stop(proc)
        proc, port = boot()
        fenced()
        expect(sql("SELECT retirement_id,tenant,drain_id,profile FROM nd_payload_migration_quiescence;"), seal)
        expect(sql("SELECT count(*) FROM nd_migration_activation;"), "0")
        expect(request(port, "/external-payload/joint-activate", "", auth)[0], 404)
        print("DC-51 closed external drain PASS: direct and broker closure, held MinIO verification, restart and no post-cut I/O")


def run_closed_external_activation(binary, *, stale, grouped=False, live_saga=False, grouped_outbox=None):
    assert not live_saga or (grouped and not stale)
    assert grouped_outbox is None or live_saga
    with ExitStack() as stack:
        work = Path(stack.enter_context(TemporaryDirectory()))
        origin_dir, target_dir = work / "origin", work / "target"
        origin_dir.mkdir()
        target_dir.mkdir()
        source, target = Minio(stack, origin_dir), Minio(stack, target_dir)
        source_wire, target_wire = [], []
        source_endpoint, _ = object_relay(stack, f"http://127.0.0.1:{source.port}",
                                          lambda verb, path: source_wire.append((verb, path)))
        target_endpoint, _ = object_relay(stack, f"http://127.0.0.1:{target.port}",
                                          lambda verb, path: target_wire.append((verb, path)))
        source_uri, origin = stack.enter_context(database("migration"))
        target_uri, destination = stack.enter_context(database("migration"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        for sql in (origin, destination):
            sql((ROOT / "examples/durable-dc03/sql/payload.sql").read_text())
            for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                              "V041__payload_multipart_part_receipts.sql", "V042__payload_direct_owner.sql"):
                sql((migrations / migration).read_text())
        for migration in ("V027__payload_io_drain.sql", "V031__payload_migration_quiescence.sql",
                          "V043__payload_external_drain_exclusion.sql", "V052__payload_closed_external_drain.sql"):
            origin((migrations / migration).read_text())
        destination((migrations / "V051__payload_owner_handoff.sql").read_text())
        destination((migrations / "V053__closed_external_payload_bindings.sql").read_text())
        if grouped:
            destination((migrations / "V054__grouped_closed_external_cutover.sql").read_text())
        origin("""
            CREATE TABLE fixture_external_closure (tenant text,object_key uuid,token uuid,
                PRIMARY KEY (tenant,object_key,token));
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,
                phase,verified_version,verified_digest)
            VALUES ('origin','plan',repeat('a',64),'origin-controller',clock_timestamp()+interval '1 hour',
                'FROZEN',0,repeat('c',64));
        """)
        destination("""
            CREATE TABLE fixture_installed_payload_owner (owner text PRIMARY KEY,object_key uuid UNIQUE NOT NULL);
            CREATE SEQUENCE fixture_owned_install_attempt;
        """)
        tenant = "payload-external-proof"
        auth = secrets.token_hex(32) if grouped_outbox is None else grouped_outbox[2]
        plan = {"migration": "plan", "planDigest": "a" * 64, "sourceResource": "origin", "sourceEpoch": 1,
                "targetResource": "target", "targetIncarnation": "8ccaab66-2096-4d8b-9e70-e4116257b588",
                "targetEpoch": 2, "sourceSnapshotDigest": "c" * 64}
        version = 1 if stale else 2
        expected_proof = None
        deployment_fenced = False
        decisions = []

        class IsolationVerifier(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                accepted = (self.path == "/proof" and self.headers.get("Authorization") == "Bearer " + auth
                            and expected_proof is not None and body == expected_proof and deployment_fenced)
                decisions.append((body, accepted))
                reply = b"ISOLATED" if accepted else b"UNVERIFIED"
                self.send_response(200 if accepted else 409)
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)

        verifier = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), IsolationVerifier))
        thread = Thread(target=verifier.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(verifier.shutdown)
        verifier_endpoint = f"http://127.0.0.1:{verifier.server_port}/proof"
        service_credentials = source.credentials

        def boot(pin=None):
            access, secret = service_credentials
            target_access, target_secret = target.credentials
            return start(stack, binary, "payload", source_uri, auth, payload={
                **({"AUTHORITY_GROUP": pin} if pin is not None else {}),
                "ENDPOINT": source_endpoint, "BUCKET": "neton-payload-proof", "ACCESS": access, "SECRET": secret,
                "DIRECT": "1", "DIRECT_TENANT": tenant, "MULTIPART": "1", "CLOSED_EXTERNAL_DRAIN": "1",
                "IO_DRAIN": "0", "AUTO": "0", "CLOSED_ACTIVATION": "1", "CLOSED_ACTIVATION_VERSION": str(version),
                "TARGET_DB": target_uri, "TARGET_ENDPOINT": target_endpoint, "TARGET_BUCKET": "neton-payload-proof",
                "TARGET_ACCESS": target_access, "TARGET_SECRET": target_secret, "ISOLATION_VERIFIER": verifier_endpoint,
                **({"GROUP_PEER_MEMBER": json.dumps(grouped_outbox[0]), "GROUP_PEER_RETIREMENT": grouped_outbox[1]}
                   if grouped_outbox is not None else {}),
            })

        proc, port = boot()
        refused = (409, b"REFUSED")

        def call(path, body=""):
            return request(port, path, body, auth)

        def ok(path, body=""):
            status, raw = call(path, body)
            if status != 200:
                raise AssertionError(f"{path}: HTTP {status}: {raw!r}")
            return raw.decode()

        def payload(op, body=""):
            return ok("/payload/" + op, body)

        def endpoint(op):
            return "/external-payload/joint-" + op

        def extend(key):
            origin("""
                UPDATE nd_payload SET upload_until=now()+interval '10 minutes',retain_until=now()+interval '10 minutes'
                WHERE object_key=:'key';
            """, key=key)

        direct = payload("direct-begin")
        direct_key, direct_token = direct.split("|")
        extend(direct_key)
        expect(payload("direct-claim", direct), "CLAIMED")
        expect(source.call("put", tenant, direct_key, direct_token), "stored")
        stop(proc)
        expect(source.call("rotate"), "rotated")  # Per-upload closure; not the deployment fence below.
        service_credentials = source.credentials
        expect(source.call("verify", tenant, direct_key, direct_token), "closed")
        origin("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',:'token');",
               tenant=tenant, key=direct_key, token=direct_token)
        proc, port = boot()
        expect(payload("direct-close", direct), "CLOSED")
        expect(payload("direct-stage", direct), "STAGED")
        expect(payload("direct-attach", direct), "ATTACHED")

        sources = [("direct", direct_key, direct_token, source.body.read_bytes(), "OWNER_DIRECT", "")]
        if not stale:
            broker = payload("multipart-begin")
            broker_key, broker_token = broker.split("|")
            extend(broker_key)
            data = b"closed-broker-bytes"
            etag = payload("multipart-part", f"{broker}|{data.decode()}")
            expect(payload("multipart-complete", f"{broker}|{etag}"), "COMPLETED")
            expect(payload("multipart-stage", f"{broker}|{hashlib.sha256(data).hexdigest()}"), "STAGED")
            expect(payload("multipart-attach", broker), "ATTACHED")
            namespace = origin("SELECT multipart_store FROM nd_payload WHERE object_key=:'key';", key=broker_key)
            assert namespace
            sources.append(("broker", broker_key, broker_token, data, "BROKER_MULTIPART", namespace))

        placeholder = "d" * 64
        profile = ok(endpoint("profile"), "owned|profile|" + placeholder)
        expect(ok(endpoint("profile"), "owned|profile|" + "e" * 64), profile)
        cutover = """
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,activation_group)
            VALUES (:'resource','plan','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,
                repeat('c',64),NULLIF(:'profile',''));
        """
        origin(cutover, resource="origin", profile="")
        if grouped:
            roster = ok(endpoint("roster"), "owned|profile|" + placeholder)
            destination("""
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,closed_external_profile_digest,
                    closed_external_group_roster_digest)
                VALUES ('target','plan','origin',1,'target','8ccaab66-2096-4d8b-9e70-e4116257b588',2,
                    repeat('c',64),:'profile',:'roster');
            """, profile=profile, roster=roster)
        else:
            destination(cutover, resource="target", profile=profile)

        def copy_wire(case, offset, fresh, owner=None):
            batch, key, _, content, kind, namespace = case
            owner = owner or "target-" + batch
            retention = horizons[batch]
            fields = ["owned-copy", owner, "controller", batch, str(offset), str(offset), str(offset + 1), key,
                      "owner", hashlib.sha256(content).hexdigest(), str(len(content))]
            if fresh:
                fields.append(str(uuid.uuid4()))
            return "|".join(fields + [kind, retention, namespace])

        horizons = {
            batch: origin("SELECT ceil(extract(epoch FROM retain_until)*1000)::bigint FROM nd_payload WHERE object_key=:'key';",
                          key=key)
            for batch, key, *_ in sources
        }
        receipts = {}
        for offset, case in enumerate(sources):
            batch, source_key, source_token, content, kind, namespace = case
            receipt = json.loads(ok("/external-payload/copy", copy_wire(case, offset, True)))
            binding, = receipt["bindings"]
            physical = binding["objectKey"]
            expect((binding["slot"], binding["digest"], binding["sizeBytes"]),
                   ("body", hashlib.sha256(content).hexdigest(), len(content)))
            assert physical != source_key
            expect(source.call("exists", physical), "missing")
            expect(target.call("exists", source_key), "missing")
            target.aws("get-object", "--key", physical, str(target_dir / batch), check=True)
            expect((target_dir / batch).read_bytes(), content)
            expect(destination("""
                SELECT state,migration_owner_pending,migration_bound_owner,
                    upload_token::text<>:'token',direct_owner IS NULL,multipart_owner IS NULL,
                    multipart_id IS NULL,multipart_store IS NULL
                FROM nd_payload WHERE object_key=:'physical';
            """, token=source_token, physical=physical), f"STAGED|t|target-{batch}|t|t|t|t|t")
            expect(destination("""
                SELECT source_object_key,source_owner,source_profile,source_retain_until_ms,
                    coalesce(source_multipart_store,''),target_owner
                FROM nd_migration_batch_payload WHERE batch_id=:'batch';
            """, batch=batch), f"{source_key}|owner|{kind}|{horizons[batch]}|{namespace}|target-{batch}")
            receipts[batch] = receipt

        manifest = ok(endpoint("profile"), "owned|controller|" + placeholder)
        expect(len(bytes.fromhex(manifest)), 32)
        activation = "owned|controller|" + manifest
        expected_proof = {"first": tenant, "second": {"plan": plan, "manifestVersion": version, "manifestDigest": manifest}}
        destination("UPDATE nd_migration_control SET verified_version=:'version',verified_digest=:'digest' WHERE resource_id='target';",
                    version=version, digest=manifest)
        activate_op = "group-activate" if grouped else "activate"
        if grouped:
            expect(call(endpoint("retire"), "origin-controller"), refused)
            expect(call(endpoint("pin-wrong"), activation), refused)
            group_digest = ok(endpoint("pin"), activation)
            expect(ok(endpoint("pin"), activation), group_digest)
            expect(destination("""
                SELECT activation_group,grouped_manifest_version,grouped_manifest_digest
                FROM nd_migration_cutover WHERE resource_id='target';
            """), f"{group_digest}|{version}|{manifest}")
            peer = """
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,
                    phase,verified_version,verified_digest)
                VALUES (:'resource','plan',repeat('1',64),'peer-controller',clock_timestamp()+interval '1 hour',
                    'FROZEN',0,repeat('2',64));
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,activation_group)
                VALUES (:'resource','plan','peer-origin',1,'peer-target','75aca00b-36bc-4628-9a35-e828d889bebf',
                    2,repeat('2',64),NULLIF(:'group',''));
            """
            if grouped_outbox is None:
                origin(peer, resource="peer-origin", group="")
                destination(peer, resource="peer-target", group=group_digest)
            else:
                _, payload_origin = start(stack, binary, "migration", source_uri, auth, cutover={"RESOURCE": "origin"})
                retire_outbox, read_outbox, activate_outbox = grouped_outbox[3](
                    group_digest, expected_proof["second"], f"http://127.0.0.1:{payload_origin}")

        def lookup(batch, owner):
            slot = f"owned:body:{owner}:{manifest}" if owner is not None else f"plain:body:-:{manifest}"
            return call(endpoint("lookup"), f"{batch}|{slot}|{uuid.uuid4()}")

        def pending():
            expect(destination("SELECT phase FROM nd_migration_control WHERE resource_id='target';"), "FROZEN")
            expect(destination("SELECT count(*) FROM nd_migration_activation;"), "0")
            expect(destination("SELECT count(*) FROM fixture_installed_payload_owner;"), "0")
            expect(destination("SELECT last_value,is_called FROM fixture_owned_install_attempt;"), "1|f")
            expect(destination("SELECT count(*) FROM nd_payload WHERE state='STAGED' AND migration_owner_pending;"),
                   str(version))
            for batch, receipt in receipts.items():
                key = receipt["bindings"][0]["objectKey"]
                expect(destination("SELECT owner FROM nd_payload_ref WHERE object_key=:'key';", key=key),
                       "neton-migration:" + receipt["receiptId"])
                expect(lookup(batch, "target-" + batch), (503, b"UNKNOWN"))

        pending()
        if stale:
            expect(payload("direct-detach", direct), "DETACHED")
            expect(origin("SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key';", key=direct_key), "0")
            expect(call("/payload/io-drain/start", "plan|120000"), refused)
            origin("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=direct_key)
            expect(payload("direct-collect", direct_key), "COLLECTED")
            expect(source.call("exists", direct_key), "missing")
            expect(origin("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=direct_key),
                   "DELETED|t")
            expect(target.call("exists", receipts["direct"]["bindings"][0]["objectKey"]), "present")

        expect(payload("io-drain/start", "plan|120000"), "QUIESCENT")
        retirement = ok(endpoint("retire"), "origin-controller")
        expect(payload("io-drain/seal"), "SEALED")
        expect(origin("SELECT retirement_id,tenant,drain_id,profile FROM nd_payload_migration_quiescence;"),
               f"{retirement}|{tenant}|plan|CLOSED_EXTERNAL")
        expect(call(endpoint("generic"), activation), refused)
        if grouped:
            expect(call(endpoint(activate_op), activation), refused)
            expect(decisions, [])
            if grouped_outbox is None:
                assert uuid.UUID(ok(endpoint("retire-peer"), "owned|peer-controller|" + manifest))
            else:
                retire_outbox()
            expect(call(endpoint("group-generic"), activation), refused)
            expect(call(endpoint("activate"), activation), refused)
        before_activation = (list(source_wire), list(target_wire))
        if not stale:
            expect(call(endpoint(activate_op), activation), refused)
            expect(decisions, [(expected_proof, False)])
            pending()

        # Stop the isolated storage deployment, then prove that neither old writer credential
        # can submit a fresh write. The running/restarted Neton source keeps its fenced credentials.
        expect(source.call("rotate"), "rotated")
        for creds in (source.old, service_credentials):
            denied = source.aws("put-object", "--key", "old-writer-probe", "--body", str(source.body), creds=creds)
            assert denied.returncode and "InvalidAccessKeyId" in denied.stderr, denied.stderr
        expect(source.call("exists", "old-writer-probe"), "missing")
        for batch, key, _, content, _, _ in sources:
            if stale:
                expect(source.call("exists", key), "missing")
            else:
                source.aws("get-object", "--key", key, str(origin_dir / batch), check=True)
                expect((origin_dir / batch).read_bytes(), content)
        deployment_fenced = True

        if stale:
            # Establish that the exact verifier request is accepted even if the production
            # path rejects the source snapshot before it consults the verifier.
            expect(request(verifier.server_port, "/proof", json.dumps(expected_proof), auth), (200, b"ISOLATED"))
            expect(call(endpoint("activate"), activation), refused)
            assert all(body == expected_proof and accepted for body, accepted in decisions), decisions
            pending()
            expect((source_wire, target_wire), before_activation)
            expect(origin("SELECT phase FROM nd_migration_control WHERE resource_id='origin';"), "RETIRED")
            print("DC-51 joined closed external stale copy PASS: detached and collected source cannot activate under valid local seal and write fence")
            return

        def activate_payload():
            nonlocal port, proc
            with unread_post(port, endpoint(activate_op), activation, auth):
                committed = wait_for(lambda: destination(
                    "SELECT receipt_id FROM nd_migration_activation WHERE resource_id='target';"),
                    bool, "joined owned activation committed before closing its HTTP response")
                kill(proc)
            for pin in (None, "0" * 64):
                proc, port = boot(pin)
                batch = sources[0][0]
                expect(lookup(batch, "target-" + batch), (503, b"UNKNOWN"))
                kill(proc)
            # V053 pins the standalone profile in activation_group; V054 pins the roster digest.
            proc, port = boot(group_digest if grouped else profile)
            return committed

        if live_saga:
            from serial_saga_runtime import run as serial_saga
            payload_member = expected_proof["second"]
            if grouped_outbox is None:
                peer_dependency = (json.loads(ok(endpoint("peer-member"), activation)),
                    lambda _: call(endpoint("peer-activation"), activation), lambda: ok(endpoint("peer-activate"), activation))
            else:
                peer_dependency = (grouped_outbox[0], read_outbox, activate_outbox)
            serial_saga(binary, migrate=True, dependency_group=group_digest,
                first_dependency_status=409 if grouped_outbox is None else 404, dependencies=(
                (payload_member, lambda _: call(endpoint("group-activation"), activation), activate_payload),
                peer_dependency,
            ))
            committed = destination("SELECT receipt_id FROM nd_migration_activation WHERE resource_id='target';")
            if grouped_outbox is None:
                expect(destination("SELECT phase FROM nd_migration_control WHERE resource_id='peer-target';"), "ACTIVATED")
        else:
            committed = activate_payload()
        expect(decisions, [(expected_proof, False), (expected_proof, True)])
        expect((source_wire, target_wire), before_activation)
        deployment_fenced = False  # Replay must not consult the verifier or copy again.
        expect(ok(endpoint(activate_op), activation), committed)
        if grouped:
            expect(destination("SELECT closed_external_profile_digest FROM nd_migration_activation WHERE resource_id='target';"),
                   profile)
        else:
            expect(ok(endpoint("activate-rollback"), activation), committed)
        receipt = json.loads(ok(endpoint("activation"), activation))
        expect((receipt["receiptId"], receipt["retirementId"], receipt["manifestDigest"]),
               (committed, retirement, manifest))
        expect(decisions, [(expected_proof, False), (expected_proof, True)])
        expect(destination("SELECT last_value,is_called FROM fixture_owned_install_attempt;"), "1|t")
        expect(destination("SELECT phase FROM nd_migration_control WHERE resource_id='target';"), "ACTIVATED")
        expect(origin("SELECT phase FROM nd_migration_control WHERE resource_id='origin';"), "RETIRED")

        for offset, case in enumerate(sources):
            batch, _, _, _, _, _ = case
            original = receipts[batch]
            expect(json.loads(ok("/external-payload/copy", copy_wire(case, offset, False))), original)
            expect(call("/external-payload/copy", copy_wire(case, offset, False, "wrong-owner")), refused)
            key = original["bindings"][0]["objectKey"]
            expect(destination("SELECT owner FROM fixture_installed_payload_owner WHERE object_key=:'key';", key=key),
                   "target-" + batch)
            expect(destination("SELECT owner FROM nd_payload_ref WHERE object_key=:'key';", key=key), "target-" + batch)
        expect((source_wire, target_wire), before_activation)
        for batch, _, _, content, _, _ in sources:
            key = receipts[batch]["bindings"][0]["objectKey"]
            reads_before = len(target_wire)
            expect(lookup(batch, "wrong-owner"), (403, b"FORBIDDEN"))
            expect(lookup(batch, None), (403, b"FORBIDDEN"))
            if not grouped and batch == "direct":
                with ThreadPoolExecutor(max_workers=1) as pool:
                    for sql, table in ((origin, "nd_migration_retirement"), (destination, "nd_migration_activation"),
                                       (destination, "nd_migration_batch_payload")):
                        lock = f"LOCK TABLE {table} IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();"
                        with _hold_fixture_lock(sql, lock, table) as blocked:
                            read = pool.submit(lookup, batch, "target-" + batch)
                            blocked(1)
                            # SQL must return before the three-second authority deadline.
                            expect(read.result(timeout=2), (503, b"UNKNOWN"))
                            expect(len(target_wire), reads_before)
                print("DC-42 payload lookup PASS: retirement, activation and binding waits bounded before object I/O")
            expect(len(target_wire), reads_before)
            expect(lookup(batch, "target-" + batch), (200, content))
            expect([(verb, urlsplit(path).path.rsplit("/", 1)[-1]) for verb, path in target_wire[reads_before:]],
                   [("GET", key)])
        expect(source_wire, before_activation[0])
        if grouped:
            print("DC-41/DC-51 grouped closed external activation PASS: original roster, peer retirement, independent storage fence and original receipt recovery")
        else:
            print("DC-51 joined closed external activation PASS: direct and broker owners, lost reply recovery and original-key reads without re-copy")


def run_closed_activations(binary):
    run_closed_external_activation(binary, stale=True)
    run_closed_external_activation(binary, stale=False)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--external-evidence-only", action="store_true")
    mode.add_argument("--closed-drain-only", action="store_true")
    mode.add_argument("--closed-activation-only", action="store_true")
    mode.add_argument("--grouped-closed-activation-only", action="store_true")
    mode.add_argument("--grouped-closed-saga-only", action="store_true")
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    if args.grouped_closed_saga_only:
        run_closed_external_activation(binary, stale=False, grouped=True, live_saga=True)
    elif args.grouped_closed_activation_only:
        run_closed_external_activation(binary, stale=False, grouped=True)
    elif args.closed_activation_only:
        run_closed_activations(binary)
    elif args.closed_drain_only:
        run_closed_external_drain(binary)
    elif args.external_evidence_only:
        run_external_evidence(binary)
    else:
        run(binary)
        run_upload_restore(binary)
        run_direct_http_closure(binary)
        run_external_evidence(binary)
        run_closed_external_drain(binary)
        run_closed_activations(binary)
        run_closed_external_activation(binary, stale=False, grouped=True, live_saga=True)

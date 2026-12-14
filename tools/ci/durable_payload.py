"""DC-33/DC-38 subset: real Neton, PostgreSQL and disposable MinIO."""
import argparse
import http.client
import json
import os
import secrets
import socket
import subprocess
import tempfile
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_payload_reader, hold_payload_row, hold_table, request, start, stop


def verify_reference_binding(sql, call, operation, body, *, migrated_key=None):
    key = migrated_key or body.split("|")[0]
    snapshot = """
        SELECT to_jsonb(p),ARRAY(SELECT owner FROM nd_payload_ref WHERE object_key=p.object_key ORDER BY owner)
        FROM nd_payload p WHERE object_key=:'key';
    """
    before = sql(snapshot, key=key)
    attaching = operation.endswith("attach")
    faults = ["digest", "retention"] if attaching else ["suppress", "retention"]
    if migrated_key or operation.startswith(("direct-", "multipart-")):
        faults.append("foreign")
    for fault in faults:
        sql("""
            CREATE SEQUENCE ref_drift_seen;
            -- Run after V058's immutable-version check so the exit proof must catch the drift.
            CREATE FUNCTION drift_digest() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                NEW.digest := repeat('a',64);
                PERFORM nextval('ref_drift_seen');
                RETURN NEW;
            END $$;
            CREATE TRIGGER zz_drift_digest BEFORE UPDATE OF digest ON nd_payload
                FOR EACH ROW EXECUTE FUNCTION drift_digest();
            CREATE FUNCTION drift_ref() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE k uuid;
            BEGIN
                k := CASE WHEN TG_OP='DELETE' THEN OLD.object_key ELSE NEW.object_key END;
                IF TG_ARGV[0]='foreign' THEN
                    INSERT INTO nd_payload_ref SELECT tenant,object_key,'foreign-owner' FROM nd_payload WHERE object_key=k;
                ELSIF TG_ARGV[0]='digest' THEN
                    UPDATE nd_payload SET digest=digest WHERE object_key=k;
                    RETURN NULL;
                ELSE
                    UPDATE nd_payload SET retain_until=retain_until+interval '1 day' WHERE object_key=k;
                END IF;
                IF FOUND THEN PERFORM nextval('ref_drift_seen'); END IF;
                RETURN NULL;
            END $$;
            CREATE :kind TRIGGER drift_ref :phase :event ON nd_payload_ref :timing
                FOR EACH ROW WHEN (:row.owner <> 'foreign-owner') EXECUTE FUNCTION drift_ref(:'fault');
        """, kind="" if fault == "suppress" else "CONSTRAINT",
            phase="BEFORE" if fault == "suppress" else "AFTER",
            event="INSERT" if attaching else "DELETE", row="NEW" if attaching else "OLD",
            timing="" if fault == "suppress" else "DEFERRABLE INITIALLY DEFERRED", fault=fault)
        try:
            expect(call(operation, body), (409, b"REFUSED"))
            expect(sql("SELECT is_called FROM ref_drift_seen;"), "t")
            expect(sql(snapshot, key=key), before)
        finally:
            sql("DROP TRIGGER drift_ref ON nd_payload_ref; DROP FUNCTION drift_ref(); "
                "DROP TRIGGER zz_drift_digest ON nd_payload; DROP FUNCTION drift_digest(); DROP SEQUENCE ref_drift_seen;")
    print(f"DC-33/DC-54 {operation} PASS: original object and owners survive {faults}")


def verify_attach_replay(sql, call, operation, body, *, version=None):
    key = body.split("|", 1)[0]
    snapshot = """
        SELECT jsonb_build_object('payload',to_jsonb(p),'owners',
            ARRAY(SELECT owner FROM nd_payload_ref WHERE object_key=p.object_key ORDER BY owner))
        FROM nd_payload p WHERE object_key=:'key';
    """
    before = json.loads(sql(snapshot, key=key))
    expect(before["owners"], ["owner"])
    expect(before["payload"]["state"], "LIVE")
    expect(before["payload"].get("provider_version"), version)
    # Statement-level witnesses catch even zero-row writes and survive savepoint rollback.
    sql("""
        CREATE SEQUENCE replay_ref_insert;
        CREATE SEQUENCE replay_state_update;
        CREATE FUNCTION witness_attach_replay() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM nextval(TG_ARGV[0]::regclass);
            RETURN NULL;
        END $$;
        CREATE TRIGGER replay_ref_insert BEFORE INSERT ON nd_payload_ref
            FOR EACH STATEMENT EXECUTE FUNCTION witness_attach_replay('replay_ref_insert');
        CREATE TRIGGER replay_state_update BEFORE UPDATE OF state ON nd_payload
            FOR EACH STATEMENT EXECUTE FUNCTION witness_attach_replay('replay_state_update');
    """)
    try:
        expect(call(operation, body), (200, b"ATTACHED"))
        expect(sql("SELECT i.is_called,u.is_called FROM replay_ref_insert i CROSS JOIN replay_state_update u;"), "f|f")
        expect(json.loads(sql(snapshot, key=key)), before)
    finally:
        sql("""
            DROP TRIGGER replay_ref_insert ON nd_payload_ref;
            DROP TRIGGER replay_state_update ON nd_payload;
            DROP FUNCTION witness_attach_replay();
            DROP SEQUENCE replay_ref_insert,replay_state_update;
        """)


def verify_attach_atomicity(sql, call, operation, body):
    verify_reference_binding(sql, call, operation, body)
    key = body.split("|")[0]
    for event, table in (("INSERT", "nd_payload_ref"), ("UPDATE OF state", "nd_payload")):
        sql(f"""
            CREATE FUNCTION fixture_skip_attachment() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN RETURN NULL; END $$;
            CREATE TRIGGER fixture_skip_attachment BEFORE {event} ON {table}
                FOR EACH ROW EXECUTE FUNCTION fixture_skip_attachment();
        """)
        try:
            response = call(operation, body)
            expect(sql("""
                SELECT state,(SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key')
                FROM nd_payload WHERE object_key=:'key';
            """, key=key), "STAGED|0")
            expect(response, (409, b"REFUSED"))
        finally:
            sql(f"DROP TRIGGER fixture_skip_attachment ON {table}; DROP FUNCTION fixture_skip_attachment();")
    sql("""
        CREATE SEQUENCE fixture_attachment_witness;
        CREATE FUNCTION fixture_remove_attachment() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            DELETE FROM nd_payload_ref WHERE tenant=NEW.tenant AND object_key=NEW.object_key AND owner=NEW.owner;
            IF FOUND THEN PERFORM nextval('fixture_attachment_witness'); END IF;
            RETURN NULL;
        END $$;
        CREATE CONSTRAINT TRIGGER fixture_remove_attachment AFTER INSERT ON nd_payload_ref
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_remove_attachment();
    """)
    try:
        expect(call(operation, body), (409, b"REFUSED"))
        expect(sql("SELECT is_called FROM fixture_attachment_witness;"), "t")
        expect(sql("""
            SELECT state,(SELECT count(*) FROM nd_payload_ref WHERE object_key=:'key')
            FROM nd_payload WHERE object_key=:'key';
        """, key=key), "STAGED|0")
    finally:
        sql("DROP TRIGGER fixture_remove_attachment ON nd_payload_ref; DROP FUNCTION fixture_remove_attachment(); "
            "DROP SEQUENCE fixture_attachment_witness;")
    print(f"DC-33/DC-54 {operation} PASS: suppressed write and deferred reference loss roll back")


def minio(stack, fault_writer=False, credential_rotation=False):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    endpoint = f"http://127.0.0.1:{port}"
    access, secret = secrets.token_hex(12), secrets.token_hex(24)
    root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
    log = stack.enter_context((root / "minio.log").open("wb"))
    def launch(user, password):
        proc = subprocess.Popen(["minio", "server", "--address", f"127.0.0.1:{port}", "--console-address", "127.0.0.1:0",
                                 str(root / "objects")],
                                env=dict(os.environ, MINIO_ROOT_USER=user, MINIO_ROOT_PASSWORD=password),
                                stdout=log, stderr=log)
        stack.callback(stop, proc)
        deadline = time.monotonic() + 15
        while proc.poll() is None and time.monotonic() < deadline:
            try:
                if request(port, "/minio/health/ready")[0] == 200:
                    return proc
            except OSError:
                pass
            time.sleep(.05)
        raise RuntimeError("MinIO did not become ready")

    proc = launch(access, secret)
    bucket = "neton-payload"

    def aws(*args, credentials=(access, secret)):
        return subprocess.run(["aws", "--endpoint-url", endpoint, "s3api", *args], capture_output=True, text=True,
                              env=dict(os.environ, AWS_ACCESS_KEY_ID=credentials[0], AWS_SECRET_ACCESS_KEY=credentials[1],
                                       AWS_DEFAULT_REGION="us-east-1", AWS_PAGER=""), timeout=10)

    created = aws("create-bucket", "--bucket", bucket)
    if created.returncode:
        raise RuntimeError(created.stderr)

    def exists(key):
        result = aws("head-object", "--bucket", bucket, "--key", key)
        if result.returncode and "(404)" not in result.stderr:
            raise RuntimeError(result.stderr)
        return result.returncode == 0

    config = dict(ENDPOINT=endpoint, BUCKET=bucket, ACCESS=access, SECRET=secret)

    def overwrite(key, contents):
        if contents is None:
            result = aws("delete-object", "--bucket", bucket, "--key", key)
        else:
            path = root / "fault-object"
            path.write_bytes(contents)
            result = aws("put-object", "--bucket", bucket, "--key", key, "--body", str(path))
        if result.returncode:
            raise RuntimeError(result.stderr)

    if credential_rotation:
        def rotate(live_key=None):
            proc.terminate()
            expect(proc.wait(timeout=10), 0)
            credentials = (secrets.token_hex(12), secrets.token_hex(24))
            launch(*credentials)
            probe = root / "old-credential-probe"
            probe.write_bytes(b"must not be stored")

            def verify(key):
                old = aws("put-object", "--bucket", bucket, "--key", probe.name, "--body", str(probe))
                current = aws("head-object", "--bucket", bucket, "--key", key, credentials=credentials)
                return old.returncode != 0 and "InvalidAccessKeyId" in old.stderr and current.returncode == 0

            if fault_writer:
                expect(verify(live_key), True)
                refused = aws("delete-object", "--bucket", bucket, "--key", live_key)
                assert refused.returncode != 0 and "InvalidAccessKeyId" in refused.stderr
                return dict(config, ACCESS=credentials[0], SECRET=credentials[1])
            return verify

        if fault_writer:
            return config, overwrite, rotate
        return config, exists, rotate
    if not fault_writer:
        return config, exists

    return config, exists, overwrite


def wait_reader_deadline(sql, token):
    query = "SELECT expires_at>clock_timestamp() FROM nd_payload_reader WHERE token=:'token';"
    expect(sql(query, token=token), "t")
    until = time.monotonic() + 6
    while sql(query, token=token) == "t":
        assert time.monotonic() < until, "reader deadline did not advance"
        time.sleep(.025)


def payload_lock_timeouts(binary):
    with ExitStack() as stack:
        config, exists = minio(stack)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)
        _, writer = start(stack, binary, "payload", uri, auth, payload=config)
        pool = stack.enter_context(ThreadPoolExecutor(max_workers=1))
        # Ordinary read does not write fixture_verified_get. Observe actual S3
        # requests after staging, preserving the signed Host on the way to MinIO.
        io = []
        upstream = config["ENDPOINT"].removeprefix("http://")

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def forward(self):
                if self.command != "HEAD":
                    io.append(self.command)
                with closing(http.client.HTTPConnection(upstream, timeout=5)) as conn:
                    conn.request(self.command, self.path, headers=dict(self.headers))
                    response = conn.getresponse()
                    body = response.read()
                    self.send_response_only(response.status)
                    for name, value in response.getheaders():
                        if name.lower() not in ("transfer-encoding", "connection", "content-length"):
                            self.send_header(name, value)
                    self.send_header("Content-Length", response.getheader("Content-Length") or str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)

            do_GET = do_HEAD = do_DELETE = forward

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        observed = dict(config, ENDPOINT=f"http://127.0.0.1:{relay.server_port}")
        sql("""
            CREATE TABLE reader_limits(lock_ms int, statement_ms int);
            CREATE FUNCTION witness_reader_limits() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO reader_limits SELECT
                    (SELECT setting::int FROM pg_settings WHERE name='lock_timeout'),
                    (SELECT setting::int FROM pg_settings WHERE name='statement_timeout');
                RETURN NULL;
            END $$;
            CREATE TRIGGER reader_limits AFTER INSERT ON nd_payload_reader
                FOR EACH ROW EXECUTE FUNCTION witness_reader_limits();
        """)

        for host_ms in (0, 300):
            status, raw = request(writer, "/payload/begin", "managed", auth)
            expect(status, 200)
            key, upload = raw.decode().split("|")
            for op, body, reply in (("managed-put", f"{key}|{upload}|original", b"STORED"),
                                    ("stage", f"{key}|{upload}", b"STAGED"),
                                    ("attach", f"{key}|owner", b"ATTACHED")):
                expect(request(writer, "/payload/" + op, body, auth), (200, reply))
            # Database defaults only affect new sessions. Start a fresh pool for each profile.
            sql("""ALTER DATABASE :"DBNAME" SET lock_timeout=:'timeout';
                   ALTER DATABASE :"DBNAME" SET statement_timeout=0;
                   TRUNCATE reader_limits;""", timeout=f"{host_ms}ms")
            worker, port = start(stack, binary, "payload", uri, auth, payload=observed)
            io.clear()

            def call(op, body):
                return request(port, "/payload/" + op, body, auth)

            def snapshot():
                return sql("""
                    SELECT to_jsonb(p),(SELECT jsonb_agg(r) FROM nd_payload_reader r),
                           (SELECT count(*) FROM fixture_verified_get)
                    FROM nd_payload p WHERE object_key=:'key';
                """, key=key)

            def timeout(op, body, lock):
                before, traffic = snapshot(), io.copy()
                with lock as blocked:
                    limit = 1.5 if host_ms else 4
                    started = time.monotonic()
                    pending = pool.submit(call, op, body)
                    blocked(1)
                    expect(pending.result(timeout=max(0, limit - (time.monotonic() - started))),
                           (503, b"PAYLOAD_LOCK_TIMEOUT"))
                    elapsed = time.monotonic() - started
                    assert elapsed < limit, (op, host_ms, elapsed)
                    expect(snapshot(), before)
                    expect(io, traffic)
                expect(exists(key), True)

            direct = f"{key}|owner|{uuid.uuid4()}"
            timeout("read", direct, hold_payload_row(sql, key))
            expect(call("read", direct), (200, b"original"))
            expect(io, ["GET"])
            expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            token = str(uuid.uuid4())
            envelope = f"{key}|owner|{token}"
            timeout("prepare-read", envelope, hold_payload_row(sql, key))
            expect(call("prepare-read", envelope), (200, b"PREPARED"))
            expect(sql("SELECT token,available,version FROM nd_payload_reader;"), f"{token}|t|0")
            expect(sql("SELECT lock_ms,statement_ms,count(*) FROM reader_limits GROUP BY 1,2;"),
                   f"{host_ms or 2000}|5000|2")
            expect(io, ["GET"])
            timeout("read-prepared", envelope, hold_payload_reader(sql, key, token))
            expect(call("read-prepared", envelope), (200, b"original"))
            expect(io, ["GET", "GET"])
            expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            if not host_ms:
                # Release the reader lock only when renewal has timed out and
                # cleanup is waiting on that exact row. No GET can precede renewal.
                with ExitStack() as locks:
                    with hold_table(sql, "payload_renew_gate") as blocked:
                        pending = pool.submit(call, "renew-read", envelope)
                        blocked(1)
                        waiting = locks.enter_context(hold_payload_reader(sql, key, token))
                    waiting(1)
                    deadline = time.monotonic() + 4
                    while sql("""
                        SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                          AND wait_event_type='Lock' AND query ILIKE '%DELETE FROM nd_payload_reader%';
                    """) != "1":
                        assert time.monotonic() < deadline, "renewal failed to enter cleanup"
                        time.sleep(.02)
                    expect(io, ["GET", "GET"])
                expect(pending.result(timeout=3), (503, b"PAYLOAD_LOCK_TIMEOUT"))
                expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
                expect(io, ["GET", "GET"])
            expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))
            sql("UPDATE nd_payload SET retain_until=now(),upload_until=now() WHERE object_key=:'key';", key=key)
            timeout("sweep", "", _hold_fixture_lock(sql,
                    "LOCK TABLE nd_payload_reader IN EXCLUSIVE MODE; SELECT pg_backend_pid();", "cleanup"))
            timeout("collect", key, hold_payload_row(sql, key))
            expect(call("collect", key), (200, b"DELETED"))
            expect(io, ["GET", "GET", "DELETE"])
            expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "DELETED")
            expect(exists(key), False)
            stop(worker)
        print("DC-42 payload PASS: lock timeouts precede object I/O, same-token retries and shorter host limits preserved")


def run(binary):
    with ExitStack() as stack:
        config, exists = minio(stack)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)
        proc, port = start(stack, binary, "payload", uri, auth, payload=config)

        def call(op, body="", at=None):
            return request(at or port, f"/payload/{op}", body, auth)

        def begin():
            status, body = call("begin")
            expect(status, 200)
            return body.decode().split("|")

        def expire(key):
            sql("UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp() WHERE object_key=:'key';", key=key)

        def state(key):
            return sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key)

        key, upload_token = begin()
        expect(call("put", f"{key}|hello"), (200, b"STORED"))
        expect(call("stage", f"{key}|{upload_token}"), (200, b"STAGED"))
        verify_attach_atomicity(sql, call, "attach", f"{key}|owner")
        # Outer failure, caught JOIN, two wrong catalogs and unfinished child each insert a reference.
        # Sequence increments survive rollback; none may flush deferred writes.
        sql("""
            CREATE SEQUENCE fixture_ref_inserted;
            CREATE SEQUENCE fixture_ref_deferred;
            CREATE SEQUENCE fixture_post_join;
            CREATE FUNCTION fixture_ref_witness() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                PERFORM nextval(TG_ARGV[0]::regclass);
                RETURN NULL;
            END $$;
            CREATE TRIGGER fixture_ref_inserted AFTER INSERT ON nd_payload_ref
                FOR EACH ROW EXECUTE FUNCTION fixture_ref_witness('fixture_ref_inserted');
            CREATE TRIGGER fixture_post_join AFTER UPDATE ON fixture_payload_owner
                FOR EACH ROW EXECUTE FUNCTION fixture_ref_witness('fixture_post_join');
            CREATE CONSTRAINT TRIGGER fixture_ref_deferred AFTER INSERT ON nd_payload_ref
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_ref_witness('fixture_ref_deferred');
        """)
        expect(call("reference-bridge-check", f"{key}|owner"), (200, b"VERIFIED"))
        expect(sql("SELECT last_value FROM fixture_ref_inserted;"), "5")
        expect(sql("SELECT last_value,is_called FROM fixture_post_join;"), "3|t")
        expect(sql("SELECT is_called FROM fixture_ref_deferred;"), "f")
        expect(state(key), "STAGED")
        expect(sql("SELECT count(*) FROM nd_payload_ref;"), "0")
        print("DC-54 ordinary payload bridge PASS: unprepared and foreign joins rejected, outer rollback leaves no reference")
        expire(key)
        alias = key.replace("-", "")
        expect(call("attach", f"{alias}|owner"), (409, b"REFUSED"))
        expect(call("collect", alias), (409, b"REFUSED"))
        expect(state(key), "STAGED")
        expect(exists(key), True)

        with ThreadPoolExecutor(max_workers=2) as pool:
            with hold_table(sql, "payload_attach_gate") as blocked:
                attaching = pool.submit(call, "attach", f"{key}|owner", port)
                blocked(1)
                collecting = pool.submit(call, "collect", key, port)
                blocked(2)
            expect(attaching.result(), (200, b"ATTACHED"))
            expect(collecting.result(), (409, b"REFUSED"))
            expect(sql("SELECT last_value FROM fixture_ref_inserted;"), "6")
            expect(sql("SELECT last_value,is_called FROM fixture_ref_deferred;"), "1|t")
            sql("""
                DROP TRIGGER fixture_ref_inserted ON nd_payload_ref;
                DROP TRIGGER fixture_ref_deferred ON nd_payload_ref;
                DROP TRIGGER fixture_post_join ON fixture_payload_owner;
                DROP FUNCTION fixture_ref_witness();
                DROP SEQUENCE fixture_ref_inserted,fixture_ref_deferred,fixture_post_join;
            """)
            print("DC-54 payload PASS: caught JOIN preserves original failure without flushing deferred writes")
            verify_attach_replay(sql, call, "attach", f"{key}|owner")
            verify_reference_binding(sql, call, "detach", f"{key}|owner")
            expect(exists(key), True)
            expect(call("read", f"{alias}|owner|{uuid.uuid4()}"), (409, b"REFUSED"))
            expect(call("detach", f"{alias}|owner"), (409, b"REFUSED"))
            expect(state(key), "LIVE")
            expect(sql("SELECT count(*) FROM nd_payload_ref;"), "1")
            print("DC-33/DC-38 PASS: UUID aliases cannot attach, read, detach or retire a different object address")
            expect(call("read-in-transaction", f"{key}|owner|{uuid.uuid4()}"), (409, b"REFUSED"))
            expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            with hold_table(sql, "payload_read_gate") as blocked:
                reader = pool.submit(call, "read", f"{key}|owner|{uuid.uuid4()}", port)
                try:
                    blocked(1)
                except AssertionError:
                    if reader.done():
                        raise AssertionError(f"reader returned before the barrier: {reader.result()!r}") from None
                    raise
                expect(sql("SELECT count(*) FROM nd_payload_reader;"), "1")
                expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))
                expect(call("collect", key), (409, b"REFUSED"))
                expect(exists(key), True)
            expect(reader.result(), (200, b"hello"))
            expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
            with hold_table(sql, "payload_delete_gate") as blocked:
                cleaning = pool.submit(call, "collect", key, port)
                blocked(1)
                expect(state(key), "RETIRING")
                expect(exists(key), False)
                expect(call("attach", f"{key}|owner"), (409, b"REFUSED"))
                proc.kill()
                proc.wait(timeout=5)
                try:
                    cleaning.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("collector acknowledged before recording DELETED")

        expect(state(key), "RETIRING")
        _, port = start(stack, binary, "payload", uri, auth, payload=config)
        expect(call("collect", key), (200, b"DELETED"))
        expect(state(key), "DELETED")
        expect(exists(key), False)

        late_key, late_token = begin()
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_put_gate") as blocked:
                pending = pool.submit(call, "put", f"{late_key}|late", port)
                blocked(1)
                expire(late_key)
                expect(call("collect", late_key), (200, b"DELETED"))
                expect(exists(late_key), False)
            expect(pending.result(), (200, b"STORED"))
        expect(exists(late_key), True)
        expect(call("stage", f"{late_key}|{late_token}"), (409, b"REFUSED"))
        expect(call("attach", f"{late_key}|owner"), (409, b"REFUSED"))
        expect(call("collect", late_key), (200, b"DELETED"))
        expect(exists(late_key), False)
        expect(state(late_key), "DELETED")
        print("Payload subset PASS: active references and read lease protect bytes; attach loses to RETIRING; deletion crash and late PUT recovered")


def reader_fences(sql, call, pool, key, exists):
    refused = (409, b"REFUSED")

    def gets():
        return sql("SELECT count(*) FROM fixture_verified_get WHERE object_key=:'key';", key=key)

    # Recycle an expired token while its original callback is still suspended. Both
    # generations start at version zero; neither renewal nor release may steal the new one.
    for operation, gate in (("renew-read", "payload_renew_gate"), ("read", "payload_read_gate")):
        token = str(uuid.uuid4())
        envelope = f"{key}|owner|{token}"
        before = gets()
        with hold_table(sql, gate) as blocked:
            old = pool.submit(call, operation, envelope)
            blocked(1)
            sql("UPDATE nd_payload_reader SET expires_at=now()-interval '1 second' WHERE token=:'token';", token=token)
            expect(call("sweep"), (200, b"0"))
            expect(call("prepare-read", envelope), (200, b"PREPARED"))
        expect(old.result(timeout=8), refused)
        expect(gets(), before)
        expect(sql("SELECT available,version,reserved_owner FROM nd_payload_reader WHERE token=:'token';",
                   token=token), "t|0|owner")
        expect(call("read-prepared", envelope), (200, b"renewed"))

    # Cancel the exact blocked renewal, not the fixture locker or a guessed backend.
    token = str(uuid.uuid4())
    before = gets()
    with ExitStack() as locks:
        with hold_table(sql, "payload_renew_gate") as blocked:
            pending = pool.submit(call, "renew-read", f"{key}|owner|{token}")
            blocked(1)
            waiting = locks.enter_context(hold_payload_reader(sql, key, token))
        waiting(1)
        waiter = """
            FROM pg_stat_activity
            WHERE datname=current_database() AND wait_event_type='Lock'
              AND query ILIKE '%nd_payload_reader%' AND query ILIKE '%FOR UPDATE%';
        """
        expect(sql("SELECT pg_cancel_backend(pid) " + waiter), "t")
        # The cleanup DELETE can already be waiting on the same row lock.
        deadline = time.monotonic() + 4
        while sql("SELECT count(*) " + waiter) != "0":
            assert time.monotonic() < deadline, "renewal did not observe cancellation"
            time.sleep(.02)
    expect(pending.result(timeout=8)[0], 500)
    expect(gets(), before)
    expect(sql("SELECT count(*) FROM nd_payload_reader WHERE token=:'token';", token=token), "0")

    sql("""
        CREATE SEQUENCE fixture_lease_fault;
        CREATE FUNCTION fixture_lose_reader() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            DELETE FROM nd_payload_reader WHERE tenant=NEW.tenant AND object_key=NEW.object_key AND token=NEW.token;
            IF FOUND THEN PERFORM nextval('fixture_lease_fault'); END IF;
            RETURN NULL;
        END $$;
        CREATE CONSTRAINT TRIGGER fixture_lose_reader AFTER UPDATE ON nd_payload_reader
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_lose_reader();
    """)
    token = str(uuid.uuid4())
    envelope = f"{key}|owner|{token}"
    expect(call("renew-read", envelope), refused)
    expect(sql("SELECT count(*) FROM nd_payload_reader WHERE token=:'token';", token=token), "0")
    expect(call("prepare-read", envelope), (200, b"PREPARED"))
    expect(call("read-prepared", envelope), refused)
    expect(sql("SELECT last_value FROM fixture_lease_fault;"), "2")
    expect(gets(), before)
    expect(sql("SELECT available,version FROM nd_payload_reader WHERE token=:'token';", token=token), "t|0")
    sql("DROP TRIGGER fixture_lose_reader ON nd_payload_reader; DROP FUNCTION fixture_lose_reader();")
    expect(call("read-prepared", envelope), (200, b"renewed"))
    expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))
    sql("""
        CREATE FUNCTION fixture_restore_reader() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            INSERT INTO nd_payload_reader(tenant,object_key,token,expires_at,hard_until)
            VALUES (NEW.tenant,NEW.object_key,gen_random_uuid(),now()+interval '8 seconds',now()+interval '30 seconds');
            PERFORM nextval('fixture_lease_fault');
            RETURN NULL;
        END $$;
        CREATE CONSTRAINT TRIGGER fixture_restore_reader AFTER UPDATE ON nd_payload
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.state='RETIRING')
            EXECUTE FUNCTION fixture_restore_reader();
    """)
    expect(call("collect", key), refused)
    expect(sql("SELECT last_value FROM fixture_lease_fault;"), "3")
    expect(sql("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key), "LIVE|f")
    expect(sql("SELECT count(*) FROM nd_payload_reader WHERE object_key=:'key';", key=key), "0")
    expect(exists(key), True)
    sql("DROP TRIGGER fixture_restore_reader ON nd_payload; DROP FUNCTION fixture_restore_reader(); "
        "DROP SEQUENCE fixture_lease_fault;")
    expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
    expect(call("read", f"{key}|owner|{uuid.uuid4()}"), (200, b"renewed"))
    print("DC-05/DC-28 payload fences PASS: cancelled renewal, token reuse, deferred lease loss and GC rollback")


def recovery(binary):
    with ExitStack() as stack:
        config, exists = minio(stack)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)
        ingress, port = start(stack, binary, "payload", uri, auth, payload=config)

        def call(op, body="", at=None):
            return request(at or port, f"/payload/{op}", body, auth)

        def begin():
            status, body = call("begin", "managed")
            expect(status, 200)
            return body.decode().split("|")

        def expire(key):
            sql("UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp() WHERE object_key=:'key';", key=key)

        def phase(key):
            return sql("SELECT state,upload_phase,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key)

        def expire_while_blocked(key, op, body):
            sql("UPDATE nd_payload SET upload_until=clock_timestamp()+interval '2 seconds' WHERE object_key=:'key';", key=key)
            with ThreadPoolExecutor(max_workers=1) as pool:
                with hold_payload_row(sql, key) as blocked:
                    pending = pool.submit(call, op, body)
                    blocked(1)
                    check = "SELECT upload_until>clock_timestamp() FROM nd_payload WHERE object_key=:'key';"
                    expect(sql(check, key=key), "t")
                    deadline = time.monotonic() + 6
                    while sql(check, key=key) == "t":
                        assert time.monotonic() < deadline, "database deadline did not advance"
                        time.sleep(.025)
                expect(pending.result(timeout=8), (409, b"REFUSED"))

        # Fail the first settlement, independent of UPDATE RETURNING order. The physical
        # delete has already happened; the second reserved object must still progress.
        pair = []
        for _ in range(2):
            item, permit = begin()
            expect(call("managed-put", f"{item}|{permit}|batch"), (200, b"STORED"))
            expire(item)
            pair.append(item)
        sql("""
            CREATE SEQUENCE settlement_fault;
            CREATE FUNCTION undo_first_settlement() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF nextval('settlement_fault') = 1 THEN
                    UPDATE nd_payload SET cleanup_final=false WHERE object_key=NEW.object_key;
                END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER undo_first_settlement AFTER UPDATE ON nd_payload
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.cleanup_final AND NOT OLD.cleanup_final)
                EXECUTE FUNCTION undo_first_settlement();
        """)
        expect(call("sweep"), (409, b"REFUSED"))
        expect(sorted(phase(k) for k in pair), ["DELETED|SETTLED|t", "RETIRING|SETTLED|f"])
        expect([exists(k) for k in pair], [False, False])
        expect(sql("SELECT last_value FROM settlement_fault;"), "2")
        sql("DROP TRIGGER undo_first_settlement ON nd_payload; DROP FUNCTION undo_first_settlement(); "
            "DROP SEQUENCE settlement_fault;")
        pending_key, = [k for k in pair if phase(k).startswith("RETIRING")]
        expect(call("collect", pending_key), (200, b"DELETED"))
        expect(phase(pending_key), "DELETED|SETTLED|t")
        print("DC-33/DC-38 settlement PASS: deferred reversal retained the original key without starving its peer")

        unissued, permit = begin()
        expire_while_blocked(unissued, "managed-put", f"{unissued}|{permit}|too-late")
        expect(phase(unissued), "UPLOADING|UNCLAIMED|f")
        expect(exists(unissued), False)

        unstaged, permit = begin()
        expect(call("managed-put", f"{unstaged}|{permit}|unstaged"), (200, b"STORED"))
        expire_while_blocked(unstaged, "stage", f"{unstaged}|{permit}")
        expect(phase(unstaged), "UPLOADING|SETTLED|f")
        for abandoned in (unissued, unstaged):
            expire(abandoned)
            expect(call("collect", abandoned), (200, b"DELETED"))
            expect(exists(abandoned), False)

        key, token = begin()
        expect(call("managed-put", f"{key}|{token}|renewed"), (200, b"STORED"))
        expect(call("stage", f"{key}|{token}"), (200, b"STAGED"))
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        expire(key)
        with ThreadPoolExecutor(max_workers=2) as pool:
            with hold_table(sql, "payload_read_gate") as after_renew:
                with hold_table(sql, "payload_renew_gate") as before_renew:
                    reader = pool.submit(call, "renew-read", f"{key}|owner|{uuid.uuid4()}", port)
                    before_renew(1)
                    expect(sql("SELECT version FROM nd_payload_reader;"), "0")
                    old_until = sql("SELECT expires_at::text FROM nd_payload_reader;")
                    expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))
                after_renew(1)
                expect(sql("SELECT version,expires_at>:'old'::timestamptz,expires_at<=hard_until FROM nd_payload_reader;", old=old_until), "1|t|t")
                expect(call("collect", key), (409, b"REFUSED"))
                expect(exists(key), True)
            expect(reader.result(), (200, b"renewed"))

            expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
            with hold_table(sql, "payload_renew_gate") as before_renew:
                stale = pool.submit(call, "renew-read", f"{key}|owner|{uuid.uuid4()}", port)
                before_renew(1)
                sql("UPDATE nd_payload_reader SET expires_at=clock_timestamp()-interval '1 second';")
            expect(stale.result(), (409, b"REFUSED"))

            token = str(uuid.uuid4())
            with ExitStack() as reader_lock:
                with hold_table(sql, "payload_renew_gate") as before_renew:
                    renewing = pool.submit(call, "renew-read", f"{key}|owner|{token}", port)
                    before_renew(1)
                    sql("UPDATE nd_payload_reader SET expires_at=clock_timestamp()+interval '2 seconds' WHERE token=:'token';", token=token)
                    blocked = reader_lock.enter_context(hold_payload_reader(sql, key, token))
                blocked(1)
                wait_reader_deadline(sql, token)
            expect(renewing.result(), (409, b"REFUSED"))
            reader_fences(sql, call, pool, key, exists)
            expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))

            late, permit = begin()
            expect(call("put", f"{late}|bypass"), (409, b"REFUSED"))
            with hold_table(sql, "payload_put_gate") as blocked:
                put = pool.submit(call, "managed-put", f"{late}|{permit}|late", port)
                blocked(1)
                expect(phase(late), "UPLOADING|IN_FLIGHT|f")
                expire(late)
                expect(call("collect", late), (200, b"DELETED"))
                expect(phase(late), "DELETED|IN_FLIGHT|f")
                expect(exists(late), False)
            expect(put.result(), (200, b"STORED"))
            expect(exists(late), True)
            expect(phase(late), "DELETED|SETTLED|f")
            expect(call("stage", f"{late}|{permit}"), (409, b"REFUSED"))
            expect(call("managed-put", f"{late}|{permit}|duplicate"), (409, b"REFUSED"))

        # Only the late object is due in this loop, so the physical deletion barrier is unambiguous.
        sql("UPDATE nd_payload SET next_cleanup_at='infinity' WHERE object_key=:'key';", key=key)
        with hold_table(sql, "payload_delete_gate") as blocked:
            worker, _ = start(stack, binary, "payload", uri, auth, payload=dict(config, AUTO="1"))
            blocked(1)
            expect(exists(late), False)
            expect(phase(late), "DELETED|SETTLED|f")
            worker.kill()
            worker.wait(timeout=5)
        expect(phase(late), "DELETED|SETTLED|f")
        start(stack, binary, "payload", uri, auth, payload=dict(config, AUTO="1"))
        deadline = time.monotonic() + 10
        while phase(late) != "DELETED|SETTLED|t":
            if time.monotonic() >= deadline:
                raise AssertionError("restarted sweeper did not finish the persisted job")
            time.sleep(.05)
        expect(exists(late), False)

        unknown, permit = begin()
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_put_gate") as blocked:
                pending = pool.submit(call, "managed-put", f"{unknown}|{permit}|unknown", port)
                blocked(1)
                expect(phase(unknown), "UPLOADING|IN_FLIGHT|f")
                ingress.kill()
                ingress.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("unknown PUT acknowledged")
        expire(unknown)
        deadline = time.monotonic() + 10
        while phase(unknown) != "DELETED|IN_FLIGHT|f":
            if time.monotonic() >= deadline:
                raise AssertionError("unknown PUT was finalized or never swept")
            time.sleep(.05)
        first_retry = sql("SELECT next_cleanup_at::text FROM nd_payload WHERE object_key=:'key';", key=unknown)
        deadline = time.monotonic() + 10
        while sql("SELECT next_cleanup_at>:'retry'::timestamptz FROM nd_payload WHERE object_key=:'key';",
                  key=unknown, retry=first_retry) != "t":
            if time.monotonic() >= deadline:
                raise AssertionError("unknown PUT was not scheduled again")
            time.sleep(.05)
        expect(phase(unknown), "DELETED|IN_FLIGHT|f")
        print("Payload recovery PASS: fenced renewal, managed late PUT settles, automatic sweep resumes, unknown PUT remains scheduled")


def recover_read_and_integrity(binary):
    with ExitStack() as stack:
        config, exists, overwrite = minio(stack, fault_writer=True)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)

        def boot():
            return start(stack, binary, "payload", uri, auth, payload=config)

        worker, port = boot()

        def call(op, body="", at=None):
            return request(at or port, f"/payload/{op}", body, auth)

        def begin():
            status, body = call("begin", "managed")
            expect(status, 200)
            return body.decode().split("|")

        def expire(key):
            sql("UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp() WHERE object_key=:'key';", key=key)

        def gets():
            return sql("SELECT count(*) FROM fixture_verified_get;")

        key, upload = begin()
        expect(call("managed-put", f"{key}|{upload}|original"), (200, b"STORED"))
        expect(call("stage", f"{key}|{upload}"), (200, b"STAGED"))
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        sql("INSERT INTO fixture_payload_owner VALUES ('other');")
        expect(call("attach", f"{key}|other"), (200, b"ATTACHED"))
        token = str(uuid.uuid4())
        envelope = f"{key}|owner|{token}"

        with ThreadPoolExecutor(max_workers=2) as pool:
            with hold_table(sql, "payload_prepare_gate") as blocked:
                pending = pool.submit(call, "prepare-read", envelope, port)
                blocked(1)
                expect(sql("SELECT available,version FROM nd_payload_reader;"), "t|0")
                expect(gets(), "0")
                worker.kill()
                worker.wait(timeout=5)
                try:
                    pending.result(timeout=10)
                except (OSError, http.client.HTTPException):
                    pass
                else:
                    raise AssertionError("reservation response was not lost")

            _, port = boot()
            expect(call("read-prepared", f"{key}|other|{token}"), (409, b"REFUSED"))
            expect(call("read-prepared", f"{key}|owner|{uuid.uuid4()}"), (409, b"REFUSED"))
            expect(gets(), "0")
            with hold_table(sql, "payload_read_gate") as blocked:
                recovered = pool.submit(call, "read-prepared", envelope, port)
                blocked(1)
                expect(sql("SELECT available,version FROM nd_payload_reader;"), "f|1")
                expect(call("read-prepared", envelope), (409, b"REFUSED"))
                expect(gets(), "0")
            expect(recovered.result(), (200, b"original"))
            expect(gets(), "1")
            expect(call("read-prepared", envelope), (409, b"REFUSED"))

            token = str(uuid.uuid4())
            blocked_read = f"{key}|owner|{token}"
            expect(call("prepare-read-short", blocked_read), (200, b"PREPARED"))
            with hold_payload_reader(sql, key, token) as blocked:
                claiming = pool.submit(call, "read-prepared", blocked_read, port)
                blocked(1)
                wait_reader_deadline(sql, token)
            expect(claiming.result(timeout=8), (409, b"REFUSED"))
            expect(sql("SELECT available,version FROM nd_payload_reader WHERE token=:'token';", token=token), "t|0")
            expect(gets(), "1")
            # This isolated test has no sweeper; clear the expired, unused fixture reservation.
            expect(sql("DELETE FROM nd_payload_reader WHERE token=:'token' AND expires_at<=clock_timestamp() RETURNING token::text;",
                       token=token), token)

            # A paused worker wakes after the database expiry; it cannot initiate a GET or return success.
            stale_token = str(uuid.uuid4())
            stale = f"{key}|owner|{stale_token}"
            with hold_table(sql, "payload_read_gate") as blocked:
                expect(call("prepare-read-short", stale), (200, b"PREPARED"))
                paused = pool.submit(call, "read-prepared", stale, port)
                blocked(1)
                deadline = time.monotonic() + 5
                while sql("SELECT expires_at<=clock_timestamp() FROM nd_payload_reader WHERE token=:'token';",
                          token=stale_token) != "t":
                    if time.monotonic() >= deadline:
                        raise AssertionError("reader did not reach its original deadline")
                    time.sleep(.03)
                expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))
                expect(call("detach", f"{key}|other"), (200, b"DETACHED"))
                expire(key)
                expect(call("collect", key), (200, b"DELETED"))
                expect(exists(key), False)
            expect(paused.result(), (409, b"REFUSED"))
            expect(gets(), "1")

        key, upload = begin()
        expect(call("managed-put", f"{key}|{upload}|intact"), (200, b"STORED"))
        expect(call("stage", f"{key}|{upload}"), (200, b"STAGED"))
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        overwrite(key, b"tampered in disposable MinIO")
        envelope = f"{key}|owner|{uuid.uuid4()}"
        expect(call("prepare-read", envelope), (200, b"PREPARED"))
        expect(call("read-prepared", envelope), (503, b"PAYLOAD_UNAVAILABLE:DIGEST_MISMATCH"))
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(sql("SELECT integrity_problem FROM nd_payload WHERE object_key=:'key';", key=key), "DIGEST_MISMATCH")

        missing, upload = begin()
        expect(call("managed-put", f"{missing}|{upload}|immutable"), (200, b"STORED"))
        expect(call("stage", f"{missing}|{upload}"), (200, b"STAGED"))
        expect(call("attach", f"{missing}|owner"), (200, b"ATTACHED"))
        expire(missing)
        overwrite(missing, None)
        expect(exists(missing), False)
        expect(call("read", f"{missing}|unknown|{uuid.uuid4()}"), (409, b"REFUSED"))
        expect(call("read", f"{missing}|owner|{uuid.uuid4()}"), (503, b"PAYLOAD_UNAVAILABLE:MISSING"))
        expect(sql("SELECT state,integrity_problem FROM nd_payload WHERE object_key=:'key';", key=missing), "LIVE|MISSING")
        expect(sql("SELECT owner FROM nd_payload_ref WHERE object_key=:'key';", key=missing), "owner")
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(call("collect", missing), (409, b"REFUSED"))

        stop(worker)
        worker, port = boot()
        # An operational reappearance must not undo the durable decision or permit another GET.
        overwrite(missing, b"immutable")
        with hold_table(sql, "payload_read_gate"):
            expect(call("read", f"{missing}|owner|{uuid.uuid4()}"), (503, b"PAYLOAD_UNAVAILABLE:MISSING"))
            expect(call("prepare-read", f"{missing}|owner|{uuid.uuid4()}"), (503, b"PAYLOAD_UNAVAILABLE:MISSING"))
        expect(call("read", f"{missing}|unknown|{uuid.uuid4()}"), (409, b"REFUSED"))
        expect(call("attach", f"{missing}|owner"), (409, b"REFUSED"))
        expect(call("detach", f"{missing}|owner"), (200, b"DETACHED"))
        expect(call("collect", missing), (409, b"REFUSED"))
        expect(exists(missing), True)

        orphan, upload = begin()
        expect(call("managed-put", f"{orphan}|{upload}|orphan"), (200, b"STORED"))
        expect(call("stage", f"{orphan}|{uuid.uuid4()}"), (409, b"REFUSED"))
        expect(call("attach", f"{orphan}|owner"), (409, b"REFUSED"))
        expect(exists(orphan), True)
        expire(orphan)
        expect(call("collect", orphan), (200, b"DELETED"))
        expect(exists(orphan), False)
        print("Payload DC-43/DC-19 PASS: lost reservation ACK, expired read blocked, missing/corrupt objects isolated across restart, orphan swept")


def interrupted_schema_upgrade(binary):
    with ExitStack() as stack:
        config, _, seed_object = minio(stack, fault_writer=True)
        uri, sql = stack.enter_context(database("payload", payload_quarantine=False))
        auth = secrets.token_hex(32)
        key = str(uuid.uuid4())
        sql("""INSERT INTO nd_payload(tenant,object_key,upload_until,retain_until,state,digest)
               VALUES ('local', :'key', clock_timestamp(), clock_timestamp()+interval '1 hour',
                       'LIVE', encode(sha256(convert_to('before-upgrade','UTF8')),'hex'));
               INSERT INTO nd_payload_ref VALUES ('local', :'key', 'owner');""", key=key)
        seed_object(key, b"before-upgrade")
        stable = sql("SELECT object_key,state,digest FROM nd_payload;")
        ddl = (ROOT / "neton-durable/sql/postgresql/V023__payload_quarantine.sql").read_text()

        def not_installed():
            expect(sql("SELECT count(*) FROM information_schema.columns WHERE table_name='nd_payload' AND column_name='integrity_problem';"), "0")
            expect(sql("SELECT object_key,state,digest FROM nd_payload;"), stable)
            expect(sql("SELECT object_key,owner FROM nd_payload_ref;"), f"{key}|owner")
            start(stack, binary, "payload", uri, auth, payload=config,
                  expected_start_failure="DURABLE_PAYLOAD_SCHEMA_REQUIRES_V023")

        # The client reports after both ALTER statements, with its transaction still open.
        # Killing the client must roll back the schema as one unit before the next startup.
        env = dict(os.environ, PGCONNECT_TIMEOUT="5")
        with subprocess.Popen(["psql", "-XqAtw", "-h", "127.0.0.1", "-d", sql("SELECT current_database();"),
                               "-v", "ON_ERROR_STOP=1"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              text=True, env=env) as client:
            try:
                client.stdin.write("BEGIN;\nSET LOCAL statement_timeout='5s';\n" + ddl + "\nSELECT pg_backend_pid();\n")
                client.stdin.flush()
                backend = int(client.stdout.readline())
            finally:
                client.kill()
                client.wait(timeout=5)
        deadline = time.monotonic() + 5
        while sql("SELECT count(*) FROM pg_stat_activity WHERE pid=:'pid';", pid=backend) != "0":
            if time.monotonic() >= deadline:
                raise AssertionError("terminated schema transaction did not release its PostgreSQL session")
            time.sleep(.02)
        not_installed()
        sql("BEGIN;\n" + ddl + "\nROLLBACK;")
        not_installed()
        sql("BEGIN;\n" + ddl + "\nCOMMIT;")

        _, port = start(stack, binary, "payload", uri, auth, payload=config)
        expect(request(port, "/payload/read", f"{key}|owner|{uuid.uuid4()}", auth), (200, b"before-upgrade"))
        expect(sql("SELECT object_key,state,digest FROM nd_payload;"), stable)
        expect(sql("SELECT object_key,owner FROM nd_payload_ref;"), f"{key}|owner")
        print("DC-27 payload subset PASS: interrupted and rolled-back V023 never enables readers; forward retry preserves key, reference and bytes")


def reader_admission_budgets(binary):
    with ExitStack() as stack:
        config, _, seed_object = minio(stack, fault_writer=True)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)
        _, first = start(stack, binary, "payload", uri, auth, payload=config)
        _, second = start(stack, binary, "payload", uri, auth, payload=config)

        def prepare(port, key, token):
            return request(port, "/payload/prepare-read", f"{key}|owner|{token}", auth)

        active, other = str(uuid.uuid4()), str(uuid.uuid4())
        sql("""INSERT INTO nd_payload(tenant,object_key,upload_until,retain_until,state,digest)
               SELECT 'local', k, clock_timestamp(), clock_timestamp()+interval '1 hour','LIVE',
                      encode(sha256(convert_to('still-valid','UTF8')),'hex')
               FROM unnest(ARRAY[:'a'::uuid,:'b'::uuid]) k;
               INSERT INTO nd_payload_ref SELECT tenant,object_key,'owner' FROM nd_payload;""", a=active, b=other)
        seed_object(active, b"still-valid")

        def live_count():
            return int(sql("SELECT count(*) FROM nd_payload_reader WHERE expires_at>clock_timestamp();"))

        def race(a, b):
            with ThreadPoolExecutor(2) as workers:
                results = [workers.submit(prepare, port, key, str(uuid.uuid4()))
                           for port, key in ((first, a), (second, b))]
                expect(sorted(result.result() for result in results), [(200, b"PREPARED"), (409, b"REFUSED")])

        sql("""INSERT INTO nd_payload_reader(tenant,object_key,token,expires_at,hard_until)
               SELECT 'local',:'key',gen_random_uuid(),now()+interval '1 minute',now()+interval '1 minute'
               FROM generate_series(1,15);""", key=active)
        race(active, active)
        expect(live_count(), 16)
        expect(prepare(first, other, str(uuid.uuid4())), (200, b"PREPARED"))
        sql("DELETE FROM nd_payload_reader;")

        def seed(tenant_only):
            rows = 4 if tenant_only else 16
            sql("""WITH objects AS (
                       INSERT INTO nd_payload(tenant,upload_until,retain_until,state,digest)
                       SELECT CASE WHEN :local=1 THEN 'local' ELSE 'budget-' || (i/4)::text END,
                              now(),now()+interval '1 hour','LIVE',repeat('a',64)
                       FROM generate_series(0,:rows-1) i RETURNING tenant,object_key
                   ), numbered AS (SELECT *,row_number() OVER () AS n FROM objects)
                   INSERT INTO nd_payload_reader(tenant,object_key,token,expires_at,hard_until)
                   SELECT tenant,object_key,gen_random_uuid(),now()+interval '1 minute',now()+interval '1 minute'
                   FROM numbered CROSS JOIN generate_series(1,16) i WHERE n>1 OR i<16;""",
                local=int(tenant_only), rows=rows)

        seed(tenant_only=True)
        expect(live_count(), 63)
        race(active, other)
        expect(live_count(), 64)
        expect(prepare(first, active, str(uuid.uuid4())), (409, b"REFUSED"))
        sql("DELETE FROM nd_payload_reader;")

        seed(tenant_only=False)
        expect(live_count(), 255)
        race(active, other)
        expect(live_count(), 256)
        refused = str(uuid.uuid4())
        with hold_table(sql, "payload_read_gate"):
            expect(request(first, "/payload/read", f"{active}|owner|{refused}", auth), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM nd_payload_reader WHERE token=:'token';", token=refused), "0")
        sql("""UPDATE nd_payload_reader SET expires_at=now()-interval '1 second' WHERE token=(
                   SELECT token FROM nd_payload_reader WHERE tenant<>'local' ORDER BY token LIMIT 1);""")
        expect(request(first, "/payload/read", f"{active}|owner|{uuid.uuid4()}", auth), (200, b"still-valid"))
        expect(live_count(), 255)

        sql("""DELETE FROM nd_payload_reader;
               CREATE FUNCTION fixture_block_reader_renewal() RETURNS trigger LANGUAGE plpgsql AS $$
               BEGIN PERFORM 1 FROM payload_attach_gate WHERE id=1 FOR UPDATE; RETURN NEW; END; $$;
               CREATE TRIGGER fixture_block_reader_renewal AFTER UPDATE ON nd_payload_reader
                   FOR EACH ROW EXECUTE FUNCTION fixture_block_reader_renewal();""")
        with ThreadPoolExecutor(1) as workers:
            with hold_table(sql, "payload_attach_gate") as blocked:
                renewal = workers.submit(request, first, "/payload/renew-read", f"{active}|owner|{uuid.uuid4()}", auth)
                blocked(1)
                expect(prepare(second, other, str(uuid.uuid4())), (409, b"REFUSED"))
            expect(renewal.result(), (200, b"still-valid"))
        expect(prepare(second, other, str(uuid.uuid4())), (200, b"PREPARED"))
        print("DC-38 reader budget PASS: object/tenant/database caps across two Neton processes; concurrent renewal fences new admission")


def legacy_payload_writer_fence(binary):
    with ExitStack() as stack:
        legacy = "dc27_" + uuid.uuid4().hex
        password = secrets.token_hex(32)

        def role_sql(statement):
            return subprocess.run(["psql", "-Xqw", "-h", "127.0.0.1", "-d", "postgres", "-v", "ON_ERROR_STOP=1",
                                   "-v", f"legacy={legacy}"], input=statement, text=True, check=True, timeout=10)

        # No shared role or database is modified; drop the disposable database before dropping its role.
        role_sql(f"CREATE ROLE :\"legacy\" LOGIN PASSWORD '{password}';")
        stack.callback(role_sql, 'DROP ROLE :"legacy";')
        uri, sql = stack.enter_context(database("payload", payload_quarantine=False))
        _, seed_object, rotate = minio(stack, fault_writer=True, credential_rotation=True)
        key = str(uuid.uuid4())
        sql("""INSERT INTO nd_payload(tenant,object_key,upload_until,retain_until,state,digest)
               VALUES ('local', :'key', clock_timestamp(), clock_timestamp()+interval '1 hour',
                       'LIVE', encode(sha256(convert_to('legacy-owned','UTF8')),'hex'));
               INSERT INTO nd_payload_ref VALUES ('local', :'key', 'owner');
               ALTER TABLE fixture_payload_owner RENAME TO legacy_orders;
               ALTER TABLE legacy_orders ADD COLUMN payload_key uuid, ADD COLUMN revision int NOT NULL DEFAULT 0;
               UPDATE legacy_orders SET payload_key=:'key' WHERE id='owner';
               GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO :"legacy";""",
            key=key, legacy=legacy)
        seed_object(key, b"legacy-owned")
        psql = ["psql", "-XqAtw", "-h", "127.0.0.1", "-d", sql("SELECT current_database();")]
        env = dict(os.environ, PGUSER=legacy, PGPASSWORD=password, PGCONNECT_TIMEOUT="5")
        fence = (ROOT / "neton-durable/sql/postgresql/maintenance/fence_legacy_payload_role.sql").read_text()
        inventory = json.dumps(["legacy_orders"])
        options = dict(legacy_payload_role=legacy, legacy_payload_tables=inventory)

        # An indirect column grant cannot silently leave a writer active. Failure rolls back direct revocation too.
        sql('GRANT UPDATE(digest) ON nd_payload TO PUBLIC;')
        rejected = subprocess.run([*psql, "-v", "ON_ERROR_STOP=1", "-v", f"legacy_payload_role={legacy}"],
                                  input=fence, capture_output=True, text=True, timeout=10)
        expect(rejected.returncode, 3)
        if "legacy payload role retains write privileges on public.nd_payload" not in rejected.stderr:
            raise AssertionError(f"wrong privilege fence rejection: {rejected.stderr}")
        expect(sql("SELECT has_table_privilege(:'legacy','nd_payload','UPDATE');", legacy=legacy), "t")
        sql('REVOKE UPDATE(digest) ON nd_payload FROM PUBLIC;')

        def refuse(tables, reason):
            failed = subprocess.run([*psql, "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose",
                                     "-v", f"legacy_payload_role={legacy}", "-v", f"legacy_payload_tables={tables}"],
                                    input=fence, capture_output=True, text=True, timeout=10)
            expect(failed.returncode, 3)
            assert reason in failed.stderr, failed.stderr
            expect(sql("""SELECT has_table_privilege(:'legacy','nd_payload','UPDATE'),
                                 has_table_privilege(:'legacy','legacy_orders','UPDATE');""", legacy=legacy), "t|t")

        refuse(json.dumps(["missing_orders"]), "42P01:")
        refuse(json.dumps(["legacy_orders"] * 2), "expected distinct standalone business tables")
        sql("CREATE TABLE inherited_orders () INHERITS (legacy_orders);")
        refuse(inventory, "expected distinct standalone business tables")
        sql("DROP TABLE inherited_orders; GRANT UPDATE(revision) ON legacy_orders TO PUBLIC;")
        refuse(inventory, "legacy payload role retains write privileges on public.legacy_orders")
        sql("REVOKE UPDATE(revision) ON legacy_orders FROM PUBLIC;")

        # An independent business-only transaction must also drain. Interrupt the
        # waiting fence, then retry it with the original inventory.
        with _hold_fixture_lock(sql, f"SET LOCAL ROLE {legacy}; UPDATE legacy_orders SET revision=revision+1; "
                                "SELECT pg_backend_pid();", "legacy business writer", commit_on_release=True) as waiting:
            with subprocess.Popen([*psql, "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose",
                                   "-v", f"legacy_payload_role={legacy}",
                                   "-v", f"legacy_payload_tables={inventory}"], stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as switch:
                try:
                    switch.stdin.write("SELECT pg_backend_pid();\n" + fence)
                    switch.stdin.flush()
                    backend = int(switch.stdout.readline())
                    waiting(1)
                    expect(sql("SELECT pg_cancel_backend(:'pid'::int);", pid=backend), "t")
                    _, errors = switch.communicate(timeout=5)
                    expect(switch.returncode, 3)
                    assert "57014:" in errors, errors
                finally:
                    if switch.poll() is None:
                        switch.kill()
                        switch.wait(timeout=5)
        expect(sql("SELECT revision FROM legacy_orders;"), "1")
        expect(sql("""SELECT has_table_privilege(:'legacy','nd_payload','UPDATE'),
                             has_table_privilege(:'legacy','legacy_orders','UPDATE');""", legacy=legacy), "t|t")

        with subprocess.Popen(psql, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              text=True, env=env) as old:
            try:
                old.stdin.write("BEGIN;\nSET LOCAL statement_timeout='5s';\n"
                                "UPDATE nd_payload SET retain_until=retain_until+interval '1 hour';\nSELECT pg_backend_pid();\n")
                old.stdin.flush()
                pid = int(old.stdout.readline())
                with ThreadPoolExecutor(2) as pool:
                    cutover = pool.submit(sql, fence, **options)
                    try:
                        deadline = time.monotonic() + 3
                        while sql("""SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                                     AND :'pid'::int=ANY(pg_blocking_pids(pid));""", pid=pid) != "1":
                            if cutover.done() or time.monotonic() >= deadline:
                                raise AssertionError("privilege fence did not wait for admitted legacy transaction")
                            time.sleep(.02)
                        queued_name = "dc27-queued-" + legacy
                        queued = pool.submit(subprocess.run, [*psql, "-v", "ON_ERROR_STOP=1"],
                            input="\\set VERBOSITY verbose\nUPDATE nd_payload SET digest='queued';\n",
                            capture_output=True, text=True, env=dict(env, PGAPPNAME=queued_name), timeout=8)
                        while sql("""SELECT count(*) FROM pg_stat_activity a JOIN pg_stat_activity f
                                     ON f.pid=ANY(pg_blocking_pids(a.pid))
                                     WHERE a.datname=current_database() AND a.application_name=:'name'
                                       AND f.query LIKE 'LOCK TABLE public.nd_payload,%';""", name=queued_name) != "1":
                            if queued.done() or time.monotonic() >= deadline:
                                raise AssertionError("new legacy write did not queue behind the privilege fence")
                            time.sleep(.02)
                    finally:
                        old.stdin.write("COMMIT;\n")
                        old.stdin.flush()
                    cutover.result(timeout=7)
                    denied = queued.result(timeout=7)
                    expect(denied.returncode, 3)
                    expect(denied.stderr.count("42501:"), 1)

                probes = ("\\set VERBOSITY verbose\nUPDATE nd_payload SET digest='changed';\n"
                          "DELETE FROM nd_payload_ref;\nDELETE FROM nd_payload_reader;\n"
                          "UPDATE legacy_orders SET revision=revision+1;\n")
                _, stderr = old.communicate(probes, timeout=5)
                expect(stderr.count("42501:"), 4)
                restarted = subprocess.run(psql, input=probes, capture_output=True, text=True, env=env, timeout=5)
                expect(restarted.stderr.count("42501:"), 4)
            finally:
                if old.poll() is None:
                    old.kill()
                    old.wait(timeout=5)

        sql(fence, **options)
        config = rotate(key)
        upgrade = ("BEGIN; ALTER TABLE legacy_orders RENAME TO fixture_payload_owner;\n" +
                   (ROOT / "neton-durable/sql/postgresql/V023__payload_quarantine.sql").read_text())
        sql(upgrade + "\nROLLBACK;")
        expect(sql("""SELECT to_regclass('fixture_payload_owner') IS NULL,
                             has_table_privilege(:'legacy','legacy_orders','UPDATE'),
                             has_table_privilege(:'legacy','nd_payload','UPDATE');""", legacy=legacy), "t|f|f")
        sql(upgrade + "\nCOMMIT;")
        expect(sql("SELECT has_table_privilege(:'legacy','fixture_payload_owner','UPDATE');", legacy=legacy), "f")
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "payload", uri, auth, payload=config)
        expect(request(port, "/payload/read", f"{key}|owner|{uuid.uuid4()}", auth), (200, b"legacy-owned"))
        expect(sql("SELECT object_key,owner FROM nd_payload_ref;"), f"{key}|owner")
        print("DC-27 payload fence PASS: admitted transaction drains; queued, pooled and reconnected legacy sessions cannot write")
        expect(sql("""SELECT o.payload_key,o.id,o.revision FROM fixture_payload_owner o JOIN nd_payload_ref r
                      ON r.object_key=o.payload_key AND r.owner=o.id;"""), f"{key}|owner|1")
        status, upload = request(port, "/payload/begin", "", auth)
        expect(status, 200)
        new_key, token = upload.decode().split("|")
        expect(request(port, "/payload/put", f"{new_key}|new-owned", auth), (200, b"STORED"))
        expect(request(port, "/payload/stage", f"{new_key}|{token}", auth), (200, b"STAGED"))
        expect(request(port, "/payload/attach", f"{new_key}|owner", auth), (200, b"ATTACHED"))
        expect(request(port, "/payload/read", f"{new_key}|owner|{uuid.uuid4()}", auth), (200, b"new-owned"))
        expect(sql("SELECT count(*) FROM nd_payload_ref WHERE owner='owner';"), "2")
        print("DC-27 business fence PASS: interrupted drain, original binding, old MinIO PUT and DELETE refused")


def reclaim_dead_readers(binary):
    with ExitStack() as stack:
        config, exists = minio(stack)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)
        original, port = start(stack, binary, "payload", uri, auth, payload=config)

        def call(op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        status, body = call("begin", "managed")
        expect(status, 200)
        key, upload = body.decode().split("|")
        expect(call("managed-put", f"{key}|{upload}|keep-recovery-input"), (200, b"STORED"))
        expect(call("stage", f"{key}|{upload}"), (200, b"STAGED"))
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        dead, live = str(uuid.uuid4()), str(uuid.uuid4())
        with ThreadPoolExecutor(1) as pool:
            with hold_table(sql, "payload_read_gate") as blocked:
                pending = pool.submit(call, "read", f"{key}|owner|{dead}")
                blocked(1)
                expect(sql("SELECT count(*) FROM nd_payload_reader WHERE token=:'id';", id=dead), "1")
                original.kill()
                original.wait(timeout=5)
                try:
                    pending.result(timeout=5)
                except (ConnectionResetError, http.client.RemoteDisconnected):
                    pass
                else:
                    raise AssertionError("killed reader returned a response")

        expect(sql("SELECT count(*) FROM nd_payload_reader WHERE token=:'id';", id=dead), "1")
        sql("""UPDATE nd_payload_reader SET expires_at=clock_timestamp()-interval '1 second' WHERE token=:'id';
               UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp()
                 WHERE object_key=:'key';""", id=dead, key=key)
        _, port = start(stack, binary, "payload", uri, auth, payload=config | {"AUTO": "1"})
        expect(call("prepare-read", f"{key}|owner|{live}"), (200, b"PREPARED"))
        deadline = time.monotonic() + 5
        while sql("SELECT count(*) FROM nd_payload_reader WHERE token=:'id';", id=dead) != "0":
            if time.monotonic() >= deadline:
                raise AssertionError("restart did not reclaim the expired reader for a live reference")
            time.sleep(.02)
        expect(sql("SELECT token::text FROM nd_payload_reader;"), live)
        expect(call("read-prepared", f"{key}|owner|{dead}"), (409, b"REFUSED"))
        expect(call("collect", key), (409, b"REFUSED"))
        expect(exists(key), True)
        expect(call("read-prepared", f"{key}|owner|{live}"), (200, b"keep-recovery-input"))
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(sql("SELECT object_key,owner FROM nd_payload_ref;"), f"{key}|owner")
        print("DC-05/DC-28 payload subset PASS: restart reclaims crashed reader; live lease, reference and original bytes preserved")


def upload_admission_recovers_only_proven_space(binary):
    with ExitStack() as stack:
        config, exists = minio(stack)
        uri, sql = stack.enter_context(database("payload"))
        auth = secrets.token_hex(32)
        original, first = start(stack, binary, "payload", uri, auth, payload=config)
        _, second = start(stack, binary, "payload", uri, auth, payload=config)

        def call(port, operation, body):
            return request(port, f"/payload/{operation}", body, auth)

        def begin(port):
            status, response = call(port, "begin", "managed")
            expect(status, 200)
            return response.decode().split("|")

        unknown, permit = begin(first)
        with ThreadPoolExecutor(1) as worker:
            with hold_table(sql, "payload_put_gate") as blocked:
                put = worker.submit(call, first, "managed-put", f"{unknown}|{permit}|abandoned")
                blocked(1)
                expect(sql("SELECT upload_phase FROM nd_payload WHERE object_key=:'key';", key=unknown), "IN_FLIGHT")
                original.kill()
                original.wait(timeout=5)
                try:
                    put.result(timeout=5)
                except (ConnectionResetError, http.client.RemoteDisconnected):
                    pass
                else:
                    raise AssertionError("crashed PUT returned a response")

        _, first = start(stack, binary, "payload", uri, auth, payload=config)
        unissued = [begin(second)[0] for _ in range(98)]
        expect(sql("SELECT count(*) FROM nd_payload WHERE NOT cleanup_final;"), "99")
        with ThreadPoolExecutor(2) as workers:
            contenders = [workers.submit(call, first, "begin", "managed"),
                          workers.submit(call, second, "begin", "")]
            decisions = sorted((result.result() for result in contenders), key=lambda value: value[0])
        expect([decision[0] for decision in decisions], [200, 503])
        expect(decisions[1][1], b"PAYLOAD_UPLOAD_PAUSED")
        expect(sql("SELECT count(*) FROM nd_payload WHERE NOT cleanup_final;"), "100")

        def collect(key):
            sql("UPDATE nd_payload SET upload_until=clock_timestamp(),retain_until=clock_timestamp() WHERE object_key=:'key';", key=key)
            expect(call(second, "collect", key), (200, b"DELETED"))
            expect(exists(key), False)
            return sql("SELECT state,upload_phase,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key)

        expect(collect(unknown), "DELETED|IN_FLIGHT|f")
        expect(call(first, "begin", "managed"), (503, b"PAYLOAD_UPLOAD_PAUSED"))
        expect(collect(unissued[0]), "DELETED|UNCLAIMED|t")
        fresh, _ = begin(first)
        assert fresh not in {unknown, *unissued}
        expect(sql("SELECT count(*) FROM nd_payload WHERE NOT cleanup_final;"), "100")
        expect(call(second, "begin", "managed"), (503, b"PAYLOAD_UPLOAD_PAUSED"))
        print("DC-38 payload admission PASS: two processes share one cap, unresolved PUT holds capacity, proven cleanup restores one slot")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--schema-fence-only", action="store_true")
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    if args.schema_fence_only:
        interrupted_schema_upgrade(binary)
        legacy_payload_writer_fence(binary)
        raise SystemExit(0)
    run(binary)
    payload_lock_timeouts(binary)
    recovery(binary)
    recover_read_and_integrity(binary)
    interrupted_schema_upgrade(binary)
    legacy_payload_writer_fence(binary)
    reclaim_dead_readers(binary)
    upload_admission_recovers_only_proven_space(binary)
    reader_admission_budgets(binary)

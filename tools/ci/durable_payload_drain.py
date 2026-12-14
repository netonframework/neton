"""DC-41 managed payload I/O slice: real Neton HTTP, PostgreSQL and MinIO."""
import argparse
import json
import secrets
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, hold_table, request, start, stop
from durable_payload import minio, run as ordinary_payload
from durable_payload_external_closure import Minio


def reference_limits(binary, config, short):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        sql((ROOT / "neton-durable/sql/postgresql/V027__payload_io_drain.sql").read_text())
        lock, statement, idle = (250, 1500, 3500) if short else (0, 0, 0)
        sql("""
            ALTER DATABASE :"DBNAME" SET lock_timeout = :lock_ms;
            ALTER DATABASE :"DBNAME" SET statement_timeout = :stmt_ms;
            ALTER DATABASE :"DBNAME" SET idle_in_transaction_session_timeout = :idle_ms;
            CREATE FUNCTION verify_payload_limits() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF (SELECT setting FROM pg_settings WHERE name='lock_timeout') IS DISTINCT FROM TG_ARGV[0]
                   OR (SELECT setting FROM pg_settings WHERE name='statement_timeout') IS DISTINCT FROM TG_ARGV[1]
                   OR (SELECT setting FROM pg_settings WHERE name='idle_in_transaction_session_timeout') IS DISTINCT FROM TG_ARGV[2]
                THEN RAISE EXCEPTION 'Unexpected DC-42 limits on %', TG_TABLE_NAME;
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER check_upload BEFORE INSERT ON nd_payload FOR EACH ROW
                EXECUTE FUNCTION verify_payload_limits(:'lock_cap', :'upload_cap', :'idle_cap');
            CREATE TRIGGER check_reference BEFORE INSERT ON nd_payload_ref FOR EACH ROW
                EXECUTE FUNCTION verify_payload_limits(:'lock_cap', :'ref_cap', :'idle_cap');
        """, lock_ms=lock, stmt_ms=statement, idle_ms=idle, lock_cap=lock or 5000,
            upload_cap=statement or 5000, ref_cap=statement or 8000, idle_cap=idle or 15000)
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="1"))

        def call(op, body):
            return request(port, f"/payload/{op}", body, auth)

        status, body = call("begin", "managed")
        expect(status, 200)
        key, token = body.decode().split("|")
        expect(call("managed-put", f"{key}|{token}|original"), (200, b"STORED"))
        expect(call("stage", f"{key}|{token}"), (200, b"STAGED"))
        if short:
            # The fixture takes this lock after inserting the reference, before commit.
            with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM payload_attach_gate WHERE id=1 FOR UPDATE;",
                                    "payload precommit"):
                expect(call("attach", f"{key}|owner"), (503, b"PAYLOAD_LOCK_TIMEOUT"))
                expect(sql("SELECT count(*) FROM nd_payload_ref;"), "0")
                expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "STAGED")
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        expect(sql("SELECT object_key,owner FROM nd_payload_ref;"), f"{key}|owner")
        expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))


def run(binary, config, exists, timeout, reader_first):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        sql((ROOT / "neton-durable/sql/postgresql/V027__payload_io_drain.sql").read_text())
        sql("INSERT INTO fixture_payload_owner VALUES ('precut'), ('late'), ('after-restart');")
        auth = secrets.token_hex(32)

        def service():
            return start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="1"))

        process, port = service()
        _, plain = start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="0"))

        def call(op, body="", token=auth):
            return request(port, f"/payload/{op}", body, token)

        def begin():
            status, body = call("begin", "managed")
            expect(status, 200)
            return body.decode().split("|")

        key, token = begin()
        expect(call("managed-put", f"{key}|{token}|original"), (200, b"STORED"))
        expect(call("stage", f"{key}|{token}"), (200, b"STAGED"))
        expect(call("reference-bridge-check", f"{key}|precut"), (200, b"VERIFIED"))
        expect(sql("SELECT count(*) FROM nd_payload_ref;"), "0")
        if not timeout and reader_first:
            sql("""
                CREATE SEQUENCE fixture_drain_witness;
                CREATE FUNCTION fixture_drain_on_ref() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO nd_payload_io_drain(tenant,drain_id,timeout_ms,deadline)
                    VALUES (NEW.tenant,'deferred-cut',30000,clock_timestamp()+interval '30 seconds');
                    PERFORM nextval('fixture_drain_witness');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER fixture_drain_on_ref AFTER INSERT ON nd_payload_ref
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_drain_on_ref();
            """)
            for attempt, endpoint in enumerate((plain, port), 1):
                expect(request(endpoint, "/payload/attach", f"{key}|owner", auth), (409, b"REFUSED"))
                expect(sql("SELECT last_value,is_called FROM fixture_drain_witness;"), f"{attempt}|t")
                expect(sql("""
                    SELECT state,(SELECT count(*) FROM nd_payload_ref),(SELECT count(*) FROM nd_payload_io_drain)
                    FROM nd_payload WHERE object_key=:'key';
                """, key=key), "STAGED|0|0")
            sql("DROP TRIGGER fixture_drain_on_ref ON nd_payload_ref; DROP FUNCTION fixture_drain_on_ref(); "
                "DROP SEQUENCE fixture_drain_witness;")
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        pending, pending_token = begin()
        unused, unused_token = begin()
        read_token = str(uuid.uuid4())
        prepared = str(uuid.uuid4())
        expired = str(uuid.uuid4())
        expect(call("prepare-read", f"{key}|owner|{expired}"), (200, b"PREPARED"))
        sql("UPDATE nd_payload_reader SET expires_at=clock_timestamp()-interval '1 second' WHERE token=:'token';", token=expired)
        read_args = f"{key}|owner|{read_token}"
        plan = "cutover"
        duration = 750 if timeout else 30_000
        start_args = f"{plan}|{duration}"

        with ThreadPoolExecutor(max_workers=3) as pool:
            with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM fixture_payload_owner WHERE id='late' FOR UPDATE;",
                                    "ordinary catalog owner") as owner_lock:
                ordinary = pool.submit(request, plain, "/payload/attach", f"{key}|late", auth)
                owner_lock(1)
                expect(call("io-drain/start", start_args), (409, b"REFUSED"))
                expect(sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")
            expect(ordinary.result(), (200, b"ATTACHED"))
            expect(request(plain, "/payload/detach", f"{key}|late", auth), (200, b"DETACHED"))
            with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM fixture_payload_owner WHERE id='precut' FOR UPDATE;",
                                    "payload application owner") as owner_lock:
                blocked_ref = pool.submit(call, "attach", f"{key}|precut")
                owner_lock(1)
                expect(call("io-drain/start", start_args), (409, b"REFUSED"))
                expect(sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")
            expect(blocked_ref.result(), (200, b"ATTACHED"))
            expect(call("detach", f"{key}|precut"), (200, b"DETACHED"))
            with hold_table(sql, "payload_attach_gate") as attaching:
                reference = pool.submit(call, "attach", f"{key}|precut")
                attaching(1)
                expect(call("io-drain/start", start_args), (409, b"REFUSED"))
                expect(sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")
            expect(reference.result(), (200, b"ATTACHED"))
            with ExitStack() as upload_gate, ExitStack() as read_gate:
                writing = upload_gate.enter_context(hold_table(sql, "payload_put_gate"))
                upload = pool.submit(call, "managed-put", f"{pending}|{pending_token}|accepted-before-cutoff")
                writing(1)
                reading = read_gate.enter_context(hold_table(sql, "payload_read_gate"))
                reader = pool.submit(call, "read", read_args)
                reading(1)
                with hold_table(sql, "payload_renew_gate") as renewing:
                    renewal = pool.submit(call, "renew-read", f"{key}|owner|{uuid.uuid4()}")
                    renewing(1)
                    expect(call("io-drain/start", start_args, None), (401, b"unauthorized"))
                    expect(call("io-drain/start", start_args), (200, b"WAITING"))
                    expect(call("attach", f"{key}|late"), (409, b"REFUSED"))
                    expect(call("detach", f"{key}|precut"), (409, b"REFUSED"))
                    expect(sql("SELECT string_agg(owner,',' ORDER BY owner) FROM nd_payload_ref;"), "owner,precut")
                    cutoff = sql("SELECT deadline FROM nd_payload_io_drain;")
                expect(renewal.result(), (409, b"REFUSED"))
                if timeout:
                    end = time.monotonic() + 5
                    while call("io-drain/status", plan) != (200, b"DEADLINE_EXCEEDED"):
                        if time.monotonic() >= end:
                            raise AssertionError("The original drain deadline did not elapse")
                        time.sleep(.025)
                elif reader_first:
                    read_gate.close()
                    expect(reader.result(), (200, b"original"))
                    # The capability expiry says nothing about the PUT that already started.
                    sql("UPDATE nd_payload SET upload_until=clock_timestamp() WHERE object_key=:'key';", key=pending)
                    expect(call("io-drain/status", plan), (200, b"WAITING"))
                else:
                    upload_gate.close()
                    expect(upload.result(), (200, b"STORED"))
                    expect(call("io-drain/status", plan), (200, b"WAITING"))
                read_gate.close()
                upload_gate.close()
                expect(reader.result(), (409, b"REFUSED") if timeout else (200, b"original"))
                expect(sql("SELECT token::text FROM nd_payload_reader;"), expired)
                expect(upload.result(), (200, b"STORED"))

        outcome = (200, b"DEADLINE_EXCEEDED" if timeout else b"QUIESCENT")
        expect(exists(pending), True)
        expect(exists(unused), False)
        expect(sql("SELECT upload_phase FROM nd_payload WHERE object_key=:'key';", key=pending), "SETTLED")
        expect(call("io-drain/status", plan), outcome)
        stop(process)
        _, port = service()
        expect(call("io-drain/start", start_args), outcome)
        expect(sql("SELECT deadline FROM nd_payload_io_drain;"), cutoff)
        expect(call("io-drain/start", f"{plan}|{duration + 1}"), (409, b"REFUSED"))
        expect(call("io-drain/start", f"other|{duration}"), (409, b"REFUSED"))
        expect(call("begin", "managed"), (503, b"PAYLOAD_UPLOAD_PAUSED"))
        expect(call("managed-put", f"{unused}|{unused_token}|forbidden"), (409, b"REFUSED"))
        expect(call("managed-put", f"{pending}|{pending_token}|replay"), (409, b"REFUSED"))
        expect(call("stage", f"{pending}|{pending_token}"), (409, b"REFUSED"))
        sql("UPDATE nd_payload SET retain_until=clock_timestamp(),upload_until=clock_timestamp() WHERE object_key=:'key';",
            key=pending)
        scheduled = sql("SELECT next_cleanup_at FROM nd_payload WHERE object_key=:'key';", key=pending)
        expect(call("sweep"), (200, b"0"))
        expect(sql("SELECT next_cleanup_at FROM nd_payload WHERE object_key=:'key';", key=pending), scheduled)
        expect(call("collect", pending), (409, b"REFUSED"))
        expect(call("attach", f"{key}|after-restart"), (409, b"REFUSED"))
        with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM fixture_payload_owner WHERE id='late' FOR UPDATE;",
                                "sealed ordinary catalog owner"):
            expect(request(plain, "/payload/attach", f"{key}|late", auth), (409, b"REFUSED"))
        expect(request(plain, "/payload/detach", f"{key}|owner", auth), (409, b"REFUSED"))
        print("DC-54 shared payload fence PASS: ordinary and managed writers share the original drain before owner locks")
        expect(call("detach", f"{key}|owner"), (409, b"REFUSED"))
        expect(sql("SELECT string_agg(owner,',' ORDER BY owner) FROM nd_payload_ref;"), "owner,precut")
        expect(exists(pending), True)
        expect(call("read", f"{key}|owner|{uuid.uuid4()}"), (409, b"REFUSED"))
        expect(call("prepare-read", f"{key}|owner|{prepared}"), (409, b"REFUSED"))
        expect(exists(unused), False)
        expect(sql("SELECT token::text FROM nd_payload_reader;"), expired)
        print(f"DC-41 payload PASS: {outcome[1].decode()} survives restart; no new references, reads, PUTs or sweep writes")


def delete_drain(binary, config, exists, crashed):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        sql((ROOT / "neton-durable/sql/postgresql/V027__payload_io_drain.sql").read_text())
        auth = secrets.token_hex(32)
        def service():
            return start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="1"))

        process, port = service()
        def call(op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        status, body = call("begin", "managed")
        expect(status, 200)
        key, token = body.decode().split("|")
        expect(call("managed-put", f"{key}|{token}|to-delete"), (200, b"STORED"))
        sql("UPDATE nd_payload SET upload_until=clock_timestamp(),retain_until=clock_timestamp() WHERE object_key=:'key';", key=key)
        plan = f"delete|{3000 if crashed else 30000}"
        with ThreadPoolExecutor(1) as pool:
            with hold_table(sql, "payload_delete_gate") as blocked:
                pending = pool.submit(call, "collect", key)
                blocked(1)
                expect(exists(key), False)
                expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "RETIRING")
                expect(call("collect", key), (409, b"REFUSED"))
                expect(call("io-drain/start", plan), (200, b"WAITING"))
                expect(call("collect", key), (409, b"REFUSED"))
                if crashed:
                    process.kill()
                    process.wait(timeout=5)
            if crashed:
                try:
                    pending.result(timeout=5)
                except OSError:
                    pass
                else:
                    raise AssertionError("killed worker unexpectedly confirmed DELETE")
            else:
                expect(pending.result(), (200, b"DELETED"))
                expect(call("io-drain/status", "delete"), (200, b"QUIESCENT"))
                expect(sql("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key), "DELETED|t")
                stop(process)

        _, port = service()
        if crashed:
            end = time.monotonic() + 6
            while (outcome := call("io-drain/start", plan)) == (200, b"WAITING"):
                if time.monotonic() >= end:
                    raise AssertionError("DELETE drain deadline did not elapse")
                time.sleep(.025)
            expect(outcome, (200, b"DEADLINE_EXCEEDED"))
            expect(sql("SELECT state,cleanup_final FROM nd_payload WHERE object_key=:'key';", key=key), "RETIRING|f")
        else:
            expect(call("io-drain/start", plan), (200, b"QUIESCENT"))
        expect(call("collect", key), (409, b"REFUSED"))
        print(f"DC-41 managed DELETE PASS: {'no quiescence after worker crash' if crashed else 'waits for durable settlement'}")


def late_integrity_result(binary, config, overwrite):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        sql((ROOT / "neton-durable/sql/postgresql/V027__payload_io_drain.sql").read_text())
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="1"))

        def call(op, body):
            return request(port, f"/payload/{op}", body, auth)

        def corrupt_staged_payload():
            status, body = call("begin", "managed")
            expect(status, 200)
            key, token = body.decode().split("|")
            expect(call("managed-put", f"{key}|{token}|original"), (200, b"STORED"))
            expect(call("stage", f"{key}|{token}"), (200, b"STAGED"))
            expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
            overwrite(key, b"corrupt contents after staged digest")
            return key

        open_key = corrupt_staged_payload()
        expect(call("read", f"{open_key}|owner|{uuid.uuid4()}"), (503, b"PAYLOAD_UNAVAILABLE:DIGEST_MISMATCH"))
        expect(sql("SELECT integrity_problem FROM nd_payload WHERE object_key=:'key';", key=open_key), "DIGEST_MISMATCH")
        key = corrupt_staged_payload()
        reader = str(uuid.uuid4())
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_read_gate") as reading:
                pending = pool.submit(call, "read", f"{key}|owner|{reader}")
                reading(1)
                sql("UPDATE nd_payload_reader SET expires_at=clock_timestamp() WHERE token=:'token';", token=reader)
                expect(call("io-drain/start", "late-verification|30000"), (200, b"QUIESCENT"))
            expect(pending.result(), (503, b"PAYLOAD_UNAVAILABLE:DIGEST_MISMATCH"))
        expect(sql("SELECT coalesce(integrity_problem,'unchanged') FROM nd_payload WHERE object_key=:'key';", key=key),
               "unchanged")
        expect(call("io-drain/status", "late-verification"), (200, b"QUIESCENT"))
        print("DC-41 late integrity result PASS: corrupt bytes rejected without mutating the drained catalog")


def read_commit_crosses_cutoff(binary, config):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        sql((ROOT / "neton-durable/sql/postgresql/V027__payload_io_drain.sql").read_text())
        sql("""
            CREATE FUNCTION delay_reader_release_commit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM id FROM payload_attach_gate WHERE id=1 FOR UPDATE; RETURN OLD; END $$;
            CREATE CONSTRAINT TRIGGER delay_reader_release_commit AFTER DELETE ON nd_payload_reader
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION delay_reader_release_commit();
        """)
        auth = secrets.token_hex(32)
        _, port = start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="1"))

        def call(op, body):
            return request(port, f"/payload/{op}", body, auth)

        status, body = call("begin", "managed")
        expect(status, 200)
        key, token = body.decode().split("|")
        expect(call("managed-put", f"{key}|{token}|original"), (200, b"STORED"))
        expect(call("stage", f"{key}|{token}"), (200, b"STAGED"))
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_attach_gate") as committing:
                with hold_table(sql, "payload_read_gate") as reading:
                    pending = pool.submit(call, "read", f"{key}|owner|{uuid.uuid4()}")
                    reading(1)
                    expect(call("io-drain/start", "commit-cutoff|2000"), (200, b"WAITING"))
                committing(1)
                expect(call("io-drain/status", "commit-cutoff"), (200, b"WAITING"))
                end = time.monotonic() + 5
                while call("io-drain/status", "commit-cutoff") != (200, b"DEADLINE_EXCEEDED"):
                    if time.monotonic() >= end:
                        raise AssertionError("The drain deadline did not expire during reader release commit")
                    time.sleep(.02)
            expect(pending.result(), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        print("DC-41 read commit PASS: expired delivery rejected after successful reader release")


def external_admission_excludes_managed_drain(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        store = Minio(stack, Path(stack.enter_context(TemporaryDirectory())))
        access, secret = store.credentials
        config = dict(ENDPOINT=f"http://127.0.0.1:{store.port}", BUCKET="neton-payload-proof",
                      ACCESS=access, SECRET=secret)
        for migration in ("V027__payload_io_drain.sql", "V038__payload_external_upload_closure.sql",
                          "V040__payload_multipart_fence.sql", "V041__payload_multipart_part_receipts.sql",
                          "V042__payload_direct_owner.sql", "V043__payload_external_drain_exclusion.sql"):
            sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        sql("""
            CREATE FUNCTION hold_external_reservation() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM id FROM payload_attach_gate WHERE id=1 FOR UPDATE; RETURN NEW; END $$;
            CREATE TRIGGER hold_external_reservation AFTER INSERT ON nd_payload
                FOR EACH ROW WHEN (NEW.upload_phase='EXTERNAL_RESERVED')
                EXECUTE FUNCTION hold_external_reservation();
        """)
        auth = secrets.token_hex(32)
        _, managed = start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="1"))
        external_config = dict(config, DIRECT="1", DIRECT_TENANT="local", MULTIPART="1")
        external_process, external = start(stack, binary, "payload", uri, auth, payload=external_config)

        def call(port, op, body=""):
            return request(port, f"/payload/{op}", body, auth)

        def assert_closed():
            for operation in ("direct-begin", "multipart-begin"):
                expect(call(external, operation), (503, b"PAYLOAD_UPLOAD_PAUSED"))

        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_attach_gate") as writing:
                pending = pool.submit(call, external, "direct-begin")
                writing(1)
                expect(sql("SELECT count(*) FROM nd_payload;"), "0")
                expect(call(managed, "io-drain/start", "external-fence|30000"), (409, b"REFUSED"))
                expect(sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")
            status, handle = pending.result()
        expect(status, 200)
        key, _ = handle.decode().split("|")
        sql("""
            CREATE TABLE drain_admission_effect(id integer);
            CREATE FUNCTION record_admission() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN INSERT INTO drain_admission_effect VALUES (1); RETURN NULL; END $$;
            CREATE TRIGGER record_admission BEFORE INSERT ON nd_payload_io_drain
                FOR EACH STATEMENT EXECUTE FUNCTION record_admission();
        """)
        expect(call(managed, "io-drain/start", "external-fence|30000"), (409, b"REFUSED"))
        expect(sql("SELECT upload_phase FROM nd_payload WHERE object_key=:'key';", key=key), "EXTERNAL_RESERVED")
        sql("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=key)
        expect(call(managed, "io-drain/start", "external-fence|30000"), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM drain_admission_effect;"), "0")
        expect(call(external, "direct-collect", key), (200, b"COLLECTED"))

        # Compete with an already acquired but not yet committed drain gate.
        sql("""
            CREATE FUNCTION hold_payload_drain() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM id FROM payload_attach_gate WHERE id=1 FOR UPDATE; RETURN NEW; END $$;
            CREATE TRIGGER hold_payload_drain AFTER INSERT ON nd_payload_io_drain
                FOR EACH ROW EXECUTE FUNCTION hold_payload_drain();
        """)
        with ThreadPoolExecutor(max_workers=1) as pool:
            with hold_table(sql, "payload_attach_gate") as draining:
                pending = pool.submit(call, managed, "io-drain/start", "external-fence|30000")
                draining(1)
                expect(sql("SELECT count(*) FROM nd_payload_io_drain;"), "0")
                assert_closed()
            expect(pending.result(), (200, b"QUIESCENT"))
        cutoff = sql("SELECT deadline FROM nd_payload_io_drain;")
        sql("""
            CREATE SEQUENCE drain_replay_attempt;
            CREATE FUNCTION observe_drain_replay() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('drain_replay_attempt'); RETURN NEW; END $$;
            CREATE TRIGGER observe_replay BEFORE INSERT ON nd_payload_io_drain
                FOR EACH ROW EXECUTE FUNCTION observe_drain_replay();
        """)
        expect(call(managed, "io-drain/start", "external-fence|30000"), (200, b"QUIESCENT"))
        for mismatch in ("other-fence|30000", "external-fence|31000"):
            expect(call(managed, "io-drain/start", mismatch), (409, b"REFUSED"))
        expect(sql("SELECT deadline FROM nd_payload_io_drain;"), cutoff)
        expect(sql("SELECT is_called FROM drain_replay_attempt;"), "f")
        expect(sql("SELECT count(*) FROM drain_admission_effect;"), "1")
        stop(external_process)
        _, external = start(stack, binary, "payload", uri, auth, payload=external_config)
        assert_closed()
        expect(call(managed, "io-drain/status", "external-fence"), (200, b"QUIESCENT"))
        expect(sql("SELECT count(*) FROM nd_payload WHERE NOT cleanup_final;"), "0")
        uploads = store.aws("list-multipart-uploads", check=True).stdout
        expect(json.loads(uploads or "{}").get("Uploads", []), [])
        print("DC-41 external profile exclusion PASS: both commit orders preserve the original side of the drain fence")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    ordinary_payload(binary)
    with ExitStack() as stack:
        config, exists, overwrite = minio(stack, fault_writer=True)
        for short in (True, False):
            reference_limits(binary, config, short)
        print("DC-42 payload limits PASS: host bounds, default caps, rollback and same-key retry")
        external_admission_excludes_managed_drain(binary)
        read_commit_crosses_cutoff(binary, config)
        late_integrity_result(binary, config, overwrite)
        for timeout, reader_first in ((False, True), (False, False), (True, True)):
            run(binary, config, exists, timeout, reader_first)
        for crashed in (False, True):
            delete_drain(binary, config, exists, crashed)

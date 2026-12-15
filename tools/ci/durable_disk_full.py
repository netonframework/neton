"""DC-18: real PostgreSQL ENOSPC on an isolated Darwin tablespace.

Run with the durable-dc03 binary and hdiutil, initdb, pg_ctl, psql, minio and aws on PATH.
The receiver must map SQLSTATE 53100 to 503 STORAGE_PAUSED:DISK_FULL and
emit DURABLE_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100.
No existing database is used.
"""

import argparse
import errno
import hashlib
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_control import timer_integrity
from durable_outbox_copy import wait_for
from durable_outbox_drain import hold_receipt
from durable_payload import minio
from durable_payload_external_closure import Minio
from durable_payload_joint_drain import run as run_joint_drain
from saga_recovery_capacity import process_log
from serial_saga_runtime import install as install_serial_saga


MIB = 1024 * 1024
IMAGE_MIB = 32
PAUSED = (503, b"STORAGE_PAUSED:DISK_FULL")
ADMIN = "dc18_fixture"
TABLESPACE = "dc18_disk"
ANSI = re.compile(r"\x1b\[[0-9;]*m")


def command(*args, **kwargs):
    return subprocess.run(args, check=True, timeout=60, **kwargs)


@contextmanager
def disk_image():
    work = Path(tempfile.mkdtemp(prefix="neton-dc18-image-")).resolve()
    image, mount = work / "dc18.dmg", work / "volume"
    try:
        if shutil.disk_usage(work).free < 512 * MIB:
            raise RuntimeError("insufficient host headroom for the bounded image and scratch cluster")
        mount.mkdir()
        command("hdiutil", "create", "-size", f"{IMAGE_MIB}m", "-fs", "HFS+",
                "-volname", "Neton DC18", "-type", "UDIF", "-nospotlight", image)
        command("hdiutil", "attach", "-nobrowse", "-owners", "on", "-mountpoint", mount, image)
        assert mount.is_mount() and mount.stat().st_dev != work.stat().st_dev, f"not an isolated mount: {mount}"
        capacity = os.statvfs(mount)
        assert 0 < capacity.f_blocks * capacity.f_frsize <= IMAGE_MIB * MIB
        tablespace = mount / "tablespace"
        tablespace.mkdir(mode=0o700)
        yield mount, tablespace
    finally:
        if mount.is_mount():
            try:
                command("hdiutil", "detach", mount)
            except (subprocess.SubprocessError, OSError):
                print(f"Detach failed; preserved fixture at {work}", file=sys.stderr)
                raise
        if mount.is_mount():
            raise RuntimeError(f"image is still mounted; preserved fixture at {work}")
        shutil.rmtree(work)


@contextmanager
def scratch_postgres(work, *, statement_stats=False):
    data, log = work / "pgdata", work / "postgres.log"
    password = secrets.token_hex(32)
    pwfile = work / "pg-password"
    with os.fdopen(os.open(pwfile, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as out:
        out.write(password + "\n")
    env = {k: v for k, v in os.environ.items() if not k.startswith("PG")}
    env["LC_ALL"] = "C"
    try:
        command("initdb", "-D", data, "-U", ADMIN, "--auth=scram-sha-256",
                "--locale=C", "--encoding=UTF8", f"--pwfile={pwfile}", env=env,
                stdout=subprocess.DEVNULL)
    finally:
        pwfile.unlink()
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    env.update(PGHOST="127.0.0.1", PGPORT=str(port), PGUSER=ADMIN,
               PGPASSWORD=password, PGCONNECT_TIMEOUT="5")
    options = (f"-h 127.0.0.1 -p {port} -c unix_socket_directories='' "
               "-c log_error_verbosity=verbose -c lc_messages=C -c autovacuum=off")
    if statement_stats:
        options += " -c shared_preload_libraries=pg_stat_statements -c pg_stat_statements.track=top"
    try:
        command("pg_ctl", "-D", data, "-l", log, "-o", options, "-w", "-t", "20", "start", env=env)
        reported = command("psql", "-XAtw", "-d", "postgres", "-c", "SHOW data_directory",
                           env=env, text=True, capture_output=True).stdout.strip()
        expect(Path(reported).resolve(strict=True), data.resolve(strict=True))
        with patch.dict(os.environ, env, clear=True):
            if statement_stats:
                command("psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", "template1",
                        "-c", "CREATE EXTENSION pg_stat_statements")
            yield log
    finally:
        if (data / "postmaster.pid").exists():
            command("pg_ctl", "-D", data, "-m", "fast", "-w", "-t", "20", "stop", env=env)


def fill_image(mount, filler, page_size):
    # Use real writes, not truncation/sparse allocation. The exclusive file is on
    # the verified mounted device and the loop has an independent hard byte cap.
    assert mount.is_mount() and filler.parent == mount
    budget = IMAGE_MIB * MIB
    chunk = b"x" * MIB
    step = MIB
    block = os.statvfs(mount).f_frsize
    with filler.open("xb", buffering=0) as out:
        expect(os.fstat(out.fileno()).st_dev, mount.stat().st_dev)
        written = 0
        while written < budget:
            try:
                count = out.write(chunk[:min(step, budget - written)])
            except OSError as error:
                if error.errno != errno.ENOSPC:
                    raise
                if step == block:
                    break
                step = block
            else:
                assert count and count > 0, "no progress writing the bounded image"
                written += count
        else:
            raise AssertionError("bounded image did not report ENOSPC")
        os.fsync(out.fileno())
    free = os.statvfs(mount)
    assert free.f_bavail * free.f_frsize < page_size, "image still has room for a PostgreSQL page"


def run_receiver(binary, work, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        sql("""
            ALTER TABLE ledger ADD COLUMN padding text;
            ALTER TABLE ledger ALTER COLUMN padding SET STORAGE PLAIN;
            UPDATE ledger SET padding=repeat('x',6500);
            ALTER TABLE ledger SET TABLESPACE dc18_disk;
            ALTER INDEX ledger_pkey SET TABLESPACE dc18_disk;
            VACUUM FULL ledger;
            CHECKPOINT;
        """)
        relation, heap_bytes, page_bytes = sql("""
            SELECT pg_relation_filepath('ledger'), pg_relation_size('ledger'), current_setting('block_size');
        """).split("|")
        assert relation.startswith("pg_tblspc/"), relation
        data_dir = Path(sql("SHOW data_directory"))
        physical = (data_dir / relation).resolve(strict=True)
        assert physical.is_relative_to(tablespace) and physical.stat().st_dev == mount.stat().st_dev, physical
        expect(int(heap_bytes), int(page_bytes))
        expect(sql("""
            SELECT string_agg(c.relname, ',' ORDER BY c.relname)
            FROM pg_class c JOIN pg_tablespace t ON t.oid=c.reltablespace
            WHERE t.spcname='dc18_disk';
        """), "ledger,ledger_pkey")

        token = secrets.token_hex(32)
        expiry = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint + 600;"))
        message = "dc18-disk-full"
        identity = {
            "protocolVersion": 1, "namespace": "dc03", "tenant": "local", "source": "orders",
            "target": "ledger", "messageId": message, "invocationId": message,
            "requestDigest": hashlib.sha256(b"credit:v1:7").hexdigest(),
        }
        body = json.dumps({"identity": identity, "amount": 7, "expiresAt": expiry}).encode()
        with patch.object(tempfile, "tempdir", str(work)):
            _, port = start(stack, binary, "receiver", uri, token)
        app_log, = work.glob("*/process.log")
        sender_uri, sender_sql = stack.enter_context(database("sender"))
        observations = []

        class ObserveDelivery(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                if self.path != "/receive" or self.headers.get("Authorization") != "Bearer " + token:
                    self.send_error(400)
                    return
                wire = self.rfile.read(int(self.headers["Content-Length"]))
                status, response = request(port, "/receive", wire, token)
                # Observe and forward the real receiver response without changing its status or body.
                observations.append((wire, status, response))
                self.send_response(status)
                self.send_header("Content-Length", str(len(response)))
                self.end_headers()
                self.wfile.write(response)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), ObserveDelivery))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(relay.shutdown)
        sender, sender_port = start(stack, binary, "sender", sender_uri, token, relay_port=relay.server_port)
        expect(request(sender_port, "/produce", body, token), (200, b"READY"))
        expect(sender_sql("SELECT message_id,state,attempts,receipt IS NULL FROM outbox;"), f"{message}|READY|0|t")
        expect(sender_sql("SELECT wire FROM outbox;").encode(), body)
        expect(observations, [])

        outbox_uri, outbox = stack.enter_context(database("outbox"))
        outbox("""
            ALTER TABLE nd_outbox ADD COLUMN padding text;
            ALTER TABLE nd_outbox ALTER COLUMN padding SET STORAGE PLAIN;
            ALTER TABLE nd_outbox ALTER COLUMN padding SET DEFAULT repeat('o',6500);
            ALTER TABLE nd_outbox SET TABLESPACE dc18_disk;
        """)
        outbox_process, outbox_port = start(stack, binary, "outbox", outbox_uri, token)
        def produce(key, endpoint="join"):
            envelope = json.dumps({"key": key, "payload": "7", "deadline": expiry})
            return request(outbox_port, f"/outbox/{endpoint}", envelope, token)
        expect(produce("seed")[0], 200)
        outbox("VACUUM FULL nd_outbox; CHECKPOINT;")
        outbox_relation, outbox_bytes = outbox("""
            SELECT pg_relation_filepath('nd_outbox'),pg_relation_size('nd_outbox');
        """).split("|")
        outbox_heap = (Path(outbox("SHOW data_directory")) / outbox_relation).resolve(strict=True)
        assert outbox_heap.is_relative_to(tablespace) and outbox_heap.stat().st_dev == mount.stat().st_dev
        expect(int(outbox_bytes), int(page_bytes))

        filler = mount / "dc18-enospc-filler"
        fill_image(mount, filler, int(page_bytes))
        offset = pg_log.stat().st_size
        log_offset = app_log.stat().st_size
        expect(request(sender_port, "/recover", b"", token), (200, b"UNKNOWN"))
        expect(sender_sql("SELECT message_id,state,attempts,receipt IS NULL FROM outbox;"), f"{message}|UNKNOWN|1|t")
        expect(produce("original"), PAUSED)
        counts = """SELECT (SELECT count(*) FROM outbox_fixture_business),
                           (SELECT count(*) FROM nd_submission),(SELECT count(*) FROM nd_outbox);"""
        expect(outbox(counts), "1|1|1")
        assert "DURABLE_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100" in process_log(outbox_process.pid)
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        for exhausted in (relation, outbox_relation):
            assert any("ERROR:" in line and "53100:" in line and exhausted in line
                       and "No space left on device" in line for line in errors.splitlines()), errors
        expect(sql("SELECT balance,applies FROM ledger;"), "0|0")
        expect(sql("SELECT count(*) FROM nd_dc03_inbox;"), "0")
        expect(request(port, "/lookup", body, token), (404, b"UNKNOWN"))
        print("DC-18: PostgreSQL 53100 extending the ledger; receiver rolled back and sender stayed UNKNOWN")
        expect(observations, [(body, *PAUSED)])
        diagnostic = "DURABLE_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100"
        deadline = time.monotonic() + 3
        with app_log.open("rb") as log:
            log.seek(log_offset)
            while True:
                warnings = ANSI.sub("", log.read().decode(errors="replace"))
                if diagnostic in warnings:
                    break
                if time.monotonic() >= deadline:
                    raise AssertionError(f"missing pause diagnostic {diagnostic!r}: {warnings}")
                log.seek(log_offset)
                time.sleep(.02)

        stop(sender)
        filler.unlink()
        first_submission = produce("original")
        expect(first_submission[0], 200)
        expect(produce("original", endpoint="submit"), first_submission)
        expect(outbox(counts), "2|2|2")
        expect(outbox("SELECT delivery_state, attempts FROM nd_outbox WHERE operation_id=:'id'::uuid;",
                      id=first_submission[1].decode()), "READY|0")
        print("DC-18 Outbox disk-full PASS: joined business write, submission key and event commit once after recovery")
        _, sender_port = start(stack, binary, "sender", sender_uri, token, relay_port=relay.server_port)
        expect(sender_sql("SELECT message_id,state,attempts,receipt IS NULL FROM outbox;"), f"{message}|UNKNOWN|1|t")
        expect(request(sender_port, "/recover", b"", token), (200, b"HANDED_OFF"))
        expect(len(observations), 2)
        retry_wire, status, receipt = observations[1]
        expect(retry_wire, body)
        expect(status, 200)
        receipt_id = sql("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';", id=message)
        assert receipt_id, "successful retry has no independently visible receipt"
        expect(sender_sql("SELECT message_id,state,attempts,receipt FROM outbox;"), f"{message}|HANDED_OFF|2|{receipt_id}")
        expect(sender_sql("SELECT message_id,amount FROM orders;"), f"{message}|7")
        expect(request(sender_port, "/recover", b"", token), (200, b"IDLE"))
        expect(len(observations), 2)
        expect(json.loads(receipt), {"identity": identity, "receiptId": receipt_id,
                                    "state": "SUCCEEDED", "resultVersion": 1})
        expect(request(port, "/lookup", body, token), (200, receipt))
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")


def restrict_empty_table(sql, table, mount, tablespace):
    sql('ALTER TABLE :"table" SET TABLESPACE dc18_disk;\nCHECKPOINT;', table=table)
    relation, size, block = sql("""
        SELECT pg_relation_filepath(:'table'),pg_relation_size(:'table'),current_setting('block_size');
    """, table=table).split("|")
    heap = (Path(sql("SHOW data_directory")) / relation).resolve(strict=True)
    assert heap.is_relative_to(tablespace) and heap.stat().st_dev == mount.stat().st_dev
    expect(int(size), 0)
    return relation, int(block)


def run_result(binary, mount, tablespace, pg_log, settlement=False, dispatch_state=None, admission=False,
               audited=False):
    assert not audited or (dispatch_state == "CONFIRMED" and not settlement and not admission)
    with ExitStack() as stack:
        sender_uri, sender = stack.enter_context(database("outbox"))
        receiver_uri, receiver = stack.enter_context(database("receiver"))
        for migration in ("V032__async_result_outbox.sql", "V033__async_result_failure.sql",
                          "V037__callback_inbox_trace.sql"):
            receiver((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        receiver("""
            CREATE TABLE receipt_gate(id integer PRIMARY KEY);
            INSERT INTO receipt_gate VALUES (1);
        """)
        if admission or audited:
            for migration in ("V044__async_inbox_result_binding.sql", "V045__async_inbox_result_terminal_fence.sql",
                              "V048__async_result_reservation_capacity.sql"):
                receiver((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        if audited:
            receiver((ROOT / "neton-durable/sql/postgresql/V047__async_result_recovery_audit.sql").read_text())
        if admission:
            receiver("""
                CREATE TABLE fixture_result_binding(receipt_id uuid NOT NULL);
                CREATE FUNCTION fixture_result_binding() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_result_binding VALUES (NEW.receipt_id);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fixture_result_binding AFTER UPDATE OF result_operation_id ON nd_async_inbox
                    FOR EACH ROW WHEN (OLD.result_operation_id IS NULL AND NEW.result_operation_id IS NOT NULL)
                    EXECUTE FUNCTION fixture_result_binding();
            """)
            relation, block = restrict_empty_table(receiver, "fixture_result_binding", mount, tablespace)
        elif dispatch_state:
            receiver(f"""
                CREATE TABLE fixture_result_write(receipt_id uuid NOT NULL);
                CREATE FUNCTION fixture_record_result_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_result_write VALUES (NEW.receipt_id);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fixture_result_write AFTER UPDATE OF state ON nd_async_result_outbox
                    FOR EACH ROW WHEN (NEW.state = '{dispatch_state}') EXECUTE FUNCTION fixture_record_result_write();
            """)
            relation, block = restrict_empty_table(receiver, "fixture_result_write", mount, tablespace)
        else:
            relation, block = (restrict_empty_table(sender, "nd_remote_result", mount, tablespace) if settlement else
                               restrict_empty_table(receiver, "nd_async_result_outbox", mount, tablespace))
        auth, push = secrets.token_hex(32), secrets.token_hex(32)
        expiry = int(receiver("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="disk-result", invocationId="disk-result",
                        requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
        with patch.dict(os.environ, {"DC03_RESULT_PEER_LEDGER": "http://127.0.0.1:1",
                                     "DC03_RESULT_PEER_AUDIT": "http://127.0.0.1:1",
                                     "DC03_RESULT_PUSH_TOKEN_LEDGER": push}):
            sender_process, sender_port = start(stack, binary, "outbox", sender_uri, auth)
        plan = json.dumps(dict(key="disk-result", retentionUntil=expiry + 600,
                               targets=[dict(identity=identity, acceptUntil=expiry)]))
        status, operation = request(sender_port, "/outbox/results/register", plan, auth)
        expect(status, 200)
        receiver_config = {
            "DC03_ASYNC_RESULT_URL": f"http://127.0.0.1:{sender_port}/outbox/results/observe",
            "DC03_ASYNC_RESULT_TOKEN": push, "DC03_ASYNC_RESULT_OPERATION": operation.decode(),
            "DC03_ASYNC_RESULT_DEADLINE": str(expiry + 600),
            "DC03_ASYNC_RESERVE_RESULT": "1" if admission or audited else "0",
        }
        operator = secrets.token_hex(32)
        if audited:
            receiver_config.update(
                DC03_ASYNC_RESULT_STATUS_TOKEN=operator,
                DC03_ASYNC_RESULT_PROOF_URL=f"http://127.0.0.1:{sender_port}/outbox/results/proof",
            )
        def boot_receiver():
            with patch.dict(os.environ, receiver_config):
                return start(stack, binary, "receiver", receiver_uri, auth, async_inbox=True)
        worker, receiver_port = boot_receiver()
        fill = mount / "dc18-enospc-result"
        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        envelope = json.dumps(dict(identity=identity, amount=7, expiresAt=expiry))
        status, receipt_body = request(receiver_port, "/async/accept", envelope, auth)
        if admission:
            expect((status, receipt_body), PAUSED)
            wait_for(lambda: process_log(worker.pid), lambda log: "ASYNC_ADMISSION_PAUSED reason=DISK_FULL" in log,
                     "physical RESULT reservation exhaustion is reported at admission")
            with pg_log.open("rb") as log:
                log.seek(offset)
                errors = log.read().decode(errors="replace")
            assert any("53100:" in line and relation in line and "No space left on device" in line
                       for line in errors.splitlines()), errors
            expect(request(receiver_port, "/async/result", envelope, auth), (404, b"UNKNOWN"))
            for table in ("nd_async_inbox", "nd_async_result_outbox", "fixture_result_binding"):
                expect(receiver(f"SELECT count(*) FROM {table};"), "0")
            expect(sender("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(receiver("SELECT balance,applies FROM ledger;"), "0|0")
            stop(worker)
            fill.unlink()
            _, receiver_port = boot_receiver()
            status, accepted = request(receiver_port, "/async/accept", envelope, auth)
            expect(status, 202)
            receipt = json.loads(accepted)["receiptId"]
            wait_for(lambda: receiver("SELECT state,attempts FROM nd_async_result_outbox;"),
                     lambda state: state == "CONFIRMED|1", "the original admission and RESULT complete exactly once")
            expect(sender("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            expect(receiver("SELECT receipt_id FROM fixture_result_binding;"), receipt)
            expect(receiver("SELECT receipt_id,result_operation_id,result_send_until FROM nd_async_inbox;"),
                   f"{receipt}|{operation.decode()}|{expiry + 600}")
            replay_status, replay = request(receiver_port, "/async/accept", envelope, auth)
            expect(replay_status, 200)
            expect(json.loads(replay)["receiptId"], receipt)
            expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
            print("DC-18 RESULT reservation disk-full PASS: no false acceptance; original key and binding recover once")
            return
        expect(status, 202)
        receipt = json.loads(receipt_body)["receiptId"]
        process, signal = (sender_process, "RESULT_SETTLEMENT_PAUSED") if settlement else (worker, "ASYNC_INBOX_STORAGE_PAUSED")
        if dispatch_state:
            signal = "ASYNC_RESULT_STORAGE_PAUSED"
        wait_for(lambda: process_log(process.pid), lambda log: f"{signal} reason=DISK_FULL" in log,
                 "physical RESULT exhaustion is reported by the failing side")
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        assert any("53100:" in line and relation in line and "No space left on device" in line
                   for line in errors.splitlines()), errors
        if dispatch_state:
            confirmed_remotely = dispatch_state == "CONFIRMED"
            expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
            expect(receiver("SELECT state,attempts,lease_token IS NULL FROM nd_async_result_outbox;"),
                   "LEASED|1|f" if confirmed_remotely else "PENDING|0|t")
            pending = receiver("SELECT wire FROM nd_async_result_outbox;")
            expect(json.loads(pending)["receipt"]["receiptId"], receipt)
            terminal = sender("SELECT receipt_id,state FROM nd_remote_result;")
            expect(terminal, f"{receipt}|SUCCEEDED" if confirmed_remotely else "")
            if audited:
                stop(worker)
                receiver("UPDATE nd_async_result_outbox SET attempts=8, lease_until=clock_timestamp()-interval '1 second';")
                worker, receiver_port = boot_receiver()
                state = "SELECT state,attempts,recovery_audit IS NULL FROM nd_async_result_outbox;"
                wait_for(lambda: receiver(state), lambda value: value == "NEEDS_ATTENTION|8|t",
                         "original RESULT exhausted before manual reconciliation")
                path = "/async/delivery-reconcile"
                body = json.dumps(dict(receiptId=receipt, commandId="disk-full-settlement",
                                       expectedAttempts=8, reasonCode="MATCHED_PROOF"))
                offset = pg_log.stat().st_size
                expect(request(receiver_port, path, body, operator), PAUSED)
                wait_for(lambda: process_log(worker.pid), lambda log: "RESULT_RECONCILIATION_PAUSED reason=DISK_FULL" in log,
                         "physical exhaustion during RESULT audit raises the reconciliation alert")
                with pg_log.open("rb") as log:
                    log.seek(offset)
                    errors = log.read().decode(errors="replace")
                assert any("53100:" in line and relation in line and "No space left on device" in line
                           for line in errors.splitlines()), errors
                expect(receiver(state), "NEEDS_ATTENTION|8|t")
                expect(receiver("SELECT wire FROM nd_async_result_outbox;"), pending)
                expect(receiver("SELECT count(*) FROM fixture_result_write;"), "0")
                stop(worker)
                fill.unlink()
                worker, receiver_port = boot_receiver()
                response = request(receiver_port, path, body, operator)
                expect(response[0], 200)
                expect(request(receiver_port, path, body, operator), response)
                expect(json.loads(receiver("SELECT recovery_audit FROM nd_async_result_outbox;")), json.loads(response[1]))
                expect(receiver(state), "CONFIRMED|8|f")
                expect(receiver("SELECT wire FROM nd_async_result_outbox;"), pending)
                expect(receiver("SELECT receipt_id FROM fixture_result_write;"), receipt)
                expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
                expect(sender("SELECT receipt_id,state FROM nd_remote_result;"), terminal)
                print("DC-18/DC-39 RESULT audit disk-full PASS: no false settlement; original command commits once after restart")
                return
            fill.unlink()
            if confirmed_remotely:
                receiver("SELECT pg_sleep_until(lease_until + interval '1 millisecond') FROM nd_async_result_outbox;")
            wait_for(lambda: receiver("SELECT state FROM nd_async_result_outbox;"), lambda state: state == "CONFIRMED",
                     "the same RESULT worker recovers its original envelope")
            expect(receiver("SELECT attempts FROM nd_async_result_outbox;"), "2" if confirmed_remotely else "1")
            expect(receiver("SELECT wire FROM nd_async_result_outbox;"), pending)
            expect(receiver("SELECT receipt_id FROM fixture_result_write;"), receipt)
            expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            print(f"DC-18 RESULT {dispatch_state} disk-full PASS: original result confirmed without duplicate effect")
            return
        if settlement:
            expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
            pending = receiver("SELECT wire FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=receipt)
            expect(json.loads(pending)["receipt"]["receiptId"], receipt)
            expect(request(sender_port, "/outbox/results/observe", pending, push), PAUSED)
            expect(receiver("SELECT state<>'CONFIRMED',attempts>0 FROM nd_async_result_outbox;"), "t|t")
            expect(sender("SELECT count(*) FROM nd_remote_result;"), "0")
            fill.unlink()
            wait_for(lambda: receiver("SELECT state FROM nd_async_result_outbox;"), lambda state: state == "CONFIRMED",
                     "automatic replay settles the original RESULT once storage recovers")
            expect(receiver("SELECT wire FROM nd_async_result_outbox;"), pending)
            expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sender("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
            print("DC-18 RESULT settlement disk-full PASS: no ACK until durable settlement; original wire only")
            return
        expect(request(receiver_port, "/async/accept", envelope, auth), (202, receipt_body))
        expect(receiver("SELECT balance,applies FROM ledger;"), "0|0")
        expect(receiver("SELECT count(*) FROM nd_async_result_outbox;"), "0")
        expect(sender("SELECT count(*) FROM nd_remote_result;"), "0")
        fill.unlink()
        wait_for(lambda: receiver("SELECT receipt_id,state,attempts FROM nd_async_result_outbox;"),
                 lambda value: value == f"{receipt}|CONFIRMED|1", "original RESULT settles without re-acceptance")
        expect(sender("SELECT receipt_id,state FROM nd_remote_result;"), f"{receipt}|SUCCEEDED")
        expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
        expect(receiver("SELECT count(*) FROM nd_async_inbox;"), "1")
        print("DC-18 RESULT disk-full PASS: background pause leaves RECEIVED; same worker commits and confirms once")


def exhaust_upload_write(call, service, fill, mount, pg_log, relation, block, phase):
    exhaust_payload_write(call, service, fill, mount, pg_log, relation, block, phase, "UPLOAD")


def exhaust_payload_write(call, service, fill, mount, pg_log, relation, block, phase, kind):
    exhaust_write(call, service, fill, mount, pg_log, relation, block, phase, f"PAYLOAD_{kind}_STORAGE_PAUSED reason=DISK_FULL")


def exhaust_write(call, service, fill, mount, pg_log, relation, block, phase, signal):
    offset = pg_log.stat().st_size
    previous = process_log(service.pid).count(signal)
    fill_image(mount, fill, block)
    try:
        expect(call(), PAUSED)
        wait_for(lambda: process_log(service.pid).count(signal), lambda count: count > previous,
                 f"{phase} reports storage exhaustion")
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        assert any("53100:" in line and relation in line and "No space left on device" in line
                   for line in errors.splitlines()), errors
    finally:
        fill.unlink()


def run_payload_drain(binary, mount, tablespace, pg_log):
    def exhaust(sql, service, table, kind, call):
        relation, block = restrict_empty_table(sql, table, mount, tablespace)
        fill = mount / f"dc18-enospc-{table}"
        exhaust_payload_write(call, service, fill, mount, pg_log, relation, block, table, kind)
        # The next injected fault must not fail at an earlier write on this volume.
        sql('ALTER TABLE :"table" SET TABLESPACE pg_default;', table=table)

    run_joint_drain(binary, exhaust)
    print("DC-18/DC-41/DC-48 payload cutover disk-full PASS: drain, seal, target receipt and phase resume under the original plan")


def run_payload_upload(binary, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        config, exists = minio(stack)
        sql("""
            CREATE TABLE fixture_upload_reserve(key uuid NOT NULL);
            CREATE TABLE fixture_upload_claim(key uuid NOT NULL);
            CREATE TABLE fixture_upload_settle(key uuid NOT NULL);
            CREATE FUNCTION fixture_record_upload() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_OP='INSERT' THEN INSERT INTO fixture_upload_reserve VALUES (NEW.object_key);
                ELSIF NEW.upload_phase='IN_FLIGHT' THEN INSERT INTO fixture_upload_claim VALUES (NEW.object_key);
                ELSIF NEW.upload_phase='SETTLED' THEN INSERT INTO fixture_upload_settle VALUES (NEW.object_key);
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_record_upload AFTER INSERT OR UPDATE OF upload_phase ON nd_payload
                FOR EACH ROW EXECUTE FUNCTION fixture_record_upload();
        """)
        relations = {name: restrict_empty_table(sql, f"fixture_upload_{name}", mount, tablespace)
                     for name in ("reserve", "claim", "settle")}
        auth = secrets.token_hex(32)
        service, port = start(stack, binary, "payload", uri, auth, payload=config)

        def call(route, body):
            return request(port, f"/payload/{route}", body, auth)

        def exhaust(name, route, body):
            relation, block = relations[name]
            fill = mount / f"dc18-enospc-upload-{name}"
            exhaust_upload_write(lambda: call(route, body), service, fill, mount, pg_log, relation, block, f"upload {name}")

        exhaust("reserve", "begin", "managed")
        expect(sql("SELECT count(*) FROM nd_payload;"), "0")
        status, reservation = call("begin", "managed")
        expect(status, 200)
        key, token = reservation.decode().split("|")
        arguments = f"{key}|{token}|original"
        phase = "SELECT upload_phase,state FROM nd_payload;"
        exhaust("claim", "managed-put", arguments)
        expect(sql(phase), "UNCLAIMED|UPLOADING")
        expect(exists(key), False)
        # Only the final write should target the full volume on the next attempt.
        sql("ALTER TABLE fixture_upload_claim SET TABLESPACE pg_default;")
        exhaust("settle", "managed-put", arguments)
        expect(sql(phase), "IN_FLIGHT|UPLOADING")
        expect(exists(key), True)
        expect(call("managed-put", arguments), (409, b"REFUSED"))
        expect(call("stage", f"{key}|{token}"), (409, b"REFUSED"))
        expect(sql(phase), "IN_FLIGHT|UPLOADING")
        expect(sql("SELECT (SELECT count(*) FROM fixture_upload_reserve),(SELECT count(*) FROM fixture_upload_claim),"
                   "(SELECT count(*) FROM fixture_upload_settle);"), "1|1|0")
        print("DC-18/DC-38 managed upload disk-full PASS: no premature reservation or PUT, ambiguous settlement never replays")


def run_direct_upload(binary, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        object_store = Minio(stack, Path(stack.enter_context(tempfile.TemporaryDirectory())))
        for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                          "V042__payload_direct_owner.sql"):
            sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        sql("""
            CREATE TABLE fixture_external_closure(tenant text NOT NULL, object_key uuid NOT NULL, token uuid NOT NULL,
                PRIMARY KEY (tenant,object_key,token));
            CREATE TABLE fixture_direct_reserve(key uuid NOT NULL);
            CREATE TABLE fixture_direct_claim(key uuid NOT NULL);
            CREATE TABLE fixture_direct_closure(key uuid NOT NULL);
            CREATE FUNCTION fixture_record_direct() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_OP='INSERT' THEN
                    INSERT INTO fixture_direct_reserve VALUES (NEW.object_key);
                ELSIF NEW.upload_phase='EXTERNAL_CLAIMED' THEN
                    INSERT INTO fixture_direct_claim VALUES (NEW.object_key);
                ELSIF NEW.upload_phase='EXTERNAL_CLOSED' THEN
                    INSERT INTO fixture_direct_closure VALUES (NEW.object_key);
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_record_direct AFTER INSERT OR UPDATE OF upload_phase ON nd_payload
                FOR EACH ROW EXECUTE FUNCTION fixture_record_direct();
        """)
        auth = secrets.token_hex(32)
        tenant = "payload-external-proof"

        def boot():
            access, secret = object_store.credentials
            return start(stack, binary, "payload", uri, auth,
                         payload=dict(ENDPOINT=f"http://127.0.0.1:{object_store.port}", BUCKET="neton-payload-proof",
                                      ACCESS=access, SECRET=secret, DIRECT="1"))

        service, port = boot()

        def call(route, body="external"):
            return request(port, f"/payload/direct-{route}", body, auth)

        def exhaust(name, route, body="external"):
            table = f"fixture_direct_{name}"
            relation, block = restrict_empty_table(sql, table, mount, tablespace)
            fill = mount / f"dc18-enospc-direct-{name}"
            exhaust_upload_write(lambda: call(route, body), service, fill, mount, pg_log, relation, block, f"direct {name}")
            sql(f"ALTER TABLE {table} SET TABLESPACE pg_default;")

        phase = "SELECT upload_phase,state,cleanup_final FROM nd_payload WHERE object_key=:'key';"
        exhaust("reserve", "begin")
        expect(sql("SELECT count(*) FROM nd_payload;"), "0")
        status, body = call("begin")
        expect(status, 200)
        handle = body.decode()
        key, token = handle.split("|")
        expect(sql("SELECT direct_owner FROM nd_payload WHERE object_key=:'key';", key=key), "owner")
        exhaust("claim", "claim", handle)
        expect(sql(phase, key=key), "EXTERNAL_RESERVED|UPLOADING|f")
        expect(object_store.call("exists", key), "missing")
        expect(call("claim", handle), (200, b"CLAIMED"))
        expect(call("claim", handle), (409, b"REFUSED"))
        sql("UPDATE nd_payload SET upload_until=now(),retain_until=now() WHERE object_key=:'key';", key=key)
        expect(call("collect", key), (409, b"REFUSED"))
        expect(object_store.call("put", tenant, key, token), "stored")
        expect(object_store.call("verify", tenant, key, token), "unproved")
        expect(call("close", handle), (409, b"REFUSED"))
        expect(object_store.call("rotate"), "rotated")
        expect(object_store.call("verify", tenant, key, token), "closed")
        # Only the fixture host records evidence, after independently probing MinIO.
        sql("INSERT INTO fixture_external_closure VALUES (:'tenant',:'key',:'token');",
            tenant=tenant, key=key, token=token)
        stop(service)
        service, port = boot()
        exhaust("closure", "close", handle)
        expect(sql(phase, key=key), "EXTERNAL_CLAIMED|UPLOADING|f")
        expect(call("collect", key), (409, b"REFUSED"))
        expect(object_store.call("exists", key), "present")
        stop(service)
        service, port = boot()
        expect(call("close", f"{key}|{uuid.uuid4()}"), (409, b"REFUSED"))
        expect(call("close", handle), (200, b"CLOSED"))
        expect(call("close", handle), (200, b"CLOSED"))
        expect(call("collect", key), (200, b"COLLECTED"))
        expect(sql(phase, key=key), "EXTERNAL_CLOSED|DELETED|t")
        expect(object_store.call("exists", key), "missing")
        expect(sql("SELECT count(*) FROM fixture_direct_closure;"), "1")
        print("DC-18/DC-38 direct upload disk-full PASS: no premature grant or collection; original closure recovers once")


def run_multipart_upload(binary, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        object_store = Minio(stack, Path(stack.enter_context(tempfile.TemporaryDirectory())))
        for migration in ("V038__payload_external_upload_closure.sql", "V040__payload_multipart_fence.sql",
                          "V041__payload_multipart_part_receipts.sql"):
            sql((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        markers = ("reserve", "create_receipt", "part_claim", "part_receipt",
                   "complete_claim", "complete_receipt", "abort_claim", "abort_receipt")
        for name in markers:
            sql(f"CREATE TABLE fixture_multipart_{name}(key uuid NOT NULL);")
        sql("""
            CREATE FUNCTION fixture_record_multipart() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_OP='INSERT' THEN
                    INSERT INTO fixture_multipart_reserve VALUES (NEW.object_key);
                ELSIF OLD.multipart_step='CREATING' AND NEW.multipart_step='OPEN' THEN
                    INSERT INTO fixture_multipart_create_receipt VALUES (NEW.object_key);
                ELSIF NEW.multipart_step='PART' THEN
                    INSERT INTO fixture_multipart_part_claim VALUES (NEW.object_key);
                ELSIF OLD.multipart_step='PART' AND NEW.multipart_step='OPEN' THEN
                    INSERT INTO fixture_multipart_part_receipt VALUES (NEW.object_key);
                ELSIF NEW.multipart_step='COMPLETING' THEN
                    INSERT INTO fixture_multipart_complete_claim VALUES (NEW.object_key);
                ELSIF NEW.multipart_step='COMPLETE' THEN
                    INSERT INTO fixture_multipart_complete_receipt VALUES (NEW.object_key);
                ELSIF NEW.multipart_step='ABORTING' THEN
                    INSERT INTO fixture_multipart_abort_claim VALUES (NEW.object_key);
                ELSIF NEW.multipart_step='ABORTED' THEN
                    INSERT INTO fixture_multipart_abort_receipt VALUES (NEW.object_key);
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_record_multipart AFTER INSERT OR UPDATE OF multipart_step ON nd_payload
                FOR EACH ROW EXECUTE FUNCTION fixture_record_multipart();
        """)
        access, secret = object_store.credentials
        auth = secrets.token_hex(32)
        config = dict(ENDPOINT=f"http://127.0.0.1:{object_store.port}", BUCKET="neton-payload-proof",
                      ACCESS=access, SECRET=secret, MULTIPART="1")
        service, port = start(stack, binary, "payload", uri, auth, payload=config)

        def call(route, body="multipart"):
            return request(port, f"/payload/multipart-{route}", body, auth)

        def listing(operation, field, *args):
            response = object_store.aws(operation, *args, check=True).stdout
            return json.loads(response or "{}").get(field, [])

        def exhaust(name, route, body="multipart"):
            table = f"fixture_multipart_{name}"
            relation, block = restrict_empty_table(sql, table, mount, tablespace)
            fill = mount / f"dc18-enospc-multipart-{name}"
            exhaust_upload_write(lambda: call(route, body), service, fill, mount, pg_log, relation, block, f"multipart {name}")
            sql(f"ALTER TABLE {table} SET TABLESPACE pg_default;")

        exhaust("reserve", "begin")
        expect(sql("SELECT count(*) FROM nd_payload;"), "0")
        expect(listing("list-multipart-uploads", "Uploads"), [])
        exhaust("create_receipt", "begin")
        stranded = sql("SELECT object_key FROM nd_payload WHERE multipart_step='CREATING' AND multipart_id IS NULL;")
        expect([upload["Key"] for upload in listing("list-multipart-uploads", "Uploads")], [stranded])

        status, handle = call("begin")
        expect(status, 200)
        key, token = handle.decode().split("|")
        args = f"{key}|{token}|original"
        upload_id = sql("SELECT multipart_id FROM nd_payload WHERE object_key=:'key';", key=key)
        remote = ("--key", key, "--upload-id", upload_id)
        state = "SELECT multipart_step,multipart_receipts FROM nd_payload WHERE object_key=:'key';"
        exhaust("part_claim", "part", args)
        expect(sql(state, key=key), "OPEN|{}")
        expect(listing("list-parts", "Parts", *remote), [])
        exhaust("part_receipt", "part", args)
        expect(sql(state, key=key), "PART|{}")
        parts = listing("list-parts", "Parts", *remote)
        expect([part["PartNumber"] for part in parts], [1])

        def begin():
            status, body = call("begin")
            expect(status, 200)
            handle = body.decode()
            object_key, _ = handle.split("|")
            identity = sql("SELECT multipart_id FROM nd_payload WHERE object_key=:'key';", key=object_key)
            return handle, object_key, ("--key", object_key, "--upload-id", identity)

        def probe_missing(operation, error, *arguments):
            response = object_store.aws(operation, *arguments)
            assert response.returncode != 0 and error in response.stderr, response.stderr

        complete, complete_key, complete_remote = begin()
        status, etag = call("part", f"{complete}|complete-once")
        expect(status, 200)
        complete_args = f"{complete}|{etag.decode()}"
        phase = "SELECT multipart_step,upload_phase,cleanup_final FROM nd_payload WHERE object_key=:'key';"
        exhaust("complete_claim", "complete", complete_args)
        expect(sql(phase, key=complete_key), "OPEN|EXTERNAL_CLAIMED|f")
        expect([part["PartNumber"] for part in listing("list-parts", "Parts", *complete_remote)], [1])
        probe_missing("head-object", "404", "--key", complete_key)
        exhaust("complete_receipt", "complete", complete_args)
        expect(sql(phase, key=complete_key), "COMPLETING|EXTERNAL_CLAIMED|f")
        probe_missing("list-parts", "NoSuchUpload", *complete_remote)
        output = object_store.directory / "completed"
        object_store.aws("get-object", "--key", complete_key, str(output), check=True)
        expect(output.read_bytes(), b"complete-once")

        abort, abort_key, abort_remote = begin()
        exhaust("abort_claim", "abort", abort)
        expect(sql(phase, key=abort_key), "OPEN|EXTERNAL_CLAIMED|f")
        expect(listing("list-parts", "Parts", *abort_remote), [])
        exhaust("abort_receipt", "abort", abort)
        expect(sql(phase, key=abort_key), "ABORTING|EXTERNAL_CLAIMED|f")
        probe_missing("list-parts", "NoSuchUpload", *abort_remote)

        # Expire the unresolved uploads without waiting for a clock or stopping
        # the janitor; include a healthy OPEN upload to prove the sweep runs.
        _, control_key, control_remote = begin()
        sql("UPDATE nd_payload SET upload_until=clock_timestamp()-interval '2 seconds',"
            "retain_until=clock_timestamp()-interval '1 second';")
        stop(service)
        _, port = start(stack, binary, "payload", uri, auth, payload=config)
        expect(call("part", f"{key}|{token}|different"), (409, b"REFUSED"))
        expect(call("abort", f"{key}|{token}"), (409, b"REFUSED"))
        expect(call("complete", complete_args), (409, b"REFUSED"))
        expect(call("abort", abort), (409, b"REFUSED"))
        expect(call("abort-expired"), (200, b"1"))
        expect(call("abort-expired"), (200, b"0"))
        probe_missing("list-parts", "NoSuchUpload", *control_remote)
        expect(call("collect", control_key), (200, b"COLLECTED"))
        for target in (stranded, key, complete_key, abort_key):
            expect(call("collect", target), (409, b"REFUSED"))
        expect(sql(state, key=key), "PART|{}")
        expect(sql(phase, key=complete_key), "COMPLETING|EXTERNAL_CLAIMED|f")
        expect(sql(phase, key=abort_key), "ABORTING|EXTERNAL_CLAIMED|f")
        object_store.aws("get-object", "--key", complete_key, str(output), check=True)
        expect(output.read_bytes(), b"complete-once")
        expect(listing("list-parts", "Parts", *remote), parts)
        print("DC-18/DC-38 multipart disk-full PASS: admission fences MinIO; unknown receipts survive restart without replay")


def run_payload_reference(binary, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        sql((ROOT / "neton-durable/sql/postgresql/V027__payload_io_drain.sql").read_text())
        config, exists = minio(stack)
        relation, block = restrict_empty_table(sql, "nd_payload_ref", mount, tablespace)
        auth = secrets.token_hex(32)
        service, port = start(stack, binary, "payload", uri, auth, payload=dict(config, IO_DRAIN="1"))

        def call(route, body):
            return request(port, f"/payload/{route}", body, auth)

        status, body = call("begin", "managed")
        expect(status, 200)
        key, token = body.decode().split("|")
        expect(call("managed-put", f"{key}|{token}|original"), (200, b"STORED"))
        expect(call("stage", f"{key}|{token}"), (200, b"STAGED"))
        fill = mount / "dc18-enospc-payload-reference"
        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        expect(call("attach", f"{key}|owner"), PAUSED)
        wait_for(lambda: process_log(service.pid), lambda log: "PAYLOAD_REFERENCE_STORAGE_PAUSED reason=DISK_FULL" in log,
                 "reference admission explicitly reports actual exhaustion")
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        assert any("53100:" in line and relation in line and "No space left on device" in line
                   for line in errors.splitlines()), errors
        expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "STAGED")
        expect(sql("SELECT count(*) FROM nd_payload_ref;"), "0")
        expect(exists(key), True)
        fill.unlink()
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        expect(call("attach", f"{key}|owner"), (200, b"ATTACHED"))
        expect(sql("SELECT object_key,owner FROM nd_payload_ref;"), f"{key}|owner")
        expect(sql("SELECT state FROM nd_payload WHERE object_key=:'key';", key=key), "LIVE")
        expect(call("read", f"{key}|owner|{uuid.uuid4()}"), (200, b"original"))
        print("DC-18 payload reference disk-full PASS: no partial attachment; original object and owner recover once")

        # A fresh relation forces real heap growth at admission; a separate relation
        # makes the later claim fail even if the reader heap has room for the update.
        sql("""
            TRUNCATE nd_payload_reader;
            CREATE TABLE fixture_reader_claim(token uuid NOT NULL);
            CREATE FUNCTION fixture_record_reader_claim() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_reader_claim VALUES (NEW.token);
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_reader_claim AFTER UPDATE OF available ON nd_payload_reader
                FOR EACH ROW WHEN (OLD.available AND NOT NEW.available) EXECUTE FUNCTION fixture_record_reader_claim();
        """)
        reserve_relation, block = restrict_empty_table(sql, "nd_payload_reader", mount, tablespace)
        claim_relation, _ = restrict_empty_table(sql, "fixture_reader_claim", mount, tablespace)
        reader = str(uuid.uuid4())
        read_args = f"{key}|owner|{reader}"
        fill = mount / "dc18-enospc-payload-reader"
        signal = "PAYLOAD_READER_STORAGE_PAUSED reason=DISK_FULL"

        def paused_at(route, relation, expected_gets="0", args=read_args):
            offset = pg_log.stat().st_size
            previous = process_log(service.pid).count(signal)
            fill_image(mount, fill, block)
            expect(call(route, args), PAUSED)
            wait_for(lambda: process_log(service.pid).count(signal), lambda count: count > previous,
                     f"{route} explicitly reports physical reader exhaustion")
            with pg_log.open("rb") as log:
                log.seek(offset)
                errors = log.read().decode(errors="replace")
            assert any("53100:" in line and relation in line and "No space left on device" in line
                       for line in errors.splitlines()), errors
            expect(sql("SELECT count(*) FROM fixture_verified_get;"), expected_gets)
            fill.unlink()

        paused_at("prepare-read", reserve_relation)
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(call("read-prepared", read_args), (409, b"REFUSED"))
        expect(call("prepare-read", read_args), (200, b"PREPARED"))
        reservation = sql("SELECT token,version,available FROM nd_payload_reader;")
        expect(reservation.split("|")[0], reader)
        expect(reservation.split("|")[-1], "t")
        paused_at("read-prepared", claim_relation)
        expect(sql("SELECT token,version,available FROM nd_payload_reader;"), reservation)
        expect(exists(key), True)
        expect(call("read-prepared", read_args), (200, b"original"))
        expect(call("read-prepared", read_args), (409, b"REFUSED"))
        expect(sql("SELECT token FROM fixture_reader_claim;"), reader)
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(sql("SELECT object_key FROM fixture_verified_get;"), key)
        print("DC-18/DC-43 reader disk-full PASS: no GET before durable claim; original token recovers once")

        sql("""
            CREATE TABLE fixture_reader_renewal(token uuid NOT NULL);
            CREATE TABLE fixture_reader_release(token uuid NOT NULL);
            CREATE FUNCTION fixture_record_reader_renewal() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_reader_renewal VALUES (NEW.token);
                RETURN NEW;
            END $$;
            CREATE FUNCTION fixture_record_reader_release() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_reader_release VALUES (OLD.token);
                RETURN OLD;
            END $$;
            CREATE TRIGGER fixture_reader_renewal AFTER UPDATE OF expires_at ON nd_payload_reader
                FOR EACH ROW EXECUTE FUNCTION fixture_record_reader_renewal();
        """)
        renew_relation, _ = restrict_empty_table(sql, "fixture_reader_renewal", mount, tablespace)

        def args_for(token):
            return f"{key}|owner|{token}"

        paused_at("renew-read", renew_relation, expected_gets="1", args=args_for(uuid.uuid4()))
        # The failed renewal wrote no progress; the normal cleanup can still release it.
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(sql("SELECT count(*) FROM fixture_reader_renewal;"), "0")
        sql("""
            CREATE TRIGGER fixture_reader_release AFTER DELETE ON nd_payload_reader
                FOR EACH ROW EXECUTE FUNCTION fixture_record_reader_release();
        """)
        release_relation, _ = restrict_empty_table(sql, "fixture_reader_release", mount, tablespace)
        release_token = str(uuid.uuid4())
        expect(call("prepare-read", args_for(release_token)), (200, b"PREPARED"))
        paused_at("read-prepared", release_relation, expected_gets="2", args=args_for(release_token))
        expect(sql("SELECT token,available FROM nd_payload_reader;"), f"{release_token}|f")
        expect(sql("SELECT count(*) FROM fixture_reader_release;"), "0")
        expect(call("read-prepared", args_for(release_token)), (409, b"REFUSED"))
        expect(call("detach", f"{key}|owner"), (200, b"DETACHED"))
        sql("UPDATE nd_payload SET upload_until=now(),retain_until=now();")
        expect(call("collect", key), (409, b"REFUSED"))
        expect(exists(key), True)
        sql("UPDATE nd_payload_reader SET expires_at=now();")
        expect(call("sweep", ""), (200, b"1"))
        expect(sql("SELECT count(*) FROM nd_payload_reader;"), "0")
        expect(sql("SELECT token FROM fixture_reader_release;"), release_token)
        expect(sql("SELECT state,cleanup_final FROM nd_payload;"), "DELETED|t")
        expect(exists(key), False)
        print("DC-18/DC-43 reader renew/release disk-full PASS: failed renewal blocks GET; failed release expires safely")


def run_payload_collection(binary, mount, tablespace, pg_log, settlement=False):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("payload"))
        config, exists = minio(stack)
        auth = secrets.token_hex(32)
        service, port = start(stack, binary, "payload", uri, auth, payload=config)
        status, body = request(port, "/payload/begin", "managed", auth)
        expect(status, 200)
        key, token = body.decode().split("|")
        expect(request(port, "/payload/managed-put", f"{key}|{token}|original", auth), (200, b"STORED"))
        expect(request(port, "/payload/stage", f"{key}|{token}", auth), (200, b"STAGED"))
        state = "DELETED" if settlement else "RETIRING"
        sql(f"""
            UPDATE nd_payload SET retain_until=now(),upload_until=now();
            CREATE TABLE fixture_collection_write(object_key uuid NOT NULL);
            CREATE FUNCTION fixture_record_collection() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_collection_write VALUES (NEW.object_key);
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_collection_write AFTER UPDATE OF state ON nd_payload
                FOR EACH ROW WHEN (NEW.state = '{state}') EXECUTE FUNCTION fixture_record_collection();
        """)
        relation, block = restrict_empty_table(sql, "fixture_collection_write", mount, tablespace)
        fill = mount / "dc18-enospc-payload-collection"
        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        expect(request(port, "/payload/collect", key, auth), PAUSED)
        wait_for(lambda: process_log(service.pid), lambda log: "PAYLOAD_COLLECTION_STORAGE_PAUSED reason=DISK_FULL" in log,
                 f"collection reports actual storage exhaustion at {state}")
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        assert any("53100:" in line and relation in line and "No space left on device" in line
                   for line in errors.splitlines()), errors
        expect(sql("SELECT state,cleanup_final FROM nd_payload;"), "RETIRING|f" if settlement else "STAGED|f")
        expect(exists(key), not settlement)
        if settlement:
            expect(request(port, "/payload/attach", f"{key}|owner", auth), (409, b"REFUSED"))
        expect(sql("SELECT count(*) FROM fixture_collection_write;"), "0")
        stop(service)
        fill.unlink()
        start(stack, binary, "payload", uri, auth, payload=dict(config, AUTO="1"))
        wait_for(lambda: sql("SELECT state,cleanup_final FROM nd_payload;"), lambda value: value == "DELETED|t",
                 "the restarted janitor completes collection for the same key")
        expect(sql("SELECT object_key FROM fixture_collection_write;"), key)
        expect(sql("SELECT object_key FROM nd_payload;"), key)
        expect(exists(key), False)
        print(f"DC-18/DC-33 payload {state} disk-full PASS: janitor resumed original key without losing cleanup duty")


def run_event_dispatch(binary, mount, tablespace, pg_log, settlement=False):
    with ExitStack() as stack:
        sender_uri, sender = stack.enter_context(database("outbox"))
        receiver_uri, receiver = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver_port = start(stack, binary, "receiver", receiver_uri, auth)
        _, submit_port = start(stack, binary, "outbox", sender_uri, auth)
        expiry = int(sender("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        expect(request(submit_port, "/outbox/submit",
                       json.dumps(dict(key="disk-event-claim", payload="7", deadline=expiry)), auth)[0], 200)
        message_id = sender("SELECT message_id FROM nd_outbox;")
        state = "HANDED_OFF" if settlement else "LEASED"
        sender(f"""
            CREATE TABLE fixture_claim_write(message_id uuid NOT NULL);
            CREATE FUNCTION fixture_record_claim() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_claim_write VALUES (NEW.message_id);
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_claim_write AFTER UPDATE OF delivery_state ON nd_outbox
                FOR EACH ROW WHEN (NEW.delivery_state = '{state}') EXECUTE FUNCTION fixture_record_claim();
        """)
        relation, block = restrict_empty_table(sender, "fixture_claim_write", mount, tablespace)
        fill = mount / "dc18-enospc-event-dispatch"
        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        worker, _ = start(stack, binary, "outbox", sender_uri, auth, receiver_port)
        wait_for(lambda: process_log(worker.pid), lambda log: "OUTBOX_DISPATCH_STORAGE_PAUSED reason=DISK_FULL" in log,
                 f"EVENT worker explicitly reports physical exhaustion at {state}")
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        assert any("53100:" in line and relation in line and "No space left on device" in line
                   for line in errors.splitlines()), errors
        expect(sender("SELECT delivery_state,attempts,lease_token IS NULL,receipt_id IS NULL FROM nd_outbox;"),
               "LEASED|1|f|t" if settlement else "READY|0|t|t")
        expect(receiver("SELECT applies FROM ledger;"), "1" if settlement else "0")
        original_receipt = receiver("SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'id';", id=message_id)
        expect(bool(original_receipt), settlement)
        fill.unlink()
        if settlement:
            sender("SELECT pg_sleep_until(lease_until + interval '1 millisecond') FROM nd_outbox;")
        wait_for(lambda: sender("SELECT delivery_state FROM nd_outbox;"), lambda value: value == "HANDED_OFF",
                 "the same EVENT worker claims the original message after physical recovery")
        receipt = receiver("SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'id';", id=message_id)
        assert receipt
        if settlement:
            expect(receipt, original_receipt)
        expect(sender("SELECT message_id,delivery_state,attempts,receipt_id FROM nd_outbox;"),
               f"{message_id}|HANDED_OFF|{2 if settlement else 1}|{receipt}")
        expect(sender("SELECT message_id FROM fixture_claim_write;"), message_id)
        expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
        print(f"DC-18 EVENT {state} disk-full PASS: original receipt confirmed once with no duplicate effect")


def run_event_recovery(binary, mount, tablespace, pg_log):
    from durable_outbox_evidence import protect_commands

    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        receiver_uri, ledger = stack.enter_context(database("receiver"))
        protect_commands(sql)
        auth = secrets.token_hex(32)
        service, port = start(stack, binary, "outbox", uri, auth, outbox_drain=True)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        status, operation = request(port, "/outbox/submit",
                                    json.dumps(dict(key="manual-full", payload="7", deadline=deadline)), auth)
        expect(status, 200)
        sql("UPDATE nd_outbox SET delivery_state='QUARANTINED',attempts=3,last_outcome='UNCONFIRMED';")
        original = sql("SELECT to_jsonb(o) FROM nd_outbox o;")
        message = sql("SELECT message_id FROM nd_outbox;")
        body = json.dumps(dict(operationId=operation.decode(), commandId="manual-full", expectedAttempts=3))
        relation, block = restrict_empty_table(sql, "nd_management_audit", mount, tablespace)
        exhaust_write(lambda: request(port, "/outbox/recover", body, auth), service, mount / "dc18-manual",
                      mount, pg_log, relation, block, "manual-recovery",
                      "OUTBOX_RECOVERY_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
        expect(sql("SELECT to_jsonb(o) FROM nd_outbox o;"), original)
        expect(sql("""SELECT (SELECT count(*) FROM nd_management_command),
                             (SELECT count(*) FROM nd_management_audit),
                             (SELECT count(*) FROM nd_outbox_recovery_audit);"""), "0|0|0")
        expect(request(port, "/outbox/recover-status", body, auth), (404, b"UNKNOWN"))
        stop(service)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        _, retry = start(stack, binary, "outbox", uri, auth, receiver, outbox_drain=True)
        decision = request(retry, "/outbox/recover", body, auth)
        expect(decision[0], 200)
        expect(json.loads(decision[1])["decision"], "APPLIED")
        wait_for(lambda: sql("SELECT delivery_state FROM nd_outbox;"), lambda state: state == "HANDED_OFF",
                 "original quarantined delivery after manual recovery")
        for route in ("recover", "recover-status"):
            expect(request(retry, "/outbox/" + route, body, auth), decision)
        expect(sql("SELECT receipt_id FROM nd_outbox_recovery_history;"), json.loads(decision[1])["receiptId"])
        expect(sql("SELECT message_id,attempts,replay_limit FROM nd_outbox;"), f"{message}|4|4")
        expect(ledger("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-18/DC-39 manual recovery disk-full PASS: audit rollback, original key and one handoff")


def run_event_reconciliation(binary, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox"))
        standby_uri, standby = stack.enter_context(database("outbox"))
        receiver_uri, ledger = stack.enter_context(database("receiver"))
        auth = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, auth)
        wires = []
        proxy, committed, release = hold_receipt(stack, receiver, ledger, auth, envelopes=wires, drop_reply=True)
        stack.callback(release.set)
        worker, port = start(stack, binary, "outbox", uri, auth, proxy, outbox_drain=True)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        status, operation = request(port, "/outbox/submit",
                                    json.dumps(dict(key="disk-proof", payload="7", deadline=deadline)), auth)
        expect(status, 200)
        receipt = committed.result(timeout=8)
        worker.kill()
        worker.wait(timeout=5)
        release.set()
        message = receipt["identity"]["messageId"]
        proof = json.dumps(dict(operationId=operation.decode()))
        hooks = ROOT / "neton-durable/sql/postgresql/backup"
        archive = Path(stack.enter_context(tempfile.TemporaryDirectory())) / "leased.sql"
        command("pg_dump", "--clean", "--if-exists", "--no-owner", "--no-privileges", "-f", archive, uri)
        command("psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", standby_uri,
                "-v", "restored_database=" + standby("SELECT current_database();"), "-v", "restored_generation=2",
                "-v", "restored_resource=outbox-fixture", "-f", hooks / "prepare_outbox_restore.sql",
                "-f", archive, "-f", hooks / "quarantine_restored_outbox.sql")
        for database_uri, read, generation, endpoint in (
            (uri, sql, 1, "reconcile"), (standby_uri, standby, 2, "reconcile-restored")
        ):
            read("""
                CREATE TABLE fixture_evidence_write(message_id uuid NOT NULL);
                CREATE FUNCTION fixture_record_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO public.fixture_evidence_write VALUES (NEW.message_id);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fixture_evidence_write AFTER UPDATE OF evidence_applied ON nd_outbox
                    FOR EACH ROW WHEN (NEW.evidence_applied) EXECUTE FUNCTION fixture_record_evidence();
            """)
            relation, block = restrict_empty_table(read, "fixture_evidence_write", mount, tablespace)
            binding = ("outbox-fixture", generation)
            state = "SELECT message_id,delivery_state,attempts,receipt_id,evidence_applied FROM nd_outbox;"
            expect(read(state), f"{message}|LEASED|1||f")
            service, at = start(stack, binary, "outbox", database_uri, auth, outbox_lookup_port=receiver,
                                outbox_binding=binding)
            route = "/outbox/" + endpoint
            exhaust_write(lambda: request(at, route, proof, auth), service, mount / "dc18-evidence",
                          mount, pg_log, relation, block, endpoint,
                          "OUTBOX_RECONCILE_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
            expect(read(state), f"{message}|LEASED|1||f")
            expect(read("SELECT count(*) FROM fixture_evidence_write;"), "0")
            stop(service)
            _, retry = start(stack, binary, "outbox", database_uri, auth, outbox_lookup_port=receiver,
                             outbox_binding=binding)
            expect(request(retry, route, proof, auth), (200, b"APPLIED"))
            expect(request(retry, route, proof, auth), (200, b"ALREADY_APPLIED"))
            expect(read(state), f"{message}|HANDED_OFF|1|{receipt['receiptId']}|t")
            expect(read("SELECT message_id FROM fixture_evidence_write;"), message)
            expect(read("SELECT generation,writable FROM nd_outbox_writer;"), "1|t" if generation == 1 else "2|f")
            expect(ledger("SELECT balance,applies FROM ledger;"), "7|1")
            expect(len(wires), 1)
            print(f"DC-18/DC-21 {endpoint} disk-full PASS: original evidence settled once without replay")


def run_timer_writes(binary, mount, tablespace, pg_log):
    def exhaust(sql, worker, op, call):
        sql("TRUNCATE fixture_timer_log;")
        relation, block = restrict_empty_table(sql, "fixture_timer_log", mount, tablespace)
        exhaust_write(call, worker, mount / "dc18-timer", mount, pg_log, relation, block, op,
                      "CONTROL_STORAGE_PAUSED reason=DISK_FULL sqlstate=53100")
        expect(sql("SELECT count(*) FROM fixture_timer_log;"), "0")

    timer_integrity(binary, exhaust)


def run_query_poll(binary, mount, tablespace, pg_log, dispatch_state=None):
    with ExitStack() as stack:
        sender_uri, sender = stack.enter_context(database("outbox"))
        receiver_uri, receiver = stack.enter_context(database("receiver"))
        for migration in ("V034__sender_query_command_intent.sql", "V035__sender_query_dispatch.sql",
                          "V036__sender_command_trace.sql"):
            sender((ROOT / "neton-durable/sql/postgresql" / migration).read_text())
        table = "nd_remote_result"
        if dispatch_state:
            table = "fixture_query_write"
            sender(f"""
                CREATE TABLE fixture_query_write(operation_id uuid NOT NULL);
                CREATE FUNCTION fixture_query_write() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    INSERT INTO fixture_query_write VALUES (NEW.operation_id);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER fixture_query_write AFTER UPDATE OF query_dispatch ON nd_result_target
                    FOR EACH ROW WHEN ((NEW.query_dispatch->>'state') = '{dispatch_state}'
                        AND (OLD.query_dispatch->>'state') IS DISTINCT FROM (NEW.query_dispatch->>'state'))
                    EXECUTE FUNCTION fixture_query_write();
            """)
        relation, block = restrict_empty_table(sender, table, mount, tablespace)
        auth, peer = secrets.token_hex(32), secrets.token_hex(32)
        with patch.dict(os.environ, {"DC03_QUERY_COMMAND": "1", "DC03_QUERY_COMMAND_WORKER": "1"}):
            _, receiver_port = start(stack, binary, "receiver", receiver_uri, peer)
        endpoint = f"http://127.0.0.1:{receiver_port}/command/"
        def boot_sender():
            with patch.dict(os.environ, {
                "DC03_QUERY_COMMAND_ENQUEUE": "1", "DC03_QUERY_COMMAND_TOKEN": peer,
                "DC03_QUERY_DISPATCH_URL": endpoint + "accept", "DC03_QUERY_DISPATCH_LOOKUP": endpoint + "query",
            }):
                return start(stack, binary, "outbox", sender_uri, auth, trace={"COMMAND_LOG": "1"})
        worker, sender_port = boot_sender()
        expiry = int(receiver("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        digest = hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "7"]').hexdigest()
        identity = dict(protocolVersion=1, namespace="dc03-command", tenant="local", source="orders", target="ledger",
                        messageId="disk-query", invocationId="disk-query", requestDigest=digest)
        command = dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=expiry,
                       payload="7", kind="COMMAND", replyMode="QUERY")
        submission = json.dumps(dict(key="disk-query", commands=[command], retentionUntil=expiry + 600))
        fill = mount / "dc18-enospc-query-poll"
        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        accepted = request(sender_port, "/outbox/query-commands", submission, auth,
                           traceparent=f"00-{'1' * 32}-{'2' * 16}-01")
        expect(accepted[0], 200)
        wait_for(lambda: process_log(worker.pid), lambda log: "QUERY_COMMAND_STORAGE_PAUSED reason=DISK_FULL" in log,
                 "QUERY poll explicitly reports physical settlement exhaustion")
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        assert any("53100:" in line and relation in line and "No space left on device" in line
                   for line in errors.splitlines()), errors
        if dispatch_state:
            handed = dispatch_state == "HANDED_OFF"
            dispatch = sender("SELECT query_dispatch FROM nd_result_target;")
            original_wire = sender("SELECT query_wire FROM nd_result_target;")
            expect(json.loads(original_wire), command)
            expect(sender("SELECT count(*) FROM nd_remote_result;"), "0")
            expect(sender("SELECT count(*) FROM fixture_query_write;"), "0")
            receipt = receiver("SELECT receipt_id FROM nd_async_inbox;")
            if handed:
                leased = json.loads(dispatch)
                expect((leased["state"], leased["attempts"], leased.get("receiptId")), ("LEASED", 1, None))
                assert receipt, "the failed handoff must have received a persisted receipt"
            else:
                expect(dispatch, "")
                expect(receipt, "")
                expect(receiver("SELECT balance,applies FROM ledger;"), "0|0")
            before_restart = re.findall(r"^COMMAND_HTTP_END attempt (\w+) ", process_log(worker.pid), re.MULTILINE)
            expect(before_restart, ["RECEIVED_RESPONSE"] if handed else [])
            worker.kill()
            worker.wait(timeout=5)
            expect(sender("SELECT query_dispatch FROM nd_result_target;"), dispatch)
            fill.unlink()
            worker, sender_port = boot_sender()
            expect(request(sender_port, "/outbox/query-commands", submission, auth), accepted)
            delivered = wait_for(lambda: sender("SELECT receipt_id FROM nd_remote_result WHERE state='SUCCEEDED';"),
                                 bool, "QUERY resumes the original operation after storage recovers")
            expect(receiver("SELECT receipt_id FROM nd_async_inbox;"), delivered)
            if handed:
                expect(delivered, receipt)
            expect(sender("SELECT query_wire FROM nd_result_target;"), original_wire)
            expect(sender("SELECT query_dispatch->>'state',query_dispatch->>'attempts',"
                          "query_dispatch->>'receiptId' FROM nd_result_target;"),
                   f"HANDED_OFF|{2 if handed else 1}|{delivered}")
            expect(sender("SELECT count(*) FROM fixture_query_write;"), "1")
            expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
            print(f"DC-18 QUERY {dispatch_state} disk-full PASS: restart resumes original command and confirms only once")
            return
        expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sender("SELECT count(*) FROM nd_remote_result;"), "0")
        dispatch = json.loads(sender("SELECT query_dispatch FROM nd_result_target;"))
        expect((dispatch["state"], dispatch["attempts"]), ("HANDED_OFF", 1))
        assert dispatch["token"] and dispatch["leaseUntil"]
        fill.unlink()
        sender("SELECT pg_sleep_until(to_timestamp((query_dispatch->>'leaseUntil')::bigint / 1000.0)"
               "+interval '1 millisecond') FROM nd_result_target;")
        wait_for(lambda: sender("SELECT receipt_id,state FROM nd_remote_result;"),
                 lambda value: value == f"{dispatch['receiptId']}|SUCCEEDED", "QUERY recovers on the original poll schedule")
        expect(sender("SELECT query_dispatch->>'attempts' FROM nd_result_target;"), "1")
        attempts = re.findall(r"^COMMAND_HTTP_END (attempt|lookup) (\w+) ", process_log(worker.pid), re.MULTILINE)
        expect(sum(kind == "attempt" for kind, _ in attempts), 1)
        assert attempts.count(("lookup", "TERMINAL_RESPONSE")) >= 2, attempts
        expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-18 QUERY settlement disk-full PASS: original receipt recovered by polling without another dispatch")


def serial_saga_services(stack, binary):
    uri, sql = stack.enter_context(database("coordinator"))
    install_serial_saga(sql)
    auth = secrets.token_hex(32)
    ports, participants = {}, {}
    for role in ("stock", "payment"):
        participant_uri, participant_sql = stack.enter_context(database(role))
        participant_sql("""
            CREATE TABLE serial_fixture_effect (
                invocation_id text PRIMARY KEY,saga_id text NOT NULL,operation text NOT NULL,
                wire text NOT NULL,result text NOT NULL
            );
        """)
        _, ports[role] = start(stack, binary, role, participant_uri, auth, trace={"SERIAL_SAGA": "1"})
        participants[role] = participant_sql
    trace = dict(SERIAL_SAGA="1", STOCK=f"http://127.0.0.1:{ports['stock']}",
                 PAYMENT=f"http://127.0.0.1:{ports['payment']}")
    return uri, sql, auth, ports, participants, trace


def run_serial_saga_capacity(binary, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql, auth, _, participants, trace = serial_saga_services(stack, binary)
        coordinator, port = start(stack, binary, "coordinator", uri, auth, trace=trace)
        pending_relation, block = restrict_empty_table(sql, "ns_serial_saga_pending_capacity", mount, tablespace)
        worker_relation, _ = restrict_empty_table(sql, "ns_serial_saga_worker_capacity", mount, tablespace)
        fill = mount / "dc18-enospc-serial-capacity"
        signal = "SERIAL_SAGA_STORAGE_PAUSED reason=DISK_FULL"
        wire = json.dumps(dict(key="disk-serial-start", version=1, input="order-7"))

        def begin():
            return request(port, "/serial/start", wire, auth)

        def check_pause(process, offset, relation):
            wait_for(lambda: process_log(process.pid), lambda log: signal in log,
                     "serial Saga reports physical storage exhaustion")
            with pg_log.open("rb") as log:
                log.seek(offset)
                errors = log.read().decode(errors="replace")
            assert any("53100:" in line and relation in line and "No space left on device" in line
                       for line in errors.splitlines()), errors

        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        expect(begin(), PAUSED)
        check_pause(coordinator, offset, pending_relation)
        expect(sql("""
            SELECT (SELECT count(*) FROM ns_saga_start), (SELECT count(*) FROM ns_serial_saga),
                   (SELECT count(*) FROM ns_serial_saga_pending_capacity);
        """), "0|0|0")
        fill.unlink()
        code, saga = begin()
        expect(code, 200)
        expect(begin(), (200, saga))
        original = sql("SELECT invocation_id FROM ns_serial_saga_intent;")
        stop(coordinator)

        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        worker, worker_port = start(stack, binary, "coordinator", uri, auth, trace=dict(trace, SERIAL_AUTO="1"))
        check_pause(worker, offset, worker_relation)
        expect(sql("SELECT invocation_id,attempt,lease_until_ms IS NULL FROM ns_serial_saga_intent;"), f"{original}|0|t")
        expect(sql("SELECT invocation_id,lane FROM ns_serial_saga_pending_capacity;"), f"{original}|NORMAL")
        expect(sql("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
        for participant in participants.values():
            expect(participant("SELECT count(*) FROM serial_fixture_effect;"), "0")
        fill.unlink()
        wait_for(lambda: request(worker_port, "/serial/status", saga.decode(), auth),
                 lambda answer: answer == (200, b"COMPENSATED|1|"), "the same worker recovers its original invocation")
        expect(request(worker_port, "/serial/start", wire, auth), (200, saga))
        expect(sql("SELECT count(*) FROM ns_saga_start;"), "1")
        expect(sql("SELECT count(*) FROM ns_serial_saga_pending_capacity;"), "0")
        expect(sql("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
        expect(participants["stock"]("SELECT invocation_id FROM serial_fixture_effect WHERE operation='reserve';"), original)
        expect(participants["stock"]("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"),
               "reject-shipment,release,reserve")
        expect(participants["payment"]("SELECT string_agg(operation,',' ORDER BY operation) FROM serial_fixture_effect;"),
               "capture,refund")
        print("DC-18 serial Saga disk-full PASS: start and claim roll back; original workflow and recovery lanes complete once")
        stop(worker)

        # The audit is the last write, after redaction and the command decision.
        operator = secrets.token_hex(32)
        audit_relation, block = restrict_empty_table(sql, "nd_management_audit", mount, tablespace)
        sql("""
            UPDATE ns_serial_saga_retention SET terminal_at=clock_timestamp()-interval '2 minutes';
            UPDATE ns_serial_saga_intent SET deadline_ms=1,due_ms=0;
        """)
        snapshot = """
            SELECT md5(row_to_json(s)::text),md5(row_to_json(r)::text),
                   md5((SELECT json_agg(i ORDER BY invocation_id)::text FROM ns_serial_saga_intent i))
            FROM ns_serial_saga s JOIN ns_serial_saga_retention r USING(saga_id);
        """
        before = sql(snapshot)
        archive = json.dumps(dict(sagaId=saga.decode(), commandId="disk-archive",
                                  expectedRevision=int(sql("SELECT revision FROM ns_serial_saga;"))))
        admin, port = start(stack, binary, "coordinator", uri, auth, trace=trace, operator=operator)
        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        expect(request(port, "/serial/archive", archive, operator), PAUSED)
        check_pause(admin, offset, audit_relation)
        expect(sql(snapshot), before)
        expect(sql("SELECT count(*) FROM nd_management_command;"), "0")
        expect(sql("SELECT count(*) FROM nd_management_audit;"), "0")
        expect(request(port, "/serial/archive-status", archive, operator), (404, b"UNKNOWN"))
        stop(admin)
        fill.unlink()
        _, port = start(stack, binary, "coordinator", uri, auth, trace=trace, operator=operator)
        applied = request(port, "/serial/archive", archive, operator)
        expect(applied[0], 200)
        expect(json.loads(applied[1])["decision"], "APPLIED")
        expect(request(port, "/serial/archive-status", archive, operator), applied)
        expect(request(port, "/serial/archive", archive, operator), applied)
        expect(begin(), (200, saga))
        expect(sql("""
            SELECT (SELECT count(*) FROM nd_management_audit),
                   (SELECT count(*) FROM ns_serial_saga WHERE input_json='null'),
                   (SELECT count(*) FROM ns_serial_saga_intent WHERE payload_json='null' AND result_json IS NOT NULL);
        """), "1|1|5")
        expect(request(port, "/serial/tick", "", auth), (200, b"IDLE"))
        print("DC-12/DC-18 Saga archive disk-full PASS: audit failure rolls back redaction, original key commits once")


def run_serial_saga_settlement(binary, mount, tablespace, pg_log):
    with ExitStack() as stack:
        uri, sql, auth, ports, participants, trace = serial_saga_services(stack, binary)
        sql("""
            CREATE TABLE fixture_saga_settlement(invocation_id text NOT NULL);
            CREATE FUNCTION fixture_record_saga_settlement() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO fixture_saga_settlement VALUES (NEW.invocation_id);
                RETURN NEW;
            END $$;
            CREATE TRIGGER fixture_saga_settlement AFTER UPDATE OF result_json ON ns_serial_saga_intent
                FOR EACH ROW WHEN (NEW.operation = 'refund' AND OLD.result_json IS NULL AND NEW.result_json IS NOT NULL)
                EXECUTE FUNCTION fixture_record_saga_settlement();
        """)
        relation, block = restrict_empty_table(sql, "fixture_saga_settlement", mount, tablespace)
        committed, reply = threading.Event(), threading.Event()
        refund_wires, evidence = [], []

        class PaymentRelay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.headers["Authorization"], f"Bearer {auth}")
                body = self.rfile.read(int(self.headers["Content-Length"]))
                intent = json.loads(body)
                status, result = request(ports["payment"], self.path, body, auth)
                if intent["operation"] == "refund":
                    expect(status, 200)
                    refund_wires.append((self.path, body))
                    if len(refund_wires) == 1:
                        expect(self.path, "/serial/dispatch")
                        evidence.append(json.dumps(dict(ref=intent["ref"], result=json.loads(result)["result"])))
                        committed.set()
                        expect(reply.wait(8), True)
                self.send_response(status)
                self.send_header("Content-Length", str(len(result)))
                self.end_headers()
                self.wfile.write(result)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), PaymentRelay))
        relay_thread = threading.Thread(target=relay.serve_forever, daemon=True)
        relay_thread.start()
        stack.callback(relay_thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(reply.set)
        worker, port = start(stack, binary, "coordinator", uri, auth, trace=dict(
            trace, PAYMENT=f"http://127.0.0.1:{relay.server_port}", SERIAL_AUTO="1"))
        wire = json.dumps(dict(key="disk-serial-refund", version=1, input="order-7"))
        status, saga = request(port, "/serial/start", wire, auth)
        expect(status, 200)
        expect(committed.wait(8), True)
        invocation = json.loads(evidence[0])["ref"]["invocationId"]
        refund_state = """
            SELECT attempt,lease_until_ms,result_json IS NULL FROM ns_serial_saga_intent WHERE invocation_id=:'id';
        """
        original_state = sql(refund_state, id=invocation)
        attempt, deadline, pending = original_state.split("|")
        expect((attempt, pending), ("1", "t"))
        expect(sql("SELECT lane FROM ns_serial_saga_worker_capacity WHERE invocation_id=:'id';", id=invocation),
               "COMPENSATION")
        fill = mount / "dc18-enospc-serial-settlement"
        fill_image(mount, fill, block)
        offset = pg_log.stat().st_size
        expect(request(port, "/serial/result", evidence[0], auth), PAUSED)
        reply.set()
        signal = "SERIAL_SAGA_STORAGE_PAUSED reason=DISK_FULL"
        wait_for(lambda: process_log(worker.pid).count(signal), lambda count: count >= 2,
                 "both pushed evidence and the worker settlement report the disk fault")
        with pg_log.open("rb") as log:
            log.seek(offset)
            errors = log.read().decode(errors="replace")
        assert sum("53100:" in line and relation in line and "No space left on device" in line
                   for line in errors.splitlines()) >= 2, errors
        expect(sql(refund_state, id=invocation), original_state)
        expect(sql("SELECT lane FROM ns_serial_saga_worker_capacity WHERE invocation_id=:'id';", id=invocation),
               "COMPENSATION")
        expect(participants["stock"]("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "0")
        expect(participants["payment"]("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
        expect(len(refund_wires), 1)
        fill.unlink()
        sql("SELECT pg_sleep_until(to_timestamp(:'deadline'::bigint/1000.0)+interval '1 millisecond');", deadline=deadline)
        wait_for(lambda: request(port, "/serial/status", saga.decode(), auth),
                 lambda answer: answer == (200, b"COMPENSATED|1|"), "refund settles by its original query after lease expiry")
        expect(refund_wires, [("/serial/dispatch", refund_wires[0][1]), ("/serial/query", refund_wires[0][1])])
        expect(request(port, "/serial/result", evidence[0], auth), (200, b"DUPLICATE"))
        expect(request(port, "/serial/start", wire, auth), (200, saga))
        expect(sql("SELECT invocation_id FROM fixture_saga_settlement;"), invocation)
        expect(sql("SELECT count(*) FROM ns_serial_saga_worker_capacity;"), "0")
        expect(participants["stock"]("SELECT count(*) FROM serial_fixture_effect WHERE operation='release';"), "1")
        expect(participants["payment"]("SELECT count(*) FROM serial_fixture_effect WHERE operation='refund';"), "1")
        print("DC-18/DC-23 serial Saga settlement disk-full PASS: original refund recovered by query, never re-dispatched")


def run(binary, *, result_only=False):
    if not __debug__:
        raise RuntimeError("run this acceptance without Python -O")
    if sys.platform != "darwin" or os.geteuid() == 0:
        raise RuntimeError("real ENOSPC fixture requires Darwin and an ordinary local user")
    with disk_image() as (mount, tablespace):
        work = Path(tempfile.mkdtemp(prefix="neton-dc18-pg-")).resolve()
        try:
            with scratch_postgres(work) as pg_log:
                with database("receiver") as (_, admin):
                    admin("CREATE TABLESPACE " + TABLESPACE + " LOCATION :'path';", path=tablespace)
                run_receiver(binary, work, mount, tablespace, pg_log)
                run_result(binary, mount, tablespace, pg_log)
                run_result(binary, mount, tablespace, pg_log, admission=True)
                run_result(binary, mount, tablespace, pg_log, settlement=True)
                run_result(binary, mount, tablespace, pg_log, dispatch_state="LEASED")
                run_result(binary, mount, tablespace, pg_log, dispatch_state="CONFIRMED")
                run_result(binary, mount, tablespace, pg_log, dispatch_state="CONFIRMED", audited=True)
                if result_only:
                    print("DC-18/DC-23 PASS: receiver and RESULT disk-full recovery")
                    return
                run_query_poll(binary, mount, tablespace, pg_log)
                run_query_poll(binary, mount, tablespace, pg_log, dispatch_state="LEASED")
                run_query_poll(binary, mount, tablespace, pg_log, dispatch_state="HANDED_OFF")
                run_event_dispatch(binary, mount, tablespace, pg_log)
                run_event_dispatch(binary, mount, tablespace, pg_log, settlement=True)
                run_event_recovery(binary, mount, tablespace, pg_log)
                run_event_reconciliation(binary, mount, tablespace, pg_log)
                run_timer_writes(binary, mount, tablespace, pg_log)
                run_payload_upload(binary, mount, tablespace, pg_log)
                run_payload_drain(binary, mount, tablespace, pg_log)
                run_direct_upload(binary, mount, tablespace, pg_log)
                run_multipart_upload(binary, mount, tablespace, pg_log)
                run_payload_reference(binary, mount, tablespace, pg_log)
                run_payload_collection(binary, mount, tablespace, pg_log)
                run_payload_collection(binary, mount, tablespace, pg_log, settlement=True)
                run_serial_saga_capacity(binary, mount, tablespace, pg_log)
                run_serial_saga_settlement(binary, mount, tablespace, pg_log)
        finally:
            if (work / "pgdata/postmaster.pid").exists():
                raise RuntimeError(f"scratch PostgreSQL did not stop; preserved fixture at {work}")
            shutil.rmtree(work)
    print("DC-18 PASS: real PostgreSQL 53100 paused the receiver; original retry committed exactly once")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--result-only", action="store_true",
                        help="Run receiver and RESULT PostgreSQL ENOSPC cases without object storage")
    args = parser.parse_args()
    run(args.binary.resolve(strict=True), result_only=args.result_only)

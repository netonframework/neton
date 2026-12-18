"""DC-03: real Neton sender/receiver; a loopback hop drops a committed receipt."""
import argparse
import getpass
import hashlib
import http.client
import json
import os
import re
import secrets
import socket
import subprocess
import tempfile
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import quote

ROOT = Path(__file__).resolve().parents[2]


def reject_async_commit(sql, table, invoke):
    # A sequence survives rollback and proves we reached the deferred trigger.
    sql(f"""
        CREATE SEQUENCE fixture_wal_calls;
        CREATE FUNCTION fixture_wal_fault() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            PERFORM nextval('fixture_wal_calls');
            SET LOCAL synchronous_commit = off;
            RETURN NULL;
        END $$;
        CREATE CONSTRAINT TRIGGER fixture_wal AFTER INSERT ON {table}
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fixture_wal_fault();
    """)
    try:
        expect(invoke(), (503, b"WAL_UNAVAILABLE"))
        expect(sql("SELECT is_called FROM fixture_wal_calls;"), "t")
        expect(sql(f"SELECT count(*) FROM {table};"), "0")
    finally:
        sql(f"DROP TRIGGER fixture_wal ON {table}; DROP FUNCTION fixture_wal_fault(); DROP SEQUENCE fixture_wal_calls;")


def expect(actual, wanted):
    if actual != wanted:
        raise AssertionError(f"expected {wanted!r}, got {actual!r}")


def request(port, path, body=None, token=None, *, traceparent=None):
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    try:
        conn.request("GET" if body is None else "POST", path, body, {
            "Content-Type": "application/json", "Connection": "close",
            **({"Authorization": "Bearer " + token} if token else {}),
            **({"traceparent": traceparent} if traceparent is not None else {}),
        })
        response = conn.getresponse()
        return response.status, response.read()
    finally:
        conn.close()


@contextmanager
def database(role, *, payload_quarantine=True, fixed_name=None):
    if fixed_name not in (None, "neton_serial_saga_test", "neton_serial_saga_test_target"):
        raise ValueError("not a reserved disposable fixture database name")
    name = fixed_name or "dc03_" + role + "_" + uuid.uuid4().hex
    user = os.environ.get("PGUSER", getpass.getuser())
    port = int(os.environ.get("PGPORT", "5432"))
    env = dict(os.environ, PGHOST="127.0.0.1", PGUSER=user, PGPORT=str(port))
    subprocess.run(["createdb", name], env=env, check=True)
    try:
        def sql(statement, **values):
            args = ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-d", name]
            for key, value in values.items():
                args.extend(["-v", f"{key}={value}"])
            return subprocess.check_output(args, env=env, input=statement, text=True).strip()
        saga = role in {"coordinator", "stock", "payment"}
        if role in {"receiver", "projection"} or saga:
            sql((ROOT / "neton-durable/sql/postgresql/V001__dc03_inbox.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V009__committed_invocation_aliases.sql").read_text())
        if role == "receiver":
            sql((ROOT / "neton-durable/sql/postgresql/V002__async_inbox.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V007__async_inbox_rejection.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V012__async_invocation_aliases.sql").read_text())
        if role in {"payload", "migration", "outbox_migration"}:
            sql((ROOT / "neton-durable/sql/postgresql/V003__payload_catalog.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V004__payload_recovery.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V008__payload_read_reservation.sql").read_text())
            if payload_quarantine:
                sql((ROOT / "neton-durable/sql/postgresql/V023__payload_quarantine.sql").read_text())
                sql((ROOT / "neton-durable/sql/postgresql/V024__payload_reader_sweep.sql").read_text())
                sql((ROOT / "neton-durable/sql/postgresql/V025__payload_reader_catalog_budget.sql").read_text())
        if role in {"migration", "outbox_migration", "receiver", "projection"} or saga:
            sql((ROOT / "neton-durable/sql/postgresql/V005__migration_batches.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V014__migration_cutover.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V016__outbox_cutover_profile.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V018__inbox_cutover.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V020__migration_activation_group.sql").read_text())
        if role in {"migration", "outbox_migration", "receiver"}:
            if role == "receiver":
                sql((ROOT / "neton-durable/sql/postgresql/V003__payload_catalog.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V011__migration_batch_bindings.sql").read_text())
        if role == "control":
            sql((ROOT / "neton-durable/sql/postgresql/V006__timers_and_commands.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V021__timer_cutover.sql").read_text())
        if role in {"outbox", "outbox_migration"}:
            sql((ROOT / "neton-durable/sql/postgresql/V010__keyed_outbox.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V013__outbox_dispatch.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V015__outbox_drain.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V006__timers_and_commands.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V017__outbox_recovery_audit.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V019__outbox_recovery_copy.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V022__outbox_delivery_trace.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V026__outbox_compaction.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V029__outbox_fanout.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V030__sender_terminal_observations.sql").read_text())
        if saga:
            sql((ROOT / "neton-saga/sql/postgresql/V001__compensation.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V002__recovery.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V003__scheduling.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V004__handoff.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V005__drained_migration.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V006__drain_deadline.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V007__saga_start_keys.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V008__whole_saga_snapshot.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V009__compensation_recovery_decision.sql").read_text())
            sql((ROOT / "neton-saga/sql/postgresql/V010__recovery_queue_profile.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V006__timers_and_commands.sql").read_text())
            sql((ROOT / "neton-durable/sql/postgresql/V021__timer_cutover.sql").read_text())
        fixtures = ("migration", "outbox") if role == "outbox_migration" else ("saga" if saga else role,)
        if role == "empty_restore":
            fixtures = ()
        for fixture in fixtures:
            sql((ROOT / f"examples/durable-dc03/sql/{fixture}.sql").read_text())
        password = quote(env.get("PGPASSWORD") or "local-fixture", safe="")
        yield f"postgresql://{quote(user, safe='')}:{password}@127.0.0.1:{port}/{name}", sql
    finally:
        subprocess.run(["dropdb", "--force", name], env=env, check=True)


def hold_table(sql, table):
    if table not in {"outbox", "nd_outbox", "nd_outbox_writer", "saga_queue", "nd_dc03_inbox", "ns_compensation", "receipt_gate", "result_gate",
                     "payload_attach_gate", "payload_read_gate", "payload_delete_gate", "payload_put_gate", "payload_renew_gate",
                     "migration_commit_gate", "timer_fire_gate", "command_commit_gate", "payload_prepare_gate"}:
        raise ValueError("not a fixture lock target")
    return _hold_fixture_lock(sql, f"LOCK TABLE {table} IN EXCLUSIVE MODE; SELECT pg_backend_pid();", table)


def hold_payload_row(sql, key):
    return _hold_fixture_lock(sql, f"SELECT pg_backend_pid() FROM nd_payload WHERE object_key='{uuid.UUID(key)}' FOR UPDATE;",
                              "payload row")


def hold_payload_reader(sql, key, token):
    return _hold_fixture_lock(sql, f"SELECT pg_backend_pid() FROM nd_payload_reader "
                              f"WHERE tenant='local' AND object_key='{uuid.UUID(key)}' "
                              f"AND token='{uuid.UUID(token)}' FOR UPDATE;", "payload reader row")


def advance_retention_clock(sql, hours):
    """Only new sessions see the future clock. Leave signed envelope fields intact."""
    sql(f"""
        CREATE SCHEMA retention_time;
        CREATE FUNCTION retention_time.clock_timestamp() RETURNS timestamptz LANGUAGE sql VOLATILE AS $$
            SELECT pg_catalog.clock_timestamp()+interval '{int(hours)} hours'
        $$;
        ALTER DATABASE :"DBNAME" SET search_path TO retention_time,pg_catalog,public;
    """)


def hold_outbox_row(sql, operation):
    return _hold_fixture_lock(sql, f"SELECT pg_backend_pid() FROM nd_outbox "
                              f"WHERE operation_id='{uuid.UUID(operation)}' FOR UPDATE;", "Outbox row")


def install_target_timeout_checks(target, *tables):
    # DC-42: set defaults before any controller can pool a target connection.
    target("""
        ALTER DATABASE :"DBNAME" SET lock_timeout = '750ms';
        ALTER DATABASE :"DBNAME" SET statement_timeout = '4s';
        ALTER DATABASE :"DBNAME" SET idle_in_transaction_session_timeout = '12s';

        CREATE FUNCTION public.dc42_check_timeouts() RETURNS trigger LANGUAGE plpgsql AS $$
        DECLARE
            actual text[];
        BEGIN
            -- A restored archive may include these triggers, but not the database defaults.
            IF current_database() <> TG_ARGV[0] THEN
                RETURN NEW;
            END IF;
            actual := ARRAY[
                (SELECT setting FROM pg_catalog.pg_settings WHERE name = 'lock_timeout'),
                (SELECT setting FROM pg_catalog.pg_settings WHERE name = 'statement_timeout'),
                (SELECT setting FROM pg_catalog.pg_settings WHERE name = 'idle_in_transaction_session_timeout')
            ];
            IF actual IS DISTINCT FROM ARRAY['750', '4000', '12000'] THEN
                RAISE EXCEPTION 'DC-42 % INSERT: expected lock/statement/idle-in-transaction ms {750,4000,12000}, got %',
                    TG_TABLE_NAME, actual;
            END IF;
            RETURN NEW;
        END $$;
    """)
    for table in tables:
        target("""
            CREATE TRIGGER dc42_check_insert BEFORE INSERT ON public.:"relation"
                FOR EACH ROW EXECUTE FUNCTION public.dc42_check_timeouts(:'DBNAME');
        """, relation=table)


@contextmanager
def _hold_fixture_lock(sql, query, label, *, commit_on_release=False):
    locker = subprocess.Popen(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-d", sql("SELECT current_database();")],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    finish = "ROLLBACK;"
    try:
        locker.stdin.write(f"BEGIN; {query}\n")
        locker.stdin.flush()
        pid = int(locker.stdout.readline())
        def wait_for(n):
            deadline = time.monotonic() + 7
            while sql(f"""
                WITH RECURSIVE waiting(pid) AS (
                    SELECT {pid} UNION
                    SELECT a.pid FROM pg_stat_activity a JOIN waiting w ON w.pid=ANY(pg_blocking_pids(a.pid))
                ) SELECT count(*)-1 FROM waiting;
            """) != str(n):
                if time.monotonic() >= deadline:
                    raise AssertionError(f"{n} writers did not reach the {label} lock")
                time.sleep(.02)
        yield wait_for
        if commit_on_release:
            finish = "COMMIT;"
    finally:
        locker.communicate(finish + "\n", timeout=5)
        expect(locker.returncode, 0)


def stop(proc):
    if proc.poll() is not None:
        return
    proc.terminate()
    try:
        proc.wait(timeout=3)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()


def start(stack, binary, role, uri, token, relay_port=None, target="ledger", saga_urls=None, attempts=8,
          operator=None, auto=False, renew=False, scheduled=False, control=None, async_inbox=False, payload=None,
          async_reject=False, cutover=None, outbox_drain=False, outbox_binding=None, outbox_lookup_port=None,
          receipt_foreign_db=None, trace=None, receipt_tenant=None, expected_start_failure=None,
          outbox_concurrency=1, outbox_retention_millis=0, outbox_retention_observer_failure=False,
          async_receipt_gate=1, outbox_fanout=False, async_terminal_intent=False):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
    (work / "config").mkdir()
    (work / "config/application.conf").write_text(
        f'[application]\nname = "dc03-{role}"\n[server]\nhost = "127.0.0.1"\nport = {port}\n')
    env = dict(os.environ, DC03_ROLE=role, DC03_TOKEN=token, DC03_DB=uri, DC03_PORT=str(port), DC03_TARGET=target,
               DC03_URL=f"http://127.0.0.1:{relay_port}/receive")
    if receipt_foreign_db is not None:
        env["DC03_RECEIPT_FOREIGN_DB"] = receipt_foreign_db
    env.pop("DC03_RECEIPT_TENANT", None)
    if receipt_tenant is not None:
        env["DC03_RECEIPT_TENANT"] = receipt_tenant
    env.update({"DC03_TRACE_" + name: value for name, value in (trace or {}).items()})
    env.update({"DC03_SAGA_" + name.upper(): url for name, url in (saga_urls or {}).items()})
    env.pop("DC03_OUTBOX_PEER", None)
    if role == "outbox" and relay_port is not None:
        env["DC03_OUTBOX_PEER"] = f"http://127.0.0.1:{relay_port}/outbox/receive"
    env.pop("DC03_OUTBOX_LOOKUP", None)
    if role == "outbox" and outbox_lookup_port is not None:
        env["DC03_OUTBOX_LOOKUP"] = f"http://127.0.0.1:{outbox_lookup_port}/outbox/lookup"
    env["DC03_OUTBOX_DRAIN"] = str(int(outbox_drain))
    env["DC03_OUTBOX_FANOUT"] = str(int(outbox_fanout))
    env["DC03_OUTBOX_CONCURRENCY"] = str(outbox_concurrency)
    env["DC03_OUTBOX_RETENTION_MILLIS"] = str(outbox_retention_millis)
    env["DC03_OUTBOX_RETENTION_OBSERVER_FAILURE"] = str(int(outbox_retention_observer_failure))
    env.pop("DC03_OUTBOX_RESOURCE", None)
    env.pop("DC03_OUTBOX_GENERATION", None)
    if outbox_binding is not None:
        resource, generation = outbox_binding
        env.update(DC03_OUTBOX_RESOURCE=resource, DC03_OUTBOX_GENERATION=str(generation))
    for name in ("RESOURCE", "PEER", "AUTHORITY_PLAN", "AUTHORITY_VERSION"):
        env.pop("DC03_MIGRATION_" + name, None)
    env.update({"DC03_MIGRATION_" + name: value for name, value in (cutover or {}).items()})
    env["DC03_SAGA_ATTEMPTS"] = str(attempts)
    env["DC03_SAGA_AUTO"] = str(int(auto))
    env["DC03_SAGA_RENEW"] = str(int(renew))
    env["DC03_SAGA_SCHEDULED"] = str(int(scheduled))
    env["DC03_ASYNC_INBOX"] = str(int(async_inbox))
    env["DC03_ASYNC_REJECT"] = str(int(async_reject))
    env["DC03_ASYNC_RECEIPT_GATE"] = str(async_receipt_gate)
    env["DC03_ASYNC_TERMINAL_INTENT"] = str(int(async_terminal_intent))
    env.pop("DC03_SAGA_OPERATOR", None)
    if operator is not None:
        env["DC03_SAGA_OPERATOR"] = operator
    env.update({"DC03_SAGA_" + key: value for key, value in (control or {}).items()})
    env.update({"DC03_PAYLOAD_" + key: value for key, value in (payload or {}).items()})
    log = stack.enter_context((work / "process.log").open("wb"))
    proc = subprocess.Popen([binary], cwd=work, env=env, stdout=log, stderr=log)
    stack.callback(stop, proc)
    if role == "receiver":
        def report_exit():
            if proc.poll() in (None, 0):
                return
            # Keep fixture tokens, connection strings and request data out of CI.
            with (work / "process.log").open("rb") as source:
                source.seek(max(0, os.fstat(source.fileno()).st_size - 16384))
                tail = source.read().decode(errors="replace")
            print("::notice::fault", re.findall(r"TRACE crash (0x[0-9a-f]+)",tail),flush=True)
            addresses = re.findall(r"^TRACE (0x[0-9a-f]+) (0x[0-9a-f]+)$", tail, re.M)
            if addresses:
                pc = int(addresses[2][0],16)
                print("::notice::PC", subprocess.check_output(["objdump","-d",f"--start-address={pc-96}", f"--stop-address={pc+48}",binary],text=True).replace("\n","|")[-2400:],flush=True)
                print("::notice::inline",subprocess.check_output(["addr2line","-f","-i","-e",binary,hex(pc)],text=True).replace("\n","|")[:1700],flush=True)
                names = subprocess.check_output(["addr2line", "-f", "-e", binary, *[pair[0] for pair in addresses]], text=True)
                print("::notice::source",names.splitlines()[4:8],flush=True)
                print("::notice::DC11 trace", [n[:175] for n in names.splitlines()[::2] if n != "??"][:40], flush=True)
                print("::notice::frames", addresses[:30], flush=True)
            errors = re.findall(r"\b[\w.]+(?:Error|Exception)\b", tail)
            frames = re.findall(r"kfun:([\w.#$]+)", tail)
            print(f"DC-03 receiver frames={frames[:12]}", flush=True)
            print(f"::notice::DC-03 receiver exit={proc.returncode}, exception types={errors[-6:]}", flush=True)
        stack.callback(report_exit)
    deadline = time.monotonic() + 20
    while proc.poll() is None and time.monotonic() < deadline:
        try:
            status, body = request(port, "/ready")
            if status == 200 and body.decode().strip('"') == role:
                if expected_start_failure is not None:
                    raise AssertionError(f"{role} became ready without required migration")
                return proc, port
        except OSError:
            pass
        time.sleep(.05)
    if expected_start_failure is not None and proc.poll() not in (None, 0):
        if expected_start_failure in (work / "process.log").read_text():
            return proc, port
    raise RuntimeError(f"{role} failed readiness (exit={proc.poll()})")


def run(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        send_uri, sender_sql = stack.enter_context(database("sender"))
        recv_uri, receiver_sql = stack.enter_context(database("receiver"))
        receiver, receiver_port = start(stack, binary, "receiver", recv_uri, token)
        observations = []

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                if self.headers["Authorization"] != "Bearer " + token:
                    self.send_error(401)
                    return
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                status, ack = request(receiver_port, "/receive", raw, token)
                identity = json.loads(raw)["identity"]
                # Independent connection: both commits must be visible BEFORE fault injection.
                row = receiver_sql("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';",
                                   id=identity["messageId"])
                expect(status, 200)
                expect(json.loads(ack)["receiptId"], row)
                expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
                observations.append((raw, ack))
                if len(observations) == 1:
                    self.close_connection = True
                    self.connection.shutdown(socket.SHUT_RDWR)
                    return
                if len(observations) == 2:
                    wrong = json.loads(ack)
                    wrong["identity"]["invocationId"] = "unrelated"
                    ack = json.dumps(wrong).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(ack)))
                self.end_headers()
                self.wfile.write(ack)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(relay.shutdown)
        sender, sender_port = start(stack, binary, "sender", send_uri, token, relay.server_port)
        mid = uuid.uuid4().hex
        msg = {"identity": {"protocolVersion": 1, "namespace": "dc03", "tenant": "local", "source": "orders",
                            "target": "ledger", "messageId": mid, "invocationId": uuid.uuid4().hex,
                            "requestDigest": hashlib.sha256(b"credit:v1:7").hexdigest()},
               "amount": 7, "expiresAt": int(time.time()) + 600}
        raw = json.dumps(msg)
        # Kill after the business INSERT, while the outbox INSERT in the same transaction is blocked.
        with ThreadPoolExecutor(1) as pool:
            with hold_table(sender_sql, "outbox") as wait_for:
                producing = pool.submit(request, sender_port, "/produce", raw, token)
                wait_for(1)
                sender.kill()
                sender.wait(timeout=5)
            try:
                producing.result()
            except (http.client.RemoteDisconnected, ConnectionResetError):
                pass
            else:
                raise AssertionError("uncommitted producer returned a response")
        counts = "SELECT (SELECT count(*) FROM orders), (SELECT count(*) FROM outbox);"
        expect(sender_sql(counts), "0|0")
        sender, sender_port = start(stack, binary, "sender", send_uri, token, relay.server_port)
        expect(request(sender_port, "/produce", raw, token), (200, b"READY"))
        sender.kill()
        sender.wait(timeout=5)
        expect(sender_sql(counts), "1|1")
        expect(len(observations), 0)
        sender, sender_port = start(stack, binary, "sender", send_uri, token, relay.server_port)
        def dispatch(outcome, attempt):
            expect(request(sender_port, "/recover", "", token), (200, outcome.encode()))
            expect(sender_sql("SELECT state,attempts FROM outbox;"), f"{'HANDED_OFF' if outcome == 'IDLE' else outcome}|{attempt}")
        dispatch("UNKNOWN", 1)
        expect(len(observations), 1)
        # No service memory may be used to reconstruct the envelope or the receipt.
        stop(sender)
        stop(receiver)
        receiver, receiver_port = start(stack, binary, "receiver", recv_uri, token)
        sender, sender_port = start(stack, binary, "sender", send_uri, token, relay.server_port)
        dispatch("UNKNOWN", 2)
        dispatch("HANDED_OFF", 3)
        expect([item[0] for item in observations], [raw.encode()] * 3)
        expect(len({ack for _, ack in observations}), 1)
        expect(sender_sql("SELECT receipt FROM outbox;"), json.loads(observations[0][1])["receiptId"])
        dispatch("IDLE", 3)
        expect(len(observations), 3)

        # Independent live deliveries of one new command still have one business effect.
        msg["identity"].update(messageId=uuid.uuid4().hex, invocationId=uuid.uuid4().hex)
        raw = json.dumps(msg)
        with ThreadPoolExecutor(2) as pool:
            with hold_table(receiver_sql, "nd_dc03_inbox") as wait_for:
                jobs = [pool.submit(request, receiver_port, "/receive", raw, token) for _ in range(2)]
                wait_for(2)
            one, two = [job.result() for job in jobs]
        expect(one[0], 200)
        expect(one, two)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "14|2")
        expect(receiver_sql("SELECT count(*) FROM nd_dc03_inbox;"), "2")
        _, second_port = start(stack, binary, "receiver", recv_uri, token, target="audit")
        msg["identity"]["target"] = "audit"
        second = request(second_port, "/receive", json.dumps(msg), token)
        expect(second[0], 200)
        expect(request(second_port, "/receive", json.dumps(msg), token), second)
        expect(json.loads(second[1])["receiptId"] != json.loads(one[1])["receiptId"], True)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "21|3")
        # A different, internally consistent command body must not inherit the original receipt.
        msg["amount"] = 9
        msg["identity"]["requestDigest"] = hashlib.sha256(b"credit:v1:9").hexdigest()
        expect(request(second_port, "/receive", json.dumps(msg), token), (409, b"ID_CONFLICT"))
        msg["identity"].update(messageId=uuid.uuid4().hex, invocationId=uuid.uuid4().hex)
        expect(request(second_port, "/receive", json.dumps(dict(msg, expiresAt=1)), token), (410, b"EXPIRED"))
        raw = json.dumps(msg)
        expect(request(second_port, "/receive", raw)[0], 401)
        receiver_sql("ALTER TABLE ledger ADD CONSTRAINT fixture_limit CHECK(balance <= 21);")
        expect(request(second_port, "/receive", raw, token)[0], 500)
        expect(receiver_sql("SELECT count(*) FROM nd_dc03_inbox;"), "3")
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "21|3")
        receiver_sql("ALTER TABLE ledger DROP CONSTRAINT fixture_limit;")
        # Statement triggers see even an empty SELECT; row triggers also see discarded conflicts.
        receiver_sql("""
            CREATE TABLE inbox_insert_witness(level_name text NOT NULL, message_id text, is_alias boolean);
            CREATE FUNCTION witness_inbox_insert() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_LEVEL='STATEMENT' THEN
                    INSERT INTO inbox_insert_witness(level_name) VALUES (TG_LEVEL);
                    RETURN NULL;
                END IF;
                INSERT INTO inbox_insert_witness VALUES (TG_LEVEL,NEW.message_id,NEW.is_alias);
                RETURN NEW;
            END $$;
            CREATE TRIGGER witness_statement BEFORE INSERT ON nd_dc03_inbox
                FOR EACH STATEMENT EXECUTE FUNCTION witness_inbox_insert();
            CREATE TRIGGER witness_row BEFORE INSERT ON nd_dc03_inbox
                FOR EACH ROW EXECUTE FUNCTION witness_inbox_insert();
            CREATE TABLE fixture_inbox_expiry_commit(message_id text PRIMARY KEY);
        """)
        witnesses = """
            SELECT level_name,message_id,is_alias FROM inbox_insert_witness
            ORDER BY level_name,message_id;
        """
        ok = request(second_port, "/receive", raw, token)
        expect(ok[0], 200)
        canonical_write = f"ROW|{msg['identity']['messageId']}|\nSTATEMENT||"
        expect(receiver_sql(witnesses), canonical_write)
        expect(request(second_port, "/receive", raw, token), ok)
        expect(receiver_sql(witnesses), canonical_write)
        expect(receiver_sql("SELECT count(*) FROM nd_dc03_inbox;"), "4")
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "30|4")

        receiver_sql("TRUNCATE inbox_insert_witness;")
        alias_id = dict(msg["identity"], messageId=uuid.uuid4().hex)
        alias_raw = json.dumps(dict(msg, identity=alias_id))
        alias = request(second_port, "/receive", alias_raw, token)
        expect(alias[0], 200)
        ack = json.loads(alias[1])
        expect(ack["identity"], alias_id)
        expect(ack["state"], "SUCCEEDED")
        expect(ack["receiptId"] != json.loads(ok[1])["receiptId"], True)
        alias_write = f"ROW|{alias_id['messageId']}|t\nSTATEMENT||"
        expect(receiver_sql(witnesses), alias_write)
        expect(request(second_port, "/receive", alias_raw, token), alias)
        expect(receiver_sql(witnesses), alias_write)
        expect(receiver_sql("SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'id' AND is_alias;",
                            id=alias_id["messageId"]), ack["receiptId"])

        # A caught expiry in a prepared JOIN commits the outer business write, not the empty INSERT.
        expired_id = dict(msg["identity"], messageId=uuid.uuid4().hex, invocationId=uuid.uuid4().hex)
        expired = json.dumps(dict(msg, identity=expired_id, expiresAt=1))
        expect(request(second_port, "/nested-expiry", expired, token), (410, b"EXPIRED"))
        expect(receiver_sql("SELECT message_id FROM fixture_inbox_expiry_commit;"), expired_id["messageId"])
        expect(receiver_sql(witnesses), alias_write)
        expect(receiver_sql("SELECT count(*),count(*) FILTER (WHERE is_alias) FROM nd_dc03_inbox;"), "5|1")
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "30|4")
        print("DC-01/DC-03 PASS: producer killed before/after commit; commit observed before lost ACK; both services restarted; wrong ACK rejected; "
              "same envelope replayed; durable receipt matched; duplicate business effect excluded")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

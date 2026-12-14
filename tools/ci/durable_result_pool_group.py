"""Move one real shared RESULT pool and an Outbox peer before a live Saga opens."""
import argparse
import hashlib
import json
import os
import re
import secrets
import subprocess
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from tempfile import TemporaryDirectory
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start
from durable_dc03 import install_target_timeout_checks
from durable_outbox_continuation_move import install_continuation_state
from durable_outbox_copy import wait_for
from result_pool_restore import restore_pool
from saga_forward_cutover import kill, unread_post
from saga_recovery_capacity import process_log
from serial_saga_runtime import run as serial_saga


def post(port, path, auth, body=""):
    return request(port, path, json.dumps(body) if isinstance(body, dict) else body, auth)


def checked(result, action):
    status, body = result
    assert status == 200, (action, status, body)
    return body


def verify_outbox_restore(stack, binary, auth, middle, plan, continuations, *, slots):
    uri, sql, (resource, epoch), _ = middle
    standby, restored = stack.enter_context(database("outbox_migration"))
    restored("UPDATE nd_outbox_writer SET resource_id=:'id',generation=:'epoch',writable=false;",
             id=resource, epoch=epoch)
    hooks = ROOT / "neton-durable/sql/postgresql/backup"
    with TemporaryDirectory() as work:
        archive = Path(work) / "middle.sql"
        subprocess.run(["pg_dump", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", archive, uri], check=True)
        command = ["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", standby,
                   "-v", f"restored_database={restored('SELECT current_database();')}", "-v", f"restored_resource={resource}",
                   "-v", f"restored_generation={epoch+1}", "-f", hooks / "prepare_outbox_restore.sql", "-f", archive]
        cleanup = ["-f", hooks / "quarantine_restored_outbox.sql"]
        for fault in (
            "UPDATE public.nd_outbox_successor SET group_receipts=jsonb_set(group_receipts,'{0,manifestVersion}','99')",
            "DELETE FROM public.nd_outbox_successor",
        ):
            damaged = subprocess.run(command + ["-c", f"""
                ALTER TABLE public.nd_outbox_successor DISABLE TRIGGER nd_keep_outbox_successor;
                {fault};
                ALTER TABLE public.nd_outbox_successor ENABLE TRIGGER nd_keep_outbox_successor;
            """] + cleanup, capture_output=True, text=True)
            assert damaged.returncode and "Inconsistent restored Outbox successor" in damaged.stderr, damaged.stderr
            expect(restored("SELECT generation FROM nd_outbox_writer;"), str(epoch))
            expect(restored("SELECT count(*) FROM nd_migration_activation;"), "0")
        if continuations:
            damaged = subprocess.run(command + ["-c", """
                ALTER TABLE public.nd_outbox_continuation_move DISABLE TRIGGER nd_keep_outbox_continuation_move;
                DELETE FROM public.nd_outbox_continuation_move WHERE side='SOURCE';
                ALTER TABLE public.nd_outbox_continuation_move ENABLE TRIGGER nd_keep_outbox_continuation_move;
            """] + cleanup, capture_output=True, text=True)
            assert damaged.returncode and "Inconsistent restored Outbox continuation link" in damaged.stderr, damaged.stderr
            expect(restored("SELECT generation FROM nd_outbox_writer;"), str(epoch))
            expect(restored("SELECT count(*) FROM nd_migration_activation;"), "0")
        subprocess.run(command + cleanup, check=True, capture_output=True)
    expect(restored("SELECT generation,writable FROM nd_outbox_writer;"), f"{epoch+1}|f")
    tables = ["nd_outbox_successor", "nd_migration_retirement", "nd_migration_activation", "nd_submission"]
    sealed = ["nd_outbox_successor"]
    if slots:
        sealed.append("nd_submission_slot")
        inventory = ("SELECT count(*),jsonb_object_agg(slot,operation_id) "
                     "FILTER (WHERE operation_id IS NOT NULL) FROM nd_submission_slot;")
        expect(restored(inventory), sql(inventory))
        expect(restored("SELECT count(*),count(operation_id) FROM nd_submission_slot;"), "4096|4")
    for relation in sealed:
        # DELETE on the successor hits the older statement-level immutability guard first.
        expect(restored("SELECT tgenabled,tgtype FROM pg_trigger WHERE tgrelid=:'table'::regclass "
                        "AND tgname='nd_restored_outbox_quarantine';", table="public." + relation), "A|62")
        blocked = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", standby,
                                  "-c", f"INSERT INTO public.{relation} SELECT * FROM public.{relation} WHERE false"],
                                 capture_output=True, text=True)
        assert blocked.returncode and "quarantined" in blocked.stderr, (relation, blocked.stderr)
    if continuations:
        tables.extend(["nd_outbox_continuation_move", "nd_outbox_continuation", "nd_outbox_continuation_import",
                       "fixture_continuation_workflow", "fixture_continuation_effect"])
    for table in tables:
        query = f"SELECT to_jsonb(t) FROM {table} t ORDER BY 1;"
        expect(restored(query), sql(query))
    _, control = start(stack, binary, "migration", standby, auth, cutover={"RESOURCE": plan["sourceResource"]})
    expect(post(control, "/migration/cutover/retirement", auth, dict(plan=plan)), (409, b"CONFLICT"))
    print("DC-21 Outbox successor PASS: damaged restore rolled back, complete archive is not authoritative")


class RegroupContinuations:
    def __init__(self, auth, deadline):
        self.auth = auth
        self.deadline = deadline
        self.writers = []

    def install(self, stack, binary, uri, sql, binding):
        install_continuation_state(sql)
        with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_FIXTURE="1"):
            _, port = start(stack, binary, "outbox", uri, self.auth, outbox_binding=binding)
        self.writers.append((port, sql))
        if len(self.writers) == 1:
            sql("""
                INSERT INTO nd_outbox_continuation_profile
                SELECT singleton,resource_id,generation,5,2 FROM nd_outbox_writer WHERE singleton;
            """)
            self.spent = checked(self.call(port, "alpha/begin", key="already-spent"), "spent parent").decode()
            self.pending = checked(self.call(port, "beta/begin", key="not-yet-spent"), "pending parent").decode()
            self.reserved = sql("""
                SELECT child_operation_id FROM nd_outbox_continuation WHERE parent_operation_id=:'parent';
            """, parent=self.pending)
        else:
            self.reject(port)

    def spend(self):
        port, _ = self.writers[0]
        self.child = checked(self.call(port, "alpha/redeem", parent=self.spent), "spent child")
        assert self.reserved and self.reserved != self.child.decode()
        expect(self.call(port, "beta/normal", key="must-pause"), (503, b"ADMISSION_REJECTED"))

    def call(self, port, route, **values):
        return post(port, "/continuation/" + route, self.auth, dict(deadline=self.deadline, **values))

    def reject(self, port):
        expect(self.call(port, "beta/redeem", parent=self.pending), (503, b"WRITER_UNAVAILABLE"))

    def activated(self, binding):
        port, sql = self.writers[-1]
        expect(sql("SELECT resource_id,generation,physical_limit,continuation_reserve FROM nd_outbox_continuation_profile;"),
               f"{binding[0]}|{binding[1]}|5|2")
        expect(self.call(port, "alpha/begin", key="already-spent"), (200, self.spent.encode()))
        expect(self.call(port, "beta/begin", key="not-yet-spent"), (200, self.pending.encode()))
        expect(self.call(port, "alpha/redeem", parent=self.spent), (200, self.child))
        expect(self.call(port, "beta/normal", key="must-pause"), (503, b"ADMISSION_REJECTED"))
        expect(sql("SELECT child_operation_id FROM nd_outbox_continuation WHERE parent_operation_id=:'parent';",
                   parent=self.pending), self.reserved)
        for old, _ in self.writers[:-1]:
            self.reject(old)
        for _, store in self.writers:
            expect(store("SELECT count(*) FROM fixture_continuation_effect;"), "1")
            expect(store("SELECT count(*) FROM nd_submission WHERE operation_id=:'id';", id=self.reserved), "0")

    def redeem_final(self, writer_count):
        expect(len(self.writers), writer_count)
        port, sql = self.writers[-1]
        for _ in range(2):
            expect(self.call(port, "beta/redeem", parent=self.pending), (200, self.reserved.encode()))
        for old, store in self.writers[:-1]:
            self.reject(old)
            expect(store("SELECT count(*) FROM fixture_continuation_effect;"), "1")
        expect(sql("SELECT count(*) FROM fixture_continuation_effect;"), "2")
        for table in ("fixture_continuation_effect", "nd_submission", "nd_outbox"):
            column = "id" if table == "fixture_continuation_effect" else "operation_id"
            expect(sql(f"SELECT count(*) FROM {table} WHERE {column}=:'id';", id=self.reserved), "1")
        print(f"Grouped Outbox continuations PASS: original replies across {writer_count} writers, one redemption")


def prepare_outbox(stack, binary, auth, deadline, migration, *, prior=None, continuations=None, slots=False):
    target_uri, target = stack.enter_context(database("outbox_migration"))
    if slots:
        target((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
    token = "group-outbox-controller"
    if prior:
        (source_uri, source, writer_binding, original), previous, proof = prior
        source((ROOT / "neton-durable/sql/postgresql/V071__outbox_successor.sql").read_text())
        if continuations:
            source((ROOT / "neton-durable/sql/postgresql/V072__outbox_continuation_successor.sql").read_text())
        src, dst = ("outbox-next:" + previous["receiptId"], 8), ("group-outbox-third", 9)
    else:
        source_uri, source = stack.enter_context(database("outbox_migration"))
        src, dst = ("group-outbox-source", 7), ("group-outbox-target", 8)
        writer_binding = src
        source("UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',writable=true;",
               resource=src[0], epoch=src[1])
    target("UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',writable=false;",
           resource=dst[0], epoch=dst[1])
    move = dict(migration=migration, sourceResource=src[0], sourceEpoch=src[1],
                targetResource=dst[0], targetEpoch=dst[1], targetIncarnation=str(uuid.uuid4()))
    env = {}
    if continuations:
        if not prior:
            continuations.install(stack, binary, source_uri, source, writer_binding)
        continuations.install(stack, binary, target_uri, target, dst)
        offer_proc, offer = start(stack, binary, "outbox", target_uri, auth, outbox_binding=dst, outbox_drain=True)
        env["DC03_OUTBOX_CONTINUATION_PEER"] = f"http://127.0.0.1:{offer}"
    with patch.dict(os.environ, env):
        export_proc, writer = start(stack, binary, "outbox", source_uri, auth, outbox_binding=writer_binding, outbox_drain=True)
    operation = checked(post(writer, "/outbox/submit", auth,
                             dict(key="group-peer-event", payload="7", deadline=deadline)), "submit")
    if prior:
        expect(operation, original)
    if continuations:
        if not prior:
            continuations.spend()
        offered = json.loads(checked(post(offer, "/outbox/continuation-offer", auth, move), "offer"))
        expect(offered["move"], move)
        drain = dict(move=move, graceMillis=60000)
        if prior:
            for wrong in (writer_binding[0], "outbox-next:" + str(uuid.uuid4())):
                expect(post(writer, "/outbox/continuation-drain", auth, dict(drain, move=dict(move, sourceResource=wrong))),
                       (409, b"CONFLICT"))
            expect(source("SELECT writable,drain_deadline IS NULL FROM nd_outbox_writer;"), "t|t")
            expect(source("SELECT count(*) FROM nd_outbox_continuation_move WHERE side='SOURCE';"), "0")
        until = checked(post(writer, "/outbox/continuation-drain", auth, drain), "drain")
        expect(post(writer, "/outbox/continuation-drain", auth, drain), (200, until))
        if prior:
            expect(source("SELECT source_resource,prior_activation,offer_id FROM nd_outbox_continuation_move WHERE side='SOURCE';"),
                   f"{writer_binding[0]}|{previous['receiptId']}|{offered['offerId']}")
    else:
        checked(post(writer, "/outbox/drain", auth, "60000"), "drain")
        source("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 millisecond';")
    expect(post(writer, "/outbox/freeze", auth), (200, b"true"))
    digest = checked(post(writer, "/outbox/manifest", auth), "manifest").decode()
    pages = []
    cursor = dict(limit=1)
    # Four messages, two reservations and one profile in the continuation case.
    for _ in range(7 if continuations else 1):
        page = json.loads(checked(post(writer, "/outbox/export", auth, cursor), "export"))
        pages.append(page)
        cursor = dict(after=page["last"], limit=1)
    expect(post(writer, "/outbox/export", auth, cursor), (404, b"NOT_FOUND"))
    kill(export_proc)
    if continuations:
        kill(offer_proc)
    plan = dict(move, sourceSnapshotDigest=digest, outboxManaged=True)
    plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    member = dict(plan=plan, manifestVersion=len(pages), manifestDigest=digest)
    _, reserve = start(stack, binary, "migration", target_uri, auth, cutover={"RESOURCE": dst[0]})
    def source_control():
        return start(stack, binary, "migration", source_uri, auth,
                     cutover={"RESOURCE": src[0], "PEER": f"http://127.0.0.1:{reserve}"})

    if prior:
        route = "/migration/cutover/prepare-outbox-successor"
        request_body = dict(plan=plan, token=token)
        controls = "SELECT to_jsonb(c) FROM nd_migration_control c ORDER BY resource_id;"
        before = source(controls)
        with patch.dict(os.environ, DC03_PREVIOUS_OUTBOX=json.dumps(previous),
                        DC03_OUTBOX_COMPLETION=json.dumps(dict(proof, activations=[previous]))):
            controller, origin = source_control()
            expect(post(origin, route, auth, request_body), (409, b"CONFLICT"))
            kill(controller)
        with patch.dict(os.environ, DC03_PREVIOUS_OUTBOX=json.dumps(previous), DC03_OUTBOX_COMPLETION=json.dumps(proof)):
            controller, origin = source_control()
            expect(post(origin, route, auth, dict(request_body, plan=dict(plan, sourceSnapshotDigest="0" * 64))),
                   (409, b"CONFLICT"))
            expect(source(controls), before)
            expect(source("SELECT count(*) FROM nd_outbox_successor;"), "0")
            with unread_post(origin, route, json.dumps(request_body), auth):
                wait_for(lambda: source("SELECT count(*) FROM nd_outbox_successor;"), lambda n: n == "1",
                         "commit Outbox successor before controller stop")
                kill(controller)
            _, origin = source_control()
            expect(post(origin, route, auth, request_body), (200, b"PREPARED"))
            expect(post(origin, route, auth, dict(request_body, plan=dict(plan, targetResource="different"))),
                   (409, b"CONFLICT"))
        expect(source("SELECT receipt_id FROM nd_migration_activation;"), previous["receiptId"])
        expect(source("SELECT count(*) FROM nd_outbox;"), "4" if continuations else "1")
    else:
        _, origin = source_control()

    def cut(port, action, version, **extra):
        return post(port, f"/migration/cutover/{action}", auth,
                    dict(plan=plan, token=token, version=version, digest=digest, **extra))

    def bind(group, members, pool_retirement_origin, extra_origins, pool_resource="result-pool-source"):
        for sql, resource, pinned in ((source, src[0], ""), (target, dst[0], group)):
            if prior and sql is source:
                continue
            sql("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:'resource',:'migration',:'planDigest',:'token',clock_timestamp()+interval '10 min','FROZEN');
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,outbox_managed,activation_group)
                VALUES (:'resource',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                    :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true,NULLIF(:'pinned',''));
            """, resource=resource, token=token, pinned=pinned, **plan)
        peer_urls = {src[0]: f"http://127.0.0.1:{origin}", pool_resource: pool_retirement_origin}
        peer_urls.update(extra_origins)
        with patch.dict(os.environ, DC03_MIGRATION_GROUP_RETIREMENT_PEERS=json.dumps(peer_urls)):
            _, importer = start(stack, binary, "migration", target_uri, auth, cutover={"RESOURCE": dst[0]})
        for index, page in enumerate(pages):
            checked(post(importer, "/migration/cutover/copy-outbox", auth,
                         dict(plan=plan, token=token, id=f"peer-page-{index}" if index else "peer-page",
                              expectedVersion=index, cursor=index, nextCursor=index + 1, page=page)), "peer copy")
        expect(cut(origin, "verify", 0), (200, b"VERIFIED"))
        expect(cut(importer, "verify", len(pages)), (200, b"VERIFIED"))

        def retire():
            return json.loads(checked(cut(origin, "retire-outbox", 0), "peer retire"))

        def lookup(_):
            return cut(importer, "grouped-activation", len(pages), expectedGroup=group)

        def activate():
            receipt = json.loads(checked(post(importer, "/migration/cutover/activate-grouped-outbox", auth,
                dict(member=member, members=members, token=token, expectedGroup=group)), "peer open"))
            expect(receipt, json.loads(checked(lookup(None), "peer activation lookup")))
            expect(receipt["activationGroup"], group)
            expect(target("SELECT writable FROM nd_outbox_writer;"), "t")
            if continuations:
                continuations.activated(dst)
            for pin in (None, "0" * 64, group):
                config = dict(RESOURCE=dst[0], PEER=peer_urls[src[0]], AUTHORITY_PLAN=json.dumps(plan),
                              AUTHORITY_VERSION=str(len(pages)))
                if pin is not None:
                    config["AUTHORITY_GROUP"] = pin
                process, port = start(stack, binary, "migration", target_uri, auth, cutover=config)
                if pin != group:
                    expect(post(port, "/outbox/authority-submit", auth,
                                dict(key="never-submitted", payload="8", deadline=deadline)), (503, b"UNKNOWN"))
                for key, proven in (("group-peer-event", (200, operation)), ("never-submitted", (404, b"NOT_FOUND"))):
                    expect(post(port, "/outbox/authority-find", auth, dict(key=key)),
                           proven if pin == group else (503, b"UNKNOWN"))
                kill(process)

        return retire, lookup, activate

    return member, origin, bind, (target_uri, target, dst, operation)


def run(binary, *, mixed=False, successor=False, regroup=False, regroup_continuations=False, mixed_continuations=False,
        regroup_mixed=False, reclaim_middle=False):
    if reclaim_middle:
        regroup_mixed = True
    if regroup_mixed:
        mixed = regroup_continuations = True
    if mixed_continuations:
        mixed = True
    if regroup_continuations:
        regroup = successor = True
    assert not regroup or successor
    assert not (mixed and successor) or regroup_mixed
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("receiver"))
        target_uri, target = stack.enter_context(database("receiver"))
        sender_uri, sender = stack.enter_context(database("outbox"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        stores = [source, target]
        if successor:
            third_uri, third = stack.enter_context(database("receiver"))
            stores.append(third)
        for sql in stores:
            for number in (32, 33, 37, 44, 45, 48, 57, 59) + ((69, 70) if successor else ()):
                file, = migrations.glob(f"V{number:03d}__*.sql")
                sql(file.read_text())
            if not mixed or reclaim_middle:
                sql((migrations / "V047__async_result_recovery_audit.sql").read_text())
                sql((migrations / "V076__result_evidence_immutability.sql").read_text())
            sql((migrations / "V075__result_pool_checked_release.sql").read_text())
            sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
        install_target_timeout_checks(target, "nd_result_pool_move", "nd_migration_batch", "nd_migration_activation")
        a, b, empty = "dc03", "dc03-alt", "dc03-empty"
        scopes = {ns: dict(namespace=ns, tenant="local", source="orders", target="ledger") for ns in (a, b, empty)}
        source("""
            INSERT INTO nd_async_result_pool VALUES ('outcomes',2);
            INSERT INTO nd_async_result_pool_member VALUES ('dc03','local','orders','ledger','outcomes'),
              ('dc03-alt','local','orders','ledger','outcomes'),('dc03-empty','local','orders','ledger','outcomes');
        """)
        auth, push_auth = secrets.token_hex(32), secrets.token_hex(32)
        expiry = int(source("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        migration = "frozen-versions" if mixed else "result-pool-saga-group"
        continuations = RegroupContinuations(auth, expiry) if regroup_continuations or mixed_continuations else None
        peer, peer_port, bind_peer, middle_outbox = prepare_outbox(
            stack, binary, auth, expiry, migration, continuations=continuations, slots=reclaim_middle)
        senders, operations, envelopes = {}, {}, {}
        for namespace in (a, b):
            with patch.dict(os.environ, DC03_RESULT_NAMESPACE=namespace,
                            DC03_RESULT_PEER_LEDGER="http://127.0.0.1:1", DC03_RESULT_PEER_AUDIT="http://127.0.0.1:1",
                            DC03_RESULT_PUSH_TOKEN_LEDGER=push_auth):
                _, senders[namespace] = start(stack, binary, "outbox", sender_uri, auth)
            identity = dict(scopes[namespace], protocolVersion=1, messageId=f"{namespace}-message",
                            invocationId=f"{namespace}-call", requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
            envelopes[namespace] = dict(identity=identity, amount=7, expiresAt=expiry)
            registered = post(senders[namespace], "/outbox/results/register", auth,
                dict(key="group-pool-transfer", retentionUntil=expiry + 600, targets=[dict(identity=identity, acceptUntil=expiry)]))
            operations[namespace] = checked(registered, "register original RESULT target").decode()

        observed = Queue()
        roots = {a: "1" * 32, b: "2" * 32}
        attempts = {a: [], b: []}
        trace_sql = "SELECT namespace,receiver_trace_id,receiver_parent_span_id FROM nd_async_inbox ORDER BY namespace;"
        dropped, allow_ack = threading.Event(), threading.Event()
        first = True
        lock = threading.Lock()

        class ResultRelay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                nonlocal first
                expect(self.path, "/result")
                expect(self.headers["Authorization"], "Bearer " + push_auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                wire = json.loads(raw)
                namespace = wire["receipt"]["identity"]["namespace"]
                match = re.fullmatch(rf"00-{roots[namespace]}-([0-9a-f]{{16}})-00", self.headers["traceparent"] or "")
                assert match and int(match[1], 16), "missing original trace or invalid RESULT attempt span"
                expect(self.headers["tracestate"], None)
                expect(self.headers["baggage"], None)
                ack = checked(post(senders[namespace], "/outbox/results/observe", push_auth, raw), "record RESULT")
                expect(json.loads(ack), dict(protocolVersion=1, result=wire))
                with lock:
                    attempts[namespace].append(match[1])
                    loses_ack, first = first, False
                observed.put((namespace, raw))
                if loses_ack:
                    assert dropped.wait(45)
                    return
                assert allow_ack.wait(45)
                self.send_response(200)
                self.send_header("Content-Length", str(len(ack)))
                self.end_headers()
                self.wfile.write(ack)

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), ResultRelay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(dropped.set)
        stack.callback(allow_ack.set)

        def boot(db, namespace):
            with patch.dict(os.environ, DC03_RESULT_NAMESPACE=namespace, DC03_RESULT_HTTP_TIMEOUT_MS="45000",
                            DC03_RESULT_SCAN_GATE="1",
                            DC03_RECEIVER_RESULT_TRACE="1", DC03_RESULT_ATTEMPT_DIAGNOSTICS="1",
                            DC03_ASYNC_RESULT_URL=f"http://127.0.0.1:{relay.server_port}/result",
                            DC03_ASYNC_RESULT_TOKEN=push_auth, DC03_ASYNC_RESULT_OPERATION=operations[namespace],
                            DC03_ASYNC_RESULT_DEADLINE=str(expiry + 600), DC03_ASYNC_RESULT_POOL="outcomes"):
                return start(stack, binary, "receiver", db, auth, async_inbox=True)

        payload_env = {}

        def control(*, unreachable=False, destination=target_uri):
            endpoints = dict(payload_env)
            if unreachable and endpoints:
                endpoints["DC03_POOL_PAYLOAD_ORIGIN"] = "http://127.0.0.1:1"
            with patch.dict(os.environ, DC03_RESULT_POOL_TARGET_DB=destination, DC03_POOL_PEER_PLAN=json.dumps(peer["plan"]),
                            DC03_POOL_PEER_ORIGIN=f"http://127.0.0.1:{1 if unreachable else peer_port}", **endpoints):
                return start(stack, binary, "control", source_uri, auth)

        proc, port = control()

        def pool(op, body):
            return post(port, f"/pool/{op}", auth, body)

        def accept(receiver, namespace, op="accept", envelope=None, *, original=False):
            root = roots[namespace] if original else "f" * 32
            return request(receiver, f"/async/{op}", json.dumps(envelope or envelopes[namespace]), auth,
                           traceparent=f"00-{root}-{'3' * 16}-00")

        def charges(sql):
            return sql("SELECT receipt_id FROM nd_async_result_pool_charge ORDER BY receipt_id;").splitlines()

        def verify_restore(activated):
            restored_uri, restored = restore_pool(stack, target_uri, target, original_charges, activated)
            expect(restored(trace_sql), original_traces)
            controller, channel = control(destination=restored_uri)
            for op in ("activation", "open-grouped", "copy"):
                expect(post(channel, f"/pool/{op}", auth, bindings), (409, b"REFUSED"))
            lookup = dict(bindings, scope=scopes[a], receipt=receipt_a)
            expect(post(channel, "/pool/lookup", auth, lookup), (200, b"UNKNOWN"))
            kill(controller)
            # The restored A has a pending RESULT; B has not yet executed its effect.
            with _hold_fixture_lock(restored, gate, "start both restored worker pairs") as waiting:
                receivers = {ns: boot(restored_uri, ns) for ns in (a, b)}
                waiting(4)
            for ns, (_, channel) in receivers.items():
                for op in ("accept", "result"):
                    expect(accept(channel, ns, op), (503, b"UNKNOWN"))
            for worker, _ in receivers.values():
                kill(worker)
            expect(restored("SELECT balance,applies FROM ledger;"), "0|0")
            expect(charges(restored), original_charges if activated else [])
            expect(restored("SELECT state FROM nd_async_result_outbox;"), "PENDING")
            expect([len(attempts[a]), len(attempts[b])], [1, 0])

        move = dict(poolId="outcomes", outstandingLimit=2, scopes=list(scopes.values()), offerId=str(uuid.uuid4()),
                    migration=migration, sourceResource="result-pool-source", sourceEpoch=1,
                    targetResource="result-pool-target", targetEpoch=2, targetIncarnation="8ccaab66-2096-4d8b-9e70-e4116257b588")
        gate = "SELECT pg_backend_pid() FROM receipt_gate WHERE id=1 FOR UPDATE;"
        source("""
            CREATE FUNCTION check_result_claim_limits() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF (SELECT count(*) FROM
                    (VALUES ('lock_timeout',5000), ('statement_timeout',8000),
                            ('idle_in_transaction_session_timeout',15000)) limits(name,cap)
                    WHERE (SELECT setting FROM pg_settings s WHERE s.name=limits.name)::int BETWEEN 1 AND cap) <> 3 THEN
                    RAISE EXCEPTION 'Unbounded RESULT claim';
                END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER check_result_claim BEFORE UPDATE ON nd_async_result_outbox
                FOR EACH ROW WHEN (NEW.state='LEASED' AND NEW.attempts>OLD.attempts)
                EXECUTE FUNCTION check_result_claim_limits();
        """)
        with _hold_fixture_lock(source, gate, "accept A before the first worker scan") as waiting:
            old_a, port_a = boot(source_uri, a)
            waiting(2)
            status, body = accept(port_a, a, original=True)
            expect(status, 202)
            receipt_a = json.loads(body)["receiptId"]
        namespace, original_wire = observed.get(timeout=12)
        expect(namespace, a)
        expect(json.loads(original_wire)["receipt"]["receiptId"], receipt_a)
        source_effects = re.findall(r"^INBOX_EFFECT_LOG (.+)$", process_log(old_a.pid), re.MULTILINE)
        expect(len(source_effects), 1)
        with _hold_fixture_lock(source, gate, "stop B after durable acceptance before any business work") as waiting:
            old_b, port_b = boot(source_uri, b)
            waiting(2)
            status, body = accept(port_b, b, original=True)
            expect(status, 202)
            receipt_b = json.loads(body)["receiptId"]
            assert "INBOX_EFFECT_LOG" not in process_log(old_b.pid)
            kill(old_b)
        original_charges = sorted((receipt_a, receipt_b))
        original_traces = source(trace_sql)
        parents = {}
        for scope, root, parent in (row.split("|") for row in original_traces.splitlines()):
            expect(root, roots[scope])
            assert re.fullmatch(r"[0-9a-f]{16}", parent) and int(parent, 16)
            parents[scope] = parent
        expect(set(parents), {a, b})
        expect(charges(source), original_charges)
        expect(source("SELECT result IS NULL FROM nd_async_inbox WHERE receipt_id=:'id';", id=receipt_b), "t")
        expect(source("SELECT count(*) FROM nd_async_result_outbox WHERE receipt_id=:'id';", id=receipt_b), "0")
        expect(source("SELECT balance,applies FROM ledger;"), "7|1")
        checked(pool("reserve", move), "reserve original pool")
        expect(pool("reserve", dict(move, scopes=[scopes[a], scopes[b]])), (409, b"REFUSED"))
        kill(old_a)
        dropped.set()
        source("UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second' WHERE receipt_id=:'id';", id=receipt_a)

        plan = json.loads(checked(pool("freeze", move), "freeze pool"))
        expect(plan["snapshot"]["chargeIds"], original_charges)
        expect([x["rows"] for x in plan["snapshot"]["scopes"]], [1, 1, 0])
        expect(plan["snapshot"]["offer"]["move"]["scopes"], list(scopes.values()))
        version = 2
        member = dict(plan=plan["cutover"], manifestVersion=version, manifestDigest=plan["cutover"]["sourceSnapshotDigest"])
        bindings = None
        # Adapt the pinned Outbox reader to the actual pool retirement endpoint, never fabricate proof.
        class PoolRetirementRelay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                expect(self.path, "/migration/cutover/retirement")
                expect(self.headers["Authorization"], "Bearer " + auth)
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                expect(body["plan"], bindings["plan"]["cutover"])
                status, raw = pool("retirement", bindings)
                if (status, raw) == (200, b"UNKNOWN"):
                    status = 404
                self.send_response(status)
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        evidence = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), PoolRetirementRelay))
        thread = threading.Thread(target=evidence.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(evidence.shutdown)
        retirement_origin = f"http://127.0.0.1:{evidence.server_port}"

        retire_peer = lookup_peer = None

        def prepare(expected=None, payload=None, origin=None):
            nonlocal proc, port, payload_env, bindings, retire_peer, lookup_peer
            members = [member, peer]
            if payload is not None:
                members.append(payload)
                payload_env = dict(DC03_POOL_PAYLOAD_PLAN=json.dumps(payload["plan"]), DC03_POOL_PAYLOAD_ORIGIN=origin)
                kill(proc)
                proc, port = control()
            binding = dict(plan=plan, version=version, members=members)
            group = checked(pool("group-digest", binding), "derive original group").decode()
            if payload is not None:
                expect(group, expected)
                expect(pool("group-digest", dict(binding, members=[member, peer])), (409, b"REFUSED"))
            wrong_group = ("1" if group[0] == "0" else "0") + group[1:]
            bindings = dict(binding, group=group)
            refused = (409, b"REFUSED")
            expect(pool("copy", dict(bindings, group=wrong_group)), refused)
            expect(target("SELECT count(*) FROM nd_inbox_cutover;"), "0")
            target("""
                CREATE SEQUENCE pool_page_seen;
                CREATE FUNCTION damage_pool_page() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    NEW.received_at := NEW.received_at + interval '1 microsecond';
                    PERFORM nextval('pool_page_seen');
                    RETURN NEW;
                END $$;
                CREATE TRIGGER damage_pool_page BEFORE INSERT ON nd_async_inbox
                    FOR EACH ROW EXECUTE FUNCTION damage_pool_page();
            """)
            expect(pool("copy", bindings), refused)
            expect(target("SELECT is_called FROM pool_page_seen;"), "t")
            expect(target("""SELECT cursor_pos,manifest_version,(SELECT count(*) FROM nd_migration_batch),
                            (SELECT count(*) FROM nd_async_inbox),(SELECT count(*) FROM nd_result_pool_move_work)
                            FROM nd_migration_control;"""), "0|0|0|0|0")
            target("DROP TRIGGER damage_pool_page ON nd_async_inbox;")
            print("DC-50 grouped RESULT PASS: changed first acceptance cannot advance the pool cursor")
            target("""
                CREATE SEQUENCE verification_fault;
                CREATE FUNCTION damage_verification() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    ALTER TRIGGER nd_guard_async_result_pool_charge ON nd_async_result_pool_charge
                        RENAME TO changed_charge_contract;
                    PERFORM nextval('verification_fault');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER damage_verification AFTER UPDATE OF verified_version ON nd_migration_control
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.verified_version IS NOT NULL)
                    EXECUTE FUNCTION damage_verification();
            """)
            expect(pool("copy", bindings), refused)
            expect(target("SELECT is_called FROM verification_fault;"), "t")
            expect(target("SELECT count(*) FROM pg_trigger WHERE tgrelid='nd_async_result_pool_charge'::regclass "
                          "AND tgname='nd_guard_async_result_pool_charge';"), "1")
            expect(target(trace_sql), original_traces)
            expect(target("SELECT phase,manifest_version,verified_version IS NULL,verified_digest IS NULL "
                          "FROM nd_migration_control;"), f"FROZEN|{version}|t|t")
            expect(source("SELECT count(*) FROM nd_migration_retirement;"), "0")
            expect(pool("retire", bindings), refused)
            checkpoint = "SELECT batch_id,receipt_id FROM nd_migration_batch ORDER BY batch_id;"
            copied = target(checkpoint)
            expect(len(copied.splitlines()), version)
            target("DROP TRIGGER damage_verification ON nd_migration_control;")
            expect(int(checked(pool("copy", bindings), "copy and verify grouped pool")), version)
            expect(target(checkpoint), copied)
            expect(int(checked(pool("copy", bindings), "recover original grouped copy")), version)
            expect(pool("retire", dict(bindings, group=wrong_group)), refused)
            expect(source("SELECT count(*) FROM nd_migration_retirement;"), "0")
            expect(pool("open", bindings), refused)
            expect(pool("open-grouped", dict(bindings, group=wrong_group)), refused)
            expect(pool("activation", bindings), (200, b"UNKNOWN"))
            lookup = dict(bindings, scope=scopes[a], receipt=receipt_a)
            expect(pool("lookup", lookup), (200, b"UNKNOWN"))

            origins = {payload["plan"]["sourceResource"]: origin} if payload else {}
            retire_peer, lookup_peer, open_peer = bind_peer(group, members, retirement_origin, origins)
            retirement = json.loads(checked(pool("retire", bindings), "retire original pool"))
            expect(json.loads(checked(pool("retirement", bindings), "read original retirement")), retirement)
            expect(post(peer_port, "/migration/cutover/retirement", auth, dict(plan=peer["plan"])), (404, b"NOT_FOUND"))
            expect(pool("open-grouped", bindings), refused)
            expect(target("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "0")
            expect(charges(target), [])
            expect(pool("lookup", lookup), (200, b"UNKNOWN"))

            def lookup_pool(_):
                result = pool("activation", bindings)
                return (404, b"UNKNOWN") if result == (200, b"UNKNOWN") else result

            def open_pool():
                nonlocal proc, port
                verify_restore(activated=False)
                # A nontransactional sequence proves the fault ran after the phase
                # change, rather than a missing peer receipt refusing admission.
                target("""
                    CREATE SEQUENCE activation_fault;
                    CREATE FUNCTION damage_activation() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE nd_async_inbox SET receiver_trace_id=NULL,receiver_parent_span_id=NULL
                            WHERE receiver_trace_id IS NOT NULL;
                        IF NOT FOUND THEN RAISE EXCEPTION 'no trace to change'; END IF;
                        PERFORM nextval('activation_fault');
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER damage_activation AFTER UPDATE OF phase ON nd_migration_control
                        FOR EACH ROW WHEN (NEW.phase='ACTIVATED') EXECUTE FUNCTION damage_activation();
                """)
                expect(pool("open-grouped", bindings), refused)
                expect(target("SELECT is_called FROM activation_fault;"), "t")
                expect(target(trace_sql), original_traces)
                expect(target("SELECT phase FROM nd_migration_control;"), "FROZEN")
                expect(target("SELECT count(*) FROM nd_migration_activation;"), "0")
                expect(target("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "0")
                expect(target("SELECT count(*) FROM nd_async_result_pool;"), "0")
                expect(charges(target), [])
                expect(pool("lookup", lookup), (200, b"UNKNOWN"))
                target("""
                    DROP TRIGGER damage_activation ON nd_migration_control;
                    DROP FUNCTION damage_activation();
                    DROP SEQUENCE activation_fault;
                """)
                print("DC-47 RESULT pool PASS: post-phase trace loss rolls back receipt, fences and charges")
                with unread_post(port, "/pool/open-grouped", json.dumps(bindings), auth):
                    receipt = wait_for(lambda: target("SELECT receipt_id FROM nd_migration_activation;"),
                                       bool, "whole pool commits activation before its lost reply")
                    kill(proc)
                proc, port = control(unreachable=True)
                wire = checked(pool("open-grouped", bindings), "replay with the pinned peer unreachable")
                expect(pool("activation", bindings), (200, wire))
                expect(pool("open", bindings), refused)
                expect(pool("activation", dict(bindings, group=wrong_group)), refused)
                expect(pool("lookup", lookup), (200, b"PENDING"))
                for pin in (wrong_group, None):
                    expect(pool("lookup", dict(lookup, group=pin)), (200, b"UNKNOWN"))
                expect(json.loads(wire), dict(plan=member["plan"], retirementId=retirement["receiptId"], receiptId=receipt,
                                              manifestVersion=version, manifestDigest=member["manifestDigest"], activationGroup=group))
                expect(target("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "3")
                expect(target("SELECT outstanding_limit FROM nd_async_result_pool WHERE pool_id='outcomes';"), "2")
                expect(charges(target), original_charges)
            return retire_peer, lookup_peer, open_peer, (member, lookup_pool, open_pool)

        def prepare_successor(payload_activation=None, payload_retirement=None, forward=None):
            nonlocal target, target_uri, port, bindings
            verify_restore(activated=True)
            lookup = dict(bindings, scope=scopes[a], receipt=receipt_a)
            middle, middle_uri, first_port = target, target_uri, port
            previous = json.loads(checked(pool("activation", bindings), "read pool activation"))
            remote = json.loads(checked(lookup_peer(None), "read Outbox activation"))
            retirements = [json.loads(checked(pool("retirement", bindings), "pool retirement")), retire_peer()]
            proof = dict(members=bindings["members"], retirements=retirements, activations=[previous, remote])
            if forward:
                proof["activations"].append(payload_activation)
                proof["retirements"].append(payload_retirement)
            onward = dict(move, migration="serial-next", offerId=str(uuid.uuid4()),
                          sourceResource="pool-next:" + previous["receiptId"], sourceEpoch=2,
                          targetResource="result-pool-third", targetEpoch=3,
                          targetIncarnation="7817dc15-68e2-48b0-8a4b-340e18c501e3")

            next_peer_env = {}
            if regroup:
                next_peer, next_origin, bind_next, _ = prepare_outbox(
                    stack, binary, auth, expiry, "serial-next", prior=(middle_outbox, remote, proof),
                    continuations=continuations, slots=reclaim_middle)
                next_peer_env = dict(DC03_POOL_PEER_PLAN=json.dumps(next_peer["plan"]),
                                     DC03_POOL_PEER_ORIGIN=f"http://127.0.0.1:{next_origin}")

            def resume(evidence):
                with patch.dict(os.environ, DC03_RESULT_POOL_TARGET_DB=third_uri,
                                DC03_POOL_PREVIOUS_ACTIVATION=json.dumps(previous),
                                DC03_POOL_COMPLETION=json.dumps(evidence), **next_peer_env):
                    return start(stack, binary, "control", middle_uri, auth)

            controller, port = resume(proof)
            checked(pool("reserve", onward), "reserve successor")
            kill(controller)
            for invalid in (dict(proof, activations=[previous]), dict(proof, retirements=retirements[:1]),
                            dict(proof, activations=[previous, dict(remote, retirementId=previous["retirementId"])]),
                            dict(proof, activations=[previous, dict(remote, activationGroup="0" * 64)])):
                controller, port = resume(invalid)
                expect(pool("freeze", onward), (409, b"REFUSED"))
                kill(controller)
            expect(middle("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "3")
            controller, port = resume(proof)
            middle("""
                CREATE FUNCTION lose_member() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN NEW.group_receipts := NEW.group_receipts - 1; RETURN NEW; END $$;
                CREATE TRIGGER lose_member BEFORE INSERT ON nd_result_pool_successor
                    FOR EACH ROW EXECUTE FUNCTION lose_member();
            """)
            expect(pool("freeze", onward)[0], 500)
            expect(middle("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"), "3")
            expect(middle("SELECT count(*) FROM nd_result_pool_successor;"), "0")
            expect(middle("SELECT count(*) FROM nd_migration_control;"), "1")
            middle("DROP TRIGGER lose_member ON nd_result_pool_successor; DROP FUNCTION lose_member();")
            with unread_post(port, "/pool/freeze", json.dumps(onward), auth):
                wait_for(lambda: middle("SELECT count(*) FROM nd_inbox_cutover WHERE opened;"),
                         lambda n: n == "0", "close original grouped pool")
                kill(controller)
            controller, port = resume(dict(proof, members=list(reversed(proof["members"]))))
            next_plan = json.loads(checked(pool("freeze", onward), "recover original successor"))
            expect(next_plan["snapshot"]["chargeIds"], original_charges)
            expect(pool("freeze", dict(onward, offerId=str(uuid.uuid4()))), (409, b"REFUSED"))
            expect(post(first_port, "/pool/lookup", auth, lookup), (200, b"UNKNOWN"))
            expect(middle("SELECT jsonb_array_length(group_receipts) FROM nd_result_pool_successor;"), "3" if forward else "2")
            expect(middle("SELECT receipt_id FROM nd_migration_activation;"), previous["receiptId"])
            next_member = dict(plan=next_plan["cutover"], manifestVersion=2,
                               manifestDigest=next_plan["cutover"]["sourceSnapshotDigest"])
            origins = {}
            if forward:
                payload, payload_url, bind_payload = forward(
                    proof, next_peer, f"http://127.0.0.1:{next_origin}", retirement_origin, next_member)
                origins[payload["plan"]["sourceResource"]] = payload_url
                next_peer_env.update(DC03_POOL_PAYLOAD_PLAN=json.dumps(payload["plan"]),
                                     DC03_POOL_PAYLOAD_ORIGIN=payload_url)
                kill(controller)
                _, port = resume(proof)
            bindings = dict(plan=next_plan, version=2)
            if regroup:
                bindings["members"] = [next_peer, next_member]
                if forward:
                    expect(pool("group-digest", bindings), (409, b"REFUSED"))
                    bindings["members"].append(payload)
                next_group = checked(pool("group-digest", bindings), "derive successor group").decode()
                assert next_group != previous["activationGroup"]
                bindings["group"] = next_group
                retire_next, read_outbox, activate_outbox = bind_next(
                    next_group, bindings["members"], retirement_origin, origins, onward["sourceResource"])
                if forward:
                    read_payload, activate_payload = bind_payload(bindings["members"], next_group)
                expect(pool("copy", dict(bindings, group=previous["activationGroup"])), (409, b"REFUSED"))
            # Keep both scanners alive, but control the exact shared-lock interval.
            with _hold_fixture_lock(middle, gate, "middle receiver scans") as waiting:
                receiver, closed = boot(middle_uri, b)
                waiting(2)
                expect(accept(closed, b), (503, b"UNKNOWN"))
                expect(checked(pool("copy", bindings), "copy original pool"), b"2")
                lookup = dict(bindings, scope=scopes[a], receipt=receipt_a)
                expect(pool("open", bindings), (409, b"REFUSED"))
                reader = """
                    SELECT pg_backend_pid() FROM pg_advisory_xact_lock_shared(hashtextextended(
                        jsonb_build_array('neton-inbox-v1','dc03-alt','local','orders','ledger')::text,0));
                """
                with _hold_fixture_lock(middle, reader, "middle Inbox reader"):
                    expect(pool("retire", bindings), (503, b"BUSY"))
                    expect(middle("SELECT count(*) FROM nd_migration_retirement;"), "0")
                    expect(charges(middle), original_charges)
                retired = checked(pool("retire", bindings), "retire middle")
                expect(pool("retirement", bindings), (200, retired))
                # Hold both scanners past the target's 750ms lock timeout even on fast runners.
                middle("SELECT pg_sleep(1);")
                expect(receiver.poll(), None)
                waiting(2)
            expect(accept(closed, b), (503, b"UNKNOWN"))
            if regroup:
                expect(pool("open-grouped", bindings), (409, b"REFUSED"))
                retire_next()
                verify_outbox_restore(stack, binary, auth, middle_outbox, next_peer["plan"], continuations,
                                      slots=reclaim_middle)
            restore_pool(stack, middle_uri, middle, original_charges, True, successor=True, grouped=True)
            def lookup_next(_):
                result = pool("activation", bindings)
                return (404, b"UNKNOWN") if result == (200, b"UNKNOWN") else result

            def open_next():
                nonlocal target, target_uri
                opened = checked(pool("open-grouped" if regroup else "open", bindings), "activate third")
                expect(pool("activation", bindings), (200, opened))
                expect(pool("lookup", lookup), (200, b"PENDING"))
                target, target_uri = third, third_uri
                print("DC-41 grouped RESULT predecessor PASS: complete linked evidence, restart, original reservations")

            dependencies = [(next_member, lookup_next, open_next)]
            if regroup:
                dependencies.insert(0, (next_peer, read_outbox, activate_outbox))
            if forward:
                dependencies.append((payload, read_payload, activate_payload))
                dependencies.sort(key=lambda dep: dep[0]["plan"]["sourceResource"])
            return dependencies, bindings.get("group")

        if mixed:
            from durable_frozen_version_copy import run as frozen_versions
            frozen_versions(binary, grouped_outbox=(peer, f"http://127.0.0.1:{peer_port}", auth, prepare),
                            mixed=True, grouped_pool=(member, retirement_origin),
                            onward=prepare_successor if regroup_mixed else None, reclaim_middle=reclaim_middle)
        else:
            retire_peer, lookup_peer, open_peer, pool_dependency = prepare()
            retire_peer()
            expect(pool("lookup", dict(bindings, scope=scopes[a], receipt=receipt_a)), (200, b"UNKNOWN"))
            serial_saga(binary, migrate=True, dependencies=((peer, lookup_peer, open_peer), pool_dependency),
                        dependency_group=bindings["group"], first_dependency_status=404, next_hop=successor,
                        prepare_successor=prepare_successor if successor else None)
        if continuations:
            continuations.redeem_final(3 if successor else 2)
            if reclaim_middle:
                for (_, store), charged in zip(continuations.writers[1:], (4, 5), strict=True):
                    expect(store("SELECT count(*),count(operation_id) FROM nd_submission_slot;"), f"4096|{charged}")
                    expect(store("SELECT count(*) FROM nd_submission_slot WHERE operation_id=:'child';",
                                 child=continuations.reserved), str(charged - 4))
        if not successor:
            verify_restore(activated=True)
        print("DC-21 RESULT pool restore PASS: standby and active archives preserve evidence without authority")
        lookup = dict(bindings, scope=scopes[a], receipt=receipt_a)
        if not mixed or reclaim_middle:
            decision = dict(bindings, scope=scopes[a], command=dict(receiptId=receipt_a,
                            commandId="unsettled", expectedAttempts=1, reasonCode="LOST_ACK"))
            lock_sql = "LOCK TABLE nd_inbox_cutover IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();"
            with ThreadPoolExecutor(3) as readers:
                with _hold_fixture_lock(target, lock_sql, "RESULT authority") as blocked:
                    pending = [readers.submit(pool, op, lookup) for op in ("lookup", "audit")]
                    pending.append(readers.submit(pool, "decision", decision))
                    blocked(3)
                    for result in pending:
                        expect(result.result(timeout=2), (200, b"UNKNOWN"))
            expect(pool("lookup", lookup), (200, b"PENDING"))
            expect(pool("audit", lookup), (200, b"NOT_FOUND"))
            expect(pool("decision", decision), (200, b"NOT_FOUND"))
            expect(charges(target), original_charges)
            print("DC-42 RESULT authority PASS: blocked status and audit are unknown, pending charges preserved")
        _, former = boot(source_uri, b)
        expect(accept(former, b), (503, b"UNKNOWN"))
        expect(target("SELECT balance,applies FROM ledger;"), "0|0")
        with _hold_fixture_lock(target, gate, "verify full pool before any target scans") as waiting:
            worker_a, new_a = boot(target_uri, a)
            worker_b, new_b = boot(target_uri, b)
            waiting(4)
            extra = dict(envelopes[a], identity=dict(envelopes[a]["identity"], messageId="new", invocationId="new"))
            expect(accept(new_a, a, envelope=extra), (503, b"RESULT_CAPACITY"))
            expect(json.loads(accept(new_b, b)[1])["receiptId"], receipt_b)
            expect(charges(target), original_charges)
            expect(target("SELECT balance,applies FROM ledger;"), "0|0")
        returned = dict(observed.get(timeout=12) for _ in range(2))
        expect(returned[a], original_wire)
        expect(json.loads(returned[b])["receipt"]["receiptId"], receipt_b)
        expect(charges(target), original_charges)
        logs_by_attempt = []
        if mixed:
            # Both recipients have the RESULT. Block only A's local settlement after its HTTP ACK.
            row_lock = ("SELECT pg_backend_pid() FROM nd_async_result_outbox "
                        f"WHERE receipt_id='{uuid.UUID(receipt_a)}' FOR UPDATE;")
            with _hold_fixture_lock(target, row_lock, "A settlement under a full transferred pool") as blocked:
                allow_ack.set()
                blocked(1)
                wait_for(lambda: charges(target), lambda value: value == [receipt_a], "B releases independently")
                logs = wait_for(lambda: process_log(worker_a.pid),
                                lambda value: "ASYNC_RESULT_WORKER_ATTENTION" in value, "A reports lock timeout")
                logs_by_attempt.append((a, attempts[a][-1], logs))
                kill(worker_a)
                expect(target("""
                    SELECT state,attempts,lease_until>clock_timestamp() FROM nd_async_result_outbox
                    WHERE receipt_id=:'id';
                """, id=receipt_a), "LEASED|2|t")
                expect(charges(target), [receipt_a])
            target("""UPDATE nd_async_result_outbox SET lease_until=clock_timestamp()-interval '1 second'
                      WHERE receipt_id=:'id';""", id=receipt_a)
            worker_a, new_a = boot(target_uri, a)
            expect(observed.get(timeout=12), (a, original_wire))
        else:
            allow_ack.set()
        wait_for(lambda: charges(target), lambda value: value == [], "original ACKs release transferred pool charges")
        expect(pool("lookup", lookup), (200, b"CONFIRMED"))
        if not mixed or reclaim_middle:
            expect(pool("decision", decision), (200, b"NOT_FOUND"))
        absent = dict(lookup, receipt=str(uuid.uuid4()))
        expect(pool("lookup", absent), (200, b"NOT_FOUND"))
        expect(pool("lookup", dict(absent, group="0" * 64)), (200, b"UNKNOWN"))
        expect(source("SELECT balance,applies FROM ledger;"), "7|1")
        expect(target("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sender("SELECT count(*) FROM nd_remote_result;"), "2")
        expect(target(trace_sql), original_traces)
        expect([len(attempts[a]), len(attempts[b])], [3 if mixed else 2, 1])
        spans = attempts[a] + attempts[b]
        assert len(set(spans)) == len(spans) and set(spans).isdisjoint(parents.values())
        for scope, worker in ((a, worker_a), (b, worker_b)):
            logs_by_attempt.append((scope, attempts[scope][-1], process_log(worker.pid)))
        for scope, span, logs in logs_by_attempt:
            effects = re.findall(r"^INBOX_EFFECT_LOG (.+)$", logs, re.MULTILINE)
            if scope == a:
                expect(effects, [])
            else:
                expect(len(effects), 1)
                for key, entry in ((a, source_effects[0]), (b, effects[0])):
                    effect = re.fullmatch(rf"{roots[key]} ([0-9a-f]{{16}})", entry)
                    assert effect and int(effect[1], 16) and effect[1] not in spans and effect[1] != parents[key]
            expect(re.findall(r"^RESULT_ATTEMPT_LOG (.+)$", logs, re.MULTILINE),
                   [f"{roots[scope]} {span}"])
            expect(re.findall(r"^RESULT_ATTEMPT_END (\w+) \d+ (\S+) (\S+)$", logs, re.MULTILINE),
                   [("MATCHED", roots[scope], span)])
            assert push_auth not in logs and auth not in logs
        print(f"N12-05 grouped RESULT trace PASS: two original trace roots, {len(spans)} fresh wire spans and matching logs")
        if mixed:
            print("DC-18/DC-42 RESULT settlement PASS: independent release, bounded lock wait, same wire after restart")
        print("DC-18/DC-40 grouped RESULT pool Saga PASS: original roster, charges and activation receipt survive cutover")
        if mixed:
            print("DC-18/DC-41/DC-51 RESULT pool, Outbox and mixed payload Saga PASS: one group and original receipts")
            if continuations:
                print("DC-18/DC-51 full reservation group PASS: mixed inventory, RESULT charges and one child effect")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--mixed", action="store_true")
    parser.add_argument("--mixed-continuations", action="store_true")
    parser.add_argument("--regroup-mixed", action="store_true")
    parser.add_argument("--reclaim-middle", action="store_true")
    parser.add_argument("--successor", action="store_true")
    parser.add_argument("--regroup", action="store_true")
    parser.add_argument("--regroup-continuations", action="store_true",
                        help="Regroup twice with spent and reserved Outbox continuations")
    args = parser.parse_args()
    run(args.binary.resolve(strict=True), mixed=args.mixed, successor=args.successor or args.regroup,
        regroup=args.regroup, regroup_continuations=args.regroup_continuations, mixed_continuations=args.mixed_continuations,
        regroup_mixed=args.regroup_mixed, reclaim_middle=args.reclaim_middle)

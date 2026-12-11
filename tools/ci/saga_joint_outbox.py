"""One real PostgreSQL Outbox member for the joint Saga cutover fixture."""

import hashlib
import json
import secrets
import socket
import threading
import uuid
from concurrent.futures import Future
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from durable_dc03 import database, expect, request, start, stop
from durable_outbox_copy import snapshot, wait_for


def prepare_outbox(stack, binary, migration_id):
    """Return the pinned member, HTTP proof lookup, activation, and replay checks."""
    if not 1 <= len(migration_id) <= 128 or "\0" in migration_id:
        raise ValueError("invalid Outbox migration ID")
    source, origin = stack.enter_context(database("outbox_migration"))
    target, destination = stack.enter_context(database("outbox_migration"))
    receiver_db, received = stack.enter_context(database("receiver"))
    auth, controller = secrets.token_hex(32), secrets.token_hex(32)
    source_binding = ("outbox-origin", 7)
    target_binding = ("outbox-destination", 8)
    for sql, (resource, epoch), writable in ((origin, source_binding, "true"),
                                             (destination, target_binding, "false")):
        sql("""
            UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',
                writable=:'writable',dispatch_limit=1;
        """, resource=resource, epoch=epoch, writable=writable)

    def outbox(port, operation, body=""):
        return request(port, f"/outbox/{operation}", body, auth)

    def writer(uri, binding, peer=None):
        return start(stack, binary, "outbox", uri, auth, peer, outbox_binding=binding, outbox_drain=True)

    _, receiver = start(stack, binary, "receiver", receiver_db, auth)
    committed, release = Future(), threading.Event()

    class DropReceipt(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_POST(self):
            try:
                expect(self.path, "/outbox/receive")
                expect(self.headers["Authorization"], "Bearer " + auth)
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                status, body = request(receiver, self.path, raw, auth)
                expect(status, 200)
                receipt = json.loads(body)
                expect(receipt["identity"], json.loads(raw)["identity"])
                expect(received("SELECT receipt_id::text FROM nd_dc03_inbox;"), receipt["receiptId"])
                expect(received("SELECT balance,applies FROM ledger;"), "7|1")
                committed.set_result(receipt)
                if not release.wait(20):
                    raise AssertionError("source dispatcher was not stopped before releasing the ACK")
                self.close_connection = True
            except Exception as error:
                if not committed.done():
                    committed.set_exception(error)
                raise

    proxy = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), DropReceipt))
    serving = threading.Thread(target=proxy.serve_forever, daemon=True)
    serving.start()
    stack.callback(serving.join, 5)
    stack.callback(proxy.shutdown)
    stack.callback(release.set)

    key = "joint-outbox-original"
    expiry = int(origin("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
    submission = json.dumps(dict(key=key, payload="7", deadline=expiry))
    source_worker, source_port = writer(source, source_binding, proxy.server_port)
    try:
        status, operation_id = outbox(source_port, "submit", submission)
        expect(status, 200)
        original = committed.result(timeout=15)
        message = original["identity"]["messageId"]
        proof_id = original["receiptId"]
        expect(original["identity"]["invocationId"], operation_id.decode())
        expect(origin("SELECT message_id,delivery_state,attempts,receipt_id IS NULL FROM nd_outbox;"),
               f"{message}|LEASED|1|t")
        expect(outbox(source_port, "drain", "60000")[0], 200)
    finally:
        try:
            if source_worker.poll() is None:
                source_worker.kill()
                source_worker.wait(timeout=5)
        finally:
            release.set()

    _, source_port = writer(source, source_binding)
    origin("UPDATE nd_outbox_writer SET drain_deadline=clock_timestamp()-interval '1 millisecond';")
    expect(outbox(source_port, "freeze"), (200, b"true"))
    frozen = snapshot(origin)
    expect(frozen.split("|")[6:], ["RETRY_WAIT", "1", "UNCONFIRMED", "-", "t"])
    status, manifest = outbox(source_port, "manifest")
    expect(status, 200)
    digest = manifest.decode()
    status, exported = outbox(source_port, "export", '{"limit":1}')
    expect(status, 200)
    page = json.loads(exported)
    expect(page["last"], message)
    expect(outbox(source_port, "export", json.dumps(dict(after=message, limit=1))), (404, b"NOT_FOUND"))

    plan = dict(migration=migration_id, sourceResource=source_binding[0], sourceEpoch=source_binding[1],
                targetResource=target_binding[0], targetEpoch=target_binding[1],
                targetIncarnation=str(uuid.uuid4()), sourceSnapshotDigest=digest, outboxManaged=True)
    plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    member = dict(plan=plan, manifestVersion=1, manifestDigest=digest)
    for sql, (local, _) in ((origin, source_binding), (destination, target_binding)):
        sql("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
            VALUES (:'local',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
            VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true);
        """, local=local, token=controller, **plan)

    def migration(uri, binding, peer=None, authority=False):
        config = {"RESOURCE": binding[0]}
        if peer is not None:
            config["PEER"] = f"http://127.0.0.1:{peer}"
        if authority:
            config.update(AUTHORITY_PLAN=json.dumps(plan), AUTHORITY_VERSION="1")
        return start(stack, binary, "migration", uri, auth, cutover=config)

    def body(version):
        return json.dumps(dict(plan=plan, token=controller, version=version, digest=digest)).encode()

    def control(port, operation, version=1):
        return request(port, f"/migration/cutover/{operation}", body(version), auth)

    reserved_service, reservation = migration(target, target_binding)
    _, origin_port = migration(source, source_binding, reservation)
    target_service, target_port = migration(target, target_binding, origin_port, authority=True)
    batch = json.dumps(dict(plan=plan, token=controller, id="joint-outbox-page", expectedVersion=0,
                            cursor=0, nextCursor=1, page=page))
    status, raw = request(target_port, "/migration/cutover/copy-outbox", batch, auth)
    expect(status, 200)
    expect(json.loads(raw)["manifestVersion"], 1)
    expect(snapshot(destination), frozen)
    expect(control(target_port, "verify"), (200, b"VERIFIED"))
    expect(control(target_port, "activate-outbox"), (409, b"CONFLICT"))
    expect(control(origin_port, "verify", 0), (200, b"VERIFIED"))
    status, raw = control(origin_port, "retire-outbox", 0)
    expect(status, 200)
    retirement = json.loads(raw)
    expect(retirement, dict(plan=plan, receiptId=origin("""
        SELECT receipt_id FROM nd_migration_retirement WHERE resource_id=:'resource' AND migration_id=:'migration';
    """, resource=source_binding[0], migration=migration_id),
                            outboxManifest=digest))
    stop(reserved_service)

    def lookup(wire):
        supplied = wire if isinstance(wire, dict) else json.loads(wire)
        query = json.dumps(dict(plan=supplied["plan"], version=supplied["manifestVersion"],
                                digest=supplied["manifestDigest"]))
        return request(target_port, "/migration/cutover/activation", query, auth)

    def find():
        return outbox(target_port, "authority-find", json.dumps(dict(key=key)))

    expect(lookup(member), (404, b"NOT_FOUND"))
    expect(find(), (503, b"UNKNOWN"))
    expect(destination("SELECT writable FROM nd_outbox_writer;"), "f")
    expect(received("SELECT balance,applies FROM ledger;"), "7|1")

    def activate():
        nonlocal target_service, target_port
        status, prior = lookup(member)
        if status == 200:
            expect(control(target_port, "activate-outbox"), (200, prior))
            return
        expect((status, prior), (404, b"NOT_FOUND"))
        # The caller never reads the activation response. Kill only after an independent
        # connection sees the committed receipt and the open writer in the same snapshot.
        payload = body(1)
        with socket.create_connection(("127.0.0.1", target_port), timeout=5) as client:
            headers = ("POST /migration/cutover/activate-outbox HTTP/1.1\r\nHost: localhost\r\n"
                       f"Authorization: Bearer {auth}\r\nContent-Type: application/json\r\n"
                       f"Content-Length: {len(payload)}\r\nConnection: close\r\n\r\n").encode()
            client.sendall(headers + payload)
            receipt = wait_for(lambda: destination("""
                SET statement_timeout='5s';
                SELECT a.receipt_id FROM nd_migration_activation a
                JOIN nd_migration_control c USING (resource_id,migration_id)
                JOIN nd_outbox_writer w ON w.resource_id=c.resource_id
                WHERE c.resource_id=:'resource' AND c.migration_id=:'migration' AND c.phase='ACTIVATED' AND w.writable;
            """, resource=target_binding[0], migration=migration_id), bool, "Outbox activation and writer did not commit together")
            target_service.kill()
            target_service.wait(timeout=5)
        target_service, target_port = migration(target, target_binding, origin_port, authority=True)
        status, raw = lookup(member)
        expect(status, 200)
        expect(json.loads(raw), dict(plan=plan, receiptId=receipt, retirementId=retirement["receiptId"],
                                     manifestVersion=1, manifestDigest=digest))
        expect(control(target_port, "activate-outbox"), (200, raw))
        expect(find(), (200, operation_id))

    def verify():
        status, authoritative = lookup(member)
        expect(status, 200)
        expect(find(), (200, operation_id))
        expect(outbox(source_port, "submit", submission), (503, b"UNKNOWN"))
        dispatcher, _ = writer(target, target_binding, receiver)
        try:
            settled = f"{message}|{operation_id.decode()}|2|{proof_id}|HANDED_OFF"
            wait_for(lambda: destination("""
                SET statement_timeout='5s';
                SELECT message_id,operation_id,attempts,receipt_id,delivery_state FROM nd_outbox;
            """), lambda actual: actual == settled, "target did not settle exact original message and receipt")
        finally:
            stop(dispatcher)
        expect(lookup(member), (200, authoritative))
        expect(find(), (200, operation_id))
        expect(received("SELECT balance,applies FROM ledger;"), "7|1")
        expect(received("SELECT message_id,invocation_id,receipt_id FROM nd_dc03_inbox;"),
               f"{message}|{operation_id.decode()}|{proof_id}")
        expect(destination("SELECT count(*) FROM nd_submission;"), "1")
        expect(origin("""
            SELECT phase FROM nd_migration_control WHERE resource_id=:'resource' AND migration_id=:'migration';
        """, resource=source_binding[0], migration=migration_id), "RETIRED")
        expect(origin("SELECT writable FROM nd_outbox_writer;"), "f")
        expect(snapshot(origin), frozen)

    return member, lookup, activate, verify

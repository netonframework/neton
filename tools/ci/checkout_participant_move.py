#!/usr/bin/env python3
"""PostgreSQL crash and optional real Neton HTTP participant cutover acceptance."""
import argparse
import hashlib
import json
import os
import secrets
import socket
import subprocess
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import ROOT, database, expect as must, request, start


def rejected(fn):
    try:
        fn()
    except subprocess.CalledProcessError:
        return
    raise AssertionError("expected PostgreSQL rejection")


@contextmanager
def session(sql, **variables):
    args = ["psql", "-XqAtw", "-h", "127.0.0.1", "-d", sql("SELECT current_database();"),
            "-v", "ON_ERROR_STOP=1"]
    for key, value in variables.items():
        args.extend(["-v", f"{key}={value}"])
    with subprocess.Popen(args, env=os.environ, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as tx:
        try:
            yield tx
        finally:
            if tx.poll() is None:
                tx.communicate(timeout=5)


def send(tx, sql):
    tx.stdin.write(sql + "\n")
    tx.stdin.flush()


def run(role):
    sid = "a" * 32
    unrelated = "b" * 32
    plan = dict(v=1, id="d" * 32, saga=sid, role=role, source="original", target="replacement")
    wrong = dict(plan, id="e" * 32)
    actions = ["reserve", "release"] if role == "stock" else ["charge"]
    effect = "reservation" if role == "stock" else "payment_decision"
    effect_insert = ("INSERT INTO reservation VALUES (:'saga',false,1);" if role == "stock"
                     else "INSERT INTO payment_decision VALUES (:'saga');")
    with ExitStack() as stack:
        _, source = stack.enter_context(database(role))
        _, target = stack.enter_context(database(role))
        schema = (ROOT / "examples/durable-dc03/sql/checkout_participant_move.sql").read_text()
        source(schema)
        target(schema)

        def control(db, operation, here, given=plan, proof=None):
            args = ["CAST(:'plan' AS jsonb)", ":'here'", ":'role'"]
            if proof is not None:
                args.append("CAST(:'proof' AS jsonb)")
            return db(f"SELECT checkout_participant_{operation}({','.join(args)});",
                      plan=json.dumps(given), here=here, role=role, proof=proof or "")

        def seed(db, saga):
            db(effect_insert, saga=saga)
            for action in actions:
                op = f"{saga}:{action}"
                db("""INSERT INTO nd_dc03_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,expires_at)
                    VALUES ('checkout','local','coordinator',:'role',:'op'||':command',:'op',repeat('a',64),2147483647);
                    INSERT INTO saga_queue VALUES (:'op'||':result',:'op',gen_random_uuid()::text,false);""", role=role, op=op)

        seed(source, sid)
        seed(source, unrelated)
        must(control(target, "reserved", "replacement"), "")
        control(target, "reserve", "replacement")
        must(control(target, "reserved", "replacement"), "RESERVED")
        must(control(target, "reserved", "replacement", wrong), "")
        must(control(target, "activation", "replacement"), "")
        must(control(source, "retirement", "original"), "")
        rejected(lambda: target(effect_insert, saga=sid))
        # A queued source retirement must observe the last in-flight writer's committed outbox state.
        with ThreadPoolExecutor(max_workers=1) as executor, session(source, result=f"{sid}:{actions[-1]}:result") as writer:
            send(writer, "BEGIN; UPDATE saga_queue SET attempted=true WHERE message_id=:'result'; SELECT pg_backend_pid();")
            pid = int(writer.stdout.readline().strip())
            future = executor.submit(control, source, "retire", "original")
            until = time.monotonic() + 5
            while source("SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE :'pid'::int=ANY(pg_blocking_pids(pid)));",
                         pid=pid) != "t":
                assert time.monotonic() < until and not future.done(), "retirement did not wait for the live writer"
                time.sleep(.02)
            send(writer, "COMMIT;")
            proof = future.result(timeout=5)
        expected = source("SELECT checkout_participant_checkpoint(:'saga',:'role');", saga=sid, role=role)
        must(json.loads(proof)["checkpoint"], json.loads(expected))
        must(control(source, "retirement", "original"), proof)
        must(control(source, "retire", "original"), proof)
        rejected(lambda: control(source, "retire", "original", wrong))
        rejected(lambda: control(target, "activate", "replacement", wrong, proof))
        rejected(lambda: source(f"DELETE FROM {effect} WHERE saga_id=:'saga';", saga=sid))
        must(source(f"DELETE FROM {effect} WHERE saga_id=:'saga' RETURNING saga_id;", saga=unrelated), unrelated)

        # Lose the target backend after every row and the receipt have been written, but before COMMIT.
        with session(target, plan=json.dumps(plan), proof=proof, role=role) as tx:
            send(tx, "BEGIN; SELECT checkout_participant_activate(CAST(:'plan' AS jsonb),"
                 "'replacement',:'role',CAST(:'proof' AS jsonb)); SELECT pg_backend_pid();")
            lost_receipt = tx.stdout.readline().strip()
            assert lost_receipt
            backend = int(tx.stdout.readline().strip())
            must(target("SELECT pg_terminate_backend(:'pid'::integer);", pid=backend), "t")
            tx.communicate(timeout=5)
        must(target("SELECT phase FROM checkout_participant_move;"), "STANDBY")
        must(target(f"SELECT count(*) FROM {effect};"), "0")
        must(target("SELECT (SELECT count(*) FROM nd_dc03_inbox)+(SELECT count(*) FROM saga_queue);"), "0")

        # A new process recovers source evidence, then an acknowledgement lost after COMMIT is rediscovered.
        original = control(source, "retirement", "original")
        activated = control(target, "activate", "replacement", proof=original)
        source_name = source("SELECT current_database();")
        target('ALTER DATABASE :"name" ALLOW_CONNECTIONS false;', name=source_name)
        try:
            rejected(lambda: source("SELECT 1;"))
            must(control(target, "activation", "replacement"), activated)
            rejected(lambda: control(target, "activation", "replacement", wrong))
            rejected(lambda: control(target, "activation", "replacement", dict(plan, v=2)))
            rejected(lambda: control(target, "activation", "replacement", dict(plan, role="wrong-role")))
        finally:
            target('ALTER DATABASE :"name" ALLOW_CONNECTIONS true;', name=source_name)
        must(control(target, "activate", "replacement", proof=original), activated)
        must(target("SELECT checkout_participant_checkpoint(:'saga',:'role');", saga=sid, role=role), expected)
        must(target(f"SELECT count(*) FROM {effect};"), "1")
        must(target("SELECT count(*) FROM nd_dc03_inbox;"), str(len(actions)))
        for action in actions:
            # Same canonical key is a replay, not an insertion; the original receipt remains queryable.
            op = f"{sid}:{action}"
            must(target("""INSERT INTO nd_dc03_inbox(namespace,tenant,source_id,target_id,message_id,invocation_id,digest,expires_at)
                VALUES ('checkout','local','coordinator',:'role',:'op'||':command',:'op',repeat('a',64),2147483647)
                ON CONFLICT DO NOTHING RETURNING receipt_id;""", role=role, op=op), "")
            query = "SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'op'||':command';"
            must(target(query, op=op), source(query, op=op))
        must(source("SELECT phase FROM checkout_participant_move;"), "RETIRED")
        print(f"{role}: durable fence, crash rollback, activation replay, operation keys and participant effect verified")


def run_http(binary, role):
    sid = "a" * 32
    plan = dict(v=1, id="d" * 32, saga=sid, role=role, source="original", target="replacement")
    auth, operator = secrets.token_hex(32), secrets.token_hex(32)
    path = "/saga/participant-migration/"
    body = json.dumps(plan)
    target_port = None

    class ReservationRelay(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            if self.path != path + "reserved" or target_port is None or self.headers.get("Authorization") != "Bearer " + operator:
                self.send_error(503)
                return
            status, response = request(target_port, self.path, self.rfile.read(int(self.headers["Content-Length"])), operator)
            self.send_response(status)
            self.send_header("Content-Length", str(len(response)))
            self.end_headers()
            self.wfile.write(response)

    with ExitStack() as stack:
        origin, source_sql = stack.enter_context(database(role))
        replacement, target_sql = stack.enter_context(database(role))
        schema = (ROOT / "examples/durable-dc03/sql/checkout_participant_move.sql").read_text()
        source_sql(schema)
        target_sql(schema)
        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), ReservationRelay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(relay.shutdown)

        def boot(uri, resource, peer, port):
            return start(stack, binary, role, uri, auth, operator=operator, control={
                "RESOURCE": resource, "PARTICIPANT_PEER": peer, "PARTICIPANT_PEER_URL": f"http://127.0.0.1:{port}",
            })

        source_proc, source_port = boot(origin, "original", "replacement", relay.server_port)
        target_proc, target_port = boot(replacement, "replacement", "original", source_port)
        must(request(source_port, path + "retire", body, auth)[0], 403)
        must(request(source_port, path + "retire", body, operator)[0], 503)
        must(request(target_port, path + "reserve", body, operator), (200, b"RESERVED"))
        must(request(target_port, path + "activate", body, operator)[0], 503)
        expiry = int(time.time()) + 600
        receipts = []
        for action in (("reserve", "release") if role == "stock" else ("charge",)):
            op = f"{sid}:{action}"
            digest = hashlib.sha256(f"checkout:v1:{op}::{expiry}".encode()).hexdigest()
            wire = json.dumps(dict(saga=sid, action=action, result="", expiry=expiry, identity=dict(
                protocolVersion=1, namespace="checkout", tenant="local", source="coordinator", target=role,
                messageId=f"{op}:command", invocationId=op, requestDigest=digest)))
            response = request(source_port, "/saga/receive", wire, auth)
            must(response[0], 200)
            receipts.append((wire, response))
        must(request(source_port, path + "retire", body, operator)[0], 200)
        # Hold the connection without reading its response until an independent session sees the commit.
        with socket.create_connection(("127.0.0.1", target_port), timeout=8) as lost:
            encoded = body.encode()
            lost.sendall((f"POST {path}activate HTTP/1.1\r\nHost: localhost\r\n"
                          f"Authorization: Bearer {operator}\r\nContent-Type: application/json\r\n"
                          f"Content-Length: {len(encoded)}\r\nConnection: close\r\n\r\n").encode() + encoded)
            until = time.monotonic() + 8
            while not (activation := target_sql("SELECT activation_id FROM checkout_participant_move;").encode()):
                assert time.monotonic() < until, "target activation did not commit"
                time.sleep(.03)
        for proc in (source_proc, target_proc):
            proc.kill()
            proc.wait(timeout=5)
        _, target_port = boot(replacement, "replacement", "original", source_port)
        must(request(target_port, path + "activate", body, operator), (200, activation))
        for wire, receipt in receipts:
            must(request(target_port, "/saga/receive", wire, auth), receipt)
        state = "SELECT reserved,releases FROM reservation;" if role == "stock" else "SELECT count(*) FROM payment_decision;"
        must(target_sql(state), "f|1" if role == "stock" else "1")
        must(target_sql("SELECT count(*) FROM saga_queue;"), str(len(receipts)))
        must(source_sql("SELECT phase FROM checkout_participant_move;"), "RETIRED")
        print(f"{role} participant HTTP PASS: pinned reservation, original activation after restart, exact command receipt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", nargs="?", type=Path)
    args = parser.parse_args()
    for role in ("stock", "payment"):
        run(role)
        if args.binary:
            run_http(args.binary.resolve(strict=True), role)

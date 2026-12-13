"""Move an unresolved checkout charge over Neton HTTP and independent PostgreSQL databases."""

import argparse
import json
import secrets
import socket
import threading
import time
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from durable_dc03 import ROOT, database, expect, hold_table, request, start


GATE = "timer_fire_gate"  # Existing hold_table fixture allowlist.
CHECKPOINT = "SELECT state,version,cancel_requested FROM saga_state WHERE id=:'id';"
TIMER = "SELECT state FROM nd_timer WHERE scope='checkout-reconcile' AND slot=:'id'||':charge';"
TIMER_IDENTITY = """
    SELECT incarnation,generation,due_ms FROM nd_timer
    WHERE scope='checkout-reconcile' AND slot=:'id'||':charge';
"""
HISTORY = """
    SELECT jsonb_agg(jsonb_build_array(to_jsonb(c),to_jsonb(a),b.saga_id) ORDER BY c.command_id)
    FROM saga_cancel_receipt b JOIN nd_management_command c USING(receipt_id)
    JOIN nd_management_audit a USING(receipt_id) WHERE b.saga_id=:'id';
"""
QUEUE = "SELECT jsonb_agg(to_jsonb(q) ORDER BY message_id) FROM saga_queue q;"
INBOX = "SELECT jsonb_agg(to_jsonb(i) ORDER BY to_jsonb(i)) FROM nd_dc03_inbox i;"


def unread_post(port, path, body, token):
    wire = body.encode()
    sock = socket.create_connection(("127.0.0.1", port), timeout=8)
    try:
        headers = (f"POST {path} HTTP/1.1\r\nHost: localhost\r\n"
                   f"Authorization: Bearer {token}\r\nContent-Type: application/json\r\n"
                   f"Content-Length: {len(wire)}\r\nConnection: close\r\n\r\n")
        sock.sendall(headers.encode() + wire)
        return sock
    except BaseException:
        sock.close()
        raise


def kill(proc):
    proc.kill()
    proc.wait(timeout=5)


def committed_activation(sql, saga):
    deadline = time.monotonic() + 8
    while True:
        receipt = sql("SELECT activation_id FROM ns_saga_snapshot WHERE saga_id=:'id' AND phase='ACTIVE';", id=saga)
        if receipt:
            return receipt.encode()
        if time.monotonic() >= deadline:
            raise AssertionError("activation did not commit before losing its HTTP acknowledgement")
        time.sleep(.02)


def run(binary, early=False, cancelled_unsent=False):
    with ExitStack() as stack:
        auth, operator, controller = (secrets.token_hex(32) for _ in range(3))
        source_uri, source = stack.enter_context(database("coordinator"))
        target_uri, target = stack.enter_context(database("coordinator"))
        for store in (source, target):
            store((ROOT / "neton-durable/sql/postgresql/V077__management_decision_integrity.sql").read_text())
        names = ("stockSource", "stockTarget", "paymentSource", "paymentTarget")
        stores = {name: stack.enter_context(database(name.removesuffix("Source").removesuffix("Target"))) for name in names}
        stock, payment = stores["stockSource"][1], stores["paymentSource"][1]
        new_stock, new_payment = stores["stockTarget"][1], stores["paymentTarget"][1]
        observed = Counter()
        lock = threading.Lock()
        charge_ack = []
        charge_committed, release_charge_ack = threading.Event(), threading.Event()

        ports = {}
        block_payment_retirement = threading.Event()
        cutover_path = "/saga/participant-migration/"

        def relay_for(name):
            class Relay(BaseHTTPRequestHandler):
                def log_message(self, *args):
                    pass

                def do_POST(self):
                    management = self.path.startswith(cutover_path)
                    token = controller if management else auth
                    if self.headers.get("Authorization") != "Bearer " + token:
                        self.send_error(401)
                        return
                    raw = self.rfile.read(int(self.headers["Content-Length"]))
                    if management and name == "paymentSource" and self.path == cutover_path + "retire" and block_payment_retirement.is_set():
                        self.send_error(503)
                        return
                    action = None if management else json.loads(raw)["action"]
                    if action is not None:
                        with lock:
                            observed[(self.path, action)] += 1
                            first = observed[(self.path, action)] == 1
                    status, body = request(ports[name], self.path, raw, token)
                    if self.path == "/saga/receive" and action == "charge" and first and status == 200:
                        with lock:
                            charge_ack.append(body)
                        charge_committed.set()
                        if not release_charge_ack.wait(7):
                            self.send_error(503)
                            return
                    self.send_response(status)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)

            relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
            thread = threading.Thread(target=relay.serve_forever, daemon=True)
            thread.start()
            stack.callback(thread.join)
            stack.callback(relay.shutdown)
            return dict(incarnation=name, origin=f"http://127.0.0.1:{relay.server_port}")

        peers = {name: relay_for(name) for name in names}
        schema = (ROOT / "examples/durable-dc03/sql/checkout_participant_move.sql").read_text()
        for name in names:
            role = name.removesuffix("Source").removesuffix("Target")
            counterpart = role + ("Target" if name.endswith("Source") else "Source")
            uri, sql = stores[name]
            sql(schema)
            _, ports[name] = start(stack, binary, role, uri, auth, operator=operator, control={
                "RESOURCE": name, "PARTICIPANT_PEER": counterpart, "PARTICIPANT_PEER_URL": peers[counterpart]["origin"],
                "GROUP_TOKEN": controller, "GROUP_STANDBY": str(int(name.endswith("Target"))),
            })

        group = dict(coordinatorSource="source", coordinatorTarget="target", **peers)

        def boot(uri, config):
            return start(stack, binary, "coordinator", uri, auth, operator=operator,
                         control=dict({"GROUP_PEERS": json.dumps(group), "GROUP_TOKEN": controller}, **config))

        def call(port, operation, body="", *, admin=False):
            return request(port, f"/saga/{operation}", body, operator if admin else auth)

        def result(sql, action):
            wire = sql("SELECT wire FROM saga_queue WHERE message_id=:'key';", key=f"{saga}:{action}:result")
            if not wire:
                raise AssertionError(f"participant did not persist the {action} result")
            return wire

        source_ctl = {"RESOURCE": "source"}
        src_proc, src_port = boot(source_uri, source_ctl)
        start_key = "forward-cutover-" + uuid.uuid4().hex
        start_body = f"{start_key}|1|{int(time.time()) + 3600}"
        status, start_receipt = call(src_port, "start", start_body)
        expect(status, 200)
        saga = json.loads(start_receipt)["sagaId"]
        if early:
            # A version-zero workflow has never sent its reserve intent. The new writer must use that
            # original intent, not synthesize an already-attempted command or a compensation.
            plan = uuid.uuid4().hex
            reserve_key = f"{saga}:reserve:command"
            expect(source(CHECKPOINT, id=saga), "RESERVING|0|f")
            # Pin the drain open with a fixture lease, before any forward attempt is authorized.
            expect(source("""
                UPDATE ns_compensation SET state='LEASED',generation=1,
                  lease_until=clock_timestamp()+interval '1 hour'
                WHERE id=:'id'||':release:command' AND state='READY' RETURNING generation;
            """, id=saga), "1")
            expect(call(src_port, "retire", f"{saga}|{plan}|target", admin=True)[0], 409)
            expect(source("SELECT phase FROM ns_saga_snapshot WHERE saga_id=:'id';", id=saga), "DRAINING")
            expect(call(src_port, "dispatch", reserve_key), (200, b"DRAINING"))
            expect(call(src_port, "dispatch"), (200, b"IDLE"))
            expect(source("SELECT attempted,receipt IS NULL FROM saga_queue WHERE message_id=:'key';", key=reserve_key), "f|t")
            expect(stock("SELECT count(*) FROM reservation;"), "0")
            with lock:
                expect(observed[("/saga/receive", "reserve")], 0)
            expect(source("""
                UPDATE ns_compensation SET state='READY',generation=0,lease_until=NULL
                WHERE id=:'id'||':release:command' AND generation=1 RETURNING generation;
            """, id=saga), "0")
            expect(call(src_port, "retire", f"{saga}|{plan}|target", admin=True)[0], 200)
            expect(call(src_port, "dispatch", reserve_key), (200, b"RETIRED"))
            _, dst_port = boot(target_uri, {"RESOURCE": "target", "SOURCE": "source",
                                            "SOURCE_URL": f"http://127.0.0.1:{src_port}",
                                            "QUEUE_BOUND": "3", "RECOVERY_RESERVE": "1"})
            # A synthetic unrelated row occupies the only ordinary slot. Recovery
            # headroom must not be used for the migrated unsent reserve command.
            target("INSERT INTO saga_queue(message_id,wire) VALUES ('capacity-fixture:reserve:command','{}');")
            activation = f"{saga}|{plan}"
            expect(call(dst_port, "activate", activation, admin=True), (503, b"RECOVERY_QUEUE_PAUSED:NORMAL_LIMIT"))
            expect(target("""
                SELECT (SELECT count(*) FROM saga_state), (SELECT count(*) FROM ns_saga_start),
                       (SELECT count(*) FROM ns_saga_snapshot), (SELECT count(*) FROM ns_compensation),
                       (SELECT count(*) FROM ns_recovery_queue_profile);
            """), "0|0|0|0|0")
            expect(target("SELECT message_id FROM saga_queue;"), "capacity-fixture:reserve:command")
            expect(source("SELECT phase FROM ns_saga_snapshot WHERE saga_id=:'id';", id=saga), "RETIRED")
            expect(call(src_port, "dispatch", reserve_key), (200, b"RETIRED"))
            expect(new_stock("SELECT count(*) FROM reservation;"), "0")
            target("DELETE FROM saga_queue WHERE message_id='capacity-fixture:reserve:command';")
            status, original_activation = call(dst_port, "activate", activation, admin=True)
            expect(status, 200)
            expect(call(dst_port, "activate", activation, admin=True), (200, original_activation))
            expect(target(CHECKPOINT, id=saga), "RESERVING|0|f")
            expect(target(QUEUE), source(QUEUE))
            expect(call(dst_port, "start-status", start_key), (200, start_receipt))
            expect(call(dst_port, "dispatch", reserve_key), (200, b"HANDED_OFF"))
            expect(call(dst_port, "receive", result(new_stock, "reserve"))[0], 200)
            expect(target(CHECKPOINT, id=saga), "CHARGING|1|f")
            expect(stock("SELECT count(*) FROM reservation;"), "0")
            expect(new_stock("SELECT count(*) FROM reservation;"), "1")
            with lock:
                expect(observed[("/saga/receive", "reserve")], 1)
            print("Forward Saga RESERVING PASS: original unsent intent advances only on the new writer")
            print("DC-18 migration admission PASS: full ordinary lane rolls back activation; same plan resumes once")
            return
        expect(call(src_port, "dispatch", f"{saga}:reserve:command"), (200, b"HANDED_OFF"))
        reserve_result = result(stock, "reserve")
        status, reserve_ack = call(src_port, "receive", reserve_result)
        expect(status, 200)
        expect(source(CHECKPOINT, id=saga), "CHARGING|1|f")

        charge_key = f"{saga}:charge:command"
        if cancelled_unsent:
            cancel_body = f"{saga}|unsent-charge|1|cancel before charge dispatch"
            status, cancelled = call(src_port, "cancel", cancel_body, admin=True)
            expect(status, 200)
            expect(json.loads(cancelled)["decision"], "APPLIED")
            expect(source(CHECKPOINT, id=saga), "COMPENSATING|2|t")
            expect(call(src_port, "dispatch", charge_key), (200, b"RECONCILE_ONLY"))
            history = source(HISTORY, id=saga)
            assert history, "cancellation audit must be present before migration"
            original_outbox = source(QUEUE)
            plan = uuid.uuid4().hex
            retirement, activation = f"{saga}|{plan}|target", f"{saga}|{plan}"
            expect(call(src_port, "retire", retirement, admin=True)[0], 200)
            target_ctl = {"RESOURCE": "target", "SOURCE": "source", "SOURCE_URL": f"http://127.0.0.1:{src_port}",
                          "QUEUE_BOUND": "3", "RECOVERY_RESERVE": "1"}
            dst_proc, dst_port = boot(target_uri, target_ctl)
            # Occupy independent NORMAL and RESULT slots, leaving only compensation headroom.
            target("""
                INSERT INTO saga_queue(message_id,wire) VALUES
                  ('capacity-fixture:reserve:command','{}'),('capacity-fixture:charge:command','{}');
            """)
            with unread_post(dst_port, "/saga/activate", activation, operator):
                original_activation = committed_activation(target, saga)
                kill(dst_proc)
            _, dst_port = boot(target_uri, target_ctl)
            expect(call(dst_port, "activate", activation, admin=True), (200, original_activation))
            expect(call(dst_port, "start-status", start_key), (200, start_receipt))
            expect(call(dst_port, "cancel-status", cancel_body, admin=True), (200, cancelled))
            expect(target(HISTORY, id=saga), history)
            expect(target(QUEUE.replace("FROM saga_queue q", "FROM saga_queue q WHERE message_id LIKE :'id'||':%'"), id=saga),
                   original_outbox)
            expect(target("SELECT attempted,receipt IS NULL FROM saga_queue WHERE message_id=:'key';", key=charge_key), "f|t")
            expect(call(src_port, "dispatch", charge_key), (200, b"RETIRED"))
            expect(call(dst_port, "dispatch", charge_key), (200, b"RECONCILE_ONLY"))
            release_key = f"{saga}:release:command"
            expect(call(dst_port, "dispatch", release_key), (200, b"HANDED_OFF"))
            release_result = result(new_stock, "release")
            received = call(dst_port, "receive", release_result)
            expect(received[0], 200)
            expect(call(dst_port, "receive", release_result), received)
            expect(call(dst_port, "dispatch", release_key), (200, b"HANDED_OFF"))
            expect(target(CHECKPOINT, id=saga), "COMPENSATED|3|t")
            expect(source(QUEUE), original_outbox)
            expect(target(HISTORY, id=saga), history)
            expect(new_stock("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga), "f|1")
            for sql in (payment, new_payment):
                expect(sql("SELECT count(*) FROM payment_decision;"), "0")
            with lock:
                expect(dict(observed), {("/saga/receive", "reserve"): 1, ("/saga/receive", "release"): 1})
            print("DC-18/DC-41 migration PASS: cancelled charge stays historical; restarted target uses the reserved compensation slot once")
            return
        pool = stack.enter_context(ThreadPoolExecutor(1))
        stack.callback(release_charge_ack.set)
        unresolved = pool.submit(call, src_port, "dispatch", charge_key)
        expect(charge_committed.wait(7), True)
        with lock:
            expect(len(charge_ack), 1)
        expect(source("SELECT attempted,receipt IS NULL FROM saga_queue WHERE message_id=:'key';", key=charge_key), "t|t")
        charge_result = result(payment, "charge")
        charge_wire = source("SELECT wire FROM saga_queue WHERE message_id=:'key';", key=charge_key)
        expect(call(ports["paymentTarget"], "receive", charge_wire), (409, b"ID_CONFLICT"))
        payment_before = (payment(QUEUE), payment(INBOX))
        expect(payment("SELECT count(*) FROM payment_decision WHERE saga_id=:'id';", id=saga), "1")
        cancel_body = f"{saga}|forward-cancel|1|charge outcome not confirmed"
        status, cancel_receipt = call(src_port, "cancel", cancel_body, admin=True)
        expect(status, 200)
        expect(json.loads(cancel_receipt)["decision"], "APPLIED")
        expect(source(CHECKPOINT, id=saga), "CHARGING|2|t")
        expect(source(TIMER, id=saga), "SCHEDULED")
        timer_identity, history = source(TIMER_IDENTITY, id=saga), source(HISTORY, id=saga)
        if not timer_identity or not history:
            raise AssertionError("source did not persist the original timer identity and cancellation audit")
        # Represent a worker that stopped after claim but before fire. No business effect has started.
        old_version = int(source("""
            UPDATE nd_timer SET state='LEASED', token=gen_random_uuid(), lease_until=clock_timestamp()+interval '1 minute',
              version=version+1 WHERE slot=:'id'||':charge' RETURNING version;
        """, id=saga))

        plan = uuid.uuid4().hex
        retirement_body, activation_body = f"{saga}|{plan}|target", f"{saga}|{plan}"
        status, retirement = call(src_port, "retire", retirement_body, admin=True)
        expect(status, 200)
        expect(call(src_port, "retirement", saga, admin=True), (200, retirement))
        expect(source("SELECT phase,plan FROM ns_saga_snapshot WHERE saga_id=:'id';", id=saga), f"RETIRED|{plan}")
        release_charge_ack.set()
        expect(unresolved.result(timeout=8), (200, b"RETIRED"))
        expect(source("SELECT receipt IS NULL FROM saga_queue WHERE message_id=:'key';", key=charge_key), "t")

        def source_snapshot():
            return (source(CHECKPOINT, id=saga), source(TIMER, id=saga), source(TIMER_IDENTITY, id=saga),
                    source(QUEUE), source(INBOX), source(HISTORY, id=saga), source("SELECT count(*) FROM saga_probe;"))

        retired = source_snapshot()
        migrated_queue, migrated_inbox = source(QUEUE), source(INBOX)
        late_cancel = f"{saga}|late-cancel|2|must not write the retired checkout"

        def assert_retired_authority(port):
            expect(call(port, "dispatch", charge_key), (200, b"RETIRED"))
            expect(call(port, "dispatch"), (200, b"IDLE"))
            expect(call(port, "reconcile", admin=True), (200, b"IDLE"))
            expect(call(port, "receive", charge_result), (409, b"ID_CONFLICT"))
            expect(call(port, "cancel", late_cancel, admin=True), (409, b"ID_CONFLICT"))
            expect(call(port, "cancel-status", late_cancel, admin=True), (404, b"UNKNOWN"))
            expect(source_snapshot(), retired)

        assert_retired_authority(src_port)
        kill(src_proc)
        src_proc, src_port = boot(source_uri, source_ctl)
        expect(call(src_port, "retire", retirement_body, admin=True), (200, retirement))
        expect(call(src_port, "retire", f"{saga}|different-plan|target", admin=True), (409, b"CONFLICT"))
        expect(call(src_port, "start-status", start_key), (200, start_receipt))
        expect(call(src_port, "cancel-status", cancel_body, admin=True), (200, cancel_receipt))
        assert_retired_authority(src_port)

        target_ctl = {"RESOURCE": "target", "SOURCE": "source", "SOURCE_URL": f"http://127.0.0.1:{src_port}"}
        dst_proc, dst_port = boot(target_uri, target_ctl)
        expect(call(dst_port, "start-status", start_key), (503, b"START_AUTHORITY_UNKNOWN"))
        expect(call(dst_port, "start", start_body), (503, b"START_AUTHORITY_UNKNOWN"))
        expect(call(dst_port, "activate", f"{saga}|different-plan", admin=True), (409, b"CONFLICT"))
        changed = dict(group, paymentTarget=dict(peers["paymentTarget"], incarnation="differentPaymentTarget"))
        other_proc, other_port = boot(target_uri, dict(target_ctl, GROUP_PEERS=json.dumps(changed)))
        expect(call(other_port, "activate", activation_body, admin=True), (409, b"CONFLICT"))
        expect(stock("SELECT count(*) FROM checkout_participant_move;"), "0")
        kill(other_proc)
        direct = json.dumps(dict(v=1, saga=saga, id=plan, role="stock", source="stockSource", target="stockTarget"))
        expect(request(ports["stockTarget"], cutover_path + "activate", direct, operator)[0], 403)
        block_payment_retirement.set()
        expect(call(dst_port, "activate", activation_body, admin=True), (409, b"CONFLICT"))
        expect(stock("SELECT phase FROM checkout_participant_move;"), "RETIRED")
        expect(payment("SELECT count(*) FROM checkout_participant_move;"), "0")
        expect(new_stock("SELECT phase FROM checkout_participant_move;"), "STANDBY")
        expect(new_payment("SELECT phase FROM checkout_participant_move;"), "STANDBY")
        expect(target(CHECKPOINT, id=saga), "")
        block_payment_retirement.clear()
        target(f"""
            CREATE TABLE {GATE}(id int);
            CREATE FUNCTION block_forward_cutover() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                LOCK TABLE {GATE} IN ROW EXCLUSIVE MODE;
                RETURN NEW;
            END;
            $$;
            CREATE TRIGGER block_forward_cutover AFTER INSERT ON saga_state
            FOR EACH ROW EXECUTE FUNCTION block_forward_cutover();
        """)
        with hold_table(target, GATE) as reached:
            with unread_post(dst_port, "/saga/activate", activation_body, operator):
                reached(1)
                expect(target(CHECKPOINT, id=saga), "")
                kill(dst_proc)
        # DDL waits out the disconnected transaction before the rollback assertions.
        target("DROP TRIGGER block_forward_cutover ON saga_state;")
        for table in ("saga_state", "saga_queue", "nd_dc03_inbox", "nd_timer", "nd_timer_owner",
                      "ns_saga_start", "saga_cancel_receipt", "nd_management_command", "nd_management_audit"):
            expect(target(f"SELECT count(*) FROM {table};"), "0")
        expect(target("SELECT count(*) FROM ns_saga_snapshot WHERE phase='ACTIVE';"), "0")
        expect(source_snapshot(), retired)
        expect(new_stock("SELECT phase FROM checkout_participant_move;"), "ACTIVE")
        expect(new_payment("SELECT phase FROM checkout_participant_move;"), "ACTIVE")
        expect((new_payment(QUEUE), new_payment(INBOX)), payment_before)

        dst_proc, dst_port = boot(target_uri, target_ctl)
        with unread_post(dst_port, "/saga/activate", activation_body, operator):
            activation = committed_activation(target, saga)
            kill(dst_proc)
        kill(src_proc)
        _, dst_port = boot(target_uri, target_ctl)
        expect(call(dst_port, "activate", activation_body, admin=True), (200, activation))
        expect(call(dst_port, "activate", f"{saga}|different-plan", admin=True), (409, b"CONFLICT"))
        expect(call(dst_port, "start-status", start_key), (200, start_receipt))
        expect(call(dst_port, "start", start_body), (200, start_receipt))
        expect(call(dst_port, "cancel-status", cancel_body, admin=True), (200, cancel_receipt))
        expect(call(dst_port, "cancel", cancel_body, admin=True), (200, cancel_receipt))
        expect(call(dst_port, "cancel-status", late_cancel, admin=True), (404, b"UNKNOWN"))
        expect(target(HISTORY, id=saga), history)
        expect(target(QUEUE), migrated_queue)
        expect(target(INBOX), migrated_inbox)
        expect(call(dst_port, "receive", reserve_result), (200, reserve_ack))
        expect(target(CHECKPOINT, id=saga), "CHARGING|2|t")
        expect(target(TIMER_IDENTITY, id=saga), timer_identity)
        expect(target(TIMER, id=saga), "SCHEDULED")
        expect(target("SELECT token IS NULL,lease_until IS NULL,version FROM nd_timer;"), f"t|t|{old_version + 1}")
        expect(target("SELECT count(*) FROM saga_probe;"), "0")

        expect(call(dst_port, "dispatch", charge_key), (200, b"RECONCILE_ONLY"))
        expect(call(dst_port, "reconcile", admin=True), (200, b"RECONCILED"))
        expect(call(dst_port, "reconcile", admin=True), (200, b"IDLE"))
        expect(target(TIMER, id=saga), "FIRED")
        expect(target("SELECT count(*) FROM saga_probe;"), "0")
        expect(target(CHECKPOINT, id=saga), "COMPENSATING|3|t")
        status, ack = call(dst_port, "receive", charge_result)
        expect(status, 200)
        expect(call(dst_port, "receive", charge_result), (200, ack))
        release_key = f"{saga}:release:command"
        release_wire = target("SELECT wire FROM saga_queue WHERE message_id=:'key';", key=release_key)
        expect(call(ports["stockSource"], "receive", release_wire), (409, b"ID_CONFLICT"))
        expect(call(ports["paymentSource"], "dispatch", f"{saga}:charge:result"), (200, b"RETIRED"))
        expect(call(dst_port, "dispatch", release_key), (200, b"HANDED_OFF"))
        release_result = result(new_stock, "release")
        status, ack = call(dst_port, "receive", release_result)
        expect(status, 200)
        expect(call(dst_port, "receive", release_result), (200, ack))
        expect(call(dst_port, "dispatch", release_key), (200, b"HANDED_OFF"))
        expect(target(CHECKPOINT, id=saga), "COMPENSATED|4|t")
        expect(target(HISTORY, id=saga), history)
        expect(source_snapshot(), retired)
        expect((payment(QUEUE), payment(INBOX)), payment_before)
        expect(payment("SELECT phase FROM checkout_participant_move;"), "RETIRED")
        expect(stock("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga), "t|0")
        expect(new_stock("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga), "f|1")
        with lock:
            expect(dict(observed), {("/saga/receive", "reserve"): 1, ("/saga/receive", "charge"): 1,
                                    ("/saga/outcome", "charge"): 1, ("/saga/receive", "release"): 1})
        print("Forward Saga group PASS: all sources retire before any target, activation rollback and replay, original timer and audits, one charge and release")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary, early=True)
    run(binary)
    run(binary, cancelled_unsent=True)

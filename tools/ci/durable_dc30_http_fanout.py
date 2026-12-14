"""DC-30 EVENT/NONE: lose one committed HTTP receipt, restart, and retry its original envelope."""

import argparse
import hashlib
import json
import os
import queue
import secrets
import subprocess
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, _hold_fixture_lock, advance_retention_clock, database, expect, hold_table, request, start, stop
from durable_outbox_copy import read_across_activation_change, wait_for as wait_until
from durable_outbox_trace import OTHER, PARENT, TRACE, WIRE, post
from durable_query_command import cutover_single_plan
from saga_forward_cutover import unread_post


def wait_for(read, expected):
    deadline = time.monotonic() + 10
    while True:
        actual = read()
        if actual == expected:
            return
        if time.monotonic() >= deadline:
            expect(actual, expected)
        time.sleep(.025)


def verify_storage_profile(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)

        def refuse(uri, table, role="outbox", **options):
            start(stack, binary, role, uri, token, **options,
                  expected_start_failure=f"IllegalStateException: Durable schema mismatch: {table}")

        empty, blank = stack.enter_context(database("empty_restore"))
        refuse(empty, "nd_outbox_writer")
        expect(blank("SELECT to_regclass('nd_outbox_writer') IS NULL;"), "t")
        uri, sql = stack.enter_context(database("outbox"))
        sql("ALTER TABLE nd_outbox RENAME COLUMN lease_until TO missing_cutoff;")
        refuse(uri, "nd_outbox")
        sql("""
            ALTER TABLE nd_outbox RENAME COLUMN missing_cutoff TO lease_until;
            ALTER TABLE nd_outbox DROP CONSTRAINT nd_outbox_operation_id_key,
                ADD CONSTRAINT weak_operation UNIQUE(operation_id) DEFERRABLE INITIALLY DEFERRED;
        """)
        refuse(uri, "nd_outbox")
        sql("""
            ALTER TABLE nd_outbox DROP CONSTRAINT weak_operation;
            CREATE UNIQUE INDEX restored_operation ON nd_outbox(operation_id);
            DROP INDEX nd_outbox_fanout_target;
            CREATE UNIQUE INDEX nd_outbox_fanout_target ON nd_outbox(fanout_invocation_id,target_id)
                WHERE fanout_invocation_id IS NULL;
        """)
        refuse(uri, "nd_outbox", outbox_fanout=True)
        sql("""
            DROP INDEX nd_outbox_fanout_target;
            CREATE UNIQUE INDEX restored_roster ON nd_outbox(fanout_invocation_id,target_id)
                WHERE fanout_invocation_id IS NOT NULL;
        """)
        sender, port = start(stack, binary, "outbox", uri, token, outbox_fanout=True)
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+600;"))
        wire = json.dumps(dict(key="schema-repaired", payload="7", deadline=deadline))
        first = request(port, "/outbox/submit-fanout", wire, token)
        expect(first[0], 200)
        expect(request(port, "/outbox/submit-fanout", wire, token), first)
        expect(sql("SELECT count(*) FROM nd_outbox;"), "2")
        stop(sender)
        inbox, receive = stack.enter_context(database("receiver"))
        receive("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")
        for table, column, asynchronous in (("nd_dc03_inbox", "is_alias", False),
                                            ("nd_async_inbox", "canonical_message_id", True)):
            receive(f"DROP INDEX {table}_canonical_invocation;")
            refuse(inbox, table, "receiver", async_inbox=asynchronous)
            receive(f"""CREATE UNIQUE INDEX {table}_canonical_invocation
                       ON {table}(namespace,tenant,source_id,target_id,invocation_id) WHERE {column} IS NULL;""")
            if asynchronous:
                # Readiness alone does not guarantee the background worker reached the fixture gate.
                with hold_table(receive, "receipt_gate") as blocked:
                    worker, _ = start(stack, binary, "receiver", inbox, token, async_inbox=True)
                    blocked(1)
            else:
                worker, _ = start(stack, binary, "receiver", inbox, token)
            stop(worker)
        print("DC-15 storage startup PASS: missing schema, lease, immediate key and canonical indexes fenced")


def verify_wal_durability(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, sql = stack.enter_context(database("outbox"))
        sql('ALTER DATABASE :"DBNAME" SET synchronous_commit TO off;')
        expect(sql("SHOW synchronous_commit;"), "off")
        start(stack, binary, "outbox", source, token, outbox_fanout=True,
              expected_start_failure="IllegalStateException: Durable requires local WAL durability")
        sql('ALTER DATABASE :"DBNAME" SET synchronous_commit TO on;')
        expect(sql("SHOW synchronous_commit;"), "on")
        sql("ALTER TABLE nd_outbox SET UNLOGGED;")
        start(stack, binary, "outbox", source, token, outbox_fanout=True,
              expected_start_failure="IllegalStateException: Durable requires local WAL durability")
        sql("ALTER TABLE nd_outbox SET LOGGED; CREATE TABLE fixture_fanout_effect(invocation_id uuid PRIMARY KEY);")
        sender, port = start(stack, binary, "outbox", source, token, outbox_fanout=True)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        event = json.dumps(dict(key="wal-event", payload="7", deadline=deadline))
        fanout = json.dumps(dict(key="wal-fanout", payload="7", deadline=deadline, prepared=True))
        counts = "SELECT (SELECT count(*) FROM nd_submission), (SELECT count(*) FROM nd_outbox);"

        # Sequence advances survive rollback, proving each request reached the deferred fault.
        sql("""
            CREATE SEQUENCE wal_fault;
            CREATE FUNCTION downgrade_commit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                SET LOCAL synchronous_commit = off;
                PERFORM nextval('wal_fault');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER downgrade_commit AFTER INSERT ON nd_outbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.target_id='ledger')
                EXECUTE FUNCTION downgrade_commit();
        """)
        expect(request(port, "/outbox/submit", event, token), (503, b"UNKNOWN"))
        expect(sql("SELECT last_value,is_called FROM wal_fault;"), "1|t")
        expect(sql(counts), "0|0")
        expect(request(port, "/outbox/submit-fanout", fanout, token), (503, b"UNKNOWN"))
        expect(sql("SELECT last_value FROM wal_fault;"), "2")
        expect(sql(counts), "0|0")
        expect(sql("SELECT count(*) FROM fixture_fanout_effect;"), "0")
        sql("DROP TRIGGER downgrade_commit ON nd_outbox;")

        single = request(port, "/outbox/submit", event, token)
        expect(single[0], 200)
        expect(sql("SELECT operation_id FROM nd_outbox;"), single[1].decode())
        group = request(port, "/outbox/submit-fanout", fanout, token)
        expect(group[0], 200)
        receipt = json.loads(group[1])
        expect(sql("""SELECT target_id,operation_id FROM nd_outbox
                      WHERE fanout_invocation_id=:'id' ORDER BY target_id;""", id=receipt["invocationId"]),
               "\n".join(sorted(f"{m['targetId']}|{m['operationId']}" for m in receipt["members"])))
        expect(sql(counts), "3|3")
        stop(sender)
        _, port = start(stack, binary, "outbox", source, token, outbox_fanout=True)
        expect(request(port, "/outbox/submit", event, token), single)
        expect(request(port, "/outbox/submit-fanout", fanout, token), group)
        expect(sql(counts), "3|3")
        expect(sql("SELECT invocation_id FROM fixture_fanout_effect;"), receipt["invocationId"])
        print("DC-30 WAL durability PASS: startup refused, deferred downgrade rolled back, retries replayed")


def verify_group_integrity(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, sql = stack.enter_context(database("outbox"))
        remote, ledger = stack.enter_context(database("receiver"))
        _, receiver = start(stack, binary, "receiver", remote, token)
        _, port = start(stack, binary, "outbox", source, token, outbox_fanout=True)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        wire = json.dumps(dict(key="group", payload="7", deadline=deadline))
        endpoint = "/outbox/submit-fanout"
        original = request(port, endpoint, wire, token)
        expect(original[0], 200)
        invocation = json.loads(original[1])["invocationId"]

        def status():
            code, raw = request(port, "/outbox/status-fanout", invocation, token)
            expect(code, 200)
            return json.loads(raw)

        # Alter just the peer. Neither target may dispatch, including the untouched anchor.
        sql("""UPDATE nd_outbox SET delivery_trace_id=repeat('c',32),delivery_parent_span_id=repeat('d',16)
               WHERE target_id='ledger';""")
        expect(status()["type"].rsplit(".", 1)[-1], "Unknown")
        expect(set(status()), {"type"})
        expect(request(port, "/outbox/find", wire, token), (200, b"UNKNOWN"))
        for member in json.loads(original[1])["members"]:
            probe = json.dumps(dict(operationId=member["operationId"]))
            code, raw = request(port, "/outbox/status", probe, token)
            expect(code, 200)
            expect(json.loads(raw)["type"].rsplit(".", 1)[-1], "Unknown")
            expect(request(port, "/outbox/reconcile", probe, token), (200, b"UNKNOWN"))
        expect(request(port, endpoint, wire, token), (503, b"ADMISSION_REJECTED"))
        other = json.dumps(dict(key="unrelated", payload="3", deadline=deadline))
        expect(request(port, "/outbox/submit", other, token)[0], 200)
        worker, _ = start(stack, binary, "outbox", source, token, receiver, outbox_fanout=True)
        wait_for(lambda: sql("SELECT delivery_state FROM nd_outbox WHERE fanout_invocation_id IS NULL;"), "HANDED_OFF")
        stop(worker)
        expect(ledger("SELECT balance,applies FROM ledger;"), "3|1")
        expect(sql("""SELECT count(*) FROM nd_outbox WHERE fanout_invocation_id IS NOT NULL
                      AND delivery_state='READY' AND attempts=0 AND lease_token IS NULL;"""), "2")
        sql("""UPDATE nd_outbox SET delivery_trace_id=NULL,delivery_parent_span_id=NULL
               WHERE fanout_invocation_id IS NOT NULL;""")
        expect(request(port, endpoint, wire, token), original)
        expect(request(port, "/outbox/find", wire, token), (200, invocation.encode()))
        expect(status()["type"].rsplit(".", 1)[-1], "Found")
        print("DC-30 group integrity PASS: divergent lineage blocked both claims, independent EVENT delivered")
        # Pause inside the statement, after PostgreSQL has acquired its snapshot.
        # A later membership query would incorrectly validate the earlier observation.
        sql("""
            ALTER TABLE nd_outbox RENAME TO snapshot_events;
            CREATE FUNCTION pause_snapshot() RETURNS boolean LANGUAGE plpgsql VOLATILE AS $$
            BEGIN
                PERFORM pg_advisory_xact_lock_shared(30046);
                RETURN true;
            END $$;
            CREATE VIEW nd_outbox AS SELECT * FROM snapshot_events WHERE pause_snapshot();
        """)
        with ThreadPoolExecutor(1) as pool:
            for op, data in (("status", json.dumps(dict(operationId=invocation))), ("find", wire)):
                sql("UPDATE snapshot_events SET payload='different' WHERE target_id='ledger' AND fanout_invocation_id IS NOT NULL;")
                with _hold_fixture_lock(sql, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock(30046);",
                                        "fanout snapshot") as blocked:
                    observing = pool.submit(request, port, "/outbox/" + op, data, token)
                    blocked(1)
                    sql("UPDATE snapshot_events SET payload='7' WHERE target_id='ledger' AND fanout_invocation_id IS NOT NULL;")
                code, raw = observing.result(timeout=5)
                expect(code, 200)
                if op == "status":
                    expect(json.loads(raw)["type"].rsplit(".", 1)[-1], "Unknown")
                else:
                    expect(raw, b"UNKNOWN")
                expect(request(port, "/outbox/find", wire, token), (200, invocation.encode()))
        sql("DROP VIEW nd_outbox; DROP FUNCTION pause_snapshot(); ALTER TABLE snapshot_events RENAME TO nd_outbox;")
        print("DC-29/DC-30 PASS: member status and key reads never borrow later group repairs")
        for target in ("ledger", "audit", ""):
            sql("UPDATE nd_outbox SET fanout_invocation_id=NULL WHERE fanout_invocation_id=:'id' "
                "AND (:'which'='' OR target_id=:'which');", id=invocation, which=target)
            for member in json.loads(original[1])["members"]:
                probe = json.dumps(dict(operationId=member["operationId"]))
                code, raw = request(port, "/outbox/status", probe, token)
                expect(code, 200)
                expect(json.loads(raw)["type"].rsplit(".", 1)[-1], "Unknown")
                expect(request(port, "/outbox/reconcile", probe, token), (200, b"UNKNOWN"))
            expect(request(port, "/outbox/find", wire, token), (200, b"UNKNOWN"))
            if target:
                sql("UPDATE nd_outbox SET fanout_invocation_id=:'id' WHERE payload='7';", id=invocation)
        # Both detached rows precede this healthy EVENT in the dispatch queue.
        healthy = json.dumps(dict(key="after-detach", payload="4", deadline=deadline))
        expect(request(port, "/outbox/submit", healthy, token)[0], 200)
        worker, _ = start(stack, binary, "outbox", source, token, receiver, outbox_fanout=True)
        wait_for(lambda: sql("SELECT delivery_state FROM nd_outbox WHERE payload='4';"), "HANDED_OFF")
        stop(worker)
        expect(sql("SELECT count(*) FROM nd_outbox WHERE payload='7' AND attempts=0 AND delivery_state='READY';"), "2")
        expect(ledger("SELECT balance,applies FROM ledger;"), "7|2")
        sql("UPDATE nd_outbox SET fanout_invocation_id=:'id' WHERE payload='7';", id=invocation)
        expect(request(port, endpoint, wire, token), original)
        print("DC-30 detached members PASS: no single-target dispatch, original invocation recovered")


def verify_result_plan_overlap(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, sql = stack.enter_context(database("outbox"))
        remote, ledger = stack.enter_context(database("receiver"))
        _, receiver = start(stack, binary, "receiver", remote, token)
        lookups = []

        class Lookup(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                lookups.append(self.path)
                self.send_error(404)

        peer = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Lookup))
        thread = threading.Thread(target=peer.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(peer.shutdown)
        _, port = start(stack, binary, "outbox", source, token, outbox_fanout=True, outbox_lookup_port=peer.server_port)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))

        def call(route, body):
            return request(port, "/outbox/" + route, body, token)

        group = json.dumps(dict(key="overlap-group", payload="7", deadline=deadline))
        single = json.dumps(dict(key="overlap-single", payload="9", deadline=deadline))
        fanout = call("submit-fanout", group)
        event = call("submit", single)
        expect(fanout[0], 200)
        expect(event[0], 200)
        receipt = json.loads(fanout[1])
        anchor = receipt["invocationId"]
        sibling, = [m["operationId"] for m in receipt["members"] if m["operationId"] != anchor]
        standalone = event[1].decode()
        probes = [json.dumps(dict(operationId=op)) for op in (anchor, sibling, standalone)]
        reads = [("status-fanout", anchor)] + [("status", probe) for probe in probes]

        def observe(kind):
            views = []
            for route, body in reads:
                code, raw = call(route, body)
                expect(code, 200)
                view = json.loads(raw)
                expect(view["type"].rsplit(".", 1)[-1], kind)
                if kind == "Unknown":
                    expect(set(view), {"type"})
                views.append(view)
            return views

        original = observe("Found")
        # V030: only the non-anchor peer and the standalone EVENT have competing plans.
        inserted = sql("""
            INSERT INTO nd_result_plan(operation_id,namespace,tenant,caller_scope,invocation_id)
            SELECT operation_id,namespace,tenant,caller_scope,operation_id::text FROM nd_outbox
            WHERE (operation_id=:'peer' AND fanout_invocation_id=:'anchor' AND operation_id<>fanout_invocation_id)
               OR (operation_id=:'single' AND fanout_invocation_id IS NULL)
            RETURNING operation_id;
        """, peer=sibling, anchor=anchor, single=standalone)
        expect(sorted(inserted.splitlines()), sorted([sibling, standalone]))
        observe("Unknown")
        for wire in (group, single):
            expect(call("find", wire), (200, b"UNKNOWN"))
        for probe in probes:
            expect(call("reconcile", probe), (200, b"UNKNOWN"))
        expect(lookups, [])
        expect(call("submit-fanout", group), (503, b"ADMISSION_REJECTED"))
        expect(call("submit", single), (503, b"UNKNOWN"))

        healthy = json.dumps(dict(key="independent", payload="3", deadline=deadline))
        code, live = call("submit", healthy)
        expect(code, 200)
        worker, _ = start(stack, binary, "outbox", source, token, receiver, outbox_fanout=True)
        wait_for(lambda: sql("SELECT delivery_state FROM nd_outbox WHERE operation_id=:'id';", id=live.decode()),
                 "HANDED_OFF")
        stop(worker)
        expect(ledger("SELECT balance,applies FROM ledger;"), "3|1")
        expect(sql("""SELECT count(*) FROM nd_outbox WHERE operation_id<>:'id' AND delivery_state='READY'
                      AND attempts=0 AND lease_token IS NULL AND receipt_id IS NULL;""", id=live.decode()), "3")
        removed = sql("DELETE FROM nd_result_plan WHERE operation_id IN (:'peer',:'single') RETURNING operation_id;",
                      peer=sibling, single=standalone)
        expect(sorted(removed.splitlines()), sorted([sibling, standalone]))
        expect(observe("Found"), original)
        expect(call("find", group), (200, anchor.encode()))
        expect(call("find", single), event)
        expect(call("submit-fanout", group), fanout)
        expect(call("submit", single), event)
        for probe in probes:
            expect(call("reconcile", probe), (200, b"UNKNOWN"))
        expect(lookups, ["/outbox/lookup"] * len(probes))
        expect(sql("SELECT (SELECT count(*) FROM nd_submission),count(*) FROM nd_outbox;"), "4|4")
        print("DC-30 EVENT PASS: overlapping result plans fence group and single; healthy work proceeds, original keys recover")


def insert_competing_plan(sql, operation):
    expect(sql("""
        INSERT INTO nd_result_plan(operation_id,namespace,tenant,caller_scope,invocation_id)
        SELECT operation_id,namespace,tenant,caller_scope,operation_id::text
        FROM nd_outbox WHERE operation_id=:'op' RETURNING operation_id;
    """, op=operation), operation)


def verify_member_recovery(binary):
    from durable_outbox_evidence import protect_commands

    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, sql = stack.enter_context(database("outbox"))
        protect_commands(sql)
        with patch.dict(os.environ, DC03_FANOUT_THREE="1"):
            _, port = start(stack, binary, "outbox", source, token, outbox_fanout=True)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        status, raw = request(port, "/outbox/submit-fanout",
                              json.dumps(dict(key="recover-group", payload="7", deadline=deadline)), token)
        expect(status, 200)
        members = {m["targetId"]: m["operationId"] for m in json.loads(raw)["members"]}
        expect(sorted(members), ["audit", "ledger", "warehouse"])
        sql("""
            UPDATE nd_outbox SET delivery_state='QUARANTINED',attempts=3,last_outcome='UNCONFIRMED';
            CREATE TABLE missing_peer AS SELECT * FROM nd_outbox WHERE target_id='warehouse';
            DELETE FROM nd_outbox WHERE target_id='warehouse';
        """)
        command = json.dumps(dict(operationId=members["ledger"], commandId="retry-ledger", expectedAttempts=3))
        expect(request(port, "/outbox/recover", command, token), (503, b"UNKNOWN"))
        expect(request(port, "/outbox/recover-status", command, token), (404, b"UNKNOWN"))
        expect(sql("SELECT count(*) FROM nd_management_command;"), "0")
        expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='QUARANTINED' AND replay_limit=0;"), "2")
        sql("INSERT INTO nd_outbox SELECT * FROM missing_peer;")
        insert_competing_plan(sql, members["warehouse"])
        expect(request(port, "/outbox/recover", command, token), (503, b"UNKNOWN"))
        expect(request(port, "/outbox/recover-status", command, token), (404, b"UNKNOWN"))
        expect(sql("SELECT count(*) FROM nd_management_command;"), "0")
        expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='QUARANTINED' AND replay_limit=0;"), "3")
        expect(sql("DELETE FROM nd_result_plan RETURNING operation_id;"), members["warehouse"])
        siblings = "SELECT to_jsonb(o) FROM nd_outbox o WHERE target_id<>'ledger' ORDER BY target_id;"
        before = sql(siblings)
        sql("""
            CREATE SEQUENCE peer_fault;
            CREATE FUNCTION change_peer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET delivery_state='READY', replay_limit=attempts+1 WHERE target_id='warehouse';
                IF FOUND THEN PERFORM nextval('peer_fault'); END IF;
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER change_peer AFTER INSERT ON nd_management_audit
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION change_peer();
        """)
        expect(request(port, "/outbox/recover", command, token), (503, b"UNKNOWN"))
        expect(sql("SELECT is_called FROM peer_fault;"), "t")
        expect(sql(siblings), before)
        expect(sql("SELECT count(*) FROM nd_outbox WHERE delivery_state='QUARANTINED' AND replay_limit=0;"), "3")
        expect(sql("SELECT count(*) FROM nd_management_command;"), "0")
        sql("DROP TRIGGER change_peer ON nd_management_audit; DROP FUNCTION change_peer(); DROP SEQUENCE peer_fault;")
        decision = request(port, "/outbox/recover", command, token)
        expect(decision[0], 200)
        expect(json.loads(decision[1])["decision"], "APPLIED")
        expect(request(port, "/outbox/recover", command, token), decision)
        expect(sql(siblings), before)
        expect(sql("SELECT operation_id,attempts,replay_limit FROM nd_outbox WHERE delivery_state='READY';"),
               f"{members['ledger']}|3|4")
        expect(sql("SELECT operation_id,receipt_id FROM nd_outbox_recovery_history;"),
               f"{members['ledger']}|{json.loads(decision[1])['receiptId']}")
        print("DC-30/DC-39 manual recovery PASS: incomplete roster rejected; only original target admitted")


def verify_missing_member(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, sql = stack.enter_context(database("outbox_migration"))
        remote, ledger = stack.enter_context(database("receiver"))
        _, receiver = start(stack, binary, "receiver", remote, token)
        with patch.dict(os.environ, DC03_FANOUT_THREE="1"):
            _, port = start(stack, binary, "outbox", source, token, outbox_drain=True, outbox_fanout=True)
        deadline = int(sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        wire = json.dumps(dict(key="three-targets", payload="7", deadline=deadline))
        endpoint = "/outbox/submit-fanout"
        original = request(port, endpoint, wire, token)
        expect(original[0], 200)
        receipt = json.loads(original[1])
        invocation = receipt["invocationId"]
        members = receipt["members"]
        expect(sorted(m["targetId"] for m in members), ["audit", "ledger", "warehouse"])
        warehouse = next(m["operationId"] for m in members if m["targetId"] == "warehouse")

        def status():
            code, raw = request(port, "/outbox/status-fanout", invocation, token)
            expect(code, 200)
            return json.loads(raw)

        def expect_pair():
            expect(sql("""SELECT target_id FROM nd_outbox JOIN nd_submission USING(operation_id)
                          WHERE fanout_invocation_id=:'id' AND delivery_state='READY'
                          AND attempts=0 AND lease_token IS NULL ORDER BY target_id;""",
                       id=invocation), "audit\nledger")

        def remove_warehouse():
            # Leave a plausible two-target group with no orphan submission to reveal the loss.
            sql("""BEGIN;
                   CREATE TABLE saved_event AS SELECT * FROM nd_outbox WHERE operation_id=:'id';
                   CREATE TABLE saved_submission AS SELECT * FROM nd_submission WHERE operation_id=:'id';
                   DELETE FROM nd_outbox WHERE operation_id=:'id';
                   DELETE FROM nd_submission WHERE operation_id=:'id';
                   COMMIT;""", id=warehouse)
            expect_pair()

        def restore_warehouse():
            sql("""BEGIN;
                   INSERT INTO nd_submission SELECT * FROM saved_submission;
                   INSERT INTO nd_outbox SELECT * FROM saved_event;
                   DROP TABLE saved_event, saved_submission;
                   COMMIT;""")

        accepted = status()
        expect(accepted["type"].rsplit(".", 1)[-1], "Found")
        remove_warehouse()
        missing = status()
        expect(missing["type"].rsplit(".", 1)[-1], "Unknown")
        expect(set(missing), {"type"})
        expect(request(port, "/outbox/find", wire, token), (200, b"UNKNOWN"))
        expect(request(port, endpoint, wire, token), (503, b"ADMISSION_REJECTED"))
        other = json.dumps(dict(key="independent", payload="3", deadline=deadline))
        expect(request(port, "/outbox/submit", other, token)[0], 200)
        with patch.dict(os.environ, DC03_FANOUT_THREE="1"):
            worker, _ = start(stack, binary, "outbox", source, token, receiver, outbox_fanout=True)
        wait_for(lambda: sql("SELECT delivery_state FROM nd_outbox WHERE fanout_invocation_id IS NULL;"), "HANDED_OFF")
        stop(worker)
        expect(ledger("SELECT balance,applies FROM ledger;"), "3|1")
        expect_pair()
        restore_warehouse()
        expect(request(port, endpoint, wire, token), original)
        expect(request(port, "/outbox/find", wire, token), (200, invocation.encode()))
        expect(status(), accepted)

        expect(request(port, "/outbox/drain", "1000", token)[0], 200)
        expect(request(port, "/outbox/freeze", "", token), (200, b"true"))
        snapshot = request(port, "/outbox/manifest", "", token)
        expect(snapshot[0], 200)
        remove_warehouse()
        expect(request(port, "/outbox/manifest", "", token), (409, b"CONFLICT"))
        restore_warehouse()
        expect(request(port, "/outbox/manifest", "", token), snapshot)
        target, tgt = stack.enter_context(database("outbox_migration"))
        binding = ("three-target-writer", 2)
        tgt("UPDATE nd_outbox_writer SET resource_id=:'id',generation=2,writable=false;", id=binding[0])
        config = cutover_single_plan(stack, binary, source, target, sql, tgt, port, token, binding, page_size=4)
        _, route = start(stack, binary, "migration", target, token, cutover=config)
        lookup = json.dumps(dict(key="three-targets"))
        expect(request(route, "/outbox/authority-find", lookup, token), (200, invocation.encode()))
        status_path = "/outbox/authority-fanout-status/" + invocation
        code, group = request(route, status_path, "", token)
        expect(code, 200)
        expect([(m["targetId"], m["operationId"], m["messageId"]) for m in json.loads(group)["members"]],
               [(m["targetId"], m["operationId"], m["messageId"]) for m in members])
        expect(request(port, "/outbox/find", wire, token), (200, b"UNKNOWN"))
        with patch.dict(os.environ, DC03_FANOUT_THREE="1"):
            for _ in range(2):
                proc, active = start(stack, binary, "outbox", target, token, outbox_fanout=True,
                                     outbox_binding=binding)
                expect(request(active, endpoint, wire, token), original)
                stop(proc)
        for db in (sql, tgt):
            expect(db("SELECT count(*),sum(attempts) FROM nd_outbox WHERE fanout_invocation_id=:'id';",
                      id=invocation), "3|0")
        print("DC-30 missing member PASS: no partial claims; restored original receipt and frozen manifest")


def run(binary, *, late_evidence=False, manual_first=None):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, sender_sql = stack.enter_context(database("outbox" if manual_first is None else "outbox_migration"))
        if manual_first is not None:
            from durable_outbox_evidence import protect_commands
            protect_commands(sender_sql)
        peers = {}
        for target in ("ledger", "audit"):
            uri, sql = stack.enter_context(database("receiver"))
            _, port = start(stack, binary, "receiver", uri, token, target=target)
            peers[target] = (port, sql)

        observations = queue.Queue()
        release = threading.Event()
        attempts = {"ledger": 0, "audit": 0}
        spans = []
        lock = threading.Lock()

        class Relay(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                try:
                    expect(self.path, "/outbox/receive")
                    expect(self.headers.get("Authorization"), "Bearer " + token)
                    wire = self.rfile.read(int(self.headers["Content-Length"]))
                    identity = json.loads(wire)["identity"]
                    target = identity["target"]
                    trace = WIRE.fullmatch(self.headers.get("traceparent", ""))
                    if trace is None:
                        raise AssertionError("missing or invalid fan-out delivery traceparent")
                    expect(trace[1], TRACE)
                    if trace[2] in (PARENT, "0" * 16):
                        raise AssertionError("fan-out delivery reused the inbound parent span")
                    expect(self.headers.get("baggage"), None)
                    expect(self.headers.get("tracestate"), None)
                    with lock:
                        attempts[target] += 1
                        attempt = attempts[target]
                        spans.append(trace[2])
                    port, sql = peers[target]
                    status, reply = request(port, self.path, wire, token)
                    expect(status, 200)
                    receipt = json.loads(reply)
                    expect(receipt["identity"], identity)
                    expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
                    expect(sql("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';",
                               id=identity["messageId"]), receipt["receiptId"])
                    observations.put((target, attempt, wire, reply))
                    if target == "audit" and attempt == 1:
                        # No bytes of this receipt may reach the old process.
                        if not release.wait(30):
                            raise AssertionError("sender was not killed while the committed receipt was held")
                        self.close_connection = True
                        return
                    self.send_response(status)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(reply)))
                    self.end_headers()
                    self.wfile.write(reply)
                except Exception as error:
                    observations.put(error)
                    raise

        relay = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Relay))
        thread = threading.Thread(target=relay.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, 5)
        stack.callback(relay.shutdown)
        stack.callback(release.set)

        def launch_sender():
            with patch.dict(os.environ, DC03_OUTBOX_MAX_ATTEMPTS="1" if manual_first is not None else "8"):
                return start(stack, binary, "outbox", source, token, relay.server_port,
                             outbox_drain=True, outbox_concurrency=2, outbox_fanout=True, trace={"PROPAGATE": "1"})

        def observation():
            got = observations.get(timeout=12)
            if isinstance(got, Exception):
                raise got
            return got

        sender, sender_port = launch_sender()
        expires = int(sender_sql("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        submission = json.dumps({"key": "fanout-through-http", "payload": "7", "deadline": expires})
        endpoint = "/outbox/submit-fanout"
        expect(request(sender_port, endpoint, submission), (401, b"unauthorized"))
        status, enrollment = post(sender_port, endpoint, submission, token, {
            "traceparent": f"00-{TRACE}-{PARENT}-01", "baggage": "test=discard", "tracestate": "test=discard",
        })
        expect(status, 200)
        initial = json.loads(enrollment)
        members = {m["targetId"]: m for m in initial["members"]}
        expect(len(initial["members"]), 2)
        expect(set(members), set(peers))
        expect(len({row["messageId"] for row in members.values()}), 2)
        expect(len({row["operationId"] for row in members.values()}), 2)

        def status_of(invocation, suffix=""):
            code, body = request(sender_port, "/outbox/status-fanout" + suffix, invocation, token)
            expect(code, 200)
            return json.loads(body)

        def expect_group(states):
            group = status_of(initial["invocationId"])
            expect(group["type"].rsplit(".", 1)[-1], "Found")
            expect(group["invocationId"], initial["invocationId"])
            expect([row["targetId"] for row in group["members"]], sorted(states))
            expect({row["targetId"]: (row["deliveryState"], row.get("receiptId")) for row in group["members"]}, states)
            expect({row["targetId"]: row["operationId"] for row in group["members"]},
                   {target: row["operationId"] for target, row in members.items()})

        first = {}
        for _ in peers:
            target, attempt, wire, reply = observation()
            expect(attempt, 1)
            identity = json.loads(wire)["identity"]
            expect(identity["invocationId"], initial["invocationId"])
            expect(identity["messageId"], members[target]["messageId"])
            first[target] = (wire, reply)
        expect(set(first), set(peers))
        receipt_ids = {target: json.loads(reply)["receiptId"] for target, (_, reply) in first.items()}
        expect(len(set(receipt_ids.values())), 2)

        def deliveries():
            return sender_sql("""
                SELECT target_id,delivery_state,attempts,coalesce(receipt_id,'-')
                FROM nd_outbox ORDER BY target_id;
            """)

        unacked = f"audit|LEASED|1|-\nledger|HANDED_OFF|1|{receipt_ids['ledger']}"
        wait_for(deliveries, unacked)
        expect_group({"audit": ("LEASED", None), "ledger": ("HANDED_OFF", receipt_ids["ledger"])})
        expect(status_of(initial["invocationId"], "-other")["type"].rsplit(".", 1)[-1], "NotFound")
        expect(status_of(initial["invocationId"], "-denied")["type"].rsplit(".", 1)[-1], "Forbidden")
        revoked = status_of(initial["invocationId"], "-revoke")
        expect(revoked["type"].rsplit(".", 1)[-1], "Forbidden")
        expect("members" in revoked, False)
        def stored_trace():
            return sender_sql("""
                SELECT target_id, delivery_trace_id, delivery_parent_span_id FROM nd_outbox ORDER BY target_id;
            """)

        lineage = stored_trace()
        trace_rows = [line.split("|") for line in lineage.splitlines()]
        expect([row[:2] for row in trace_rows], [["audit", TRACE], ["ledger", TRACE]])
        # Both rows originated in one handler span, not the remote caller's span.
        expect(trace_rows[0][2], trace_rows[1][2])
        if trace_rows[0][2] in ("", PARENT, "0" * 16):
            raise AssertionError("invalid persisted fan-out parent span")
        expect(sender.poll(), None)
        sender.kill()
        sender.wait(timeout=5)
        release.set()
        expect(deliveries(), unacked)

        if late_evidence or manual_first is not None:
            if manual_first is not None:
                # Expire only the dead worker's lease; the real worker exhausts its one-attempt policy.
                sender_sql("UPDATE nd_outbox SET lease_until=clock_timestamp()-interval '1 second' "
                           "WHERE target_id='audit' AND delivery_state='LEASED';")
                sweeper, _ = launch_sender()
                wait_for(deliveries, unacked.replace("LEASED", "QUARANTINED"))
                stop(sweeper)
            # Query the actual peer without starting a replacement dispatcher.
            reader, sender_port = start(stack, binary, "outbox", source, token, outbox_fanout=True,
                                        outbox_lookup_port=peers["audit"][0])
            probe = json.dumps(dict(operationId=members["audit"]["operationId"]))
            command = json.dumps(dict(operationId=members["audit"]["operationId"],
                                      commandId="retry-audit", expectedAttempts=1))

            def recover(expected):
                decision = request(sender_port, "/outbox/recover", command, token)
                expect(decision[0], 200)
                expect(json.loads(decision[1])["decision"], expected)
                return decision

            if manual_first:
                decision = recover("APPLIED")
                wait_for(deliveries, unacked.replace("LEASED", "READY"))
            snapshot = "SELECT to_jsonb(o) FROM nd_outbox o ORDER BY target_id;"
            before = sender_sql(snapshot)
            sender_sql("""
                CREATE SEQUENCE peer_receipt_changed;
                CREATE FUNCTION replace_peer_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    UPDATE nd_outbox SET receipt_id=gen_random_uuid()::text WHERE target_id='ledger';
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing ledger'; END IF;
                    PERFORM nextval('peer_receipt_changed');
                    RETURN NULL;
                END $$;
                CREATE CONSTRAINT TRIGGER replace_peer_receipt AFTER UPDATE ON nd_outbox
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.target_id='audit')
                    EXECUTE FUNCTION replace_peer_receipt();
            """)
            expect(request(sender_port, "/outbox/reconcile", probe, token), (200, b"UNKNOWN"))
            expect(sender_sql("SELECT is_called FROM peer_receipt_changed;"), "t")
            expect(sender_sql(snapshot), before)
            sender_sql("DROP TRIGGER replace_peer_receipt ON nd_outbox;")
            expect(request(sender_port, "/outbox/reconcile", probe, token), (200, b"APPLIED"))
            expect(request(sender_port, "/outbox/reconcile", probe, token), (200, b"ALREADY_APPLIED"))
            if manual_first is False:
                decision = recover("CONFLICT")
            stop(reader)
            _, sender_port = launch_sender()
            expect(request(sender_port, "/outbox/await-poll", "", token), (200, b"POLLED"))
            expect_group({target: ("HANDED_OFF", receipt) for target, receipt in receipt_ids.items()})
            expect(request(sender_port, endpoint, submission, token), (200, enrollment))
            if manual_first is not None:
                for path in ("/outbox/recover-status", "/outbox/recover"):
                    expect(request(sender_port, path, command, token), decision)
                expect(sender_sql("SELECT operation_id,receipt_id FROM nd_outbox_recovery_history;"),
                       f"{members['audit']['operationId']}|{json.loads(decision[1])['receiptId']}")
                expect(sender_sql("SELECT count(*) FROM nd_management_audit;"), "1")
                expect_group({target: ("HANDED_OFF", receipt) for target, receipt in receipt_ids.items()})
                expect(request(sender_port, "/outbox/drain", "1000", token)[0], 200)
                expect(request(sender_port, "/outbox/freeze", "", token), (200, b"true"))
                target_uri, target_sql = stack.enter_context(database("outbox_migration"))
                protect_commands(target_sql)
                binding = ("fanout-recovery", 2)
                target_sql("UPDATE nd_outbox_writer SET resource_id=:'id',generation=2,writable=false;", id=binding[0])
                audit = "SELECT to_jsonb(h) FROM nd_outbox_recovery_history h;"
                history = sender_sql(audit)
                frozen = sender_sql(snapshot)

                def standby(port):
                    expect(request(port, "/outbox/authority-recovery-key", "retry-audit", token), (503, b"UNKNOWN"))
                    expect(request(port, "/outbox/authority-replay", command, token), (503, b"UNKNOWN"))

                config = cutover_single_plan(stack, binary, source, target_uri, sender_sql, target_sql,
                                             sender_port, token, binding, page_size=3, check_standby=standby)
                expect(request(sender_port, "/outbox/recover", command, token), (503, b"UNKNOWN"))
                expect(request(sender_port, endpoint, submission, token), (503, b"UNKNOWN"))
                active, target_port = start(stack, binary, "outbox", target_uri, token, relay.server_port,
                                            outbox_binding=binding, outbox_drain=True, outbox_fanout=True)
                expect(request(target_port, "/outbox/await-poll", "", token), (200, b"POLLED"))
                expect(request(target_port, endpoint, submission, token), (200, enrollment))
                stop(active)
                for _ in range(2):
                    worker, route = start(stack, binary, "migration", target_uri, token, cutover=config)
                    expect(request(route, "/outbox/authority-recovery-key", "retry-audit", token), decision)
                    expect(request(route, "/outbox/authority-replay", command, token), decision)
                    lookup = json.dumps({"key": json.loads(submission)["key"]})
                    expect(request(route, "/outbox/authority-find", lookup, token),
                           (200, initial["invocationId"].encode()))
                    code, body = request(route, "/outbox/authority-fanout-status/" + initial["invocationId"], "", token)
                    expect(code, 200)
                    expect({m["targetId"]: m["receiptId"] for m in json.loads(body)["members"]}, receipt_ids)
                    stop(worker)
                expect(target_sql(audit), history)
                expect(sender_sql(snapshot), frozen)
                expect(sender_sql(audit), history)
                print(f"DC-39 fan-out cutover PASS: original key, both receipts and audit (manual_first={manual_first})")
            expect(attempts, {"ledger": 1, "audit": 1})
            for _, sql in peers.values():
                expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
            print("DC-30/DC-39 late evidence PASS: peer receipt protected, restart retains both original receipts")
            return

        _, sender_port = launch_sender()
        expect(request(sender_port, "/outbox/await-poll", "", token), (200, b"POLLED"))
        expect(deliveries(), unacked)
        # Advance only the dead process's lease, not its attempts or receipt.
        expect(sender_sql("""
            UPDATE nd_outbox SET lease_until=clock_timestamp()-interval '1 second'
            WHERE message_id=:'id' AND delivery_state='LEASED' AND attempts=1 AND receipt_id IS NULL
            RETURNING message_id::text;
        """, id=members["audit"]["messageId"]), members["audit"]["messageId"])
        expect(observation(), ("audit", 2, *first["audit"]))
        acknowledged = (f"audit|HANDED_OFF|2|{receipt_ids['audit']}\n"
                        f"ledger|HANDED_OFF|1|{receipt_ids['ledger']}")
        wait_for(deliveries, acknowledged)
        expect_group({target: ("HANDED_OFF", receipt) for target, receipt in receipt_ids.items()})
        expect(status_of(initial["invocationId"], "-wait"), status_of(initial["invocationId"]))
        expect(post(sender_port, endpoint, submission, token, {"traceparent": f"00-{OTHER}-{PARENT}-01"}),
               (200, enrollment))
        expect(stored_trace(), lineage)
        expect(request(sender_port, "/outbox/find", '{"key":"fanout-through-http"}', token),
               (200, initial["invocationId"].encode()))
        for target, (port, sql) in peers.items():
            wire, reply = first[target]
            expect(request(port, "/outbox/lookup", wire, token), (200, reply))
            expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
            expect(sql("SELECT count(*) FROM nd_dc03_inbox;"), "1")
            expect(request(sender_port, "/outbox/await-result",
                           json.dumps({"operationId": members[target]["operationId"], "waitMillis": 100}), token),
                   (200, b'{"type":"neton.durable.OutboxResultStatus.ResultNotRequested"}'))
        expect(deliveries(), acknowledged)
        expect(attempts, {"ledger": 1, "audit": 2})
        expect(len(set(spans)), 3)
        sender_sql("UPDATE nd_submission SET details_compacted=true WHERE operation_id=:'id';", id=members["audit"]["operationId"])
        expired = status_of(initial["invocationId"])
        expect(expired["type"].rsplit(".", 1)[-1], "Expired")
        expect(status_of(initial["invocationId"], "-wait"), expired)
        expect(set(expired), {"type"})
        sender_sql("UPDATE nd_submission SET details_compacted=false WHERE operation_id=:'id';", id=members["audit"]["operationId"])
        expect_group({target: ("HANDED_OFF", receipt) for target, receipt in receipt_ids.items()})

        # Advance only the dedicated retention process, preserving the original digest and deadlines.
        advance_retention_clock(sender_sql, 1)
        _, sweeper = start(stack, binary, "outbox", source, token, outbox_fanout=True)

        def compact():
            return request(sweeper, "/outbox/compact", "2", token)

        def snapshot():
            return sender_sql("""SELECT to_jsonb(s),to_jsonb(o) FROM nd_outbox o
                                 JOIN nd_submission s USING(operation_id) ORDER BY target_id;""")

        before = snapshot()
        insert_competing_plan(sender_sql, members["ledger"]["operationId"])
        expect(compact(), (200, b"0"))
        expect(snapshot(), before)
        expect(sender_sql("DELETE FROM nd_result_plan RETURNING operation_id;"), members["ledger"]["operationId"])
        for target in ("ledger", "audit", ""):
            sender_sql("UPDATE nd_outbox SET fanout_invocation_id=NULL WHERE target_id=:'which' OR :'which'='';",
                       which=target)
            damaged = snapshot()
            expect(compact(), (200, b"0"))
            expect(snapshot(), damaged)
            sender_sql("UPDATE nd_outbox SET fanout_invocation_id=:'id' WHERE fanout_invocation_id IS NULL;",
                       id=initial["invocationId"])
            expect(snapshot(), before)
        print("DC-28 retention PASS: detached targets and anchors keep all evidence")
        sender_sql("""
            CREATE SEQUENCE retention_fault;
            CREATE FUNCTION corrupt_retention() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.target_id='ledger' THEN
                    PERFORM nextval('retention_fault');
                    IF TG_WHEN='BEFORE' THEN RETURN NULL; END IF;
                    UPDATE nd_outbox SET receipt_id='substituted' WHERE operation_id=NEW.operation_id;
                END IF;
                RETURN NEW;
            END $$;
        """)
        for timing in ("TRIGGER reject_retention BEFORE UPDATE OF payload ON nd_outbox",
                       "CONSTRAINT TRIGGER reject_retention AFTER UPDATE OF payload ON nd_outbox DEFERRABLE INITIALLY DEFERRED"):
            sender_sql(f"ALTER SEQUENCE retention_fault RESTART; CREATE {timing} FOR EACH ROW EXECUTE FUNCTION corrupt_retention();")
            expect(compact(), (503, b"UNKNOWN"))
            expect(sender_sql("SELECT is_called FROM retention_fault;"), "t")
            expect(snapshot(), before)
            sender_sql("DROP TRIGGER reject_retention ON nd_outbox;")
        with _hold_fixture_lock(sender_sql, "SELECT pg_backend_pid() FROM nd_outbox WHERE target_id='ledger' FOR UPDATE;",
                                "active ledger delivery"):
            expect(compact(), (200, b"1"))
            expect(sender_sql("""SELECT target_id,details_compacted,payload FROM nd_outbox
                                 JOIN nd_submission USING(operation_id) ORDER BY target_id;"""), "audit|t|\nledger|f|7")
        partial = snapshot()
        sender_sql("""
            ALTER SEQUENCE retention_fault RESTART;
            CREATE FUNCTION corrupt_redacted_peer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET receipt_id='substituted' WHERE target_id='audit';
                IF FOUND THEN PERFORM nextval('retention_fault'); END IF;
                RETURN NEW;
            END $$;
            CREATE CONSTRAINT TRIGGER corrupt_peer AFTER UPDATE OF payload ON nd_outbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION corrupt_redacted_peer();
        """)
        expect(compact(), (503, b"UNKNOWN"))
        expect(sender_sql("SELECT is_called FROM retention_fault;"), "t")
        expect(snapshot(), partial)
        sender_sql("DROP TRIGGER corrupt_peer ON nd_outbox;")
        expect(compact(), (200, b"1"))
        expect(compact(), (200, b"0"))
        expect(sender_sql("""SELECT count(*) FROM nd_outbox JOIN nd_submission USING(operation_id)
                             WHERE details_compacted AND payload='';"""), "2")
        expect(deliveries(), acknowledged)
        expect(stored_trace(), lineage)
        expect(request(sweeper, "/outbox/find", '{"key":"fanout-through-http"}', token), (200, b"EXPIRED"))
        expect(attempts, {"ledger": 1, "audit": 2})
        print("DC-28 fan-out retention PASS: drift and suppressed writes roll back; busy peer skipped; receipts retained")
        expect(status_of(initial["invocationId"]), expired)
        expect(status_of(initial["invocationId"], "-wait"), expired)
        sender_sql("UPDATE nd_outbox_writer SET writable=false;")
        expect(status_of(initial["invocationId"])["type"].rsplit(".", 1)[-1], "Unknown")
        print("DC-30 HTTP PASS: distinct targets committed once; killed sender retried only the missing receipt")
        print("N12-05 fan-out trace PASS: both targets keep original lineage; restart creates a fresh retry span")
        print("DC-35 fan-out status PASS: both targets observed together; scope, authority and expiration fail closed")


def verify_prepared_cutover(binary):
    with ExitStack() as stack:
        token = secrets.token_hex(32)
        source, src = stack.enter_context(database("outbox_migration"))
        target, tgt = stack.enter_context(database("outbox_migration"))
        binding = ("fanout-prepared-target", 2)
        tgt("UPDATE nd_outbox_writer SET resource_id=:'id',generation=2,writable=false;", id=binding[0])
        for sql in (src, tgt):
            sql("CREATE TABLE fixture_fanout_effect(invocation_id uuid PRIMARY KEY);")
        tgt((ROOT / "neton-durable/sql/postgresql/V034__sender_query_command_intent.sql").read_text())
        _, origin = start(stack, binary, "outbox", source, token, outbox_drain=True, outbox_fanout=True)
        deadline = int(src("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+600;"))
        request_data = dict(key="prepared-fanout", deadline=deadline, payload="7", prepared=True)
        wire = json.dumps(request_data)
        initial_path = "/outbox/submit-fanout"
        src("""
            CREATE SEQUENCE fixture_fanout_drift;
            CREATE FUNCTION fixture_change_member() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF TG_TABLE_NAME='nd_outbox' THEN
                    UPDATE nd_outbox SET replay_limit=1 WHERE operation_id=NEW.operation_id;
                ELSE
                    UPDATE nd_outbox SET delivery_trace_id=repeat('c',32),delivery_parent_span_id=repeat('d',16)
                    WHERE fanout_invocation_id=NEW.invocation_id AND target_id='ledger';
                END IF;
                IF FOUND THEN PERFORM nextval('fixture_fanout_drift'); END IF;
                RETURN NEW;
            END $$;
        """)
        for attempt, table in enumerate(("nd_outbox", "fixture_fanout_effect"), 1):
            condition = "WHEN (NEW.target_id='ledger')" if table == "nd_outbox" else ""
            src(f"""CREATE TRIGGER fixture_drift AFTER INSERT ON {table}
                   FOR EACH ROW {condition} EXECUTE FUNCTION fixture_change_member();""")
            expect(request(origin, initial_path, wire, token), (503, b"ADMISSION_REJECTED"))
            expect(src("SELECT last_value,is_called FROM fixture_fanout_drift;"), f"{attempt}|t")
            for relation in ("fixture_fanout_effect", "nd_submission", "nd_outbox"):
                expect(src(f"SELECT count(*) FROM {relation};"), "0")
            src(f"DROP TRIGGER fixture_drift ON {table};")
        src("DROP FUNCTION fixture_change_member(); DROP SEQUENCE fixture_fanout_drift;")
        expect(request(origin, initial_path, json.dumps(dict(request_data, lateMutation=True)), token),
               (503, b"ADMISSION_REJECTED"))
        for table in ("fixture_fanout_effect", "nd_submission", "nd_outbox"):
            expect(src(f"SELECT count(*) FROM {table};"), "0")
        expect(request(origin, initial_path, json.dumps(dict(request_data, rollBack=True)), token),
               (409, b"ROLLED_BACK"))
        for table in ("fixture_fanout_effect", "nd_submission", "nd_outbox"):
            expect(src(f"SELECT count(*) FROM {table};"), "0")
        status, first = request(origin, initial_path, wire, token)
        expect(status, 200)
        first = json.loads(first)
        expect(src("SELECT invocation_id FROM fixture_fanout_effect;"), first["invocationId"])

        def check_detached_group(sql, port, submit_path, read, *, routed=False):
            invocation = first["invocationId"]
            members = sorted(member["operationId"] for member in first["members"])
            original = read(False)
            expect(original["type"].rsplit(".", 1)[-1], "Found")
            expect(original["invocationId"], invocation)
            expect(sorted(member["operationId"] for member in original["members"]), members)
            effects = sql("SELECT invocation_id FROM fixture_fanout_effect;")
            key = json.dumps(dict(key=request_data["key"]))
            find = "/outbox/authority-find" if routed else "/outbox/find"
            detached = sql("""UPDATE nd_outbox SET fanout_invocation_id=NULL
                              WHERE fanout_invocation_id=:'id' RETURNING operation_id;""", id=invocation)
            try:
                expect(sorted(detached.splitlines()), members)
                for wait in (False, True):
                    observation = read(wait)
                    expect(observation["type"].rsplit(".", 1)[-1], "Unknown")
                    expect(set(observation), {"type"})
                if routed:
                    revoked = read_group(port, "revoke")
                    expect(revoked["type"].rsplit(".", 1)[-1], "Forbidden")
                    expect(set(revoked), {"type"})
                expect(request(port, find, key, token), (503 if routed else 200, b"UNKNOWN"))
                expect(request(port, submit_path, wire, token),
                       (503, b"COMMIT_UNKNOWN" if routed else b"ADMISSION_REJECTED"))
                expect(sql("SELECT count(*),count(fanout_invocation_id) FROM nd_outbox;"), "2|0")
                expect(sql("SELECT invocation_id FROM fixture_fanout_effect;"), effects)
            finally:
                sql("""UPDATE nd_outbox SET fanout_invocation_id=:'id'
                       WHERE operation_id=ANY(string_to_array(:'members', ',')::uuid[]);""",
                    id=invocation, members=",".join(members))
            expect(read(False), original)
            expect(request(port, find, key, token), (200, invocation.encode()))
            code, reply = request(port, submit_path, wire, token)
            expect(code, 200)
            expect(json.loads(reply), first)
            expect(sql("SELECT invocation_id FROM fixture_fanout_effect;"), effects)

        def local_group(wait):
            path = "/outbox/status-fanout-wait" if wait else "/outbox/status-fanout"
            code, body = request(origin, path, first["invocationId"], token)
            expect(code, 200)
            return json.loads(body)

        check_detached_group(src, origin, initial_path, local_group)
        # On replay the effect is skipped, but SQL after the inner JOIN must still roll back.
        expect(request(origin, initial_path, json.dumps(dict(request_data, lateMutation=True)), token),
               (503, b"ADMISSION_REJECTED"))
        expect(src("SELECT count(*),sum(replay_limit) FROM nd_outbox;"), "2|0")
        expect(src("SELECT count(*) FROM fixture_fanout_effect;"), "1")
        code, replay = request(origin, initial_path, wire, token)
        expect(code, 200)
        expect(json.loads(replay), first)
        expect(request(origin, initial_path, json.dumps(dict(request_data, prepared=False)), token), (409, b"CONFLICT"))
        expect(request(origin, "/outbox/drain", "1000", token)[0], 200)
        expect(request(origin, "/outbox/freeze", "", token), (200, b"true"))
        snapshot = request(origin, "/outbox/manifest", "", token)
        expect(snapshot[0], 200)
        src("UPDATE nd_outbox SET fanout_invocation_id=NULL;")
        expect(request(origin, "/outbox/manifest", "", token), (409, b"CONFLICT"))
        src("UPDATE nd_outbox SET fanout_invocation_id=:'id';", id=first["invocationId"])
        expect(request(origin, "/outbox/manifest", "", token), snapshot)
        for change, repair in (
            ("delivery_trace_id=repeat('a',32),delivery_parent_span_id=repeat('b',16)",
             "delivery_trace_id=NULL,delivery_parent_span_id=NULL"),
            ("payload='8'", "payload='7'"),
            ("schema_version=2", "schema_version=1"),
        ):
            src(f"UPDATE nd_outbox SET {change} WHERE target_id='ledger';")
            expect(request(origin, "/outbox/manifest", "", token), (409, b"CONFLICT"))
            src(f"UPDATE nd_outbox SET {repair} WHERE target_id='ledger';")
            expect(request(origin, "/outbox/manifest", "", token), snapshot)
        member_key = src("""SELECT submission_key FROM nd_submission JOIN nd_outbox USING(operation_id)
                            WHERE target_id='ledger';""")
        src("UPDATE nd_submission SET submission_key='other' WHERE submission_key=:'key';", key=member_key)
        expect(request(origin, "/outbox/manifest", "", token), (409, b"CONFLICT"))
        src("UPDATE nd_submission SET submission_key=:'key' WHERE submission_key='other';", key=member_key)
        expect(request(origin, "/outbox/manifest", "", token), snapshot)
        routed_path = "/outbox/authority-fanout"
        status_path = routed_path + "-status/" + first["invocationId"]
        missing_key = json.dumps(dict(key="absent-fanout"))

        def read_group(port, mode=""):
            code, body = request(port, status_path, mode, token)
            expect(code, 200)
            return json.loads(body)

        def standby(port):
            expect(read_group(port)["type"].rsplit(".", 1)[-1], "Unknown")
            expect(request(port, "/outbox/authority-find", missing_key, token), (503, b"UNKNOWN"))
            expect(request(port, routed_path, wire, token), (503, b"UNKNOWN"))
            expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "0")

        config = cutover_single_plan(stack, binary, source, target, src, tgt, origin, token, binding,
                                     page_size=2, check_standby=standby)
        proc, port = start(stack, binary, "migration", target, token, cutover=config)
        expect(request(port, "/outbox/authority-find", missing_key, token), (404, b"NOT_FOUND"))
        status, replay = request(port, routed_path, wire, token)
        expect(status, 200)
        expect(json.loads(replay), first)
        migrated = read_group(port)
        check_detached_group(tgt, port, routed_path, lambda wait: read_group(port, "wait" if wait else ""), routed=True)
        expect(read_group(port), migrated)
        expect(read_across_activation_change(tgt, lambda: read_group(port))["type"].rsplit(".", 1)[-1], "Unknown")
        expect(read_group(port), migrated)
        expect(migrated["invocationId"], first["invocationId"])
        tgt("UPDATE nd_outbox SET payload='drift' WHERE target_id='ledger';")
        expect(read_group(port)["type"].rsplit(".", 1)[-1], "Unknown")
        lookup = json.dumps(dict(key=request_data["key"]))
        for attempt in (1, 2, 3):
            for key in (request_data["key"], "absent-fanout"):
                expect(request(port, "/outbox/authority-find", json.dumps(dict(key=key, revokeAt=attempt)), token),
                       (403, b"FORBIDDEN"))
        expect(request(port, "/outbox/authority-find", lookup, token), (503, b"UNKNOWN"))
        tgt("UPDATE nd_outbox SET payload='7' WHERE target_id='ledger';")
        expect(read_group(port), migrated)
        expect(request(port, "/outbox/authority-find", lookup, token), (200, first["invocationId"].encode()))
        expect(request(port, "/outbox/authority-find", json.dumps(dict(key=request_data["key"], revokeAt=3)), token),
               (403, b"FORBIDDEN"))
        # A detached anchor still has a valid submission and envelope. Its sibling proves
        # this was not a single-target submission, so neither lookup may claim success.
        anchor = first["invocationId"]
        expect(tgt("""WITH detached AS (
                        UPDATE nd_outbox SET fanout_invocation_id=NULL WHERE operation_id=:'id'
                        AND fanout_invocation_id=operation_id RETURNING operation_id
                      ) SELECT operation_id FROM detached;""", id=anchor), anchor)
        expect(request(port, "/outbox/authority-find", lookup, token), (503, b"UNKNOWN"))
        expect(read_group(port)["type"].rsplit(".", 1)[-1], "Unknown")
        for member in first["members"]:
            path = "/outbox/authority-status/" + member["operationId"]
            expect(request(port, path, "", token)[0], 503)
        tgt("UPDATE nd_outbox SET fanout_invocation_id=operation_id WHERE operation_id=:'id';", id=anchor)
        expect(request(port, "/outbox/authority-find", lookup, token), (200, anchor.encode()))
        expect(read_group(port), migrated)
        expect(sorted(m["operationId"] for m in migrated["members"]),
               sorted(m["operationId"] for m in first["members"]))
        revoked = read_group(port, "revoke")
        expect(revoked["type"].rsplit(".", 1)[-1], "Forbidden")
        expect(set(revoked), {"type"})
        expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "0")
        next_input = dict(request_data, key="new-fanout")
        expect(request(port, routed_path, json.dumps(dict(next_input, rollBack=True)), token), (409, b"ROLLED_BACK"))
        expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "0")
        expect(tgt("SELECT count(*) FROM nd_outbox;"), "2")
        with unread_post(port, routed_path, json.dumps(next_input), token):
            invocation = wait_until(lambda: tgt("SELECT invocation_id FROM fixture_fanout_effect;"), bool,
                                    "fan-out and local effect committed before reply")
        stop(proc)
        _, port = start(stack, binary, "migration", target, token, cutover=config)
        expect(request(port, "/outbox/authority-find", json.dumps(dict(key="new-fanout")), token),
               (200, invocation.encode()))
        status, result = request(port, routed_path, json.dumps(next_input), token)
        expect(status, 200)
        expect(json.loads(result)["invocationId"], invocation)
        expect(len(json.loads(result)["members"]), 2)
        expect(tgt("SELECT count(*) FROM nd_outbox WHERE fanout_invocation_id=:'id';", id=invocation), "2")
        expect(tgt("SELECT invocation_id FROM fixture_fanout_effect;"), invocation)
        expect(src("SELECT count(*) FROM nd_outbox;"), "2")
        expect(src("SELECT count(*) FROM fixture_fanout_effect;"), "1")
        identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                        messageId="composed-query", invocationId="composed-query",
                        requestDigest=hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "7"]').hexdigest())
        query = dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=deadline,
                     payload="7", kind="COMMAND", replyMode="QUERY")
        mixed = dict(key="composed-fanout", payload="7", deadline=deadline, query=query)
        # The final EVENT conflicts after the fan-out effect and QUERY intent both ran.
        expect(request(port, routed_path, json.dumps(dict(mixed, eventKey="prepared-fanout")), token),
               (409, b"CONFLICT"))
        expect(tgt("SELECT count(*) FROM nd_outbox;"), "4")
        expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "1")
        expect(tgt("SELECT count(*) FROM nd_result_target;"), "0")
        for key in ("composed-fanout", "composed-fanout-query"):
            expect(request(port, "/outbox/authority-find", json.dumps(dict(key=key)), token), (404, b"NOT_FOUND"))
        composed = json.dumps(dict(mixed, eventKey="composed-event"))
        # The caller catches a nested JOIN failure after all three enqueues. Nothing can commit.
        expect(request(port, routed_path, json.dumps(dict(json.loads(composed), failJoin=True)), token),
               (409, b"ROLLED_BACK"))
        expect(tgt("SELECT count(*) FROM nd_outbox;"), "4")
        expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "1")
        expect(tgt("SELECT count(*) FROM nd_result_target;"), "0")
        expect(request(port, routed_path, json.dumps(dict(json.loads(composed), wrongScopeAfterWrite=True)), token),
               (409, b"ROLLBACK_ONLY"))
        expect(tgt("SELECT count(*) FROM nd_outbox;"), "4")
        expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "1")
        expect(tgt("SELECT count(*) FROM nd_result_target;"), "0")
        # Inject loss of the local activation at commit, after resolving the source.
        activation = tgt("SELECT receipt_id FROM nd_migration_activation;")
        tgt("""
            CREATE SEQUENCE fixture_activation_loss;
            CREATE FUNCTION lose_activation() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_migration_activation SET receipt_id=gen_random_uuid();
                IF FOUND THEN PERFORM nextval('fixture_activation_loss'); END IF;
                RETURN NULL;
            END $$;
            ALTER TABLE nd_migration_activation DISABLE TRIGGER nd_migration_keep_activation;
            CREATE CONSTRAINT TRIGGER lose_activation AFTER INSERT ON fixture_fanout_effect
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION lose_activation();
        """)
        try:
            expect(request(port, routed_path, composed, token), (503, b"UNKNOWN"))
            expect(tgt("SELECT is_called FROM fixture_activation_loss;"), "t")
            expect(tgt("SELECT receipt_id FROM nd_migration_activation;"), activation)
            expect(tgt("SELECT count(*) FROM nd_outbox;"), "4")
            expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "1")
            expect(tgt("SELECT count(*) FROM nd_result_target;"), "0")
        finally:
            tgt("DROP TRIGGER lose_activation ON fixture_fanout_effect; "
                "ALTER TABLE nd_migration_activation ENABLE TRIGGER nd_migration_keep_activation;")
        for key in ("composed-fanout", "composed-fanout-query", "composed-event"):
            expect(request(port, "/outbox/authority-find", json.dumps(dict(key=key)), token), (404, b"NOT_FOUND"))
        status, accepted = request(port, routed_path, composed, token)
        expect(status, 200)
        expect(request(port, routed_path, composed, token), (200, accepted))
        expect(tgt("SELECT count(*) FROM nd_result_target WHERE query_wire IS NOT NULL;"), "1")
        expect(tgt("SELECT count(*) FROM fixture_fanout_effect;"), "2")
        expect(tgt("SELECT count(*) FROM nd_outbox;"), "7")
        expect(src("SELECT count(*) FROM nd_result_target;"), "0")
        expect(src("SELECT count(*) FROM nd_outbox;"), "2")
        print("DC-29/DC-54 composed Outbox PASS: fan-out, QUERY and EVENT share one target transaction")
        tgt("UPDATE nd_outbox_writer SET writable=false;")
        expect(request(port, "/outbox/authority-find", lookup, token), (503, b"UNKNOWN"))
        expect(request(port, "/outbox/authority-find", missing_key, token), (503, b"UNKNOWN"))
        expect(request(port, routed_path, json.dumps(next_input), token), (503, b"UNKNOWN"))
        expect(tgt("SELECT count(*) FROM nd_outbox;"), "7")
        print("DC-29/DC-54 fan-out transaction PASS: atomic local effect, original migrated members and lost reply recovery")


def run_native(binary):
    with ExitStack() as stack:
        fixtures = (("DELIVERY", "outbox"), ("DELIVERY_RECEIVER", "receiver"),
                    ("COPY_SOURCE", "outbox_migration"), ("COPY_TARGET", "outbox_migration"))
        env = dict(os.environ, NETON_DC30_REQUIRED="true")
        for key, role in fixtures:
            env[f"NETON_DC30_{key}_URI"] = stack.enter_context(database(role))[0]
        result = subprocess.run([str(binary), "--ktest_filter=*.Dc30OutboxDeliveryContractTest.*", "--ktest_logger=GTEST"],
                                env=env, text=True, stdout=subprocess.PIPE)
        print(result.stdout, end="")
        result.check_returncode()
        expect("[  PASSED  ] 2 tests." in result.stdout.splitlines(), True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--native-tests", type=Path)
    args = parser.parse_args()
    verify_storage_profile(args.binary.resolve(strict=True))
    verify_wal_durability(args.binary.resolve(strict=True))
    verify_group_integrity(args.binary.resolve(strict=True))
    verify_result_plan_overlap(args.binary.resolve(strict=True))
    verify_member_recovery(args.binary.resolve(strict=True))
    verify_missing_member(args.binary.resolve(strict=True))
    run(args.binary.resolve(strict=True))
    run(args.binary.resolve(strict=True), late_evidence=True)
    for manual_first in (True, False):
        run(args.binary.resolve(strict=True), manual_first=manual_first)
    verify_prepared_cutover(args.binary.resolve(strict=True))
    if args.native_tests is not None:
        run_native(args.native_tests.resolve(strict=True))

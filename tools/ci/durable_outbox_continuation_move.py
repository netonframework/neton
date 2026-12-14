"""Move spent and unspent Outbox continuations on an original PostgreSQL cutover."""

import argparse
import hashlib
import json
import os
import secrets
import subprocess
import uuid
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch
from urllib.parse import urlsplit

from durable_dc03 import ROOT, _hold_fixture_lock, database, expect, request, start
from durable_outbox_trace import TRACE, OTHER, PARENT
from durable_outbox_copy import wait_for
from saga_forward_cutover import kill, unread_post


def restore_snapshot(stack, source_uri, resource, generation, parent):
    restore_uri, restore = stack.enter_context(database("outbox_migration"))
    restore("UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',writable=false;",
            resource=resource, epoch=generation - 1)
    work = Path(stack.enter_context(TemporaryDirectory()))
    archive, statements = work / "with-reservations.dump", work / "archive.sql"
    subprocess.run(["pg_dump", "--format=custom", "--file", archive, source_uri], check=True)
    subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                    "--file", statements, archive], check=True)
    hooks = ROOT / "neton-durable/sql/postgresql/backup"
    cleanup = hooks / "quarantine_restored_outbox.sql"
    command = ["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", restore_uri,
               "-v", f"restored_database={restore('SELECT current_database();')}", "-v", f"restored_resource={resource}",
               "-v", f"restored_generation={generation}", "-f", hooks / "prepare_outbox_restore.sql", "-f", statements]
    # A structurally incomplete archive must leave the original standby untouched.
    incomplete = subprocess.run(command + ["-c", "DROP TABLE public.nd_outbox_continuation", "-f", cleanup],
                                capture_output=True, text=True)
    assert incomplete.returncode and "Incomplete restored Outbox continuation schema" in incomplete.stderr, incomplete.stderr
    mismatched = subprocess.run(command + ["-c", """
        ALTER TABLE public.nd_outbox_continuation_profile DISABLE TRIGGER nd_keep_outbox_continuation_profile;
        UPDATE public.nd_outbox_continuation_profile SET generation=generation+1;
        ALTER TABLE public.nd_outbox_continuation_profile ENABLE TRIGGER nd_keep_outbox_continuation_profile;
    """, "-f", cleanup], capture_output=True, text=True)
    assert mismatched.returncode and "profile does not match archived writer" in mismatched.stderr, mismatched.stderr
    drift = subprocess.run(command + ["-c", """
        UPDATE public.nd_outbox o SET delivery_trace_id=NULL,delivery_parent_span_id=NULL
        FROM public.nd_outbox_continuation c WHERE o.operation_id=c.child_operation_id;
    """, "-f", cleanup], capture_output=True, text=True)
    assert drift.returncode and "identity mismatch" in drift.stderr, drift.stderr
    expect(restore("SELECT generation,writable FROM nd_outbox_writer;"), f"{generation - 1}|f")
    expect(restore("SELECT count(*) FROM nd_submission;"), "0")
    for table, change, reason in (
        ("nd_outbox_continuation_profile", "UPDATE nd_outbox_continuation_profile SET physical_limit=4",
         "capacity exceeded"),
        ("nd_outbox_continuation_profile", "UPDATE nd_outbox_continuation_profile SET physical_limit=6",
         "imported profile mismatch"),
        ("nd_outbox_continuation", "UPDATE nd_outbox_continuation SET child_key='wrong' WHERE namespace='alpha'",
         "identity mismatch"),
        ("nd_outbox_continuation", "DELETE FROM nd_outbox_continuation WHERE namespace='beta'",
         "missing imported reservation"),
    ):
        guard = "nd_keep_" + table.removeprefix("nd_")
        damaged = subprocess.run(command + ["-c", f"""
            SET LOCAL search_path = pg_catalog, public;
            ALTER TABLE public.{table} DISABLE TRIGGER {guard};
            {change};
            ALTER TABLE public.{table} ENABLE TRIGGER {guard};
        """, "-f", cleanup], capture_output=True, text=True)
        assert damaged.returncode and reason in damaged.stderr, (reason, damaged.stderr)
        expect(restore("SELECT generation,writable FROM nd_outbox_writer;"), f"{generation - 1}|f")
        expect(restore("SELECT count(*) FROM nd_submission;"), "0")
    for mutation, reason in (
        ("ALTER TABLE public.nd_migration_mapping RENAME TO missing_mapping", "Incomplete restored migration schema"),
        ("UPDATE public.nd_migration_batch SET cursor_before=-1 WHERE manifest_version=1", "Inconsistent restored migration checkpoint"),
        ("UPDATE public.nd_migration_batch SET manifest_version=manifest_version+1", "Inconsistent restored migration checkpoint"),
        ("UPDATE public.nd_migration_control SET cursor_pos=cursor_pos+1", "Inconsistent restored migration checkpoint"),
        ("UPDATE public.nd_migration_control SET verified_digest=repeat('0',64) WHERE phase='ACTIVATED'",
         "Inconsistent restored migration cutover"),
    ):
        damaged = subprocess.run(command + ["-c", "SET LOCAL search_path = pg_catalog, public; " + mutation,
                                            "-f", cleanup], capture_output=True, text=True)
        assert damaged.returncode and reason in damaged.stderr, (mutation, damaged.stderr)
        expect(restore("SELECT generation,writable FROM nd_outbox_writer;"), f"{generation - 1}|f")
        expect(restore("SELECT count(*) FROM nd_submission;"), "0")
    subprocess.run(command + ["-f", cleanup], check=True)
    expect(restore("""
        SELECT w.generation,w.writable,p.generation,p.physical_limit,p.continuation_reserve
        FROM nd_outbox_writer w JOIN nd_outbox_continuation_profile p USING (singleton);
    """), f"{generation}|f|{generation}|5|2")
    reservation = restore("""
        SELECT child_operation_id FROM nd_outbox_continuation WHERE parent_operation_id=:'parent';
    """, parent=parent)
    expect(restore("SELECT count(*) FROM nd_submission WHERE operation_id=:'child';", child=reservation), "0")
    expect(restore("SELECT count(*) FROM nd_outbox_continuation_move;"), "1")
    expect(restore("SELECT count(*) FROM nd_outbox_continuation_import;"), "3")
    # A second archive advances the sealed generation, not the original transfer offer.
    second_uri, second = stack.enter_context(database("outbox_migration"))
    second("UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',writable=false;",
           resource=resource, epoch=generation)
    subprocess.run(["pg_dump", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                    "--file", statements, restore_uri], check=True)
    subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "--single-transaction", "-d", second_uri,
                    "-v", f"restored_database={second('SELECT current_database();')}", "-v", f"restored_resource={resource}",
                    "-v", f"restored_generation={generation + 1}", "-f", hooks / "prepare_outbox_restore.sql",
                    "-f", statements, "-f", cleanup], check=True)
    expect(second("SELECT generation,writable FROM nd_outbox_writer;"), f"{generation + 1}|f")
    for table in ("nd_outbox_continuation", "nd_outbox_continuation_import", "nd_outbox_continuation_move",
                  "nd_migration_batch_payload", "nd_migration_mapping"):
        rows = f"SELECT to_jsonb(t) FROM {table} t ORDER BY 1;"
        expect(second(rows), restore(rows))
    print("DC-18/DC-21 archive PASS: capacity, imported profile and exact claims checked; sealed copy restored again")
    return reservation, [(restore_uri, restore, generation), (second_uri, second, generation + 1)]


def assert_restore_isolated(stack, binary, restore_uri, restore, resource, generation, parent, child, deadline, auth):
    role, password = "dc21_continuation_" + secrets.token_hex(6), secrets.token_hex(20)
    restore('CREATE ROLE :"role" LOGIN PASSWORD :\'password\';', role=role, password=password)
    stack.callback(restore, 'DROP ROLE :"role";', role=role)
    stack.callback(restore, 'DROP OWNED BY :"role";', role=role)
    restore("""
        GRANT USAGE ON SCHEMA public TO :"role";
        GRANT SELECT,INSERT,UPDATE,DELETE,TRUNCATE ON ALL TABLES IN SCHEMA public TO :"role";
    """, role=role)
    address = urlsplit(restore_uri)
    runtime = address._replace(netloc=f"{role}:{password}@{address.hostname}:{address.port}").geturl()
    for table in ("nd_outbox_writer", "nd_outbox_continuation_profile", "nd_outbox_continuation",
                  "nd_outbox_continuation_move", "nd_outbox_continuation_import", "nd_submission",
                  "nd_migration_batch_payload", "nd_migration_mapping"):
        expect(restore("""
            SELECT count(*) FROM pg_trigger
            WHERE tgrelid=to_regclass('public.'||:'table') AND tgname='nd_restored_outbox_quarantine'
              AND tgenabled='A' AND tgtype=62 AND tgqual IS NULL
              AND tgfoid=to_regprocedure('public.nd_reject_restored_outbox_writer_change()');
        """, table=table), "1")
        for statement in (f"DELETE FROM public.{table} WHERE false", f"TRUNCATE public.{table} CASCADE"):
            result = subprocess.run(["psql", "-Xqw", "-v", "ON_ERROR_STOP=1", "-d", runtime, "-c", statement],
                                    capture_output=True, text=True)
            assert result.returncode and ("quarantined" in result.stderr or "facts are immutable" in result.stderr), result.stderr

    status_body = json.dumps(dict(parent=parent, deadline=deadline))
    receiver_uri, empty = stack.enter_context(database("receiver"))
    _, peer = start(stack, binary, "receiver", receiver_uri, auth)
    for epoch in range(int(restore("SELECT target_epoch FROM nd_outbox_continuation_move;")), generation + 1):
        with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_FIXTURE="1"):
            _, app = start(stack, binary, "outbox", runtime, auth, outbox_binding=(resource, epoch))
        expect(request(app, "/continuation/beta/redeem", status_body, auth), (503, b"WRITER_UNAVAILABLE"))
        expect(request(app, "/continuation/beta/find", '{"key":"not-yet-spent:next"}', auth), (200, b"UNAVAILABLE"))
        _, worker = start(stack, binary, "outbox", runtime, auth, peer, outbox_drain=True,
                          outbox_binding=(resource, epoch))
        expect(request(worker, "/outbox/await-poll", "", auth), (200, b"POLLED"))
    expect(restore("SELECT count(*) FROM nd_submission WHERE operation_id=:'child';", child=child), "0")
    expect(restore("SELECT count(*) FROM fixture_continuation_effect;"), "1")
    expect(restore("SELECT delivery_state,attempts FROM nd_outbox WHERE namespace='dc03';"), "READY|0")
    expect(empty("SELECT applies FROM ledger;"), "0")
    print("DC-21 Outbox continuation restore PASS: original reservation retained; restored generations cannot redeem or dispatch")


def trace_redemption(stack, binary, uri, target, binding, auth, child, original):
    receiver_uri, receiver = stack.enter_context(database("receiver"))
    receiver("""
        CREATE TABLE trace_fixture_attempt(seq bigserial PRIMARY KEY, message_id text NOT NULL,
            trace_id text NOT NULL, parent_span_id text NOT NULL, receipt_id text NOT NULL);
    """)
    target("""
        CREATE TABLE trace_fixture_sender_attempt(seq bigserial PRIMARY KEY, trace_id text NOT NULL,
            span_id text NOT NULL, parent_span_id text NOT NULL);
        UPDATE nd_outbox SET next_attempt_at=clock_timestamp()-interval '1 day' WHERE operation_id=:'child';
    """, child=child)
    message = target("SELECT message_id FROM nd_outbox WHERE operation_id=:'child';", child=child)
    _, port = start(stack, binary, "receiver", receiver_uri, auth, trace={"FIXTURE": "1"})

    def launch():
        return start(stack, binary, "outbox", uri, auth, outbox_binding=binding, trace={
            "FIXTURE": "1", "DESTINATION": "ledger", "PROPAGATE": "1", "ALLOW_STOP": "1",
            "PEER": f"http://127.0.0.1:{port}/trace-receive"})[0]

    # The receiver writes its trace witness after committing the business receipt but before sending the ACK.
    with _hold_fixture_lock(receiver, "LOCK trace_fixture_attempt IN ACCESS EXCLUSIVE MODE; SELECT pg_backend_pid();",
                            "receiver trace witness") as blocked:
        first = launch()
        blocked(1)
        receipt = receiver("SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'message';", message=message)
        expect(str(uuid.UUID(receipt)), receipt)
        expect(receiver("SELECT balance,applies FROM ledger;"), "7|1")
        kill(first)
    wait_for(lambda: receiver("SELECT count(*) FROM trace_fixture_attempt;"), lambda n: n == "1", "first attempt")
    expect(target("""
        UPDATE nd_outbox SET lease_until=clock_timestamp()
        WHERE operation_id=:'child' AND delivery_state='LEASED' AND attempts=1 AND receipt_id IS NULL
        RETURNING message_id;
    """, child=child), message)
    launch()
    wait_for(lambda: target("SELECT count(*) FROM nd_outbox WHERE delivery_state='HANDED_OFF';"),
             lambda n: n == "5", "all migrated workflow events handed off")
    expect(target("SELECT attempts,receipt_id FROM nd_outbox WHERE operation_id=:'child';", child=child),
           f"2|{receipt}")
    spans = target("""
        SELECT span_id FROM trace_fixture_sender_attempt WHERE trace_id || '|' || parent_span_id=:'original'
        ORDER BY seq LIMIT 2;
    """, original=original).splitlines()
    expect(len(set(spans)), 2)
    expect(receiver("""
        SELECT trace_id,parent_span_id,receipt_id FROM trace_fixture_attempt WHERE message_id=:'message' ORDER BY seq;
    """, message=message).splitlines(), [f"{TRACE}|{span}|{receipt}" for span in spans])
    expect(receiver("SELECT balance,applies FROM ledger;"), "35|5")
    print("N12-05 continuation delivery PASS: parent trace survives cutover, two spans, one receipt and one effect")


def install_continuation_state(sql):
    files = ROOT / "neton-durable/sql/postgresql"
    for file in ("V055__outbox_continuation_admission.sql", "V056__outbox_continuation_transfer.sql"):
        sql((files / file).read_text())
    sql("""
        CREATE TABLE fixture_continuation_workflow(
            namespace text NOT NULL,parent uuid PRIMARY KEY,child_key text NOT NULL,body text NOT NULL,deadline bigint NOT NULL);
        CREATE TABLE fixture_continuation_effect(id uuid PRIMARY KEY);
        CREATE TABLE fixture_bad_install(enabled boolean PRIMARY KEY);
        CREATE VIEW nd_outbox_continuation_state_v1 AS
            SELECT w.parent AS parent_operation_id,
                jsonb_build_object('workflow',to_jsonb(w),'effect',e.id) AS state
            FROM fixture_continuation_workflow w
            LEFT JOIN nd_submission s ON s.namespace=w.namespace AND s.tenant='local'
                AND s.caller_scope='orders' AND s.submission_key=w.child_key
            LEFT JOIN fixture_continuation_effect e ON e.id=s.operation_id;
        CREATE FUNCTION fixture_install_state() RETURNS trigger LANGUAGE plpgsql AS $$
        DECLARE w fixture_continuation_workflow;
        BEGIN
            w := jsonb_populate_record(NULL::fixture_continuation_workflow, NEW.state->'workflow');
            IF EXISTS (SELECT 1 FROM fixture_bad_install) THEN w.body := 'changed'; END IF;
            INSERT INTO fixture_continuation_workflow SELECT w.*;
            IF NEW.state->>'effect' IS NOT NULL THEN
                INSERT INTO fixture_continuation_effect VALUES ((NEW.state->>'effect')::uuid);
            END IF;
            RETURN NEW;
        END $$;
        CREATE TRIGGER fixture_install_state INSTEAD OF INSERT ON nd_outbox_continuation_state_v1
            FOR EACH ROW EXECUTE FUNCTION fixture_install_state();
    """)


def run(binary, with_restore=False, with_saga_group=False, with_frozen_saga_group=False, mixed_inventory=False):
    assert not (with_frozen_saga_group and (with_restore or with_saga_group))
    assert not mixed_inventory or with_frozen_saga_group
    assert not (with_restore and with_saga_group)
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("outbox_migration"))
        target_uri, target = stack.enter_context(database("outbox_migration"))
        with_slots = not (with_restore or with_saga_group or with_frozen_saga_group)
        if with_slots:
            target((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
        slot_usage = """
            SELECT count(*),count(operation_id),count(*) FILTER (WHERE operation_id=:'child')
            FROM nd_submission_slot;
        """
        source_binding, target_binding = ("continuation-origin", 7), ("continuation-target", 8)
        auth, controller = secrets.token_hex(32), "continuation-controller"
        for sql, binding, writable in ((source, source_binding, True), (target, target_binding, False)):
            sql("UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',writable=:'writable';",
                resource=binding[0], epoch=binding[1], writable=str(writable).lower())
            install_continuation_state(sql)
        source("""
            INSERT INTO nd_outbox_continuation_profile
            SELECT singleton,resource_id,generation,5,2 FROM nd_outbox_writer WHERE singleton;
        """)
        deadline = int(source("SELECT extract(epoch FROM clock_timestamp())::bigint+600;"))

        def call(port, path, body=""):
            if isinstance(body, dict):
                body = json.dumps(body)
            return request(port, path, body, auth)

        def ok(port, path, body=""):
            status, wire = call(port, path, body)
            if status != 200:
                raise AssertionError(f"{path} returned {status}: {wire!r}")
            return wire.decode()

        def continuation_port(uri, binding):
            with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_FIXTURE="1"):
                return start(stack, binary, "outbox", uri, auth, outbox_binding=binding, trace={"PROPAGATE": "1"})[1]

        def control(uri, binding, peer=None, group_peers=None):
            config = {"RESOURCE": binding[0]}
            if peer is not None:
                config["PEER"] = f"http://127.0.0.1:{peer}"
            env = {} if group_peers is None else {"DC03_MIGRATION_GROUP_RETIREMENT_PEERS": json.dumps(group_peers)}
            with patch.dict(os.environ, env):
                return start(stack, binary, "migration", uri, auth, cutover=config)

        source_app = continuation_port(source_uri, source_binding)
        target_app = continuation_port(target_uri, target_binding)

        def workflow(port, namespace, operation, **values):
            trace = TRACE if port == source_app and operation == "begin" else OTHER
            return request(port, f"/continuation/{namespace}/{operation}", json.dumps(dict(deadline=deadline, **values)),
                           auth, traceparent=f"00-{trace}-{PARENT}-01")

        def begin(namespace, key):
            status, body = workflow(source_app, namespace, "begin", key=key)
            expect(status, 200)
            return body.decode()

        spent_parent = begin("alpha", "already-spent")
        unspent_parent = begin("beta", "not-yet-spent")
        def lineage(sql, operation):
            return sql("SELECT delivery_trace_id,delivery_parent_span_id FROM nd_outbox WHERE operation_id=:'op';",
                       op=operation)

        original = lineage(source, unspent_parent)
        expect(original.split("|")[0], TRACE)
        assert original.split("|")[1] != PARENT
        if with_restore:
            _, normal_port = start(stack, binary, "outbox", source_uri, auth, outbox_binding=source_binding)
            expect(call(normal_port, "/outbox/submit", dict(key="fills-normal", payload="7", deadline=deadline))[0], 200)
        else:
            expect(workflow(source_app, "alpha", "normal", key="fills-normal")[0], 200)
        status, body = workflow(source_app, "alpha", "redeem", parent=spent_parent)
        expect(status, 200)
        spent_child = body.decode()
        expect(lineage(source, spent_child), lineage(source, spent_parent))
        unspent_child = source("SELECT child_operation_id FROM nd_outbox_continuation WHERE parent_operation_id=:'parent';",
                               parent=unspent_parent)
        expect(workflow(source_app, "beta", "normal", key="must-pause"), (503, b"ADMISSION_REJECTED"))
        expect(workflow(target_app, "beta", "redeem", parent=unspent_parent), (503, b"WRITER_UNAVAILABLE"))

        state = "SELECT parent_operation_id,state FROM nd_outbox_continuation_state_v1 ORDER BY parent_operation_id;"
        expect(target(state), "")

        migration = "frozen-versions" if with_frozen_saga_group else "plan" if with_saga_group else "outbox-continuation-move"
        move = dict(migration=migration,
                    sourceResource=source_binding[0], sourceEpoch=source_binding[1],
                    targetResource=target_binding[0], targetEpoch=target_binding[1], targetIncarnation=str(uuid.uuid4()))
        _, offer_port = start(stack, binary, "outbox", target_uri, auth, outbox_drain=True,
                              outbox_binding=target_binding)
        with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_PEER=f"http://127.0.0.1:{offer_port}"):
            _, source_gate = start(stack, binary, "outbox", source_uri, auth, outbox_drain=True,
                                   outbox_binding=source_binding)
        offer = json.loads(ok(offer_port, "/outbox/continuation-offer", move))
        expect(call(source_gate, "/outbox/drain", "60000"), (503, b"UNKNOWN"))
        drain = dict(move=move, graceMillis=60000)
        expect(call(source_gate, "/outbox/continuation-drain",
                    dict(drain, move=dict(move, targetIncarnation=str(uuid.uuid4())))), (409, b"CONFLICT"))
        expect(source("SELECT writable,drain_deadline IS NULL FROM nd_outbox_writer;"), "t|t")
        started = ok(source_gate, "/outbox/continuation-drain", drain)
        expect(ok(source_gate, "/outbox/continuation-drain", drain), started)
        expect(ok(source_gate, "/outbox/freeze"), "true")

        digest = ok(source_gate, "/outbox/manifest")
        source("UPDATE nd_outbox SET delivery_parent_span_id=:'span' WHERE operation_id=:'id';",
               span=PARENT, id=spent_child)
        expect(call(source_gate, "/outbox/manifest"), (409, b"CONFLICT"))
        source("UPDATE nd_outbox SET delivery_parent_span_id=:'span' WHERE operation_id=:'id';",
               span=lineage(source, spent_parent).split("|")[1], id=spent_child)
        expect(ok(source_gate, "/outbox/manifest"), digest)
        source("UPDATE fixture_continuation_workflow SET body=repeat('x',4097) WHERE namespace='beta';")
        expect(call(source_gate, "/outbox/manifest"), (409, b"CONFLICT"))
        source("UPDATE fixture_continuation_workflow SET body='8' WHERE namespace='beta';")
        assert ok(source_gate, "/outbox/manifest") != digest
        source("UPDATE fixture_continuation_workflow SET body='7' WHERE namespace='beta';")
        source("CREATE TABLE held AS SELECT * FROM fixture_continuation_workflow WHERE namespace='beta';")
        source("DELETE FROM fixture_continuation_workflow WHERE namespace='beta';")
        expect(call(source_gate, "/outbox/manifest"), (409, b"CONFLICT"))
        source("INSERT INTO fixture_continuation_workflow SELECT * FROM held; DROP TABLE held;")
        expect(ok(source_gate, "/outbox/manifest"), digest)
        plan = dict(move, sourceSnapshotDigest=digest, outboxManaged=True)
        plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        expect(offer["move"], move)
        _, reservation = control(target_uri, target_binding)
        _, origin = control(source_uri, source_binding, reservation)

        def cut(port, operation, version):
            return call(port, "/migration/cutover/" + operation,
                        dict(plan=plan, token=controller, version=version, digest=digest))

        expected_after, pages = None, []
        while True:
            status, wire = call(source_gate, "/outbox/export", dict(after=expected_after, limit=1))
            if status == 404:
                break
            expect(status, 200)
            page = json.loads(wire)
            pages.append(page)
            expected_after = page["last"]
        expect(len(pages), 7)
        seen = [json.loads(page["rows"])[0] for page in pages]
        expect(sum("continuation" in record for record in seen), 2)
        expect(sum("profile" in record for record in seen), 1)
        member = dict(plan=plan, manifestVersion=len(pages), manifestDigest=digest)
        pinned_group = None

        def routed(pin, uri=target_uri):
            config = dict(RESOURCE=target_binding[0], PEER=f"http://127.0.0.1:{origin}",
                          AUTHORITY_PLAN=json.dumps(plan), AUTHORITY_VERSION=str(len(pages)), CONTINUATIONS="1")
            if pin is not None:
                config["AUTHORITY_GROUP"] = pin
            return start(stack, binary, "migration", uri, auth, cutover=config)

        def prepare(group=None, payload_member=None, payload_origin=None):
            nonlocal pinned_group
            pinned_group = group
            peers = (None if group is None else {source_binding[0]: f"http://127.0.0.1:{origin}",
                        payload_member["plan"]["sourceResource"]: payload_origin})
            for sql, binding in ((source, source_binding), (target, target_binding)):
                sql("""
                    INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                    VALUES (:'local',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
                    INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                        target_incarnation,target_epoch,source_snapshot_digest,outbox_managed,activation_group)
                    VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                        :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true,NULLIF(:'group',''));
                """, local=binding[0], token=controller, group=group if binding == target_binding and group else "", **plan)
            importer_proc, importer = control(target_uri, target_binding, origin, peers)
            expect(cut(origin, "verify", 0), (200, b"VERIFIED"))

            def refused_retirement():
                expect(cut(origin, "retire-outbox", 0), (409, b"CONFLICT"))
                expect(source("""
                    SELECT phase,(SELECT count(*) FROM nd_migration_retirement)
                    FROM nd_migration_control WHERE resource_id=:'resource' AND migration_id=:'migration';
                """, resource=source_binding[0], migration=migration), "FROZEN|0")

            target("ALTER TABLE nd_outbox_continuation_move RENAME TO unavailable_move;")
            refused_retirement()
            target("ALTER TABLE unavailable_move RENAME TO nd_outbox_continuation_move;")
            refused_retirement()
            for index, page in enumerate(pages):
                importer_proc, importer = import_page(importer_proc, importer, peers, index, page, seen[index])
            refused_retirement()
            expect(cut(importer, "verify", len(pages)), (200, b"VERIFIED"))
            expect(cut(importer, "activate-outbox", len(pages)), (409, b"CONFLICT"))
            target("ALTER VIEW nd_outbox_continuation_state_v1 RENAME TO missing_state;")
            refused_retirement()
            target("ALTER VIEW missing_state RENAME TO nd_outbox_continuation_state_v1;")
            # The empty view and INSERT trigger survive a column rename, but V1 installation cannot.
            target("ALTER VIEW nd_outbox_continuation_state_v1 RENAME COLUMN state TO wrong_state;")
            refused_retirement()
            target("ALTER VIEW nd_outbox_continuation_state_v1 RENAME COLUMN wrong_state TO state;")
            target("DROP TRIGGER fixture_install_state ON nd_outbox_continuation_state_v1;")
            refused_retirement()
            target("""CREATE TRIGGER fixture_install_state INSTEAD OF INSERT ON nd_outbox_continuation_state_v1
                      FOR EACH ROW EXECUTE FUNCTION fixture_install_state();""")
            target("INSERT INTO fixture_continuation_workflow VALUES ('beta',:'parent','stale','7',:'deadline');",
                   parent=unspent_parent, deadline=deadline)
            refused_retirement()
            target("DELETE FROM fixture_continuation_workflow WHERE parent=:'parent';", parent=unspent_parent)
            target("UPDATE nd_outbox SET payload='9' WHERE operation_id=:'parent';", parent=unspent_parent)
            refused_retirement()
            target("UPDATE nd_outbox SET payload='7' WHERE operation_id=:'parent';", parent=unspent_parent)
            with _hold_fixture_lock(target, "SELECT pg_backend_pid() FROM pg_advisory_xact_lock_shared(hashtextextended("
                                    "'neton-durable:continuation-target',0));", "target gate"):
                refused_retirement()
            group_path = "/migration/cutover/activate-grouped-outbox"
            group_request = dict(member=member, members=[member, payload_member], token=controller, expectedGroup=group)
            if group is not None:
                expect(call(importer, group_path, group_request), (409, b"CONFLICT"))
                expect(target("SELECT writable FROM nd_outbox_writer;"), "f")

            def retire():
                expect(cut(origin, "retire-outbox-plan-only", 0), (409, b"CONFLICT"))
                source("UPDATE fixture_continuation_workflow SET body='9' WHERE namespace='beta';")
                refused_retirement()
                source("UPDATE fixture_continuation_workflow SET body='7' WHERE namespace='beta';")
                expect(cut(origin, "retire-outbox", 0)[0], 200)

            lookup = dict(plan=plan, version=len(pages), digest=digest, expectedGroup=group)

            def activation(_):
                return call(importer, "/migration/cutover/grouped-activation", lookup)

            def activate():
                nonlocal importer_proc, importer
                if group is None:
                    path = "/migration/cutover/activate-outbox"
                    input = dict(plan=plan, token=controller, version=len(pages), digest=digest)
                else:
                    path, input = group_path, group_request
                    expect(cut(importer, "activate-outbox", len(pages)), (409, b"CONFLICT"))
                    expect(call(importer, path, dict(input, expectedGroup="0" * 64)), (409, b"CONFLICT"))
                    expect(target("SELECT writable FROM nd_outbox_writer;"), "f")
                target("ALTER VIEW nd_outbox_continuation_state_v1 RENAME TO missing_state;")
                expect(call(importer, path, input), (409, b"CONFLICT"))
                target("ALTER VIEW missing_state RENAME TO nd_outbox_continuation_state_v1;")
                target("INSERT INTO fixture_bad_install VALUES (true);")
                expect(call(importer, path, input), (409, b"CONFLICT"))
                expect(target("""
                    SELECT writable,(SELECT count(*) FROM fixture_continuation_workflow),
                        (SELECT count(*) FROM fixture_continuation_effect),(SELECT count(*) FROM nd_outbox_continuation),
                        (SELECT count(*) FROM nd_outbox_continuation_profile),(SELECT count(*) FROM nd_migration_activation)
                    FROM nd_outbox_writer;
                """), "f|0|0|0|0|0")
                target("DELETE FROM fixture_bad_install;")
                target("""
                    CREATE SEQUENCE changed_after_open;
                    CREATE FUNCTION change_installed_workflow() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE fixture_continuation_workflow SET body='changed after opening';
                        IF NOT FOUND THEN RAISE EXCEPTION 'workflow missing'; END IF;
                        PERFORM nextval('changed_after_open');
                        RETURN NEW;
                    END $$;
                    CREATE TRIGGER change_installed_workflow AFTER UPDATE OF phase ON nd_migration_control
                        FOR EACH ROW WHEN (NEW.phase='ACTIVATED') EXECUTE FUNCTION change_installed_workflow();
                """)
                expect(call(importer, path, input), (409, b"CONFLICT"))
                expect(target("""
                    SELECT is_called,writable,(SELECT count(*) FROM fixture_continuation_workflow),
                        (SELECT count(*) FROM fixture_continuation_effect),(SELECT count(*) FROM nd_outbox_continuation),
                        (SELECT count(*) FROM nd_outbox_continuation_profile),(SELECT count(*) FROM nd_migration_activation)
                    FROM nd_outbox_writer CROSS JOIN changed_after_open;
                """), "t|f|0|0|0|0|0")
                target("""
                    DROP TRIGGER change_installed_workflow ON nd_migration_control;
                    DROP FUNCTION change_installed_workflow();
                    DROP SEQUENCE changed_after_open;
                """)
                print("DC-47 Outbox PASS: post-phase application drift rolls back opening and installed reservations")
                if with_slots:
                    # Leave every imported key charged but remove the physical room for beta's reserved child.
                    expect(target(slot_usage, child=unspent_child), "4096|4|0")
                    target("""
                        CREATE SEQUENCE lost_free_slots;
                        CREATE FUNCTION remove_free_slots() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                            DELETE FROM nd_submission_slot WHERE operation_id IS NULL;
                            IF FOUND THEN PERFORM nextval('lost_free_slots'); END IF;
                            RETURN NULL;
                        END $$;
                        CREATE CONSTRAINT TRIGGER remove_free_slots AFTER UPDATE OF phase ON nd_migration_control
                            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.phase='ACTIVATED')
                            EXECUTE FUNCTION remove_free_slots();
                    """)
                    expect(call(importer, path, input), (409, b"CONFLICT"))
                    expect(target("SELECT last_value,is_called FROM lost_free_slots;"), "1|t")
                    expect(target(slot_usage, child=unspent_child), "4096|4|0")
                    expect(target("""
                        SELECT writable,(SELECT count(*) FROM fixture_continuation_workflow),
                            (SELECT count(*) FROM fixture_continuation_effect),(SELECT count(*) FROM nd_outbox_continuation),
                            (SELECT count(*) FROM nd_outbox_continuation_profile),(SELECT count(*) FROM nd_migration_activation)
                        FROM nd_outbox_writer;
                    """), "f|0|0|0|0|0")
                    target("""
                        DROP TRIGGER remove_free_slots ON nd_migration_control;
                        DROP FUNCTION remove_free_slots();
                        DROP SEQUENCE lost_free_slots;
                    """)
                with unread_post(importer, path, json.dumps(input), auth):
                    receipt_id = wait_for(lambda: target("SELECT receipt_id FROM nd_migration_activation;"),
                                          bool, "Outbox activation committed without its reply")
                    kill(importer_proc)
                importer_proc, importer = control(target_uri, target_binding, origin, peers)
                expect(json.loads(ok(importer, path, input))["receiptId"], receipt_id)
                prior = cut(origin, "retirement", 0)
                expect(prior[0], 200)
                expect(cut(origin, "retire-outbox", 0), prior)
                expect(target(state), source(state))

            return retire, activation, activate

        def import_page(importer_proc, importer, peers, index, page, record):
            batch = dict(plan=plan, token=controller, id=f"page-{index}", expectedVersion=index,
                         cursor=index, nextCursor=index + 1, page=page)
            path = "/migration/cutover/copy-outbox"
            if "profile" in record:
                expect(record["profile"]["offer_id"], offer["offerId"])
                altered_rows = json.dumps([{"profile": dict(record["profile"], offer_id=str(uuid.uuid4()))}])
                page_input = f"neton-outbox-page-v2:{page.get('after') or ''}:{page['last']}:{altered_rows}"
                altered = dict(page, rows=altered_rows, digest=hashlib.sha256(page_input.encode()).hexdigest())
                expect(call(importer, path, dict(batch, page=altered)), (409, b"CONFLICT"))
                expect(target("SELECT cursor_pos FROM nd_migration_control WHERE resource_id=:'resource';",
                              resource=target_binding[0]), str(index))
                expect(target("SELECT count(*) FROM nd_outbox_continuation_profile;"), "0")
            if "continuation" in record:
                oversized = json.dumps([dict(record, state={"body": "x" * 4097})])
                page_input = f"neton-outbox-page-v2:{page.get('after') or ''}:{page['last']}:{oversized}"
                altered = dict(page, rows=oversized, digest=hashlib.sha256(page_input.encode()).hexdigest())
                controls = "SELECT * FROM nd_migration_control ORDER BY resource_id,migration_id;"
                before = target(controls)
                expect(call(importer, path, dict(batch, page=altered)), (409, b"CONFLICT"))
                expect(target(controls), before)
                expect(target("""
                    SELECT cursor_pos,manifest_version FROM nd_migration_control
                    WHERE resource_id=:'resource' AND migration_id=:'migration';
                """, resource=target_binding[0], migration=migration), f"{index}|{index}")
                expect(target("SELECT count(*) FROM nd_outbox_continuation_import WHERE cursor=:'c';",
                              c=page["last"]), "0")
            if index == 0 or "continuation" in record:
                with unread_post(importer, path, json.dumps(batch), auth):
                    wait_for(lambda: target("SELECT cursor_pos FROM nd_migration_control WHERE resource_id=:'resource';",
                                            resource=target_binding[0]),
                             lambda cursor: cursor == str(index + 1), "Outbox page committed without its reply")
                    kill(importer_proc)
                importer_proc, importer = control(target_uri, target_binding, origin, peers)
            receipt = json.loads(ok(importer, path, batch))
            expect(receipt["manifestVersion"], index + 1)
            if "continuation" in record:
                expect(json.loads(ok(importer, path, batch)), receipt)
                expect(json.loads(target("SELECT item FROM nd_outbox_continuation_import WHERE cursor=:'c';",
                                         c=page["last"])), record)
                expect(target(state), "")
            return importer_proc, importer

        if with_frozen_saga_group:
            from durable_frozen_version_copy import run as frozen_versions
            frozen_versions(binary, grouped_outbox=(member, f"http://127.0.0.1:{origin}", auth, prepare),
                            mixed=mixed_inventory)
        elif with_saga_group:
            from durable_external_payload_migration import run_closed_external_activation
            run_closed_external_activation(binary, stale=False, grouped=True, live_saga=True,
                grouped_outbox=(member, f"http://127.0.0.1:{origin}", auth, prepare))
        else:
            retire, _, activate = prepare()
            retire()
            activate()
        expect(target("SELECT resource_id,generation,physical_limit,continuation_reserve FROM nd_outbox_continuation_profile;"),
               f"{target_binding[0]}|{target_binding[1]}|5|2")
        expect(target("SELECT count(*) FROM nd_submission WHERE operation_id=:'id';", id=unspent_child), "0")
        archive = restore_snapshot(stack, target_uri, target_binding[0], target_binding[1] + 1, unspent_parent) if with_restore else None
        expect(workflow(source_app, "beta", "redeem", parent=unspent_parent), (503, b"WRITER_UNAVAILABLE"))
        expect(workflow(target_app, "alpha", "redeem", parent=spent_parent), (200, spent_child.encode()))
        target("""
            CREATE TABLE saved_parent AS SELECT * FROM nd_outbox WHERE operation_id=:'id';
            DELETE FROM nd_outbox WHERE operation_id=:'id';
        """, id=unspent_parent)
        expect(workflow(target_app, "beta", "redeem", parent=unspent_parent), (503, b"WRITER_UNAVAILABLE"))
        expect(target("SELECT count(*) FROM fixture_continuation_effect;"), "1")
        expect(target("SELECT count(*) FROM nd_submission WHERE operation_id=:'id';", id=unspent_child), "0")
        target("INSERT INTO nd_outbox SELECT * FROM saved_parent; DROP TABLE saved_parent;")
        unavailable = (503, b"WRITER_UNAVAILABLE")
        for pin in ([None, "0" * 64] if pinned_group is not None else ["0" * 64]):
            process, route = routed(pin)
            expect(workflow(route, "beta", "redeem", parent=unspent_parent), unavailable)
            expect(workflow(route, "beta", "find", key="not-yet-spent"), (200, b"UNAVAILABLE"))
            kill(process)
        process, route = routed(pinned_group)
        expect(workflow(route, "beta", "begin", key="not-yet-spent"), (200, unspent_parent.encode()))
        expect(workflow(route, "beta", "begin", key="new-parent"), (503, b"ADMISSION_REJECTED"))
        expect(workflow(route, "beta", "escape", parent=unspent_parent), (200, b"EXPIRED"))
        expect(workflow(route, "beta", "caught-escape", parent=unspent_parent), (409, b"EXPIRED_ROLLBACK"))
        expect(target("SELECT count(*) FROM fixture_continuation_effect;"), "1")
        expect(workflow(route, "beta", "find", key="not-yet-spent:next"), (200, b"NOT_FOUND"))
        expect(workflow(route, "beta", "caught", parent=unspent_parent), (409, b"ROLLED_BACK"))
        expect(target("SELECT count(*) FROM fixture_continuation_effect;"), "1")
        expect(workflow(route, "beta", "find", key="not-yet-spent:next"), (200, b"NOT_FOUND"))
        if with_slots:
            expect(target(slot_usage, child=unspent_child), "4096|4|0")
            # A damaged local slot inventory must not let a business callback commit.
            expect(target("DELETE FROM nd_submission_slot WHERE slot=4096 AND operation_id IS NULL RETURNING slot;"),
                   "4096")
            expect(workflow(route, "beta", "redeem", parent=unspent_parent), (503, b"ADMISSION_REJECTED"))
            expect(target(slot_usage, child=unspent_child), "4095|4|0")
            expect(target("SELECT count(*) FROM fixture_continuation_effect;"), "1")
            target("INSERT INTO nd_submission_slot(slot) VALUES (4096);")
        with unread_post(route, "/continuation/beta/redeem", json.dumps(dict(parent=unspent_parent)), auth):
            wait_for(lambda: target("SELECT count(*) FROM fixture_continuation_effect WHERE id=:'id';",
                                    id=unspent_child), lambda count: count == "1", "routed redemption committed")
            kill(process)
        _, route = routed(pinned_group)
        expect(workflow(route, "beta", "find", key="not-yet-spent:next"), (200, unspent_child.encode()))
        expect(workflow(route, "beta", "redeem", parent=unspent_parent), (200, unspent_child.encode()))
        expect(workflow(target_app, "beta", "redeem", parent=unspent_parent), (200, unspent_child.encode()))
        expect(workflow(target_app, "beta", "redeem", parent=unspent_parent), (200, unspent_child.encode()))
        expect(workflow(target_app, "beta", "normal", key="still-capped"), (503, b"ADMISSION_REJECTED"))
        if with_slots:
            expect(target(slot_usage, child=unspent_child), "4096|5|1")
        expect(target("SELECT count(*) FROM fixture_continuation_effect;"), "2")
        expect(source("SELECT count(*) FROM fixture_continuation_effect;"), "1")
        expect(lineage(target, spent_child), lineage(source, spent_parent))
        expect(lineage(target, unspent_parent), original)
        expect(lineage(target, unspent_child), original)
        if not with_restore:
            trace_redemption(stack, binary, target_uri, target, target_binding, auth, unspent_child, original)
        if archive:
            archived_child, copies = archive
            expect(archived_child, unspent_child)
            for restore_uri, restored, archived_generation in copies:
                _, sealed = routed(pinned_group, restore_uri)
                expect(workflow(sealed, "beta", "redeem", parent=unspent_parent), unavailable)
                expect(workflow(sealed, "beta", "find", key="not-yet-spent"), (200, b"UNAVAILABLE"))
                assert_restore_isolated(stack, binary, restore_uri, restored, target_binding[0], archived_generation,
                                        unspent_parent, archived_child, deadline, auth)
        print("DC-18/DC-40/DC-54 routed continuation PASS: pinned group, expired capability, rollback and lost reply")
        print("DC-18/DC-50 Outbox continuation move PASS: spent and unspent identities retain one writer and original replies")
        if with_saga_group:
            print("DC-39/DC-41/DC-51 Saga, external payload and Outbox continuation group PASS: original group opens Saga last; reservation redeemed once")
        if mixed_inventory:
            print("DC-39/DC-41/DC-51 Saga, mixed payload and Outbox continuation group PASS: Saga opens last; reservation redeemed once")
        elif with_frozen_saga_group:
            print("DC-39/DC-41/DC-51 Saga, frozen-version payload and Outbox continuation group PASS: Saga opens last; original reservation redeemed once")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--with-restore", action="store_true")
    mode.add_argument("--with-saga-group", action="store_true")
    mode.add_argument("--with-frozen-saga-group", action="store_true")
    mode.add_argument("--with-mixed-frozen-saga-group", action="store_true")
    args = parser.parse_args()
    run(args.binary.resolve(strict=True), with_restore=args.with_restore, with_saga_group=args.with_saga_group,
        with_frozen_saga_group=args.with_frozen_saga_group or args.with_mixed_frozen_saga_group,
        mixed_inventory=args.with_mixed_frozen_saga_group)

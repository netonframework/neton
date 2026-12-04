"""DC-13 bounded same-database legacy cutover against PostgreSQL and Neton HTTP."""

import argparse
import json
import secrets
import subprocess
import time
import uuid
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import ROOT, database, expect, request, start


INSTALL = ROOT / "neton-durable/sql/postgresql/maintenance/legacy_outbox_cutover.sql"
PLAN = "e1230000-0000-4000-8000-000000000001"
MID = "e1230000-0000-4000-8000-000000000002"
IID = "e1230000-0000-4000-8000-000000000003"
EVIDENCE = "dc13 fixture: ingress disabled, old sender stopped and credential revoked"


def run(binary):
    with ExitStack() as stack:
        source, sql = stack.enter_context(database("outbox"))
        receiver_uri, receiver_sql = stack.enter_context(database("receiver"))
        role = "dc13_legacy_" + uuid.uuid4().hex
        sql('CREATE ROLE :"role" NOLOGIN;', role=role)

        def drop_role():
            sql('DROP OWNED BY :"role"; DROP ROLE :"role";', role=role)

        stack.callback(drop_role)

        def rejects(statement, reason, **values):
            args = ["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose", "-d", source]
            for key, value in values.items():
                args.extend(["-v", f"{key}={value}"])
            result = subprocess.run(args, input=statement, capture_output=True, text=True, timeout=10)
            assert result.returncode and reason in result.stderr, result.stderr

        sql("DELETE FROM nd_outbox_writer;")
        sql(INSTALL.read_text())
        sql("""
            INSERT INTO nd_legacy_outbox.plan(id,resource,epoch,legacy_role,namespace,tenant,listener,
                destination,target,event_type,schema_version,subscription_version)
            VALUES (:'p','outbox-fixture',1,:'role','dc03','local','orders','notifications','ledger','order-created',1,1);
            INSERT INTO nd_outbox_writer(resource_id,generation,writable) VALUES ('outbox-fixture',1,false);
            GRANT USAGE ON SCHEMA nd_legacy_outbox TO :"role";
            GRANT SELECT, INSERT, UPDATE, DELETE ON nd_legacy_outbox.source_event TO :"role";
            SET ROLE :"role";
            INSERT INTO nd_legacy_outbox.source_event(old_id,listener,tenant,state,attempts,event_type,schema_version,
                message_id,invocation_id,submission_key,payload,ready_at,accept_until,execute_until,retention_until,
                dedupe_until,legacy_receipt) VALUES
              ('invoice/49','orders','local','READY',0,'order-created',1,:'mid',:'iid','old-credit-49','7',
                extract(epoch FROM now())::bigint-60,extract(epoch FROM now())::bigint+600,
                extract(epoch FROM now())::bigint+600,extract(epoch FROM now())::bigint+3600,
                extract(epoch FROM now())::bigint+3600,null),
              ('invoice/50','orders','local','UNKNOWN',3,null,null,null,null,'old-unknown','9',null,null,null,null,null,null),
              ('invoice/51','orders',null,'READY',0,'order-created',1,null,null,'unmapped','11',null,null,null,null,null,null),
              ('invoice/52','orders','local','DELIVERED',1,null,null,null,null,'old-terminal','13',null,null,null,null,null,'receipt-v1');
        """, p=PLAN, role=role, mid=MID, iid=IID)

        token = secrets.token_hex(32)
        _, receiver = start(stack, binary, "receiver", receiver_uri, token)
        _, stale = start(stack, binary, "outbox", source, token, receiver, outbox_drain=True,
                         outbox_binding=("outbox-fixture", 1))
        poll = lambda port: request(port, "/outbox/await-poll", "", token)
        expect(poll(stale), (200, b"POLLED"))
        expect(receiver_sql("SELECT applies FROM ledger;"), "0")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "0")
        rejects("UPDATE nd_outbox_writer SET writable=true;", "target is not activated")
        rejects("SELECT nd_legacy_outbox.freeze(:'p',' ');", "drain evidence required", p=PLAN)

        # Independent old worker holds its business transaction open. The control
        # operation refuses to wait; rollback leaves the original writer enabled.
        locker = subprocess.Popen(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1", "-v", f"role={role}", "-d", source],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        try:
            locker.stdin.write('BEGIN; SET ROLE :"role"; UPDATE nd_legacy_outbox.source_event SET state=state; SELECT 1;\n')
            locker.stdin.flush()
            expect(locker.stdout.readline().strip(), "1")
            rejects("SELECT nd_legacy_outbox.freeze(:'p',:'e');", "55P03", p=PLAN, e=EVIDENCE)
        finally:
            locker.communicate("ROLLBACK;\n", timeout=10)
        expect(locker.returncode, 0)
        expect(sql("SELECT phase FROM nd_legacy_outbox.plan;"), "COEXIST")

        rejects("""
            BEGIN;
            INSERT INTO nd_legacy_outbox.source_event(old_id,listener,state,attempts)
            SELECT 'over-limit-' || n,'orders','UNKNOWN',1 FROM generate_series(1,125) n;
            SELECT nd_legacy_outbox.freeze(:'p',:'e');
            SELECT nd_legacy_outbox.copy_batch(:'p');
        """, "legacy batch exceeds 128 rows", p=PLAN, e=EVIDENCE)
        expect(sql("SELECT phase FROM nd_legacy_outbox.plan;"), "COEXIST")
        expect(sql("SELECT count(*) FROM nd_legacy_outbox.entry;"), "0")

        sql("GRANT UPDATE (state) ON nd_legacy_outbox.source_event TO PUBLIC;")
        rejects("SELECT nd_legacy_outbox.freeze(:'p',:'e');", "retains a write path", p=PLAN, e=EVIDENCE)
        sql('SET ROLE :"role"; UPDATE nd_legacy_outbox.source_event SET state=state;', role=role)
        sql("REVOKE UPDATE (state) ON nd_legacy_outbox.source_event FROM PUBLIC;")
        sql("SELECT nd_legacy_outbox.freeze(:'p',:'e');", p=PLAN, e=EVIDENCE)
        rejects('SET ROLE :"role"; UPDATE nd_legacy_outbox.source_event SET state=state;', "42501", role=role)
        rejects("UPDATE nd_legacy_outbox.source_event SET state=state;", "legacy Outbox is not writable")
        rejects("SELECT nd_legacy_outbox.freeze(:'p','other evidence');", "drain evidence changed", p=PLAN)

        digest = sql("SELECT nd_legacy_outbox.copy_batch(:'p');", p=PLAN)
        expect(sql("SELECT nd_legacy_outbox.copy_batch(:'p');", p=PLAN), digest)
        expect(sql("""
            SELECT old_id, snapshot->>'state', snapshot->>'attempts', coalesce(quarantine,'-'),
                coalesce(snapshot->>'legacy_receipt','-')
            FROM nd_legacy_outbox.entry ORDER BY old_id;
        """), "invoice/49|READY|0|-|-\ninvoice/50|UNKNOWN|3|REQUIRES_RECONCILIATION|-\n"
               "invoice/51|READY|0|UNMAPPED_IDENTITY_OR_SCHEMA|-\ninvoice/52|DELIVERED|1|REQUIRES_RECONCILIATION|receipt-v1")
        rejects("SELECT nd_legacy_outbox.verify(:'p','bad');", "manifest mismatch", p=PLAN)
        rejects("""
            UPDATE nd_legacy_outbox.entry SET snapshot=jsonb_set(snapshot,'{payload}','"wrong"') WHERE old_id='invoice/49';
        """, "migration history is immutable")
        sql("SELECT nd_legacy_outbox.verify(:'p',:'d');", p=PLAN, d=digest)

        # Workers bound to the next generation may start early but cannot claim.
        _, candidate = start(stack, binary, "outbox", source, token, receiver, outbox_drain=True,
                             outbox_binding=("outbox-fixture", 2))
        expect(poll(candidate), (200, b"POLLED"))
        sql("BEGIN; SELECT nd_legacy_outbox.activate(:'p',:'d'); ROLLBACK;", p=PLAN, d=digest)
        expect(sql("SELECT phase,activation_receipt IS NULL FROM nd_legacy_outbox.plan;"), "VERIFIED|t")
        expect(sql("SELECT generation,writable FROM nd_outbox_writer;"), "1|f")
        expect(sql("SELECT count(*) FROM nd_outbox;"), "0")
        expect(receiver_sql("SELECT applies FROM ledger;"), "0")

        receipt = sql("SELECT nd_legacy_outbox.activate(:'p',:'d');", p=PLAN, d=digest)
        expect(sql("SELECT nd_legacy_outbox.activate(:'p',:'d');", p=PLAN, d=digest), receipt)
        rejects("SELECT nd_legacy_outbox.activate(:'p','bad');", "verify the legacy Outbox first", p=PLAN)
        expect(sql("SELECT generation,writable FROM nd_outbox_writer;"), "2|t")
        rejects('SET ROLE :"role"; DELETE FROM nd_legacy_outbox.source_event;', "42501", role=role)

        status, raw = request(candidate, "/outbox/await-relay", "", token)
        expect(status, 200)
        delivery_receipt = raw.decode()
        expect(sql("SELECT message_id,operation_id,delivery_state,attempts,receipt_id FROM nd_outbox;"),
               f"{MID}|{IID}|HANDED_OFF|1|{delivery_receipt}")
        expect(receiver_sql("SELECT receipt_id FROM nd_dc03_inbox WHERE message_id=:'mid';", mid=MID), delivery_receipt)
        expect(receiver_sql("SELECT balance,applies FROM ledger;"), "7|1")
        deadline, retention = map(int, sql("""
            SELECT o.accept_until,s.retention_until FROM nd_outbox o JOIN nd_submission s USING (operation_id);
        """).split("|"))
        expect(request(candidate, "/outbox/submit", json.dumps({"key": "old-credit-49", "payload": "7",
                       "deadline": deadline, "retentionDeadline": retention}), token), (200, IID.encode()))
        expect(sql("SELECT count(*) FROM nd_outbox;"), "1")
        expect(sql("SELECT count(*) FROM nd_legacy_outbox.source_event;"), "4")
    print("DC-13 PASS: coexistence, old-role fence, bounded verified copy, rollback/replay, one HTTP effect")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

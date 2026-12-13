"""DC-18/DC-28: full V055 writer, concurrent redemption and retention with permanent identities."""
import argparse
import hashlib
import json
import os
import secrets
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
from threading import Barrier
from unittest.mock import patch

from durable_dc03 import ROOT, advance_retention_clock, database, expect, request, start


def composite_budget(binary, fanout):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox_migration"))
        migrations = ROOT / "neton-durable/sql/postgresql"
        sql((migrations / "V034__sender_query_command_intent.sql").read_text())
        sql((migrations / "V055__outbox_continuation_admission.sql").read_text())
        effect = "fixture_fanout_effect" if fanout else "fixture_query_effect"
        sql("""
            CREATE TABLE fixture_fanout_effect(invocation_id uuid PRIMARY KEY);
            CREATE TABLE fixture_query_effect(operation_id uuid PRIMARY KEY);
            INSERT INTO nd_outbox_continuation_profile
                SELECT singleton,resource_id,generation,:'physical',1 FROM nd_outbox_writer;
            CREATE SEQUENCE nested_submission;
            CREATE FUNCTION insert_peer() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF (SELECT count(*) FROM nd_submission) <
                    (SELECT physical_limit-continuation_reserve-1 FROM nd_outbox_continuation_profile)
                THEN RETURN NEW; END IF;
                INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
                VALUES (NEW.namespace,NEW.tenant,NEW.caller_scope,'nested',NEW.request_digest,NEW.retention_until);
                PERFORM nextval('nested_submission');
                RETURN NEW;
            END $$;
            CREATE TRIGGER zz_insert_peer BEFORE INSERT ON nd_submission FOR EACH ROW
                WHEN (NEW.submission_key<>'nested') EXECUTE FUNCTION insert_peer();
        """, physical=3 if fanout else 2)
        auth = secrets.token_hex(32)
        with patch.dict(os.environ, DC03_QUERY_COMMAND_ENQUEUE="1"):
            _, port = start(stack, binary, "outbox", uri, auth, outbox_fanout=fanout)
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+600;"))
        if fanout:
            path = "/outbox/submit-fanout"
            body = dict(key="prepared-fanout", deadline=deadline, payload="7", prepared=True)
        else:
            path = "/outbox/query-commands"
            digest = hashlib.sha256(b'["neton-command-query-v1", "credit", 1, "7"]').hexdigest()
            identity = dict(protocolVersion=1, namespace="dc03-command", tenant="local", source="orders", target="ledger",
                            messageId="command-a", invocationId="command-intent", requestDigest=digest)
            command = dict(identity=identity, operationType="credit", schemaVersion=1, acceptUntil=deadline,
                           payload="7", kind="COMMAND", replyMode="QUERY")
            body = dict(key="original", commands=[command], retentionUntil=deadline + 600, localEffect=True, prepared=True)

        def submit():
            return request(port, path, json.dumps(body), auth)

        expect(submit(), (503, b"ADMISSION_REJECTED"))
        expect(sql("SELECT last_value,is_called FROM nested_submission;"), "1|t")
        for table in (effect, "nd_submission", "nd_outbox", "nd_result_plan", "nd_result_target"):
            expect(sql(f"SELECT count(*) FROM {table};"), "0")
        sql("DROP TRIGGER zz_insert_peer ON nd_submission;")
        accepted = submit()
        expect(accepted[0], 200)
        expect(submit(), accepted)
        expect(sql(f"SELECT count(*) FROM {effect};"), "1")
        expect(sql("SELECT count(*) FROM nd_submission;"), "2" if fanout else "1")
        print(f"DC-18/DC-54 {path} PASS: nested overbooking rolled back, original key committed once")


def run(binary, slots=False):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox_migration"))
        sql((ROOT / "neton-durable/sql/postgresql/V055__outbox_continuation_admission.sql").read_text())
        if slots:
            sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
        sql("""
            INSERT INTO nd_outbox_continuation_profile
            SELECT singleton,resource_id,generation,4,1 FROM nd_outbox_writer WHERE singleton;
            CREATE TABLE fixture_continuation_workflow(
                namespace text NOT NULL,parent uuid PRIMARY KEY,child_key text NOT NULL,
                body text NOT NULL,deadline bigint NOT NULL
            );
            CREATE TABLE fixture_continuation_effect(id uuid PRIMARY KEY);
        """)
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+600;"))
        auth = secrets.token_hex(32)
        with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_FIXTURE="1"):
            _, first = start(stack, binary, "outbox", uri, auth)
            _, second = start(stack, binary, "outbox", uri, auth)

        def call(port, namespace, op, **fields):
            body = json.dumps(dict(deadline=deadline, **fields))
            return request(port, f"/continuation/{namespace}/{op}", body, auth)

        def accepted(port, namespace, op, **fields):
            status, body = call(port, namespace, op, **fields)
            expect(status, 200)
            return body.decode()

        def counts():
            return sql("""
                SELECT (SELECT count(*) FROM nd_submission),(SELECT count(*) FROM nd_outbox),
                       (SELECT count(*) FROM nd_outbox_continuation),
                       (SELECT count(*) FROM fixture_continuation_workflow),
                       (SELECT count(*) FROM fixture_continuation_effect);
            """)

        paused = (503, b"ADMISSION_REJECTED")
        rolled_back = (409, b"ROLLED_BACK")
        # Collision occurs after the parent append, while both quotas still have room.
        ordinary = accepted(first, "alpha", "normal", key="order:next")
        expect(call(second, "alpha", "begin", key="order"), paused)
        expect(accepted(first, "alpha", "find", key="order"), "NOT_FOUND")
        expect(accepted(second, "alpha", "find", key="order:next"), ordinary)
        expect(counts(), "1|1|0|0|0")

        expect(call(first, "beta", "parent-rollback", key="order"), rolled_back)
        expect(counts(), "1|1|0|0|0")
        # Run after the production BEFORE guard. The nested insert sees the same free
        # reserve as the outer one, while both parents fit the ordinary lane.
        sql("""
            CREATE SEQUENCE nested_reservation;
            CREATE FUNCTION consume_reserve() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO nd_outbox_continuation(parent_operation_id,namespace,tenant,caller_scope,
                                                   child_key,child_digest)
                SELECT operation_id,namespace,tenant,caller_scope,'nested:next',NEW.child_digest
                FROM nd_submission WHERE operation_id=TG_ARGV[0]::uuid;
                IF NOT FOUND THEN RAISE EXCEPTION 'missing nested reservation'; END IF;
                PERFORM nextval('nested_reservation');
                RETURN NEW;
            END $$;
            CREATE TRIGGER zz_consume_reserve BEFORE INSERT ON nd_outbox_continuation
                FOR EACH ROW WHEN (NEW.namespace='beta') EXECUTE FUNCTION consume_reserve(:'parent');
        """, parent=ordinary)
        expect(call(second, "beta", "begin", key="order"), paused)
        expect(sql("SELECT last_value,is_called FROM nested_reservation;"), "1|t")
        expect(counts(), "1|1|0|0|0")
        expect(accepted(first, "beta", "find", key="order"), "NOT_FOUND")
        sql("DROP TRIGGER zz_consume_reserve ON nd_outbox_continuation;")
        parent = accepted(second, "beta", "begin", key="order")
        child = sql("""
            SELECT child_operation_id FROM nd_outbox_continuation
            WHERE parent_operation_id=:'parent' AND namespace='beta' AND child_key='order:next';
        """, parent=parent)
        expect(bool(child), True)
        # The last ordinary slot cannot finance another reservation.
        expect(call(first, "alpha", "begin", key="last"), paused)
        expect(accepted(second, "alpha", "find", key="last"), "NOT_FOUND")
        expect(counts(), "2|2|1|1|0")
        # Ordinary writes must not consume the unspent child's physical slot.
        # Both INSERTs see the last ordinary slot before the outer row is visible.
        sql("""
            CREATE SEQUENCE nested_ordinary;
            CREATE FUNCTION consume_ordinary() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO nd_submission(namespace,tenant,caller_scope,submission_key,request_digest,retention_until)
                VALUES (NEW.namespace,NEW.tenant,NEW.caller_scope,'nested',NEW.request_digest,NEW.retention_until);
                PERFORM nextval('nested_ordinary');
                RETURN NEW;
            END $$;
            CREATE TRIGGER zz_consume_ordinary BEFORE INSERT ON nd_submission
                FOR EACH ROW WHEN (NEW.submission_key='last') EXECUTE FUNCTION consume_ordinary();
        """)
        expect(call(first, "alpha", "normal", key="last"), paused)
        expect(sql("SELECT last_value,is_called FROM nested_ordinary;"), "1|t")
        expect(counts(), "2|2|1|1|0")
        for key in ("last", "nested"):
            expect(accepted(second, "alpha", "find", key=key), "NOT_FOUND")
        sql("DROP TRIGGER zz_consume_ordinary ON nd_submission;")
        last = accepted(first, "alpha", "normal", key="last")
        expect(call(second, "beta", "child-rollback", parent=parent), rolled_back)
        expect(accepted(first, "beta", "find", key="order:next"), "NOT_FOUND")
        expect(call(first, "alpha", "normal", key="overflow"), paused)
        expect(counts(), "3|3|1|1|0")

        def compact():
            return request(maintenance, "/outbox/compact", "1", auth)

        def charges():
            if not slots:
                return ""
            return sql("SELECT slot,operation_id FROM nd_submission_slot WHERE operation_id IS NOT NULL ORDER BY slot;")

        # Only the maintenance process observes expiry, never the two business writers.
        advance_retention_clock(sql, 1)
        def set_cutoff(epoch):
            sql(f"""
                CREATE OR REPLACE FUNCTION retention_time.clock_timestamp() RETURNS timestamptz
                LANGUAGE sql VOLATILE AS $$ SELECT pg_catalog.to_timestamp({int(epoch)}) $$;
            """)

        set_cutoff(deadline + 600)
        _, maintenance = start(stack, binary, "outbox", uri, auth)
        sql('ALTER DATABASE :"DBNAME" RESET search_path;')
        sql("""
            UPDATE nd_outbox SET delivery_state='HANDED_OFF',attempts=1,receipt_id='parent-proof'
                WHERE operation_id=:'parent';
        """, parent=parent)
        expect(compact(), (200, b"0"))
        expect(sql("SELECT payload FROM nd_outbox WHERE operation_id=:'id';", id=parent), "7")

        barrier = Barrier(2, timeout=5)

        def redeem(port):
            barrier.wait()
            return accepted(port, "beta", "redeem", parent=parent)

        with ThreadPoolExecutor(max_workers=2) as pool:
            expect(list(pool.map(redeem, (first, second))), [child, child])
        expect(accepted(first, "beta", "begin", key="order"), parent)
        expect(accepted(second, "beta", "find", key="order:next"), child)
        expect(accepted(first, "alpha", "find", key="order:next"), ordinary)
        expect(accepted(second, "alpha", "normal", key="last"), last)
        expect(call(first, "beta", "wrong-body", parent=parent), (409, b"ID_CONFLICT"))
        expect(call(second, "alpha", "normal", key="overflow"), paused)
        expect(counts(), "4|4|1|1|1")
        expect(sql("""
            SELECT e.id FROM nd_outbox_continuation c
            JOIN nd_submission s ON (s.namespace,s.tenant,s.caller_scope,s.submission_key,s.request_digest,s.operation_id)
                = (c.namespace,c.tenant,c.caller_scope,c.child_key,c.child_digest,c.child_operation_id)
            JOIN nd_outbox o ON o.operation_id=s.operation_id
            JOIN fixture_continuation_effect e ON e.id=s.operation_id
            WHERE c.parent_operation_id=:'parent';
        """, parent=parent), child)
        print("DC-18 Outbox reservation PASS: preclaimed key rollback, full writer, concurrent original-ID redemption once")

        original_slots = charges()
        if slots:
            expect(len(original_slots.splitlines()), 4)
        # A stored digest alone does not prove the spent child is still the promised envelope.
        sql("UPDATE nd_outbox SET payload='substituted' WHERE operation_id=:'id';", id=child)
        expect(call(second, "beta", "redeem", parent=parent), paused)
        expect(call(first, "beta", "begin", key="order"), paused)
        sql("UPDATE nd_outbox SET payload='7' WHERE operation_id=:'id';", id=child)
        expect(accepted(first, "beta", "redeem", parent=parent), child)
        expect(counts(), "4|4|1|1|1")
        expect(compact(), (200, b"0"))  # Spent, but still READY.
        sql("""
            UPDATE nd_outbox SET delivery_state='HANDED_OFF',attempts=1,receipt_id='child-proof'
                WHERE operation_id=:'child';
            CREATE SEQUENCE retention_fault;
            CREATE SEQUENCE retention_fault_completed;
            CREATE FUNCTION disturb_child() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE child_id uuid; attempt bigint; prior_slot integer;
            BEGIN
                SELECT child_operation_id INTO STRICT child_id FROM nd_outbox_continuation
                    WHERE parent_operation_id=NEW.operation_id;
                attempt := nextval('retention_fault');
                IF attempt=1 THEN
                    UPDATE nd_outbox SET receipt_id='substituted' WHERE operation_id=child_id;
                ELSIF attempt=3 THEN
                    -- Keep both foreign keys and the total charge count valid, but reassign the parent.
                    SELECT slot INTO STRICT prior_slot FROM nd_submission_slot WHERE operation_id=NEW.operation_id;
                    DELETE FROM nd_submission_slot WHERE slot=4096 AND operation_id IS NULL;
                    UPDATE nd_submission_slot SET slot=4096 WHERE operation_id=NEW.operation_id;
                    INSERT INTO nd_submission_slot(slot) VALUES (prior_slot);
                ELSE
                    DELETE FROM nd_outbox WHERE operation_id=child_id;
                    IF to_regclass('nd_submission_slot') IS NOT NULL THEN
                        -- SET CONSTRAINTS ALL IMMEDIATE is draining this trigger. Both directions
                        -- of the slot FK must hold at the end of this single SQL statement.
                        WITH released AS (
                            UPDATE nd_submission_slot SET operation_id=NULL WHERE operation_id=child_id RETURNING slot
                        )
                        DELETE FROM nd_submission WHERE operation_id=child_id AND EXISTS (SELECT FROM released);
                    ELSE
                        DELETE FROM nd_submission WHERE operation_id=child_id;
                    END IF;
                    IF NOT FOUND THEN RAISE EXCEPTION 'missing child charge'; END IF;
                END IF;
                PERFORM nextval('retention_fault_completed');
                RETURN NULL;
            END $$;
            CREATE CONSTRAINT TRIGGER disturb_child AFTER UPDATE OF details_compacted ON nd_submission
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION disturb_child();
        """, child=child)

        def pair():
            return sql("""
                SELECT s.operation_id,s.details_compacted,o.payload,o.receipt_id
                FROM nd_submission s JOIN nd_outbox o USING(operation_id)
                WHERE s.namespace='beta' ORDER BY s.submission_key;
            """)

        intact = f"{parent}|f|7|parent-proof\n{child}|f|7|child-proof"
        expect(pair(), intact)
        for operation in (parent, child):
            sql("UPDATE nd_outbox SET payload='broken' WHERE operation_id=:'id';", id=operation)
            expect(compact(), (200, b"0"))
            expect(sql("SELECT is_called FROM retention_fault;"), "f")
            sql("UPDATE nd_outbox SET payload='7' WHERE operation_id=:'id';", id=operation)
            expect(pair(), intact)
        print("DC-28 continuation PASS: neither envelope is erased with a damaged peer")
        for attempt in range(1, 4 if slots else 3):
            response = compact()
            expect(sql("SELECT last_value,is_called FROM retention_fault;"), f"{attempt}|t")
            expect(sql("SELECT last_value,is_called FROM retention_fault_completed;"), f"{attempt}|t")
            expect(response, (503, b"UNKNOWN"))
            expect(pair(), intact)
            expect(charges(), original_slots)
            expect(counts(), "4|4|1|1|1")
            expect(call(first, "alpha", "normal", key="overflow"), paused)
        sql("DROP TRIGGER disturb_child ON nd_submission; DROP FUNCTION disturb_child();")
        expect(compact(), (200, b"1"))
        expect(pair(), f"{parent}|t||parent-proof\n{child}|f|7|child-proof")
        expect(accepted(second, "beta", "redeem", parent=parent), child)
        expect(compact(), (200, b"0"))
        expect(pair(), f"{parent}|t||parent-proof\n{child}|f|7|child-proof")
        set_cutoff(deadline + 601)
        expect(compact(), (200, b"1"))
        expect(compact(), (200, b"0"))
        expect(pair(), f"{parent}|t||parent-proof\n{child}|t||child-proof")
        expect(call(first, "alpha", "normal", key="overflow"), paused)
        expect(counts(), "4|4|1|1|1")
        expect(charges(), original_slots)
        print(f"DC-18/DC-28 PASS: continuation retention preserves both receipts and charges, V079={slots}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary)
    run(binary, slots=True)
    for fanout in (False, True):
        composite_budget(binary, fanout)

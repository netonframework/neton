"""DC-18/54: PostgreSQL Outbox continuation identity, capacity and owner transaction checks."""
import argparse
import http.client
import json
import os
import secrets
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
from threading import Barrier
from unittest.mock import patch

from durable_dc03 import ROOT, database, expect, request, start
from durable_outbox_copy import wait_for
from saga_forward_cutover import kill, unread_post
from saga_recovery_capacity import process_log


def run(binary, *, slots=False):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox_migration"))
        sql((ROOT / "neton-durable/sql/postgresql/V055__outbox_continuation_admission.sql").read_text())
        if slots:
            sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
        sql("""
            INSERT INTO nd_outbox_continuation_profile
            SELECT singleton,resource_id,generation,5,2 FROM nd_outbox_writer WHERE singleton;
            CREATE TABLE fixture_continuation_workflow(
                namespace text NOT NULL,parent uuid PRIMARY KEY,child_key text NOT NULL,body text NOT NULL,
                deadline bigint NOT NULL
            );
            CREATE TABLE fixture_continuation_effect(id uuid PRIMARY KEY);
        """)
        auth = secrets.token_hex(32)
        deadline = int(sql("SELECT extract(epoch FROM clock_timestamp())::bigint+600;"))
        paused, rolled_back = (503, b"ADMISSION_REJECTED"), (409, b"ROLLED_BACK")

        def boot():
            with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_FIXTURE="1"):
                return start(stack, binary, "outbox", uri, auth)

        def route(namespace, op):
            return f"/continuation/{namespace}/{op}"

        def wire(**fields):
            return json.dumps(dict(deadline=deadline) | fields)

        proc, first = boot()
        _, second = boot()

        def call(port, namespace, op, credential=auth, **fields):
            return request(port, route(namespace, op), wire(**fields), credential)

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

        expect(call(first, "beta", "parent-rollback", key="rollback"), rolled_back)
        expect(counts(), "0|0|0|0|0")
        sql("""
            CREATE FUNCTION change_reservation() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN NEW.child_key='different-child'; RETURN NEW; END $$;
            CREATE TRIGGER zz_change_reservation BEFORE INSERT ON nd_outbox_continuation
                FOR EACH ROW EXECUTE FUNCTION change_reservation();
        """)
        expect(call(first, "beta", "begin", key="parent"), paused)
        expect(counts(), "0|0|0|0|0")
        sql("DROP TRIGGER zz_change_reservation ON nd_outbox_continuation; DROP FUNCTION change_reservation();")
        sql("""
            CREATE FUNCTION redirect_parent() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN NEW.fanout_invocation_id=gen_random_uuid(); RETURN NEW; END $$;
            CREATE TRIGGER zz_redirect_parent BEFORE INSERT ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION redirect_parent();
        """)
        expect(call(first, "beta", "begin", key="parent"), paused)
        expect(counts(), "0|0|0|0|0")
        sql("DROP TRIGGER zz_redirect_parent ON nd_outbox; DROP FUNCTION redirect_parent();")
        sql("""
            CREATE SEQUENCE drift_witness;
            CREATE FUNCTION drift_lineage() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                UPDATE nd_outbox SET delivery_trace_id=repeat('c',32),delivery_parent_span_id=repeat('d',16)
                WHERE operation_id=(to_jsonb(NEW)->>TG_ARGV[0])::uuid;
                IF FOUND THEN PERFORM nextval('drift_witness'); END IF;
                RETURN NEW;
            END $$;
            CREATE TRIGGER drift_parent AFTER INSERT ON nd_outbox_continuation
                FOR EACH ROW EXECUTE FUNCTION drift_lineage('parent_operation_id');
        """)
        expect(call(first, "beta", "begin", key="parent"), paused)
        expect(sql("SELECT last_value,is_called FROM drift_witness;"), "1|t")
        expect(counts(), "0|0|0|0|0")
        sql("DROP TRIGGER drift_parent ON nd_outbox_continuation;")
        # This business INSERT is after enqueueWithContinuation returned, inside the outer transaction.
        sql("""CREATE TRIGGER drift_after_enqueue AFTER INSERT ON fixture_continuation_workflow
               FOR EACH ROW EXECUTE FUNCTION drift_lineage('parent');""")
        expect(call(first, "beta", "begin", key="parent"), paused)
        expect(sql("SELECT last_value FROM drift_witness;"), "2")
        expect(counts(), "0|0|0|0|0")
        sql("DROP TRIGGER drift_after_enqueue ON fixture_continuation_workflow;")
        parent = accepted(first, "beta", "begin", key="parent")
        expect(accepted(second, "beta", "begin", key="parent"), parent)
        # A free scoped child key is insufficient if the generated UUID already belongs to another submission.
        sql("""
            CREATE FUNCTION collide_child_id() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                SELECT operation_id INTO STRICT NEW.child_operation_id FROM nd_submission
                    WHERE namespace='beta' AND submission_key='parent';
                RETURN NEW;
            END $$;
            CREATE TRIGGER zz_collide_child BEFORE INSERT ON nd_outbox_continuation
                FOR EACH ROW EXECUTE FUNCTION collide_child_id();
        """)
        expect(call(second, "alpha", "begin", key="collision"), paused)
        expect(accepted(first, "alpha", "find", key="collision"), "NOT_FOUND")
        expect(counts(), "1|1|1|1|0")
        sql("DROP TRIGGER zz_collide_child ON nd_outbox_continuation; DROP FUNCTION collide_child_id();")
        expect(call(second, "beta", "child-rollback", parent=parent), rolled_back)
        expect(counts(), "1|1|1|1|0")
        expect(call(first, "alpha", "redeem", parent=parent), paused)
        expect(call(first, "beta", "wrong-body", parent=parent), (409, b"ID_CONFLICT"))
        expect(call(first, "beta", "normal", key="parent:next"), paused)
        expect(call(first, "beta", "redeem", credential="wrong", parent=parent), (401, b"unauthorized"))
        expect(accepted(first, "beta", "find", key="parent:next"), "NOT_FOUND")

        # Sequence increments survive rollback: distinguish a mid-batch refusal
        # from rejection before either of the two free ordinary slots was used.
        sql("""
            CREATE SEQUENCE fixture_batch_progress;
            CREATE FUNCTION witness_batch_event() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN PERFORM nextval('fixture_batch_progress'); RETURN NEW; END $$;
            CREATE TRIGGER fixture_batch_event AFTER INSERT ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION witness_batch_event();
        """)
        _, producer = start(stack, binary, "outbox", uri, auth)
        _, observer = start(stack, binary, "outbox", uri, auth)
        for index, mode in enumerate(("batch", "batch-join"), 1):
            batch = wire(key="ordinary-batch", payload="7")
            expect(request(producer, "/outbox/" + mode, batch, auth), (409, b"ADMISSION_REJECTED"))
            expect(sql("SELECT last_value FROM fixture_batch_progress;"), str(index * 2))
            expect(counts(), "1|1|1|1|0")
            expect(sql("SELECT count(*) FROM outbox_fixture_business WHERE submission_key='ordinary-batch';"), "0")
            for offset in range(8):
                lookup = wire(key=f"ordinary-batch-{offset}", payload="7")
                expect(request(observer, "/outbox/find", lookup, auth), (200, b"NOT_FOUND"))
        sql("""
            DROP TRIGGER fixture_batch_event ON nd_outbox;
            DROP FUNCTION witness_batch_event();
            DROP SEQUENCE fixture_batch_progress;
        """)

        barrier = Barrier(2, timeout=5)
        with ThreadPoolExecutor(max_workers=2) as pool:
            def compete(port, namespace, key):
                barrier.wait()
                return call(port, namespace, "begin", key=key)

            contenders = (("alpha", "race-a"), ("beta", "race-b"))
            futures = [pool.submit(compete, port, *case) for port, case in zip((first, second), contenders)]
            outcomes = [future.result(timeout=10) for future in futures]
        expect(sorted(status for status, _ in outcomes), [200, 503])
        winner = next(i for i, outcome in enumerate(outcomes) if outcome[0] == 200)
        winning_namespace, winning_key = contenders[winner]
        winning_parent = outcomes[winner][1].decode()
        losing_namespace, losing_key = contenders[1 - winner]
        expect(outcomes[1 - winner], paused)
        expect(accepted(first, losing_namespace, "find", key=losing_key), "NOT_FOUND")
        expect(counts(), "2|2|2|2|0")
        # A two-member ordinary fan-out cannot consume the one remaining normal slot
        # and leave a partial submission. RESULT registration cannot bypass the cap.
        expect(call(first, "alpha", "fan-out", key="overflow-fanout"), paused)
        expect(counts(), "2|2|2|2|0")
        ordinary = accepted(first, "alpha", "normal", key="normal")
        expect(accepted(second, "alpha", "normal", key="normal"), ordinary)
        expect(call(first, "beta", "normal", key="overflow"), paused)
        expect(call(second, "beta", "begin", key="overflow-parent"), paused)
        expect(call(first, "alpha", "register-result", key="overflow-result"), paused)
        expect(sql("SELECT count(*) FROM nd_result_plan;"), "0")
        expect(call(first, "alpha", "begin", key="normal"), (409, b"ID_CONFLICT"))
        expect(counts(), "3|3|2|2|0")

        child = sql("SELECT child_operation_id FROM nd_outbox_continuation WHERE parent_operation_id=:'parent';", parent=parent)
        sql("""
            CREATE FUNCTION change_envelope() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN NEW.payload='changed'; RETURN NEW; END $$;
            CREATE TRIGGER zz_change_envelope BEFORE INSERT ON nd_outbox
                FOR EACH ROW EXECUTE FUNCTION change_envelope();
        """)
        expect(call(second, "beta", "redeem", parent=parent), paused)
        expect(counts(), "3|3|2|2|0")
        sql("DROP TRIGGER zz_change_envelope ON nd_outbox; DROP FUNCTION change_envelope();")
        sql("""CREATE TRIGGER drift_child AFTER INSERT ON fixture_continuation_effect
               FOR EACH ROW EXECUTE FUNCTION drift_lineage('id');""")
        expect(call(second, "beta", "redeem", parent=parent), paused)
        expect(sql("SELECT last_value FROM drift_witness;"), "3")
        expect(counts(), "3|3|2|2|0")
        # The child and effect were accepted by the inner JOIN. Only the owner can see this later parent drift.
        sql("""
            DROP TRIGGER drift_child ON fixture_continuation_effect;
            CREATE TRIGGER drift_after_join AFTER UPDATE ON fixture_continuation_workflow
                FOR EACH ROW EXECUTE FUNCTION drift_lineage('parent');
        """)
        expect(call(second, "beta", "redeem-join", parent=parent), paused)
        expect(sql("SELECT last_value FROM drift_witness;"), "4")
        expect(counts(), "3|3|2|2|0")
        expect(accepted(first, "beta", "find", key="parent:next"), "NOT_FOUND")
        expect(sql("""SELECT child_operation_id,delivery_trace_id IS NULL AND delivery_parent_span_id IS NULL
                      FROM nd_outbox_continuation c JOIN nd_outbox o ON o.operation_id=c.parent_operation_id
                      WHERE c.parent_operation_id=:'parent';""", parent=parent), child + "|t")
        if slots:
            expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "3")
        sql("DROP TRIGGER drift_after_join ON fixture_continuation_workflow; DROP FUNCTION drift_lineage();")
        # After both lookups (free -> spent), restore a structurally valid free reservation.
        # The effect is deliberately left behind so only owner rollback can undo it.
        sql("""
            CREATE FUNCTION undo_redemption() RETURNS trigger LANGUAGE plpgsql AS $$
            DECLARE redeemed uuid;
            BEGIN
                SELECT c.child_operation_id INTO STRICT redeemed FROM nd_outbox_continuation c
                    JOIN fixture_continuation_effect e ON e.id=c.child_operation_id
                    WHERE c.parent_operation_id=NEW.parent;
                DELETE FROM nd_outbox WHERE operation_id=redeemed;
                IF NOT FOUND THEN RAISE EXCEPTION 'missing child event'; END IF;
                IF to_regclass('public.nd_submission_slot') IS NOT NULL THEN
                    UPDATE nd_submission_slot SET operation_id=NULL WHERE operation_id=redeemed;
                END IF;
                DELETE FROM nd_submission WHERE operation_id=redeemed;
                IF NOT FOUND THEN RAISE EXCEPTION 'missing child submission'; END IF;
                PERFORM nextval('drift_witness');
                RETURN NEW;
            END $$;
            CREATE TRIGGER undo_redemption AFTER UPDATE ON fixture_continuation_workflow
                FOR EACH ROW EXECUTE FUNCTION undo_redemption();
        """)
        expect(call(second, "beta", "redeem-join", parent=parent), paused)
        expect(sql("SELECT last_value FROM drift_witness;"), "5")
        expect(counts(), "3|3|2|2|0")
        expect(accepted(first, "beta", "find", key="parent:next"), "NOT_FOUND")
        if slots:
            expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "3")
        sql("DROP TRIGGER undo_redemption ON fixture_continuation_workflow; DROP FUNCTION undo_redemption();")
        with unread_post(first, route("beta", "redeem"), wire(parent=parent), auth) as pending:
            try:
                committed = wait_for(
                    lambda: sql("SELECT id FROM fixture_continuation_effect WHERE id=:'child';", child=child),
                    bool, "continuation committed before dropping the HTTP response")
            except AssertionError as failure:
                with http.client.HTTPResponse(pending) as response:
                    response.begin()
                    log = process_log(proc.pid).rsplit("http.error", 1)[-1][:2000]
                    raise AssertionError(f"{failure}; HTTP {response.status}: {response.read()!r}; log: {log}") from failure
            expect(committed, child)
            kill(proc)
        proc, first = boot()
        expect(accepted(first, "beta", "redeem", parent=parent), child)
        expect(accepted(second, "beta", "redeem-join", parent=parent), child)
        expect(accepted(second, "beta", "find", key="parent:next"), child)
        expect(accepted(second, "beta", "begin", key="parent"), parent)
        expect(counts(), "4|4|2|2|1")
        with patch.dict(os.environ, DC03_OUTBOX_CONTINUATION_FIXTURE="1"):
            _, traced = start(stack, binary, "outbox", uri, auth, trace={"PROPAGATE": "1"})
        status, body = request(traced, route(winning_namespace, "redeem"), wire(parent=winning_parent), auth,
                               traceparent="00-" + "a"*32 + "-" + "b"*16 + "-01")
        expect(status, 200)
        winning_child = body.decode()
        expect(sql("""SELECT count(*) FROM nd_outbox WHERE operation_id IN (:'parent',:'child')
                      AND delivery_trace_id IS NULL AND delivery_parent_span_id IS NULL;""",
                   parent=winning_parent, child=winning_child), "2")
        expect(accepted(first, winning_namespace, "find", key=winning_key + ":next"), winning_child)
        expect(accepted(first, winning_namespace, "redeem", parent=winning_parent), winning_child)
        expect(call(second, "alpha", "normal", key="new-key"), paused)
        expect(accepted(second, "alpha", "normal", key="normal"), ordinary)
        expect(accepted(first, "beta", "redeem", parent=parent), child)
        expect(counts(), "5|5|2|2|2")
        if slots:
            expect(sql("SELECT count(operation_id) FROM nd_submission_slot;"), "5")
        expect(sql("""
            SELECT count(*) FROM nd_outbox_continuation c JOIN nd_submission s
                ON (s.operation_id,s.namespace,s.tenant,s.caller_scope,s.submission_key,s.request_digest)=
                   (c.child_operation_id,c.namespace,c.tenant,c.caller_scope,c.child_key,c.child_digest);
        """), "2")
        print("DC-18 Outbox reserved continuation PASS: writer-wide cap, exact parent link, transactional rollback and lost-reply replay")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    run(binary)
    run(binary, slots=True)

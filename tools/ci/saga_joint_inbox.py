"""One real Async Inbox member for the joint Saga cutover acceptance fixture."""

import hashlib
import json
import os
import secrets
import subprocess
import time
import uuid
from unittest.mock import patch

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_outbox_copy import wait_for


def prepare_inbox(stack, binary, migration_id):
    """Prepare a frozen Inbox and return (group member, HTTP lookup, activate, verify)."""
    if not 1 <= len(migration_id) <= 128 or "\0" in migration_id:
        raise ValueError("invalid RESULT migration ID")
    source, source_sql = stack.enter_context(database("receiver"))
    target, target_sql = stack.enter_context(database("receiver"))
    sender, sender_sql = stack.enter_context(database("outbox"))
    schema = ROOT / "neton-durable/sql/postgresql"
    for sql in (source_sql, target_sql):
        for name in (
            "V032__async_result_outbox.sql",
            "V033__async_result_failure.sql",
            "V037__callback_inbox_trace.sql",
            "V044__async_inbox_result_binding.sql",
            "V045__async_inbox_result_terminal_fence.sql",
            "V048__async_result_reservation_capacity.sql",
        ):
            sql((schema / name).read_text())
        sql("CREATE TABLE receipt_gate(id integer PRIMARY KEY); INSERT INTO receipt_gate VALUES (1);")

    token, status_token, controller_token = (secrets.token_hex(32) for _ in range(3))
    push_token = secrets.token_hex(32)
    expires = int(time.time()) + 600
    send_until = expires + 600
    identity = dict(protocolVersion=1, namespace="dc03", tenant="local", source="orders", target="ledger",
                    messageId="joint-inbox-original", invocationId="joint-inbox-invocation",
                    requestDigest=hashlib.sha256(b"credit:v1:7").hexdigest())
    credit = json.dumps(dict(identity=identity, amount=7, expiresAt=expires))
    with patch.dict(os.environ, {"DC03_RESULT_PEER_LEDGER": "http://127.0.0.1:1",
                                 "DC03_RESULT_PEER_AUDIT": "http://127.0.0.1:1",
                                 "DC03_RESULT_PUSH_TOKEN_LEDGER": push_token}):
        _, sender_port = start(stack, binary, "outbox", sender, token)
    registration = json.dumps(dict(key="joint-inbox", retentionUntil=send_until,
                                   targets=[dict(identity=identity, acceptUntil=expires)]))
    status, registered = request(sender_port, "/outbox/results/register", registration, token)
    expect(status, 200)
    operation = str(uuid.UUID(registered.decode()))
    result_env = {
        "DC03_ASYNC_RESULT_TOKEN": push_token,
        "DC03_ASYNC_RESULT_OPERATION": operation,
        "DC03_ASYNC_RESULT_DEADLINE": str(send_until),
        "DC03_ASYNC_RESULT_STATUS_TOKEN": status_token,
        "DC03_ASYNC_RESERVE_RESULT": "1",
        "DC03_RESULT_CANCEL_FIXTURE": "1",
        "DC03_CALLBACK_COMMAND": "0",
        "DC03_QUERY_COMMAND": "0",
    }
    with patch.dict(os.environ, result_env | {"DC03_ASYNC_RESULT_URL": "http://127.0.0.1:1/result"}):
        process, port = start(stack, binary, "receiver", source, token, async_inbox=True)
    try:
        expect(request(port, "/fixture/result-worker/stop", "", status_token), (200, b"stopped"))
        status, accepted = request(port, "/async/accept", credit, token)
        expect(status, 202)
        expect(json.loads(accepted)["state"], "RECEIVED")
        original_receipt = str(uuid.UUID(json.loads(accepted)["receiptId"]))
        deadline = time.monotonic() + 10
        while True:
            status, terminal = request(port, "/async/result", credit, token)
            if status == 200:
                break
            expect((status, terminal), (202, accepted))
            if time.monotonic() >= deadline:
                raise AssertionError("joint Inbox did not persist its terminal result")
            time.sleep(.03)
        expect(json.loads(terminal)["receiptId"], original_receipt)
        expect(json.loads(terminal)["state"], "SUCCEEDED")
        expect(request(port, "/async/accept", credit, token), (200, terminal))
    finally:
        stop(process)

    def delivery(sql):
        return json.loads(sql("""
            SET statement_timeout='5s';
            SELECT COALESCE(jsonb_agg(jsonb_build_object(
                'id', receipt_id, 'state', state, 'attempts', attempts, 'wire', wire::jsonb,
                'sendUntil', send_until, 'leaseFree', lease_token IS NULL AND lease_until IS NULL)), '[]'::jsonb)
            FROM nd_async_result_outbox;
        """))

    seeded = delivery(source_sql)
    expect(len(seeded), 1)
    expect({k: v for k, v in seeded[0].items() if k != "wire"},
           dict(id=original_receipt, state="PENDING", attempts=0, sendUntil=send_until, leaseFree=True))
    expect(seeded[0]["wire"], dict(operationId=operation, receipt=json.loads(terminal)))
    expect(source_sql("SELECT balance,applies FROM ledger;"), "7|1")

    def cutover(stage):
        # Retain the original plan across both invocations, including retries.
        subprocess.run([binary, f"--{stage}-result-cutover"], check=True, timeout=30,
                       env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target,
                                DC03_RESULT_MIGRATION_ID=migration_id))

    cutover("prepare")
    member = json.loads(target_sql("""
        SET statement_timeout='5s';
        SELECT jsonb_build_object('plan', jsonb_build_object(
            'migration', c.migration_id, 'planDigest', c.plan_digest, 'sourceResource', p.source_resource,
            'sourceEpoch', p.source_epoch, 'targetResource', p.target_resource,
            'targetIncarnation', p.target_incarnation, 'targetEpoch', p.target_epoch,
            'sourceSnapshotDigest', p.source_snapshot_digest),
            'manifestVersion', c.verified_version, 'manifestDigest', c.verified_digest)
        FROM nd_migration_control c JOIN nd_migration_cutover p USING (resource_id, migration_id)
        WHERE c.migration_id=:'migration' AND c.resource_id=p.target_resource AND c.phase='FROZEN'
          AND NOT p.outbox_managed AND c.cursor_pos=1 AND c.manifest_version=c.verified_version;
    """, migration=migration_id))
    expect(member["plan"]["migration"], migration_id)
    expect(member["manifestVersion"], 1)
    expect(member["manifestDigest"], member["plan"]["sourceSnapshotDigest"])
    expect(target_sql("SELECT opened FROM nd_inbox_cutover;"), "f")
    expect(delivery(target_sql), seeded)
    _, lookup_port = start(stack, binary, "migration", target, controller_token,
                           cutover={"RESOURCE": member["plan"]["targetResource"]})

    def lookup(wire):
        supplied = wire if isinstance(wire, dict) else json.loads(wire)
        body = json.dumps(dict(plan=supplied["plan"], version=supplied["manifestVersion"],
                               digest=supplied["manifestDigest"]))
        return request(lookup_port, "/migration/cutover/activation", body, controller_token)

    activation_wire = json.dumps(member)
    expect(lookup(activation_wire), (404, b"NOT_FOUND"))

    def activate():
        # The prepare process is gone. Exercise takeover instead of racing its wall-clock lease.
        for sql in (source_sql, target_sql):
            sql("UPDATE nd_migration_control SET controller_until=clock_timestamp() "
                "WHERE migration_id=:'migration' AND phase='FROZEN';", migration=migration_id)
        cutover("activate")
        for sql, old_token in ((source_sql, "source-controller"), (target_sql, "target-controller")):
            expect(sql("SELECT controller_token <> :'token' FROM nd_migration_control "
                       "WHERE migration_id=:'migration';", migration=migration_id, token=old_token), "t")

    def verify():
        status, raw = lookup(activation_wire)
        expect(status, 200)
        receipt = json.loads(raw)
        expect(receipt["plan"], member["plan"])
        expect(receipt["manifestVersion"], member["manifestVersion"])
        expect(receipt["manifestDigest"], member["manifestDigest"])
        expect(receipt["retirementId"], source_sql("SELECT receipt_id::text FROM nd_migration_retirement;"))
        expect(receipt["receiptId"], target_sql("SELECT receipt_id::text FROM nd_migration_activation;"))
        expect(source_sql("SELECT phase FROM nd_migration_control;"), "RETIRED")
        expect(source_sql("SELECT standby,opened FROM nd_inbox_cutover;"), "f|f")
        expect(target_sql("SELECT phase FROM nd_migration_control;"), "ACTIVATED")
        expect(target_sql("SELECT standby,opened FROM nd_inbox_cutover;"), "t|t")
        # Reboot both business faces without a RESULT sender. Retrying the same envelope
        # must return the copied receipt on the target and be refused at the old writer.
        old, old_port = start(stack, binary, "receiver", source, token, async_inbox=True)
        try:
            new, new_port = start(stack, binary, "receiver", target, token, async_inbox=True)
            try:
                for path in ("/async/accept", "/async/result"):
                    expect(request(old_port, path, credit, token), (503, b"UNKNOWN"))
                    expect(request(new_port, path, credit, token), (200, terminal))
            finally:
                stop(new)
        finally:
            stop(old)
        expect(lookup(activation_wire), (200, raw))
        expect(source_sql("SELECT balance,applies FROM ledger;"), "7|1")
        # This member moves the Inbox/RESULT, not arbitrary application tables.
        expect(target_sql("SELECT balance,applies FROM ledger;"), "0|0")
        for sql in (source_sql, target_sql):
            expect(sql("SELECT receipt_id::text FROM nd_async_inbox;"), original_receipt)
            expect(delivery(sql), seeded)
        expect(sender_sql("SELECT count(*) FROM nd_remote_result;"), "0")
        with patch.dict(os.environ, result_env | {
            "DC03_ASYNC_RESULT_URL": f"http://127.0.0.1:{sender_port}/outbox/results/observe",
        }):
            worker, worker_port = start(stack, binary, "receiver", target, token, async_inbox=True)
        try:
            wait_for(lambda: target_sql("SELECT state FROM nd_async_result_outbox;"),
                     lambda state: state == "CONFIRMED", "joint Inbox RESULT resumes on the activated target")
            expect(request(worker_port, "/async/accept", credit, token), (200, terminal))
        finally:
            stop(worker)
        expect(delivery(target_sql), [dict(seeded[0], state="CONFIRMED", attempts=1)])
        expect(delivery(source_sql), seeded)
        expect(sender_sql("SELECT receipt_id,state FROM nd_remote_result;"), f"{original_receipt}|SUCCEEDED")
        expect(source_sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(target_sql("SELECT balance,applies FROM ledger;"), "0|0")
        print("DC-23/DC-40 joint Inbox RESULT PASS: target settles the original wire once; no old worker or business replay")

    return member, lookup, activate, verify

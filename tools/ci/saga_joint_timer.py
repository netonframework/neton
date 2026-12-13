"""One real PostgreSQL timer scope for the joint Saga cutover fixture."""

import json
import os
import subprocess
import uuid

from durable_dc03 import database, expect
from durable_timer_migration import prepare_with_host_limits


def prepare_timer(stack, binary, migration_id):
    """Return the pinned move, a receipt lookup, idempotent activation, and verification."""
    if not migration_id.strip() or len(migration_id) > 128 or "\0" in migration_id:
        raise ValueError("invalid timer migration ID")
    source, origin = stack.enter_context(database("control"))
    target, destination = stack.enter_context(database("control"))
    env = dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target,
               DC03_TIMER_MIGRATION_ID=migration_id, DC03_TIMER_COMMANDS="1")

    def step(stage, **extra):
        return subprocess.run([binary, "--verify-timer-migration"], check=True, timeout=20,
                              stdout=subprocess.PIPE, env=dict(env, DC03_TIMER_STEP=stage, **extra)).stdout

    def claim(slot):
        return origin("""
            SET statement_timeout='5s';
            SELECT incarnation,generation,token,version FROM nd_timer WHERE slot=:'slot' AND state='LEASED';
        """, slot=slot)

    prepare_with_host_limits(origin, step)
    old, draining = claim("pending"), claim("draining")
    incarnation, generation, old_token, old_version = old.split("|")
    expect(len(draining.split("|")), 4)
    expect(str(uuid.UUID(old_token)), old_token)
    env.update(DC03_TIMER_OLD=old,
               DC03_TIMER_WRITE_KEY=origin("SELECT incarnation FROM nd_timer_owner WHERE slot='receipt-key';"))
    step("fire", DC03_TIMER_OLD=draining)
    step("freeze")
    step("standby")
    expect(origin("SELECT phase FROM nd_timer_cutover;"), "RETIRED")
    expect(destination("SELECT phase FROM nd_timer_cutover;"), "STANDBY")
    move = json.loads(destination("SELECT plan FROM nd_timer_cutover WHERE phase='STANDBY';"))
    expect(move["id"], migration_id)
    expect(move["includeCommands"], True)
    expect(move, json.loads(origin("SELECT plan FROM nd_timer_cutover WHERE phase='RETIRED';")))
    expect(origin("SELECT state,token IS NULL,version FROM nd_timer WHERE slot='pending';"),
           f"SCHEDULED|t|{int(old_version) + 1}")
    expect(destination("SELECT count(*) FROM nd_timer;"), "0")
    retirement, digest = origin("SELECT receipt_id,digest FROM nd_timer_cutover;").split("|")
    expect(str(uuid.UUID(retirement)), retirement)

    def lookup(wire):
        supplied = wire if isinstance(wire, dict) else json.loads(wire)
        if supplied != move:
            return 409, b"CONFLICT"
        *proof, footer = step("activation-proof").splitlines()
        expect(footer, b"Timer migration step complete")
        payload, = proof
        if payload == b"NOT_FOUND":
            return 404, payload
        result = json.loads(payload)
        receipt = str(uuid.UUID(result["receiptId"]))
        expect(result, dict(move=move, receiptId=receipt, retirementId=retirement, digest=digest))
        return 200, payload

    expect(lookup(move), (404, b"NOT_FOUND"))

    def activate():
        step("activate")

    def verify():
        from durable_timer_migration import command_evidence
        history = command_evidence(origin, "WHERE c.scope='transfer'")
        expect(len(history.splitlines()), 2)
        expect(command_evidence(destination), history)
        status, original = lookup(move)
        expect(status, 200)
        receipt = json.loads(original)["receiptId"]
        expect(destination("SELECT phase,receipt_id,source_receipt_id,digest FROM nd_timer_cutover;"),
               f"ACTIVE|{receipt}|{retirement}|{digest}")
        expect(destination("SELECT incarnation,generation,due_ms,state,token IS NULL FROM nd_timer WHERE slot='pending';"),
               f"{incarnation}|{generation}|0|SCHEDULED|t")
        expect(destination("SELECT count(*) FROM fixture_timer_effect;"), "0")
        step("write-without-ack")
        step("verify", DC03_TIMER_RECEIPT=receipt)
        effect = destination("SELECT slot,token,outcome FROM fixture_timer_effect;").split("|")
        expect(len(effect), 3)
        expect((effect[0], effect[2]), ("pending", "FIRED"))
        fresh_token = str(uuid.UUID(effect[1]))
        if fresh_token == old_token:
            raise AssertionError("target fired with the retired token")
        expect(origin("SELECT slot,outcome FROM fixture_timer_effect;"), "draining|FIRED")
        expect(origin("SELECT phase,receipt_id,digest FROM nd_timer_cutover;"), f"RETIRED|{retirement}|{digest}")
        expect(lookup(move), (200, original))

    return move, lookup, activate, verify

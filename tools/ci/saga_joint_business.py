"""A real PostgreSQL business-reservation member for the joint Saga cutover."""

import hashlib
import json
import re
import secrets
import socket
import uuid

from durable_dc03 import ROOT, database, expect, request, start, stop
from durable_outbox_copy import wait_for


def prepare_business(stack, binary, migration_id):
    """Return the pinned member, HTTP proof lookup, activation, and verification."""
    if not 1 <= len(migration_id) <= 128 or "\0" in migration_id:
        raise ValueError("invalid business migration ID")
    source, origin = stack.enter_context(database("migration"))
    target, destination = stack.enter_context(database("migration"))
    auth, token = secrets.token_hex(32), secrets.token_hex(32)
    schema = (ROOT / "examples/durable-dc03/sql/migration_business.sql").read_text()
    source_resource, target_resource = "reservation-origin", "reservation-target"
    for sql, resource, side, phase in ((origin, source_resource, "source", "SOURCE"),
                                       (destination, target_resource, "target", "STANDBY")):
        sql(schema)
        sql("""
            INSERT INTO fixture_business_gate(resource,side,phase) VALUES (:'resource',:'side',:'phase');
        """, resource=resource, side=side, phase=phase)

    def boot(uri, resource, *, side, peer=None):
        config = {"RESOURCE": resource, "BUSINESS": side}
        if peer is not None:
            config["PEER"] = f"http://127.0.0.1:{peer}"
        return start(stack, binary, "migration", uri, auth, cutover=config)

    def business(port, action, body=None):
        return request(port, f"/migration/business/{action}", "" if body is None else json.dumps(body), auth)

    def denied(reply):
        expect(reply, (409, b"CONFLICT"))

    reservation_service, reservation_port = boot(target, target_resource, side="target")
    _, source_port = boot(source, source_resource, side="source", peer=reservation_port)
    target_service, target_port = boot(target, target_resource, side="target", peer=source_port)
    key, amount = "joint-reservation-original", 7
    write = dict(key=key, amount=amount, legacyScope="legacy-a", legacyId=42)
    other = dict(write, key="joint-reservation-other", legacyScope="legacy-b", amount=11)
    status, data = business(source_port, "write", write)
    expect(status, 200)
    original = json.loads(data)
    receipt = origin("SELECT receipt_id::text FROM fixture_business_reservation WHERE reservation_key=:'key';", key=key)
    expect(str(uuid.UUID(receipt)), receipt)
    expect(original, dict(write, receiptId=receipt))
    conflict = dict(write, key="same-legacy-row-different-key")
    denied(business(source_port, "write", conflict))
    status, other_data = business(source_port, "write", other)
    expect(status, 200)
    other_original = json.loads(other_data)
    expect(business(source_port, "write", write), (200, data))
    expect(business(source_port, "lookup", dict(key=key)), (200, data))
    denied(business(target_port, "write", write))
    status, data = business(source_port, "freeze")
    expect(status, 200)
    frozen = json.loads(data)
    rows, digest = frozen["rows"], frozen["digest"]
    expect(rows, [original, other_original])
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise AssertionError("source did not return a SHA-256 snapshot digest")
    expect(origin("SELECT phase,digest FROM fixture_business_gate;"), f"FROZEN|{digest}")
    denied(business(source_port, "write", write))

    plan = dict(migration=migration_id, sourceResource=source_resource, sourceEpoch=1,
                targetResource=target_resource, targetEpoch=2, targetIncarnation=str(uuid.uuid4()),
                sourceSnapshotDigest=digest)
    plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    member = dict(plan=plan, manifestVersion=1, manifestDigest=digest)
    for sql, resource in ((origin, source_resource), (destination, target_resource)):
        sql("""
            INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
            VALUES (:'local',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
            INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                target_incarnation,target_epoch,source_snapshot_digest)
            VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest');
        """, local=resource, token=token, **plan)

    def control(port, action, version):
        payload = json.dumps(dict(plan=plan, token=token, version=version, digest=digest))
        return request(port, f"/migration/cutover/{action}", payload, auth)

    def lookup(wire):
        supplied = wire if isinstance(wire, dict) else json.loads(wire)
        payload = json.dumps(dict(plan=supplied["plan"], version=supplied["manifestVersion"],
                                  digest=supplied["manifestDigest"]))
        return request(target_port, "/migration/cutover/activation", payload, auth)

    def target_batch_state():
        return destination("""
            SET statement_timeout='5s';
            SELECT c.cursor_pos,c.manifest_version,c.verified_version IS NULL,
                (SELECT count(*) FROM fixture_business_reservation),
                (SELECT count(*) FROM nd_migration_batch b
                    WHERE (b.resource_id,b.migration_id)=(c.resource_id,c.migration_id)),
                (SELECT count(*) FROM nd_migration_activation a
                    WHERE (a.resource_id,a.migration_id)=(c.resource_id,c.migration_id))
            FROM nd_migration_control c WHERE c.resource_id=:'resource' AND c.migration_id=:'migration';
        """, resource=target_resource, migration=migration_id)

    copy_input = dict(member=member, token=token, rows=rows)
    wrong_digest = "0" * 64 if digest != "0" * 64 else "f" * 64
    expect(business(target_port, "copy", dict(copy_input, member=dict(member, manifestDigest=wrong_digest)))[0], 409)
    expect(target_batch_state(), "0|0|t|0|0|0")
    expect(business(target_port, "copy", dict(copy_input, rows=[dict(rows[0], amount=amount + 1), rows[1]]))[0], 409)
    expect(target_batch_state(), "0|0|t|0|0|0")
    # The sequence survives rollback. It witnesses that the same SQL transaction had
    # already inserted both the original business row and its batch receipt.
    destination("""
        CREATE SEQUENCE fixture_joint_business_copy_reached;
        CREATE FUNCTION fixture_joint_abort_business_copy() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF NEW.resource_id='reservation-target' AND NEW.cursor_pos>OLD.cursor_pos THEN
                IF NOT EXISTS (SELECT 1 FROM fixture_business_reservation WHERE reservation_key='joint-reservation-original')
                   OR NOT EXISTS (SELECT 1 FROM nd_migration_batch b
                                  WHERE (b.resource_id,b.migration_id)=(NEW.resource_id,NEW.migration_id)) THEN
                    RAISE EXCEPTION 'business batch did not stage row and receipt before checkpoint';
                END IF;
                PERFORM nextval('fixture_joint_business_copy_reached');
                RAISE EXCEPTION 'fixture interrupted business batch checkpoint';
            END IF;
            RETURN NEW;
        END $$;
        CREATE TRIGGER fixture_joint_abort_business_copy BEFORE UPDATE OF cursor_pos ON nd_migration_control
        FOR EACH ROW EXECUTE FUNCTION fixture_joint_abort_business_copy();
    """)
    try:
        expect(business(target_port, "copy", copy_input)[0], 500)
        expect(destination("SELECT last_value,is_called FROM fixture_joint_business_copy_reached;"), "1|t")
        expect(target_batch_state(), "0|0|t|0|0|0")
        expect(destination("SELECT count(*) FROM nd_migration_mapping;"), "0")
    finally:
        destination("DROP TRIGGER fixture_joint_abort_business_copy ON nd_migration_control;")
    status, copied = business(target_port, "copy", copy_input)
    expect(status, 200)
    expect(business(target_port, "copy", copy_input), (200, copied))
    expect(target_batch_state(), "1|1|f|2|1|0")
    denied(business(target_port, "activate", dict(member=member, token=token)))
    expect(control(source_port, "verify", 0), (200, b"VERIFIED"))
    status, data = control(source_port, "retire", 0)
    expect(status, 200)
    retirement = json.loads(data)
    expect(retirement["plan"], plan)
    expect(retirement["receiptId"], origin("""
        SELECT receipt_id FROM nd_migration_retirement WHERE resource_id=:'resource' AND migration_id=:'migration';
    """, resource=source_resource, migration=migration_id))
    stop(reservation_service)
    expect(lookup(member), (404, b"NOT_FOUND"))
    denied(control(target_port, "activate", 1))
    expect(target_batch_state(), "1|1|f|2|1|0")
    expect(destination("SELECT phase FROM fixture_business_gate;"), "STANDBY")
    denied(business(target_port, "write", write))
    denied(business(target_port, "lookup", dict(key=key)))
    denied(business(target_port, "claim", dict(key=key)))
    expect(destination("SELECT count(*) FROM fixture_business_claim;"), "0")
    mapped_id = destination("SELECT target_id FROM fixture_business_reservation WHERE reservation_key=:'key';", key=key)
    destination("UPDATE fixture_business_reservation SET target_id=:'wrong' WHERE reservation_key=:'key';",
                wrong=str(uuid.uuid4()), key=key)
    try:
        denied(business(target_port, "activate", dict(member=member, token=token)))
        expect(target_batch_state(), "1|1|f|2|1|0")
        expect(destination("SELECT phase FROM fixture_business_gate;"), "STANDBY")
    finally:
        destination("UPDATE fixture_business_reservation SET target_id=:'correct' WHERE reservation_key=:'key';",
                    correct=mapped_id, key=key)

    def activate():
        nonlocal target_service, target_port
        activation = dict(member=member, token=token)
        status, prior = lookup(member)
        if status == 200:
            expect(business(target_port, "activate", activation), (200, prior))
            return
        expect((status, prior), (404, b"NOT_FOUND"))
        # Never consume the reply. Witness the committed receipt and writer opening
        # together from a different PostgreSQL connection, then stop the process.
        payload = json.dumps(activation).encode()
        with socket.create_connection(("127.0.0.1", target_port), timeout=5) as client:
            headers = ("POST /migration/business/activate HTTP/1.1\r\nHost: localhost\r\n"
                       f"Authorization: Bearer {auth}\r\nContent-Type: application/json\r\n"
                       f"Content-Length: {len(payload)}\r\nConnection: close\r\n\r\n").encode()
            client.sendall(headers + payload)
            receipt_id = wait_for(lambda: destination("""
                SET statement_timeout='5s';
                SELECT a.receipt_id FROM nd_migration_activation a
                JOIN nd_migration_control c USING (resource_id,migration_id)
                JOIN fixture_business_gate g ON g.resource=c.resource_id
                WHERE c.resource_id=:'resource' AND c.migration_id=:'migration' AND c.phase='ACTIVATED' AND g.phase='ACTIVE';
            """, resource=target_resource, migration=migration_id), bool,
                "business activation and writable gate did not commit together")
            target_service.kill()
            target_service.wait(timeout=5)
        target_service, target_port = boot(target, target_resource, side="target", peer=source_port)
        status, raw = lookup(member)
        expect(status, 200)
        expect(json.loads(raw), dict(plan=plan, receiptId=receipt_id, retirementId=retirement["receiptId"],
                                     manifestVersion=1, manifestDigest=digest))
        expect(business(target_port, "activate", activation), (200, raw))

    def verify():
        nonlocal target_service, target_port
        status, raw = lookup(member)
        expect(status, 200)
        for action, data in (("lookup", dict(key=key)), ("write", write), ("lookup", dict(key=key))):
            status, actual = business(target_port, action, data)
            expect(status, 200)
            expect(json.loads(actual), original)
        denied(business(target_port, "write", dict(write, amount=amount + 1)))
        denied(business(source_port, "write", write))
        denied(business(source_port, "write", dict(write, key="joint-reservation-after-retirement", legacyId=43)))
        denied(business(source_port, "claim", dict(key=key)))
        expect(origin("SELECT count(*) FROM fixture_business_claim;"), "0")
        expect(origin("SELECT phase FROM nd_migration_control WHERE resource_id='reservation-origin';"), "RETIRED")
        for sql in (origin, destination):
            expect(sql("SELECT reservation_key,amount,receipt_id FROM fixture_business_reservation ORDER BY legacy_scope;"),
                   f"{key}|{amount}|{receipt}\n{other['key']}|{other['amount']}|{other_original['receiptId']}")
        expect(origin("SELECT phase,digest FROM fixture_business_gate;"), f"FROZEN|{digest}")
        expect(destination("SELECT phase FROM fixture_business_gate;"), "ACTIVE")
        expect(target_batch_state(), "1|1|f|2|1|1")
        mapped = destination("""
            SELECT source_resource,source_key,external_idempotency_key,m.target_id FROM nd_migration_mapping m
            JOIN fixture_business_reservation r ON r.target_id=m.target_id AND r.reservation_key=m.external_idempotency_key
            ORDER BY source_resource;
        """).splitlines()
        first, second = [line.split("|") for line in mapped]
        expect(first[:3], ["legacy-a", "42", key])
        expect(second[:3], ["legacy-b", "42", other["key"]])
        assert uuid.UUID(first[3]) != uuid.UUID(second[3]), mapped

        payload = json.dumps(dict(key=key)).encode()
        with socket.create_connection(("127.0.0.1", target_port), timeout=5) as client:
            headers = ("POST /migration/business/claim HTTP/1.1\r\nHost: localhost\r\n"
                       f"Authorization: Bearer {auth}\r\nContent-Type: application/json\r\n"
                       f"Content-Length: {len(payload)}\r\nConnection: close\r\n\r\n").encode()
            client.sendall(headers + payload)
            claim_receipt = wait_for(lambda: destination("SELECT receipt_id FROM fixture_business_claim WHERE reservation_key=:'key';", key=key),
                                     bool, "first target claim did not commit")
            target_service.kill()
            target_service.wait(timeout=5)
        target_service, target_port = boot(target, target_resource, side="target", peer=source_port)
        for claim_key, target_id, expected_receipt in ((key, first[3], claim_receipt), (other["key"], second[3], None)):
            status, data = business(target_port, "claim", dict(key=claim_key))
            expect(status, 200)
            claim = json.loads(data)
            expect(claim, dict(key=claim_key, targetId=target_id, receiptId=expected_receipt or str(uuid.UUID(claim["receiptId"]))))
            expect(business(target_port, "claim", dict(key=claim_key)), (200, data))
        expect(destination("SELECT count(*) FROM fixture_business_claim;"), "2")
        expect(lookup(member), (200, raw))
        print("DC-34 scoped claim PASS: colliding legacy IDs keep distinct targets and original keys across retirement and claim replay")

    return member, lookup, activate, verify

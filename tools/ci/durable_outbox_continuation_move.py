"""Move spent and unspent Outbox continuations on an original PostgreSQL cutover."""

import argparse
import hashlib
import json
import os
import secrets
import uuid
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import patch

from durable_dc03 import ROOT, database, expect, request, start
from durable_outbox_copy import wait_for
from saga_forward_cutover import kill, unread_post


def run(binary):
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("outbox_migration"))
        target_uri, target = stack.enter_context(database("outbox_migration"))
        source_binding, target_binding = ("continuation-origin", 7), ("continuation-target", 8)
        auth, controller = secrets.token_hex(32), "continuation-controller"
        files = ROOT / "neton-durable/sql/postgresql"
        for sql, binding, writable in ((source, source_binding, True), (target, target_binding, False)):
            sql("UPDATE nd_outbox_writer SET resource_id=:'resource',generation=:'epoch',writable=:'writable';",
                resource=binding[0], epoch=binding[1], writable=str(writable).lower())
            for file in ("V055__outbox_continuation_admission.sql", "V056__outbox_continuation_transfer.sql"):
                sql((files / file).read_text())
            sql("""
                CREATE TABLE fixture_continuation_workflow(
                    namespace text NOT NULL,parent uuid PRIMARY KEY,child_key text NOT NULL,body text NOT NULL,deadline bigint NOT NULL);
                CREATE TABLE fixture_continuation_effect(id uuid PRIMARY KEY);
            """)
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
                return start(stack, binary, "outbox", uri, auth, outbox_binding=binding)[1]

        def control(uri, binding, peer=None):
            config = {"RESOURCE": binding[0]}
            if peer is not None:
                config["PEER"] = f"http://127.0.0.1:{peer}"
            return start(stack, binary, "migration", uri, auth, cutover=config)

        source_app = continuation_port(source_uri, source_binding)
        target_app = continuation_port(target_uri, target_binding)

        def workflow(port, namespace, operation, **values):
            return call(port, f"/continuation/{namespace}/{operation}", dict(deadline=deadline, **values))

        def begin(namespace, key):
            status, body = workflow(source_app, namespace, "begin", key=key)
            expect(status, 200)
            return body.decode()

        spent_parent = begin("alpha", "already-spent")
        unspent_parent = begin("beta", "not-yet-spent")
        expect(workflow(source_app, "alpha", "normal", key="fills-normal")[0], 200)
        status, body = workflow(source_app, "alpha", "redeem", parent=spent_parent)
        expect(status, 200)
        spent_child = body.decode()
        unspent_child = source("SELECT child_operation_id FROM nd_outbox_continuation WHERE parent_operation_id=:'parent';",
                               parent=unspent_parent)
        expect(workflow(source_app, "beta", "normal", key="must-pause"), (503, b"ADMISSION_REJECTED"))
        expect(workflow(target_app, "beta", "redeem", parent=unspent_parent), (503, b"WRITER_UNAVAILABLE"))

        # The application workflow is provisioned independently. The Outbox move must
        # bring over its writer policy, continuation identities and handoff state itself.
        for namespace, key, parent in (
            ("alpha", "already-spent", spent_parent), ("beta", "not-yet-spent", unspent_parent),
        ):
            target("INSERT INTO fixture_continuation_workflow VALUES (:'namespace',:'parent',:'child','7',:'deadline');",
                   namespace=namespace, parent=parent, child=key + ":next", deadline=deadline)
        target("INSERT INTO fixture_continuation_effect VALUES (:'id');", id=spent_child)

        move = dict(migration="outbox-continuation-move", sourceResource=source_binding[0], sourceEpoch=source_binding[1],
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
        plan = dict(move, sourceSnapshotDigest=digest, outboxManaged=True)
        plan["planDigest"] = hashlib.sha256(json.dumps(plan, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        for sql, binding in ((source, source_binding), (target, target_binding)):
            sql("""
                INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
                VALUES (:'local',:'migration',:'planDigest',:'token',clock_timestamp()+interval '1 hour','FROZEN');
                INSERT INTO nd_migration_cutover(resource_id,migration_id,source_resource,source_epoch,target_resource,
                    target_incarnation,target_epoch,source_snapshot_digest,outbox_managed)
                VALUES (:'local',:'migration',:'sourceResource',:'sourceEpoch',:'targetResource',
                    :'targetIncarnation',:'targetEpoch',:'sourceSnapshotDigest',true);
            """, local=binding[0], token=controller, **plan)
        expect(offer["move"], move)
        _, reservation = control(target_uri, target_binding)
        _, origin = control(source_uri, source_binding, reservation)
        importer_proc, importer = control(target_uri, target_binding, origin)

        def cut(port, operation, version):
            return call(port, "/migration/cutover/" + operation,
                        dict(plan=plan, token=controller, version=version, digest=digest))

        expected_after, index, seen = None, 0, []
        while True:
            status, wire = call(source_gate, "/outbox/export", dict(after=expected_after, limit=1))
            if status == 404:
                break
            expect(status, 200)
            page = json.loads(wire)
            record = json.loads(page["rows"])[0]
            seen.append(record)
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
            if index == 0:
                with unread_post(importer, path, json.dumps(batch), auth):
                    wait_for(lambda: target("SELECT cursor_pos FROM nd_migration_control WHERE resource_id=:'resource';",
                                            resource=target_binding[0]),
                             lambda cursor: cursor == "1", "first Outbox page committed without its reply")
                    kill(importer_proc)
                importer_proc, importer = control(target_uri, target_binding, origin)
            receipt = json.loads(ok(importer, path, batch))
            index += 1
            expect(receipt["manifestVersion"], index)
            expected_after = page["last"]
        expect(len(seen), 7)
        expect(sum("continuation" in record for record in seen), 2)
        expect(sum("profile" in record for record in seen), 1)
        expect(cut(importer, "verify", index), (200, b"VERIFIED"))
        expect(cut(importer, "activate-outbox", index), (409, b"CONFLICT"))
        expect(cut(origin, "verify", 0), (200, b"VERIFIED"))
        expect(cut(origin, "retire-outbox", 0)[0], 200)
        path = "/migration/cutover/activate-outbox"
        body = json.dumps(dict(plan=plan, token=controller, version=index, digest=digest))
        with unread_post(importer, path, body, auth):
            receipt_id = wait_for(lambda: target("SELECT receipt_id FROM nd_migration_activation;"),
                                  bool, "Outbox activation committed without its reply")
            kill(importer_proc)
        _, importer = control(target_uri, target_binding, origin)
        expect(json.loads(ok(importer, path, json.loads(body)))["receiptId"], receipt_id)
        expect(target("SELECT resource_id,generation,physical_limit,continuation_reserve FROM nd_outbox_continuation_profile;"),
               f"{target_binding[0]}|{target_binding[1]}|5|2")
        expect(target("SELECT count(*) FROM nd_submission WHERE operation_id=:'id';", id=unspent_child), "0")
        expect(workflow(source_app, "beta", "redeem", parent=unspent_parent), (503, b"WRITER_UNAVAILABLE"))
        expect(workflow(target_app, "alpha", "redeem", parent=spent_parent), (200, spent_child.encode()))
        expect(workflow(target_app, "beta", "redeem", parent=unspent_parent), (200, unspent_child.encode()))
        expect(workflow(target_app, "beta", "redeem", parent=unspent_parent), (200, unspent_child.encode()))
        expect(workflow(target_app, "beta", "normal", key="still-capped"), (503, b"ADMISSION_REJECTED"))
        expect(target("SELECT count(*) FROM fixture_continuation_effect;"), "2")
        expect(source("SELECT count(*) FROM fixture_continuation_effect;"), "1")
        print("DC-18/DC-50 Outbox continuation move PASS: spent and unspent identities retain one writer and original replies")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

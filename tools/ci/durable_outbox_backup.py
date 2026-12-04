"""DC-21: restore a pre-ack Outbox backup without replaying its original envelope."""

import argparse
import json
import secrets
import subprocess
import tempfile
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import ROOT, database, expect, request, start, stop


QUARANTINE = ROOT / "neton-durable/sql/postgresql/backup/quarantine_restored_outbox.sql"
ENVELOPE = """SELECT row_to_json(o)::text FROM (
    SELECT message_id, namespace, tenant, caller_scope, operation_id, destination, target_id,
           subscription_version, operation_type, schema_version, kind, reply_mode, payload,
           accept_until, execute_until FROM nd_outbox WHERE operation_id=:'id'
) o;"""


def run(binary):
    with ExitStack() as stack:
        source_uri, source = stack.enter_context(database("outbox"))
        restored_uri, restored = stack.enter_context(database("outbox"))
        receiver_uri, receiver = stack.enter_context(database("receiver"))
        empty_uri, empty = stack.enter_context(database("receiver"))
        token = secrets.token_hex(32)
        _, receiver_port = start(stack, binary, "receiver", receiver_uri, token)
        _, empty_port = start(stack, binary, "receiver", empty_uri, token)
        submitter, port = start(stack, binary, "outbox", source_uri, token)
        deadline = int(source("SELECT extract(epoch FROM clock_timestamp())::bigint + 600;"))
        submission = json.dumps({"key": "before-backup", "payload": "7", "deadline": deadline})
        status, ref = request(port, "/outbox/submit", submission, token)
        expect(status, 200)
        operation = ref.decode()
        snapshot = json.loads(source(ENVELOPE, id=operation))
        expect(source("SELECT delivery_state, attempts FROM nd_outbox;"), "READY|0")
        stop(submitter)

        work = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        backup = work / "pre-ack.dump"
        restore_sql = work / "restore.sql"
        subprocess.run(["pg_dump", "--format=custom", "--file", backup, source_uri], check=True)

        sender, port = start(stack, binary, "outbox", source_uri, token, receiver_port, outbox_drain=True)
        status, receipt = request(port, "/outbox/await-relay", "", token)
        expect(status, 200)
        expect(source("SELECT delivery_state, attempts, receipt_id FROM nd_outbox;"),
               "HANDED_OFF|1|" + receipt.decode())
        expect(receiver("SELECT balance, applies FROM ledger;"), "7|1")
        expect(receiver("SELECT receipt_id::text FROM nd_dc03_inbox WHERE message_id=:'id';",
                        id=snapshot["message_id"]), receipt.decode())
        stop(sender)

        # The scratch target has the same fixture schema, so replace it atomically.
        subprocess.run(["pg_restore", "--clean", "--if-exists", "--no-owner", "--no-privileges",
                        "--file", restore_sql, backup], check=True)
        subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "--single-transaction",
                        "-d", restored_uri, "-f", restore_sql, "-f", QUARANTINE], check=True)
        expect(json.loads(restored(ENVELOPE, id=operation)), snapshot)
        expect(restored("SELECT generation, writable FROM nd_outbox_writer;"), "2|f")

        # Normal runtime must not remove the seal or reopen it as part of another cutover.
        reopen = subprocess.run(["psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-d", restored_uri,
                                 "-c", "UPDATE nd_outbox_writer SET writable=true"],
                                capture_output=True, text=True)
        assert reopen.returncode and "Restored Outbox writer is quarantined" in reopen.stderr, reopen.stderr

        # The peer has no dedupe record. A replay would apply the original effect again
        # there. Confirm the running worker reaches admission for both generations.
        for generation in (1, 2):
            worker, port = start(stack, binary, "outbox", restored_uri, token, empty_port, outbox_drain=True,
                                 outbox_binding=("outbox-fixture", generation))
            expect(request(port, "/outbox/await-poll", "", token), (200, b"POLLED"))
            expect(request(port, "/outbox/submit", submission, token)[0], 503)
            expect(worker.poll(), None)
            stop(worker)
            expect(restored("SELECT delivery_state, attempts, receipt_id IS NULL FROM nd_outbox;"), "READY|0|t")
        expect(empty("SELECT applies FROM ledger;"), "0")
        expect(empty("SELECT count(*) FROM nd_dc03_inbox;"), "0")
        expect(receiver("SELECT balance, applies FROM ledger;"), "7|1")
        print("DC-21 PASS: pre-ack Outbox restore stayed sealed; original envelope and independent receipt preserved")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    run(parser.parse_args().binary.resolve(strict=True))

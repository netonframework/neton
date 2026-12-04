"""DC-22: commit-order races between cancellation and a successful payment RESULT."""
import argparse
import json
import secrets
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import database, expect, hold_table, request, start, stop


def run(binary, cancel_first):
    with ExitStack() as stack:
        auth, operator = (secrets.token_hex(32) for _ in range(2))
        stock_db, stock_sql = stack.enter_context(database("stock"))
        payment_db, payment_sql = stack.enter_context(database("payment"))
        coordinator_db, ledger = stack.enter_context(database("coordinator"))
        _, stock = start(stack, binary, "stock", stock_db, auth)
        _, payment = start(stack, binary, "payment", payment_db, auth, control={"ACCEPT_PAYMENT": "1"})
        urls = {"stock": f"http://127.0.0.1:{stock}", "payment": f"http://127.0.0.1:{payment}"}

        def coordinator():
            return start(stack, binary, "coordinator", coordinator_db, auth, saga_urls=urls, operator=operator)

        proc, port = coordinator()

        def call(action, body, credential=auth):
            return request(port, f"/saga/{action}", body, credential)

        expiry = int(time.time()) + 3600
        start_body = f"cancel-final|1|{expiry}"
        status, start_receipt = call("start", start_body)
        expect(status, 200)
        saga = json.loads(start_receipt)["sagaId"]

        def wire(sql, label):
            return sql("SELECT wire FROM saga_queue WHERE message_id=:'id';", id=f"{saga}:{label}")

        def state():
            return ledger("SELECT state,version,cancel_requested FROM saga_state WHERE id=:'id';", id=saga)

        expect(call("dispatch", f"{saga}:reserve:command"), (200, b"HANDED_OFF"))
        expect(call("receive", wire(stock_sql, "reserve:result"))[0], 200)
        expect(call("dispatch", f"{saga}:charge:command"), (200, b"HANDED_OFF"))
        expect(state(), "CHARGING|1|f")
        charge = wire(ledger, "charge:command")
        status, raw_outcome = request(payment, "/saga/outcome", charge, auth)
        expect(status, 200)
        payment_outcome = json.loads(raw_outcome)
        result = payment_outcome["resultWire"]
        expect(json.loads(result)["result"], "ok")
        expect(result, wire(payment_sql, "charge:result"))
        expect(payment_sql("SELECT count(*) FROM payment_decision;"), "1")
        cancel = f"{saga}|cancel-final-command|1|customer asked to cancel"

        # The first request holds the Saga row after its update, but cannot commit.
        # The second must actually queue behind it before we release the SQL barrier.
        ledger("""
            CREATE TABLE command_commit_gate (id text);
            CREATE FUNCTION saga_final_gate() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO command_commit_gate VALUES (NEW.id);
                RETURN NEW;
            END; $$;
            CREATE TRIGGER saga_final_gate AFTER UPDATE ON saga_state
                FOR EACH ROW EXECUTE FUNCTION saga_final_gate();
        """)
        cancel_call = ("cancel", cancel, operator)
        result_call = ("receive", result, auth)
        first, second = (cancel_call, result_call) if cancel_first else (result_call, cancel_call)
        with ThreadPoolExecutor(max_workers=2) as workers:
            with hold_table(ledger, "command_commit_gate") as waiting:
                winner = workers.submit(call, *first)
                waiting(1)
                loser = workers.submit(call, *second)
                waiting(2)
                expect(state(), "CHARGING|1|f")
                expect(ledger("SELECT count(*) FROM saga_late_result;"), "0")
                expect(ledger("SELECT count(*) FROM nd_management_audit;"), "0")
                expect(ledger("SELECT count(*) FROM nd_dc03_inbox WHERE message_id=:'id';",
                              id=f"{saga}:charge:result"), "0")
            first_reply, second_reply = winner.result(), loser.result()

        cancel_reply, result_reply = (first_reply, second_reply) if cancel_first else (second_reply, first_reply)
        expect(cancel_reply[0], 200 if cancel_first else 409)
        expect(json.loads(cancel_reply[1])["decision"], "APPLIED" if cancel_first else "CONFLICT")
        expect(result_reply[0], 200)
        final_state = "NEEDS_ATTENTION|3|t" if cancel_first else "SUCCEEDED|2|f"
        expect(state(), final_state)
        expect(ledger("SELECT count(*) FROM command_commit_gate;"), "2" if cancel_first else "1")
        expect(ledger("SELECT count(*) FROM nd_management_audit;"), "1")
        expect(ledger("SELECT wire FROM saga_late_result WHERE saga_id=:'id' AND consumed;", id=saga),
               result if cancel_first else "")
        expect(ledger("SELECT count(*) FROM saga_queue WHERE message_id LIKE :'id'||':release:%';", id=saga), "0")

        stop(proc)
        _, port = coordinator()
        expect(call("start-status", "cancel-final"), (200, start_receipt))
        expect(call("cancel-status", cancel, operator), cancel_reply)
        expect(call("cancel", cancel, operator), cancel_reply)
        expect(call("receive", result), result_reply)
        expect(call("reconcile", "", operator), (200, b"IDLE"))
        expect(call("dispatch", f"{saga}:release:command"), (200, b"IDLE"))
        expect(state(), final_state)
        status, replay = request(payment, "/saga/receive", charge, auth)
        expect(status, 200)
        expect(json.loads(replay), payment_outcome["receipt"])
        expect(payment_sql("SELECT count(*) FROM payment_decision;"), "1")
        expect(stock_sql("SELECT reserved,releases FROM reservation WHERE saga_id=:'id';", id=saga), "t|0")
        expect(ledger("SELECT count(*) FROM saga_late_result;"), "1" if cancel_first else "0")
        expect(ledger("SELECT count(*) FROM nd_management_audit;"), "1")
        print(f"DC-22 PASS: {'cancellation' if cancel_first else 'successful result'} committed first")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    binary = parser.parse_args().binary.resolve(strict=True)
    for cancel_first in (True, False):
        run(binary, cancel_first)

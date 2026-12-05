"""DC-10: an unavailable handler never substitutes the deployed checkout version."""
import argparse
from contextlib import ExitStack
import json
from pathlib import Path
import secrets

from durable_dc03 import database, expect, request, start


def run(binary):
    with ExitStack() as stack:
        auth, operator = secrets.token_hex(32), secrets.token_hex(32)
        uri, coordinator = stack.enter_context(database("coordinator"))
        stock_uri, stock = stack.enter_context(database("stock"))
        payment_uri, payment = stack.enter_context(database("payment"))
        expiry = int(coordinator("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+3600;"))
        both = {"HANDLER_VERSIONS": "1,2"}
        _, stock_port = start(stack, binary, "stock", stock_uri, auth, control=both)
        _, payment_port = start(stack, binary, "payment", payment_uri, auth, control=both)
        urls = {role: f"http://127.0.0.1:{port}" for role, port in
                (("stock", stock_port), ("payment", payment_port))}

        def boot(versions):
            return start(stack, binary, "coordinator", uri, auth, saga_urls=urls, operator=operator,
                         control={"HANDLER_VERSIONS": versions})

        def call(port, operation, body=""):
            return request(port, f"/saga/{operation}", body, auth)

        def manage(port, operation, body=""):
            return request(port, f"/saga/{operation}", body, operator)

        def start_checkout(port, key, version):
            status, body = call(port, "start", f"{key}|{version}|{expiry}")
            expect(status, 200)
            receipt = json.loads(body)
            expect(receipt["flowVersion"], version)
            return receipt["sagaId"], body

        def wire(sql, message):
            value = sql("SELECT wire FROM saga_queue WHERE message_id=:'message';", message=message)
            if not value:
                raise AssertionError(f"{message} has no durable wire")
            return value

        def state(saga):
            return coordinator("SELECT state,version FROM saga_state WHERE id=:'saga';", saga=saga)

        def stop(process):
            process.kill()
            process.wait(timeout=5)

        def prepare_timer(port, version):
            saga, _ = start_checkout(port, f"dc10-timer-v{version}", version)
            expect(call(port, "dispatch", f"{saga}:reserve:command"), (200, b"HANDED_OFF"))
            cancel = f"{saga}|dc10-timer-cancel-v{version}|0|reconcile original reserve"
            expect(manage(port, "cancel", cancel)[0], 200)
            expect(coordinator("UPDATE nd_timer SET due_ms=:'due' WHERE slot=:'id'||':reserve' RETURNING state;",
                               due=version, id=saga), "SCHEDULED")
            return saga

        def timer(saga):
            return coordinator("SELECT state,token IS NULL FROM nd_timer WHERE slot=:'id'||':reserve';", id=saga)

        original, port = boot("1")
        pending, original_receipt = start_checkout(port, "dc10-original", 1)
        waiting, waiting_receipt = start_checkout(port, "dc10-result-in-flight", 1)
        pending_key = f"{pending}:reserve:command"
        original_wire = wire(coordinator, pending_key)
        expect(call(port, "dispatch", f"{waiting}:reserve:command"), (200, b"HANDED_OFF"))
        old_result = wire(stock, f"{waiting}:reserve:result")
        v1_timer = prepare_timer(port, 1)
        stop(original)

        replacement, port = boot("2")
        expect(call(port, "start-status", "dc10-original"), (200, original_receipt))
        expect(call(port, "start", f"dc10-original|1|{expiry}"), (200, original_receipt))
        expect(call(port, "dispatch"), (200, b"IDLE"))
        expect(call(port, "dispatch", pending_key), (200, b"HANDLER_UNAVAILABLE"))
        expect(call(port, "receive", old_result), (503, b"HANDLER_UNAVAILABLE"))
        expect(state(pending), "RESERVING|0")
        expect(state(waiting), "RESERVING|0")
        expect(coordinator("SELECT attempted,receipt IS NULL FROM saga_queue WHERE message_id=:'key';",
                           key=pending_key), "f|t")
        expect(coordinator("SELECT count(*) FROM nd_dc03_inbox;"), "0")
        expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=pending), "0")
        expect(wire(coordinator, pending_key), original_wire)

        current, _ = start_checkout(port, "dc10-current", 2)
        v2_command = wire(coordinator, f"{current}:reserve:command")
        expect(json.loads(v2_command)["flowVersion"], 2)
        expect(call(port, "dispatch"), (200, b"HANDED_OFF"))
        v2_result = wire(stock, f"{current}:reserve:result")
        expect(json.loads(v2_result)["flowVersion"], 2)
        expect(call(port, "receive", v2_result)[0], 200)
        expect(state(current), "CHARGING|1")
        v2_timer = prepare_timer(port, 2)
        expect(manage(port, "reconcile"), (200, b"RECONCILED"))
        expect(timer(v1_timer), "SCHEDULED|t")
        expect(timer(v2_timer), "FIRED|t")
        expect(state(v2_timer), "COMPENSATING|2")
        stop(replacement)

        _, port = boot("1,2")
        expect(manage(port, "reconcile"), (200, b"RECONCILED"))
        expect(timer(v1_timer), "FIRED|t")
        expect(state(v1_timer), "COMPENSATING|2")
        expect(call(port, "start-status", "dc10-original"), (200, original_receipt))
        expect(call(port, "start-status", "dc10-result-in-flight"), (200, waiting_receipt))
        expect(call(port, "dispatch", pending_key), (200, b"HANDED_OFF"))
        expect(call(port, "dispatch", pending_key), (200, b"HANDED_OFF"))
        original_result = wire(stock, f"{pending}:reserve:result")
        for saga, result in ((pending, original_result), (waiting, old_result)):
            reply = call(port, "receive", result)
            expect(reply[0], 200)
            expect(call(port, "receive", result), reply)
            expect(state(saga), "CHARGING|1")
            expect(json.loads(wire(coordinator, f"{saga}:charge:command")).get("flowVersion", 1), 1)
            expect(stock("SELECT count(*) FROM reservation WHERE saga_id=:'id';", id=saga), "1")
        expect(wire(coordinator, pending_key), original_wire)
        print("DC-10 PASS: missing v1 never dispatches or applies a result; v2 advances; v1 resumes by the original keys")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=lambda value: str(Path(value).resolve()))
    run(parser.parse_args().binary)

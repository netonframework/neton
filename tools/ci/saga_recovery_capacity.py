"""DC-18 checkout: real HTTP and PostgreSQL, finite pending-row capacity."""
import argparse
from contextlib import ExitStack
import json
from pathlib import Path
import secrets
import subprocess

from durable_dc03 import database, expect, request, start


def process_log(pid):
    cwd = Path(f"/proc/{pid}/cwd")
    if not cwd.exists():
        lines = subprocess.check_output(["lsof", "-a", "-p", str(pid), "-d", "cwd", "-Fn"], text=True).splitlines()
        cwd = Path(next(line[1:] for line in lines if line.startswith("n")))
    return (cwd / "process.log").read_text()


def run(binary):
    with ExitStack() as stack:
        auth, operator = secrets.token_hex(32), secrets.token_hex(32)
        uri, coordinator = stack.enter_context(database("coordinator"))
        stock_uri, stock = stack.enter_context(database("stock"))
        payment_uri, payment = stack.enter_context(database("payment"))
        expiry = coordinator("SELECT floor(extract(epoch FROM clock_timestamp()))::bigint+3600")
        _, stock_port = start(stack, binary, "stock", stock_uri, auth)
        _, payment_port = start(stack, binary, "payment", payment_uri, auth)
        proc, port = start(stack, binary, "coordinator", uri, auth, operator=operator,
                           saga_urls={"stock": f"http://127.0.0.1:{stock_port}",
                                      "payment": f"http://127.0.0.1:{payment_port}"},
                           control={"QUEUE_BOUND": "3", "RECOVERY_RESERVE": "1"})

        def call(operation, body="", token=auth):
            return request(port, f"/saga/{operation}", body, token)

        def begin(key):
            status, body = call("start", f"{key}|1|{expiry}")
            expect(status, 200)
            return json.loads(body)["sagaId"]

        def send(key=""):
            expect(call("dispatch", key), (200, b"HANDED_OFF"))

        def wire(store, key):
            data = store("SELECT wire FROM saga_queue WHERE message_id=:'key'", key=key)
            assert data, key
            return data

        def pending():
            return coordinator("SELECT count(*) FROM saga_queue WHERE receipt IS NULL")

        def state(saga):
            return coordinator("SELECT state,version FROM saga_state WHERE id=:'saga'", saga=saga)

        def handed_off(key):
            return coordinator("SELECT receipt IS NOT NULL FROM saga_queue WHERE message_id=:'key'", key=key)

        # Prepare three in-flight workflows using actual participant decisions.
        charging = begin("dc18-payment")
        expect(call("start", f"dc18-blocked|1|{expiry}")[0], 503)
        expect(call("start-status", "dc18-blocked")[0], 404)
        expect(pending(), "1")
        send(f"{charging}:reserve:command")
        expect(call("receive", wire(stock, f"{charging}:reserve:result"))[0], 200)
        send(f"{charging}:charge:command")
        declined = wire(payment, f"{charging}:charge:result")
        cancellation = begin("dc18-compensation")
        send(f"{cancellation}:reserve:command")
        expect(call("cancel", f"{cancellation}|dc18-cancel|0|cancel in flight", operator)[0], 200)
        continuing = begin("dc18-continuation")
        send(f"{continuing}:reserve:command")

        # Saturate normal admission, then prove both kinds of recovery can commit.
        normal = begin("dc18-normal")
        expect(call("start", f"dc18-blocked|1|{expiry}")[0], 503)
        expect(call("receive", wire(stock, f"{cancellation}:reserve:result"))[0], 200)
        expect(state(cancellation), "COMPENSATING|2")
        expect(call("receive", wire(stock, f"{continuing}:reserve:result"))[0], 200)
        expect(state(continuing), "CHARGING|1")
        expect(pending(), "3")
        before = coordinator("SELECT count(*) FROM nd_dc03_inbox")
        expect(call("receive", declined), (503, b"RECOVERY_QUEUE_PAUSED:PHYSICAL_BOUND"))
        expect(coordinator("SELECT count(*) FROM nd_dc03_inbox"), before)
        expect(state(charging), "CHARGING|1")
        expect(pending(), "3")
        # All subsequent calls are barriers on committed state, not sleeps.
        send()
        expect(handed_off(f"{normal}:reserve:command"), "t")
        send()
        expect(handed_off(f"{cancellation}:release:command"), "t")
        send()
        expect(handed_off(f"{continuing}:charge:command"), "t")
        assert "DC18_QUEUE_PAUSED reason=PHYSICAL_BOUND role=coordinator lane=COMPENSATION maxPending=3" in process_log(proc.pid)

        accepted = call("receive", declined)
        expect(accepted[0], 200)
        expect(call("receive", declined), accepted)
        expect(state(charging), "COMPENSATING|2")
        send(f"{charging}:release:command")
        for saga in (charging, cancellation):
            expect(stock("SELECT releases FROM reservation WHERE saga_id=:'saga'", saga=saga), "1")
        print("DC-18 checkout PASS: reserved recovery, fair draining, explicit full alarm and same-key retry")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=lambda value: str(Path(value).resolve()))
    run(parser.parse_args().binary)

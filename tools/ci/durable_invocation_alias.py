"""DC-25: distinct HTTP messages for one invocation cannot repeat a committed effect."""

import hashlib
import json
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path

from durable_dc03 import database, expect, hold_table, request, start, stop


def main(binary):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("receiver"))
        token = uuid.uuid4().hex
        endpoints = [start(stack, binary, "receiver", uri, token) for _ in range(2)]
        identity = {"protocolVersion": 1, "namespace": "dc03", "tenant": "local", "source": "orders",
                    "target": "ledger", "invocationId": uuid.uuid4().hex,
                    "requestDigest": hashlib.sha256(b"credit:v1:7").hexdigest()}
        deadline = int(time.time()) + 600
        messages = [{"identity": dict(identity, messageId=uuid.uuid4().hex), "amount": 7,
                     "expiresAt": deadline} for _ in range(2)]

        def send(port, msg, route="receive"):
            return request(port, "/" + route, json.dumps(msg), token)

        with ThreadPoolExecutor(2) as pool:
            with hold_table(sql, "nd_dc03_inbox") as wait_for:
                jobs = [pool.submit(send, port, msg) for (_, port), msg in zip(endpoints, messages)]
                wait_for(2)
            results = [job.result() for job in jobs]

        receipts = []
        for (status, body), msg in zip(results, messages):
            expect(status, 200)
            receipt = json.loads(body)
            expect(receipt["identity"], msg["identity"])
            expect(receipt["state"], "SUCCEEDED")
            receipts.append(receipt["receiptId"])
        expect(len(set(receipts)), 2)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        expect(sql("SELECT count(*),count(*) FILTER (WHERE is_alias IS NULL) FROM nd_dc03_inbox;"), "2|1")

        mismatch = {"identity": dict(identity, messageId=uuid.uuid4().hex,
                                     requestDigest=hashlib.sha256(b"credit:v1:9").hexdigest()),
                    "amount": 9, "expiresAt": messages[0]["expiresAt"]}
        expect(send(endpoints[0][1], mismatch), (409, b"ID_CONFLICT"))
        for proc, _ in endpoints:
            stop(proc)
        _, port = start(stack, binary, "receiver", uri, token)
        for msg, result in zip(messages, results):
            expect(send(port, msg, "lookup"), result)
            expect(send(port, msg), result)
        expect(sql("SELECT balance,applies FROM ledger;"), "7|1")
        print("DC-25: parallel message aliases, exact receipt identity, conflict and restart lookup passed")


if __name__ == "__main__":
    main(str(Path(sys.argv[1]).resolve()))

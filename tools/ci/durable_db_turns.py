"""DC-45: observe a disposable local PostgreSQL instance outside the latency run."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
import os
import secrets
import select
import socket
import socketserver
import sys
import threading
import time
from unittest.mock import patch

from durable_dc03 import ROOT, database, expect, request, start


class _Counter(socketserver.ThreadingTCPServer):
    # The default backlog of five can reset connections during the 16-way pool burst.
    request_queue_size = 32

    def __init__(self):
        super().__init__(("127.0.0.1", 0), _Connection)
        self.lock = threading.Lock()
        self.turns = self.cycles = self.sessions = 0
        self.failed = False

    def snapshot(self):
        with self.lock:
            if self.failed:
                raise AssertionError("incomplete PostgreSQL observation")
            return self.sessions, self.turns, self.cycles

    def settled_snapshot(self):
        # Returning HTTP can precede the pool's release round trip. Attribute it to
        # the request that just finished, never to the next sample. Not a latency run.
        deadline = time.monotonic() + 2
        previous = self.snapshot()
        while time.monotonic() < deadline:
            time.sleep(.02)
            current = self.snapshot()
            if previous == current and current[1] == current[2]:
                return current
            previous = current
        raise AssertionError(f"PostgreSQL protocol did not settle: {previous}")

    def handle_error(self, request, client_address):
        with self.lock:
            self.failed = True


class _Connection(socketserver.BaseRequestHandler):
    def handle(self):
        # Only server frame headers are needed. Skip bodies, including row values.
        header = bytearray()
        remaining = 0
        ready = pending = False
        with socket.create_connection(("127.0.0.1", int(os.environ["PGPORT"])), timeout=10) as pg:
            client = self.request
            for sock in (client, pg):
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.settimeout(10)
            while True:
                readable, _, _ = select.select([pg, client], [], [], 30)
                if not readable:
                    raise TimeoutError("idle fixture")
                for sock in readable:
                    data = sock.recv(65536)
                    if not data:
                        return
                    if sock is client:
                        pending = ready
                        pg.sendall(data)
                        continue
                    # One turn per client-to-server burst followed by a reply,
                    # not per packet or SQL statement. Count ReadyForQuery separately.
                    turns, cycles, sessions = int(pending), 0, 0
                    pending = False
                    pos = 0
                    while pos < len(data):
                        if remaining:
                            size = min(len(data) - pos, remaining)
                            remaining -= size
                            pos += size
                            continue
                        if not ready and not header and data[pos] == ord("N"):
                            pos += 1  # scratch server declines SSL/GSS negotiation
                            continue
                        size = min(5 - len(header), len(data) - pos)
                        header.extend(data[pos:pos + size])
                        pos += size
                        if len(header) == 5:
                            remaining = int.from_bytes(header[1:], "big") - 4
                            if remaining < 0:
                                raise ValueError("invalid server frame")
                            if header[0] == ord("Z"):
                                expect(remaining, 1)
                                if ready:
                                    cycles += 1
                                else:
                                    sessions += 1
                                    ready = True
                            header.clear()
                    with self.server.lock:
                        self.server.turns += turns
                        self.server.cycles += cycles
                        self.server.sessions += sessions
                    client.sendall(data)


def observe(binary, *, installed=True, shared=False):
    with ExitStack() as stack:
        uri, sql = stack.enter_context(database("outbox" if installed else "empty_restore"))
        if not installed:
            sql("CREATE TABLE outbox_fixture_business (submission_key text PRIMARY KEY);")
        if shared:
            sql((ROOT / "neton-durable/sql/postgresql/V079__outbox_submission_slots.sql").read_text())
        counter = stack.enter_context(_Counter())
        thread = threading.Thread(target=counter.serve_forever, args=(.05,))
        thread.start()
        stack.callback(thread.join)
        stack.callback(counter.shutdown)
        address = "@127.0.0.1:" + os.environ["PGPORT"] + "/"
        expect(uri.count(address), 1)
        auth = secrets.token_hex(32)
        proxy_uri = uri.replace(address, f"@127.0.0.1:{counter.server_address[1]}/")
        with patch.dict(os.environ, DC03_COST_BASELINE="0" if installed else "1", DC03_POOL_SAMPLE="1"):
            _, port = start(stack, binary, "outbox", proxy_uri, auth)
        deadline = int(time.time()) + 600
        receipts = {}
        receipt_lock = threading.Lock()

        def invoke(route, key):
            body = dict(operationId=operation) if route == "status" else dict(key=key, payload="7", deadline=deadline)
            status, raw = request(port, "/outbox/" + route, json.dumps(body), auth)
            expect(status, 200)
            value = raw.decode()
            if route == "plain":
                expect(value, key)
            elif route == "status":
                expect(json.loads(value)["view"]["operationId"], operation)
            else:
                ids = json.loads(value) if route.startswith("batch") else [value]
                expect(len(set(ids)), 8 if route.startswith("batch") else 1)
                with receipt_lock:
                    for index, receipt in enumerate(ids):
                        original = key if len(ids) == 1 else f"{key}-{index}"
                        if original in receipts:
                            raise AssertionError("duplicate measured key")
                        receipts[original] = receipt
            return value

        operation = invoke("submit", "seed") if installed else None
        results = {}
        for route in (("plain", "status", "join", "batch", "batch-join") if installed else ("plain",)):
            # Prepared statements are connection-local. A seeded Outbox can have
            # more than one session before the first serial request.
            before = counter.settled_snapshot()
            warm = []
            for index in range(max(1, before[0])):
                invoke(route, f"{route}-warm-{index}")
                after = counter.settled_snapshot()
                warm.append((after[1] - before[1], after[2] - before[2]))
                before = after
            samples = []
            for i in range(4):
                key = f"{route}-{i}"
                invoke(route, key)
                after = counter.settled_snapshot()
                expect(after[0], before[0])
                turns, cycles = after[1] - before[1], after[2] - before[2]
                if min(turns, cycles) < 1:
                    raise AssertionError((route, turns, cycles))
                expect(turns, cycles)
                samples.append((turns, cycles))
                before = after
            results[route] = samples
            print(json.dumps(dict(profile=route if installed else "no-schema", slotAdmission=shared,
                                  warmTurnAndReadyCounts=warm, serialTurnAndReadyCounts=samples)), flush=True)

        # Keep concurrent connection creation out of the serial baseline. Count
        # each stream separately, not global switches between unrelated sockets.
        with ThreadPoolExecutor(16) as workers:
            for route in results:
                before = counter.snapshot()
                list(workers.map(lambda i: invoke(route, f"parallel-{route}-{i}"), range(32)))
                after = counter.settled_snapshot()
                turns, cycles = after[1] - before[1], after[2] - before[2]
                expect(turns, cycles)
                if turns < 32:
                    raise AssertionError((route, turns))
                print(json.dumps(dict(profile=route if installed else "no-schema", slotAdmission=shared,
                                      requests=32, concurrency=16, newSessions=after[0] - before[0],
                                      dbTurns=turns, readyForQuery=cycles)), flush=True)
        if installed:
            rows = sql("""
                SELECT s.submission_key,o.operation_id FROM nd_submission s
                JOIN nd_outbox o USING(namespace,tenant,caller_scope,operation_id)
                WHERE o.payload='7' AND o.delivery_state='READY';
            """)
            expect(len(rows.splitlines()), len(receipts))
            expect(dict(row.split("|") for row in rows.splitlines()), receipts)
        return results


def _check_event_turns(measured, baseline, shared):
    # Pre-3599c162 macOS: 5 plain, 7 status, 13 JOIN, 34 for either batch.
    # Normalize Linux connection overhead against the independent plain write,
    # never against JOIN itself: SAVEPOINT/RELEASE must not inflate the budget.
    plain = min(turns for turns, _ in baseline["plain"])
    if sys.platform == "darwin":
        plain = min(plain, 5)
    for route, extra in (("plain", 0), ("status", 2), ("join", 8), ("batch", 29), ("batch-join", 29)):
        limit = plain + extra
        for index, (turns, cycles) in enumerate(measured[route], 1):
            if turns > limit or cycles > limit:
                raise AssertionError(f"serial EVENT {route} slotAdmission={shared} sample={index}: "
                                     f"turns={turns} readyForQuery={cycles} limit={limit} plain={plain}")


def compare_turns(binary):
    baseline = observe(binary, installed=False)
    for shared in (False, True):
        measured = observe(binary, shared=shared)
        expect(measured["plain"], baseline["plain"])
        expect(measured["batch"], measured["batch-join"])
        _check_event_turns(measured, baseline, shared)

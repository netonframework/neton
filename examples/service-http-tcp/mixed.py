"""Loopback release probe. Use --mixed with -Pservice.websocket=true and websockets 14.1."""
import argparse
import base64
import hashlib
import http.client
import json
import math
import os
import platform
import socket
import subprocess
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path

from smoke import configure, exercise, frame, receive


def check(condition, detail):
    if not condition:
        raise RuntimeError(detail)


def resources(pid):
    rss = int(subprocess.check_output(["ps", "-o", "rss=", "-p", str(pid)]))
    if platform.system() == "Linux":
        count = len(list(Path(f"/proc/{pid}/fd").iterdir()))
    else:
        files = subprocess.check_output(["lsof", "-nP", "-p", str(pid), "-Ff"], text=True)
        count = sum(line.startswith("f") and line[1:].isdigit() for line in files.splitlines())
    check(count > 0 and rss > 0, "missing process metrics")
    return dict(rss_kib=rss, fd=count)


def websocket(web):
    from websockets.sync.client import connect
    return connect(f"ws://{web[0]}:{web[1]}/probe/status", compression=None,
                   max_queue=128, open_timeout=3, close_timeout=2)


def sample(web, tcp, protocols, count):
    barrier = threading.Barrier(len(protocols), timeout=6)

    def worker(kind):
        if kind == "http":
            client = http.client.HTTPConnection(*web, timeout=3)

            def request():
                client.request("GET", "/status")
                response = client.getresponse()
                body = json.loads(response.read())
                check(response.status == 200 and body["code"] == 0, body)
                return body["data"]
        elif kind == "tcp":
            client = socket.create_connection(tcp, timeout=3)

            def request():
                client.sendall(frame("GET"))
                return receive(client)
        else:
            client = websocket(web)

            def request():
                client.send("GET")
                return client.recv(timeout=3)

        with closing(client):
            if kind == "tcp":
                client.sendall(frame("HELLO"))
                check(receive(client) == "OK", "handshake")
            barrier.wait()
            started = time.monotonic()
            times = []
            for _ in range(count):
                before = time.monotonic_ns()
                reply = request()
                check(reply == "empty", (kind, reply))
                times.append(time.monotonic_ns() - before)
            elapsed = time.monotonic() - started
            p99 = sorted(times)[math.ceil(count * .99) - 1] / 1e6
            check(p99 < 250, (kind, p99))
            return dict(n=count, rps=round(count / elapsed), p99_ms=round(p99, 3))

    with ThreadPoolExecutor(len(protocols)) as pool:
        return dict(zip(protocols, pool.map(worker, protocols)))


def pressure(web, tcp, protocols, pid):
    # No background reader on this connection. A small TCP window forces a blocked write.
    with websocket(web) as monitor:
        def progress():
            monitor.send("PROGRESS")
            return int(monitor.recv(timeout=2))

        before = resources(pid)
        with socket.socket() as slow:
            slow.settimeout(3)
            slow.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
            slow.connect(web)
            key = base64.b64encode(os.urandom(16)).decode()
            slow.sendall((f"GET /probe/status HTTP/1.1\r\nHost: {web[0]}:{web[1]}\r\n"
                          "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                          f"Sec-WebSocket-Key: {key}\r\n\r\n").encode())
            with slow.makefile("rb") as stream:
                check(stream.readline().startswith(b"HTTP/1.1 101 "), "upgrade failed")
                while True:
                    line = stream.readline()
                    check(line, "truncated upgrade")
                    if line == b"\r\n":
                        break
            mask = os.urandom(4)
            slow.sendall(b"\x81\x84" + mask + bytes(a ^ b for a, b in zip(mask, b"SLOW")))
            deadline = time.monotonic() + 4
            sent = progress()
            while time.monotonic() < deadline:
                time.sleep(.25)
                current = progress()
                if 0 < current == sent < 4096:
                    break
                sent = current
            else:
                raise TimeoutError(f"no blocked sender, progress={sent}")
            for _ in range(4):
                sample(web, tcp, protocols, 250)
                time.sleep(.5)
                check(progress() == sent, "sender did not stay blocked")
                check(resources(pid)["rss_kib"] <= before["rss_kib"] + 32768, "pressure RSS")
        deadline = time.monotonic() + 5
        while progress() != -1:
            check(time.monotonic() < deadline, "blocked sender leaked")
            time.sleep(.05)
        print("pressure PASS", sent, "frames before blocking")


def probe(binary, cwd, mixed, seconds):
    tcp, web = configure(cwd)
    print(json.dumps(dict(platform=platform.platform(), size=binary.stat().st_size,
                          sha256=hashlib.sha256(binary.read_bytes()).hexdigest(), mixed=mixed)))
    with open(os.devnull, "wb") as log:
        process = subprocess.Popen([binary, "serve"], cwd=cwd, stdout=log, stderr=log)
        try:
            for _ in range(200):
                check(process.poll() is None, "early exit")
                try:
                    with socket.create_connection(web, timeout=1):
                        break
                except ConnectionRefusedError:
                    time.sleep(.025)
            else:
                raise TimeoutError("server readiness")
            protocols = ["http", "tcp"] + (["ws"] if mixed else [])
            sample(web, tcp, protocols, 100)
            initial = resources(process.pid)
            started = time.monotonic()
            while True:
                paired = sample(web, tcp, ["http", "tcp"], 500)
                concurrent = sample(web, tcp, protocols, 500)
                current = resources(process.pid)
                elapsed = time.monotonic() - started
                print(json.dumps(dict(seconds=round(elapsed, 2), initial=initial, current=current,
                                      paired=paired, concurrent=concurrent)), flush=True)
                check(current["rss_kib"] <= initial["rss_kib"] + 65536, current)
                check(current["fd"] <= initial["fd"] + 8, current)
                if elapsed >= seconds:
                    break
                time.sleep(min(1, seconds - elapsed))
            if mixed:
                pressure(web, tcp, protocols, process.pid)
                with socket.create_connection(tcp, timeout=3) as partial:
                    partial.sendall(b"\x00")
                print("recovered", sample(web, tcp, protocols, 250))
            final = resources(process.pid)
            check(final["fd"] <= initial["fd"] + 8, final)
            print("before overload", final)
            exercise(process, tcp, web, None, 0)
            for address in (tcp, web):
                with socket.socket() as listener:
                    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                    listener.bind(address)
            print("PASS: overload, drain and port reuse")
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("binary", type=Path)
    parser.add_argument("--mixed", action="store_true")
    parser.add_argument("--seconds", type=int, default=10)
    args = parser.parse_args()
    if args.seconds <= 0 or not __debug__:
        parser.error("positive duration and enabled smoke assertions required")
    with tempfile.TemporaryDirectory() as directory:
        probe(args.binary.resolve(strict=True), Path(directory), args.mixed, args.seconds)

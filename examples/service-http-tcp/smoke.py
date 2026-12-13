"""Run against a local Native executable. Uses two ephemeral loopback ports."""
import http.client
import json
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


def frame(text):
    data = text.encode()
    return struct.pack(">H", len(data)) + data


def receive(sock):
    def read(size):
        buf = bytearray()
        while len(buf) < size:
            chunk = sock.recv(size - len(buf))
            if not chunk:
                raise EOFError("truncated response")
            buf.extend(chunk)
        return bytes(buf)
    return read(struct.unpack(">H", read(2))[0]).decode()


def exercise(process, tcp, web):
    def connect():
        return socket.create_connection(tcp, timeout=5)

    def status():
        conn = http.client.HTTPConnection(*web, timeout=5)
        try:
            conn.request("GET", "/status")
            response = conn.getresponse()
            body = response.read().decode()
            assert response.status == 200, (response.status, body)
            envelope = json.loads(body)
            assert envelope["code"] == 0, body
            return envelope["data"]
        finally:
            conn.close()

    for _ in range(200):
        assert process.poll() is None, process.returncode
        try:
            with connect():
                assert status() == "empty"
            break
        except ConnectionRefusedError:
            time.sleep(.025)
    else:
        raise TimeoutError("listeners did not start")

    with connect() as client:
        hello = frame("HELLO")
        client.sendall(hello[:1])
        time.sleep(.01)
        client.sendall(hello[1:] + frame("SET neton") + frame("GET"))
        assert [receive(client) for _ in range(3)] == ["OK", "OK", "neton"]
        assert status() == "neton"
        with connect() as other:
            other.sendall(frame("GET"))
            assert receive(other) == "LOGIN_REQUIRED"
            other.sendall(struct.pack(">H", 4097))
            assert other.recv(1) == b""
        client.sendall(frame("GET"))
        assert receive(client) == "neton"

    count = 48
    barrier = threading.Barrier(count, timeout=8)

    def sample(_):
        with connect() as client:
            client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            barrier.wait()
            client.sendall(frame("HELLO"))
            reply = receive(client)
            for _ in range(100):
                if reply != "BUSY":
                    break
                time.sleep(.01)
                client.sendall(frame("HELLO"))
                reply = receive(client)
            assert reply == "OK"
            times = []
            busy = 0
            for _ in range(50):
                start = time.monotonic_ns()
                client.sendall(frame("GET"))
                reply = receive(client)
                assert reply in ("neton", "BUSY"), reply
                if reply == "BUSY":
                    busy += 1
                else:
                    times.append((time.monotonic_ns() - start) / 1e6)
            return times, busy

    def rss():
        return int(subprocess.check_output(["ps", "-o", "rss=", "-p", str(process.pid)]))

    before = rss()
    with ThreadPoolExecutor(count) as pool:
        samples = list(pool.map(sample, range(count)))
    times = sorted(t for batch, _ in samples for t in batch)
    assert times
    print("clients=%d ok=%d busy=%d p50=%.3fms p99=%.3fms rssKiB=%d->%d" %
          (count, len(times), sum(n for _, n in samples), times[len(times)//2],
           times[len(times)*99//100], before, rss()))
    with connect() as idle:
        idle.sendall(frame("HELLO") + frame("GET"))
        assert [receive(idle), receive(idle)] == ["OK", "neton"]
        idle.sendall(b"\0")
        process.terminate()
        assert process.wait(timeout=8) == 0
        assert idle.recv(1) == b""


def main(binary, cwd):
    with socket.socket() as a, socket.socket() as b:
        for sock in (a, b):
            sock.bind(("127.0.0.1", 0))
        tcp, web = a.getsockname(), b.getsockname()
    (cwd / "config").mkdir()
    (cwd / "config/demo.conf").write_text(f"port = {tcp[1]}\nmaxInFlight = 2\nqueueCapacity = 1\n")
    (cwd / "config/application.conf").write_text(f'[server]\nhost = "127.0.0.1"\nport = {web[1]}\n')
    process = subprocess.Popen([str(binary)], cwd=cwd)
    try:
        exercise(process, tcp, web)
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
    for address in (tcp, web):
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(address)
    print("HTTP + TCP smoke passed")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        main(Path(sys.argv[1]).resolve(), Path(directory))

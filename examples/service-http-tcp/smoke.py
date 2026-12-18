"""Run against a local Native executable. Uses two ephemeral loopback ports."""
import argparse
import http.client
import json
import socket
import struct
import subprocess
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


def exercise(process, tcp, web, redis, seconds):
    def connect():
        return socket.create_connection(tcp, timeout=5)

    def status(path="/status", allow_busy=False):
        conn = http.client.HTTPConnection(*web, timeout=5)
        try:
            conn.request("GET", path)
            response = conn.getresponse()
            body = response.read().decode()
            if allow_busy and response.status == 503:
                return None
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
        client.sendall(frame("SET ") + frame("GET"))
        assert [receive(client), receive(client)] == ["EMPTY", "neton"]
        assert status() == "neton"
        if redis:
            with socket.create_connection(redis, 3) as peer:
                peer.sendall(b"GET fixture:status\r\nDEL fixture:status\r\n")
                reader = peer.makefile("rb")
                assert reader.readline() == b"$5\r\n"
                assert reader.readline() == b"neton\r\n"
                assert reader.readline() == b":1\r\n"
            assert status() == "neton"  # repopulate from SQLite
        with connect() as other:
            other.sendall(frame("GET"))
            assert receive(other) == "LOGIN_REQUIRED"
            other.sendall(struct.pack(">H", 4097))
            assert other.recv(1) == b""
        client.sendall(frame("GET"))
        assert receive(client) == "neton"

    count = 48
    barrier = threading.Barrier(count, timeout=8)

    http_count = 4
    mixed = threading.Barrier(count + http_count, timeout=12)

    def http_sample(_):
        mixed.wait()
        times = []
        for _ in range(12):
            start = time.monotonic_ns()
            reply = status("/stored" if redis else "/status", allow_busy=True)
            if reply is not None:
                assert reply == "neton", reply
                times.append((time.monotonic_ns() - start) / 1e6)
        return times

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
            mixed.wait()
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

    deadline = time.monotonic() + seconds
    while True:
        before = rss()
        with ThreadPoolExecutor(count + http_count) as pool:
            http_jobs = [pool.submit(http_sample, i) for i in range(http_count)]
            samples = list(pool.map(sample, range(count)))
            web_times = sorted(t for job in http_jobs for t in job.result())
        assert web_times, "no successful HTTP calls during TCP load"
        assert status() == "neton"
        if redis:
            assert status("/stored") == "neton"
        print("http_ok=%d http_busy=%d http_p99=%.3fms" %
              (len(web_times), 12 * http_count - len(web_times), web_times[len(web_times)*99//100]))
        times = sorted(t for batch, _ in samples for t in batch)
        assert times
        print("clients=%d ok=%d busy=%d p50=%.3fms p99=%.3fms rssKiB=%d->%d" %
              (count, len(times), sum(n for _, n in samples), times[len(times)//2],
               times[len(times)*99//100], before, rss()))
        if time.monotonic() >= deadline:
            break
        time.sleep(.2)
    with connect() as idle:
        idle.sendall(frame("HELLO") + frame("GET"))
        assert [receive(idle), receive(idle)] == ["OK", "neton"]
        idle.sendall(b"\0")
        process.terminate()
        assert process.wait(timeout=8) == 0
        assert idle.recv(1) == b""


def configure(cwd, redis=None):
    with socket.socket() as a, socket.socket() as b:
        for sock in (a, b):
            sock.bind(("127.0.0.1", 0))
        tcp, web = a.getsockname(), b.getsockname()
    (cwd / "config").mkdir()
    (cwd / "config/service.conf").write_text("[demo]\nparallelism = 2\nmaxInFlight = 2\n")
    (cwd / "config/demo.conf").write_text(f"port = {tcp[1]}\nmaxInFlight = 2\nqueueCapacity = 1\n")
    (cwd / "config/application.conf").write_text(f'[server]\nhost = "127.0.0.1"\nport = {web[1]}\n')
    if redis:
        (cwd / "config/database.conf").write_text('[default]\ndriver = "MEMORY"\nmaxConnections = 1\n')
        (cwd / "config/redis.conf").write_text(f'host = "127.0.0.1"\nport = {redis[1]}\nkeyPrefix = "fixture"\n')
    return tcp, web


def main(binary, cwd, redis, seconds):
    tcp, web = configure(cwd, redis)
    for occupied, free in ((tcp, web), (web, tcp)):
        with socket.socket() as blocker:
            blocker.bind(occupied)
            blocker.listen()
            # A command must work even if either listener is unavailable.
            check = subprocess.run([str(binary), "status:check"], cwd=cwd, timeout=12,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            expected = b"Backend: sqlite+redis" if redis else b"Backend: empty"
            assert check.returncode == 0 and expected in check.stdout, check.stdout
            assert b"TCP demo listening" not in check.stdout, check.stdout
            failed = subprocess.run([str(binary)], cwd=cwd, timeout=12, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT)
            assert failed.returncode != 0 and b"Ready " not in failed.stdout, failed.stdout
            assert b"bind" in failed.stdout.lower() or b"address already in use" in failed.stdout.lower(), failed.stdout
            if occupied == web:
                assert b"TCP demo listening" in failed.stdout, failed.stdout
            with socket.socket() as probe:
                probe.bind(free)
    process = subprocess.Popen([str(binary), "serve"], cwd=cwd)
    try:
        exercise(process, tcp, web, redis, seconds)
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
    parser = argparse.ArgumentParser()
    parser.add_argument("binary", type=Path)
    parser.add_argument("--redis-server")
    parser.add_argument("--seconds", type=int, default=0)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        if not args.redis_server:
            main(args.binary.resolve(), Path(directory), None, args.seconds)
        else:
            with socket.socket() as probe:
                probe.bind(("127.0.0.1", 0))
                redis = probe.getsockname()
            process = subprocess.Popen([args.redis_server, "--port", str(redis[1]), "--bind", redis[0],
                                        "--save", "", "--appendonly", "no"], cwd=directory)
            try:
                for _ in range(100):
                    assert process.poll() is None
                    try:
                        with socket.create_connection(redis, 2):
                            break
                    except ConnectionRefusedError:
                        time.sleep(.025)
                else:
                    raise TimeoutError("Redis did not start")
                main(args.binary.resolve(), Path(directory), redis, args.seconds)
            finally:
                process.terminate()
                process.wait(timeout=5)

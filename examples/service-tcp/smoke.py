"""Run the local Native echo example against real loopback sockets (macOS/Linux)."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time


def exchange(client, data):
    client.sendall(data)
    received = bytearray()
    while len(received) < len(data):
        chunk = client.recv(min(8192, len(data) - len(received)))
        if not chunk:
            raise RuntimeError("early EOF")
        received.extend(chunk)
    assert received == data


@contextmanager
def server(cmd, address, cwd):
    process = subprocess.Popen(cmd, cwd=cwd)
    try:
        deadline = time.monotonic() + 5
        while process.poll() is None and time.monotonic() < deadline:
            try:
                with socket.create_connection(address, timeout=2) as probe:
                    exchange(probe, b"ready")
                break
            except ConnectionRefusedError:
                time.sleep(.03)
        else:
            raise RuntimeError("server failed to start")
        yield process
    finally:
        if process.poll() is None:
            process.terminate()
        try:
            code = process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
            raise
        assert code == 0, code


def main(binary, cwd):
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        address = probe.getsockname()
    (cwd / "config").mkdir()
    (cwd / "config/echo.conf").write_text("port = 19090\nmaxConnections = 4\n")
    cmd = [str(binary), f"--echo.port={address[1]}"]

    def round_trip(i):
        with socket.create_connection(address, timeout=4) as client:
            exchange(client, bytes([i]) + bytes(range(256)) * 512)
            exchange(client, b"again\x00\xff")

    with server(cmd, address, cwd) as process:
        with ThreadPoolExecutor(max_workers=8) as pool:
            list(pool.map(round_trip, range(24)))
        conflict = subprocess.run(cmd, cwd=cwd, capture_output=True, timeout=5)
        assert conflict.returncode != 0 and b"TCP echo listening" not in conflict.stdout
        with socket.create_connection(address, timeout=3) as idle:
            exchange(idle, b"still running")
            process.terminate()
            assert idle.recv(1) == b""
            assert process.wait(timeout=5) == 0

    # Reusing the same port also exercises shutdown with only accept() pending.
    with server(cmd, address, cwd):
        round_trip(42)
    print("PASS: binary echo, concurrent clients, reconnect, bind conflict, shutdown and rebind")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        main(Path(sys.argv[1]).resolve(), Path(directory))

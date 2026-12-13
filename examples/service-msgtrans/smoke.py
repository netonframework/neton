"""Independent msgtrans v1 peer, with one deliberately non-reading client."""
import socket
import struct
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HEADER = struct.Struct(">BBBBIHIH")


def packet(kind, seq, data):
    return HEADER.pack(1, 0, kind, 7, seq, 0, len(data), 0) + data


def exchange(sock, seq):
    data = bytes(range(256)) * 4
    sock.sendall(packet(1, seq, data))
    expected = packet(2, seq, data)
    response = bytearray()
    while len(response) < len(expected):
        part = sock.recv(len(expected) - len(response))
        assert part
        response.extend(part)
    assert response == expected, response[:48]


def exercise(binary, cwd):
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        address = probe.getsockname()
    (cwd / "config").mkdir()
    (cwd / "config/rpc.conf").write_text(f"port = {address[1]}\n")
    server = subprocess.Popen([str(binary)], cwd=cwd)
    try:
        for _ in range(200):
            assert server.poll() is None
            try:
                with socket.create_connection(address, 2) as client:
                    exchange(client, 1)
                break
            except ConnectionRefusedError:
                time.sleep(.025)
        else:
            raise TimeoutError("listener not up")

        with socket.socket() as slow, socket.create_connection(address, 3) as fast:
            slow.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
            slow.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 32768)
            slow.settimeout(.25)
            slow.connect(address)
            for seq in range(1, 1025):
                try:
                    slow.sendall(packet(1, seq, bytes(65536)))
                except socket.timeout:
                    break
            else:
                raise AssertionError("slow client did not encounter backpressure")
            for seq in range(1, 25):
                exchange(fast, seq)
            server.terminate()
            assert server.wait(timeout=8) == 0
            assert fast.recv(1) == b""
    finally:
        if server.poll() is None:
            server.kill()
            server.wait()
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        probe.bind(address)
    print("PASS: msgtrans correlation, slow peer, shutdown and rebind")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        exercise(Path(sys.argv[1]).resolve(), Path(directory))

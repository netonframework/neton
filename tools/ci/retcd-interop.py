#!/usr/bin/env python3
"""Start retcd, run the Native contract, restart on the same data and verify clean recovery."""
from contextlib import ExitStack
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request


def ports():
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(3)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]


def ready(process, metrics):
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("retcd failed to start")
        try:
            with http.open(f"http://127.0.0.1:{metrics}/readyz", timeout=1) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            time.sleep(0.1)
    raise TimeoutError("retcd readiness timeout")


def check_client_boundary(server):
    for flag, reason in [
        ("--client-addr=0.0.0.0:0", b"loopback client address"),
        ("--enable-grpc-gateway=true", b"does not serve a gRPC gateway"),
    ]:
        with tempfile.TemporaryDirectory() as work:
            check = subprocess.run([server, flag], cwd=work, timeout=10, capture_output=True)
            if not check.returncode or reason not in check.stderr or list(Path(work).iterdir()):
                raise RuntimeError(f"client boundary failed for {flag}")


def run(server, test, directory):
    check_client_boundary(server)
    client, peer, metrics = ports()
    url = f"http://127.0.0.1:{peer}"
    for restart in (False, True):
        args = [
            server, "--data-dir", directory + "/db", "--client-addr", f"127.0.0.1:{client}",
            "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
            "--initial-advertise-peer-urls", url, "--initial-cluster", f"default={url}",
            "--initial-cluster-state", "existing" if restart else "new",
        ]
        with tempfile.TemporaryFile() as log:
            try:
                with subprocess.Popen(args, cwd=directory, env=dict(os.environ, RUST_LOG="info"),
                                      stdout=log, stderr=subprocess.STDOUT) as process:
                    try:
                        ready(process, metrics)
                        env = dict(os.environ, NETON_RETCD_PORT=str(client), NETON_RETCD_DISPOSABLE="1")
                        env.pop("NETON_RETCD_RESTART", None)
                        if restart:
                            env["NETON_RETCD_RESTART"] = "1"
                        run_test = subprocess.run([test], env=env, cwd=directory, timeout=50,
                                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
                        print(run_test.stdout.decode(errors="replace"))
                        run_test.check_returncode()
                        marker = b"RETCD_RESTART_OK" if restart else b"RETCD_LIVE_OK"
                        if marker not in run_test.stdout.splitlines():
                            raise RuntimeError("Native interop contract did not execute")
                    finally:
                        process.terminate()
                        try:
                            process.wait(timeout=20)
                        except subprocess.TimeoutExpired:
                            process.kill()
                            raise
                log.seek(0)
                output = log.read()
                if (process.returncode or b"not closed cleanly" in output or
                        b"applied state is durable; stopped" not in output or
                        b"session drain incomplete" in output):
                    raise RuntimeError("retcd did not shut down cleanly")
            except Exception:
                log.seek(0)
                print(log.read().decode(errors="replace")[-3000:], file=sys.stderr)
                raise


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as work:
        run(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]), work)

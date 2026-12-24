#!/usr/bin/env python3
"""Start retcd, run the Native contract, restart on the same data and verify clean recovery."""
from contextlib import ExitStack
import os
import ipaddress
import re
import secrets
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request


def ports(count=3):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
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
        ("--enable-grpc-gateway=true", b"unexpected argument"),
    ]:
        with tempfile.TemporaryDirectory() as work:
            check = subprocess.run([server, flag], cwd=work, timeout=10, capture_output=True)
            if not check.returncode or reason not in check.stderr or list(Path(work).iterdir()):
                raise RuntimeError(f"client boundary failed for {flag}")


def run(server, test, directory):
    check_client_boundary(server)
    client, peer, metrics = ports()
    url = f"http://127.0.0.1:{peer}"
    password = secrets.token_hex(20)
    host = str(ipaddress.ip_address(os.getenv("NETON_RETCD_TLS_HOST", "127.0.0.1")))
    for name in ("server", "other"):
        subprocess.run(["openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048",
                        "-days", "1", "-subj", "/CN=retcd.test", "-addext", f"subjectAltName=IP:{host}",
                        "-keyout", name + ".key", "-out", name + ".pem"],
                       cwd=directory, check=True, stderr=subprocess.PIPE)
    for phase in ("live", "restart", "tls"):
        restart = phase != "live"
        args = [
            server, "--data-dir", directory + "/db", "--client-addr", f"127.0.0.1:{client}",
            "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
            "--initial-advertise-peer-urls", url, "--initial-cluster", f"default={url}",
            "--initial-cluster-state", "existing" if restart else "new",
        ]
        if phase == "tls":
            args[4] = f"{host}:{client}"
            args += ["--cert-file", "server.pem", "--key-file", "server.key"]
        with tempfile.TemporaryFile() as log:
            try:
                with subprocess.Popen(args, cwd=directory, env=dict(os.environ, RUST_LOG="info"),
                                      stdout=log, stderr=subprocess.STDOUT) as process:
                    try:
                        ready(process, metrics)
                        env = dict(os.environ, NETON_RETCD_PORT=str(client), NETON_RETCD_DISPOSABLE="1")
                        env.pop("NETON_RETCD_RESTART", None)
                        env.pop("NETON_RETCD_MODE", None)
                        env["NETON_RETCD_TEST_PASSWORD"] = password
                        if phase == "tls":
                            env.update(NETON_RETCD_MODE="tls", NETON_RETCD_HOST=host,
                                       NETON_RETCD_CA=Path(directory, "server.pem").read_text(),
                                       NETON_RETCD_WRONG_CA=Path(directory, "other.pem").read_text())
                        elif restart:
                            env["NETON_RETCD_RESTART"] = "1"
                        run_test = subprocess.run([test], env=env, cwd=directory, timeout=50,
                                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
                        print(run_test.stdout.decode(errors="replace"))
                        run_test.check_returncode()
                        marker = b"RETCD_RESTART_OK" if restart else b"RETCD_LIVE_OK"
                        if phase == "tls":
                            marker = b"RETCD_TLS_OK"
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


def cluster(server, test, directory):
    reserved = ports(9)
    nodes = list(range(3))
    peer = [f"http://127.0.0.1:{p}" for p in reserved[3:6]]
    group = ",".join(f"n{i}={peer[i]}" for i in nodes)
    processes = {}

    def start(i, existing=False):
        args = [server, "--name", f"n{i}", "--data-dir", f"n{i}",
                "--client-addr", f"127.0.0.1:{reserved[i]}",
                "--listen-metrics-url", f"127.0.0.1:{reserved[i+6]}",
                "--listen-peer-urls", peer[i], "--initial-advertise-peer-urls", peer[i],
                "--initial-cluster", group, "--initial-cluster-state", "existing" if existing else "new"]
        with Path(directory, f"node{i}.log").open("ab") as log:
            processes[i] = subprocess.Popen(args, cwd=directory, stdout=log, stderr=subprocess.STDOUT)

    def invoke(i, mode):
        env = dict(os.environ, NETON_RETCD_PORT=str(reserved[i]), NETON_RETCD_DISPOSABLE="1",
                   NETON_RETCD_MODE=mode)
        p = subprocess.run([test], cwd=directory, env=env, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, text=True, timeout=35)
        match = re.search(r"RETCD_NODE (\d+) (\d+)", p.stdout)
        if p.returncode or not match or (mode != "status" and "RETCD_CLUSTER_OK" not in p.stdout):
            raise RuntimeError(p.stdout[:1200])
        return match.groups()

    def elect():
        until = time.monotonic() + 30
        while time.monotonic() < until:
            votes = {i: invoke(i, "status") for i in processes}
            for i, (member, leader) in votes.items():
                if member == leader != "0" and all(v[1] == leader for v in votes.values()):
                    print("elected", i, votes)
                    return i
            time.sleep(.25)
        raise TimeoutError(votes)

    try:
        for i in nodes:
            start(i)
        for i in nodes:
            ready(processes[i], reserved[i+6])
        old = elect()
        invoke(old, "create")
        victim = processes[old]
        victim.kill()
        victim.wait()
        del processes[old]
        invoke(elect(), "update")
        start(old, True)
        ready(processes[old], reserved[old+6])
        elect()
        for i in nodes:
            until = time.monotonic() + 20
            while True:
                try:
                    invoke(i, "read")
                    break
                except RuntimeError:
                    if time.monotonic() >= until:
                        raise
                    time.sleep(.25)
        print("RETCD_CLUSTER_OK")
    except Exception:
        for log in Path(directory).glob("node*.log"):
            print(log.read_text()[-700:])
        raise
    finally:
        for process in processes.values():
            process.terminate()
        for process in processes.values():
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as work:
        run(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]), work)
        cluster(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]), work)

#!/usr/bin/env python3
"""Start koris, run the Native contract, restart on the same data and verify clean recovery."""
from contextlib import ExitStack
import os
import ipaddress
import json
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
            raise RuntimeError("koris failed to start")
        try:
            with http.open(f"http://127.0.0.1:{metrics}/readyz", timeout=1) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            time.sleep(0.1)
    raise TimeoutError("koris readiness timeout")


def check_client_boundary(server):
    for flag, reason in [
        ("--client-addr=0.0.0.0:0", b"loopback client address"),
        ("--enable-grpc-gateway=true", b"unexpected argument"),
        ("--admin-addr=0.0.0.0:0", b"admin requires loopback"),
    ]:
        with tempfile.TemporaryDirectory() as work:
            check = subprocess.run([server, flag], cwd=work, timeout=10, capture_output=True)
            if not check.returncode or reason not in check.stderr or list(Path(work).iterdir()):
                raise RuntimeError(f"client boundary failed for {flag}")


def verify_admin(server, directory, host, client, admin, password):
    """Exercise the real diagnostic CLI and the private HTTP allowlist."""
    import base64
    import hashlib

    def pin(name):
        pem = subprocess.check_output(["openssl", "x509", "-in", name, "-pubkey", "-noout"], cwd=directory)
        der = subprocess.check_output(["openssl", "pkey", "-pubin", "-outform", "DER"], input=pem)
        return base64.b64encode(hashlib.sha256(der).digest()).decode()

    def ctl(*args, cert="server.pem", token=None, ok=True):
        env = dict(os.environ)
        env.pop("KORIS_TOKEN", None)
        if args[0] == "login":
            env["KORIS_PASSWORD"] = password
        if token:
            env["KORIS_TOKEN"] = token
        p = subprocess.run([server.with_name("korisctl"), "--addr", f"{host}:{client}",
                            "--pin", pin(cert), *args], env=env, cwd=directory, timeout=12,
                           capture_output=True, text=True)
        if (p.returncode == 0) != ok:
            raise RuntimeError(f"korisctl {args[0]} returned {p.returncode}: {p.stderr[:150]}")
        return p.stdout.strip()

    ctl("status", cert="other.pem", ok=False)
    token = ctl("login", "root")
    if not token:
        raise RuntimeError("empty token")
    http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def inspect(name, bearer, expected):
        headers = {"Authorization": "Bearer " + bearer} if bearer else {}
        req = urllib.request.Request(f"http://127.0.0.1:{admin}/v1/{name}", headers=headers)
        try:
            with http.open(req, timeout=5) as reply:
                if expected != reply.status or "result" not in json.load(reply):
                    raise RuntimeError("invalid inspection response")
        except urllib.error.HTTPError as e:
            if e.code != expected:
                raise

    inspect("status", None, 401)
    inspect("members", "invalid", 403)
    inspect("auth/disable", token, 404)
    for name in ("status", "members", "leases"):
        json.loads(ctl(name, token=token))
        inspect(name, token, 200)
    data = json.loads(ctl("get", "/neton/test/config/orders/current", token=token))
    if base64.b64decode(data["kvs"][0]["value"]) != b"v3":
        raise RuntimeError("incorrect CLI configuration pointer")
    print("KORIS_ADMIN_OK")


def run(server, test, directory):
    check_client_boundary(server)
    client, peer, metrics, admin = ports(4)
    url = f"http://127.0.0.1:{peer}"
    password = secrets.token_hex(20)
    host = str(ipaddress.ip_address(os.getenv("NETON_KORIS_TLS_HOST", "127.0.0.1")))
    for name in ("server", "other"):
        subprocess.run(["openssl", "req", "-x509", "-nodes", "-newkey", "rsa:2048",
                        "-days", "1", "-subj", "/CN=koris.test", "-addext", f"subjectAltName=IP:{host}",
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
            args += ["--admin-addr", f"127.0.0.1:{admin}"]
            args += ["--cert-file", "server.pem", "--key-file", "server.key"]
        with tempfile.TemporaryFile() as log:
            try:
                with subprocess.Popen(args, cwd=directory, env=dict(os.environ, RUST_LOG="info"),
                                      stdout=log, stderr=subprocess.STDOUT) as process:
                    try:
                        ready(process, metrics)
                        env = dict(os.environ, NETON_KORIS_PORT=str(client), NETON_KORIS_DISPOSABLE="1")
                        env.pop("NETON_KORIS_RESTART", None)
                        env.pop("NETON_KORIS_MODE", None)
                        env["NETON_KORIS_TEST_PASSWORD"] = password
                        if phase == "tls":
                            verify_admin(server, directory, host, client, admin, password)
                            env.update(NETON_KORIS_MODE="tls", NETON_KORIS_HOST=host,
                                       NETON_KORIS_CA=Path(directory, "server.pem").read_text(),
                                       NETON_KORIS_WRONG_CA=Path(directory, "other.pem").read_text())
                        elif restart:
                            env["NETON_KORIS_RESTART"] = "1"
                        run_test = subprocess.run([test], env=env, cwd=directory, timeout=50,
                                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
                        print(run_test.stdout.decode(errors="replace"))
                        run_test.check_returncode()
                        marker = b"KORIS_RESTART_OK" if restart else b"KORIS_LIVE_OK"
                        if phase == "tls":
                            marker = b"KORIS_TLS_OK"
                        if phase == "live" and b"KORIS_SESSION_PUSH_OK" not in run_test.stdout.splitlines():
                            raise RuntimeError("missing session/push contract")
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
                    raise RuntimeError("koris did not shut down cleanly")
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
        env = dict(os.environ, NETON_KORIS_PORT=str(reserved[i]), NETON_KORIS_DISPOSABLE="1",
                   NETON_KORIS_MODE=mode)
        p = subprocess.run([test], cwd=directory, env=env, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, text=True, timeout=35)
        match = re.search(r"KORIS_NODE (\d+) (\d+)", p.stdout)
        if p.returncode or not match or (mode != "status" and "KORIS_CLUSTER_OK" not in p.stdout):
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
        marker = Path(directory, "bound.log")
        with marker.open("w") as output:
            env = dict(os.environ, NETON_KORIS_PORT=str(reserved[old]),
                       NETON_KORIS_DISPOSABLE="1", NETON_KORIS_MODE="hold",
                       KORIS_PEERS=",".join(str(reserved[i]) for i in nodes if i != old))
            holder = subprocess.Popen([test], cwd=directory, env=env, stdout=output, stderr=subprocess.STDOUT)
            try:
                until = time.monotonic() + 15
                while "KORIS_BOUND" not in marker.read_text():
                    if holder.poll() is not None or time.monotonic() >= until:
                        raise RuntimeError(marker.read_text()[-1200:])
                    time.sleep(.1)
                def query(*args):
                    cmd = [server.with_name("korisctl"), "--addr", f"127.0.0.1:{reserved[old]}", *args]
                    return json.loads(subprocess.check_output(cmd, cwd=directory, timeout=8))

                key = query("get", "/neton/cluster/services/failover/old")["kvs"][0]
                if int(query("ttl", str(key["lease"]))["TTL"]) <= 0:
                    raise RuntimeError("missing active session TTL")
                victim.kill()
                victim.wait()
                if holder.wait(timeout=27) or "KORIS_TRANSFER_OK" not in marker.read_text():
                    raise RuntimeError(marker.read_text()[:1400])
                print("KORIS_TRANSFER_OK")
            finally:
                if holder.poll() is None:
                    holder.kill()
                holder.wait()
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
        print("KORIS_CLUSTER_OK")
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


def soak(server, test, directory, seconds):
    if seconds < 1:
        raise ValueError("positive --soak duration required")
    client, peer, metrics = ports()
    url = f"http://127.0.0.1:{peer}"
    args = [server, "--data-dir", directory + "/db", "--client-addr", f"127.0.0.1:{client}",
            "--listen-metrics-url", f"127.0.0.1:{metrics}", "--listen-peer-urls", url,
            "--initial-advertise-peer-urls", url, "--initial-cluster", f"default={url}"]
    env = dict(os.environ, NETON_KORIS_PORT=str(client), NETON_KORIS_DISPOSABLE="1",
               NETON_KORIS_MODE="soak", KORIS_SECONDS=str(seconds))
    with tempfile.TemporaryFile() as log, subprocess.Popen(args, cwd=directory, stdout=log,
                                                          stderr=subprocess.STDOUT) as node:
        try:
            ready(node, metrics)
            start = time.monotonic()
            with tempfile.TemporaryFile() as out, subprocess.Popen([test], cwd=directory, env=env,
                    stdout=out, stderr=subprocess.STDOUT) as child:
                try:
                    while child.poll() is None:
                        elapsed = int(time.monotonic() - start)
                        if elapsed > seconds + 120 or node.poll() is not None:
                            raise RuntimeError("soak timeout or server stopped")
                        rss = subprocess.check_output(["ps", "-o", "rss=", "-p", str(node.pid)], text=True)
                        print(f"elapsed={elapsed} server_rss_KiB={rss.strip()}", flush=True)
                        try:
                            child.wait(timeout=15)
                        except subprocess.TimeoutExpired:
                            pass
                    out.seek(0)
                    result = out.read().decode(errors="replace")
                    print(result[-1600:])
                    if child.returncode or "KORIS_SOAK_OK" not in result:
                        raise RuntimeError("soak failed")
                finally:
                    if child.poll() is None:
                        child.kill()
        finally:
            node.terminate()
            try:
                node.wait(timeout=20)
            except subprocess.TimeoutExpired:
                node.kill()
                raise
        if node.returncode:
            raise RuntimeError("unclean shutdown")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as work:
        if len(sys.argv) == 5 and sys.argv[3] == "--soak":
            soak(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:3]), work, int(sys.argv[4]))
            sys.exit(0)
        run(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]), work)
        cluster(*(Path(arg).resolve(strict=True) for arg in sys.argv[1:]), work)

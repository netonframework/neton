"""Run two real Neton instances against an isolated ACL-enabled Consul agent."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import signal
import socket
import subprocess
import tempfile
from threading import Event, Thread
import time
import uuid
from urllib.error import HTTPError, URLError
from urllib.request import ProxyHandler, Request, build_opener

from consul_contract import local_ports
from discovery_tck import require_members


def call(origin, path, method="GET", token=None, body=None, timeout=2):
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["X-Consul-Token"] = token
    req = Request(origin + path, method=method, headers=headers, data=body)
    with build_opener(ProxyHandler({})).open(req, timeout=timeout) as response:
        return response.read()


def until(check, what, timeout=20):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if check():
                return
        except (URLError, OSError):
            pass
        time.sleep(0.05)
    raise AssertionError("Timed out: " + what)


@contextmanager
def child(work, name, command, env=None):
    with Path(work, name + ".log").open("w+") as output:
        process = subprocess.Popen(command, cwd=work, env=env, stdout=output, stderr=subprocess.STDOUT)
        try:
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)


@contextmanager
def interrupted_agent(consul, events, hold_withdrawal=False):
    offline, withdrawing, released = Event(), Event(), Event()

    class Proxy(BaseHTTPRequestHandler):
        def forward(self):
            kind = next((label for prefix, label in (
                ("/v1/health/", "discover"), ("/v1/agent/service/register", "register"),
                ("/v1/agent/check/pass/", "renew"), ("/v1/agent/service/deregister/", "withdraw")
            ) if self.path.startswith(prefix)), "unexpected")
            events.append(kind)
            if offline.is_set():
                self.close_connection = True
                return
            try:
                body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                reply = call(consul, self.path, self.command, self.headers.get("X-Consul-Token"), body or None)
                status = 200
            except HTTPError as error:
                status, reply = error.code, b""
            if hold_withdrawal and status == 200 and "/service/deregister/" in self.path:
                withdrawing.set()
                released.wait(2)
            try:
                self.send_response(status)
                self.send_header("Content-Length", str(len(reply)))
                self.end_headers()
                self.wfile.write(reply)
            except OSError:
                pass

        do_GET = do_PUT = forward

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Proxy) as proxy:
        server = Thread(target=proxy.serve_forever, daemon=True)
        server.start()
        try:
            yield f"http://127.0.0.1:{proxy.server_port}", offline, withdrawing, released
        finally:
            released.set()
            proxy.shutdown()
            server.join(timeout=5)


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument("executable", type=Path)
    executable = cli.parse_args().executable.resolve(strict=True)
    ports, admin = local_ports(), str(uuid.uuid4())
    node = "n12-" + uuid.uuid4().hex
    consul = f"http://127.0.0.1:{ports['http']}"

    def api(path, method="GET", value=None, token=admin):
        data = None if value is None else json.dumps(value).encode()
        return json.loads(call(consul, "/v1/" + path, method, token, data) or b"null")

    def create_token(name, rules):
        policy = api("acl/policy", "PUT", {"Name": name, "Rules": rules})
        return api("acl/token", "PUT", {"Policies": [{"ID": policy["ID"]}]})["SecretID"]

    def passing(token):
        return {row["Service"]["ID"] for row in api("health/service/orders?passing=true&consistent", token=token)}

    with tempfile.TemporaryDirectory(prefix="neton-registry-") as work, ExitStack() as stack:
        config = Path(work, "agent.json")
        config.write_text(json.dumps({"ports": {**ports, "dns": -1, "grpc": -1, "grpc_tls": -1},
                                      "acl": {"enabled": True, "default_policy": "deny",
                                              "tokens": {"initial_management": admin, "agent": admin}}}))
        config.chmod(0o600)
        stack.enter_context(child(work, "consul", ["consul", "agent", "-dev", "-bind=127.0.0.1",
                            "-client=127.0.0.1", "-node=" + node, "-config-file=" + str(config)]))
        until(lambda: api("agent/self")["Config"]["NodeName"] == node and api("status/leader"), "private agent")
        write = create_token("orders-write", 'service "orders" { policy = "write" }')
        read = create_token("orders-read", 'service "orders" { policy = "read" } node_prefix "" { policy = "read" }')
        # A catalog read credential cannot mutate the service registration.
        try:
            api("agent/service/register", "PUT", {"Name": "orders"}, token=read)
        except HTTPError as error:
            if error.code != 403:
                raise
        else:
            raise AssertionError("Consul accepted a write with the reader credential")

        events = {role: [] for role in ("writer", "reader", "both", "replacement")}
        proxy, offline, withdrawing, released = stack.enter_context(interrupted_agent(consul, events["writer"], True))
        reader_proxy = stack.enter_context(interrupted_agent(consul, events["reader"]))[0]
        both_proxy = stack.enter_context(interrupted_agent(consul, events["both"]))[0]

        def start_instance(name, target, discover=True):
            with socket.socket() as reservation:
                reservation.bind(("127.0.0.1", 0))
                port = reservation.getsockname()[1]
            origin = f"http://127.0.0.1:{port}"
            env = {k: v for k, v in os.environ.items() if not k.startswith("FIXTURE_")}
            env.update(FIXTURE_REGISTRY="1", FIXTURE_PORT=str(port))
            if target:
                env.update(FIXTURE_CONSUL=target, FIXTURE_INSTANCE=name, FIXTURE_TOKEN=write)
            if discover:
                env.update(FIXTURE_CATALOG=target or reader_proxy, FIXTURE_READ_TOKEN=read)
            proc = stack.enter_context(child(work, name, [str(executable), "--server.host=127.0.0.1"], env))
            expected = b"|PASSING" if target else b"|DISABLED"
            until(lambda: call(origin, "/state").endswith(expected), "Neton registration " + name)
            return origin, proc, call(origin, "/state").decode().split("|")[0]

        a, worker_a, id_a = start_instance("a", proxy, discover=False)
        reader, _, _ = start_instance("reader", None)
        until(lambda: call(reader, "/catalog").decode() == id_a, "read-only discovery of writer-only instance")
        b, _, id_b = start_instance("b", both_proxy)
        until(lambda: passing(read) == {id_a, id_b}, "both instances passing")
        until(lambda: set(call(b, "/catalog").decode().split(",")) == {id_a, id_b}, "Neton catalog sees both")
        offline.set()
        until(lambda: call(a, "/state").endswith(b"|UNAVAILABLE"), "lost renewal link reported")
        until(lambda: passing(read) == {id_b}, "A expires; B keeps renewing")
        until(lambda: call(b, "/catalog").decode() == id_b, "Neton catalog excludes the expired instance")
        until(lambda: call(reader, "/catalog").decode() == id_b, "independent reader sees expiry")
        require_members(call(reader, "/catalog").decode().split(","), [id_b])
        if not call(b, "/state").endswith(b"|PASSING"):
            raise AssertionError("B stopped renewing")
        offline.clear()
        until(lambda: passing(read) == {id_a, id_b}, "A re-registers after network recovery")
        until(lambda: call(a, "/state").endswith(b"|PASSING"), "A local health recovers")

        with ThreadPoolExecutor(max_workers=1) as executor:
            inflight = executor.submit(call, a, "/hold", timeout=10)
            try:
                until(lambda: call(a, "/entered") == b"true", "request admitted before withdrawal")
                worker_a.send_signal(signal.SIGTERM)
                if not withdrawing.wait(5):
                    raise AssertionError("Neton did not withdraw on SIGTERM")
                if passing(read) != {id_b}:
                    raise AssertionError("Consul did not withdraw the instance before HTTP drain")
                if call(a, "/release") != b"released" or inflight.result(timeout=3) != b"drained":
                    raise AssertionError("In-flight request did not finish")
            finally:
                released.set()
        if worker_a.wait(timeout=5) != 0 or passing(read) != {id_b}:
            raise AssertionError("Rolling termination did not preserve the remaining instance")
        replacement = stack.enter_context(interrupted_agent(consul, events["replacement"]))[0]
        _, _, id_new = start_instance("a", replacement)
        if id_a == id_new:
            raise AssertionError("Rolling replacement reused the previous lease identity")
        until(lambda: passing(read) == {id_new, id_b}, "replacement joined independently")
    assert set(events["writer"]) == {"register", "renew", "withdraw"}
    assert events["writer"][-1] == "withdraw"
    assert set(events["reader"]) == {"discover"}
    assert set(events["both"]) == {"register", "renew", "discover", "withdraw"}
    assert all("unexpected" not in sequence for sequence in events.values())
    print("B5_EVIDENCE " + json.dumps(events))
    print("CONSUL_NETON_REGISTRY_OK")


if __name__ == "__main__":
    main()

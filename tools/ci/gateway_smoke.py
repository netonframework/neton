"""Compare Caddy and nginx in front of the same local Neton WebSocket executable."""

import argparse
from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import socket
import subprocess
from tempfile import TemporaryDirectory
import time
from urllib.error import HTTPError
from urllib.request import ProxyHandler, build_opener

from websockets.sync.client import connect


def ports():
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(3)]
        for listener in sockets:
            listener.bind(("127.0.0.1", 0))
        return [listener.getsockname()[1] for listener in sockets]


@contextmanager
def process(directory, name, command):
    with (directory / f"{name}.log").open("w+") as log:
        child = subprocess.Popen(command, cwd=directory, stdout=log, stderr=subprocess.STDOUT)
        try:
            yield child
        except BaseException:
            log.seek(0)
            print(log.read()[-8_000:], flush=True)
            raise
        finally:
            if child.poll() is None:
                child.terminate()
            try:
                child.wait(timeout=5)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait(timeout=5)


def http_status(port):
    opener = build_opener(ProxyHandler({}))
    try:
        with opener.open(f"http://127.0.0.1:{port}/__gateway_missing", timeout=1) as response:
            return response.status
    except HTTPError as response:
        with response:
            return response.code


def check(port, child):
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        if child.poll() is not None:
            raise RuntimeError(f"Listener exited with {child.returncode}")
        try:
            if http_status(port) == 404:
                break
        except OSError:
            pass
        time.sleep(0.1)
    else:
        raise RuntimeError("Expected Neton HTTP 404 through the listener")

    for route, payload, expected in (("/echo", "test", "test"), ("/rooms/42", "test", "42:test")):
        with socket.create_connection(("127.0.0.1", port), timeout=3) as connection:
            with connect(f"ws://127.0.0.1:{port}{route}", sock=connection,
                         open_timeout=3, close_timeout=1) as session:
                session.send(payload)
                if session.recv(timeout=3) != expected:
                    raise RuntimeError(f"Unexpected WebSocket response for {route}")
    if child.poll() is not None:
        raise RuntimeError("Listener exited during checks")


def main():
    args = argparse.ArgumentParser()
    args.add_argument("server", type=Path, help="Built Neton examples/websocket-echo executable")
    config = args.parse_args()
    server = config.server.resolve(strict=True)
    upstream, nginx, caddy = ports()
    with TemporaryDirectory(prefix="neton-gateway-") as temp:
        directory = Path(temp)
        (directory / "Caddyfile").write_text(
            "{\n admin off\n auto_https off\n persist_config off\n}\n"
            f"http://127.0.0.1:{caddy} {{\n reverse_proxy 127.0.0.1:{upstream}\n}}\n",
            encoding="ascii",
        )
        (directory / "nginx.conf").write_text(
            "daemon off; master_process off; error_log stderr; pid nginx.pid;\n"
            "events {}\n"
            "http { access_log off; client_body_temp_path body; proxy_temp_path proxy;\n"
            "fastcgi_temp_path fastcgi; uwsgi_temp_path uwsgi; scgi_temp_path scgi;\n"
            "map $http_upgrade $connection_upgrade { default upgrade; '' close; }\n"
            f"server {{ listen 127.0.0.1:{nginx}; location / {{ proxy_pass http://127.0.0.1:{upstream};\n"
            "proxy_http_version 1.1; proxy_set_header Upgrade $http_upgrade;\n"
            "proxy_set_header Connection $connection_upgrade; }} }\n",
            encoding="ascii",
        )
        with process(directory, "neton", [str(server), "--server.host=127.0.0.1", f"--server.port={upstream}"]) as neton:
            check(upstream, neton)
            print("direct: HTTP 404 + two WebSocket round trips")
            with process(directory, "nginx", ["nginx", "-e", "stderr", "-p", temp + os.sep, "-c", "nginx.conf"]) as child:
                check(nginx, child)
            print("nginx: HTTP 404 + two WebSocket round trips")
            with process(directory, "caddy", ["caddy", "run", "--config", "Caddyfile"]) as child:
                check(caddy, child)
            print("caddy: HTTP 404 + two WebSocket round trips")


if __name__ == "__main__":
    main()

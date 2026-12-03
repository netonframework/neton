"""Verify original-key authority for committed/async Inbox and migrated object bindings."""
import argparse
import os
import subprocess
from contextlib import ExitStack
from pathlib import Path
from tempfile import TemporaryDirectory

from durable_dc03 import database
from durable_payload import minio


def run(binary, s3):
    with ExitStack() as stack:
        for prefix, mode, role in (("inbox", "--verify-inbox-authority", "receiver"),
                                   ("payload", "--verify-payload-authority", "migration")):
            source, _ = stack.enter_context(database(role))
            target, _ = stack.enter_context(database(role))
            env = dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target)
            if prefix == "payload":
                for side in ("SOURCE", "TARGET"):
                    cfg = minio(stack)[0] if s3 else {"DIR": stack.enter_context(TemporaryDirectory())}
                    env.update({f"DC03_STORE_{side}_{key}": value for key, value in cfg.items()})
            subprocess.run([binary, mode], env=env, timeout=40, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--s3", action="store_true")
    args = parser.parse_args()
    run(args.binary.resolve(strict=True), args.s3)

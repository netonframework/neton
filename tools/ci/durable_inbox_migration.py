"""Run the native Inbox migration harness across two disposable PostgreSQL databases."""

import os
import subprocess
import sys
from pathlib import Path

from durable_dc03 import database


if __name__ == "__main__":
    binary = Path(sys.argv[1]).resolve(strict=True)
    with database("receiver") as (source, _), database("receiver") as (target, _):
        subprocess.run([binary, "--verify-inbox-migration"], check=True, timeout=45,
                       env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))
    with database("migration") as (source, _), database("migration") as (target, _):
        subprocess.run([binary, "--verify-migration-group"], check=True, timeout=45,
                       env=dict(os.environ, DC03_INBOX_SOURCE=source, DC03_INBOX_TARGET=target))

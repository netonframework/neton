"""Focused M1-08 PostgreSQL regressions. Use an isolated cluster, as for serial_saga_runtime."""

import argparse
from pathlib import Path

import durable_result_outbox
import serial_saga_runtime
from durable_keyed_outbox import bridge_rollback
from durable_outbox_copy import run as copy_outbox
from durable_outbox_drain import run as drain_outbox


def result_cases(binary):
    for options in (
        dict(gate_timeout=True), dict(settle_wait=True), dict(settle_wait="after-update"),
        dict(send_cutoff=True), dict(expired=True), dict(migrate=True, callback=True),
        dict(capacity=256, catch_full=True),
    ):
        durable_result_outbox.run(binary, **options)
    for outcome in ("success", "reject"):
        durable_result_outbox.run(binary, reserved_sink=True, cancel=True, inbox_stop=outcome)


def saga_cases(binary):
    for relation in ("checkpoint", "intent", "live", "write", "lease", "deferred-lease"):
        serial_saga_runtime.run(binary, migrate=True, settlement_lock=relation)


def outbox_cases(binary):
    bridge_rollback(binary)
    drain_outbox(binary)
    for slots in (False, True):
        copy_outbox(binary, slots=slots)


if __name__ == "__main__":
    cases = {"saga": saga_cases, "outbox": outbox_cases, "result": result_cases}
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--suite", choices=cases)
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    for name, run in cases.items():
        if not args.suite or args.suite == name:
            run(binary)
            print(f"M1-08 {name} PASS")

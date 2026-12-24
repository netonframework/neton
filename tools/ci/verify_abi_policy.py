#!/usr/bin/env python3
"""Check release ABI inventory/policy in addition to Kotlin's binary comparison."""
from pathlib import Path
import re
import sys

MODULES = {
    "neton", "neton-cache", "neton-core", "neton-database", "neton-http",
    "neton-jobs", "neton-ksp", "neton-logging", "neton-net",
    "neton-redis", "neton-retcd", "neton-routing", "neton-security", "neton-storage", "neton-validation",
    "neton-websocket", "neton-durable", "neton-saga", "neton-doc",
}
NATIVE_TARGETS = {"linuxArm64", "linuxX64", "macosArm64", "mingwX64"}


def native_targets(module):
    # msgtrans 0.5.1 has no Windows artifact. Only the optional adapter is affected.
    return NATIVE_TARGETS - {"mingwX64"} if module == "neton-retcd" else NATIVE_TARGETS


def verify_dump(module, text):
    if module == "neton-ksp":
        if "public " not in text:
            raise ValueError("Empty KSP JVM API baseline")
        return
    targets = re.search(r"^// Targets: \[([^\]]+)\]$", text, re.MULTILINE)
    expected = native_targets(module)
    if not targets or set(targets[1].split(", ")) != expected:
        raise ValueError(f"Incomplete ABI targets for {module}")
    if f"// Library unique name: <com.netonstream:{module}>" not in text:
        raise ValueError(f"Wrong ABI artifact identity: {module}")
    if module == "neton-database":
        forbidden = (r"io\.github\.smyrgeorge\.sqlx4k/", r"\bfun (?:save|saveAll)\(",
                     r"/(?:QueryRuntime|EntityPersistence)\b")
        if any(re.search(pattern, text) for pattern in forbidden):
            raise ValueError("Database ABI exposes a forbidden driver/legacy persistence contract")


def verify(root):
    settings = (root / "settings.gradle.kts").read_text()
    for adapter in ("neton-http-hyper4k", "neton-http-ktor", "neton-http-geario4k", "neton-ai"):
        if re.search(r'include\s*\(\s*":' + adapter + r'"', settings):
            raise ValueError(f"External adapter must not re-enter the framework build: {adapter}")
    actual = {p.parent.parent.name for p in root.glob("*/api/*.api")}
    if actual != MODULES:
        raise ValueError(f"ABI inventory mismatch: missing={MODULES - actual}, extra={actual - MODULES}")
    for module in sorted(MODULES):
        name = module + (".api" if module == "neton-ksp" else ".klib.api")
        files = list((root / module / "api").glob("*.api"))
        if len(files) != 1 or files[0].name != name:
            raise ValueError(f"Ambiguous/missing baseline for {module}")
        verify_dump(module, files[0].read_text())


if __name__ == "__main__":
    verify(Path(__file__).resolve().parents[2])
    if sys.argv[1:] == ["--gradle-tasks"]:
        print(" ".join(f":{module}:checkKotlinAbi" for module in sorted(MODULES)))
    elif not sys.argv[1:]:
        print(f"All {len(MODULES)} published Kotlin ABI inventories and database boundary rules verified")
    else:
        sys.exit("Usage: verify_abi_policy.py [--gradle-tasks]")

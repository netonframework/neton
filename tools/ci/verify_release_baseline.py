#!/usr/bin/env python3
"""Verify pinned Central metadata, not a claim of binary or runtime certification."""
import argparse
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
import hashlib
import json
import math
from pathlib import Path
import re
import subprocess
import sys
import time
import tomllib
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

from verify_abi_policy import MODULES

ROOT = Path(__file__).resolve().parents[2]
CENTRAL = "https://repo.maven.apache.org/maven2/com/netonstream/"
CENTRAL_ATTEMPTS = 3
CENTRAL_BACKOFF_SECONDS = 90
GROUP = "com.netonstream"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
# The stable 1.1.2 Central inventory predates four modules in the 1.2 candidate.
# Verify it independently of the current ABI surface.
STABLE_112 = {
    "neton", "neton-bom", "neton-cache", "neton-core", "neton-database", "neton-http",
    "neton-jobs", "neton-ksp", "neton-logging", "neton-redis", "neton-routing",
    "neton-security", "neton-storage", "neton-validation", "neton-websocket",
}
PROTOCOLS = {"io", "http", "tls", "websocket", "openssl-kotlin"}
EXPECTED = {
    "io": {"io", "io-testkit"}, "http": {"http"}, "websocket": {"websocket"},
    "openssl-kotlin": {"openssl"}, "tls": {"tls", "tls-http", "tls-websocket"},
    "quic": {"quic", "quic-testkit"}, "http3": {"http3"},
    "msgtrans-kotlin": {"msgtrans", "msgtrans-quic", "msgtrans-websocket"},
    "pulsekit": {"pulsekit"}, "neton": MODULES | {"neton-bom"},
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def fixed_version(value):
    return isinstance(value, str) and re.fullmatch(r"\d+\.\d+\.\d+(?:-\d+)?", value) is not None


def validate(manifest):
    require(manifest.get("schemaVersion") == 1, "Unsupported baseline schema")
    require(manifest.get("group") == GROUP, "Wrong baseline group")
    require(set(manifest.get("toolchain", {})) == {"kotlin", "ksp", "jdk"}, "Missing toolchain")
    components = manifest["components"]
    require(len(components) == len(EXPECTED), "Missing or duplicate component")
    require({c["name"] for c in components} == set(EXPECTED), "Component inventory drift")
    for component in components:
        name = component["name"]
        require(re.fullmatch(r"[0-9a-f]{40}", component["revision"]) is not None,
                f"Unpinned source revision: {name}")
        require(component["repository"].startswith("https://github.com/") and component["tag"],
                f"Missing source provenance: {name}")
        artifacts = component["artifacts"]
        expected = STABLE_112 if name == "neton" and component["tag"] == "v1.1.2" else EXPECTED[name]
        require(len(artifacts) == len(expected) and
                {a["name"] for a in artifacts} == expected, f"Artifact inventory drift: {name}")
        if name == "neton":
            require({a["version"] for a in artifacts} == {component["tag"].removeprefix("v")},
                    "Mixed or mistagged Framework publication versions")
        for artifact in artifacts:
            require(fixed_version(artifact["version"]), f"Non-release version: {artifact['name']}")
            require(set(artifact["sha256"]) == {"pom", "module"}, "Incomplete metadata hashes")
            require(all(re.fullmatch(r"[0-9a-f]{64}", h) for h in artifact["sha256"].values()),
                    "Invalid metadata digest")


def verify_toolchain(manifest, catalog):
    versions = tomllib.loads(catalog)["versions"]
    require(all(manifest["toolchain"][key] == versions[key] for key in ("kotlin", "ksp")),
            "Compiler/KSP differs from the accepted release baseline")


def verify_source_lock(manifest, text):
    rows = [line.split() for line in text.splitlines() if line.strip()]
    require(all(len(row) == 2 for row in rows), "Malformed protocol source lock")
    expected = {c["name"]: c["revision"] for c in manifest["components"] if c["name"] in PROTOCOLS}
    require(len(rows) == len(expected) and dict(rows) == expected,
            "Protocol source lock differs from published baseline revisions")


def verify_metadata(artifact, extension, data):
    name, version = artifact["name"], artifact["version"]
    require(hashlib.sha256(data).hexdigest() == artifact["sha256"][extension],
            f"Central metadata digest mismatch: {name}:{version}.{extension}")
    if extension == "pom":
        root = ET.fromstring(data)
        identity = tuple(root.findtext("m:" + key, namespaces=NS) for key in ("groupId", "artifactId", "version"))
        require(identity == (GROUP, name, version), f"POM identity mismatch: {name}")
        return []
    metadata = json.loads(data)
    component = metadata["component"]
    require((component["group"], component["module"], component["version"]) == (GROUP, name, version),
            f"Module identity mismatch: {name}")
    variants = metadata.get("variants", [])
    require(bool(variants), f"No published variants: {name}")
    targets = set()
    for variant in variants:
        reference = variant.get("available-at")
        if reference:
            require(reference["group"] == GROUP and reference["version"] == version,
                    f"Cross-version variant: {name}")
            targets.add(reference["module"])
        for dep in variant.get("dependencies", []) + variant.get("dependencyConstraints", []):
            if dep.get("group") == GROUP:
                require(fixed_version(dep.get("version", {}).get("requires")),
                        f"Unpinned stack dependency: {name} -> {dep['module']}")
    return sorted(targets)


class RefuseCentralRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


CENTRAL_OPENER = urllib.request.build_opener(RefuseCentralRedirect())


class CentralBackoff:
    """Bound the total time spent sleeping across metadata fetches in one online verification."""

    def __init__(self):
        self.remaining = CENTRAL_BACKOFF_SECONDS

    def wait(self, url, delay):
        if delay > self.remaining:
            return False
        self.remaining -= delay
        print(f"Maven Central throttled {url}; retrying in {delay}s", file=sys.stderr)
        time.sleep(delay)
        return True


def retry_after_seconds(value):
    if value is None:
        return 0
    value = value.strip()
    if re.fullmatch(r"[0-9]+", value):
        digits = value.lstrip("0")
        # Huge valid deltas exceed the entire budget; avoid unbounded integer parsing.
        return int(digits or "0") if len(digits) <= len(str(CENTRAL_BACKOFF_SECONDS)) else math.inf
    try:
        at = parsedate_to_datetime(value)
        # The obsolete asctime form of HTTP-date has implicit UTC.
        if at.tzinfo is None:
            at = at.replace(tzinfo=timezone.utc)
        return max(0, math.ceil((at - datetime.now(timezone.utc)).total_seconds()))
    except (TypeError, ValueError, OverflowError):
        return 0


def fetch(url, backoff=None):
    require(url.startswith(CENTRAL), "Release metadata fetch must use the pinned Central origin")
    if backoff is None:
        backoff = CentralBackoff()
    for attempt in range(CENTRAL_ATTEMPTS):
        try:
            with CENTRAL_OPENER.open(url, timeout=30) as response:
                require(response.status == 200, f"Cannot retrieve {url}")
                require(response.geturl() == url, f"Unexpected response URL for {url}")
                return response.read()
        except urllib.error.HTTPError as exc:
            exc.close()
            if exc.code != 429 or exc.geturl() != url or attempt == CENTRAL_ATTEMPTS - 1:
                raise
            advisory = exc.headers.get("Retry-After") if exc.headers is not None else None
            delay = max((attempt + 1) * 30, retry_after_seconds(advisory))
            if not backoff.wait(url, delay):
                print(f"Maven Central retry budget exhausted for {url}", file=sys.stderr)
                raise


def remote_tag(repository, tag):
    return subprocess.check_output(
        ["git", "ls-remote", "--exit-code", repository, f"refs/tags/{tag}", f"refs/tags/{tag}^{{}}"],
        text=True, timeout=45)


def verify_source_revisions(manifest, lookup=remote_tag):
    evidence = []
    for component in manifest["components"]:
        ref = "refs/tags/" + component["tag"]
        refs = {name: revision for revision, name in
                (line.split() for line in lookup(component["repository"], component["tag"]).splitlines())}
        actual = refs.get(ref + "^{}", refs.get(ref))
        require(actual == component["revision"], f"Release tag moved or missing: {component['name']}")
        evidence.append({"component": component["name"], "revision": actual})
    return evidence


def verify_online(manifest, fetcher=None):
    if fetcher is None:
        backoff = CentralBackoff()
        fetcher = lambda url: fetch(url, backoff)
    evidence = []
    for component in manifest["components"]:
        for artifact in component["artifacts"]:
            name, version = artifact["name"], artifact["version"]
            targets = []
            for extension in ("pom", "module"):
                url = f"{CENTRAL}{name}/{version}/{name}-{version}.{extension}"
                found = verify_metadata(artifact, extension, fetcher(url))
                if extension == "module":
                    targets = found
            evidence.append({"coordinate": f"{GROUP}:{name}:{version}",
                             "declaredTargets": targets, "metadataVerified": True})
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--online", action="store_true")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    manifest = json.loads((ROOT / "tools/ci/release-baseline.json").read_text())
    report = {"status": "failed", "scope": "root publication metadata; not target binary/runtime verification",
              "checkedAt": datetime.now(timezone.utc).isoformat(),
              "candidateSha": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
              "worktreeDirty": bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT, text=True).strip()),
              "baselineSha256": hashlib.sha256((ROOT / "tools/ci/release-baseline.json").read_bytes()).hexdigest()}
    try:
        validate(manifest)
        verify_toolchain(manifest, (ROOT / "gradle/libs.versions.toml").read_text())
        verify_source_lock(manifest, (ROOT / "tools/ci/protocol-sources.lock").read_text())
        report["sources"] = verify_source_revisions(manifest) if args.online else []
        report["artifacts"] = verify_online(manifest) if args.online else []
        report["status"] = "passed" if args.online else "offline-policy-passed"
    except Exception as exc:
        report["error"] = str(exc)
        raise
    finally:
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(json.dumps(report, indent=2) + "\n")
        print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()

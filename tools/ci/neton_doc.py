"""Package exportDoc output. Only public/ is intended for static hosting."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile

from openapi_bundle import LIMIT, digest, parse_document, unique

SCALAR = "1.88.0"
SHA256 = "89780de007c6cc852d912f8a00be62e6084d8e88a11272b10b2c1020e9ade549"
BOOT = b"""
;Scalar.createApiReference('#app', {
  url: document.getElementById('app').dataset.url,
  hideTestRequestButton: true, hideClientButton: true, agent: {disabled: true},
  showDeveloperTools: 'never', withDefaultFonts: false, telemetry: false
})
"""
PAGE = """<!doctype html><meta charset="utf-8"><title>API</title>
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src data:">
<div id="app" data-url="./openapi.json"></div><script src="./doc-assets/scalar.js"></script>
"""


def assets(target, archive):
    if digest(archive.read_bytes()) != SHA256:
        raise ValueError("unexpected Scalar archive digest")
    with tarfile.open(archive, "r:gz") as package:
        target.mkdir(parents=True, exist_ok=True)
        script = package.extractfile("package/dist/browser/standalone.js").read()
        (target / "scalar.js").write_bytes(script + BOOT)
        (target / "LICENSE").write_bytes(package.extractfile("package/LICENSE").read())


def shape(node, names=False):
    """Strip presentation keys only on objects, never in user-defined name maps."""
    if isinstance(node, list):
        return [shape(item) for item in node]
    if not isinstance(node, dict):
        return node
    result = {}
    for key, value in node.items():
        if not names and key in {"summary", "description", "tags", "example", "examples", "title", "x-enum-descriptions"}:
            continue
        if not names and key in {"const", "default", "enum", "security"}:
            result[key] = value
        else:
            result[key] = shape(value, not names and key in {
                "properties", "schemas", "paths", "responses", "securitySchemes", "content"})
    return result


def signature(document):
    return digest(json.dumps(shape(document), sort_keys=True, separators=(",", ":")).encode())


def changed_surfaces(previous, current):
    """Report affected wire directions, without assuming all changes break clients."""
    before, after = shape(previous), shape(current)
    changes = []
    if before.get("components", {}) != after.get("components", {}):
        changes.append({"surface": "components"})
    for path in sorted(before["paths"].keys() | after["paths"].keys()):
        old, new = before["paths"].get(path, {}), after["paths"].get(path, {})
        for method in sorted(old.keys() | new.keys()):
            route = dict(method=method.upper(), path=path)
            if method not in old or method not in new:
                changes.append(dict(route, surface="added" if method in new else "removed"))
                continue
            for surface, keys in (("request", ("requestBody", "parameters")),
                                  ("response", ("responses",)),
                                  ("security", ("security",)),
                                  ("operation", ("operationId", "deprecated"))):
                if any(old[method].get(k) != new[method].get(k) for k in keys):
                    changes.append(dict(route, surface=surface))
    return changes


PUBLIC_FILES = {"openapi.json", "index.html", "doc-assets/scalar.js", "doc-assets/LICENSE"}


def public_hashes(public):
    if public.is_symlink() or not public.is_dir():
        raise ValueError("missing or invalid public directory")
    files = {}
    for path in public.rglob("*"):
        name = path.relative_to(public).as_posix()
        if path.is_symlink() or (name not in PUBLIC_FILES and name != "doc-assets"):
            raise ValueError(f"unexpected public entry: {name}")
        if path.is_file():
            files[name] = digest(path.read_bytes())
    if set(files) != PUBLIC_FILES:
        raise ValueError("incomplete public directory")
    return files


def verify_package(target):
    """Verify the private completion record against the exact directory about to be deployed."""
    report = json.loads((target / "report.json").read_bytes(), object_pairs_hook=unique)
    files = public_hashes(target / "public")
    if files != report["publicSha256"] or files["openapi.json"] != report["openapiSha256"]:
        raise ValueError("public content mismatch")
    return report


def route_index(routes):
    if not isinstance(routes, list):
        raise ValueError("expected route array")
    index = {}
    for route in routes:
        if not isinstance(route, dict) or set(route) - {"method", "path", "excluded"}:
            raise ValueError("invalid route entry")
        method, path = route.get("method"), route.get("path")
        reason = route.get("excluded")
        if (not isinstance(method, str) or not method.isupper() or
                not isinstance(path, str) or not path.startswith("/") or
                ("excluded" in route and (not isinstance(reason, str) or not reason.strip()))):
            raise ValueError("invalid route fields")
        if (method, path) in index:
            raise ValueError("duplicate route in coverage")
        index[method, path] = reason
    return index


def package_doc(source, target, archive=None, baseline=None, *, inventory=None):
    # A stale report must not certify a failed run, even if parsing fails before the first write.
    target.mkdir(parents=True, exist_ok=True)
    marker = target / "report.json"
    marker.unlink(missing_ok=True)
    with tempfile.TemporaryDirectory(dir=target) as folder:
        stage = Path(folder)
        report = build_doc(source, stage, archive, baseline, inventory)
        public = target / "public"
        if public.is_symlink() or (public / "doc-assets").is_symlink():
            raise ValueError("invalid public directory")
        (public / "doc-assets").mkdir(parents=True, exist_ok=True)
        for name in sorted(PUBLIC_FILES):
            (stage / "public" / name).replace(public / name)
        if public_hashes(public) != report["publicSha256"]:
            raise ValueError("public content changed during publication")
        (stage / "report.json").replace(marker)
    return report


def build_doc(source, target, archive, baseline, inventory=None):
    if source.stat().st_size > 2 * LIMIT + 4:
        raise ValueError("export exceeds limit")
    raw, ledger = source.read_bytes().splitlines()
    document = parse_document(raw)
    coverage = json.loads(ledger, object_pairs_hook=unique)
    operations = {(method.upper(), path) for path, item in document["paths"].items() for method in item}
    actual = route_index(coverage)
    if operations != {key for key, reason in actual.items() if reason is None}:
        raise ValueError("inconsistent route coverage")
    if inventory is not None:
        if inventory.stat().st_size > LIMIT:
            raise ValueError("route inventory exceeds limit")
        snapshot = inventory.read_bytes()
        expected = route_index(json.loads(snapshot, object_pairs_hook=unique))
        if actual != expected:
            missing = sorted(expected.keys() - actual.keys())
            extra = sorted(actual.keys() - expected.keys())
            changed = sorted(k for k in expected.keys() & actual.keys() if expected[k] != actual[k])
            raise ValueError(f"NETON_DOC_INVENTORY: missing={missing[:10]} extra={extra[:10]} changed={changed[:10]}")
    previous = parse_document(baseline.read_bytes()) if baseline else None
    status = "no-baseline" if previous is None else (
        "unchanged" if signature(previous) == signature(document) else "review-required")
    report = dict(compatibility=status, runtimeSha256=signature(document), openapiSha256=digest(raw),
                  scalar=SCALAR, scalarArchiveSha256=SHA256, coverage=coverage)
    if inventory is not None:
        report["inventorySha256"] = digest(snapshot)
    if previous is not None:
        report["changes"] = changed_surfaces(previous, document)
    public = target / "public"
    with tempfile.TemporaryDirectory() as work:
        if archive is None:
            npm = shutil.which("npm")
            if not npm:
                raise FileNotFoundError("npm is required unless --archive is provided")
            name = subprocess.check_output([npm, "pack", "--silent", "--ignore-scripts",
                                            "@scalar/api-reference@" + SCALAR], cwd=work, text=True).strip()
            archive = Path(work) / name
        assets(public / "doc-assets", archive)
    (public / "index.html").write_text(PAGE)
    (public / "openapi.json").write_bytes(raw)
    report["publicSha256"] = public_hashes(public)
    (target / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="two lines: document and coverage")
    parser.add_argument("target", type=Path)
    parser.add_argument("--archive", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--inventory", type=Path, help="independent mounted route JSON including exclusions")
    args = parser.parse_args()
    package_doc(args.source, args.target, args.archive, args.baseline, inventory=args.inventory)
    verify_package(args.target)

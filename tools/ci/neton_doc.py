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


def package_doc(source, target, archive=None, baseline=None):
    if source.stat().st_size > 2 * LIMIT + 4:
        raise ValueError("export exceeds limit")
    raw, ledger = source.read_bytes().splitlines()
    document = parse_document(raw)
    coverage = json.loads(ledger, object_pairs_hook=unique)
    operations = {(method.upper(), path) for path, item in document["paths"].items() for method in item}
    keys = {(route["method"], route["path"]) for route in coverage}
    exposed = {(route["method"], route["path"]) for route in coverage if not route.get("excluded")}
    if len(keys) != len(coverage) or operations != exposed:
        raise ValueError("inconsistent route coverage")
    previous = parse_document(baseline.read_bytes()) if baseline else None
    status = "no-baseline" if previous is None else (
        "unchanged" if signature(previous) == signature(document) else "review-required")
    report = dict(compatibility=status, runtimeSha256=signature(document), openapiSha256=digest(raw),
                  scalar=SCALAR, scalarArchiveSha256=SHA256, coverage=coverage)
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
    (target / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="two lines: document and coverage")
    parser.add_argument("target", type=Path)
    parser.add_argument("--archive", type=Path)
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    package_doc(args.source, args.target, args.archive, args.baseline)

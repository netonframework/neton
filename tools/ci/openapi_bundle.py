"""Bind an OpenAPI document to an independently observed Gradle link inventory."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile
from zipfile import ZIP_STORED, ZipFile, ZipInfo


MEMBERS = ("binding.json", "openapi.json")
LIMIT = 16 * 1024 * 1024


def digest(value):
    return hashlib.sha256(value).hexdigest()


def binding(document, inventory):
    if json.loads(document).get("openapi") != "3.2.1":
        raise ValueError("expected the original OpenAPI 3.2.1 document")
    resolved = json.loads(inventory)
    if (resolved.get("version") != 2 or not resolved.get("configuration")
            or not resolved.get("components") or not resolved.get("libraries")
            or not resolved.get("executable", {}).get("sha256")):
        raise ValueError("incomplete link inventory")
    return json.dumps({"format": 1, "openapiSha256": digest(document),
                       "inventorySha256": digest(inventory), "resolved": resolved},
                      sort_keys=True, separators=(",", ":")).encode()


def create(path, document, inventory):
    entries = (binding(document, inventory), document)
    if any(len(value) > LIMIT for value in entries):
        raise ValueError("bundle member exceeds limit")
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as output:
        temp = Path(output.name)
    try:
        with ZipFile(temp, "w") as archive:
            for name, value in zip(MEMBERS, entries, strict=True):
                entry = ZipInfo(name)
                entry.external_attr = 0o100644 << 16
                archive.writestr(entry, value, compress_type=ZIP_STORED)
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def verify(path, inventory, expected_sha256):
    if path.stat().st_size > 2 * LIMIT + 1024:
        raise ValueError("bundle exceeds limit")
    with path.open("rb") as source:
        if digest(source.read()) != expected_sha256:
            raise ValueError("bundle SHA-256 mismatch")
        source.seek(0)
        with ZipFile(source) as archive:
            if tuple(archive.namelist()) != MEMBERS or any(
                    info.file_size > LIMIT or info.compress_type != ZIP_STORED for info in archive.infolist()):
                raise ValueError("invalid bundle member set")
            document = archive.read("openapi.json")
            if archive.read("binding.json") != binding(document, inventory):
                raise ValueError("document or current resolved link inventory mismatch")
            return document


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("bundle", type=Path)
    parser.add_argument("--inventory", required=True, type=Path)
    parser.add_argument("--checksum-file", type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--document", type=Path)
    mode.add_argument("--expected-sha256")
    args = parser.parse_args()
    inventory = args.inventory.read_bytes()
    if args.document:
        create(args.bundle, args.document.read_bytes(), inventory)
        checksum = digest(args.bundle.read_bytes())
        verify(args.bundle, inventory, checksum)
        if args.checksum_file:
            args.checksum_file.write_text(checksum + "\n")
        print(checksum)
    else:
        verify(args.bundle, inventory, args.expected_sha256)


if __name__ == "__main__":
    main()

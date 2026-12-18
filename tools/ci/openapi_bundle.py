"""Bind an OpenAPI document to an independently observed Gradle link inventory."""

import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import tempfile
from zipfile import ZIP_STORED, ZipFile, ZipInfo


MEMBERS = ("binding.json", "openapi.json")

LIMIT = 16 * 1024 * 1024
UNSAFE = re.compile(r"<[/!a-zA-Z]|\]\s*[(\[]|javascript:|data:text/html", re.I)
METHODS = "get put post delete options head patch trace"
SCHEMA = ("$ref type format title description properties required additionalProperties items "
          "minimum maximum minLength maxLength minItems maxItems pattern enum const default "
          "example deprecated x-enum-descriptions oneOf anyOf allOf")


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON member")
        result[key] = value
    return result


def invalid_number(_):
    raise ValueError("non-finite JSON number")


def fields(obj, allowed):
    if not isinstance(obj, dict) or obj.keys() - set(allowed.split()):
        raise ValueError("unsupported OpenAPI structure")
    for key in ("title", "description", "summary", "example"):
        text = obj.get(key)
        if isinstance(text, str) and UNSAFE.search(text):
            raise ValueError("unsafe documentation text")


def mapping(node):
    if not isinstance(node, dict):
        raise ValueError("expected object")
    return node


def sequence(node):
    if not isinstance(node, list):
        raise ValueError("expected array")
    return node


def parse_document(raw):
    if len(raw) > LIMIT:
        raise ValueError("OpenAPI document exceeds limit")
    try:
        doc = json.loads(raw.decode("utf-8"), object_pairs_hook=unique, parse_constant=invalid_number)
        validate(doc)
    except (KeyError, RecursionError, TypeError) as exc:
        raise ValueError("malformed OpenAPI document") from exc
    return doc


def validate(doc):
    fields(doc, "openapi info tags paths components")
    if doc["openapi"] != "3.2.1":
        raise ValueError("expected the original OpenAPI 3.2.1 document")
    fields(doc["info"], "title version description")
    for key in ("title", "version"):
        if not isinstance(doc["info"][key], str) or not doc["info"][key].strip():
            raise ValueError("missing document info")
    for tag in sequence(doc.get("tags", [])):
        fields(tag, "name description")
    components = doc.get("components", {})
    fields(components, "schemas securitySchemes")
    schemas = mapping(components.get("schemas", {}))
    schemes = mapping(components.get("securitySchemes", {}))
    for scheme in schemes.values():
        fields(scheme, "type description scheme bearerFormat name in")
        if scheme["type"] not in ("http", "apiKey"):
            raise ValueError("unsupported security scheme")

    def schema(value):
        fields(value, SCHEMA)
        if "$ref" in value:
            ref = value["$ref"]
            if not isinstance(ref, str) or not ref.startswith("#/components/schemas/") or ref.removeprefix("#/components/schemas/") not in schemas:
                raise ValueError("unresolved or external schema reference")
        for child in mapping(value.get("properties", {})).values():
            schema(child)
        for key in ("items", "additionalProperties"):
            if key in value and not isinstance(value[key], bool):
                schema(value[key])
        for key in ("oneOf", "anyOf", "allOf"):
            for child in sequence(value.get(key, [])):
                schema(child)

    def content(body):
        for media in mapping(body.get("content", {})).values():
            fields(media, "schema")
            schema(media["schema"])

    for value in schemas.values():
        schema(value)
    ids = set()
    for path, item in mapping(doc["paths"]).items():
        if not path.startswith("/"):
            raise ValueError("invalid OpenAPI path")
        fields(item, METHODS)
        for op in item.values():
            fields(op, "operationId summary description deprecated tags parameters requestBody responses security")
            identifier = op["operationId"]
            if not isinstance(identifier, str) or not identifier.strip() or identifier in ids:
                raise ValueError("invalid or duplicate operationId")
            ids.add(identifier)
            for requirement in sequence(op.get("security", [])):
                if mapping(requirement).keys() - schemes.keys():
                    raise ValueError("unknown security scheme")
            for parameter in sequence(op.get("parameters", [])):
                fields(parameter, "name in required description style explode schema")
                schema(parameter["schema"])
            if "requestBody" in op:
                fields(op["requestBody"], "required content description")
                content(op["requestBody"])
            if not op["responses"]:
                raise ValueError("empty responses")
            for response in mapping(op["responses"]).values():
                fields(response, "description content")
                content(response)


def digest(value):
    return hashlib.sha256(value).hexdigest()


def binding(document, inventory):
    parse_document(document)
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

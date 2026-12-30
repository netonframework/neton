"""Offline Central bundle gate. Keep identical across standalone packagers."""
import datetime
import hashlib
import json
import os
import sys
import zipfile
from pathlib import Path

DIGESTS = ("md5", "sha1", "sha256", "sha512")


def check(paths, required=True):
    seen = set()
    compressed = expanded = coordinates = 0
    for path in paths:
        compressed += Path(path).stat().st_size
        with zipfile.ZipFile(path) as archive:
            names = set(archive.namelist())
            primary = {n for n in names if not n.endswith(tuple("." + s for s in (*DIGESTS, "asc")))}
            expected = {n + suffix for n in primary for suffix in ("", ".asc", ".md5", ".sha1", ".sha256", ".sha512")}
            if not primary or names != expected or len(names) != len(archive.infolist()) or seen & names:
                raise SystemExit("Expected six unique entries per signed artifact")
            seen.update(names)
            coordinates += len({n.rsplit("/", 1)[0] for n in primary})
            expanded += sum(i.file_size for i in archive.infolist())
            for n in primary:
                if not archive.read(n + ".asc").strip():
                    raise SystemExit("Empty signature: " + n)
                data = archive.read(n)
                for algo in DIGESTS:
                    if hashlib.new(algo, data).hexdigest().encode() != archive.read(n + "." + algo).strip():
                        raise SystemExit("Invalid checksum: " + n)
    cost = dict(files=len(seen), bytes=max(compressed, expanded), releases=len(paths))
    print(json.dumps(dict(coordinates=coordinates, zip_bytes=compressed, raw_bytes=expanded, added=cost)), file=sys.stderr)
    raw = os.getenv("CENTRAL_QUOTA_JSON")
    if not raw and not required:
        print("Offline only. CENTRAL_QUOTA_JSON not supplied.", file=sys.stderr)
        return
    try:
        q = json.loads(raw or "")
        month = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m")
        if q["month"] != month or q["group"] != "com.netonstream":
            raise ValueError()
        for k in cost:
            used, limit = q["used"][k], q["limit"][k]
            if any(type(v) is not int or v < 0 for v in (used, limit)):
                raise ValueError()
    except (ValueError, KeyError, TypeError):
        raise SystemExit("Supply current UTC month com.netonstream usage and limits in CENTRAL_QUOTA_JSON")
    projected = {k: q["used"][k] + cost[k] for k in cost}
    print(json.dumps(dict(used=q["used"], projected=projected, limit=q["limit"])), file=sys.stderr)
    over = [k for k in cost if projected[k] > q["limit"][k]]
    if over:
        raise SystemExit("Central quota exceeded: " + ", ".join(over))


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("Usage: central_quota.py bundle.zip [bundle.zip ...]")
    check(sys.argv[1:])

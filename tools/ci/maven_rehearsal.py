"""Local immutable Maven mirror rehearsal. No remote writes or cloud credentials."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile

from candidate_artifacts import require, verify_repository, verify_signature

IO_TARGETS = """androidnativearm32 androidnativearm64 androidnativex64 androidnativex86
iosarm64 iossimulatorarm64 iosx64 jvm linuxarm64 linuxx64 macosarm64 mingwx64""".split()
IO = {owner + suffix: owner for owner in ("io", "io-testkit")
      for suffix in [""] + ["-" + target for target in IO_TARGETS]}
HASHES = ("md5", "sha1", "sha256", "sha512")


def priority(key):
    module = key.split("/")[2]
    level = 3 if module == "neton-bom" else 2 if module in ("io", "neton") else (
        0 if module.rsplit("-", 1)[-1] in IO_TARGETS else 1)
    return level, key.endswith((".pom", ".module")), key


def check_target(root, key, digest):
    path = root / key
    require(root in path.parents and ".." not in path.parts and path.resolve() == path
            and not path.is_symlink(), f"Unsafe path: {key}")
    if path.exists():
        require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, f"Immutable conflict: {key}")
    return path


def replay(root, objects, apply=False):
    root = Path(root).resolve()
    plan = {key: hashlib.sha256(data).hexdigest() for key, data in objects.items()}
    for key, digest in plan.items():
        check_target(root, key, digest)
    if apply:
        for key in sorted(plan, key=priority):
            path = check_target(root, key, plan[key])
            if not path.exists():
                path.parent.mkdir(parents=True, exist_ok=True)
                with tempfile.NamedTemporaryFile(dir=path.parent) as tmp:
                    tmp.write(objects[key])
                    tmp.flush()
                    os.fsync(tmp.fileno())
                    try:
                        os.link(tmp.name, path)
                    except FileExistsError:
                        pass
                check_target(root, key, plan[key])
    return plan


def prepare(repo, project, version, verifier):
    require(re.fullmatch(r"[0-9][A-Za-z0-9.-]*", version) and "SNAPSHOT" not in version,
            "Expected fixed version")
    inventory = IO if project == "io" else None
    result = verify_repository(repo, version, verifier, inventory=inventory)
    return collect(repo, result)


def collect(repo, result):
    objects = {}
    for item in result["files"]:
        key = item["path"]
        data = (repo / key).read_bytes()
        require(hashlib.sha256(data).hexdigest() == item["sha256"], "Source changed")
        if key.endswith((".pom", ".module")):
            require(b"SNAPSHOT" not in data, f"Snapshot dependency: {key}")
        objects[key] = data
        objects[key + ".asc"] = (repo / (key + ".asc")).read_bytes()
        for algorithm in HASHES:
            name = key + "." + algorithm
            digest = hashlib.new(algorithm, data).hexdigest().encode()
            if (repo / name).exists():
                require((repo / name).read_bytes().strip().lower() == digest, f"Bad digest: {name}")
            objects[name] = digest
    return objects


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("project", choices=["io", "neton"])
    parser.add_argument("version")
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--gpg-home", required=True)
    parser.add_argument("--fingerprint", required=True)
    parser.add_argument("--apply-local", action="store_true")
    args = parser.parse_args()
    require(re.fullmatch("[A-F0-9]{40}", args.fingerprint), "Expected full signer fingerprint")
    objects = prepare(args.source, args.project, args.version,
                      lambda file: verify_signature(file, args.gpg_home, args.fingerprint))
    plan = replay(args.destination, objects, args.apply_local)
    print(json.dumps(dict(project=args.project, version=args.version, signer=args.fingerprint,
                          count=len(plan), bytes=sum(map(len, objects.values())), sha256=plan),
                     sort_keys=True))


if __name__ == "__main__":
    main()

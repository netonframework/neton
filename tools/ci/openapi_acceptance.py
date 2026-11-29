"""Run the Native Billing fixture and retain its bound OAS and external client evidence."""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess

from openapi_bundle import create, digest, verify


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    repository = Path(__file__).resolve().parents[2]
    env = dict(os.environ, NETON_OPENAPI_EXTERNAL_DIR=str(output),
               NETON_OPENAPI_EXTERNAL_HARNESS=str(Path(__file__).with_name("openapi_external_wire.py").resolve()))
    with (output / "gradle.log").open("w") as log:
        subprocess.run(
            ["./gradlew", "-Pnetonstream.local=false", "--warning-mode=fail", "--console=plain",
             ":neton-http:macosArm64Test", "--tests", "*GeneratedOpenApiWireTest*",
             ":neton-http:writeContractLinkInventory"],
            cwd=repository, env=env, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=600,
        )
    inventory_path = output / "link-inventory.json"
    shutil.copyfile(repository / "neton-http/build/openapi/link-inventory.json", inventory_path)
    inventory = inventory_path.read_bytes()
    bundle = output / "contract.zip"
    create(bundle, (output / "openapi.json").read_bytes(), inventory)
    checksum = digest(bundle.read_bytes())
    verify(bundle, inventory, checksum)
    for mismatch in ("variant", "linked-binary"):
        altered = json.loads(inventory)
        if mismatch == "variant":
            altered["components"][0]["variant"] += "-different"
        else:
            altered["executable"]["sha256"] = "0" * 64
        try:
            verify(bundle, json.dumps(altered).encode(), checksum)
        except ValueError as error:
            if str(error) != "document or current resolved link inventory mismatch":
                raise
        else:
            raise RuntimeError(f"Accepted mismatched {mismatch}")
    (output / "contract.sha256").write_text(checksum + "\n")
    print("NETON_OPENAPI_BUNDLE_OK", checksum)


if __name__ == "__main__":
    main()

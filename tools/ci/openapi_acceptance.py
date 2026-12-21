"""Run the Native Billing fixture and retain its bound OAS and external client evidence."""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

from openapi_bundle import create, digest, verify


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--verify-relocation", action="store_true",
                        help="Rebuild with the same controller under a different source path and filename")
    args = parser.parse_args()
    output = args.output.resolve()
    repository = Path(__file__).resolve().parents[2]
    run_fixture(repository, output)
    if args.verify_relocation:
        with tempfile.TemporaryDirectory() as work:
            source = Path(work) / "moved"
            source.mkdir()
            original = repository / "examples/ksp-incremental/billing/src/commonMain/kotlin/Billing.kt"
            shutil.copyfile(original, source / "RelocatedBilling.kt")
            moved = output / "relocated"
            run_fixture(repository, moved, f"-Pgate.billingSources={source}")
            generated = repository / "examples/ksp-incremental/billing/build/generated/ksp/macosArm64"
            manifest, = generated.rglob("BillingModuleManifest.kt")
            if "BillingContractController.create (RelocatedBilling.kt:" not in manifest.read_text():
                raise RuntimeError("The controller was not regenerated from the relocated source")
            if (output / "openapi.json").read_bytes() != (moved / "openapi.json").read_bytes():
                raise RuntimeError("Source relocation changed the OpenAPI document or operation IDs")
            inventories = [(folder / "link-inventory.json").read_bytes() for folder in (output, moved)]
            before, after = ([entry["bytes"] for entry in json.loads(raw)["components"]
                              if entry["component"] == "project ':examples:ksp-incremental:billing'"]
                             for raw in inventories)
            if not before or not after or before == after:
                raise RuntimeError("Expected relocated Billing klib bytes to change")
            original_sha = (output / "contract.sha256").read_text().strip()
            try:
                verify(output / "contract.zip", inventories[1], original_sha)
            except ValueError as error:
                if str(error) != "document or current resolved link inventory mismatch":
                    raise
            else:
                raise RuntimeError("Relocated dependency accepted the old bundle")
            print("NETON_OPENAPI_RELOCATION_OK")


def run_fixture(repository, output, *properties):
    output.mkdir(parents=True, exist_ok=False)
    env = dict(os.environ, NETON_OPENAPI_EXTERNAL_DIR=str(output),
               NETON_OPENAPI_EXTERNAL_HARNESS=str(Path(__file__).with_name("openapi_external_wire.py").resolve()))
    with (output / "gradle.log").open("w") as log:
        subprocess.run(
            ["./gradlew", *properties, "-Pnetonstream.local=false", "--warning-mode=fail", "--console=plain",
             ":neton-http:macosArm64Test", "--rerun", "--tests", "*GeneratedOpenApiWireTest*",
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

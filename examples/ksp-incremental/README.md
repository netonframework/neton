# KSP Native incremental release gate

This is a public Framework-only fixture. It needs no running database and no
Application or product module. `AnchorTable` and each temporary table must compile
and link using the real database API and the real KSP processor.

Run on a fresh checkout on the corresponding native host:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 tools/ci/ksp_incremental_gate.py \
  --target macosArm64 --output /new/absolute/evidence-directory
```

Targets: `macosArm64`, `linuxX64`, `linuxArm64`, `mingwX64`. Kotlin/Native cannot run its compiler on Linux ARM64:
that target builds on Linux x64 with `--defer-native-execution`, then a native ARM64
job uses `--run-artifact` to verify SHA, all five binary hashes, and execution.
Cross-compilation alone leaves `passed: false`; both jobs are mandatory.
The runner retains each build log and an evidence
manifest. Its external test source directory is created for this run only; tracked
sources are not edited. One output tree is reused for clean/no-op/add/modify/delete;
build-cache restoration is disabled, and no clean occurs between stages.

Generated files are outputs, never edited. Deletion must remove generated entity
files and any aggregate references. Each stage executes the linked Native binary.
An initial ABI dump is a review candidate, not an automatic stable API approval.

### OpenAPI wire fixture

On macOS arm64, run the cross-module Billing fixture with a fresh evidence directory:

```sh
python3 -B tools/ci/openapi_acceptance.py --output /new/absolute/evidence-directory
```

Pass `--verify-relocation` to repeat the run with a renamed controller source
in a temporary directory. The generated manifest must identify the new source,
while the OpenAPI document, including implicit operation IDs, stays byte-identical.

The gate runs a real loopback server, validates its unchanged OpenAPI 3.2.1
description with Redocly CLI 2.84.0, and compiles the generated client using
TypeScript 5.9.3. The client must observe both a valid response and a rejected
request. The bundle binds the document to the selected Gradle artifacts and
the actual test link inputs and executable. Verification requires an independent
current link inventory and the expected outer bundle digest; the embedded
inventory is not a trust anchor. This fixture does not replace the Native
incremental gate above or certify arbitrary production profiles.

### OpenAPI route cache regression

Run `python3 tools/ci/openapi_incremental.py --target macosArm64` (or linuxX64).
Use an idle checkout. The script creates temporary source, Gradle project cache and
billing build directories. It requires a FROM-CACHE hit after relocating the sources.
It compares every GET declaration with the registered path and the count of wire
metadata providers. Both empty and restored outputs must match a clean build.
The additional source is written before invoking KSP. This does not simulate a
second processor producing a new controller within the same compilation.

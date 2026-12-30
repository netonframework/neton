# Releasing

Every module is published from one macOS host; the MinGW C bridge is cross-compiled with
clang and the msys2 sysroot that Kotlin/Native downloads, so no Windows machine is needed.

## Prerequisites

Publication is not release acceptance. The canonical
[1.0 release gate](https://netonframework.github.io/zh-hans/spec/release-gate)
requires evidence from the exact committed candidate, not an edited developer checkout.
Native macOS, Linux and Windows CI and real Redis/PostgreSQL contracts are necessary;
they do not replace the public reference application's release-binary migration and
two-cycle shutdown/resource-release evidence. A private product is never a prerequisite.

The `postgres-contracts` Backend CI job provisions its own PostgreSQL database and runs
`:neton-database:linuxX64Test` with `NETON_DB_TEST_REQUIRED=true`. This flag makes missing
credentials a failure, not an optional-test pass. The gate only accepts a loopback URI
whose database name begins with `neton_gate_`; use a disposable database with no user data.
It checks numeric decoding, migration replay/checksum drift, commit, nested rollback,
cancellation propagation and overlapping independent transactions. Reports are retained
as an artifact named with the candidate commit. This database suite does **not** prove
application lifecycle shutdown or zero connections after SIGTERM.

The public fixture is [examples/release-gate](examples/release-gate/README.md). The
`Reference release` matrix requires macOS ARM64, Linux x64 and Windows x64. Each builds twice,
migrates an isolated PostgreSQL cluster, and checks two healthy start/graceful-stop cycles and
zero connections before teardown. The
`Neton release gates` aggregate requires this matrix and all framework/service/native jobs on
the same commit; failed or skipped prerequisites cannot pass. Evidence is retained under
the candidate SHA. Each platform needs its own passing evidence; the historical macOS-only
result cannot satisfy the expanded matrix or Maven Central publication acceptance. Never substitute downstream product-specific
build or deployment results for missing reference evidence.

`~/.gradle/gradle.properties`:

```
sonatypeUsername=<Central Portal user token>
sonatypePassword=<Central Portal user token password>
signingInMemoryKey=<base64 PGP secret key>
signingInMemoryKeyPassword=<key passphrase>
```

The signing public key must be on a keyserver (`keyserver.ubuntu.com` or `keys.openpgp.org`).

## 1.2.0-beta.1 publication order

Use Kotlin 2.5.0. Publish the independent protocol releases in dependency order.
Verify the preceding coordinates from Central before building the next release.

| Repository | Version | Root artifacts |
| --- | --- | --- |
| io | 0.5.0 | io, io-testkit |
| http | 0.4.0 | http |
| websocket | 0.4.0 | websocket |
| tls | 0.4.0 | tls, tls-http, tls-websocket |
| neton | 1.2.0-beta.1 | 17 Native modules, neton-ksp and neton-bom |

Keep the OpenSSL wrapper at 4.1.0-1. Reconcile its composite-build revision
with the published tag before declaring the protocol baseline complete.
Record the actual tag revisions and verified Central hashes in the release baseline.
Keep the last stable framework inventory separate from the beta ABI inventory.

For Portal uploads, use the production signing configuration and bundle each
clean staged repository separately. For example, run this from the framework checkout.

```sh
python3 scripts/central-release.py bundle --repo build/staging-repo \
  --version 1.2.0-beta.1 --name neton --modules neton
```

Run the quota check below before submitting the archive at https://central.sonatype.com/publishing/deployments
and review the deployment inventory and validation status before publishing.
Browser login replaces the API upload token only. It does not sign the files.

## Publish

### Candidate API/ABI and generated-code gates

Before any publication, `checkKotlinAbi` compares the compiled APIs of all 18
published Kotlin modules with their committed `api/` dumps. `neton-bom` is
validated as publication metadata, not an executable ABI; the experimental
Geario adapter is excluded from publication. ABI target inference is disabled.
The complete check runs on macOS with Kotlin/Native's bundled Linux cross-toolchain;
foreign-target compilation is not a runtime acceptance claim.

```sh
python3 tools/ci/verify_abi_policy.py
./gradlew -Pnetonstream.local=false checkKotlinAbi
./gradlew -Pnetonstream.local=false -Pneton.database.driver=mysql :neton-database:checkKotlinAbi
./gradlew -Pnetonstream.local=false -Pneton.database.driver=sqlite :neton-database:checkKotlinAbi
```

`updateKotlinAbi` is a developer review operation, never a CI repair step. Review
the stability policy in `tools/ci/api-stability.json` and run
`python3 tools/ci/verify_api_stability.py` plus
`python3 tools/ci/source_compat_gate.py --target macosArm64`. Source compatibility
includes mandatory rejection of internal/experimental APIs without opt-in and of
process-global identity access. ABI dumps alone do not cover these contracts.

Review
signature changes and downstream consumers before updating a dump. The initial
beta25 snapshots establish a candidate comparison point, not a declaration that
1.0 is ready or a promise that every beta signature will survive stable review.
No filters hide currently public implementation classes from the comparison.
The database policy rejects raw sqlx4k types and forbidden legacy persistence
APIs. Before this baseline, the unused public raw-executor accessor was removed;
DDL now uses the current DbContext and has a real transaction-rollback contract.

The [KSP incremental fixture](examples/ksp-incremental/README.md) separately
requires clean/no-op/add/modify/delete builds and Native execution. Linux ARM64
is cross-built on a supported compiler host and executed on an ARM64 runner;
cross-build evidence alone is explicitly incomplete. A failed/skipped platform
blocks the release aggregate. All of this is independent of downstream products.

### Local signed candidate rehearsal (does not publish)

On a clean macOS ARM64 publisher checkout, run:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 tools/ci/candidate_gate.py \
  --pg-bin "$(brew --prefix postgresql@16)/bin" \
  --output /tmp/neton-candidate-evidence
```

The output directory must not already exist. The gate uses a fresh Gradle home
and an ephemeral test signing key, stages all 87 expected coordinates locally,
verifies signatures/checksums/metadata/BOM, and builds the public reference
fixture as an independent artifact-only consumer twice. It then runs migrations
and both shutdown cycles. Its database, Doc, Durable and Saga dependencies are intentionally versionless
to exercise the published entry module's BOM. CI retains logs, repository,
public test key and an evidence manifest, never the private key or Gradle home.

This is a prepublication rehearsal, not production-key approval or proof that
Central serves those artifacts. It never creates a release tag or uploads to
Central. The source-built three-platform runtime matrix remains a separate
requirement; this consumer rehearsal currently executes on macOS ARM64.

Before release, disable source substitution and run the same tests against the exact
published dependencies: `-Pnetonstream.local=false`.
Publishing tasks reject source substitution, including Maven Local and staging output.
Do not substitute a sibling checkout to hide an unavailable dependency version.

Development CI checks out revisions from `tools/ci/protocol-sources.lock` using
`bash tools/ci/checkout-protocols.sh`. The script never resets existing checkouts.
Run source integration tests with `-Pnetonstream.local=true
-Pnetonstream.local.openssl=true -PnativeTargets=all`; declaring all OpenSSL target
variants does not require compiling all targets when only host test tasks are requested.
Source-stack test success is not evidence that a Central-only consumer can build.

Use the Central Portal bundle upload. Do **not** use the OSSRH staging endpoint
(`publishAllPublicationsToSonatypeCentralRepository`): that API keys its implicit staging
repository by client IP, and an exit-IP change during the seven-minute upload (a TUN-mode
proxy failing over, for example) silently splits the release across two staging repositories.
The 1.0.0-beta1 release was published in two halves for exactly this reason. The bundle
upload is a single request and cannot split.

```bash
# 1. Build, sign and lay out every publication under build/staging-repo
./gradlew -Pnetonstream.local=false publishAllPublicationsToStagingLocalRepository

# 2. Select only the intended version in a clean staging repository
args=(--repo build/staging-repo --version "$VERSION" --name neton --modules neton)
python3 scripts/central-release.py bundle "${args[@]}"
# 3. Refresh organization usage and limits from Usage Center before each upload
export CENTRAL_QUOTA_JSON="$(cat "$QUOTA_FILE")"
python3 scripts/central_quota.py "build/neton-$VERSION.zip"
# 4. Only for an authorized release
python3 scripts/central-release.py upload "${args[@]}"
python3 scripts/central-release.py status --id "$DEPLOYMENT_ID"
# 5. Only after VALIDATED and inventory review
python3 scripts/central-release.py publish --id "$DEPLOYMENT_ID"
```

Set VERSION to the target version. QUOTA_FILE stores a current Usage Center snapshot.
Replace all sample numbers and the UTC month with actual values before use.

```json
{"month":"YYYY-MM","group":"com.netonstream","used":{"files":0,"bytes":0,"releases":0},"limit":{"files":1000,"bytes":80000000,"releases":7}}
```

Each primary file keeps its signature and four checksums. Never zip staging directly.
The offline gate accepts multiple ZIPs, budgets one release per ZIP and uses the larger
of total compressed and expanded sizes. Include pending deployments in usage, serialize
uploads and refresh after each one. The estimate does not reserve capacity.
Publishing to Central is irreversible.

## After publishing

- Tag: `git tag -a v<version> -m "Neton <version>" && git push origin v<version>`
- Verify from a clean project that resolves only from `mavenCentral()`:
  `implementation("com.netonstream:neton:<version>")` plus one versionless module.

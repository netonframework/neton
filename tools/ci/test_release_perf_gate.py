"""Synthetic gate inputs only; never use these numbers as release thresholds."""
import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from release_perf_gate import evaluate, read_json, sha256


SOURCE, PLAN, CANDIDATE = "a" * 40, "a" * 64, "b" * 64
VERSION = "1.2.0-candidate.fixture"


class GateTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.candidate = {"passed": True, "revision": SOURCE, "version": VERSION, "repository": {"files": []}}
        libs = {}
        for owner in ("neton-http", "neton-websocket"):
            module = owner + "-linuxx64"
            filename = f"{module}-{VERSION}.klib"
            data = "c" * 64 if owner == "neton-http" else "d" * 64
            self.candidate["repository"]["files"].append({
                "path": f"com/netonstream/{module}/{VERSION}/{filename}", "sha256": data,
            })
            libs[owner] = dict(kind="file", name=filename, sha256=data)
        builds = {}
        for label in ("baseline", "candidate"):
            services = {}
            for service, owners in (("web", tuple(libs)), ("downstream", ("neton-http",))):
                key = f"{label}-{service}"
                binary = self.file(key + ".bin")
                inventory = {
                    "version": 2, "target": "linuxX64", "configuration": "linuxX64CompileKlibraries",
                    "executable": dict(kind="file", name=binary["path"], sha256=binary["sha256"]),
                    "libraries": [libs[owner] for owner in owners], "components": [
                        {"component": f"com.netonstream:{owner}:{VERSION}", "variant": "native",
                         "attributes": {"org.jetbrains.kotlin.platform.type": "native"}, "bytes": libs[owner]}
                        for owner in owners],
                }
                services[service] = dict(binary=binary, config=self.file(key + ".config"), workers=2,
                                         gc={"mode": "fixture"}, linkInventory=self.file(
                                             key + ".link.json", json.dumps(inventory)))
            builds[label] = dict(revision=SOURCE if label == "candidate" else "b" * 40, version=VERSION,
                                 mode="release", cleanSource=True, compiler="fixture",
                                 allocationMeasurement="fixture", buildLog=self.file(label + ".log"),
                                 services=services)
        self.plan = dict(schemaVersion=1, builds=builds, candidateEvidenceSha256=CANDIDATE, profiles={},
                         loadHost="fixture-load", serverHosts={
                             "fixture-server": dict(cpuTopology="fixture", cpuset="0-1", cpuQuota="max",
                                                    platform="fixture-linux")})
        self.report = dict(schemaVersion=1, planSha256=PLAN, candidateEvidenceSha256=CANDIDATE, profiles={})
        for profile in ("http", "websocket", "mixed"):
            protocols = {profile: "web"} if profile != "mixed" else {"http": "downstream", "websocket": "web"}
            lanes = {kind: dict(protocol=kind, service=service, minCompleted=5, maxErrors=0,
                                maxTimeouts=0, maxP99Ms=20, maxP99Ratio=1.1)
                     for kind, service in protocols.items()}
            case = dict(lanes=lanes, serviceHosts={service: "fixture-server" for service in protocols.values()},
                        durationSeconds=2, maxDurationDriftSeconds=0, warmupSeconds=1, maxSampleGapSeconds=1,
                        maxLoadCpuPct=75, maxOtherServerCpuPct=10, validPairs=2, maxAttempts=4,
                        workload=self.file(profile + "-workload"), loadTool=self.file(profile + "-load-tool"),
                        limits={metric: {"max": 1e12, "ratio": 1.1} for metric in (
                            "p99Ms", "cpuUsPerOperation", "peakRssBytes", "allocatedBytesPerOperation")})
            case["limits"]["rps"] = {"min": 1, "ratio": 0.9}
            self.plan["profiles"][profile] = case
            self.report["profiles"][profile] = [self.pair(profile, n) for n in (1, 2)]

    def file(self, path, content=None):
        file = self.root / path
        file.write_text(content if content is not None else path, encoding="utf-8")
        return {"path": path, "sha256": sha256(file)}

    def pair(self, profile, n):
        case = self.plan["profiles"][profile]
        rows = []
        for label in (("baseline", "candidate") if n % 2 else ("candidate", "baseline")):
            services = self.plan["builds"][label]["services"]
            binaries = {name: services[name]["binary"]["sha256"] for name in case["serviceHosts"]}
            rows.append(dict(
                variant=label, loadHost=self.plan["loadHost"], serverHosts=copy.deepcopy(self.plan["serverHosts"]),
                serviceHosts=case["serviceHosts"].copy(), binariesBefore=binaries, binariesAfter=binaries.copy(),
                allocationBinaries=binaries.copy(),
                configs={name: services[name]["config"]["sha256"] for name in binaries},
                runtime={name: {"workers": services[name]["workers"], "gc": services[name]["gc"]}
                         for name in binaries},
                loadToolSha256=case["loadTool"]["sha256"], workloadSha256=case["workload"]["sha256"],
                rawLog=self.file(f"{profile}-{n}-{label}.log"), exitCode=0, elapsedSeconds=2, warmupSeconds=1,
                lanes={name: dict(completed=10, validated=10, errors=0, timeouts=0, p99Ms=2)
                       for name in case["lanes"]},
                p99Ms=2, serverCpuSeconds=1, peakRssBytes=64, allocatedBytes=16,
                isolationSamples=[
                    dict(atSeconds=offset, loadCpuPct=20, otherServerCpuPct={"fixture-server": 0},
                         completedSincePrevious=dict.fromkeys(case["lanes"], 5 if offset else 0))
                    for offset in (0, 1, 2)
                ]))
        return dict(attempt=n, rows=rows)

    def evaluate(self):
        return evaluate(self.plan, self.report, self.root, self.candidate, PLAN, CANDIDATE)

    def row(self, profile="mixed"):
        return self.report["profiles"][profile][0]["rows"][1]

    def test_paired_real_count_and_noisy_pair_preserved(self):
        self.assertEqual(self.evaluate()["mixed"][0]["metrics"]["candidate"]["rps"], 10)
        self.row()["isolationSamples"][1]["loadCpuPct"] = 99
        self.report["profiles"]["mixed"].append(self.pair("mixed", 3))
        self.assertEqual([pair["noisy"] for pair in self.evaluate()["mixed"]], [True, False, False])

    def test_missing_coverage(self):
        del self.report["profiles"]["websocket"]
        with self.assertRaisesRegex(ValueError, "coverage incomplete"):
            self.evaluate()

    def test_mixed_is_not_serial_http_then_websocket(self):
        window = self.row()["isolationSamples"]
        window[1]["completedSincePrevious"] = dict(http=10, websocket=0)
        window[2]["completedSincePrevious"] = dict(http=0, websocket=10)
        with self.assertRaisesRegex(ValueError, "together"):
            self.evaluate()

    def test_rejects_warmup_samples_or_counter_mismatch(self):
        self.row()["isolationSamples"][0]["completedSincePrevious"]["http"] = 1
        with self.assertRaisesRegex(ValueError, "Warmup"):
            self.evaluate()
        self.row()["isolationSamples"][0]["completedSincePrevious"]["http"] = 0
        self.row()["isolationSamples"][2]["completedSincePrevious"]["http"] = 0
        with self.assertRaisesRegex(ValueError, "Interval totals"):
            self.evaluate()

    def test_candidate_revision_and_digest_are_both_bound(self):
        self.report["candidateEvidenceSha256"] = "c" * 64
        with self.assertRaisesRegex(ValueError, "pinned signed candidate"):
            self.evaluate()
        self.report["candidateEvidenceSha256"] = CANDIDATE
        self.plan["builds"]["candidate"]["revision"] = "c" * 40
        with self.assertRaisesRegex(ValueError, "source/version mismatch"):
            self.evaluate()

    def test_gate_rejects_debug_or_unpublished_link(self):
        candidate = self.plan["builds"]["candidate"]
        candidate["mode"] = "debug"
        with self.assertRaisesRegex(ValueError, "release builds"):
            self.evaluate()
        candidate["mode"] = "release"
        self.candidate["repository"]["files"][0]["sha256"] = "e" * 64
        with self.assertRaisesRegex(ValueError, "signed candidate"):
            self.evaluate()

    def test_executable_must_not_change_or_reuse_raw_log(self):
        row = self.row("http")
        digest = row["binariesAfter"]["web"]
        row["binariesAfter"]["web"] = "f" * 64
        with self.assertRaisesRegex(ValueError, "binary digest drift"):
            self.evaluate()
        row["binariesAfter"]["web"] = digest
        row["rawLog"] = self.report["profiles"]["http"][0]["rows"][0]["rawLog"]
        with self.assertRaisesRegex(ValueError, "reused"):
            self.evaluate()

    def test_loopback_label_and_sampling_gaps_fail(self):
        self.row()["loadHost"] = "fixture-server"
        with self.assertRaisesRegex(ValueError, "isolation"):
            self.evaluate()
        self.row()["loadHost"] = "fixture-load"
        self.row()["isolationSamples"].pop(1)
        with self.assertRaisesRegex(ValueError, "Missing, duplicate"):
            self.evaluate()

    def test_failing_attempt_is_not_discarded_as_noise(self):
        self.row()["isolationSamples"][1]["loadCpuPct"] = 99
        self.row()["lanes"]["http"]["timeouts"] = 1
        with self.assertRaisesRegex(ValueError, "timeouts"):
            self.evaluate()

    def test_successful_responses_must_be_validated(self):
        self.row()["lanes"]["websocket"]["validated"] = 9
        with self.assertRaisesRegex(ValueError, "missing response validation"):
            self.evaluate()

    def test_hides_neither_tail_regression_nor_identical_order(self):
        self.row()["lanes"]["websocket"]["p99Ms"] = 3
        with self.assertRaisesRegex(ValueError, "websocket p99"):
            self.evaluate()
        self.row()["lanes"]["websocket"]["p99Ms"] = 2
        self.report["profiles"]["mixed"][1]["rows"].reverse()
        with self.assertRaisesRegex(ValueError, "order mismatch"):
            self.evaluate()

    def test_policy_pin_and_raw_artifact_tampering(self):
        self.report["planSha256"] = "d" * 64
        with self.assertRaisesRegex(ValueError, "frozen plan"):
            self.evaluate()
        self.report["planSha256"] = PLAN
        (self.root / self.row()["rawLog"]["path"]).write_text("tampered", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Evidence digest mismatch"):
            self.evaluate()

    def test_duplicate_json_keys_rejected(self):
        ref = self.file("duplicate.json", '{"passed":false,"passed":true}')
        with self.assertRaisesRegex(ValueError, "Duplicate JSON"):
            read_json(self.root / ref["path"])

    def test_same_runtime_and_timed_window_required(self):
        row = self.row("http")
        row["runtime"]["web"]["workers"] = 4
        with self.assertRaisesRegex(ValueError, "configuration drift"):
            self.evaluate()
        row["runtime"]["web"]["workers"] = 2
        row["allocationBinaries"]["web"] = "f" * 64
        with self.assertRaisesRegex(ValueError, "different executable"):
            self.evaluate()
        row["allocationBinaries"]["web"] = row["binariesBefore"]["web"]
        row["elapsedSeconds"] = 3
        with self.assertRaisesRegex(ValueError, "outside frozen"):
            self.evaluate()

    def test_cli_rejects_unpinned_plan_and_writes_failure(self):
        self.file("plan.json", json.dumps(self.plan))
        output = self.root / "verdict.json"
        result = subprocess.run([
            sys.executable, "-B", str(Path(__file__).with_name("release_perf_gate.py")),
            "--plan", str(self.root / "plan.json"), "--plan-sha256", PLAN,
            "--candidate", str(self.root), "--candidate-sha256", CANDIDATE,
            "--report", str(self.root / "missing.json"), "--artifacts", str(self.root),
            "--gpg-home", str(self.root), "--output", str(output),
        ], capture_output=True, text=True, check=False)
        self.assertEqual(result.returncode, 1, result.stderr)
        verdict = read_json(output)
        self.assertIs(verdict["passed"], False)
        self.assertIn("Pinned JSON digest mismatch", verdict["failure"])


if __name__ == "__main__":
    unittest.main()

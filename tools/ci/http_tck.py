"""B1-05. Require both the shipping HTTP adapter and a rejected buffering fake."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

CASES = {
    "neton.http.conformance.CancellationConformanceTest": ("rejectsLostCancellationAndLeakedResources",),
    "neton.http.engine.default.NetonStreamConformanceTest": ("streamingReleasesChunksAsProduced",),
    "neton.http.conformance.BufferedEngineIsRejectedTest": ("bufferingEngineFailsTheStreamingCheck",),
    "neton.http.engine.default.LifecycleSafetyTest": (
        "cancelledStartupStopsTheWorkerAndReleasesPort",
        "cancelledStopStillCompletesCleanup",
        "repeatedDisconnectReturnsEveryAdmission",
        "disconnectBeforeHeadersCancelsHandlerWithoutRequestTimeout",
        "h2DisconnectBeforeHeadersCancelsHandler",
        "growthIsRejectedBeforeAllocationAndReleasesTheReservation",
        "admissionRejectsBeforeReadingAndCancellationReturnsReservation",
    ),
}


def verified(data, target, suite):
    tree = ET.fromstring(data)
    expected = [f"{method}[{target}]" for method in CASES[suite]]
    tests = tree.findall("testcase")
    return (tree.get("name") == f"{target}Test.{suite}"
            and len(tests) == int(tree.get("tests", -1))
            and all(tree.get(key) == "0" for key in ("errors", "failures", "skipped"))
            and all(sum(case.get("name") == name for case in tests) == 1 for name in expected)
            and not any(node.tag in ("skipped", "failure", "error") for node in tree.iter()))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", choices=["macosArm64", "linuxX64"], required=True)
    target = parser.parse_args().target
    root = Path(__file__).resolve().parents[2]
    output = root / "build/source-compat" / target
    output.mkdir(parents=True, exist_ok=True)
    report = output / "http.json"
    result = dict(caseId="B1-05", target=target, status="BLOCKED", evidence={}, required=CASES)
    report.write_text(json.dumps(result))
    task = f":neton-http:{target}Test"
    filters = [arg for suite in CASES for arg in ("--tests", "*" + suite + "*")]
    with (output / "http.log").open("w") as log:
        run = subprocess.run([str(root / "gradlew"), "--console=plain", "--no-build-cache",
                              "-Pnetonstream.local=false", f"-Pgate.target={target}", task, "--rerun", *filters],
                             cwd=root, stdout=log, stderr=subprocess.STDOUT, timeout=1200)
    if run.returncode or f"> Task {task}" not in (output / "http.log").read_text().splitlines():
        raise RuntimeError("HTTP TCK did not complete; see " + str(output / "http.log"))
    for suite in CASES:
        name = f"TEST-{target}Test.{suite}.xml"
        data = (root / "neton-http/build/test-results" / (target + "Test") / name).read_bytes()
        if not verified(data, target, suite):
            raise RuntimeError(f"Missing or invalid test results for {suite}")
        (output / name).write_bytes(data)
        result["evidence"][name] = hashlib.sha256(data).hexdigest()
    result["status"] = "PASS"
    report.write_text(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()

"""Provider-independent assertions and the Consul reference driver."""
import json
import os
from pathlib import Path
import subprocess
import sys
import time


def require_group(state, release, pair, cold):
    if state[:4] != [release, pair, pair, cold]:
        raise AssertionError("Unexpected release or mixed configuration group")


def require_members(actual, expected):
    if sorted(actual) != sorted(expected):
        raise AssertionError("Unexpected service membership")


def require_redacted(outputs, markers):
    for output in outputs:
        if any(marker and marker in output for marker in markers):
            raise AssertionError("Diagnostic contains protected data")


def precedence_and_rejection(publish, start, state, applied, stop, wait, rejected):
    """start(label, lane, ...) isolates the two readers and returns a driver handle."""
    publish("Base", "base", environment="", extra='optional = "present"\n')
    base = start("base", 1)
    assert state(base)[4:] == ["base", "base", "present"]
    publish("A", "a")
    applied(base, "A")
    assert state(base)[-1] == "default"
    stop(base)
    a = start("one", 0, "variable")
    b = start("two", 1, "variable", "cli")
    for node, value in ((a, "variable"), (b, "cli")):
        view = state(node)
        require_group(view, "A", "a", "cold0")
        assert view[4:] == [value, value, "default"]
    plain = start("plain", 1)
    assert state(plain)[4:6] == ["env", "env"]
    stop(plain)
    for index, defect in enumerate(("missing", "digest", "validate")):
        publish(f"bad{index}", "bad", defect=defect)
        for node in (a, b):
            wait(lambda: rejected(node, f"bad{index}"), f"{defect} rejected")
            require_group(state(node), "A", "a", "cold0")
    return a, b


def run(binary, output):
    if not __debug__:
        raise RuntimeError("Assertions required")
    root = Path(__file__).resolve().parent
    report = dict(provider="consul", revision=os.environ["GITHUB_SHA"], target="linuxX64",
                  version=subprocess.check_output(["consul", "version"], text=True).splitlines()[0],
                  deployment="single-agent-dev", acl="default-deny", timeout_seconds=300,
                  driver_retries=0, checks=[], passed=False)
    for script, markers in (
        ("consul_contract.py", ["Consul registry contract passed"]),
        ("external_config_contract.py", [f"CFG-0{i} " for i in range(1, 6)] +
         ["B5_WATCH_OK", "B5_CACHE_OK", "B5_DIAGNOSTICS_OK"]),
        ("consul_neton_contract.py", ["CONSUL_NETON_REGISTRY_OK"]),
    ):
        args = [] if script == "consul_contract.py" else [str(binary.resolve())]
        start = time.monotonic()
        result = subprocess.run([sys.executable, "-Bu", str(root / script), *args],
                                stdout=subprocess.PIPE, text=True, timeout=300)
        seen = [m for m in markers if any(line.startswith(m) for line in result.stdout.splitlines())]
        evidence = [json.loads(line.removeprefix("B5_EVIDENCE ")) for line in result.stdout.splitlines()
                    if line.startswith("B5_EVIDENCE ")]
        report["checks"].append(dict(driver=script, elapsed=round(time.monotonic() - start, 3),
                                     markers=seen, evidence=evidence, exit=result.returncode))
        output.write_text(json.dumps(report, indent=2))
        if result.returncode or seen != markers or (args and len(evidence) != 1):
            raise RuntimeError(f"{script} failed or missing required evidence")
        print(script, seen, flush=True)
    report["passed"] = True
    output.write_text(json.dumps(report, indent=2))


if __name__ == "__main__":
    run(Path(sys.argv[1]), Path(sys.argv[2]))

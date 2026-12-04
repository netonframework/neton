#!/usr/bin/env python3
"""Fail-closed N12-08 evidence verifier; does not start a benchmark or publish.

Inputs are a JSON plan and JSON round report (schemaVersion 1) plus the existing
candidate_gate.py output. Pin the plan hash in trusted CI before the first run,
and the candidate evidence hash from its signing job. Do not derive either pin
from the evidence bundle at gate time. Archive the raw logs and all attempts,
including noisy pairs and failures. The adjacent tests illustrate the format;
their placeholder data is not release evidence.

The collector/build jobs are trusted producers: hashes identify actual artifacts
and preserve logs, but do not prove who ran them or that hosts are physical,
dedicated machines. This tool does not convert loopback A/B or soak output into
release evidence, nor does it accept diagnostic allocation runs as release rows.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import re
import sys

from candidate_artifacts import GROUP, coordinates, require, verify_repository, verify_signature


PROFILES = {"http", "websocket", "mixed"}
VARIANTS = {"baseline", "candidate"}
METRICS = {
    "rps": "min",
    "p99Ms": "max",
    "cpuUsPerOperation": "max",
    "peakRssBytes": "max",
    "allocatedBytesPerOperation": "max",
}


def sha256(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def digest(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value),
            "Expected a lowercase SHA-256")
    return value


def revision(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value),
            "Expected a complete Git source revision")
    return value


def unique_fields(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, f"Duplicate JSON field: {key}")
        result[key] = value
    return result


def invalid_json_constant(value):
    raise ValueError(f"Non-finite JSON constant: {value}")


def read_json(path, expected=None):
    content = path.read_bytes()
    if expected is not None:
        require(hashlib.sha256(content).hexdigest() == digest(expected), f"Pinned JSON digest mismatch: {path.name}")
    return json.loads(content, object_pairs_hook=unique_fields, parse_constant=invalid_json_constant)


def number(value, name, *, positive=False, integer=False):
    require(type(value) is int if integer else type(value) in (int, float), f"Invalid {name}")
    require(math.isfinite(value) and (value > 0 if positive else value >= 0), f"Invalid {name}")
    return value


def artifact(root, ref):
    name = ref["path"]
    require(isinstance(name, str) and name and not Path(name).is_absolute()
            and "\\" not in name and ":" not in name and ".." not in name.split("/"),
            "Invalid evidence path")
    path = root / name
    require(not path.is_symlink() and path.resolve().is_relative_to(root.resolve())
            and path.is_file() and path.stat().st_size > 0, f"Missing or escaping evidence: {name}")
    actual = sha256(path)
    require(actual == digest(ref["sha256"]), f"Evidence digest mismatch: {name}")
    return actual


def link_owners(inventory, binary_digest, candidate=None):
    target = inventory["target"]
    require(isinstance(target, str) and re.fullmatch(r"[A-Za-z0-9]+", target),
            "Invalid native link target")
    require(inventory["version"] == 2 and inventory["configuration"]
            and inventory["executable"]["kind"] == "file"
            and inventory["executable"]["sha256"] == binary_digest, "Native link inventory/binary mismatch")
    libraries = inventory["libraries"]
    require(libraries and inventory["components"], "Empty native link inventory")
    owners = coordinates()
    signed = {}
    if candidate is not None:
        for file in candidate["repository"]["files"]:
            group, org, module, version, name = file["path"].split("/")
            if (group, org) == ("com", "netonstream") and version == candidate["version"]:
                signed[module, name] = file["sha256"]
    linked_owners = set()
    for item in inventory["components"]:
        require(item["variant"] and isinstance(item["attributes"], dict) and item["bytes"] in libraries,
                "Resolved variant is not a native link input")
        component = item["component"]
        if candidate is not None and component.startswith(GROUP + ":"):
            parts = component.split(":")
            require(len(parts) == 3, "Unexpected published component identity")
            _, module, version = parts
            if module not in owners:
                continue  # NetonStream protocol libraries have independent releases.
            data = item["bytes"]
            # A Gradle variant may display the parent component while linking the
            # native artifact. Match the signed artifact within that owner only.
            require(version == candidate["version"] and data["kind"] == "file"
                    and data["name"].endswith(".klib") and any(
                        known_name == data["name"] and known_module == f"{owners[module]}-{target.lower()}"
                        and known_hash == digest(data["sha256"])
                        for (known_module, known_name), known_hash in signed.items()),
                    f"Linked framework component is not from the signed candidate: {component}")
            linked_owners.add(owners[module])
        elif candidate is not None and component.startswith("project "):
            require(component.rsplit(":", 1)[-1] not in owners,
                    f"Framework project substituted for signed artifact: {component}")
    return linked_owners


def hosts(plan):
    loader = plan["loadHost"]
    servers = plan["serverHosts"]
    require(isinstance(servers, dict) and servers and loader not in servers
            and all(isinstance(key, str) and key.strip() for key in [loader, *servers]),
            "Load generator must have a distinct, pinned host identity")
    for server in servers.values():
        require(all(isinstance(server[key], str) and server[key].strip()
                    for key in ("cpuTopology", "cpuset", "cpuQuota", "platform")),
                "Missing server CPU topology, CPU limits or platform")


def build_metadata(plan, root, candidate):
    builds = plan["builds"]
    require(set(builds) == VARIANTS, "Expected baseline and candidate build provenance")
    linked = {}
    for name, build in builds.items():
        revision(build["revision"])
        require(build["mode"] == "release" and build["cleanSource"] is True,
                "Only clean release builds qualify")
        require(build["compiler"].strip() and build["allocationMeasurement"].strip(),
                "Missing compiler or release allocation measurement method")
        require(build["allocationMeasurement"] == builds["baseline"]["allocationMeasurement"],
                "Allocation measurement changed between variants")
        artifact(root, build["buildLog"])
        services = build["services"]
        require(services and set(services) == set(builds["baseline"]["services"]),
                "Both release builds must have the same service inventory")
        for service_name, service in services.items():
            binary = artifact(root, service["binary"])
            artifact(root, service["config"])
            inventory_ref = service["linkInventory"]
            inventory = read_json(root / inventory_ref["path"], artifact(root, inventory_ref))
            linked[name, service_name] = link_owners(inventory, binary, candidate if name == "candidate" else None)
            number(service["workers"], "worker count", positive=True, integer=True)
            require(isinstance(service["gc"], dict) and service["gc"], "Missing effective GC config")
        if name == "candidate":
            require(build["revision"] == candidate["revision"]
                    and build["version"] == candidate["version"], "Candidate source/version mismatch")
    return linked


def series(plan, profile, case):
    lanes = case["lanes"]
    require(lanes and all(lane["protocol"] in ("http", "websocket") for lane in lanes.values()),
            f"{profile}: missing concrete protocol coverage")
    require(all(lane["service"] in case["serviceHosts"] for lane in lanes.values()),
            f"{profile}: traffic must identify a measured service")
    protocols = {lane["protocol"] for lane in lanes.values()}
    require(protocols == ({"http", "websocket"} if profile == "mixed" else {profile}),
            f"{profile}: wrong traffic mix")
    if profile == "mixed":
        require(len({lane["service"] for lane in lanes.values()}) >= 2,
                "Mixed load must cover more than one service")
    placement = case["serviceHosts"]
    require(placement and set(placement) <= set(plan["builds"]["baseline"]["services"])
            and set(placement.values()) <= set(plan["serverHosts"]),
            f"{profile}: invalid server placement")
    for lane in lanes.values():
        number(lane["minCompleted"], "minimum observed operations", positive=True, integer=True)
        for field in ("maxErrors", "maxTimeouts"):
            number(lane[field], field, integer=True)
        for key in ("maxP99Ms", "maxP99Ratio"):
            number(lane[key], key, positive=True)
    require(set(case["limits"]) == set(METRICS), f"{profile}: incomplete metric limits")
    for metric, direction in METRICS.items():
        limit = case["limits"][metric]
        number(limit[direction], f"{metric} absolute limit", positive=direction == "min")
        number(limit["ratio"], f"{metric} ratio", positive=True)
    for name in ("durationSeconds", "warmupSeconds", "maxSampleGapSeconds"):
        number(case[name], name, positive=True)
    number(case["maxDurationDriftSeconds"], "maximum allowed run duration overrun")
    for name in ("maxLoadCpuPct", "maxOtherServerCpuPct"):
        require(number(case[name], name) < 100, f"{name} must be a percentage of total capacity below 100")
    for name in ("validPairs", "maxAttempts"):
        number(case[name], name, positive=True, integer=True)
    require(2 <= case["validPairs"] <= case["maxAttempts"], "Need both alternating orders")


def samples(row, case, duration):
    window = row["isolationSamples"]
    require(len(window) >= 2 and window[0]["atSeconds"] == 0 and window[-1]["atSeconds"] == duration,
            "Isolation observation must span the entire timed window")
    prev = None
    noisy = False
    concurrent = False
    totals = dict.fromkeys(case["lanes"], 0)
    server_hosts = set(case["serviceHosts"].values())
    for sample in window:
        at = number(sample["atSeconds"], "isolation sample offset")
        require(prev is None or 0 < at - prev <= case["maxSampleGapSeconds"],
                "Missing, duplicate or out-of-order isolation samples")
        traffic = sample["completedSincePrevious"]
        require(set(traffic) == set(totals), "Missing lane from timed interval")
        for name, count in traffic.items():
            totals[name] += number(count, "timed interval completions", integer=True)
        if prev is None:
            require(not any(traffic.values()), "Warmup operations entered timed window")
        concurrent |= all(traffic.values())
        prev = at
        load = number(sample["loadCpuPct"], "load-generator CPU utilization")
        require(load <= 100 and set(sample["otherServerCpuPct"]) == server_hosts,
                "Invalid CPU percentage or missing sampled server host")
        noisy |= load > case["maxLoadCpuPct"]
        for utilization in sample["otherServerCpuPct"].values():
            require(number(utilization, "other server CPU utilization") <= 100, "Invalid CPU percentage")
            noisy |= utilization > case["maxOtherServerCpuPct"]
    require(totals == {name: lane["completed"] for name, lane in row["lanes"].items()},
            "Interval totals do not match observed completions")
    require(concurrent, "No observation interval covered all traffic lanes together")
    return noisy


def observation(plan, case, label, row, root, logs):
    require(row["variant"] == label, "A/B order mismatch")
    placement = case["serviceHosts"]
    deployed = {name: plan["builds"][label]["services"][name] for name in placement}
    binaries = {name: service["binary"]["sha256"] for name, service in deployed.items()}
    require(row["loadHost"] == plan["loadHost"]
            and row["serverHosts"] == {host: plan["serverHosts"][host] for host in set(placement.values())}
            and row["serviceHosts"] == placement, "Host isolation or hardware drift")
    require(row["binariesBefore"] == row["binariesAfter"] == binaries, "Measured binary digest drift")
    require(row["configs"] == {name: service["config"]["sha256"] for name, service in deployed.items()}
            and row["runtime"] == {name: {"workers": service["workers"], "gc": service["gc"]}
                                   for name, service in deployed.items()}, "Measured configuration drift")
    require(row["allocationBinaries"] == binaries, "Allocation measurement used a different executable")
    require(row["workloadSha256"] == case["workload"]["sha256"]
            and row["loadToolSha256"] == case["loadTool"]["sha256"], "Measured workload drift")
    raw = row["rawLog"]
    log_path = (root / raw["path"]).resolve()
    log_digest = artifact(root, raw)
    require(log_path not in logs and log_digest not in logs, "Raw measurement evidence was reused")
    logs.update((log_path, log_digest))
    require(type(row["exitCode"]) is int and row["exitCode"] == 0,
            "Failed measurement; cannot discard failure as noise")
    duration = number(row["elapsedSeconds"], "actual seconds", positive=True)
    require(case["durationSeconds"] <= duration <= case["durationSeconds"] + case["maxDurationDriftSeconds"]
            and number(row["warmupSeconds"], "warmup seconds") >= case["warmupSeconds"],
            "Measurement window outside frozen plan")
    require(set(row["lanes"]) == set(case["lanes"]), "Missing measured traffic lanes")
    count = 0
    for name, traffic in row["lanes"].items():
        limit = case["lanes"][name]
        for field, maximum in (("errors", "maxErrors"), ("timeouts", "maxTimeouts")):
            require(number(traffic[field], field, integer=True) <= limit[maximum],
                    f"{name}: {field} exceeds frozen policy")
        count += number(traffic["completed"], "actual completed operations", positive=True, integer=True)
        require(traffic["completed"] >= limit["minCompleted"], f"{name}: insufficient completed operations")
        require(number(traffic["validated"], "validated operations", integer=True) == traffic["completed"],
                f"{name}: missing response validation")
        number(traffic["p99Ms"], "lane p99", positive=True)
    require(number(row["p99Ms"], "aggregate p99", positive=True), "Missing aggregate p99")
    metrics = {
        "rps": count / duration,
        "p99Ms": row["p99Ms"],
        "cpuUsPerOperation": number(row["serverCpuSeconds"], "CPU time", positive=True) * 1e6 / count,
        "peakRssBytes": number(row["peakRssBytes"], "peak RSS", positive=True, integer=True),
        "allocatedBytesPerOperation": number(row["allocatedBytes"], "allocated bytes", integer=True) / count,
    }
    return metrics, samples(row, case, duration)


def evaluate(plan, report, root, candidate, plan_digest, candidate_digest):
    require(plan["schemaVersion"] == report["schemaVersion"] == 1, "Unsupported evidence schema")
    require(report["planSha256"] == plan_digest, "Report did not use the frozen plan")
    require(plan["candidateEvidenceSha256"] == report["candidateEvidenceSha256"] == candidate_digest,
            "Report/plan did not use the pinned signed candidate")
    require(candidate["passed"] is True and revision(candidate["revision"]), "Candidate signing gate failed")
    require(set(plan["profiles"]) == set(report["profiles"]) == PROFILES, "HTTP/WS/mixed coverage incomplete")
    hosts(plan)
    linked = build_metadata(plan, root, candidate)
    logs = set()
    result = {}
    for profile, case in plan["profiles"].items():
        series(plan, profile, case)
        for lane in case["lanes"].values():
            required = {"neton-http"} | ({"neton-websocket"} if lane["protocol"] == "websocket" else set())
            require(required <= linked["candidate", lane["service"]],
                    f"{profile}: candidate link evidence does not cover {lane['protocol']}")
        artifact(root, case["workload"])
        artifact(root, case["loadTool"])
        attempts = report["profiles"][profile]
        require(len(attempts) <= case["maxAttempts"], f"{profile}: too many attempts")
        accepted_orders = set()
        verified = []
        for index, pair in enumerate(attempts):
            order = ("baseline", "candidate") if index % 2 == 0 else ("candidate", "baseline")
            require(type(pair["attempt"]) is int and pair["attempt"] == index + 1 and len(pair["rows"]) == 2,
                    f"{profile}: missing attempt or incomplete pair")
            observed = {label: observation(plan, case, label, row, root, logs)
                        for label, row in zip(order, pair["rows"])}
            noisy = any(row[1] for row in observed.values())
            verified.append({"attempt": index + 1, "noisy": noisy,
                             "metrics": {label: row[0] for label, row in observed.items()}})
            if noisy:
                continue
            base, proposed = (observed[label][0] for label in ("baseline", "candidate"))
            for metric, direction in METRICS.items():
                limit = case["limits"][metric]
                expected = base[metric] * limit["ratio"]
                ok = (proposed[metric] >= max(expected, limit["min"]) if direction == "min"
                      else proposed[metric] <= min(expected, limit["max"]))
                require(ok, f"{profile} attempt {index + 1}: {metric} crossed frozen limit")
            rows = {row["variant"]: row["lanes"] for row in pair["rows"]}
            for name, lane in case["lanes"].items():
                require(rows["candidate"][name]["p99Ms"] <= min(
                    lane["maxP99Ms"], rows["baseline"][name]["p99Ms"] * lane["maxP99Ratio"]),
                    f"{profile} attempt {index + 1}: {name} p99 crossed frozen limit")
            accepted_orders.add(order)
        require(sum(not item["noisy"] for item in verified) == case["validPairs"]
                and len(accepted_orders) == 2 and not verified[-1]["noisy"],
                f"{profile}: missing valid alternating pairs or extra runs after completion")
        result[profile] = verified
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("plan", "report", "candidate", "artifacts", "gpg-home", "output"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    for name in ("plan-sha256", "candidate-sha256"):
        parser.add_argument(f"--{name}", required=True)
    args = parser.parse_args()
    verdict = {"passed": False, "planSha256": args.plan_sha256,
               "candidateEvidenceSha256": args.candidate_sha256}
    with args.output.open("x", encoding="utf-8") as output:
        try:
            evidence_file = args.candidate / "evidence.json"
            plan = read_json(args.plan, args.plan_sha256)
            candidate = read_json(evidence_file, args.candidate_sha256)
            require(candidate["passed"] is True, "Candidate signing gate failed")
            fingerprint = candidate["testKeyFingerprint"]
            require(re.fullmatch(r"[A-F0-9]{40}", fingerprint), "Invalid candidate signer")
            require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]*", candidate["version"]),
                    "Invalid candidate version")
            actual = verify_repository(args.candidate / "repository", candidate["version"],
                                       lambda file: verify_signature(file, args.gpg_home, fingerprint))
            def inventory(repo):
                rows = [dict(entry, path=entry["path"].replace("\\", "/")) for entry in repo["files"]]
                return sorted(rows, key=lambda entry: entry["path"])
            require(actual["coordinates"] == candidate["repository"]["coordinates"]
                    and actual["signedPayloads"] == candidate["repository"]["signedPayloads"]
                    and inventory(actual) == inventory(candidate["repository"]),
                    "Signed candidate inventory drift")
            report = read_json(args.report)
            verdict.update(revision=candidate["revision"], version=candidate["version"],
                           reportSha256=sha256(args.report))
            verdict["profiles"] = evaluate(plan, report, args.artifacts, candidate,
                                           args.plan_sha256, args.candidate_sha256)
            verdict["passed"] = True
        except Exception as error:
            verdict["failure"] = str(error)
            print(f"N12-08: {error}", file=sys.stderr)
        finally:
            json.dump(verdict, output, indent=2, allow_nan=False)
            output.write("\n")
    return 0 if verdict["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())

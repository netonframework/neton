"""Fail closed if Backend CI omits or fails a required release job."""
import json
import os


REQUIRED = {
    "reference-release", "framework-checks", "native-core-checks",
    "postgres-contracts", "durable-http-contracts", "durable-contract-shards",
    "durable-release-cost",
    "redis-contracts", "ksp-incremental", "ksp-arm64-build", "ksp-arm64-runtime",
    "api-abi", "candidate-artifacts", "public-app", "dependency-baseline",
    "transport-stability", "transport-arm64-runtime",
}


def verify(results):
    missing = REQUIRED - results.keys()
    unexpected = results.keys() - REQUIRED
    failed = {name: job.get("result") for name, job in results.items()
              if job.get("result") != "success"}
    if missing or unexpected or failed:
        raise ValueError(f"Missing {sorted(missing)}, unexpected {sorted(unexpected)}, unsuccessful {failed}")


if __name__ == "__main__":
    verify(json.loads(os.environ["RESULTS"]))

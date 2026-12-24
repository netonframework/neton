#!/usr/bin/env bash
# Only the two read-only transport dependency checks may start before a retry. Explicitly
# allowlisted link tasks never run tests or touch external fixtures.
set -euo pipefail
if (( $# < 2 )); then
  echo "Usage: retry-gradle-central.sh LOG_PREFIX COMMAND [ARGS...]" >&2
  exit 2
fi

prefix="$1"
shift
max_attempts="${NETON_CENTRAL_MAX_ATTEMPTS:-3}"
if [[ ! "$max_attempts" =~ ^[1-6]$ ]]; then
  echo "NETON_CENTRAL_MAX_ATTEMPTS must be between 1 and 6" >&2
  exit 2
fi
link_only=false
if [[ "$1" == --durable-link-only ]]; then
  [[ "$#" == 1 ]] || { echo "No extra tasks allowed with --durable-link-only" >&2; exit 2; }
  # Keep this opt-in closed to any other task, particularly test execution.
  set -- ./gradlew --no-daemon --console=plain -I tools/ci/require-published-dependencies.init.gradle \
    -Pnetonstream.local=false -Pneton.database.driver=postgres \
    :examples:durable-dc03:linkDebugExecutableLinuxX64 :neton-saga:linkDebugTestLinuxX64 :neton-durable:linkDebugTestLinuxX64
  link_only=true
elif [[ "$1" == --redis-link-only || "$1" == --release-link-only ]]; then
  [[ "$#" == 1 ]] || { echo "No extra tasks allowed with $1" >&2; exit 2; }
  if [[ "$1" == --redis-link-only ]]; then
    set -- ./gradlew --no-daemon --console=plain --warning-mode=fail -Pnetonstream.local=false :neton-redis:linkDebugTestLinuxX64
  else
    set -- ./gradlew --no-daemon --console=plain -Pnetonstream.local=true -Pneton.database.driver=postgres :examples:durable-dc03:linkReleaseExecutableLinuxX64
  fi
  link_only=true
fi
for ((attempt = 1; attempt <= max_attempts; attempt++)); do
  log="$prefix-$attempt.log"
  if "$@" 2>&1 | tee "$log"; then
    exit 0
  else
    status=$?
  fi

  if (( attempt == max_attempts )) ||
     { [[ "$link_only" == false ]] && awk '
         /^[[:space:]]*> Task / && !/^[[:space:]]*> Task :neton-(http|websocket):verifyPublishedTransportBaseline( |$)/ { started=1 }
         END { exit !started }
       ' "$log"; } ||
     ! grep -Eq 'Could not resolve (all )?(artifacts|dependencies|files|[^ ]+:[^ ]+:[^ ]+)|Could not download |Repository MavenRepo is disabled' "$log" ||
     ! grep -Eq "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/[^']+'\. Received status code 429 from server" "$log"; then
    exit "$status"
  fi
  echo "Maven Central throttled dependency resolution. Retrying after $((attempt * 30))s." >&2
  sleep "$((attempt * 30))"
done

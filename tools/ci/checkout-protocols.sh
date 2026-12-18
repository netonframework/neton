#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
parent="${NETON_PROTOCOL_SOURCES_DIR:-$(dirname "$root")}"
# Never reset an existing developer checkout. CI starts with empty siblings.
while read -r name revision; do
    # Git for Windows may check the lock out with CRLF.
    revision=${revision%$'\r'}
    [[ "$revision" =~ ^[0-9a-f]{40}$ ]] || { echo "$name: invalid protocol revision" >&2; exit 1; }
    destination="$parent/$name"
    if [[ -e "$destination" ]]; then
        actual="$(git -C "$destination" rev-parse HEAD)"
        [[ "$actual" == "$revision" ]] || { echo "$name: expected $revision, found $actual" >&2; exit 1; }
        [[ -z "$(git -C "$destination" status --porcelain)" ]] || { echo "$name: working tree is dirty" >&2; exit 1; }
    else
        git init "$destination"
        git -C "$destination" remote add origin "https://github.com/netonframework/$name.git"
        # Only retry the network step, always with the same locked object.
        for attempt in 1 2 3; do
            if git -C "$destination" fetch --depth=1 origin "$revision"; then
                break
            else
                status=$?
                echo "$name: fetch $revision failed (attempt $attempt/3, exit $status)" >&2
                if [[ $attempt == 3 ]]; then exit "$status"; fi
                sleep "$((attempt * 10))"
            fi
        done
        git -C "$destination" checkout --detach "$revision"
    fi
    echo "$name $(git -C "$destination" rev-parse HEAD)"
done < "$root/tools/ci/protocol-sources.lock"

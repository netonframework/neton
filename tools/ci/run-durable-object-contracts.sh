#!/usr/bin/env bash
set -euo pipefail

binary=${1:?native durable fixture required}
log=${2:?evidence log path required}
test -x "$binary"

{
    minio --version
    aws --version
    psql --version
    python3 -B -u tools/ci/durable_payload.py "$binary" --schema-fence-only
    python3 -B -u tools/ci/durable_payload_drain.py "$binary"
    python3 -B -u tools/ci/durable_payload_version.py "$binary"
    python3 -B -u tools/ci/durable_multipart_version.py "$binary"
    python3 -B -u tools/ci/durable_multipart_lifecycle.py "$binary"
    python3 -B -u tools/ci/durable_multipart_part_recovery.py "$binary"
    python3 -B -u tools/ci/durable_payload_delete_recovery.py "$binary"
    python3 -B -u tools/ci/durable_frozen_version_copy.py "$binary"
    python3 -B -u tools/ci/durable_external_payload_migration.py "$binary"
    python3 -B -u tools/ci/serial_saga_runtime.py "$binary" --drain-evidence-only
    python3 -B -u tools/ci/durable_payload_joint_drain.py "$binary" --with-saga
    python3 -B -u tools/ci/durable_outbox_continuation_move.py "$binary" --with-saga-group
    python3 -B -u tools/ci/durable_outbox_continuation_move.py "$binary" --with-frozen-saga-group
    python3 -B -u tools/ci/durable_outbox_continuation_move.py "$binary" --with-mixed-frozen-saga-group
    python3 -B -u tools/ci/durable_result_pool_group.py "$binary" --mixed
    python3 -B -u tools/ci/durable_result_pool_group.py "$binary" --mixed-continuations
    python3 -B -u tools/ci/durable_result_pool_group.py "$binary" --regroup-mixed
    python3 -B -u tools/ci/durable_result_pool_group.py "$binary" --reclaim-middle
} 2>&1 | tee "$log"

grep -Fq 'DC-27 payload subset PASS:' "$log"
grep -Fq 'DC-27 payload fence PASS:' "$log"
grep -Fq 'DC-27 business fence PASS:' "$log"
grep -Fq 'DC-41 external profile exclusion PASS:' "$log"
grep -Fq 'DC-54 ordinary payload bridge PASS:' "$log"
grep -Fq 'DC-54 shared payload fence PASS:' "$log"
grep -Fq 'DC-42 payload limits PASS:' "$log"
grep -Fq 'DC-42 payload lookup PASS:' "$log"
grep -Fq 'DC-44 PASS: controller killed before PUT returned' "$log"
grep -Fq 'DC-21/DC-33/DC-51 PASS:' "$log"
grep -Fq 'DC-21/DC-38 standalone restore PASS:' "$log"
grep -Fq 'DC-51 external source evidence PASS:' "$log"
grep -Fq 'DC-51 closed external drain PASS:' "$log"
grep -Fq 'DC-51 joined closed external stale copy PASS:' "$log"
grep -Fq 'DC-51 joined closed external activation PASS:' "$log"
grep -Fq 'DC-41/DC-51 grouped closed external activation PASS:' "$log"
grep -Fq 'DC-39/DC-41 shared Saga dependency group PASS:' "$log"
grep -Fq 'DC-39/DC-41/DC-51 Saga, external payload and Outbox continuation group PASS:' "$log"
grep -Fq 'DC-39/DC-41/DC-51 Saga, frozen-version payload and Outbox continuation group PASS:' "$log"
grep -Fq 'DC-39/DC-41/DC-51 Saga, mixed payload and Outbox continuation group PASS:' "$log"
grep -Fq 'DC-41/DC-51 mixed inventory PASS:' "$log"
grep -Fq 'DC-18/DC-41/DC-51 RESULT pool, Outbox and mixed payload Saga PASS:' "$log"
grep -Fq 'DC-21 RESULT pool restore PASS:' "$log"
grep -Fq 'N12-05 grouped RESULT trace PASS:' "$log"
grep -Fq 'DC-18/DC-42 RESULT settlement PASS:' "$log"
grep -Fq 'DC-21/DC-41 frozen version grouped restore PASS:' "$log"
grep -Fq 'DC-51 owned payload handoff PASS:' "$log"
grep -Fq 'DC-38 direct HTTP PASS:' "$log"
grep -Fq 'DC-33/DC-38 direct provider version PASS:' "$log"
for kind in DIRECT_CLOSE DIRECT_VERIFY VERSION_DELETE_PROOF; do
    grep -Fq "DC-38 direct probe PASS: $kind exact audited release after executor exit" "$log"
done
grep -Fq 'DC-33/DC-38 versioned multipart PASS:' "$log"
grep -Fq 'DC-33/DC-38 multipart lifecycle recovery PASS:' "$log"
grep -Fq 'DC-38 multipart probe PASS:' "$log"
grep -Fq 'DC-33/DC-38 V068 multipart Part recovery PASS:' "$log"
grep -Fq 'DC-33/DC-38 V068 late Part receipt PASS:' "$log"
grep -Fq 'V068 tracked multipart Part PASS:' "$log"
grep -Fq 'DC-33/DC-38 exact DELETE recovery PASS: direct;' "$log"
grep -Fq 'DC-33/DC-38 exact DELETE recovery PASS: multipart;' "$log"
grep -Fq 'DC-44/DC-51 frozen version inventory PASS:' "$log"
grep -Fq 'DC-44/DC-51 frozen version cross-store PASS:' "$log"
grep -Fq 'DC-51 frozen owner PASS:' "$log"
grep -Fq 'DC-18/DC-51 full reservation group PASS:' "$log"
grep -Fq 'DC-41/DC-51 payload successor PASS:' "$log"
grep -Fq 'DC-33/DC-51 successor GC PASS:' "$log"
grep -Fq 'DC-33/DC-41 finalized lineage PASS:' "$log"
grep -Fq 'DC-21/DC-38 direct restore PASS:' "$log"
grep -Fq 'DC-39/DC-41 joint Saga PASS:' "$log"
grep -Fq 'DC-49 serial Saga maintenance PASS:' "$log"
grep -Fq 'DC-49 late Saga RESULT evidence-first PASS:' "$log"
grep -Fq 'DC-49 late Saga RESULT freeze-first PASS:' "$log"
grep -Fq 'DC-49 late Saga RESULT attention-evidence PASS:' "$log"
grep -Fq 'DC-49 late Saga RESULT attention-freeze-first PASS:' "$log"
grep -Fq 'DC-49 late Saga RESULT exhausted-evidence PASS:' "$log"
grep -Fq 'DC-49 late Saga RESULT exhausted-freeze-first PASS:' "$log"
grep -Fq 'DC-34 scoped claim PASS:' "$log"

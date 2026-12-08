CREATE TABLE nd_async_result_outbox (
    receipt_id uuid PRIMARY KEY REFERENCES nd_async_inbox(receipt_id),
    namespace text NOT NULL, tenant text NOT NULL, source_id text NOT NULL, target_id text NOT NULL,
    wire text NOT NULL CHECK (octet_length(wire) BETWEEN 1 AND 65536),
    send_until bigint NOT NULL CHECK (send_until BETWEEN 1 AND 253402300799),
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','LEASED','CONFIRMED','NEEDS_ATTENTION')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts>=0),
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_token uuid, lease_until timestamptz,
    CHECK ((state='LEASED' AND lease_token IS NOT NULL AND lease_until IS NOT NULL) OR
           (state<>'LEASED' AND lease_token IS NULL AND lease_until IS NULL))
);

CREATE INDEX nd_async_result_outbox_due ON nd_async_result_outbox
    (namespace,tenant,source_id,target_id,next_attempt_at,receipt_id);

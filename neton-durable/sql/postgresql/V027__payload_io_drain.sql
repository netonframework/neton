CREATE TABLE nd_payload_io_drain (
    tenant text PRIMARY KEY,
    drain_id text NOT NULL CHECK (length(drain_id) BETWEEN 1 AND 128),
    timeout_ms bigint NOT NULL CHECK (timeout_ms BETWEEN 1 AND 120000),
    deadline timestamptz NOT NULL
);

CREATE INDEX nd_payload_io_drain_upload ON nd_payload (tenant)
    WHERE upload_phase IN ('IN_FLIGHT', 'LEGACY');

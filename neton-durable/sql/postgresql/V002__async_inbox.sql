CREATE TABLE nd_async_inbox (
    namespace text NOT NULL, tenant text NOT NULL, source_id text NOT NULL, target_id text NOT NULL,
    message_id text NOT NULL, invocation_id text NOT NULL, digest text NOT NULL,
    accept_until bigint NOT NULL, receipt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    payload text NOT NULL CHECK (octet_length(payload) <= 65536),
    result text CHECK (octet_length(result) <= 65536),
    PRIMARY KEY(namespace, tenant, source_id, target_id, message_id),
    UNIQUE(namespace, tenant, source_id, target_id, invocation_id)
);

CREATE INDEX nd_async_inbox_ready ON nd_async_inbox
    (namespace, tenant, source_id, target_id, received_at, message_id) WHERE result IS NULL;

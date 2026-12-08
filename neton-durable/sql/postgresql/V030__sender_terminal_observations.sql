-- Query-only sender plans deliberately have no nd_outbox row or dispatch lease.
CREATE TABLE nd_result_plan (
    operation_id uuid PRIMARY KEY,
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    invocation_id text NOT NULL CHECK (octet_length(invocation_id) BETWEEN 1 AND 128),
    UNIQUE (namespace, tenant, caller_scope, invocation_id),
    FOREIGN KEY (namespace, tenant, caller_scope, operation_id)
        REFERENCES nd_submission (namespace, tenant, caller_scope, operation_id)
);

CREATE TABLE nd_result_target (
    operation_id uuid NOT NULL REFERENCES nd_result_plan,
    target_id text NOT NULL CHECK (octet_length(target_id) BETWEEN 1 AND 128),
    message_id text NOT NULL CHECK (octet_length(message_id) BETWEEN 1 AND 128),
    request_digest text NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    accept_until bigint NOT NULL CHECK (accept_until BETWEEN 1 AND 253402300799),
    PRIMARY KEY (operation_id, target_id)
);

CREATE TABLE nd_remote_result (
    operation_id uuid NOT NULL,
    target_id text NOT NULL,
    receipt_id uuid NOT NULL,
    result_version integer NOT NULL CHECK (result_version = 1),
    state text NOT NULL CHECK (state IN ('SUCCEEDED','FAILED')),
    result text CHECK (octet_length(result) <= 8192),
    rejection text CHECK (rejection ~ '^[A-Z][A-Z0-9_]{0,63}$'),
    observed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (operation_id, target_id),
    FOREIGN KEY (operation_id, target_id) REFERENCES nd_result_target,
    CHECK ((state='SUCCEEDED' AND result IS NOT NULL AND rejection IS NULL)
        OR (state='FAILED' AND result IS NULL AND rejection IS NOT NULL))
);

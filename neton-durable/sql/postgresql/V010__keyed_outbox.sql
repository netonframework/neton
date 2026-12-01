-- Provision exactly one binding after reconciling the authoritative primary.
-- Fence an old binding (writable=false) before changing the trusted route.
CREATE TABLE nd_outbox_writer (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    resource_id text NOT NULL CHECK (octet_length(resource_id) BETWEEN 1 AND 128),
    generation bigint NOT NULL CHECK (generation > 0),
    writable boolean NOT NULL
);

CREATE TABLE nd_submission (
    namespace text NOT NULL CHECK (octet_length(namespace) BETWEEN 1 AND 128),
    tenant text NOT NULL CHECK (octet_length(tenant) BETWEEN 1 AND 128),
    caller_scope text NOT NULL CHECK (octet_length(caller_scope) BETWEEN 1 AND 128),
    submission_key text NOT NULL CHECK (octet_length(submission_key) BETWEEN 1 AND 128),
    operation_id uuid NOT NULL DEFAULT gen_random_uuid(),
    request_digest text NOT NULL CHECK (request_digest ~ '^v1:sha256:[0-9a-f]{64}$'),
    retention_until bigint NOT NULL CHECK (retention_until BETWEEN 1 AND 253402300799),
    PRIMARY KEY (namespace, tenant, caller_scope, submission_key),
    UNIQUE (namespace, tenant, caller_scope, operation_id),
    UNIQUE (operation_id)
);

CREATE TABLE nd_outbox (
    message_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    operation_id uuid NOT NULL UNIQUE,
    destination text NOT NULL CHECK (octet_length(destination) BETWEEN 1 AND 128),
    target_id text NOT NULL CHECK (octet_length(target_id) BETWEEN 1 AND 128),
    subscription_version integer NOT NULL CHECK (subscription_version > 0),
    operation_type text NOT NULL CHECK (octet_length(operation_type) BETWEEN 1 AND 128),
    schema_version integer NOT NULL CHECK (schema_version > 0),
    kind text NOT NULL CHECK (kind = 'EVENT'),
    reply_mode text NOT NULL CHECK (reply_mode = 'NONE'),
    payload text NOT NULL CHECK (octet_length(payload) <= 16384),
    accept_until bigint NOT NULL CHECK (accept_until > 0),
    execute_until bigint NOT NULL CHECK (execute_until BETWEEN accept_until AND 253402300799),
    delivery_state text NOT NULL DEFAULT 'READY' CHECK (delivery_state = 'READY'),
    FOREIGN KEY (namespace, tenant, caller_scope, operation_id)
        REFERENCES nd_submission (namespace, tenant, caller_scope, operation_id)
);

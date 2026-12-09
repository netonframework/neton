CREATE TABLE ns_serial_saga_capacity_profile (
    scope text PRIMARY KEY CHECK (length(scope) BETWEEN 1 AND 128),
    pending_limit int NOT NULL,
    pending_compensation int NOT NULL CHECK (pending_compensation > 0),
    pending_result int NOT NULL CHECK (pending_result > 0),
    worker_limit int NOT NULL,
    worker_compensation int NOT NULL CHECK (worker_compensation > 0),
    worker_result int NOT NULL CHECK (worker_result > 0),
    CHECK (pending_limit > pending_compensation::bigint + pending_result),
    CHECK (worker_limit > worker_compensation::bigint + worker_result)
);

CREATE TABLE ns_serial_saga_pending_capacity (
    scope text NOT NULL REFERENCES ns_serial_saga_capacity_profile(scope),
    invocation_id text NOT NULL CHECK (length(invocation_id) BETWEEN 1 AND 256),
    lane text NOT NULL CHECK (lane IN ('NORMAL','COMPENSATION','RESULT')),
    PRIMARY KEY (scope, invocation_id)
);

CREATE TABLE ns_serial_saga_worker_capacity (
    scope text NOT NULL REFERENCES ns_serial_saga_capacity_profile(scope),
    invocation_id text NOT NULL CHECK (length(invocation_id) BETWEEN 1 AND 256),
    lane text NOT NULL CHECK (lane IN ('NORMAL','COMPENSATION','RESULT')),
    attempt int NOT NULL CHECK (attempt > 0),
    token uuid NOT NULL DEFAULT gen_random_uuid(),
    lease_until_ms bigint NOT NULL CHECK (lease_until_ms > 0),
    PRIMARY KEY (scope, invocation_id)
);

CREATE INDEX ns_serial_saga_worker_capacity_expiry
    ON ns_serial_saga_worker_capacity (scope, lease_until_ms);

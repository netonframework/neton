CREATE TABLE ns_serial_saga (
    saga_id uuid PRIMARY KEY REFERENCES ns_saga_start(saga_id),
    input_json text NOT NULL,
    revision int NOT NULL DEFAULT 0 CHECK (revision >= 0),
    state text NOT NULL CHECK (state IN ('WAITING','COMPENSATING','SUCCEEDED','COMPENSATED','NEEDS_ATTENTION')),
    current_invocation text,
    stop_reason text,
    attention_reason text,
    CHECK ((state = 'NEEDS_ATTENTION') = (attention_reason IS NOT NULL)),
    CHECK (state NOT IN ('WAITING','COMPENSATING') OR current_invocation IS NOT NULL),
    CHECK (state NOT IN ('SUCCEEDED','COMPENSATED') OR current_invocation IS NULL)
);

CREATE TABLE ns_serial_saga_intent (
    invocation_id text PRIMARY KEY,
    saga_id uuid NOT NULL REFERENCES ns_serial_saga(saga_id),
    ordinal int NOT NULL CHECK (ordinal BETWEEN 0 AND 63),
    step_id text NOT NULL,
    direction text NOT NULL CHECK (direction IN ('FORWARD','COMPENSATION')),
    participant text NOT NULL,
    operation text NOT NULL,
    input_schema int NOT NULL CHECK (input_schema > 0),
    result_schema int NOT NULL CHECK (result_schema > 0),
    payload_json text NOT NULL,
    compensation_contract text,
    deadline_ms bigint NOT NULL,
    due_ms bigint NOT NULL,
    attempt_limit int NOT NULL CHECK (attempt_limit BETWEEN 1 AND 100),
    retry_ms int NOT NULL CHECK (retry_ms > 0),
    lease_ms int NOT NULL CHECK (lease_ms > 0),
    attempt int NOT NULL DEFAULT 0 CHECK (attempt BETWEEN 0 AND attempt_limit),
    lease_until_ms bigint,
    result_json text,
    succeeded boolean,
    abandoned boolean NOT NULL DEFAULT false,
    UNIQUE (saga_id,ordinal,direction),
    UNIQUE (saga_id,invocation_id),
    CHECK ((result_json IS NULL) = (succeeded IS NULL)),
    CHECK (direction = 'FORWARD' OR compensation_contract IS NULL),
    CHECK (due_ms <= deadline_ms),
    CHECK (NOT abandoned OR (attempt = 0 AND result_json IS NULL)),
    CHECK (lease_until_ms IS NULL OR (attempt > 0 AND result_json IS NULL))
);

ALTER TABLE ns_serial_saga ADD FOREIGN KEY (saga_id,current_invocation)
    REFERENCES ns_serial_saga_intent(saga_id,invocation_id) DEFERRABLE INITIALLY DEFERRED;

CREATE INDEX ns_serial_saga_intent_due ON ns_serial_saga_intent (due_ms, invocation_id)
    WHERE result_json IS NULL AND NOT abandoned;

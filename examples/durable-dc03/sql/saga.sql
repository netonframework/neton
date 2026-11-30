CREATE TABLE saga_state (
    id text PRIMARY KEY, state text NOT NULL, version integer NOT NULL DEFAULT 0,
    cancel_requested boolean NOT NULL DEFAULT false,
    CHECK (state IN ('RESERVING','CHARGING','COMPENSATING','COMPENSATED','CANCELLED','SUCCEEDED','NEEDS_ATTENTION'))
);
CREATE TABLE saga_queue (
    message_id text PRIMARY KEY, wire text NOT NULL,
    receipt text,
    attempted boolean NOT NULL DEFAULT false
);
CREATE TABLE reservation (
    saga_id text PRIMARY KEY, reserved boolean NOT NULL, releases integer NOT NULL DEFAULT 0
);
CREATE TABLE payment_decision (saga_id text PRIMARY KEY);

CREATE TABLE saga_probe (
    saga_id text PRIMARY KEY,
    action text NOT NULL CHECK (action IN ('reserve','charge')),
    next_query timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE saga_late_result (
    saga_id text PRIMARY KEY,
    wire text NOT NULL,
    consumed boolean NOT NULL DEFAULT false
);

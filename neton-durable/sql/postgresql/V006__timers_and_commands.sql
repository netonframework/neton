CREATE TABLE nd_timer_owner (
    scope text NOT NULL, slot text NOT NULL, incarnation uuid NOT NULL DEFAULT gen_random_uuid(),
    generation bigint NOT NULL DEFAULT 0 CHECK (generation >= 0), PRIMARY KEY(scope,slot)
);

CREATE TABLE nd_timer (
    scope text NOT NULL, slot text NOT NULL, incarnation uuid NOT NULL, generation bigint NOT NULL,
    due_ms bigint NOT NULL, state text NOT NULL CHECK (state IN ('SCHEDULED','LEASED','FIRED','CANCELLED')),
    token uuid, lease_until timestamptz, version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY(scope,slot,incarnation,generation), FOREIGN KEY(scope,slot) REFERENCES nd_timer_owner(scope,slot),
    CHECK ((state='LEASED' AND token IS NOT NULL AND lease_until IS NOT NULL)
        OR (state<>'LEASED' AND token IS NULL AND lease_until IS NULL))
);
CREATE INDEX nd_timer_due ON nd_timer(scope,due_ms,slot,incarnation,generation) WHERE state IN ('SCHEDULED','LEASED');

CREATE TABLE nd_management_command (
    scope text NOT NULL, actor text NOT NULL, command_id text NOT NULL, digest text NOT NULL,
    receipt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(), outcome text CHECK (outcome IN ('APPLIED','CONFLICT')),
    PRIMARY KEY(scope,actor,command_id)
);
CREATE TABLE nd_management_audit (
    receipt_id uuid PRIMARY KEY REFERENCES nd_management_command(receipt_id),
    outcome text NOT NULL CHECK (outcome IN ('APPLIED','CONFLICT')),
    decided_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

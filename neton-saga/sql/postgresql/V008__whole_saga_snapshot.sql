CREATE TABLE ns_saga_snapshot (
    saga_id text PRIMARY KEY,
    phase text NOT NULL DEFAULT 'OWNED' CHECK (phase IN ('OWNED','DRAINING','RETIRED','ACTIVE')),
    plan text UNIQUE,
    source text,
    target text,
    deadline timestamptz,
    payload text,
    activation_id uuid,
    CHECK ((phase='OWNED' AND plan IS NULL AND source IS NULL AND target IS NULL) OR
           (phase<>'OWNED' AND plan IS NOT NULL AND source IS NOT NULL AND target IS NOT NULL AND source<>target)),
    CHECK ((phase IN ('DRAINING','RETIRED')) = (deadline IS NOT NULL)),
    CHECK ((phase IN ('RETIRED','ACTIVE')) = (payload IS NOT NULL)),
    CHECK ((phase='ACTIVE') = (activation_id IS NOT NULL))
);

CREATE TABLE ns_saga_compensation_member (
    saga_id text NOT NULL REFERENCES ns_saga_snapshot(saga_id),
    command_id text NOT NULL UNIQUE REFERENCES ns_compensation(id),
    PRIMARY KEY (saga_id,command_id)
);

CREATE TABLE nd_migration_control (
    resource_id text PRIMARY KEY,
    migration_id text NOT NULL,
    plan_digest text NOT NULL,
    controller_token text NOT NULL,
    controller_until timestamptz NOT NULL,
    phase text NOT NULL CHECK (phase IN ('FROZEN','ACTIVATED')),
    cursor_pos bigint NOT NULL DEFAULT 0 CHECK (cursor_pos >= 0),
    manifest_version bigint NOT NULL DEFAULT 0 CHECK (manifest_version >= 0),
    verified_version bigint,
    verified_digest text,
    UNIQUE (resource_id,migration_id),
    CHECK ((verified_version IS NULL) = (verified_digest IS NULL)),
    CHECK (verified_version IS NULL OR verified_version=manifest_version)
);

CREATE TABLE nd_migration_batch (
    resource_id text NOT NULL,
    migration_id text NOT NULL,
    batch_id text NOT NULL,
    request_digest text NOT NULL,
    cursor_before bigint NOT NULL,
    cursor_after bigint NOT NULL CHECK (cursor_after > cursor_before),
    manifest_version bigint NOT NULL,
    receipt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    PRIMARY KEY (resource_id,migration_id,batch_id),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_control(resource_id,migration_id)
);

CREATE TABLE nd_migration_batch_payload (
    resource_id text NOT NULL,
    migration_id text NOT NULL,
    batch_id text NOT NULL,
    slot text NOT NULL CHECK (length(slot) BETWEEN 1 AND 128),
    tenant text NOT NULL,
    object_key uuid NOT NULL UNIQUE,
    digest text NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    size_bytes bigint NOT NULL CHECK (size_bytes >= 0),
    PRIMARY KEY (resource_id,migration_id,batch_id,slot),
    FOREIGN KEY (resource_id,migration_id,batch_id) REFERENCES nd_migration_batch(resource_id,migration_id,batch_id),
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload(tenant,object_key)
);

CREATE TABLE nd_migration_mapping (
    resource_id text NOT NULL,
    migration_id text NOT NULL,
    batch_id text NOT NULL,
    source_resource text NOT NULL,
    source_table text NOT NULL,
    source_key text NOT NULL,
    source_consumer text NOT NULL,
    record_digest text NOT NULL CHECK (record_digest ~ '^[0-9a-f]{64}$'),
    external_idempotency_key text NOT NULL,
    target_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    PRIMARY KEY (resource_id,migration_id,source_resource,source_table,source_key,source_consumer),
    FOREIGN KEY (resource_id,migration_id,batch_id) REFERENCES nd_migration_batch(resource_id,migration_id,batch_id)
);

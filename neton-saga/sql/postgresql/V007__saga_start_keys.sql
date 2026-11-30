CREATE TABLE ns_saga_start (
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    flow_name text NOT NULL,
    start_key text NOT NULL,
    flow_version int NOT NULL CHECK (flow_version>0),
    input_digest text NOT NULL CHECK (input_digest ~ '^[0-9a-f]{64}$'),
    saga_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    PRIMARY KEY (namespace,tenant,caller_scope,flow_name,start_key)
);

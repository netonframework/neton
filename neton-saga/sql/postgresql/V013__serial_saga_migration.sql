CREATE TABLE ns_serial_saga_cutover (
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    plan text NOT NULL,
    writer_epoch bigint NOT NULL CHECK (writer_epoch >= 0),
    retention_enabled boolean NOT NULL,
    phase text NOT NULL CHECK (phase IN ('SOURCE','DRAINING','STANDBY','RETIRED','ACTIVE')),
    drain_deadline timestamptz,
    receipt_id uuid UNIQUE,
    source_receipt_id uuid,
    digest text CHECK (digest ~ '^[0-9a-f]{64}$'),
    snapshot text CHECK (octet_length(snapshot) <= 2000000),
    PRIMARY KEY (namespace,tenant,caller_scope),
    CHECK ((phase IN ('RETIRED','ACTIVE')) = (receipt_id IS NOT NULL)),
    CHECK ((receipt_id IS NULL) = (digest IS NULL)),
    CHECK ((phase = 'ACTIVE') = (source_receipt_id IS NOT NULL)),
    CHECK ((phase = 'RETIRED') = (snapshot IS NOT NULL)),
    CHECK ((phase IN ('DRAINING','RETIRED')) = (drain_deadline IS NOT NULL))
);

CREATE TABLE ns_serial_saga_command_scope (
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    command_scope text NOT NULL UNIQUE CHECK (command_scope ~ '^[0-9a-f]{64}$'),
    PRIMARY KEY (namespace,tenant,caller_scope,command_scope)
);

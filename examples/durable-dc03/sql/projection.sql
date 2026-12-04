CREATE TABLE projection_authority (
    partition_key text PRIMARY KEY,
    version bigint NOT NULL CHECK (version >= 0),
    balance bigint NOT NULL
);
CREATE TABLE projection_generation (
    partition_key text NOT NULL REFERENCES projection_authority,
    generation bigint NOT NULL CHECK (generation > 0),
    version bigint NOT NULL CHECK (version >= 0),
    balance bigint NOT NULL,
    retired boolean NOT NULL DEFAULT false,
    PRIMARY KEY (partition_key, generation)
);
CREATE TABLE projection_head (
    partition_key text PRIMARY KEY,
    generation bigint NOT NULL,
    FOREIGN KEY (partition_key, generation) REFERENCES projection_generation
);
CREATE TABLE projection_quarantine (
    partition_key text NOT NULL,
    generation bigint NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    message_id text NOT NULL,
    invocation_id text NOT NULL,
    digest text NOT NULL,
    expires_at bigint NOT NULL,
    reason text NOT NULL CHECK (reason IN ('UNSUPPORTED_SCHEMA', 'INVALID_DELTA')),
    PRIMARY KEY (partition_key, generation),
    FOREIGN KEY (partition_key, generation) REFERENCES projection_generation
);
INSERT INTO projection_authority VALUES ('main', 0, 0), ('other', 0, 0);
INSERT INTO projection_generation VALUES ('main', 1, 0, 0, false), ('other', 1, 0, 0, false);
INSERT INTO projection_head VALUES ('main', 1), ('other', 1);

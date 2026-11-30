CREATE TABLE nd_payload (
    tenant text NOT NULL,
    object_key uuid NOT NULL DEFAULT gen_random_uuid(),
    upload_token uuid NOT NULL DEFAULT gen_random_uuid(),
    upload_until timestamptz NOT NULL,
    retain_until timestamptz NOT NULL,
    state text NOT NULL DEFAULT 'UPLOADING' CHECK (state IN ('UPLOADING','STAGED','LIVE','RETIRING','DELETED')),
    digest text,
    PRIMARY KEY (tenant, object_key),
    UNIQUE (object_key),
    CHECK (state NOT IN ('STAGED','LIVE') OR digest IS NOT NULL)
);

CREATE TABLE nd_payload_ref (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    owner text NOT NULL,
    PRIMARY KEY (tenant, object_key, owner),
    FOREIGN KEY (tenant, object_key) REFERENCES nd_payload (tenant, object_key)
);

CREATE TABLE nd_payload_reader (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    token uuid NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (tenant, object_key, token),
    FOREIGN KEY (tenant, object_key) REFERENCES nd_payload (tenant, object_key)
);

CREATE INDEX nd_payload_reader_expiry ON nd_payload_reader (tenant, object_key, expires_at);

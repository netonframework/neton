ALTER TABLE nd_payload
    ADD COLUMN upload_phase text NOT NULL DEFAULT 'LEGACY' CHECK (upload_phase IN ('LEGACY','UNCLAIMED','IN_FLIGHT','SETTLED')),
    ADD COLUMN cleanup_final boolean NOT NULL DEFAULT false,
    ADD COLUMN next_cleanup_at timestamptz NOT NULL DEFAULT '-infinity',
    ADD CHECK (NOT cleanup_final OR state = 'DELETED');

CREATE INDEX nd_payload_cleanup ON nd_payload (tenant,next_cleanup_at,object_key) WHERE NOT cleanup_final;

ALTER TABLE nd_payload_reader ADD COLUMN version bigint NOT NULL DEFAULT 0,
    ADD COLUMN hard_until timestamptz;
UPDATE nd_payload_reader SET hard_until=expires_at;
ALTER TABLE nd_payload_reader ALTER COLUMN hard_until SET NOT NULL;

ALTER TABLE nd_payload ADD COLUMN integrity_problem text;

ALTER TABLE nd_payload ADD CONSTRAINT nd_payload_integrity_problem CHECK (
    integrity_problem IS NULL OR (state = 'LIVE' AND integrity_problem IN ('MISSING', 'DIGEST_MISMATCH'))
);

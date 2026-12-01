ALTER TABLE nd_payload_reader
    ADD COLUMN reserved_owner text,
    ADD COLUMN available boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT nd_payload_reserved_owner CHECK (NOT available OR reserved_owner IS NOT NULL);

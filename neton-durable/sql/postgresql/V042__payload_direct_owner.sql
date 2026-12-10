ALTER TABLE nd_payload ADD COLUMN direct_owner text,
    ADD CONSTRAINT nd_payload_direct_owner CHECK (
        direct_owner IS NULL OR (
            length(direct_owner) BETWEEN 1 AND 512 AND multipart_owner IS NULL
            AND upload_phase IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED')
        )
    );

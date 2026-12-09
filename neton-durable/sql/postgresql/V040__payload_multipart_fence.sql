ALTER TABLE nd_payload
    ADD COLUMN multipart_owner text,
    ADD COLUMN multipart_store text,
    ADD COLUMN multipart_id text,
    ADD COLUMN multipart_step text,
    ADD CONSTRAINT nd_payload_multipart_fence CHECK (
        (multipart_step IS NULL AND multipart_owner IS NULL AND multipart_store IS NULL AND multipart_id IS NULL)
        OR (
            multipart_step IS NOT NULL AND multipart_owner IS NOT NULL AND multipart_store IS NOT NULL
            AND ((multipart_id IS NULL) = (multipart_step = 'CREATING'))
            AND CASE multipart_step
                WHEN 'COMPLETE' THEN upload_phase = 'EXTERNAL_CLOSED' AND digest IS NULL
                    AND state IN ('UPLOADING','RETIRING','DELETED')
                WHEN 'VERIFIED' THEN upload_phase = 'EXTERNAL_CLOSED' AND digest IS NOT NULL AND state <> 'UPLOADING'
                WHEN 'ABORTED' THEN upload_phase = 'EXTERNAL_CLOSED' AND digest IS NULL
                    AND state IN ('UPLOADING','RETIRING','DELETED')
                ELSE multipart_step IN ('CREATING','OPEN','PART','COMPLETING','ABORTING')
                    AND upload_phase = 'EXTERNAL_CLAIMED' AND NOT cleanup_final
            END
        )
    );

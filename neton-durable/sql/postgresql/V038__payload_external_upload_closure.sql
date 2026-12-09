-- A collector that does not recognize EXTERNAL_CLAIMED must also fail before external DELETE.
ALTER TABLE nd_payload
    DROP CONSTRAINT nd_payload_upload_phase_check,
    ADD CONSTRAINT nd_payload_upload_phase_check CHECK (upload_phase IN (
        'LEGACY','UNCLAIMED','IN_FLIGHT','SETTLED','EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED'
    )),
    ADD CONSTRAINT nd_payload_external_upload_state CHECK (
        upload_phase NOT IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED') OR (
            digest IS NULL AND
            (state = 'UPLOADING' OR (upload_phase = 'EXTERNAL_RESERVED' AND state IN ('RETIRING','DELETED')))
        )
    );
-- External upload authorization is closed before collection can issue a delete.

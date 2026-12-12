ALTER TABLE nd_payload ADD COLUMN multipart_nonce uuid,
    ADD COLUMN multipart_completion_manifest jsonb,
    ADD COLUMN multipart_completed_version text;

CREATE UNIQUE INDEX nd_payload_multipart_nonce_unique ON nd_payload(multipart_nonce) WHERE multipart_nonce IS NOT NULL;

ALTER TABLE nd_payload ADD CONSTRAINT nd_payload_multipart_version_shape CHECK (
    (multipart_nonce IS NULL AND multipart_completion_manifest IS NULL AND multipart_completed_version IS NULL) OR
    (multipart_nonce IS NOT NULL AND multipart_step IS NOT NULL
      AND ((multipart_step IN ('COMPLETING','COMPLETE','VERIFIED')) = (multipart_completion_manifest IS NOT NULL))
      AND ((multipart_step IN ('COMPLETE','VERIFIED')) = (multipart_completed_version IS NOT NULL))
      AND (multipart_completed_version IS NULL OR (length(multipart_completed_version) BETWEEN 1 AND 1024
        AND multipart_completed_version COLLATE "C" ~ '^[!-~]+$' AND lower(multipart_completed_version)<>'null'
        AND position(',' IN multipart_completed_version)=0))
      AND (multipart_step<>'VERIFIED' OR provider_version IS NOT DISTINCT FROM multipart_completed_version))
);

CREATE FUNCTION nd_payload_guard_multipart_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.multipart_nonce IS DISTINCT FROM OLD.multipart_nonce OR
        (OLD.multipart_completion_manifest IS NOT NULL AND
         NEW.multipart_completion_manifest IS DISTINCT FROM OLD.multipart_completion_manifest) OR
        (OLD.multipart_completed_version IS NOT NULL AND
         NEW.multipart_completed_version IS DISTINCT FROM OLD.multipart_completed_version) THEN
        RAISE EXCEPTION 'multipart version evidence is immutable';
    END IF;
    IF OLD.multipart_completion_manifest IS NULL AND NEW.multipart_completion_manifest IS NOT NULL AND NOT (
        OLD.multipart_step='OPEN' AND NEW.multipart_step='COMPLETING'
        AND jsonb_typeof(NEW.multipart_completion_manifest)='array'
        AND jsonb_array_length(NEW.multipart_completion_manifest) BETWEEN 1 AND 4
    ) THEN
        RAISE EXCEPTION 'multipart manifest must be pinned before completion';
    END IF;
    IF OLD.multipart_completed_version IS NULL AND NEW.multipart_completed_version IS NOT NULL AND NOT (
        OLD.multipart_step='COMPLETING' AND NEW.multipart_step='COMPLETE'
    ) THEN
        RAISE EXCEPTION 'multipart version must settle the original completion';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER nd_payload_guard_multipart_version BEFORE UPDATE ON nd_payload
    FOR EACH ROW EXECUTE FUNCTION nd_payload_guard_multipart_version();

ALTER TABLE nd_payload ADD COLUMN provider_version text;

ALTER TABLE nd_payload ADD CONSTRAINT nd_payload_provider_version_shape CHECK (
    provider_version IS NULL OR (length(provider_version) BETWEEN 1 AND 1024
        AND provider_version COLLATE "C" ~ '^[!-~]+$' AND provider_version <> 'null'
        AND upload_phase='EXTERNAL_CLOSED'
        AND digest IS NOT NULL AND digest ~ '^[0-9a-f]{64}$')
);

CREATE FUNCTION nd_payload_guard_provider_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.provider_version IS NOT NULL AND (
        NEW.provider_version IS DISTINCT FROM OLD.provider_version OR NEW.digest IS DISTINCT FROM OLD.digest
    ) THEN
        RAISE EXCEPTION 'verified payload version is immutable';
    END IF;
    IF OLD.provider_version IS NULL AND NEW.provider_version IS NOT NULL AND NOT (
        OLD.state='UPLOADING' AND NEW.state='STAGED' AND OLD.upload_phase='EXTERNAL_CLOSED'
    ) THEN
        RAISE EXCEPTION 'payload version must be bound at staging';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER nd_payload_guard_provider_version BEFORE UPDATE ON nd_payload
    FOR EACH ROW EXECUTE FUNCTION nd_payload_guard_provider_version();

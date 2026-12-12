-- V051 owner bindings stay readable as legacy rows. An external source fact is
-- written with its target binding and shares that row's byte digest and receipt.
ALTER TABLE nd_migration_batch_payload
    ADD COLUMN source_object_key uuid,
    ADD COLUMN source_owner text,
    ADD COLUMN source_profile text,
    ADD COLUMN source_retain_until_ms bigint,
    ADD COLUMN source_multipart_store text,
    ADD CONSTRAINT nd_payload_batch_closed_external_source CHECK (
        (source_object_key IS NULL AND source_owner IS NULL AND source_profile IS NULL
            AND source_retain_until_ms IS NULL AND source_multipart_store IS NULL)
        OR (source_object_key IS NOT NULL AND source_object_key<>object_key AND target_owner IS NOT NULL
            AND (length(source_owner) BETWEEN 1 AND 256) IS TRUE
            AND (source_retain_until_ms BETWEEN 1 AND 253402300799999) IS TRUE
            AND ((source_profile='OWNER_DIRECT' AND source_multipart_store IS NULL)
                OR (source_profile='BROKER_MULTIPART' AND length(source_multipart_store) BETWEEN 1 AND 128)) IS TRUE)
    );

CREATE UNIQUE INDEX nd_payload_batch_closed_external_key
    ON nd_migration_batch_payload(resource_id,migration_id,source_object_key)
    WHERE source_object_key IS NOT NULL;

CREATE FUNCTION nd_payload_keep_closed_external_binding() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' THEN
        -- The production batch transaction serializes appends on its control row.
        IF EXISTS (SELECT 1 FROM nd_migration_batch_payload p
            WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id
              AND (p.source_object_key IS NULL)<>(NEW.source_object_key IS NULL)) THEN
            RAISE EXCEPTION 'Cannot mix legacy and closed external payload bindings' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    ELSIF TG_OP='DELETE' THEN
        IF OLD.source_object_key IS NULL THEN RETURN OLD; END IF;
    ELSIF OLD.source_object_key IS NULL AND NEW.source_object_key IS NULL THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Closed external payload bindings are immutable' USING ERRCODE='23514';
END $$;

CREATE TRIGGER nd_closed_external_payload_binding BEFORE INSERT OR UPDATE OR DELETE ON nd_migration_batch_payload
FOR EACH ROW EXECUTE FUNCTION nd_payload_keep_closed_external_binding();

CREATE TABLE nd_payload_version_delete (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    attempt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    storage_id text NOT NULL CHECK (length(storage_id) BETWEEN 1 AND 1024),
    version_id text NOT NULL CHECK (length(version_id) BETWEEN 1 AND 1024),
    settled_at timestamptz,
    PRIMARY KEY (tenant,object_key),
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload (tenant,object_key)
);

CREATE FUNCTION nd_payload_version_delete_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' AND NEW.settled_at IS NULL AND EXISTS (
        SELECT FROM nd_payload p WHERE (p.tenant,p.object_key)=(NEW.tenant,NEW.object_key)
          AND p.state='RETIRING' AND NOT p.cleanup_final AND p.upload_phase='EXTERNAL_CLOSED'
          AND COALESCE(p.multipart_completed_version,p.provider_version)=NEW.version_id
          AND (p.multipart_store IS NULL OR p.multipart_store=NEW.storage_id)
    ) THEN RETURN NEW; END IF;
    IF TG_OP='UPDATE' AND OLD.settled_at IS NULL AND NEW.settled_at IS NOT NULL
        AND (to_jsonb(OLD)-'settled_at')=(to_jsonb(NEW)-'settled_at') AND EXISTS (
            SELECT FROM nd_payload p WHERE (p.tenant,p.object_key)=(NEW.tenant,NEW.object_key)
              AND p.state='DELETED' AND p.cleanup_final
        ) THEN RETURN NEW; END IF;
    RAISE EXCEPTION 'exact payload deletion facts are immutable';
END;
$$;

CREATE TRIGGER nd_payload_version_delete_guard BEFORE INSERT OR UPDATE OR DELETE ON nd_payload_version_delete
    FOR EACH ROW EXECUTE FUNCTION nd_payload_version_delete_guard();
CREATE TRIGGER nd_payload_version_delete_no_truncate BEFORE TRUNCATE ON nd_payload_version_delete
    FOR EACH STATEMENT EXECUTE FUNCTION nd_payload_version_delete_guard();

ALTER TABLE nd_payload ADD COLUMN multipart_lifecycle_recovery boolean NOT NULL DEFAULT false;
ALTER TABLE nd_payload ADD CONSTRAINT nd_payload_multipart_lifecycle_versioned
    CHECK (NOT multipart_lifecycle_recovery OR multipart_nonce IS NOT NULL);

ALTER TABLE nd_payload DROP CONSTRAINT nd_payload_multipart_fence;
ALTER TABLE nd_payload ADD CONSTRAINT nd_payload_multipart_fence CHECK (
    (multipart_step IS NULL AND multipart_owner IS NULL AND multipart_store IS NULL AND multipart_id IS NULL)
    OR (multipart_step IS NOT NULL AND multipart_owner IS NOT NULL AND multipart_store IS NOT NULL
        AND ((multipart_id IS NULL) = (multipart_step IN ('CREATING','CREATE_CLOSED')))
        AND CASE multipart_step
            WHEN 'CREATE_CLOSED' THEN multipart_lifecycle_recovery AND upload_phase='EXTERNAL_CLOSED'
                AND digest IS NULL AND state='DELETED' AND cleanup_final
            WHEN 'COMPLETE' THEN upload_phase='EXTERNAL_CLOSED' AND digest IS NULL AND state IN ('UPLOADING','RETIRING','DELETED')
            WHEN 'VERIFIED' THEN upload_phase='EXTERNAL_CLOSED' AND digest IS NOT NULL AND state<>'UPLOADING'
            WHEN 'ABORTED' THEN upload_phase='EXTERNAL_CLOSED' AND digest IS NULL AND state IN ('UPLOADING','RETIRING','DELETED')
            ELSE multipart_step IN ('CREATING','OPEN','PART','COMPLETING','ABORTING')
                AND upload_phase='EXTERNAL_CLAIMED' AND NOT cleanup_final
        END)
);

CREATE TABLE nd_payload_multipart_lifecycle_proof (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    operation text NOT NULL CHECK (operation IN ('INITIATE','ABORT')),
    upload_id text CHECK (length(upload_id) BETWEEN 1 AND 1024),
    evidence_id text NOT NULL CHECK (length(evidence_id) BETWEEN 1 AND 128 AND evidence_id COLLATE "C" ~ '^[!-~]+$'),
    proved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant,object_key,operation),
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload (tenant,object_key),
    CHECK (operation<>'ABORT' OR upload_id IS NOT NULL)
);

CREATE FUNCTION nd_guard_multipart_lifecycle_proof() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' AND EXISTS (SELECT FROM nd_payload p
        WHERE (p.tenant,p.object_key)=(NEW.tenant,NEW.object_key) AND p.multipart_lifecycle_recovery
          AND ((NEW.operation='INITIATE' AND p.multipart_step='CREATING')
              OR (NEW.operation='ABORT' AND p.multipart_step='ABORTING' AND p.multipart_id=NEW.upload_id))) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'multipart lifecycle proof must belong to the original unresolved mutation';
END;
$$;
CREATE TRIGGER nd_guard_multipart_lifecycle_proof BEFORE INSERT OR UPDATE OR DELETE ON nd_payload_multipart_lifecycle_proof
    FOR EACH ROW EXECUTE FUNCTION nd_guard_multipart_lifecycle_proof();
CREATE TRIGGER nd_guard_multipart_lifecycle_proof_bulk BEFORE TRUNCATE ON nd_payload_multipart_lifecycle_proof
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_multipart_lifecycle_proof();

CREATE FUNCTION nd_keep_multipart_lifecycle() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.multipart_lifecycle_recovery IS DISTINCT FROM OLD.multipart_lifecycle_recovery
       OR (OLD.multipart_lifecycle_recovery AND OLD.multipart_id IS NOT NULL AND NEW.multipart_id IS DISTINCT FROM OLD.multipart_id)
       OR (OLD.multipart_step='CREATE_CLOSED' AND NEW.multipart_step IS DISTINCT FROM OLD.multipart_step) THEN
        RAISE EXCEPTION 'multipart lifecycle profile and provider identity are immutable';
    END IF;
    IF NEW.multipart_step='CREATE_CLOSED' AND OLD.multipart_step IS DISTINCT FROM 'CREATE_CLOSED' AND NOT (
        OLD.multipart_step='CREATING' AND EXISTS (SELECT FROM nd_payload_multipart_lifecycle_proof p
            WHERE (p.tenant,p.object_key)=(NEW.tenant,NEW.object_key) AND p.operation='INITIATE' AND p.upload_id IS NULL)
    ) THEN RAISE EXCEPTION 'missing original initiation absence proof'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER nd_keep_multipart_lifecycle BEFORE UPDATE ON nd_payload
    FOR EACH ROW EXECUTE FUNCTION nd_keep_multipart_lifecycle();

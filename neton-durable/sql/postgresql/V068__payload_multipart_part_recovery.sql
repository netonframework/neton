ALTER TABLE nd_payload ADD COLUMN multipart_part_recovery boolean NOT NULL DEFAULT false,
    ADD COLUMN multipart_part_attempt uuid,
    ADD COLUMN multipart_part_number integer,
    ADD CONSTRAINT nd_payload_multipart_part_recovery_profile CHECK (
        NOT multipart_part_recovery OR multipart_lifecycle_recovery),
    ADD CONSTRAINT nd_payload_multipart_part_attempt_shape CHECK (
        (multipart_part_attempt IS NOT NULL)=(multipart_part_number IS NOT NULL)
        AND (multipart_part_attempt IS NOT NULL)=(multipart_part_recovery AND multipart_step IS NOT DISTINCT FROM 'PART')
        AND (multipart_part_number IS NULL OR multipart_part_number BETWEEN 1 AND 4));

CREATE TABLE nd_payload_multipart_part_proof (
    tenant text NOT NULL,
    object_key uuid NOT NULL,
    multipart_nonce uuid NOT NULL,
    multipart_store text NOT NULL CHECK (length(multipart_store) BETWEEN 1 AND 1024),
    upload_id text NOT NULL CHECK (length(upload_id) BETWEEN 1 AND 1024),
    attempt_id uuid PRIMARY KEY,
    part_number integer NOT NULL CHECK (part_number BETWEEN 1 AND 4),
    evidence_id text NOT NULL CHECK (length(evidence_id) BETWEEN 1 AND 128 AND evidence_id COLLATE "C" ~ '^[!-~]+$'),
    proved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (tenant,object_key) REFERENCES nd_payload (tenant,object_key)
);

CREATE FUNCTION nd_guard_multipart_part_proof() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE payload nd_payload%ROWTYPE;
BEGIN
    IF TG_OP<>'INSERT' THEN
        RAISE EXCEPTION 'Multipart PART disposal proof is immutable' USING ERRCODE='23514';
    END IF;
    IF to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL
        OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
        OR to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NOT NULL
        OR NOT pg_try_advisory_xact_lock_shared(hashtextextended('neton-payload-io-drain:'||NEW.tenant,0))
        OR EXISTS (SELECT FROM nd_payload_io_drain WHERE tenant=NEW.tenant) THEN
        RAISE EXCEPTION 'Multipart PART proof requires an open source catalog' USING ERRCODE='23514';
    END IF;
    SELECT * INTO payload FROM nd_payload WHERE (tenant,object_key)=(NEW.tenant,NEW.object_key) FOR UPDATE NOWAIT;
    IF NOT FOUND OR NOT payload.multipart_part_recovery OR NOT payload.multipart_lifecycle_recovery
        OR payload.multipart_step IS DISTINCT FROM 'PART' OR payload.state<>'UPLOADING'
        OR payload.upload_phase<>'EXTERNAL_CLAIMED' OR payload.cleanup_final OR payload.upload_until>clock_timestamp()
        OR (payload.multipart_nonce,payload.multipart_store,payload.multipart_id,
            payload.multipart_part_attempt,payload.multipart_part_number)
            IS DISTINCT FROM (NEW.multipart_nonce,NEW.multipart_store,NEW.upload_id,NEW.attempt_id,NEW.part_number) THEN
        RAISE EXCEPTION 'Multipart PART proof must identify the original expired unresolved attempt' USING ERRCODE='23514';
    END IF;
    NEW.proved_at := clock_timestamp();
    RETURN NEW;
END $$;
CREATE TRIGGER nd_guard_multipart_part_proof BEFORE INSERT OR UPDATE OR DELETE ON nd_payload_multipart_part_proof
    FOR EACH ROW EXECUTE FUNCTION nd_guard_multipart_part_proof();
CREATE TRIGGER nd_guard_multipart_part_proof_bulk BEFORE TRUNCATE ON nd_payload_multipart_part_proof
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_multipart_part_proof();

CREATE FUNCTION nd_require_multipart_part_proof_consumed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM nd_payload p WHERE (p.tenant,p.object_key)=(NEW.tenant,NEW.object_key)
        AND p.multipart_part_recovery AND p.multipart_step='ABORTING'
        AND (p.multipart_nonce,p.multipart_store,p.multipart_id)=(NEW.multipart_nonce,NEW.multipart_store,NEW.upload_id)
        AND p.multipart_part_attempt IS NULL AND p.multipart_part_number IS NULL) THEN
        RAISE EXCEPTION 'Multipart PART proof must commit with its ABORTING transition' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER nd_require_multipart_part_proof_consumed AFTER INSERT ON nd_payload_multipart_part_proof
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION nd_require_multipart_part_proof_consumed();

CREATE FUNCTION nd_keep_multipart_part_attempt() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    proved boolean;
    part_key text;
    receipt jsonb;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.multipart_part_recovery AND (NEW.multipart_step IS DISTINCT FROM 'CREATING'
            OR NEW.state<>'UPLOADING' OR NEW.upload_phase<>'EXTERNAL_CLAIMED') THEN
            RAISE EXCEPTION 'Multipart PART recovery must be opted in at reservation' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;
    IF NEW.multipart_part_recovery IS DISTINCT FROM OLD.multipart_part_recovery THEN
        RAISE EXCEPTION 'Multipart PART recovery profile is immutable' USING ERRCODE='23514';
    END IF;
    IF NOT OLD.multipart_part_recovery THEN RETURN NEW; END IF;
    IF NEW.multipart_step='PART' AND OLD.multipart_step IS DISTINCT FROM 'PART' THEN
        IF OLD.multipart_step IS DISTINCT FROM 'OPEN' OR OLD.state<>'UPLOADING' OR OLD.upload_until<=clock_timestamp()
            OR NEW.multipart_receipts IS DISTINCT FROM OLD.multipart_receipts
            OR EXISTS (SELECT FROM nd_payload_multipart_part_proof WHERE attempt_id=NEW.multipart_part_attempt) THEN
            RAISE EXCEPTION 'Multipart PART attempt must start from its live OPEN reservation' USING ERRCODE='23514';
        END IF;
    END IF;
    IF OLD.multipart_step IS DISTINCT FROM 'PART' THEN RETURN NEW; END IF;

    IF (NEW.tenant,NEW.object_key,NEW.multipart_nonce,NEW.multipart_store,NEW.multipart_id)
        IS DISTINCT FROM (OLD.tenant,OLD.object_key,OLD.multipart_nonce,OLD.multipart_store,OLD.multipart_id)
        OR NEW.state IS DISTINCT FROM OLD.state OR NEW.cleanup_final IS DISTINCT FROM OLD.cleanup_final THEN
        RAISE EXCEPTION 'In-flight multipart PART identity is immutable' USING ERRCODE='23514';
    END IF;
    IF NEW.multipart_step='PART' THEN
        IF (NEW.multipart_part_attempt,NEW.multipart_part_number,NEW.multipart_receipts)
            IS DISTINCT FROM (OLD.multipart_part_attempt,OLD.multipart_part_number,OLD.multipart_receipts) THEN
            RAISE EXCEPTION 'Cannot change or settle a multipart PART while it is unresolved' USING ERRCODE='23514';
        END IF;
        RETURN NEW;
    END IF;

    proved := EXISTS (SELECT FROM nd_payload_multipart_part_proof p
        WHERE (p.tenant,p.object_key,p.multipart_nonce,p.multipart_store,p.upload_id,p.attempt_id,p.part_number)
           =(OLD.tenant,OLD.object_key,OLD.multipart_nonce,OLD.multipart_store,OLD.multipart_id,
             OLD.multipart_part_attempt,OLD.multipart_part_number));
    IF NEW.multipart_step='ABORTING' AND proved AND OLD.upload_until<=clock_timestamp()
        AND NEW.multipart_receipts IS NOT DISTINCT FROM OLD.multipart_receipts THEN
        RETURN NEW;
    END IF;
    IF NEW.multipart_step='OPEN' AND NOT proved THEN
        part_key := OLD.multipart_part_number::text;
        receipt := NEW.multipart_receipts->part_key;
        IF (NEW.multipart_receipts-part_key)=(OLD.multipart_receipts-part_key)
            AND jsonb_typeof(receipt)='object' AND jsonb_typeof(receipt->'etag')='string'
            AND length(receipt->>'etag')>0 AND jsonb_typeof(receipt->'size')='number'
            AND receipt->>'size' ~ '^[1-9][0-9]{0,6}$'
            AND (receipt->'size') BETWEEN to_jsonb(1) AND to_jsonb(8388608) THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'Multipart PART requires its normal receipt or an exact disposal proof' USING ERRCODE='23514';
END $$;
CREATE TRIGGER nd_keep_multipart_part_attempt BEFORE INSERT OR UPDATE ON nd_payload
    FOR EACH ROW EXECUTE FUNCTION nd_keep_multipart_part_attempt();

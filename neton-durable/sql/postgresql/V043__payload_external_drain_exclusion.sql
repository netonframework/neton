-- External profiles cannot participate in a managed-only quiescence seal.
CREATE INDEX nd_payload_external_unfinished ON nd_payload(tenant)
    WHERE NOT cleanup_final AND upload_phase IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED');

CREATE FUNCTION nd_payload_guard_external_admission() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.cleanup_final OR NEW.upload_phase NOT IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED') THEN
        RETURN NEW;
    END IF;
    IF TG_OP='UPDATE' THEN
        IF OLD.tenant=NEW.tenant AND NOT OLD.cleanup_final
            AND OLD.upload_phase IN ('EXTERNAL_RESERVED','EXTERNAL_CLAIMED','EXTERNAL_CLOSED') THEN
            RETURN NEW;
        END IF;
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'External payload admission requires READ COMMITTED' USING ERRCODE='25000';
    END IF;
    IF NOT pg_try_advisory_xact_lock_shared(hashtextextended('neton-payload-io-drain:'||NEW.tenant,0)) THEN
        RAISE EXCEPTION 'External payload admission and managed drain are mutually exclusive'
            USING ERRCODE='55P03';
    END IF;
    IF EXISTS (SELECT 1 FROM nd_payload_io_drain WHERE tenant=NEW.tenant) THEN
        RAISE EXCEPTION 'External payload admission is closed by the managed drain' USING ERRCODE='55P03';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_payload_external_drain_exclusion
    BEFORE INSERT OR UPDATE OF tenant,upload_phase,cleanup_final ON nd_payload
    FOR EACH ROW EXECUTE FUNCTION nd_payload_guard_external_admission();

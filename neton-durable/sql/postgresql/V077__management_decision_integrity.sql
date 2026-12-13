-- Requires V006. Keep validation and trigger installation atomic even in psql autocommit.
DO $install$
BEGIN
    LOCK TABLE nd_management_command, nd_management_audit IN SHARE ROW EXCLUSIVE MODE;

    IF EXISTS (
        SELECT 1 FROM nd_management_command c
        LEFT JOIN nd_management_audit a USING (receipt_id)
        WHERE c.outcome IS NULL OR a.outcome IS DISTINCT FROM c.outcome
    ) THEN
        RAISE EXCEPTION 'Incomplete or inconsistent management history' USING ERRCODE='P0077';
    END IF;

    CREATE FUNCTION nd_check_management_decision() RETURNS trigger
    LANGUAGE plpgsql SET search_path FROM CURRENT AS $check$
    BEGIN
        -- NEW may still be the reservation. Check the final rows by immutable receipt.
        IF NOT EXISTS (
            SELECT 1 FROM nd_management_command c
            JOIN nd_management_audit a USING (receipt_id)
            WHERE c.receipt_id=NEW.receipt_id AND c.outcome=a.outcome
        ) THEN
            RAISE EXCEPTION 'Management decision requires a matching audit' USING ERRCODE='P0077';
        END IF;
        RETURN NULL;
    END $check$;

    CREATE FUNCTION nd_keep_management_decision() RETURNS trigger LANGUAGE plpgsql AS $guard$
    BEGIN
        IF TG_OP='UPDATE' THEN
            IF NEW IS NOT DISTINCT FROM OLD THEN RETURN NEW; END IF;
            IF TG_TABLE_NAME='nd_management_command' AND OLD.outcome IS NULL THEN
                IF NEW.outcome IS NOT NULL AND
                   (NEW.scope,NEW.actor,NEW.command_id,NEW.digest,NEW.receipt_id) IS NOT DISTINCT FROM
                   (OLD.scope,OLD.actor,OLD.command_id,OLD.digest,OLD.receipt_id) THEN
                    RETURN NEW;
                END IF;
            END IF;
        END IF;
        RAISE EXCEPTION 'Management history is immutable' USING ERRCODE='P0077';
    END $guard$;

    -- V006's audit PK and FK guarantee at most one audit and no orphan inserts.
    CREATE CONSTRAINT TRIGGER nd_management_decision_complete
        AFTER INSERT ON nd_management_command DEFERRABLE INITIALLY DEFERRED
        FOR EACH ROW EXECUTE FUNCTION nd_check_management_decision();

    CREATE TRIGGER nd_guard_management_command BEFORE UPDATE OR DELETE ON nd_management_command
        FOR EACH ROW EXECUTE FUNCTION nd_keep_management_decision();
    CREATE TRIGGER nd_guard_management_audit BEFORE UPDATE OR DELETE ON nd_management_audit
        FOR EACH ROW EXECUTE FUNCTION nd_keep_management_decision();
    CREATE TRIGGER nd_guard_management_command_bulk BEFORE TRUNCATE ON nd_management_command
        FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_management_decision();
    CREATE TRIGGER nd_guard_management_audit_bulk BEFORE TRUNCATE ON nd_management_audit
        FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_management_decision();
END $install$;

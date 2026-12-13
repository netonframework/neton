-- Requires V017 and V077. Validate and protect the same snapshot under psql autocommit.
DO $install$
BEGIN
    LOCK TABLE nd_management_command, nd_outbox_recovery_audit IN SHARE ROW EXCLUSIVE MODE;

    -- OutboxRecovery.commandDigest uses a compact JsonArray of six strings.
    CREATE FUNCTION nd_outbox_recovery_digest(a nd_outbox_recovery_audit) RETURNS text
    LANGUAGE sql STRICT STABLE SET search_path FROM CURRENT AS $digest$
        SELECT encode(sha256(convert_to(
            '[' || to_json(a.namespace)::text || ',' || to_json(a.tenant)::text ||
            ',' || to_json(a.caller_scope)::text || ',' || to_json(a.operation_id::text)::text ||
            ',' || to_json(a.expected_attempts::text)::text || ',' || to_json(a.reason_code)::text || ']',
            'UTF8')), 'hex')
    $digest$;

    IF EXISTS (
        SELECT 1 FROM nd_management_command c
        FULL JOIN nd_outbox_recovery_audit a USING (receipt_id)
        WHERE (c.scope='outbox-recovery-v1' AND a.receipt_id IS NULL)
           OR (a.receipt_id IS NOT NULL AND (
               c.scope IS DISTINCT FROM 'outbox-recovery-v1'
               OR c.digest IS DISTINCT FROM nd_outbox_recovery_digest(a)
           ))
    ) THEN
        RAISE EXCEPTION 'Incomplete or inconsistent outbox recovery history' USING ERRCODE='P0078';
    END IF;

    CREATE FUNCTION nd_guard_outbox_recovery_audit() RETURNS trigger
    LANGUAGE plpgsql SET search_path FROM CURRENT AS $guard$
    BEGIN
        IF TG_OP <> 'INSERT' THEN
            RAISE EXCEPTION 'Outbox recovery audit is immutable' USING ERRCODE='P0078';
        END IF;
        -- V077 freezes scope and digest even while the command is reserved.
        IF NOT EXISTS (
            SELECT 1 FROM nd_management_command c
            WHERE c.receipt_id=NEW.receipt_id AND c.scope='outbox-recovery-v1'
              AND c.digest=nd_outbox_recovery_digest(NEW)
        ) THEN
            RAISE EXCEPTION 'Outbox recovery audit requires a matching command' USING ERRCODE='P0078';
        END IF;
        RETURN NULL;
    END $guard$;

    CREATE TRIGGER nd_validate_outbox_recovery_audit AFTER INSERT ON nd_outbox_recovery_audit
        FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_recovery_audit();
    CREATE TRIGGER nd_keep_outbox_recovery_audit BEFORE UPDATE OR DELETE ON nd_outbox_recovery_audit
        FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_recovery_audit();
    CREATE TRIGGER nd_keep_outbox_recovery_audit_bulk BEFORE TRUNCATE ON nd_outbox_recovery_audit
        FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_outbox_recovery_audit();

    CREATE FUNCTION nd_check_outbox_recovery_complete() RETURNS trigger
    LANGUAGE plpgsql SET search_path FROM CURRENT AS $check$
    BEGIN
        IF NOT EXISTS (SELECT 1 FROM nd_outbox_recovery_audit WHERE receipt_id=NEW.receipt_id) THEN
            RAISE EXCEPTION 'Outbox recovery command requires an audit' USING ERRCODE='P0078';
        END IF;
        RETURN NULL;
    END $check$;

    CREATE CONSTRAINT TRIGGER nd_outbox_recovery_complete
        AFTER INSERT ON nd_management_command DEFERRABLE INITIALLY DEFERRED
        FOR EACH ROW WHEN (NEW.scope='outbox-recovery-v1')
        EXECUTE FUNCTION nd_check_outbox_recovery_complete();
END $install$;

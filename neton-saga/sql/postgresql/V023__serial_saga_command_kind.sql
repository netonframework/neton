-- V013 stored only a one-way domain digest. Do not guess historical actions.
-- Both sides must install V023 before handing off newly typed domains.
ALTER TABLE ns_serial_saga_command_scope ADD COLUMN command_kind text
    CHECK (command_kind IN ('RECOVERY','CANCEL','ARCHIVE'));

CREATE FUNCTION ns_serial_saga_preserve_command_kind() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.namespace, NEW.tenant, NEW.caller_scope, NEW.command_scope)
        IS DISTINCT FROM (OLD.namespace, OLD.tenant, OLD.caller_scope, OLD.command_scope)
       OR (OLD.command_kind IS NOT NULL AND NEW.command_kind IS DISTINCT FROM OLD.command_kind) THEN
        RAISE EXCEPTION 'Serial Saga command domain cannot be rebound';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER ns_serial_saga_command_kind_guard BEFORE UPDATE ON ns_serial_saga_command_scope
    FOR EACH ROW EXECUTE FUNCTION ns_serial_saga_preserve_command_kind();

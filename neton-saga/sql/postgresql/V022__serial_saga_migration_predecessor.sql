-- Historical evidence stays on the intermediate writer, never in a successor snapshot.
ALTER TABLE ns_serial_saga_cutover ADD COLUMN predecessor_activation text,
    ADD CONSTRAINT ns_serial_saga_predecessor_phase CHECK (
        predecessor_activation IS NULL OR phase IN ('SOURCE','DRAINING','RETIRED')
    );

CREATE FUNCTION ns_serial_saga_protect_predecessor() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.predecessor_activation IS DISTINCT FROM OLD.predecessor_activation AND
       (OLD.predecessor_activation IS NOT NULL OR OLD.phase <> 'ACTIVE' OR NEW.phase <> 'SOURCE') THEN
        RAISE EXCEPTION 'Serial Saga predecessor activation cannot be replaced';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER ns_serial_saga_predecessor_guard BEFORE UPDATE ON ns_serial_saga_cutover
    FOR EACH ROW EXECUTE FUNCTION ns_serial_saga_protect_predecessor();

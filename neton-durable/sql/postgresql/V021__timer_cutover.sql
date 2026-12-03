CREATE TABLE nd_timer_cutover (
    scope text PRIMARY KEY CHECK (length(scope) BETWEEN 1 AND 128),
    plan text NOT NULL,
    phase text NOT NULL CHECK (phase IN ('STANDBY','RETIRED','ACTIVE')),
    receipt_id uuid,
    source_receipt_id uuid,
    snapshot text,
    digest text CHECK (digest ~ '^[0-9a-f]{64}$'),
    CHECK ((phase = 'STANDBY' AND receipt_id IS NULL AND source_receipt_id IS NULL AND snapshot IS NULL AND digest IS NULL)
        OR (phase = 'RETIRED' AND receipt_id IS NOT NULL AND source_receipt_id IS NULL AND snapshot IS NOT NULL AND digest IS NOT NULL)
        OR (phase = 'ACTIVE' AND receipt_id IS NOT NULL AND source_receipt_id IS NOT NULL AND snapshot IS NULL AND digest IS NOT NULL))
);

CREATE FUNCTION nd_timer_cutover_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.scope IS DISTINCT FROM NEW.scope OR OLD.plan IS DISTINCT FROM NEW.plan
        OR OLD.phase <> 'STANDBY' OR NEW.phase <> 'ACTIVE' THEN
        RAISE EXCEPTION 'timer cutover plan and committed evidence are immutable';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_timer_cutover_transition BEFORE UPDATE OR DELETE ON nd_timer_cutover
    FOR EACH ROW EXECUTE FUNCTION nd_timer_cutover_transition();

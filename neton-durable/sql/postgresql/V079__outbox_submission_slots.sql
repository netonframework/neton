-- Install under maintenance. Only plain EVENT writers without V055 use shared admission.
-- Slots are local capacity, not portable identities: imports claim their own slots.
BEGIN;
SET LOCAL statement_timeout = '30s';
LOCK TABLE nd_outbox_writer, nd_submission IN ACCESS EXCLUSIVE MODE NOWAIT;
CREATE TABLE nd_submission_slot (
    slot integer PRIMARY KEY CHECK (slot BETWEEN 1 AND 4096),
    operation_id uuid UNIQUE REFERENCES nd_submission(operation_id) ON DELETE RESTRICT
);
INSERT INTO nd_submission_slot(slot) SELECT generate_series(1,4096);
WITH existing AS (
    SELECT operation_id, row_number() OVER (ORDER BY operation_id) AS slot FROM nd_submission
)
UPDATE nd_submission_slot s SET operation_id=e.operation_id FROM existing e WHERE s.slot=e.slot;

-- Every committed key (including a compacted one) must own a distinct slot. A skipped
-- trigger, incomplete backfill or missing restored charge must not allow overbooking.
ALTER TABLE nd_submission ADD CONSTRAINT nd_submission_has_slot
    FOREIGN KEY (operation_id) REFERENCES nd_submission_slot(operation_id) DEFERRABLE INITIALLY DEFERRED;

CREATE FUNCTION nd_charge_submission_slot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE nd_submission_slot SET operation_id=NEW.operation_id
    WHERE slot=(
        SELECT slot FROM nd_submission_slot WHERE operation_id IS NULL
        ORDER BY slot LIMIT 1 FOR UPDATE SKIP LOCKED
    ) AND operation_id IS NULL;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Outbox submission capacity unavailable' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_charge_submission_slot AFTER INSERT ON nd_submission
    FOR EACH ROW EXECUTE FUNCTION nd_charge_submission_slot();
COMMIT;

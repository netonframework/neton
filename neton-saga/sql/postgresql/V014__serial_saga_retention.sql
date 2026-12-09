-- Apply after the serial Saga checkpoint and recovery schemas.
CREATE TABLE ns_serial_saga_retention (
    saga_id uuid PRIMARY KEY REFERENCES ns_serial_saga(saga_id),
    terminal_at timestamptz NOT NULL,
    archived_at timestamptz,
    input_sha256 text,
    intent_payload_digests jsonb,
    CHECK ((archived_at IS NULL AND input_sha256 IS NULL AND intent_payload_digests IS NULL) OR
           (archived_at IS NOT NULL AND archived_at >= terminal_at AND input_sha256 IS NOT NULL AND
            intent_payload_digests IS NOT NULL AND input_sha256 ~ '^[0-9a-f]{64}$' AND
            jsonb_typeof(intent_payload_digests) = 'object'))
);

CREATE FUNCTION ns_serial_saga_note_terminal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.state IN ('SUCCEEDED', 'COMPENSATED') THEN
        INSERT INTO ns_serial_saga_retention(saga_id,terminal_at)
        VALUES (NEW.saga_id,clock_timestamp()) ON CONFLICT (saga_id) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ns_serial_saga_note_terminal AFTER INSERT OR UPDATE OF state ON ns_serial_saga
FOR EACH ROW EXECUTE FUNCTION ns_serial_saga_note_terminal();

-- Older terminal rows get a new conservative retention window, never an assumed past date.
INSERT INTO ns_serial_saga_retention(saga_id,terminal_at)
SELECT saga_id,clock_timestamp() FROM ns_serial_saga WHERE state IN ('SUCCEEDED','COMPENSATED')
ON CONFLICT (saga_id) DO NOTHING;

CREATE TABLE nd_payload_migration_quiescence (
    retirement_id uuid PRIMARY KEY REFERENCES nd_migration_retirement(receipt_id),
    tenant text NOT NULL REFERENCES nd_payload_io_drain(tenant),
    drain_id text NOT NULL,
    proved_at timestamptz NOT NULL,
    deadline timestamptz NOT NULL CHECK (proved_at < deadline)
);

CREATE TRIGGER nd_payload_migration_keep_quiescence BEFORE UPDATE OR DELETE ON nd_payload_migration_quiescence
    FOR EACH ROW EXECUTE FUNCTION nd_migration_keep_cutover_fact();

CREATE TRIGGER nd_payload_migration_keep_drain BEFORE UPDATE OR DELETE ON nd_payload_io_drain
    FOR EACH ROW EXECUTE FUNCTION nd_migration_keep_cutover_fact();

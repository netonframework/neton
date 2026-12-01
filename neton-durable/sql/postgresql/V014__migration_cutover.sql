ALTER TABLE nd_migration_control DROP CONSTRAINT nd_migration_control_phase_check;
ALTER TABLE nd_migration_control ADD CONSTRAINT nd_migration_control_phase_check
    CHECK (phase IN ('FROZEN','RETIRED','ACTIVATED'));

-- Maintenance provisions one fixed plan on each participant before cutover.
-- The target row is the reservation for this deployment incarnation and epoch.
CREATE TABLE nd_migration_cutover (
    resource_id text PRIMARY KEY,
    migration_id text NOT NULL,
    source_resource text NOT NULL CHECK (length(source_resource) BETWEEN 1 AND 128),
    source_epoch bigint NOT NULL CHECK (source_epoch >= 0),
    target_resource text NOT NULL CHECK (length(target_resource) BETWEEN 1 AND 128),
    target_incarnation uuid NOT NULL,
    target_epoch bigint NOT NULL CHECK (target_epoch >= 0),
    source_snapshot_digest text NOT NULL CHECK (source_snapshot_digest ~ '^[0-9a-f]{64}$'),
    CHECK (source_resource <> target_resource AND resource_id IN (source_resource, target_resource)),
    UNIQUE (resource_id,migration_id),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_control(resource_id,migration_id)
);

CREATE TABLE nd_migration_retirement (
    resource_id text PRIMARY KEY,
    migration_id text NOT NULL,
    receipt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_cutover(resource_id,migration_id)
);

CREATE TABLE nd_migration_activation (
    resource_id text PRIMARY KEY,
    migration_id text NOT NULL,
    retirement_id uuid NOT NULL UNIQUE,
    receipt_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    manifest_version bigint NOT NULL CHECK (manifest_version >= 0),
    manifest_digest text NOT NULL CHECK (manifest_digest ~ '^[0-9a-f]{64}$'),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_cutover(resource_id,migration_id)
);

CREATE FUNCTION nd_migration_keep_cutover_fact() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'migration cutover plans and receipts are immutable' USING ERRCODE='23514';
END;
$$;

CREATE TRIGGER nd_migration_keep_cutover_plan BEFORE UPDATE OR DELETE ON nd_migration_cutover
    FOR EACH ROW EXECUTE FUNCTION nd_migration_keep_cutover_fact();
CREATE TRIGGER nd_migration_keep_retirement BEFORE UPDATE OR DELETE ON nd_migration_retirement
    FOR EACH ROW EXECUTE FUNCTION nd_migration_keep_cutover_fact();
CREATE TRIGGER nd_migration_keep_activation BEFORE UPDATE OR DELETE ON nd_migration_activation
    FOR EACH ROW EXECUTE FUNCTION nd_migration_keep_cutover_fact();

CREATE FUNCTION nd_migration_guard_cutover_phase() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    plan nd_migration_cutover%ROWTYPE;
BEGIN
    SELECT * INTO plan FROM nd_migration_cutover WHERE resource_id=OLD.resource_id;
    IF NOT FOUND THEN
        RETURN NEW;
    END IF;
    IF NEW.plan_digest IS DISTINCT FROM OLD.plan_digest THEN
        RAISE EXCEPTION 'cannot change a reserved migration plan' USING ERRCODE='23514';
    END IF;
    IF NEW.phase=OLD.phase THEN
        RETURN NEW;
    END IF;
    IF OLD.phase='FROZEN' AND (
        (NEW.phase='RETIRED' AND plan.source_resource=OLD.resource_id AND
            EXISTS (SELECT 1 FROM nd_migration_retirement WHERE resource_id=OLD.resource_id))
        OR (NEW.phase='ACTIVATED' AND plan.target_resource=OLD.resource_id AND
            EXISTS (SELECT 1 FROM nd_migration_activation WHERE resource_id=OLD.resource_id))
    ) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'invalid migration cutover phase change' USING ERRCODE='23514';
END;
$$;

CREATE TRIGGER nd_migration_cutover_phase BEFORE UPDATE OF phase,plan_digest ON nd_migration_control
    FOR EACH ROW EXECUTE FUNCTION nd_migration_guard_cutover_phase();

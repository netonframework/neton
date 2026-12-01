INSERT INTO nd_migration_control(resource_id,migration_id,plan_digest,controller_token,controller_until,phase)
VALUES ('target','plan',repeat('a',64),'controller',clock_timestamp()+interval '1 hour','FROZEN');

CREATE TABLE fixture_import (
    source_id bigint PRIMARY KEY,
    value text NOT NULL,
    target_id uuid UNIQUE REFERENCES nd_migration_mapping(target_id),
    external_key text
);
CREATE TABLE fixture_copy (object_key uuid PRIMARY KEY, value text NOT NULL);
CREATE TABLE migration_commit_gate (id integer PRIMARY KEY);
INSERT INTO migration_commit_gate VALUES (1);
CREATE FUNCTION hold_migration_commit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM id FROM migration_commit_gate WHERE id=1 FOR UPDATE;
    RETURN NEW;
END;
$$;
CREATE TRIGGER hold_migration_commit BEFORE UPDATE OF cursor_pos ON nd_migration_control
FOR EACH ROW EXECUTE FUNCTION hold_migration_commit();

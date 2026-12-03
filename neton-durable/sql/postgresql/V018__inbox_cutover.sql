CREATE TABLE nd_inbox_cutover (
    namespace text NOT NULL, tenant text NOT NULL, source_id text NOT NULL, target_id text NOT NULL,
    profile text NOT NULL CHECK (profile IN ('ASYNC','COMMITTED')),
    resource_id text NOT NULL UNIQUE REFERENCES nd_migration_cutover(resource_id),
    standby boolean NOT NULL,
    opened boolean NOT NULL DEFAULT false CHECK (standby OR NOT opened),
    PRIMARY KEY(namespace, tenant, source_id, target_id)
);

CREATE FUNCTION nd_inbox_keep_cutover() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.standby AND NOT OLD.opened AND NEW.opened AND
        (to_jsonb(NEW) - 'opened') = (to_jsonb(OLD) - 'opened') THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'invalid Inbox cutover change' USING ERRCODE='23514';
END;
$$;

CREATE TRIGGER nd_inbox_keep_cutover BEFORE UPDATE OR DELETE ON nd_inbox_cutover
    FOR EACH ROW EXECUTE FUNCTION nd_inbox_keep_cutover();

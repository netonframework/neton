-- Provision once on the authoritative writer before admitting reserved continuations.
-- Limits count permanent identities, not bytes, active deliveries, or available disk space.
CREATE TABLE nd_outbox_continuation_profile (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    resource_id text NOT NULL,
    generation bigint NOT NULL CHECK (generation > 0),
    physical_limit int NOT NULL CHECK (physical_limit BETWEEN 2 AND 4096),
    continuation_reserve int NOT NULL CHECK (continuation_reserve > 0 AND continuation_reserve < physical_limit)
);

CREATE TABLE nd_outbox_continuation (
    parent_operation_id uuid PRIMARY KEY,
    namespace text NOT NULL,
    tenant text NOT NULL,
    caller_scope text NOT NULL,
    child_key text NOT NULL CHECK (octet_length(child_key) BETWEEN 1 AND 128),
    child_digest text NOT NULL CHECK (child_digest ~ '^v1:sha256:[0-9a-f]{64}$'),
    child_operation_id uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE,
    UNIQUE (namespace,tenant,caller_scope,child_key),
    FOREIGN KEY (namespace,tenant,caller_scope,parent_operation_id)
        REFERENCES nd_submission(namespace,tenant,caller_scope,operation_id),
    CHECK (parent_operation_id<>child_operation_id)
);

CREATE FUNCTION nd_keep_outbox_continuation_admission() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Outbox continuation admission facts are immutable' USING ERRCODE='23514';
END $$;

CREATE TRIGGER nd_keep_outbox_continuation_profile BEFORE UPDATE OR DELETE ON nd_outbox_continuation_profile
    FOR EACH ROW EXECUTE FUNCTION nd_keep_outbox_continuation_admission();
CREATE TRIGGER nd_keep_outbox_continuation BEFORE UPDATE OR DELETE ON nd_outbox_continuation
    FOR EACH ROW EXECUTE FUNCTION nd_keep_outbox_continuation_admission();

CREATE FUNCTION nd_pin_outbox_continuation_profile() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM nd_outbox_writer WHERE singleton AND writable
        AND resource_id=NEW.resource_id AND generation=NEW.generation FOR UPDATE;
    IF NOT FOUND OR (SELECT count(*) FROM nd_submission)>NEW.physical_limit-NEW.continuation_reserve THEN
        RAISE EXCEPTION 'Cannot provision the Outbox continuation profile on this writer' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_pin_outbox_continuation_profile BEFORE INSERT ON nd_outbox_continuation_profile
    FOR EACH ROW EXECUTE FUNCTION nd_pin_outbox_continuation_profile();

CREATE FUNCTION nd_guard_outbox_continuation_admission() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    profile nd_outbox_continuation_profile%ROWTYPE;
    writer nd_outbox_writer%ROWTYPE;
    reservation nd_outbox_continuation%ROWTYPE;
    used bigint;
    held bigint;
    spent bigint;
BEGIN
    SELECT * INTO writer FROM nd_outbox_writer WHERE singleton FOR UPDATE;
    SELECT * INTO profile FROM nd_outbox_continuation_profile WHERE singleton;
    IF NOT FOUND AND TG_TABLE_NAME='nd_submission' THEN RETURN NEW; END IF;
    IF profile.singleton IS NULL OR writer.writable IS DISTINCT FROM true
        OR writer.resource_id IS DISTINCT FROM profile.resource_id
        OR writer.generation IS DISTINCT FROM profile.generation
        OR current_setting('transaction_isolation')<>'read committed' THEN
        RAISE EXCEPTION 'Outbox continuation writer is not provisioned' USING ERRCODE='P0055';
    END IF;

    IF TG_TABLE_NAME='nd_submission' THEN
        SELECT * INTO reservation FROM nd_outbox_continuation
        WHERE (namespace,tenant,caller_scope,child_key)=(NEW.namespace,NEW.tenant,NEW.caller_scope,NEW.submission_key);
        IF FOUND THEN
            IF NEW.operation_id<>reservation.child_operation_id OR NEW.request_digest<>reservation.child_digest THEN
                RAISE EXCEPTION 'Outbox continuation key is reserved' USING ERRCODE='P0055';
            END IF;
            RETURN NEW; -- Redeeming a reserved identity replaces its existing slot.
        END IF;
    ELSE
        IF EXISTS (SELECT 1 FROM nd_submission
            WHERE (namespace,tenant,caller_scope,submission_key)=(NEW.namespace,NEW.tenant,NEW.caller_scope,NEW.child_key))
            OR EXISTS (SELECT 1 FROM nd_outbox_continuation
                WHERE (namespace,tenant,caller_scope,child_key)=(NEW.namespace,NEW.tenant,NEW.caller_scope,NEW.child_key))
            OR EXISTS (SELECT 1 FROM nd_outbox_continuation WHERE child_operation_id=NEW.parent_operation_id) THEN
            RAISE EXCEPTION 'Continuation requires a new key and a normal parent' USING ERRCODE='P0055';
        END IF;
    END IF;

    SELECT count(*) INTO used FROM nd_submission;
    SELECT count(*), count(s.operation_id) INTO held,spent FROM nd_outbox_continuation c
        LEFT JOIN nd_submission s ON s.operation_id=c.child_operation_id;
    IF used+held-spent>=profile.physical_limit
        OR (TG_TABLE_NAME='nd_submission' AND used-spent>=profile.physical_limit-profile.continuation_reserve)
        OR (TG_TABLE_NAME='nd_outbox_continuation' AND held>=profile.continuation_reserve) THEN
        RAISE EXCEPTION 'Outbox continuation admission is full' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_outbox_submission_admission BEFORE INSERT ON nd_submission
    FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_admission();
CREATE TRIGGER nd_guard_outbox_continuation_admission BEFORE INSERT ON nd_outbox_continuation
    FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_admission();

-- The old Outbox manifest cannot transfer reservations. Refuse the drain before the admission
-- fence is installed, but still allow an operator to revoke writable authority.
CREATE FUNCTION nd_guard_outbox_continuation_writer_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM nd_outbox_continuation_profile WHERE singleton)
        AND (NEW.drain_deadline IS DISTINCT FROM OLD.drain_deadline
             OR NEW.resource_id IS DISTINCT FROM OLD.resource_id
             OR NEW.generation IS DISTINCT FROM OLD.generation) THEN
        RAISE EXCEPTION 'Outbox continuation profile does not support managed writer changes' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_outbox_continuation_writer_change
    BEFORE UPDATE OF drain_deadline,resource_id,generation ON nd_outbox_writer
    FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_writer_change();

-- Backstop for a move provisioned outside the admission API.
CREATE FUNCTION nd_guard_outbox_continuation_retirement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM nd_outbox_continuation_profile WHERE singleton AND resource_id=NEW.resource_id)
       AND EXISTS (SELECT 1 FROM nd_migration_cutover WHERE resource_id=NEW.resource_id
                    AND migration_id=NEW.migration_id AND outbox_managed) THEN
        RAISE EXCEPTION 'Managed Outbox move does not transfer the continuation profile' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_outbox_continuation_retirement BEFORE INSERT ON nd_migration_retirement
    FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_retirement();

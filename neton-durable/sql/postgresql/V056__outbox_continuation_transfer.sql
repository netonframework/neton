CREATE TABLE nd_outbox_continuation_move (
    singleton boolean NOT NULL DEFAULT true CHECK (singleton),
    side text NOT NULL CHECK (side IN ('SOURCE','TARGET')),
    migration_id text NOT NULL CHECK (octet_length(migration_id) BETWEEN 1 AND 128),
    source_resource text NOT NULL,
    source_epoch bigint NOT NULL CHECK (source_epoch>0),
    target_resource text NOT NULL CHECK (target_resource<>source_resource),
    target_epoch bigint NOT NULL CHECK (target_epoch>source_epoch),
    target_incarnation uuid NOT NULL,
    offer_id uuid NOT NULL,
    PRIMARY KEY (singleton,side)
);

CREATE TABLE nd_outbox_continuation_import (
    cursor text PRIMARY KEY CHECK (cursor='z:profile' OR cursor ~ '^t:[0-9a-f-]{36}$'),
    item jsonb NOT NULL
);

CREATE TRIGGER nd_keep_outbox_continuation_move BEFORE UPDATE OR DELETE OR TRUNCATE
    ON nd_outbox_continuation_move FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_outbox_continuation_admission();
CREATE TRIGGER nd_keep_outbox_continuation_import BEFORE UPDATE OR DELETE OR TRUNCATE
    ON nd_outbox_continuation_import FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_outbox_continuation_admission();

-- Admission of standby facts is limited to the reserved, verified plan while the writer is closed.
CREATE FUNCTION nd_outbox_continuation_target_ready() RETURNS boolean LANGUAGE sql STABLE
RETURN NOT EXISTS (SELECT 1 FROM pg_proc WHERE oid=to_regprocedure('public.nd_reject_restored_outbox_writer_change()'))
    AND EXISTS (
        SELECT 1 FROM nd_outbox_continuation_move m
        JOIN nd_outbox_writer w ON w.singleton AND w.resource_id=m.target_resource AND w.generation=m.target_epoch
        JOIN nd_migration_cutover p ON (p.resource_id,p.migration_id)=(m.target_resource,m.migration_id)
        JOIN nd_migration_control c ON (c.resource_id,c.migration_id)=(p.resource_id,p.migration_id)
        WHERE m.side='TARGET' AND NOT w.writable AND w.drain_deadline IS NULL AND p.outbox_managed
          AND (p.source_resource,p.source_epoch,p.target_resource,p.target_epoch,p.target_incarnation)=
              (m.source_resource,m.source_epoch,m.target_resource,m.target_epoch,m.target_incarnation)
          AND c.phase='FROZEN' AND c.verified_version=c.manifest_version AND c.verified_digest=p.source_snapshot_digest
          AND EXISTS (SELECT 1 FROM nd_outbox_continuation_import i WHERE i.cursor='z:profile'
                AND i.item->'profile'->>'offer_id'=m.offer_id::text)
    );

CREATE OR REPLACE FUNCTION nd_pin_outbox_continuation_profile() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM nd_outbox_writer WHERE singleton AND resource_id=NEW.resource_id
        AND generation=NEW.generation FOR UPDATE;
    IF FOUND AND nd_outbox_continuation_target_ready() AND EXISTS (
        SELECT 1 FROM nd_outbox_continuation_import WHERE cursor='z:profile'
          AND (item->'profile')-'offer_id'::text=
              jsonb_build_object('physical_limit',NEW.physical_limit,'continuation_reserve',NEW.continuation_reserve)
    ) THEN RETURN NEW; END IF;
    IF NOT EXISTS (SELECT 1 FROM nd_outbox_writer WHERE singleton AND writable
            AND resource_id=NEW.resource_id AND generation=NEW.generation)
       OR (SELECT count(*) FROM nd_submission)>NEW.physical_limit-NEW.continuation_reserve THEN
        RAISE EXCEPTION 'Cannot provision the Outbox continuation profile on this writer' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION nd_guard_outbox_continuation_admission() RETURNS trigger LANGUAGE plpgsql AS $$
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
    IF TG_TABLE_NAME='nd_outbox_continuation' AND NOT writer.writable THEN
        IF profile.resource_id=writer.resource_id AND profile.generation=writer.generation
            AND nd_outbox_continuation_target_ready() AND EXISTS (
                SELECT 1 FROM nd_outbox_continuation_import WHERE cursor='t:'||NEW.parent_operation_id::text
                    AND item->'continuation'=to_jsonb(NEW)
            ) THEN RETURN NEW; END IF;
        RAISE EXCEPTION 'Continuation differs from verified transfer' USING ERRCODE='P0055';
    END IF;
    IF profile.singleton IS NULL OR writer.writable IS DISTINCT FROM true OR writer.drain_deadline IS NOT NULL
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
            RETURN NEW;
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

CREATE OR REPLACE FUNCTION nd_guard_outbox_continuation_writer_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT OLD.writable AND NEW.writable
        AND EXISTS (SELECT 1 FROM nd_outbox_continuation_move WHERE side='TARGET')
        AND (NOT nd_outbox_continuation_target_ready()
            OR NOT EXISTS (SELECT 1 FROM nd_outbox_continuation_profile
                WHERE (resource_id,generation)=(OLD.resource_id,OLD.generation))
            OR (SELECT count(*) FROM nd_outbox_continuation) <>
                (SELECT count(*) FROM nd_outbox_continuation_import WHERE cursor LIKE 't:%')) THEN
        RAISE EXCEPTION 'Outbox continuation standby is not verified and installed' USING ERRCODE='P0055';
    END IF;
    IF EXISTS (SELECT 1 FROM nd_outbox_continuation_profile WHERE singleton)
        AND (NEW.drain_deadline IS DISTINCT FROM OLD.drain_deadline
             OR NEW.resource_id IS DISTINCT FROM OLD.resource_id
             OR NEW.generation IS DISTINCT FROM OLD.generation)
        AND NOT (OLD.writable AND NEW.writable AND OLD.drain_deadline IS NULL AND NEW.drain_deadline IS NOT NULL
            AND (NEW.resource_id,NEW.generation)=(OLD.resource_id,OLD.generation)
            AND EXISTS (SELECT 1 FROM nd_outbox_continuation_move m WHERE m.side='SOURCE'
                AND (m.source_resource,m.source_epoch)=(OLD.resource_id,OLD.generation))) THEN
        RAISE EXCEPTION 'Outbox continuation writer change lacks a V056 reservation' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

DROP TRIGGER nd_guard_outbox_continuation_writer_change ON nd_outbox_writer;
CREATE TRIGGER nd_guard_outbox_continuation_writer_change
    BEFORE UPDATE OF drain_deadline,resource_id,generation,writable ON nd_outbox_writer
    FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_writer_change();

CREATE OR REPLACE FUNCTION nd_guard_outbox_continuation_retirement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM nd_outbox_continuation_profile WHERE singleton AND resource_id=NEW.resource_id)
        AND EXISTS (SELECT 1 FROM nd_migration_cutover WHERE resource_id=NEW.resource_id
                    AND migration_id=NEW.migration_id AND outbox_managed)
        AND NOT EXISTS (
            SELECT 1 FROM nd_outbox_continuation_move m
            JOIN nd_outbox_writer w ON w.singleton AND NOT w.writable AND w.drain_deadline IS NOT NULL
            JOIN nd_migration_cutover p ON (p.resource_id,p.migration_id)=(NEW.resource_id,NEW.migration_id)
            WHERE m.side='SOURCE' AND m.migration_id=NEW.migration_id
              AND (m.source_resource,m.source_epoch)=(w.resource_id,w.generation)
              AND (m.source_resource,m.source_epoch,m.target_resource,m.target_epoch,m.target_incarnation)=
                  (p.source_resource,p.source_epoch,p.target_resource,p.target_epoch,p.target_incarnation)
        ) THEN
        RAISE EXCEPTION 'Outbox continuation retirement differs from reserved move' USING ERRCODE='P0055';
    END IF;
    RETURN NEW;
END $$;

CREATE FUNCTION nd_guard_outbox_continuation_target_plan() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM nd_outbox_writer WHERE singleton AND resource_id=NEW.resource_id FOR UPDATE;
    IF TG_TABLE_NAME='nd_migration_control' THEN
        IF EXISTS (SELECT 1 FROM nd_outbox_continuation_move m WHERE m.side='TARGET' AND m.target_resource=NEW.resource_id
                AND m.migration_id<>NEW.migration_id) THEN
            RAISE EXCEPTION 'Outbox continuation standby is reserved by another migration' USING ERRCODE='P0055';
        END IF;
    ELSE
        IF EXISTS (SELECT 1 FROM nd_outbox_continuation_move m WHERE m.side='TARGET' AND m.target_resource=NEW.resource_id
                AND (NOT NEW.outbox_managed OR
                    (NEW.migration_id,NEW.source_resource,NEW.source_epoch,NEW.target_resource,NEW.target_epoch,NEW.target_incarnation)
                    IS DISTINCT FROM (m.migration_id,m.source_resource,m.source_epoch,m.target_resource,m.target_epoch,m.target_incarnation))) THEN
            RAISE EXCEPTION 'Outbox continuation standby is reserved by another plan' USING ERRCODE='P0055';
        END IF;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_outbox_continuation_control BEFORE INSERT OR UPDATE OF resource_id,migration_id
    ON nd_migration_control FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_target_plan();
CREATE TRIGGER nd_guard_outbox_continuation_plan BEFORE INSERT
    ON nd_migration_cutover FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_target_plan();

CREATE FUNCTION nd_guard_outbox_continuation_import() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM nd_outbox_writer WHERE singleton FOR UPDATE;
    IF to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NOT NULL OR NOT EXISTS (
        SELECT 1 FROM nd_outbox_continuation_move m
        JOIN nd_outbox_writer w ON w.singleton AND (w.resource_id,w.generation)=(m.target_resource,m.target_epoch)
        WHERE m.side='TARGET' AND NOT w.writable AND w.drain_deadline IS NULL
          AND (NEW.cursor<>'z:profile' OR NEW.item->'profile'->>'offer_id'=m.offer_id::text)
    ) THEN RAISE EXCEPTION 'Continuation import differs from standby offer' USING ERRCODE='P0055'; END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_outbox_continuation_import BEFORE INSERT ON nd_outbox_continuation_import
    FOR EACH ROW EXECUTE FUNCTION nd_guard_outbox_continuation_import();

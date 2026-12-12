-- Opt in at target reservation. Reuse V054's final group and checkpoint
-- columns, but never accept a V054 profile in place of a frozen-version pin.
ALTER TABLE nd_migration_cutover
    ADD COLUMN frozen_version_group_roster_digest text,
    DROP CONSTRAINT nd_frozen_version_target_profile,
    DROP CONSTRAINT nd_grouped_closed_external_checkpoint,
    ADD CONSTRAINT nd_frozen_version_target_profile CHECK (
        (frozen_version_profile_digest IS NULL AND frozen_version_group_roster_digest IS NULL)
        OR ((frozen_version_profile_digest ~ '^[0-9a-f]{64}$') IS TRUE
            AND resource_id=target_resource AND NOT outbox_managed AND closed_external_profile_digest IS NULL
            AND (frozen_version_group_roster_digest IS NULL OR
                frozen_version_group_roster_digest ~ '^[0-9a-f]{64}$')
            AND (frozen_version_group_roster_digest IS NOT NULL OR activation_group IS NULL))),
    ADD CONSTRAINT nd_grouped_closed_external_checkpoint CHECK (
        (grouped_manifest_version IS NULL AND grouped_manifest_digest IS NULL AND (
            (closed_external_profile_digest IS NULL AND frozen_version_group_roster_digest IS NULL)
            OR activation_group IS NULL))
        OR ((closed_external_profile_digest IS NOT NULL OR frozen_version_group_roster_digest IS NOT NULL)
            AND activation_group IS NOT NULL AND (grouped_manifest_version>=0) IS TRUE
            AND (grouped_manifest_digest ~ '^[0-9a-f]{64}$') IS TRUE));

ALTER TABLE nd_migration_activation
    ADD COLUMN frozen_version_activation_group_digest text
        CHECK (frozen_version_activation_group_digest ~ '^[0-9a-f]{64}$');

-- Only the guarded function can grant the initial cutover row update. This
-- short-lived marker is private to the pin transaction and is never evidence.
CREATE TABLE nd_frozen_version_group_pin_work (
    resource_id text PRIMARY KEY,
    migration_id text NOT NULL,
    tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
    controller_token text NOT NULL,
    group_digest text NOT NULL,
    manifest_version bigint NOT NULL,
    manifest_digest text NOT NULL,
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_cutover(resource_id,migration_id)
);
REVOKE ALL ON TABLE nd_frozen_version_group_pin_work FROM PUBLIC;

CREATE OR REPLACE FUNCTION nd_migration_keep_grouped_cutover_plan() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE control nd_migration_control%ROWTYPE;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.closed_external_profile_digest IS NOT NULL OR NEW.frozen_version_group_roster_digest IS NOT NULL THEN
            SELECT * INTO control FROM nd_migration_control
                WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id FOR UPDATE NOWAIT;
            IF NOT FOUND OR NEW.activation_group IS NOT NULL OR control.phase<>'FROZEN'
                OR control.manifest_version<>0 OR control.cursor_pos<>0 OR control.verified_version IS NOT NULL
                OR EXISTS (SELECT 1 FROM nd_migration_batch
                    WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id) THEN
                RAISE EXCEPTION 'Grouped reservation must precede copying and group pinning' USING ERRCODE='23514';
            END IF;
        END IF;
        RETURN NEW;
    END IF;

    IF TG_OP='UPDATE' AND OLD.activation_group IS NULL AND NEW.activation_group IS NOT NULL
        AND (OLD.closed_external_profile_digest IS NOT NULL OR OLD.frozen_version_group_roster_digest IS NOT NULL)
        AND (to_jsonb(OLD)-ARRAY['activation_group','grouped_manifest_version','grouped_manifest_digest'])
            = (to_jsonb(NEW)-ARRAY['activation_group','grouped_manifest_version','grouped_manifest_digest']) THEN
        SELECT * INTO control FROM nd_migration_control
            WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id FOR UPDATE NOWAIT;
        IF FOUND AND control.phase='FROZEN' AND NEW.grouped_manifest_version=control.manifest_version THEN
            IF OLD.closed_external_profile_digest IS NOT NULL AND control.verified_version IS NOT NULL
                AND NEW.grouped_manifest_version=control.verified_version
                AND NEW.grouped_manifest_digest=control.verified_digest THEN
                RETURN NEW;
            END IF;
            IF OLD.frozen_version_group_roster_digest IS NOT NULL AND control.verified_version IS NULL
                AND EXISTS (SELECT FROM nd_frozen_version_group_pin_work w
                    JOIN nd_frozen_version_target_seal s USING (resource_id,migration_id,manifest_version,manifest_digest)
                    WHERE w.resource_id=OLD.resource_id AND w.migration_id=OLD.migration_id
                      AND w.tx=pg_current_xact_id_if_assigned() AND w.controller_token=control.controller_token
                      AND control.controller_until>clock_timestamp()
                      AND w.group_digest=NEW.activation_group AND w.manifest_version=NEW.grouped_manifest_version
                      AND w.manifest_digest=NEW.grouped_manifest_digest AND s.cursor_pos=control.cursor_pos) THEN
                RETURN NEW;
            END IF;
        END IF;
    END IF;
    RAISE EXCEPTION 'migration cutover plans are immutable except for the initial verified group pin'
        USING ERRCODE='23514';
END $$;

-- V063's readiness readers already require verified_version/digest. Keep
-- those fields unset for a sealed grouped member until the exact group pin.
-- The seal row itself remains available to compute the final group digest.
CREATE OR REPLACE FUNCTION nd_frozen_version_target_checkpoint() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p nd_migration_cutover%ROWTYPE; s nd_frozen_version_target_seal%ROWTYPE;
BEGIN
    SELECT * INTO p FROM nd_migration_cutover
        WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id;
    IF p.frozen_version_profile_digest IS NULL THEN RETURN NEW; END IF;
    SELECT * INTO s FROM nd_frozen_version_target_seal WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id;
    IF p.frozen_version_group_roster_digest IS NOT NULL AND p.activation_group IS NULL AND s.resource_id IS NOT NULL THEN
        IF NEW.phase<>'FROZEN' OR (NEW.manifest_version,NEW.cursor_pos)
                IS DISTINCT FROM (s.manifest_version,s.cursor_pos)
            OR ((NEW.verified_version IS NOT NULL OR NEW.verified_digest IS NOT NULL)
                AND (NEW.verified_version,NEW.verified_digest) IS DISTINCT FROM (s.manifest_version,s.manifest_digest)) THEN
            RAISE EXCEPTION 'Unpinned grouped target differs from its local seal' USING ERRCODE='23514';
        END IF;
        NEW.verified_version := NULL;
        NEW.verified_digest := NULL;
        RETURN NEW;
    END IF;
    IF (s.resource_id IS NULL AND (NEW.verified_version IS NOT NULL OR NEW.phase<>'FROZEN')) OR
        (s.resource_id IS NOT NULL AND (NEW.manifest_version,NEW.cursor_pos,NEW.verified_version,NEW.verified_digest)
            IS DISTINCT FROM (s.manifest_version,s.cursor_pos,s.manifest_version,s.manifest_digest)) OR
        (NEW.phase='ACTIVATED' AND NOT EXISTS (SELECT FROM nd_migration_activation a
            WHERE a.resource_id=OLD.resource_id AND a.migration_id=OLD.migration_id
              AND a.frozen_version_profile_digest=p.frozen_version_profile_digest
              AND a.frozen_version_activation_group_digest IS NOT DISTINCT FROM p.activation_group
              AND a.manifest_version=s.manifest_version AND a.manifest_digest=s.manifest_digest)) THEN
        RAISE EXCEPTION 'Frozen version activation or checkpoint lacks matching sealed evidence' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION nd_frozen_version_activation_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p nd_migration_cutover%ROWTYPE;
BEGIN
    SELECT * INTO p FROM nd_migration_cutover WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF p.frozen_version_profile_digest IS DISTINCT FROM NEW.frozen_version_profile_digest
        OR (p.frozen_version_profile_digest IS NULL AND NEW.frozen_version_activation_group_digest IS NOT NULL)
        OR (p.frozen_version_profile_digest IS NOT NULL AND (
            NEW.frozen_version_activation_group_digest IS DISTINCT FROM p.activation_group
            OR (p.frozen_version_group_roster_digest IS NOT NULL AND (
                p.activation_group IS NULL OR NEW.manifest_version IS DISTINCT FROM p.grouped_manifest_version
                OR NEW.manifest_digest IS DISTINCT FROM p.grouped_manifest_digest))
            OR NOT EXISTS (
                SELECT FROM nd_frozen_version_target_seal s JOIN nd_migration_control c USING (resource_id,migration_id)
                WHERE s.resource_id=NEW.resource_id AND s.migration_id=NEW.migration_id AND c.phase='FROZEN'
                  AND s.manifest_version=NEW.manifest_version AND s.manifest_digest=NEW.manifest_digest
                  AND c.manifest_version=s.manifest_version AND c.cursor_pos=s.cursor_pos
                  AND c.verified_version=s.manifest_version AND c.verified_digest=s.manifest_digest))) THEN
        RAISE EXCEPTION 'Frozen version activation differs from sealed target or pinned group' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;

-- The maintenance caller computes roster/group with MultiResourceMigration.
-- SQL pins only the pre-provisioned roster at its exact sealed checkpoint.
CREATE FUNCTION nd_pin_grouped_frozen_version_target(
    p_resource text, p_migration text, p_plan text, p_controller text, p_profile text, p_roster text,
    p_group text, p_inventory text, p_version bigint, p_manifest text
) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
DECLARE
    c public.nd_migration_control%ROWTYPE;
    p public.nd_migration_cutover%ROWTYPE;
    s public.nd_frozen_version_target_seal%ROWTYPE;
BEGIN
    IF current_setting('transaction_isolation')<>'read committed'
       OR (p_group ~ '^[0-9a-f]{64}$') IS NOT TRUE
       OR to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL
       OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
       OR to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NOT NULL
       OR NOT pg_try_advisory_xact_lock(hashtextextended('neton-durable:'||p_resource,0)) THEN
        RETURN false;
    END IF;
    SELECT * INTO c FROM public.nd_migration_control WHERE resource_id=p_resource AND migration_id=p_migration FOR UPDATE NOWAIT;
    IF NOT FOUND OR c.phase<>'FROZEN' OR c.plan_digest IS DISTINCT FROM p_plan
       OR c.controller_token IS DISTINCT FROM p_controller OR c.controller_until<=clock_timestamp() THEN
        RETURN false;
    END IF;
    SELECT * INTO p FROM public.nd_migration_cutover WHERE resource_id=p_resource AND migration_id=p_migration;
    IF p.frozen_version_group_roster_digest IS NULL OR p.frozen_version_group_roster_digest IS DISTINCT FROM p_roster
       OR p.frozen_version_profile_digest IS DISTINCT FROM p_profile OR p.target_resource<>p_resource THEN
        RETURN false;
    END IF;
    SELECT seal.* INTO s FROM public.nd_frozen_version_target_seal seal
        JOIN public.nd_frozen_version_target_pin i USING (resource_id,migration_id)
        WHERE seal.resource_id=p_resource AND seal.migration_id=p_migration AND i.inventory_digest=p_inventory;
    IF NOT FOUND OR (s.manifest_version,s.manifest_digest) IS DISTINCT FROM (p_version,p_manifest)
       OR (s.manifest_version,s.cursor_pos) IS DISTINCT FROM (c.manifest_version,c.cursor_pos) THEN
        RETURN false;
    END IF;
    IF p.activation_group IS NOT NULL THEN
        RETURN (p.activation_group,p.grouped_manifest_version,p.grouped_manifest_digest,c.verified_version,c.verified_digest)
            IS NOT DISTINCT FROM (p_group,p_version,p_manifest,p_version,p_manifest);
    END IF;
    IF c.verified_version IS NOT NULL OR c.verified_digest IS NOT NULL THEN RETURN false; END IF;

    INSERT INTO public.nd_frozen_version_group_pin_work(
        resource_id,migration_id,controller_token,group_digest,manifest_version,manifest_digest)
    VALUES (p_resource,p_migration,p_controller,p_group,p_version,p_manifest);
    UPDATE public.nd_migration_cutover SET activation_group=p_group,grouped_manifest_version=p_version,grouped_manifest_digest=p_manifest
    WHERE resource_id=p_resource AND migration_id=p_migration AND activation_group IS NULL;
    IF NOT FOUND THEN RAISE EXCEPTION 'Frozen version group pin was not installed' USING ERRCODE='23514'; END IF;
    UPDATE public.nd_migration_control SET verified_version=p_version,verified_digest=p_manifest
    WHERE resource_id=p_resource AND migration_id=p_migration AND phase='FROZEN'
      AND controller_token=p_controller AND controller_until>clock_timestamp();
    IF NOT FOUND THEN RAISE EXCEPTION 'Frozen version group pin lost controller authority' USING ERRCODE='23514'; END IF;
    DELETE FROM public.nd_frozen_version_group_pin_work WHERE resource_id=p_resource;
    RETURN true;
END $$;
REVOKE ALL ON FUNCTION nd_pin_grouped_frozen_version_target(text,text,text,text,text,text,text,text,bigint,text) FROM PUBLIC;

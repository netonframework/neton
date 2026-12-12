ALTER TABLE nd_migration_cutover
    ADD COLUMN closed_external_profile_digest text,
    ADD COLUMN closed_external_group_roster_digest text,
    ADD COLUMN grouped_manifest_version bigint,
    ADD COLUMN grouped_manifest_digest text,
    ADD CONSTRAINT nd_grouped_closed_external_profile CHECK (
        (closed_external_profile_digest IS NULL AND closed_external_group_roster_digest IS NULL)
        OR ((closed_external_profile_digest ~ '^[0-9a-f]{64}$') IS TRUE
            AND (closed_external_group_roster_digest ~ '^[0-9a-f]{64}$') IS TRUE
            AND resource_id=target_resource AND NOT outbox_managed)
    ),
    ADD CONSTRAINT nd_grouped_closed_external_checkpoint CHECK (
        (grouped_manifest_version IS NULL AND grouped_manifest_digest IS NULL
            AND (closed_external_profile_digest IS NULL OR activation_group IS NULL))
        OR (closed_external_profile_digest IS NOT NULL AND activation_group IS NOT NULL
            AND (grouped_manifest_version>=0) IS TRUE AND (grouped_manifest_digest ~ '^[0-9a-f]{64}$') IS TRUE)
    );

ALTER TABLE nd_migration_activation
    ADD COLUMN closed_external_profile_digest text CHECK (closed_external_profile_digest ~ '^[0-9a-f]{64}$');

CREATE FUNCTION nd_migration_keep_grouped_cutover_plan() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE control nd_migration_control%ROWTYPE;
BEGIN
    IF TG_OP='INSERT' THEN
        IF NEW.closed_external_profile_digest IS NOT NULL THEN
            SELECT * INTO control FROM nd_migration_control
                WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id FOR UPDATE NOWAIT;
            IF NOT FOUND OR NEW.activation_group IS NOT NULL OR control.phase<>'FROZEN'
                OR control.manifest_version<>0 OR control.cursor_pos<>0 OR control.verified_version IS NOT NULL
                OR EXISTS (SELECT 1 FROM nd_migration_batch
                    WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id) THEN
                RAISE EXCEPTION 'Grouped closed external reservation must precede copying and group pinning'
                    USING ERRCODE='23514';
            END IF;
        END IF;
        RETURN NEW;
    END IF;

    IF TG_OP='UPDATE' AND OLD.closed_external_profile_digest IS NOT NULL AND OLD.activation_group IS NULL
        AND NEW.activation_group IS NOT NULL
        AND (to_jsonb(OLD)-ARRAY['activation_group','grouped_manifest_version','grouped_manifest_digest'])
            = (to_jsonb(NEW)-ARRAY['activation_group','grouped_manifest_version','grouped_manifest_digest']) THEN
        -- The public pin operation takes the resource gate and locks this row first.
        SELECT * INTO control FROM nd_migration_control
            WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id FOR UPDATE NOWAIT;
        IF FOUND AND control.phase='FROZEN' AND control.verified_version IS NOT NULL
            AND NEW.grouped_manifest_version=control.manifest_version
            AND NEW.grouped_manifest_version=control.verified_version
            AND NEW.grouped_manifest_digest=control.verified_digest THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'migration cutover plans and receipts are immutable except for the initial verified group pin'
        USING ERRCODE='23514';
END $$;

DROP TRIGGER nd_migration_keep_cutover_plan ON nd_migration_cutover;
CREATE TRIGGER nd_migration_keep_cutover_plan BEFORE INSERT OR UPDATE OR DELETE ON nd_migration_cutover
FOR EACH ROW EXECUTE FUNCTION nd_migration_keep_grouped_cutover_plan();

CREATE FUNCTION nd_migration_guard_grouped_checkpoint() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE reservation nd_migration_cutover%ROWTYPE;
BEGIN
    SELECT * INTO reservation FROM nd_migration_cutover
        WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id;
    IF reservation.closed_external_profile_digest IS NULL THEN RETURN NEW; END IF;
    IF reservation.activation_group IS NOT NULL AND ROW(NEW.cursor_pos,NEW.manifest_version,NEW.verified_version,NEW.verified_digest)
        IS DISTINCT FROM ROW(OLD.cursor_pos,OLD.manifest_version,OLD.verified_version,OLD.verified_digest) THEN
        RAISE EXCEPTION 'Grouped closed external checkpoint is pinned' USING ERRCODE='23514';
    END IF;
    IF NEW.phase='ACTIVATED' AND OLD.phase<>'ACTIVATED' AND (
        reservation.activation_group IS NULL OR NOT EXISTS (
            SELECT 1 FROM nd_migration_activation a WHERE a.resource_id=reservation.resource_id
                AND a.migration_id=reservation.migration_id
                AND a.closed_external_profile_digest=reservation.closed_external_profile_digest
                AND a.manifest_version=reservation.grouped_manifest_version
                AND a.manifest_digest=reservation.grouped_manifest_digest)) THEN
        RAISE EXCEPTION 'Grouped closed external activation requires the matching pinned receipt' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_migration_grouped_checkpoint BEFORE UPDATE ON nd_migration_control
FOR EACH ROW EXECUTE FUNCTION nd_migration_guard_grouped_checkpoint();

CREATE FUNCTION nd_migration_require_grouped_copy_open(batch_resource text, batch_migration text) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM nd_migration_cutover WHERE resource_id=batch_resource AND migration_id=batch_migration
        AND closed_external_profile_digest IS NOT NULL) THEN
        -- Share the control row with pinning. Re-read after the lock, not before it.
        PERFORM 1 FROM nd_migration_control WHERE resource_id=batch_resource AND migration_id=batch_migration FOR UPDATE NOWAIT;
        IF EXISTS (SELECT 1 FROM nd_migration_cutover WHERE resource_id=batch_resource AND migration_id=batch_migration
            AND activation_group IS NOT NULL) THEN
            RAISE EXCEPTION 'Grouped closed external batch writes are closed after the group pin' USING ERRCODE='23514';
        END IF;
    END IF;
END $$;

CREATE FUNCTION nd_migration_guard_grouped_batch() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP<>'INSERT' THEN
        PERFORM nd_migration_require_grouped_copy_open(OLD.resource_id,OLD.migration_id);
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    PERFORM nd_migration_require_grouped_copy_open(NEW.resource_id,NEW.migration_id);
    RETURN NEW;
END $$;

CREATE TRIGGER nd_migration_grouped_batch BEFORE INSERT OR UPDATE OR DELETE ON nd_migration_batch
FOR EACH ROW EXECUTE FUNCTION nd_migration_guard_grouped_batch();

CREATE OR REPLACE FUNCTION nd_require_owned_payload_profile() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE reservation nd_migration_cutover%ROWTYPE;
BEGIN
    SELECT * INTO reservation FROM nd_migration_cutover
        WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF TG_OP='UPDATE' THEN
        IF reservation.closed_external_profile_digest IS NOT NULL THEN
            RAISE EXCEPTION 'Grouped closed external plans require immutable external owned payload bindings'
                USING ERRCODE='55000';
        END IF;
        RETURN NEW;
    END IF;
    IF reservation.closed_external_profile_digest IS NOT NULL THEN
        PERFORM nd_migration_require_grouped_copy_open(NEW.resource_id,NEW.migration_id);
        IF NEW.source_object_key IS NULL OR NEW.target_owner IS NULL THEN
            RAISE EXCEPTION 'Grouped closed external plans require external owned payload bindings' USING ERRCODE='55000';
        END IF;
    END IF;
    IF NEW.target_owner IS NOT NULL AND (
        reservation.target_resource IS DISTINCT FROM NEW.resource_id
        OR reservation.source_resource IS DISTINCT FROM NEW.owner_source_resource
        OR (reservation.activation_group IS NULL AND reservation.closed_external_profile_digest IS NULL)
        OR (SELECT count(*) FROM nd_migration_batch_payload p
            WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id) >= 100
    ) THEN
        RAISE EXCEPTION 'Missing owned payload profile or bound exceeded' USING ERRCODE='55000';
    END IF;
    IF EXISTS (SELECT 1 FROM nd_migration_batch_payload p
        WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id
          AND ((p.target_owner IS NULL) <> (NEW.target_owner IS NULL)
               OR (NEW.target_owner IS NOT NULL AND (p.tenant<>NEW.tenant
                   OR p.owner_source_tenant<>NEW.owner_source_tenant)))
    ) THEN
        RAISE EXCEPTION 'Cannot mix owned and generic payloads or tenants' USING ERRCODE='55000';
    END IF;
    RETURN NEW;
END $$;

DROP TRIGGER nd_owned_payload_profile ON nd_migration_batch_payload;
CREATE TRIGGER nd_owned_payload_profile BEFORE INSERT OR UPDATE ON nd_migration_batch_payload
FOR EACH ROW EXECUTE FUNCTION nd_require_owned_payload_profile();

CREATE FUNCTION nd_migration_require_grouped_activation_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE reservation nd_migration_cutover%ROWTYPE;
BEGIN
    SELECT * INTO reservation FROM nd_migration_cutover
        WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF NEW.closed_external_profile_digest IS DISTINCT FROM reservation.closed_external_profile_digest
        OR (reservation.closed_external_profile_digest IS NOT NULL AND (
            reservation.activation_group IS NULL
            OR NEW.manifest_version IS DISTINCT FROM reservation.grouped_manifest_version
            OR NEW.manifest_digest IS DISTINCT FROM reservation.grouped_manifest_digest)) THEN
        RAISE EXCEPTION 'Grouped closed external activation receipt does not match the reservation and checkpoint'
            USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_migration_grouped_activation_receipt BEFORE INSERT ON nd_migration_activation
FOR EACH ROW EXECUTE FUNCTION nd_migration_require_grouped_activation_receipt();

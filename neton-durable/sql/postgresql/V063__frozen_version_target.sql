ALTER TABLE nd_migration_cutover ADD COLUMN frozen_version_profile_digest text,
    ADD CONSTRAINT nd_frozen_version_target_profile CHECK (frozen_version_profile_digest IS NULL OR (
        frozen_version_profile_digest ~ '^[0-9a-f]{64}$' AND resource_id=target_resource AND NOT outbox_managed
        AND activation_group IS NULL AND closed_external_profile_digest IS NULL));
ALTER TABLE nd_migration_activation ADD COLUMN frozen_version_profile_digest text
    CHECK (frozen_version_profile_digest ~ '^[0-9a-f]{64}$');
ALTER TABLE nd_migration_batch_payload ADD COLUMN frozen_inventory_digest text,
    ADD COLUMN frozen_source_version text, ADD COLUMN frozen_source_store text,
    ADD CONSTRAINT nd_frozen_version_binding_shape CHECK (
        (frozen_inventory_digest IS NULL AND frozen_source_version IS NULL AND frozen_source_store IS NULL)
        OR ((frozen_inventory_digest ~ '^[0-9a-f]{64}$') IS TRUE AND source_object_key IS NOT NULL
            AND (length(frozen_source_version) BETWEEN 1 AND 1024 AND frozen_source_version COLLATE "C" ~ '^[!-~]+$'
                AND lower(frozen_source_version)<>'null' AND strpos(frozen_source_version,',')=0) IS TRUE
            AND (length(frozen_source_store) BETWEEN 1 AND 1024) IS TRUE));

CREATE TABLE nd_frozen_version_target_pin (
    resource_id text NOT NULL, migration_id text NOT NULL,
    inventory_digest text NOT NULL CHECK (inventory_digest ~ '^[0-9a-f]{64}$'),
    isolation_evidence_id text NOT NULL CHECK (length(isolation_evidence_id) BETWEEN 1 AND 128
        AND isolation_evidence_id COLLATE "C" ~ '^[!-~]+$'),
    document jsonb NOT NULL,
    PRIMARY KEY (resource_id,migration_id),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_cutover(resource_id,migration_id),
    CHECK (inventory_digest=nd_frozen_version_digest(document))
);

CREATE TABLE nd_frozen_version_target_seal (
    resource_id text NOT NULL, migration_id text NOT NULL,
    manifest_version bigint NOT NULL CHECK (manifest_version BETWEEN 1 AND 100),
    manifest_digest text NOT NULL CHECK (manifest_digest ~ '^[0-9a-f]{64}$'),
    cursor_pos bigint NOT NULL CHECK (cursor_pos > 0),
    PRIMARY KEY (resource_id,migration_id),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_frozen_version_target_pin(resource_id,migration_id)
);

CREATE TRIGGER nd_keep_frozen_version_target_pin BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_frozen_version_target_pin
FOR EACH STATEMENT EXECUTE FUNCTION nd_migration_keep_cutover_fact();
CREATE TRIGGER nd_keep_frozen_version_target_seal BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_frozen_version_target_seal
FOR EACH STATEMENT EXECUTE FUNCTION nd_migration_keep_cutover_fact();

CREATE FUNCTION nd_frozen_version_target_fact_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c nd_migration_control%ROWTYPE;
BEGIN
    SELECT ctrl.* INTO c FROM nd_migration_control ctrl JOIN nd_migration_cutover p USING (resource_id,migration_id)
        WHERE ctrl.resource_id=NEW.resource_id AND ctrl.migration_id=NEW.migration_id
          AND p.frozen_version_profile_digest IS NOT NULL AND ctrl.phase='FROZEN'
          AND to_regclass('public.nd_payload_restore_quarantine') IS NULL
        FOR UPDATE OF ctrl NOWAIT;
    IF NOT FOUND THEN RAISE EXCEPTION 'Frozen version target is not open for maintenance' USING ERRCODE='23514'; END IF;
    IF TG_TABLE_NAME='nd_frozen_version_target_pin' THEN
        IF c.manifest_version<>0 OR c.cursor_pos<>0 OR c.verified_version IS NOT NULL OR EXISTS (
            SELECT 1 FROM nd_migration_batch WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id) THEN
            RAISE EXCEPTION 'Pin the frozen inventory before copying' USING ERRCODE='23514';
        END IF;
    ELSIF NEW.manifest_version<>c.manifest_version OR NEW.cursor_pos<>c.cursor_pos OR c.verified_version IS NOT NULL THEN
        RAISE EXCEPTION 'Frozen version target seal differs from the current checkpoint' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_frozen_version_target_pin_guard BEFORE INSERT ON nd_frozen_version_target_pin
FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_target_fact_guard();
CREATE TRIGGER nd_frozen_version_target_seal_guard BEFORE INSERT ON nd_frozen_version_target_seal
FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_target_fact_guard();

CREATE FUNCTION nd_frozen_version_batch_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP<>'INSERT' AND EXISTS (SELECT 1 FROM nd_migration_cutover
        WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id AND frozen_version_profile_digest IS NOT NULL) THEN
        RAISE EXCEPTION 'Frozen version batches are immutable' USING ERRCODE='23514';
    END IF;
    IF TG_OP='DELETE' THEN RETURN OLD; END IF;
    IF EXISTS (SELECT 1 FROM nd_migration_cutover WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id
        AND frozen_version_profile_digest IS NOT NULL) THEN
        PERFORM 1 FROM nd_migration_control WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id
            AND phase='FROZEN' FOR UPDATE NOWAIT;
        IF TG_OP<>'INSERT' OR NOT FOUND OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
            OR NOT EXISTS (SELECT 1 FROM nd_frozen_version_target_pin WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id)
            OR EXISTS (SELECT 1 FROM nd_frozen_version_target_seal WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id) THEN
            RAISE EXCEPTION 'Frozen version target cannot accept batches' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_frozen_version_batch_guard BEFORE INSERT OR UPDATE OR DELETE ON nd_migration_batch
FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_batch_guard();

CREATE FUNCTION nd_frozen_version_batch_has_binding() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM nd_migration_cutover WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id
        AND frozen_version_profile_digest IS NOT NULL) AND 1<>(SELECT count(*) FROM nd_migration_batch_payload
            WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id AND batch_id=NEW.batch_id
              AND frozen_inventory_digest IS NOT NULL) THEN
        RAISE EXCEPTION 'Frozen version batch requires exactly one frozen binding' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER nd_frozen_version_batch_binding AFTER INSERT ON nd_migration_batch
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_batch_has_binding();

-- Preserve the V051/V054 checks for all old profiles; only V063 rows use the immutable version pin.
CREATE OR REPLACE FUNCTION nd_require_owned_payload_profile() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE reservation nd_migration_cutover%ROWTYPE;
BEGIN
    SELECT * INTO reservation FROM nd_migration_cutover
        WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF reservation.frozen_version_profile_digest IS NOT NULL THEN
        PERFORM 1 FROM nd_migration_control WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id
            AND phase='FROZEN' FOR UPDATE NOWAIT;
        IF TG_OP<>'INSERT' OR NOT FOUND OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
            OR NEW.tenant IS NULL OR NEW.owner_source_resource IS DISTINCT FROM reservation.source_resource
            OR EXISTS (SELECT 1 FROM nd_frozen_version_target_seal WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id)
            OR NOT EXISTS (SELECT 1 FROM nd_frozen_version_target_pin pin,
                LATERAL jsonb_array_elements(pin.document->'entries') e WHERE pin.resource_id=NEW.resource_id
                  AND pin.migration_id=NEW.migration_id AND pin.inventory_digest=NEW.frozen_inventory_digest
                  AND pin.document->'scope'->>'sourceTenant'=NEW.owner_source_tenant
                  AND pin.document->'scope'->>'targetTenant'=NEW.tenant
                  AND e=jsonb_build_object('objectKey',NEW.source_object_key::text,'owner',NEW.source_owner,
                    'digest',NEW.digest,'store',NEW.frozen_source_store,'providerVersion',NEW.frozen_source_version,
                    'profile',NEW.source_profile,'retainUntilEpochMillis',NEW.source_retain_until_ms)) THEN
            RAISE EXCEPTION 'Binding is outside the pinned source version inventory' USING ERRCODE='23514';
        END IF;
    ELSIF NEW.frozen_inventory_digest IS NOT NULL THEN
        RAISE EXCEPTION 'Frozen binding requires a reserved target profile' USING ERRCODE='23514';
    END IF;
    IF TG_OP='UPDATE' THEN
        IF reservation.closed_external_profile_digest IS NOT NULL THEN
            RAISE EXCEPTION 'Grouped closed external plans require immutable external owned payload bindings' USING ERRCODE='55000';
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
        OR (reservation.activation_group IS NULL AND reservation.closed_external_profile_digest IS NULL
            AND reservation.frozen_version_profile_digest IS NULL)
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

CREATE FUNCTION nd_frozen_version_target_checkpoint() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE profile text; s nd_frozen_version_target_seal%ROWTYPE;
BEGIN
    SELECT frozen_version_profile_digest INTO profile FROM nd_migration_cutover
        WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id;
    IF profile IS NULL THEN RETURN NEW; END IF;
    SELECT * INTO s FROM nd_frozen_version_target_seal WHERE resource_id=OLD.resource_id AND migration_id=OLD.migration_id;
    IF (s.resource_id IS NULL AND (NEW.verified_version IS NOT NULL OR NEW.phase<>'FROZEN')) OR
        (s.resource_id IS NOT NULL AND (NEW.manifest_version,NEW.cursor_pos,NEW.verified_version,NEW.verified_digest)
            IS DISTINCT FROM (s.manifest_version,s.cursor_pos,s.manifest_version,s.manifest_digest)) OR
        (NEW.phase='ACTIVATED' AND NOT EXISTS (SELECT 1 FROM nd_migration_activation a
            WHERE a.resource_id=OLD.resource_id AND a.migration_id=OLD.migration_id AND a.frozen_version_profile_digest=profile
              AND a.manifest_version=s.manifest_version AND a.manifest_digest=s.manifest_digest)) THEN
        RAISE EXCEPTION 'Frozen version activation or checkpoint lacks matching sealed evidence' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_frozen_version_target_checkpoint BEFORE UPDATE ON nd_migration_control
FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_target_checkpoint();

CREATE FUNCTION nd_frozen_version_activation_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE profile text;
BEGIN
    SELECT frozen_version_profile_digest INTO profile FROM nd_migration_cutover
        WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF profile IS DISTINCT FROM NEW.frozen_version_profile_digest OR (profile IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM nd_frozen_version_target_seal s JOIN nd_migration_control c USING (resource_id,migration_id)
        WHERE s.resource_id=NEW.resource_id AND s.migration_id=NEW.migration_id AND c.phase='FROZEN'
          AND s.manifest_version=NEW.manifest_version AND s.manifest_digest=NEW.manifest_digest
          AND c.verified_version=s.manifest_version AND c.verified_digest=s.manifest_digest)) THEN
        RAISE EXCEPTION 'Frozen version activation differs from sealed target' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_frozen_version_activation_guard BEFORE INSERT ON nd_migration_activation
FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_activation_guard();

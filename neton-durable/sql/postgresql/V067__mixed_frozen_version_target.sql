-- Reserve the mixed profile explicitly. V064's cutover immutability guard
-- does not permit changing this field when pinning the group or on replay.
ALTER TABLE nd_migration_cutover ADD COLUMN frozen_version_mixed_managed_store text,
    ADD CONSTRAINT nd_frozen_version_mixed_target_profile CHECK (
        frozen_version_mixed_managed_store IS NULL OR (
            frozen_version_profile_digest IS NOT NULL
            AND length(frozen_version_mixed_managed_store) BETWEEN 1 AND 1024
            AND length(btrim(frozen_version_mixed_managed_store))>0));

CREATE FUNCTION nd_frozen_version_mixed_target_reservation() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE c nd_migration_control%ROWTYPE;
BEGIN
    IF NEW.frozen_version_mixed_managed_store IS NULL THEN RETURN NEW; END IF;
    SELECT * INTO c FROM nd_migration_control WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id
        FOR UPDATE NOWAIT;
    IF NOT FOUND OR c.phase<>'FROZEN' OR c.cursor_pos<>0 OR c.manifest_version<>0 OR c.verified_version IS NOT NULL
        OR to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL
        OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
        OR to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NOT NULL
        OR EXISTS (SELECT FROM nd_migration_batch WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id) THEN
        RAISE EXCEPTION 'Reserve the mixed frozen target before copying' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_frozen_version_mixed_target_reservation BEFORE INSERT ON nd_migration_cutover
    FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_mixed_target_reservation();

ALTER TABLE nd_frozen_version_target_pin DROP CONSTRAINT nd_frozen_version_target_pin_check,
    ADD CONSTRAINT nd_frozen_version_target_pin_digest CHECK ((
        inventory_digest=CASE WHEN document ? 'inventoryProfile' THEN nd_mixed_frozen_version_digest(document)
            ELSE nd_frozen_version_digest(document) END) IS TRUE);

CREATE FUNCTION nd_frozen_version_target_entry_matches_profile(entry jsonb, managed_store text, direct_store text)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT (
        jsonb_typeof(entry)='object'
        AND entry->>'objectKey' ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND entry->>'digest' ~ '^[0-9a-f]{64}$'
        AND length(entry->>'owner') BETWEEN 1 AND 256
        AND jsonb_typeof(entry->'retainUntilEpochMillis')='number'
        AND (entry->'retainUntilEpochMillis') BETWEEN to_jsonb(1::bigint) AND to_jsonb(253402300799999::bigint)
        AND jsonb_typeof(entry->'store')='string' AND length(entry->>'store') BETWEEN 1 AND 1024
        AND (
            (managed_store IS NOT NULL AND entry->>'kind'='MANAGED_IMMUTABLE_KEY'
                AND entry->>'profile'='MANAGED_IMMUTABLE' AND entry->>'store'=managed_store
                AND entry->'providerVersion'='null'::jsonb)
            OR (((managed_store IS NULL AND NOT (entry ? 'kind'))
                    OR (managed_store IS NOT NULL AND entry->>'kind'='PINNED_PROVIDER_VERSION'))
                AND jsonb_typeof(entry->'providerVersion')='string'
                AND length(entry->>'providerVersion') BETWEEN 1 AND 1024
                AND (entry->>'providerVersion') COLLATE "C" ~ '^[!-~]+$'
                AND lower(entry->>'providerVersion')<>'null' AND strpos(entry->>'providerVersion',',')=0
                AND ((entry->>'profile'='OWNER_DIRECT' AND entry->>'store'=direct_store)
                    OR (entry->>'profile'='BROKER_MULTIPART'
                        AND (managed_store IS NOT NULL OR length(entry->>'store')<=128))))
        )
    ) IS TRUE
$$;

-- Match FrozenVersionTarget's mixed-only canonical profile. Lengths count
-- UTF-8 bytes, not characters; epochs use PostgreSQL bigint's decimal text.
CREATE FUNCTION nd_mixed_frozen_version_target_profile_digest(
    p_migration text, p_plan_digest text, p_source_resource text, p_source_epoch bigint,
    p_target_resource text, p_target_incarnation text, p_target_epoch bigint, p_snapshot_digest text,
    p_source_tenant text, p_target_tenant text, p_direct_store text, p_managed_store text
) RETURNS text LANGUAGE sql STABLE AS $$
    SELECT CASE WHEN count(field_value)=12 THEN encode(sha256(convert_to(
        'neton-frozen-version-target-mixed-v1:' || string_agg(
            octet_length(convert_to(field_value,'UTF8'))::text || ':' || field_value,'' ORDER BY position),
        'UTF8')),'hex') END
    FROM (VALUES
        (1,p_migration),(2,p_plan_digest),(3,p_source_resource),(4,p_source_epoch::text),
        (5,p_target_resource),(6,p_target_incarnation),(7,p_target_epoch::text),(8,p_snapshot_digest),
        (9,p_source_tenant),(10,p_target_tenant),(11,coalesce(p_direct_store,'')),(12,p_managed_store)
    ) AS fields(position,field_value)
$$;

CREATE FUNCTION nd_frozen_version_target_pin_profile_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE p nd_migration_cutover%ROWTYPE; digest text; expected_plan jsonb; entries jsonb; scope_doc jsonb;
BEGIN
    SELECT * INTO p FROM nd_migration_cutover WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF NOT FOUND OR p.frozen_version_profile_digest IS NULL THEN
        RAISE EXCEPTION 'Frozen proof requires its target reservation' USING ERRCODE='23514';
    END IF;
    SELECT plan_digest INTO digest FROM nd_migration_control
        WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    expected_plan := jsonb_build_object('migration',p.migration_id,'planDigest',digest,
        'sourceResource',p.source_resource,'sourceEpoch',p.source_epoch,
        'targetResource',p.target_resource,'targetIncarnation',p.target_incarnation::text,
        'targetEpoch',p.target_epoch,'sourceSnapshotDigest',p.source_snapshot_digest,'outboxManaged',false);
    scope_doc := NEW.document->'scope';
    IF (scope_doc->'plan') IS DISTINCT FROM expected_plan
        OR (length(scope_doc->>'sourceTenant') BETWEEN 1 AND 128) IS NOT TRUE
        OR (length(scope_doc->>'targetTenant') BETWEEN 1 AND 128) IS NOT TRUE
        OR (p.frozen_version_mixed_managed_store IS NULL AND
            (NEW.document ? 'inventoryProfile' OR scope_doc ? 'managedStore'))
        OR (p.frozen_version_mixed_managed_store IS NOT NULL AND (
            NEW.document->>'inventoryProfile' IS DISTINCT FROM 'MIXED_IMMUTABLE'
            OR scope_doc->>'managedStore' IS DISTINCT FROM p.frozen_version_mixed_managed_store
            OR jsonb_typeof(scope_doc->'managedStore') IS DISTINCT FROM 'string'
            OR jsonb_typeof(scope_doc->'sourceTenant') IS DISTINCT FROM 'string'
            OR jsonb_typeof(scope_doc->'targetTenant') IS DISTINCT FROM 'string'
            OR (jsonb_typeof(scope_doc->'directStore')='null' OR (
                jsonb_typeof(scope_doc->'directStore')='string'
                AND length(scope_doc->>'directStore') BETWEEN 1 AND 1024
                AND length(btrim(scope_doc->>'directStore'))>0)) IS NOT TRUE
            OR p.frozen_version_profile_digest IS DISTINCT FROM nd_mixed_frozen_version_target_profile_digest(
                p.migration_id,digest,p.source_resource,p.source_epoch,p.target_resource,p.target_incarnation::text,
                p.target_epoch,p.source_snapshot_digest,scope_doc->>'sourceTenant',scope_doc->>'targetTenant',
                scope_doc->>'directStore',p.frozen_version_mixed_managed_store))) THEN
        RAISE EXCEPTION 'Frozen proof scope or profile differs from its target reservation' USING ERRCODE='23514';
    END IF;
    entries := NEW.document->'entries';
    IF jsonb_typeof(entries) IS DISTINCT FROM 'array' THEN
        RAISE EXCEPTION 'Frozen proof requires an inventory array' USING ERRCODE='23514';
    END IF;
    IF jsonb_array_length(entries) NOT BETWEEN 1 AND 100 OR EXISTS (
        SELECT FROM jsonb_array_elements(entries) e WHERE NOT nd_frozen_version_target_entry_matches_profile(
            e.value,p.frozen_version_mixed_managed_store,scope_doc->>'directStore')
    ) OR (SELECT count(DISTINCT e.value->>'objectKey') FROM jsonb_array_elements(entries) e)<>jsonb_array_length(entries) THEN
        RAISE EXCEPTION 'Frozen proof contains an invalid or duplicate entry' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_frozen_version_target_pin_profile_guard BEFORE INSERT ON nd_frozen_version_target_pin
    FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_target_pin_profile_guard();

ALTER TABLE nd_migration_batch_payload DROP CONSTRAINT nd_payload_batch_closed_external_source,
    DROP CONSTRAINT nd_frozen_version_binding_shape,
    ADD CONSTRAINT nd_payload_batch_closed_external_source CHECK (
        (source_object_key IS NULL AND source_owner IS NULL AND source_profile IS NULL
            AND source_retain_until_ms IS NULL AND source_multipart_store IS NULL)
        OR (source_object_key IS NOT NULL AND source_object_key<>object_key AND target_owner IS NOT NULL
            AND (length(source_owner) BETWEEN 1 AND 256) IS TRUE
            AND (source_retain_until_ms BETWEEN 1 AND 253402300799999) IS TRUE
            AND ((source_profile='OWNER_DIRECT' AND source_multipart_store IS NULL)
                OR (source_profile='BROKER_MULTIPART' AND length(source_multipart_store) BETWEEN 1 AND
                    CASE WHEN frozen_inventory_digest IS NULL THEN 128 ELSE 1024 END)
                OR (source_profile='MANAGED_IMMUTABLE' AND frozen_inventory_digest IS NOT NULL
                    AND source_multipart_store IS NULL)) IS TRUE)),
    ADD CONSTRAINT nd_frozen_version_binding_shape CHECK (
        (frozen_inventory_digest IS NULL AND frozen_source_version IS NULL AND frozen_source_store IS NULL)
        OR ((frozen_inventory_digest ~ '^[0-9a-f]{64}$') IS TRUE AND source_object_key IS NOT NULL
            AND (length(frozen_source_store) BETWEEN 1 AND 1024) IS TRUE
            AND ((source_profile='MANAGED_IMMUTABLE' AND frozen_source_version IS NULL)
                OR (source_profile IN ('OWNER_DIRECT','BROKER_MULTIPART')
                    AND length(frozen_source_version) BETWEEN 1 AND 1024
                    AND frozen_source_version COLLATE "C" ~ '^[!-~]+$'
                    AND lower(frozen_source_version)<>'null' AND strpos(frozen_source_version,',')=0)) IS TRUE));

CREATE OR REPLACE FUNCTION nd_require_owned_payload_profile() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE reservation nd_migration_cutover%ROWTYPE; exact_entry jsonb;
BEGIN
    SELECT * INTO reservation FROM nd_migration_cutover
        WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF reservation.frozen_version_profile_digest IS NOT NULL THEN
        PERFORM 1 FROM nd_migration_control WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id
            AND phase='FROZEN' FOR UPDATE NOWAIT;
        IF TG_OP<>'INSERT' OR NOT FOUND OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
            OR NEW.tenant IS NULL OR NEW.owner_source_resource IS DISTINCT FROM reservation.source_resource
            OR EXISTS (SELECT FROM nd_frozen_version_target_seal
                WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id) THEN
            RAISE EXCEPTION 'Frozen payload binding requires an open frozen target' USING ERRCODE='23514';
        END IF;
        IF (NEW.source_profile='MANAGED_IMMUTABLE' AND (
                reservation.frozen_version_mixed_managed_store IS NULL OR NEW.frozen_source_version IS NOT NULL
                OR NEW.frozen_source_store IS DISTINCT FROM reservation.frozen_version_mixed_managed_store))
           OR (NEW.source_profile='BROKER_MULTIPART' AND (
                NEW.source_multipart_store IS DISTINCT FROM NEW.frozen_source_store
                OR (reservation.frozen_version_mixed_managed_store IS NULL AND length(NEW.source_multipart_store)>128))) THEN
            RAISE EXCEPTION 'Binding store or version differs from its frozen source profile' USING ERRCODE='23514';
        END IF;
        exact_entry := jsonb_build_object('objectKey',NEW.source_object_key::text,'owner',NEW.source_owner,
            'digest',NEW.digest,'store',NEW.frozen_source_store,'providerVersion',NEW.frozen_source_version,
            'profile',NEW.source_profile,'retainUntilEpochMillis',NEW.source_retain_until_ms);
        IF reservation.frozen_version_mixed_managed_store IS NOT NULL THEN
            exact_entry := exact_entry || jsonb_build_object('kind',CASE WHEN NEW.source_profile='MANAGED_IMMUTABLE'
                THEN 'MANAGED_IMMUTABLE_KEY' ELSE 'PINNED_PROVIDER_VERSION' END);
        END IF;
        IF NOT EXISTS (SELECT FROM nd_frozen_version_target_pin pin,
            LATERAL jsonb_array_elements(pin.document->'entries') e
            WHERE pin.resource_id=NEW.resource_id AND pin.migration_id=NEW.migration_id
              AND pin.inventory_digest=NEW.frozen_inventory_digest
              AND pin.document->'scope'->>'sourceTenant'=NEW.owner_source_tenant
              AND pin.document->'scope'->>'targetTenant'=NEW.tenant AND e.value=exact_entry) THEN
            RAISE EXCEPTION 'Binding is outside the pinned source inventory' USING ERRCODE='23514';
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
    IF EXISTS (SELECT FROM nd_migration_batch_payload p
        WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id
          AND ((p.target_owner IS NULL) <> (NEW.target_owner IS NULL)
               OR (NEW.target_owner IS NOT NULL AND (p.tenant<>NEW.tenant
                   OR p.owner_source_tenant<>NEW.owner_source_tenant)))
    ) THEN
        RAISE EXCEPTION 'Cannot mix owned and generic payloads or tenants' USING ERRCODE='55000';
    END IF;
    RETURN NEW;
END $$;

-- Every mixed binding was compared to the exact pin at insert; V053 makes
-- those bindings immutable and their source keys unique. Require full
-- coverage at the seal while V063 holds the control-row lock.
CREATE FUNCTION nd_frozen_version_mixed_target_coverage() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE expected integer;
BEGIN
    IF NOT EXISTS (SELECT FROM nd_migration_cutover WHERE resource_id=NEW.resource_id
        AND migration_id=NEW.migration_id AND frozen_version_mixed_managed_store IS NOT NULL) THEN RETURN NEW; END IF;
    SELECT jsonb_array_length(document->'entries') INTO expected FROM nd_frozen_version_target_pin
    WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF expected IS NULL OR NEW.manifest_version<>expected OR expected<>(SELECT count(*) FROM nd_migration_batch_payload
        WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id AND frozen_inventory_digest IS NOT NULL) THEN
        RAISE EXCEPTION 'Mixed frozen target seal requires the full pinned inventory' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_frozen_version_target_seal_mixed_coverage BEFORE INSERT ON nd_frozen_version_target_seal
    FOR EACH ROW EXECUTE FUNCTION nd_frozen_version_mixed_target_coverage();

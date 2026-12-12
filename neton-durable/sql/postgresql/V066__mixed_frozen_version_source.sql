-- A non-null managed store is the immutable opt-in for the mixed profile.
-- Existing V062 sources remain exact-version-only and keep their digest domain.
ALTER TABLE nd_frozen_version_source ADD COLUMN mixed_managed_store text
    CHECK (length(mixed_managed_store) BETWEEN 1 AND 1024 AND length(btrim(mixed_managed_store))>0);

-- V067 also uses the digest on target-only databases. Enforce source
-- prerequisites at the entry points, not when loading this migration.
CREATE FUNCTION nd_require_mixed_frozen_version_source_schema() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT count(*) FROM pg_attribute WHERE attrelid=to_regclass('public.nd_payload')
        AND attname IN ('migration_bound_owner','migration_owner_pending') AND NOT attisdropped)<>2 THEN
        RAISE EXCEPTION 'Mixed frozen-version source requires V051 payload owner handoff'
            USING ERRCODE='55000';
    END IF;
    IF to_regclass('public.nd_payload_version_delete') IS NULL THEN
        RAISE EXCEPTION 'Mixed frozen-version source requires V061 exact DELETE recovery'
            USING ERRCODE='55000';
    END IF;
END $$;

CREATE FUNCTION nd_pin_mixed_frozen_version_source(
    p_resource text, p_migration text, p_plan text, p_controller text,
    p_source_tenant text, p_target_tenant text, p_direct_store text, p_managed_store text
) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
DECLARE selected public.nd_migration_cutover%ROWTYPE;
BEGIN
    PERFORM public.nd_require_mixed_frozen_version_source_schema();
    selected := public.nd_frozen_version_controller(p_resource,p_migration,p_plan,p_controller);
    IF selected.resource_id IS NULL OR (length(p_managed_store) BETWEEN 1 AND 1024 AND length(btrim(p_managed_store))>0)
          IS NOT TRUE OR EXISTS (SELECT FROM public.nd_migration_retirement WHERE resource_id=p_resource) THEN
        RETURN false;
    END IF;
    INSERT INTO public.nd_frozen_version_source(resource_id,migration_id,source_tenant,target_tenant,direct_store,mixed_managed_store)
    VALUES (p_resource,p_migration,p_source_tenant,p_target_tenant,p_direct_store,p_managed_store)
    ON CONFLICT DO NOTHING;
    RETURN EXISTS (SELECT FROM public.nd_frozen_version_source WHERE resource_id=p_resource AND migration_id=p_migration
        AND source_tenant=p_source_tenant AND target_tenant=p_target_tenant
        AND direct_store IS NOT DISTINCT FROM p_direct_store AND mixed_managed_store=p_managed_store);
END $$;

CREATE FUNCTION nd_mixed_frozen_version_scope(
    p_plan text, p_cutover nd_migration_cutover, p_pin nd_frozen_version_source
) RETURNS jsonb LANGUAGE sql STABLE STRICT AS $$
    SELECT jsonb_build_object(
        'plan',jsonb_build_object('migration',(p_cutover).migration_id,'planDigest',p_plan,
            'sourceResource',(p_cutover).source_resource,'sourceEpoch',(p_cutover).source_epoch,
            'targetResource',(p_cutover).target_resource,'targetIncarnation',(p_cutover).target_incarnation::text,
            'targetEpoch',(p_cutover).target_epoch,'sourceSnapshotDigest',(p_cutover).source_snapshot_digest,
            'outboxManaged',false),
        'sourceTenant',(p_pin).source_tenant,'targetTenant',(p_pin).target_tenant,
        'directStore',(p_pin).direct_store,'managedStore',(p_pin).mixed_managed_store)
$$;

CREATE FUNCTION nd_mixed_frozen_version_candidate(
    p_resource text, p_migration text, p_plan text, p_controller text
) RETURNS jsonb LANGUAGE plpgsql AS $$
DECLARE
    selected public.nd_migration_cutover%ROWTYPE;
    pin public.nd_frozen_version_source%ROWTYPE;
    entries jsonb;
    eligible boolean;
    cutoff timestamptz;
BEGIN
    PERFORM public.nd_require_mixed_frozen_version_source_schema();
    selected := public.nd_frozen_version_controller(p_resource,p_migration,p_plan,p_controller);
    IF selected.resource_id IS NULL THEN RETURN NULL; END IF;
    SELECT * INTO pin FROM public.nd_frozen_version_source
    WHERE resource_id=p_resource AND migration_id=p_migration AND mixed_managed_store IS NOT NULL;
    IF NOT FOUND OR NOT pg_try_advisory_xact_lock(hashtextextended('neton-payload-io-drain:'||pin.source_tenant,0)) THEN
        RETURN NULL;
    END IF;
    SELECT deadline INTO cutoff FROM public.nd_payload_io_drain
    WHERE tenant=pin.source_tenant AND drain_id=p_migration AND profile='CLOSED_EXTERNAL';
    IF NOT FOUND OR cutoff<=clock_timestamp() OR NOT public.nd_payload_closed_external_eligible(pin.source_tenant)
       OR EXISTS (SELECT FROM public.nd_payload_reader WHERE tenant=pin.source_tenant AND NOT available)
       OR EXISTS (SELECT FROM public.nd_payload WHERE tenant=pin.source_tenant AND
          (upload_phase IN ('LEGACY','IN_FLIGHT') OR (NOT cleanup_final AND state='RETIRING')))
       OR EXISTS (SELECT FROM public.nd_payload_version_delete WHERE tenant=pin.source_tenant AND settled_at IS NULL) THEN
        RETURN NULL;
    END IF;

    -- Inspect the whole non-final inventory, including rows that cannot be
    -- copied. Bound both rows and the owner lookup: two refs already conflict.
    WITH bounded AS MATERIALIZED (
        SELECT * FROM public.nd_payload WHERE tenant=pin.source_tenant AND NOT cleanup_final
        ORDER BY object_key LIMIT 101
    ), classified AS (
        SELECT o.*,r.owner,r.n,
            CASE WHEN isfinite(o.retain_until) THEN ceil(extract(epoch FROM o.retain_until)*1000)::bigint END AS retain_ms,
            CASE
                WHEN o.upload_phase='SETTLED' AND o.provider_version IS NULL AND o.direct_owner IS NULL
                     AND o.multipart_owner IS NULL AND o.multipart_store IS NULL AND o.multipart_id IS NULL
                     AND o.multipart_step IS NULL AND o.multipart_nonce IS NULL
                     AND o.multipart_completed_version IS NULL
                    THEN 'MANAGED_IMMUTABLE'
                WHEN o.upload_phase='EXTERNAL_CLOSED' AND o.direct_owner=r.owner AND o.multipart_owner IS NULL
                     AND o.multipart_store IS NULL AND pin.direct_store IS NOT NULL
                    THEN 'OWNER_DIRECT'
                WHEN o.upload_phase='EXTERNAL_CLOSED' AND o.direct_owner IS NULL AND o.multipart_owner=r.owner
                     AND o.multipart_store IS NOT NULL AND o.multipart_nonce IS NOT NULL AND o.multipart_step='VERIFIED'
                     AND o.multipart_completed_version=o.provider_version
                    THEN 'BROKER_MULTIPART'
            END AS source_profile
        FROM bounded o CROSS JOIN LATERAL (
            SELECT min(owner) AS owner,count(*) AS n FROM (
                SELECT owner FROM public.nd_payload_ref WHERE (tenant,object_key)=(o.tenant,o.object_key) LIMIT 2
            ) AS owners
        ) r
    )
    SELECT jsonb_agg(jsonb_build_object(
        'objectKey',object_key::text,'owner',owner,'digest',digest,
        'kind',CASE WHEN source_profile='MANAGED_IMMUTABLE' THEN 'MANAGED_IMMUTABLE_KEY' ELSE 'PINNED_PROVIDER_VERSION' END,
        'profile',source_profile,'providerVersion',provider_version,
        'store',CASE source_profile WHEN 'MANAGED_IMMUTABLE' THEN pin.mixed_managed_store
                                    WHEN 'OWNER_DIRECT' THEN pin.direct_store ELSE multipart_store END,
        'retainUntilEpochMillis',retain_ms
    ) ORDER BY object_key),
    bool_and((
        state='LIVE' AND source_profile IS NOT NULL AND NOT migration_owner_pending AND integrity_problem IS NULL
        AND digest ~ '^[0-9a-f]{64}$' AND retain_ms BETWEEN 1 AND 253402300799999
        AND n=1 AND length(owner) BETWEEN 1 AND 256 AND length(btrim(owner))>0 AND owner NOT LIKE 'neton-migration:%'
        AND (migration_bound_owner IS NULL OR migration_bound_owner=owner)
        AND (source_profile='MANAGED_IMMUTABLE' OR (
            length(provider_version) BETWEEN 1 AND 1024 AND provider_version COLLATE "C" ~ '^[!-~]+$'
            AND lower(provider_version)<>'null' AND position(',' IN provider_version)=0
            AND (source_profile<>'BROKER_MULTIPART' OR length(multipart_store) BETWEEN 1 AND 1024)))
    ) IS TRUE)
    INTO entries,eligible
    FROM classified;
    IF eligible IS DISTINCT FROM true OR jsonb_array_length(entries) NOT BETWEEN 1 AND 100
       OR cutoff<=clock_timestamp() THEN RETURN NULL; END IF;

    RETURN jsonb_build_object(
        'inventoryProfile','MIXED_IMMUTABLE',
        'scope',public.nd_mixed_frozen_version_scope(p_plan,selected,pin),
        'entries',entries);
END $$;

CREATE FUNCTION nd_mixed_frozen_version_digest(document jsonb) RETURNS text LANGUAGE sql STABLE STRICT AS $$
    SELECT CASE WHEN document->>'inventoryProfile'='MIXED_IMMUTABLE' THEN
        encode(sha256(convert_to('neton-mixed-frozen-version-inventory-v1:'||document::text,'UTF8')),'hex')
    END
$$;

-- Legacy V062 publication must not write evidence for a mixed source even
-- when all objects happen to be exact-version entries. The reverse also fails.
CREATE FUNCTION nd_guard_frozen_version_inventory_kind() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
DECLARE pin public.nd_frozen_version_source%ROWTYPE; expected_scope jsonb;
BEGIN
    SELECT * INTO pin FROM public.nd_frozen_version_source
    WHERE resource_id=NEW.resource_id AND migration_id=NEW.migration_id;
    IF NOT FOUND OR (NEW.source_tenant,NEW.target_tenant,NEW.direct_store)
           IS DISTINCT FROM (pin.source_tenant,pin.target_tenant,pin.direct_store) THEN
        RAISE EXCEPTION 'Frozen inventory scope differs from its source pin' USING ERRCODE='23514';
    END IF;
    IF pin.mixed_managed_store IS NULL THEN
        IF NEW.document ? 'inventoryProfile' THEN
            RAISE EXCEPTION 'Legacy frozen source cannot publish mixed evidence' USING ERRCODE='23514';
        END IF;
    ELSE
        SELECT public.nd_mixed_frozen_version_scope(c.plan_digest,p,pin) INTO expected_scope
        FROM public.nd_migration_cutover p JOIN public.nd_migration_control c USING (resource_id,migration_id)
        WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id AND c.phase='FROZEN'
          AND p.resource_id=p.source_resource AND NOT p.outbox_managed;
        IF NOT FOUND OR NEW.document->>'inventoryProfile' IS DISTINCT FROM 'MIXED_IMMUTABLE'
           OR NEW.document->'scope' IS DISTINCT FROM expected_scope
           OR NEW.inventory_digest IS DISTINCT FROM public.nd_mixed_frozen_version_digest(NEW.document) THEN
            RAISE EXCEPTION 'Mixed frozen source requires its pinned scope, profile and digest' USING ERRCODE='23514';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_guard_frozen_version_inventory_kind BEFORE INSERT ON nd_frozen_version_inventory
    FOR EACH ROW EXECUTE FUNCTION nd_guard_frozen_version_inventory_kind();

-- The caller verifies durable external write/delete isolation for this exact
-- candidate outside SQL. Do not grant direct INSERT on the evidence table.
CREATE FUNCTION nd_publish_mixed_frozen_version_inventory(
    p_resource text, p_migration text, p_plan text, p_controller text, p_expected_digest text, p_isolation_evidence text
) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
DECLARE candidate jsonb; recorded boolean;
BEGIN
    candidate := public.nd_mixed_frozen_version_candidate(p_resource,p_migration,p_plan,p_controller);
    IF candidate IS NULL OR public.nd_mixed_frozen_version_digest(candidate) IS DISTINCT FROM p_expected_digest THEN
        RETURN false;
    END IF;
    WITH observed AS MATERIALIZED (SELECT clock_timestamp() AS ts)
    INSERT INTO public.nd_frozen_version_inventory(resource_id,migration_id,source_tenant,target_tenant,direct_store,
        document,inventory_digest,isolation_evidence_id,published_at)
    SELECT p_resource,p_migration,s.source_tenant,s.target_tenant,s.direct_store,candidate,p_expected_digest,
        p_isolation_evidence,observed.ts
    FROM public.nd_frozen_version_source s JOIN public.nd_migration_control c USING (resource_id,migration_id)
    JOIN public.nd_payload_io_drain d ON d.tenant=s.source_tenant AND d.drain_id=s.migration_id AND d.profile='CLOSED_EXTERNAL'
    CROSS JOIN observed
    WHERE s.resource_id=p_resource AND s.migration_id=p_migration AND c.controller_token=p_controller
      AND c.phase='FROZEN' AND c.controller_until>observed.ts AND d.deadline>observed.ts
    ON CONFLICT DO NOTHING RETURNING true INTO recorded;
    RETURN coalesce(recorded,false);
END $$;

-- Same permanent source receipt and typed retirement evidence as V062;
-- only the recognized source inventory profile/digest is different.
CREATE FUNCTION nd_retire_mixed_frozen_version_source(
    p_resource text, p_migration text, p_plan text, p_controller text, p_inventory text, p_version bigint, p_manifest text
) RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
DECLARE selected public.nd_migration_cutover%ROWTYPE; receipt uuid;
BEGIN
    PERFORM public.nd_require_mixed_frozen_version_source_schema();
    selected := public.nd_frozen_version_controller(p_resource,p_migration,p_plan,p_controller);
    IF selected.resource_id IS NULL OR NOT EXISTS (
        SELECT FROM public.nd_frozen_version_inventory i JOIN public.nd_frozen_version_source s USING (resource_id,migration_id)
        JOIN public.nd_migration_control c USING (resource_id,migration_id)
        WHERE i.resource_id=p_resource AND i.migration_id=p_migration AND s.mixed_managed_store IS NOT NULL
          AND i.inventory_digest=p_inventory AND i.inventory_digest=public.nd_mixed_frozen_version_digest(i.document)
          AND c.verified_version=c.manifest_version AND c.verified_digest=selected.source_snapshot_digest
    ) THEN RETURN NULL; END IF;
    receipt := gen_random_uuid();
    BEGIN
        INSERT INTO public.nd_frozen_version_retirement(resource_id,migration_id,receipt_id,inventory_digest,manifest_version,manifest_digest)
        VALUES (p_resource,p_migration,receipt,p_inventory,p_version,p_manifest);
        INSERT INTO public.nd_migration_retirement(resource_id,migration_id,receipt_id)
        VALUES (p_resource,p_migration,receipt);
        UPDATE public.nd_migration_control SET phase='RETIRED'
        WHERE resource_id=p_resource AND migration_id=p_migration AND controller_token=p_controller
          AND controller_until>clock_timestamp() AND phase='FROZEN';
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Mixed frozen version retirement lost controller authority' USING ERRCODE='P0066';
        END IF;
    EXCEPTION WHEN SQLSTATE 'P0066' THEN
        RETURN NULL;
    END;
    RETURN receipt;
END $$;

REVOKE ALL ON FUNCTION nd_pin_mixed_frozen_version_source(text,text,text,text,text,text,text,text) FROM PUBLIC;
REVOKE ALL ON FUNCTION nd_mixed_frozen_version_candidate(text,text,text,text) FROM PUBLIC;
REVOKE ALL ON FUNCTION nd_publish_mixed_frozen_version_inventory(text,text,text,text,text,text) FROM PUBLIC;
REVOKE ALL ON FUNCTION nd_retire_mixed_frozen_version_source(text,text,text,text,text,bigint,text) FROM PUBLIC;

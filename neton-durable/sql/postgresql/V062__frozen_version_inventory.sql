-- Source-only proof for a dedicated, one-way CLOSED_EXTERNAL drain. The
-- maintenance role writes this fact; ordinary catalog writers must not.
CREATE TABLE nd_frozen_version_source (
    resource_id text PRIMARY KEY,
    migration_id text NOT NULL,
    source_tenant text NOT NULL UNIQUE CHECK (length(source_tenant) BETWEEN 1 AND 128),
    target_tenant text NOT NULL CHECK (length(target_tenant) BETWEEN 1 AND 128),
    direct_store text CHECK (length(direct_store) BETWEEN 1 AND 1024),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_cutover(resource_id,migration_id)
);

CREATE TABLE nd_frozen_version_inventory (
    resource_id text PRIMARY KEY REFERENCES nd_frozen_version_source(resource_id),
    migration_id text NOT NULL,
    source_tenant text NOT NULL UNIQUE REFERENCES nd_payload_io_drain(tenant),
    target_tenant text NOT NULL CHECK (length(target_tenant) BETWEEN 1 AND 128),
    direct_store text CHECK (length(direct_store) BETWEEN 1 AND 1024),
    document jsonb NOT NULL,
    inventory_digest text NOT NULL CHECK (inventory_digest ~ '^[0-9a-f]{64}$'),
    isolation_evidence_id text NOT NULL CHECK (length(isolation_evidence_id) BETWEEN 1 AND 128
        AND isolation_evidence_id COLLATE "C" ~ '^[!-~]+$'),
    published_at timestamptz NOT NULL,
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_cutover(resource_id,migration_id)
);

CREATE FUNCTION nd_frozen_version_controller(p_resource text, p_migration text, p_plan text, p_controller text)
RETURNS nd_migration_cutover LANGUAGE plpgsql AS $$
DECLARE
    selected public.nd_migration_cutover%ROWTYPE;
    current_token text;
    current_deadline timestamptz;
    current_phase text;
BEGIN
    IF current_setting('transaction_isolation')<>'read committed'
       OR to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL
       OR to_regclass('public.nd_payload_restore_quarantine') IS NOT NULL
       OR to_regprocedure('public.nd_reject_restored_outbox_writer_change()') IS NOT NULL
       OR NOT pg_try_advisory_xact_lock(hashtextextended('neton-durable:'||p_resource,0)) THEN
        RETURN NULL;
    END IF;
    SELECT c.controller_token,c.controller_until,c.phase INTO current_token,current_deadline,current_phase
    FROM public.nd_migration_control c
    WHERE c.resource_id=p_resource AND c.migration_id=p_migration AND c.plan_digest=p_plan
    FOR UPDATE OF c;
    IF NOT FOUND OR current_phase<>'FROZEN' OR current_token IS DISTINCT FROM p_controller
       OR current_deadline<=clock_timestamp() THEN RETURN NULL; END IF;
    SELECT * INTO selected FROM public.nd_migration_cutover p
    WHERE p.resource_id=p_resource AND p.migration_id=p_migration AND p.source_resource=p_resource
      AND NOT p.outbox_managed;
    IF NOT FOUND THEN RETURN NULL; END IF;
    RETURN selected;
END $$;

-- Pin before serving migration control requests for this opt-in source.
-- No existing generic retirement may be adopted as a frozen-version retirement.
CREATE FUNCTION nd_pin_frozen_version_source(p_resource text, p_migration text, p_plan text, p_controller text,
    p_source_tenant text, p_target_tenant text, p_direct_store text)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
DECLARE selected public.nd_migration_cutover%ROWTYPE;
BEGIN
    selected := public.nd_frozen_version_controller(p_resource,p_migration,p_plan,p_controller);
    IF selected.resource_id IS NULL OR EXISTS (SELECT FROM public.nd_migration_retirement
        WHERE resource_id=p_resource) THEN RETURN false; END IF;
    INSERT INTO public.nd_frozen_version_source(resource_id,migration_id,source_tenant,target_tenant,direct_store)
    VALUES (p_resource,p_migration,p_source_tenant,p_target_tenant,p_direct_store) ON CONFLICT DO NOTHING;
    RETURN EXISTS (SELECT FROM public.nd_frozen_version_source WHERE resource_id=p_resource AND migration_id=p_migration
        AND source_tenant=p_source_tenant AND target_tenant=p_target_tenant AND direct_store IS NOT DISTINCT FROM p_direct_store);
END $$;

CREATE FUNCTION nd_frozen_version_candidate(p_resource text, p_migration text, p_plan text, p_controller text,
    p_source_tenant text, p_target_tenant text, p_direct_store text)
RETURNS jsonb LANGUAGE plpgsql AS $$
DECLARE
    selected public.nd_migration_cutover%ROWTYPE;
    entries jsonb;
    eligible boolean;
    cutoff timestamptz;
BEGIN
    selected := public.nd_frozen_version_controller(p_resource,p_migration,p_plan,p_controller);
    IF selected.resource_id IS NULL
       OR NOT EXISTS (SELECT FROM public.nd_frozen_version_source WHERE resource_id=p_resource AND migration_id=p_migration
           AND source_tenant=p_source_tenant AND target_tenant=p_target_tenant AND direct_store IS NOT DISTINCT FROM p_direct_store)
       OR NOT pg_try_advisory_xact_lock(hashtextextended('neton-payload-io-drain:'||p_source_tenant,0)) THEN
        RETURN NULL;
    END IF;
    SELECT deadline INTO cutoff FROM public.nd_payload_io_drain
    WHERE tenant=p_source_tenant AND drain_id=p_migration AND profile='CLOSED_EXTERNAL';
    IF NOT FOUND OR cutoff<=clock_timestamp()
       OR NOT public.nd_payload_closed_external_eligible(p_source_tenant)
       OR EXISTS (SELECT FROM public.nd_payload_reader WHERE tenant=p_source_tenant AND NOT available)
       OR EXISTS (SELECT FROM public.nd_payload WHERE tenant=p_source_tenant AND
          (upload_phase IN ('LEGACY','IN_FLIGHT') OR (NOT cleanup_final AND state='RETIRING'))) THEN
        RETURN NULL;
    END IF;

    -- No filtering out unknown versions: if any live entry is ineligible,
    -- the whole inventory is refused. Finalized tombstones are not copied.
    SELECT jsonb_agg(jsonb_build_object(
        'objectKey',object_key::text,'owner',coalesce(direct_owner,multipart_owner),'digest',digest,
        'store',CASE WHEN direct_owner IS NOT NULL THEN p_direct_store ELSE multipart_store END,
        'providerVersion',provider_version,
        'profile',CASE WHEN direct_owner IS NOT NULL THEN 'OWNER_DIRECT' ELSE 'BROKER_MULTIPART' END,
        'retainUntilEpochMillis',CASE WHEN isfinite(retain_until)
             THEN ceil(extract(epoch FROM retain_until)*1000)::bigint END
    ) ORDER BY object_key),
    bool_and((
        state='LIVE' AND upload_phase='EXTERNAL_CLOSED' AND integrity_problem IS NULL
        AND digest ~ '^[0-9a-f]{64}$' AND isfinite(retain_until)
        AND length(provider_version) BETWEEN 1 AND 1024 AND provider_version COLLATE "C" ~ '^[!-~]+$'
        AND lower(provider_version)<>'null' AND position(',' IN provider_version)=0
        AND ((direct_owner IS NOT NULL AND multipart_owner IS NULL AND multipart_store IS NULL AND p_direct_store IS NOT NULL)
          OR (direct_owner IS NULL AND multipart_owner IS NOT NULL AND multipart_store IS NOT NULL
              AND multipart_nonce IS NOT NULL AND multipart_step='VERIFIED'
              AND multipart_completed_version=provider_version))
    ) IS TRUE)
    INTO entries,eligible
    FROM (SELECT * FROM public.nd_payload WHERE tenant=p_source_tenant AND NOT cleanup_final
          ORDER BY object_key LIMIT 101) AS bounded;
    IF eligible IS DISTINCT FROM true OR jsonb_array_length(entries) NOT BETWEEN 1 AND 100
       OR cutoff<=clock_timestamp() THEN
        RETURN NULL;
    END IF;
    RETURN jsonb_build_object(
        'scope',jsonb_build_object(
            'plan',jsonb_build_object('migration',p_migration,'planDigest',p_plan,
                'sourceResource',selected.source_resource,'sourceEpoch',selected.source_epoch,
                'targetResource',selected.target_resource,'targetIncarnation',selected.target_incarnation::text,
                'targetEpoch',selected.target_epoch,'sourceSnapshotDigest',selected.source_snapshot_digest,
                'outboxManaged',false),
            'sourceTenant',p_source_tenant,'targetTenant',p_target_tenant,'directStore',p_direct_store),
        'entries',entries);
END $$;

CREATE FUNCTION nd_frozen_version_digest(document jsonb) RETURNS text LANGUAGE sql STABLE STRICT AS $$
    SELECT encode(sha256(convert_to('neton-frozen-version-inventory-v1:'||document::text,'UTF8')),'hex')
$$;

-- Only an exact, controller-checked snapshot may be published. The controller
-- token is an input to the guarded function, never stored in the inventory.
CREATE FUNCTION nd_publish_frozen_version_inventory(p_resource text, p_migration text, p_plan text, p_controller text,
    p_source_tenant text, p_target_tenant text, p_direct_store text, p_expected_digest text, p_isolation_evidence text)
RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE
    candidate jsonb;
    recorded boolean;
BEGIN
    candidate := public.nd_frozen_version_candidate(p_resource,p_migration,p_plan,p_controller,
        p_source_tenant,p_target_tenant,p_direct_store);
    IF candidate IS NULL OR public.nd_frozen_version_digest(candidate) IS DISTINCT FROM p_expected_digest THEN
        RETURN false;
    END IF;
    WITH observed AS MATERIALIZED (SELECT clock_timestamp() AS ts)
    INSERT INTO public.nd_frozen_version_inventory(resource_id,migration_id,source_tenant,target_tenant,
        direct_store,document,inventory_digest,isolation_evidence_id,published_at)
    SELECT p_resource,p_migration,p_source_tenant,p_target_tenant,p_direct_store,candidate,p_expected_digest,
        p_isolation_evidence,observed.ts
    FROM public.nd_migration_control c JOIN public.nd_payload_io_drain d ON d.tenant=p_source_tenant
    CROSS JOIN observed
    WHERE c.resource_id=p_resource AND c.migration_id=p_migration AND c.controller_token=p_controller
      AND c.phase='FROZEN' AND c.controller_until>observed.ts AND d.deadline>observed.ts
    ON CONFLICT DO NOTHING
    RETURNING true INTO recorded;
    RETURN coalesce(recorded,false);
END $$;

CREATE FUNCTION nd_keep_frozen_version_inventory() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Frozen version inventory is immutable' USING ERRCODE='23514';
END $$;
CREATE TRIGGER nd_keep_frozen_version_inventory BEFORE UPDATE OR DELETE ON nd_frozen_version_inventory
    FOR EACH ROW EXECUTE FUNCTION nd_keep_frozen_version_inventory();
CREATE TRIGGER nd_keep_frozen_version_inventory_bulk BEFORE TRUNCATE ON nd_frozen_version_inventory
    FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_frozen_version_inventory();
CREATE TRIGGER nd_keep_frozen_version_source BEFORE UPDATE OR DELETE ON nd_frozen_version_source
    FOR EACH ROW EXECUTE FUNCTION nd_keep_frozen_version_inventory();
CREATE TRIGGER nd_keep_frozen_version_source_bulk BEFORE TRUNCATE ON nd_frozen_version_source
    FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_frozen_version_inventory();

CREATE TABLE nd_frozen_version_retirement (
    resource_id text PRIMARY KEY REFERENCES nd_frozen_version_inventory(resource_id),
    migration_id text NOT NULL,
    receipt_id uuid NOT NULL UNIQUE REFERENCES nd_migration_retirement(receipt_id) DEFERRABLE INITIALLY DEFERRED,
    inventory_digest text NOT NULL CHECK (inventory_digest ~ '^[0-9a-f]{64}$'),
    manifest_version bigint NOT NULL CHECK (manifest_version >= 0),
    manifest_digest text NOT NULL CHECK (manifest_digest ~ '^[0-9a-f]{64}$'),
    FOREIGN KEY (resource_id,migration_id) REFERENCES nd_migration_cutover(resource_id,migration_id)
);
CREATE TRIGGER nd_keep_frozen_version_retirement BEFORE UPDATE OR DELETE ON nd_frozen_version_retirement
    FOR EACH ROW EXECUTE FUNCTION nd_keep_frozen_version_inventory();
CREATE TRIGGER nd_keep_frozen_version_retirement_bulk BEFORE TRUNCATE ON nd_frozen_version_retirement
    FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_frozen_version_inventory();

-- App-side preflight for a typed conflict; the receipt/phase triggers below
-- are the backstop for old callers and for races with source pinning.
CREATE FUNCTION nd_frozen_version_source_pinned(p_resource text, p_migration text) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
    SELECT EXISTS (SELECT FROM public.nd_frozen_version_source WHERE resource_id=p_resource AND migration_id=p_migration)
$$;

CREATE FUNCTION nd_guard_frozen_version_retirement_insert() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
BEGIN
    IF public.nd_frozen_version_source_pinned(NEW.resource_id,NEW.migration_id) AND NOT EXISTS (
        SELECT FROM public.nd_frozen_version_retirement r
        JOIN public.nd_frozen_version_inventory i USING (resource_id,migration_id,inventory_digest)
        WHERE r.resource_id=NEW.resource_id AND r.migration_id=NEW.migration_id AND r.receipt_id=NEW.receipt_id
    ) THEN
        RAISE EXCEPTION 'Frozen version retirement requires matching target readiness' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_guard_frozen_version_retirement_insert BEFORE INSERT ON nd_migration_retirement
    FOR EACH ROW EXECUTE FUNCTION nd_guard_frozen_version_retirement_insert();

CREATE FUNCTION nd_guard_frozen_version_retired_phase() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
BEGIN
    IF OLD.phase IS DISTINCT FROM NEW.phase AND NEW.phase='RETIRED'
       AND public.nd_frozen_version_source_pinned(NEW.resource_id,NEW.migration_id) AND NOT EXISTS (
        SELECT FROM public.nd_frozen_version_retirement r JOIN public.nd_migration_retirement m
                  USING (resource_id,migration_id,receipt_id)
        WHERE r.resource_id=NEW.resource_id AND r.migration_id=NEW.migration_id
    ) THEN
        RAISE EXCEPTION 'Frozen version source has no matching retirement evidence' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_guard_frozen_version_retired_phase BEFORE UPDATE OF phase ON nd_migration_control
    FOR EACH ROW EXECUTE FUNCTION nd_guard_frozen_version_retired_phase();

-- The trusted maintenance caller has already authenticated this readiness
-- observation at the pinned target, outside this transaction.
CREATE FUNCTION nd_retire_frozen_version_source(p_resource text, p_migration text, p_plan text, p_controller text,
    p_inventory text, p_version bigint, p_manifest text) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp AS $$
DECLARE
    selected public.nd_migration_cutover%ROWTYPE;
    receipt uuid;
BEGIN
    selected := public.nd_frozen_version_controller(p_resource,p_migration,p_plan,p_controller);
    IF selected.resource_id IS NULL OR NOT EXISTS (
        SELECT FROM public.nd_frozen_version_inventory i
        JOIN public.nd_migration_control c USING (resource_id,migration_id)
        WHERE i.resource_id=p_resource AND i.migration_id=p_migration AND i.inventory_digest=p_inventory
          AND i.inventory_digest=public.nd_frozen_version_digest(i.document)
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
            RAISE EXCEPTION 'Frozen version retirement lost controller authority' USING ERRCODE='P0062';
        END IF;
    EXCEPTION WHEN SQLSTATE 'P0062' THEN
        -- Roll back both inserts if the lease expired before the final transition.
        RETURN NULL;
    END;
    RETURN receipt;
END $$;

-- Deployment grants EXECUTE on publication to maintenance only. If it runs
-- as a different role from the table owner, grant SELECT on proof tables and
-- EXECUTE on the maintenance functions, not direct INSERT.
ALTER FUNCTION nd_publish_frozen_version_inventory(text,text,text,text,text,text,text,text,text)
    SECURITY DEFINER SET search_path TO pg_catalog, public, pg_temp;
REVOKE ALL ON FUNCTION nd_publish_frozen_version_inventory(text,text,text,text,text,text,text,text,text) FROM PUBLIC;
REVOKE ALL ON FUNCTION nd_frozen_version_controller(text,text,text,text) FROM PUBLIC;
REVOKE ALL ON FUNCTION nd_frozen_version_candidate(text,text,text,text,text,text,text) FROM PUBLIC;
REVOKE ALL ON FUNCTION nd_pin_frozen_version_source(text,text,text,text,text,text,text) FROM PUBLIC;
REVOKE ALL ON FUNCTION nd_retire_frozen_version_source(text,text,text,text,text,bigint,text) FROM PUBLIC;
REVOKE ALL ON TABLE nd_frozen_version_source FROM PUBLIC;
REVOKE ALL ON TABLE nd_frozen_version_inventory FROM PUBLIC;
REVOKE ALL ON TABLE nd_frozen_version_retirement FROM PUBLIC;

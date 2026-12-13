-- Included by the quarantine scripts after locking the restored evidence.
-- Check local consistency only. No local snapshot can prove freshness.
DO $$
DECLARE
    core integer;
    cutover integer;
    bindings integer;
BEGIN
    SELECT count(*) INTO core FROM unnest(ARRAY['nd_migration_control','nd_migration_batch']) t(name)
        WHERE to_regclass('public.'||name) IS NOT NULL;
    SELECT count(*) INTO cutover FROM unnest(ARRAY['nd_migration_cutover','nd_migration_retirement',
        'nd_migration_activation']) t(name) WHERE to_regclass('public.'||name) IS NOT NULL;
    SELECT count(*) INTO bindings FROM unnest(ARRAY['nd_migration_batch_payload','nd_migration_mapping']) t(name)
        WHERE to_regclass('public.'||name) IS NOT NULL;
    IF core=0 AND cutover=0 AND bindings=0 THEN RETURN; END IF;
    IF core<>2 OR cutover NOT IN (0,3) OR bindings=1 THEN
        RAISE EXCEPTION 'Incomplete restored migration schema';
    END IF;

    IF EXISTS (
        WITH history AS (
            SELECT resource_id,migration_id,manifest_version,cursor_before,cursor_after,
                   row_number() OVER sequence AS ordinal,
                   lag(cursor_after,1,0::bigint) OVER sequence AS prior
            FROM public.nd_migration_batch
            WINDOW sequence AS (PARTITION BY resource_id,migration_id ORDER BY manifest_version)
        ), checkpoints AS (
            SELECT resource_id,migration_id,count(*) AS version,max(cursor_after) AS last_cursor,
                   bool_and(manifest_version=ordinal AND cursor_before=prior AND cursor_after>cursor_before) AS intact
            FROM history GROUP BY resource_id,migration_id
        )
        SELECT FROM public.nd_migration_control c FULL JOIN checkpoints b USING(resource_id,migration_id)
        WHERE c.resource_id IS NULL OR b.intact IS FALSE OR c.manifest_version<>coalesce(b.version,0)
           OR c.cursor_pos<>coalesce(b.last_cursor,0)
           OR (c.verified_version IS NOT NULL AND c.verified_version<>c.manifest_version)
    ) THEN RAISE EXCEPTION 'Inconsistent restored migration checkpoint'; END IF;

    IF cutover=0 THEN RETURN; END IF;
    -- A local-only activation need not have a cross-database cutover plan.
    IF EXISTS (
        SELECT FROM public.nd_migration_cutover p
        JOIN public.nd_migration_control c USING(resource_id,migration_id)
        LEFT JOIN public.nd_migration_retirement r USING(resource_id,migration_id)
        LEFT JOIN public.nd_migration_activation a USING(resource_id,migration_id)
        WHERE (c.phase='RETIRED')<>(r.receipt_id IS NOT NULL)
           OR (c.phase='ACTIVATED')<>(a.receipt_id IS NOT NULL)
           OR (r.receipt_id IS NOT NULL AND (p.resource_id<>p.source_resource
               OR c.verified_digest IS DISTINCT FROM p.source_snapshot_digest))
           OR (a.receipt_id IS NOT NULL AND (p.resource_id<>p.target_resource
               OR a.manifest_version IS DISTINCT FROM c.verified_version
               OR a.manifest_digest IS DISTINCT FROM c.verified_digest))
    ) THEN RAISE EXCEPTION 'Inconsistent restored migration cutover'; END IF;
END;
$$;

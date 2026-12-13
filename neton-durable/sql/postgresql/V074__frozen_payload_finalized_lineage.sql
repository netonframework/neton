-- V066 excludes final tombstones. An omitted predecessor must still be
-- accounted for by its exact settled, owner-bound catalog row, never absence.
CREATE OR REPLACE FUNCTION nd_check_frozen_payload_lineage() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.resource_id LIKE 'payload-next:%' AND (
        NOT EXISTS (SELECT FROM public.nd_frozen_payload_successor WHERE resource_id=NEW.resource_id)
        OR EXISTS (
            SELECT FROM public.nd_frozen_payload_successor s
            JOIN public.nd_migration_batch_payload b ON b.resource_id=s.predecessor
            WHERE s.resource_id=NEW.resource_id AND NOT EXISTS (
                SELECT FROM jsonb_array_elements(NEW.document->'entries') e
                WHERE e->>'objectKey'=b.object_key::text AND e->>'owner'=b.target_owner
                    AND e->>'digest'=b.digest AND e->>'kind'='MANAGED_IMMUTABLE_KEY'
            ) AND NOT EXISTS (
                SELECT FROM public.nd_payload p
                WHERE (p.tenant,p.object_key)=(b.tenant,b.object_key)
                  AND p.state='DELETED' AND p.cleanup_final AND p.upload_phase='SETTLED'
                  AND p.provider_version IS NULL AND p.integrity_problem IS NULL
                  AND p.digest=b.digest
                  AND p.migration_bound_owner=b.target_owner AND NOT p.migration_owner_pending
                  AND NOT EXISTS (SELECT FROM public.nd_payload_ref r
                      WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key))
                  AND NOT EXISTS (SELECT FROM public.nd_payload_reader r
                      WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key) AND NOT r.available)
            )
        )
    ) THEN RAISE EXCEPTION 'Frozen successor lost an activated payload binding' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END $$;

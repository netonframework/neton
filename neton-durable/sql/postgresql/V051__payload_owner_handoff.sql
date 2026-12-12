ALTER TABLE nd_migration_batch_payload
    ADD COLUMN target_owner text CHECK (length(target_owner) BETWEEN 1 AND 256),
    ADD COLUMN owner_source_resource text CHECK (length(owner_source_resource) BETWEEN 1 AND 128),
    ADD COLUMN owner_source_tenant text CHECK (length(owner_source_tenant) BETWEEN 1 AND 128),
    ADD CONSTRAINT nd_payload_batch_owner_source CHECK (
        (target_owner IS NULL AND owner_source_resource IS NULL AND owner_source_tenant IS NULL)
        OR (target_owner IS NOT NULL AND owner_source_resource IS NOT NULL AND owner_source_tenant IS NOT NULL)
    );

ALTER TABLE nd_payload
    ADD COLUMN migration_bound_owner text CHECK (length(migration_bound_owner) BETWEEN 1 AND 256),
    ADD COLUMN migration_owner_pending boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT nd_payload_migration_owner_pending CHECK (
        NOT migration_owner_pending OR
            (migration_bound_owner IS NOT NULL AND state='STAGED' AND upload_phase='SETTLED')
    );

CREATE FUNCTION nd_require_owned_payload_profile() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.target_owner IS NOT NULL AND (
        NOT EXISTS (SELECT 1 FROM nd_migration_cutover c
            WHERE c.resource_id=NEW.resource_id AND c.migration_id=NEW.migration_id
              AND c.target_resource=NEW.resource_id AND c.source_resource=NEW.owner_source_resource
              AND c.activation_group IS NOT NULL)
        OR (SELECT count(*) FROM nd_migration_batch_payload p
            WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id) >= 100
    ) THEN
        RAISE EXCEPTION 'Missing owned payload profile or bound exceeded' USING ERRCODE = '55000';
    END IF;
    IF EXISTS (SELECT 1 FROM nd_migration_batch_payload p
        WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id
          AND ((p.target_owner IS NULL) <> (NEW.target_owner IS NULL)
               OR (NEW.target_owner IS NOT NULL AND (p.tenant<>NEW.tenant
                   OR p.owner_source_tenant<>NEW.owner_source_tenant)))
    ) THEN
        RAISE EXCEPTION 'Cannot mix owned and generic payloads or tenants' USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER nd_owned_payload_profile BEFORE INSERT ON nd_migration_batch_payload
FOR EACH ROW EXECUTE FUNCTION nd_require_owned_payload_profile();

CREATE FUNCTION nd_require_published_payload_owners() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM nd_migration_batch_payload p
        JOIN nd_payload o USING (tenant,object_key)
        WHERE p.resource_id=NEW.resource_id AND p.migration_id=NEW.migration_id
          AND p.target_owner IS NOT NULL
          AND (o.migration_owner_pending OR o.state<>'LIVE' OR o.migration_bound_owner IS DISTINCT FROM p.target_owner
               OR NOT EXISTS (SELECT 1 FROM nd_payload_ref r WHERE (r.tenant,r.object_key)=(p.tenant,p.object_key)
                   AND r.owner=p.target_owner))
    ) THEN
        RAISE EXCEPTION 'Owned payload bindings are still pending' USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER nd_published_payload_owners BEFORE UPDATE OF phase ON nd_migration_control
FOR EACH ROW WHEN (NEW.phase='ACTIVATED' AND OLD.phase<>'ACTIVATED')
EXECUTE FUNCTION nd_require_published_payload_owners();

-- An inbound activation remains immutable. Its successor is a separate source plan.
CREATE TABLE nd_frozen_payload_successor (
    resource_id text PRIMARY KEY REFERENCES nd_frozen_version_source(resource_id) DEFERRABLE INITIALLY DEFERRED,
    predecessor text NOT NULL UNIQUE REFERENCES nd_migration_activation(resource_id),
    activation_id uuid NOT NULL UNIQUE REFERENCES nd_migration_activation(receipt_id),
    group_digest text NOT NULL,
    group_roster text NOT NULL,
    group_receipts jsonb NOT NULL,
    CHECK (resource_id='payload-next:' || activation_id::text),
    CHECK (group_digest=encode(sha256(convert_to('neton-cutover-group-v1:' || group_roster,'UTF8')),'hex')),
    CHECK (jsonb_array_length(group_roster::jsonb) BETWEEN 2 AND 16
        AND jsonb_array_length(group_receipts)=jsonb_array_length(group_roster::jsonb))
);

CREATE TRIGGER nd_keep_frozen_payload_successor BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_frozen_payload_successor
    FOR EACH STATEMENT EXECUTE FUNCTION nd_migration_keep_cutover_fact();

CREATE FUNCTION nd_check_frozen_payload_successor() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    link public.nd_frozen_payload_successor%ROWTYPE;
BEGIN
    IF NEW.resource_id NOT LIKE 'payload-next:%' THEN RETURN NEW; END IF;
    SELECT * INTO link FROM public.nd_frozen_payload_successor WHERE resource_id=NEW.resource_id;
    IF NOT FOUND OR NEW.mixed_managed_store IS NULL OR NOT EXISTS (
        SELECT FROM public.nd_migration_activation a
        JOIN public.nd_migration_control c USING(resource_id,migration_id)
        JOIN public.nd_migration_cutover p USING(resource_id,migration_id)
        JOIN public.nd_frozen_version_target_pin t USING(resource_id,migration_id)
        JOIN public.nd_migration_cutover n ON n.resource_id=NEW.resource_id AND n.migration_id=NEW.migration_id
        WHERE a.resource_id=link.predecessor AND a.receipt_id=link.activation_id AND c.phase='ACTIVATED'
          AND p.activation_group=link.group_digest AND a.frozen_version_activation_group_digest=p.activation_group
          AND t.document->'scope'->>'targetTenant'=NEW.source_tenant
          AND n.source_resource=link.resource_id AND n.source_epoch=p.target_epoch AND n.target_epoch>n.source_epoch
          AND n.target_resource<>p.target_resource AND n.target_incarnation<>p.target_incarnation
          AND n.migration_id<>p.migration_id AND NOT n.outbox_managed
          AND link.group_receipts @> jsonb_build_array(jsonb_build_object(
              'receiptId',a.receipt_id,'retirementId',a.retirement_id,'activationGroup',p.activation_group,
              'manifestVersion',a.manifest_version,'manifestDigest',a.manifest_digest))
    ) OR NOT (
        SELECT count(DISTINCT (r->>'receiptId')::uuid)=jsonb_array_length(link.group_receipts)
           AND count(DISTINCT (r->>'retirementId')::uuid)=jsonb_array_length(link.group_receipts)
           AND bool_and((r->>'activationGroup'=link.group_digest AND r->'plan'=m->'plan'
               AND r->'manifestVersion'=m->'manifestVersion' AND r->'manifestDigest'=m->'manifestDigest') IS TRUE)
        FROM jsonb_array_elements(link.group_receipts) WITH ORDINALITY AS a(r,i)
        JOIN jsonb_array_elements(link.group_roster::jsonb) WITH ORDINALITY AS b(m,i) USING(i)
    ) THEN RAISE EXCEPTION 'Frozen payload predecessor mismatch' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_check_frozen_payload_successor BEFORE INSERT ON nd_frozen_version_source
    FOR EACH ROW EXECUTE FUNCTION nd_check_frozen_payload_successor();

CREATE FUNCTION nd_check_frozen_payload_lineage() RETURNS trigger LANGUAGE plpgsql AS $$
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
            )
        )
    ) THEN RAISE EXCEPTION 'Frozen successor lost an activated payload binding' USING ERRCODE='23514'; END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_check_frozen_payload_lineage BEFORE INSERT ON nd_frozen_version_inventory
    FOR EACH ROW EXECUTE FUNCTION nd_check_frozen_payload_lineage();

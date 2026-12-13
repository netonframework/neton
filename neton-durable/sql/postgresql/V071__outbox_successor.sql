-- One outbound plan for a previously activated writer. Keep inbound cutover facts intact.
CREATE TABLE nd_outbox_successor (
    resource_id text PRIMARY KEY REFERENCES nd_migration_cutover(resource_id),
    predecessor text NOT NULL UNIQUE REFERENCES nd_migration_activation(resource_id),
    activation_id uuid NOT NULL UNIQUE REFERENCES nd_migration_activation(receipt_id),
    group_digest text NOT NULL,
    group_roster text NOT NULL,
    group_receipts jsonb NOT NULL,
    CHECK (resource_id='outbox-next:' || activation_id::text),
    CHECK (group_digest=encode(sha256(convert_to('neton-cutover-group-v1:' || group_roster,'UTF8')),'hex')),
    CHECK (jsonb_array_length(group_roster::jsonb) BETWEEN 2 AND 16
        AND jsonb_array_length(group_receipts)=jsonb_array_length(group_roster::jsonb))
);

CREATE TRIGGER nd_keep_outbox_successor BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_outbox_successor
    FOR EACH STATEMENT EXECUTE FUNCTION nd_migration_keep_cutover_fact();

CREATE FUNCTION nd_outbox_complete_group(s nd_outbox_successor) RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
    SELECT count(DISTINCT (r->>'receiptId')::uuid) = jsonb_array_length(s.group_receipts)
       AND count(DISTINCT (r->>'retirementId')::uuid) = jsonb_array_length(s.group_receipts)
       AND bool_and((r->>'activationGroup'=s.group_digest AND r->'plan'=m->'plan'
           AND r->'manifestVersion'=m->'manifestVersion' AND r->'manifestDigest'=m->'manifestDigest') IS TRUE)
    FROM jsonb_array_elements(s.group_receipts) WITH ORDINALITY AS a(r,i)
    JOIN jsonb_array_elements(s.group_roster::jsonb) WITH ORDINALITY AS b(m,i) USING(i)
$$;

CREATE FUNCTION nd_bind_outbox_successor() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM public.nd_migration_activation a
        JOIN public.nd_migration_cutover p USING(resource_id,migration_id)
        JOIN public.nd_migration_control c USING(resource_id,migration_id)
        JOIN public.nd_outbox_writer w ON w.resource_id=p.target_resource AND w.generation=p.target_epoch
        JOIN public.nd_migration_cutover n ON n.resource_id=NEW.resource_id
        JOIN public.nd_migration_control nc ON nc.resource_id=n.resource_id AND nc.migration_id=n.migration_id
        WHERE a.resource_id=NEW.predecessor AND a.receipt_id=NEW.activation_id
          AND w.singleton AND NOT w.writable AND w.drain_deadline IS NOT NULL
          AND p.activation_group=NEW.group_digest AND p.outbox_managed AND c.phase='ACTIVATED'
          AND n.source_resource=NEW.resource_id AND n.source_epoch=p.target_epoch AND nc.phase='FROZEN'
          AND n.outbox_managed AND n.target_epoch>n.source_epoch AND n.target_resource<>p.target_resource
          AND n.target_incarnation<>p.target_incarnation AND p.migration_id<>n.migration_id
          AND NEW.group_receipts @> jsonb_build_array(jsonb_build_object(
              'receiptId',a.receipt_id,'retirementId',a.retirement_id,'activationGroup',p.activation_group,
              'manifestVersion',a.manifest_version,'manifestDigest',a.manifest_digest))
        FOR UPDATE OF w;
    IF NOT FOUND OR public.nd_outbox_complete_group(NEW) IS NOT TRUE THEN
        RAISE EXCEPTION 'Outbox predecessor mismatch' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_bind_outbox_successor BEFORE INSERT ON nd_outbox_successor
    FOR EACH ROW EXECUTE FUNCTION nd_bind_outbox_successor();

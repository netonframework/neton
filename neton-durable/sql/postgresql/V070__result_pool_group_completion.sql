-- V069 standalone predecessors retain their exact behavior. For a group, retain the
-- canonical roster bytes (not jsonb reserialization) and every linked activation.
ALTER TABLE nd_result_pool_successor ADD COLUMN group_roster text,
    ADD COLUMN group_receipts jsonb,
    ADD CONSTRAINT nd_pool_complete_pair CHECK ((group_roster IS NULL) = (group_receipts IS NULL));

CREATE FUNCTION nd_pool_completed_group(pin text, roster text, receipts jsonb,
    local_activation nd_migration_activation) RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
    SELECT CASE WHEN pin IS NULL THEN roster IS NULL AND receipts IS NULL
    ELSE encode(sha256(convert_to('neton-cutover-group-v1:' || roster,'UTF8')),'hex') = pin
      AND jsonb_array_length(roster::jsonb) BETWEEN 2 AND 16
      AND jsonb_array_length(roster::jsonb) = jsonb_array_length(receipts)
      AND (SELECT count(DISTINCT (r->>'receiptId')::uuid) = jsonb_array_length(receipts)
              AND count(DISTINCT (r->>'retirementId')::uuid) = jsonb_array_length(receipts)
              AND bool_and((r->>'activationGroup'=pin
                  AND r->'plan'=m->'plan' AND r->'manifestVersion'=m->'manifestVersion'
                  AND r->'manifestDigest'=m->'manifestDigest') IS TRUE)
              AND bool_or((r->>'receiptId')::uuid=local_activation.receipt_id
                  AND (r->>'retirementId')::uuid=local_activation.retirement_id
                  AND r->'plan'->>'targetResource'=local_activation.resource_id
                  AND (r->>'manifestVersion')::bigint=local_activation.manifest_version
                  AND r->>'manifestDigest'=local_activation.manifest_digest)
           FROM jsonb_array_elements(receipts) WITH ORDINALITY AS a(r,i)
           JOIN jsonb_array_elements(roster::jsonb) WITH ORDINALITY AS b(m,i) USING(i))
    END
$$;

CREATE OR REPLACE FUNCTION nd_close_pool_successor() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE expected integer;
DECLARE affected integer;
BEGIN
    SELECT jsonb_array_length(m.offer->'move'->'scopes') INTO expected
    FROM public.nd_result_pool_move m
    JOIN public.nd_migration_activation a USING(resource_id)
    JOIN public.nd_migration_control c USING(resource_id,migration_id)
    JOIN public.nd_migration_cutover p USING(resource_id,migration_id)
    JOIN public.nd_migration_cutover n ON n.resource_id=NEW.resource_id
    JOIN public.nd_migration_control nc ON nc.resource_id=n.resource_id AND nc.migration_id=n.migration_id
    WHERE m.resource_id=NEW.predecessor AND m.standby AND m.snapshot IS NOT NULL
      AND a.receipt_id=NEW.activation_id AND c.phase='ACTIVATED' AND public.nd_pool_completed_group(
          p.activation_group,NEW.group_roster,NEW.group_receipts,a) AND nc.phase='FROZEN'
      AND n.source_resource=NEW.resource_id AND n.source_epoch=p.target_epoch
      AND n.target_epoch>n.source_epoch AND n.target_resource<>p.target_resource
      AND n.target_incarnation<>p.target_incarnation
      AND NEW.snapshot->'offer'->'move'->'scopes'=m.offer->'move'->'scopes'
      AND NEW.snapshot->'offer'->'move'->>'poolId'=m.pool_id
      AND (NEW.snapshot->'offer'->'move'->>'outstandingLimit')::int=m.outstanding_limit;
    IF expected IS NULL OR expected NOT BETWEEN 1 AND 16 OR
       to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL THEN
        RAISE EXCEPTION 'RESULT pool predecessor mismatch' USING ERRCODE='P0057';
    END IF;
    UPDATE public.nd_inbox_cutover SET opened=false WHERE resource_id=NEW.predecessor
        AND standby AND opened AND result_pool_managed AND profile='ASYNC';
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected<>expected THEN
        RAISE EXCEPTION 'RESULT pool predecessor not fully open' USING ERRCODE='P0057';
    END IF;
    RETURN NULL;
END $$;

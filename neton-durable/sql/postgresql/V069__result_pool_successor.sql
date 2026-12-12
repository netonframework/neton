-- An activated target can become a source exactly once. Keep the inbound
-- activation, roster and batch receipts intact; the outbound plan has its own key.
CREATE TABLE nd_result_pool_successor (
    resource_id text PRIMARY KEY REFERENCES nd_migration_cutover(resource_id),
    predecessor text NOT NULL UNIQUE REFERENCES nd_result_pool_move(resource_id),
    activation_id uuid NOT NULL UNIQUE REFERENCES nd_migration_activation(receipt_id),
    snapshot jsonb NOT NULL,
    closing_tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
    CHECK (resource_id='pool-next:' || activation_id::text)
);
CREATE TRIGGER nd_keep_pool_successor BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_result_pool_successor
    FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_result_pool_move_fact();

CREATE FUNCTION nd_pool_closing(resource text) RETURNS boolean LANGUAGE sql VOLATILE AS $$
    SELECT EXISTS (SELECT FROM public.nd_result_pool_successor s
        WHERE s.predecessor=resource AND s.closing_tx=pg_current_xact_id_if_assigned())
$$;

CREATE OR REPLACE FUNCTION nd_inbox_keep_cutover() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='UPDATE' AND OLD.standby AND (to_jsonb(NEW)-'opened')=(to_jsonb(OLD)-'opened') THEN
        IF NOT OLD.opened AND NEW.opened THEN RETURN NEW; END IF;
        IF OLD.result_pool_managed AND OLD.opened AND NOT NEW.opened AND public.nd_pool_closing(OLD.resource_id)
            THEN RETURN NEW; END IF;
    END IF;
    RAISE EXCEPTION 'invalid Inbox cutover change' USING ERRCODE='23514';
END $$;

CREATE OR REPLACE FUNCTION nd_keep_result_pool_fence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.result_pool_managed THEN
        IF OLD.opened AND NOT NEW.opened AND public.nd_pool_closing(OLD.resource_id) THEN RETURN NEW; END IF;
        IF NOT public.nd_result_pool_move_working(OLD.resource_id,'ACTIVATE') OR
           EXISTS (SELECT FROM public.nd_result_pool_successor WHERE predecessor=OLD.resource_id) THEN
            RAISE EXCEPTION 'RESULT pool scopes can only open together' USING ERRCODE='P0057';
        END IF;
    END IF;
    RETURN NEW;
END $$;

CREATE FUNCTION nd_close_pool_successor() RETURNS trigger LANGUAGE plpgsql AS $$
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
      AND a.receipt_id=NEW.activation_id AND c.phase='ACTIVATED' AND p.activation_group IS NULL AND nc.phase='FROZEN'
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
CREATE TRIGGER nd_close_pool_successor AFTER INSERT ON nd_result_pool_successor
    FOR EACH ROW EXECUTE FUNCTION nd_close_pool_successor();

-- Each target keeps its own operation row for existing recovery and retention.
-- NULL retains the original single-target wire identity.
ALTER TABLE nd_outbox ADD COLUMN fanout_invocation_id uuid;
CREATE UNIQUE INDEX nd_outbox_fanout_target
    ON nd_outbox(fanout_invocation_id,target_id) WHERE fanout_invocation_id IS NOT NULL;

-- An old worker would turn a child's storage operation ID into the wire
-- invocation ID. Refuse its lease rather than letting it send the wrong wire.
CREATE FUNCTION nd_require_fanout_dispatcher() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.fanout_invocation_id IS NOT NULL AND NEW.delivery_state='LEASED'
        AND current_setting('neton.outbox_fanout_dispatch',true) IS DISTINCT FROM '1' THEN
        RAISE EXCEPTION 'fan-out delivery requires the V029 dispatcher';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_outbox_fanout_dispatch BEFORE UPDATE OF delivery_state ON nd_outbox
    FOR EACH ROW EXECUTE FUNCTION nd_require_fanout_dispatcher();

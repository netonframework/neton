-- One local primary. Provision with the scope offline/drained, before starting pooled acceptors.
CREATE TABLE nd_async_result_pool (
    pool_id text PRIMARY KEY CHECK (octet_length(pool_id) BETWEEN 1 AND 128),
    outstanding_limit integer NOT NULL CHECK (outstanding_limit BETWEEN 1 AND 65536)
);

CREATE TABLE nd_async_result_pool_member (
    namespace text NOT NULL,
    tenant text NOT NULL,
    source_id text NOT NULL,
    target_id text NOT NULL,
    pool_id text NOT NULL REFERENCES nd_async_result_pool(pool_id),
    PRIMARY KEY (namespace,tenant,source_id,target_id)
);

CREATE TABLE nd_async_result_pool_charge (
    receipt_id uuid PRIMARY KEY REFERENCES nd_async_inbox(receipt_id),
    pool_id text NOT NULL REFERENCES nd_async_result_pool(pool_id)
);
CREATE INDEX nd_async_result_pool_charge_scope ON nd_async_result_pool_charge(pool_id);

CREATE FUNCTION nd_async_result_pool_configuration() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP<>'INSERT' OR to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL THEN
        RAISE EXCEPTION 'RESULT pool configuration is immutable or restored' USING ERRCODE='P0057';
    END IF;
    IF TG_TABLE_NAME='nd_async_result_pool_member' THEN
        -- Serialize enrollment with receipt producers and scope moves, without adding an
        -- admission lock to non-member runtime traffic. Do not wait on live traffic.
        LOCK TABLE public.nd_inbox_cutover,public.nd_async_inbox,public.nd_async_result_outbox
            IN SHARE ROW EXCLUSIVE MODE NOWAIT;
        IF current_setting('transaction_isolation')<>'read committed'
           OR EXISTS (SELECT 1 FROM public.nd_inbox_cutover f
                WHERE (f.namespace,f.tenant,f.source_id,f.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id))
           OR EXISTS (SELECT 1 FROM public.nd_async_inbox i
                LEFT JOIN public.nd_async_result_outbox q ON q.receipt_id=i.receipt_id
                WHERE (i.namespace,i.tenant,i.source_id,i.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)
                  AND i.canonical_message_id IS NULL AND ((i.result IS NULL AND i.rejection IS NULL) OR
                      (i.result_operation_id IS NOT NULL AND q.state IS DISTINCT FROM 'CONFIRMED')))
           OR EXISTS (SELECT 1 FROM public.nd_async_result_outbox q
                WHERE (q.namespace,q.tenant,q.source_id,q.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)
                  AND q.state<>'CONFIRMED') THEN
            RAISE EXCEPTION 'RESULT pool scope must be drained and have no cutover' USING ERRCODE='P0057';
        END IF;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_async_result_pool_config_insert BEFORE INSERT ON nd_async_result_pool
    FOR EACH ROW EXECUTE FUNCTION nd_async_result_pool_configuration();
CREATE TRIGGER nd_async_result_pool_member_insert BEFORE INSERT ON nd_async_result_pool_member
    FOR EACH ROW EXECUTE FUNCTION nd_async_result_pool_configuration();
CREATE TRIGGER nd_keep_async_result_pool BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_async_result_pool
    FOR EACH STATEMENT EXECUTE FUNCTION nd_async_result_pool_configuration();
CREATE TRIGGER nd_keep_async_result_pool_member BEFORE UPDATE OR DELETE OR TRUNCATE ON nd_async_result_pool_member
    FOR EACH STATEMENT EXECUTE FUNCTION nd_async_result_pool_configuration();

CREATE FUNCTION nd_async_result_pool_charge_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    owner public.nd_async_inbox%ROWTYPE;
    bound integer;
BEGIN
    IF to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL OR TG_OP IN ('UPDATE','TRUNCATE') THEN
        RAISE EXCEPTION 'RESULT pool charge cannot be rewritten or restored' USING ERRCODE='P0057';
    END IF;
    IF TG_OP='DELETE' THEN
        IF NOT EXISTS (SELECT 1 FROM public.nd_async_result_outbox q
                WHERE q.receipt_id=OLD.receipt_id AND q.state='CONFIRMED') THEN
            RAISE EXCEPTION 'An outstanding RESULT charge cannot be released' USING ERRCODE='P0057';
        END IF;
        RETURN OLD;
    END IF;

    SELECT * INTO owner FROM public.nd_async_inbox WHERE receipt_id=NEW.receipt_id;
    IF NOT FOUND OR owner.canonical_message_id IS NOT NULL
       OR owner.result_operation_id IS NULL OR owner.result IS NOT NULL OR owner.rejection IS NOT NULL
       OR current_setting('transaction_isolation')<>'read committed'
       OR NOT EXISTS (SELECT 1 FROM public.nd_async_result_pool_member m WHERE m.pool_id=NEW.pool_id AND
            (m.namespace,m.tenant,m.source_id,m.target_id)=(owner.namespace,owner.tenant,owner.source_id,owner.target_id))
       OR EXISTS (SELECT 1 FROM public.nd_async_result_outbox WHERE receipt_id=NEW.receipt_id) THEN
        RAISE EXCEPTION 'RESULT pool charge requires its bound canonical accept' USING ERRCODE='P0057';
    END IF;
    -- The scope gate is V048's exact key. Acquire it first; never wait for the pool.
    IF NOT pg_try_advisory_xact_lock(hashtextextended(jsonb_build_array('neton-result-outbox-v1',
            owner.namespace,owner.tenant,owner.source_id,owner.target_id)::text,0)) THEN
        RAISE EXCEPTION 'RESULT scope gate is busy' USING ERRCODE='P0057';
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended(jsonb_build_array('neton-result-pool-v1',NEW.pool_id)::text,0)) THEN
        RAISE EXCEPTION 'RESULT pool gate is busy' USING ERRCODE='P0057';
    END IF;
    SELECT outstanding_limit INTO STRICT bound FROM public.nd_async_result_pool WHERE pool_id=NEW.pool_id;
    IF (SELECT count(*) FROM public.nd_async_result_pool_charge WHERE pool_id=NEW.pool_id)>=bound THEN
        RAISE EXCEPTION 'RESULT pool outstanding limit reached' USING ERRCODE='P0057';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_async_result_pool_charge BEFORE INSERT OR DELETE ON nd_async_result_pool_charge
    FOR EACH ROW EXECUTE FUNCTION nd_async_result_pool_charge_guard();
CREATE TRIGGER nd_keep_async_result_pool_charge BEFORE UPDATE OR TRUNCATE ON nd_async_result_pool_charge
    FOR EACH STATEMENT EXECUTE FUNCTION nd_async_result_pool_charge_guard();

CREATE FUNCTION nd_async_inbox_pool_accept() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    member text;
BEGIN
    SELECT pool_id INTO member FROM public.nd_async_result_pool_member m
      WHERE (m.namespace,m.tenant,m.source_id,m.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id);
    IF NEW.canonical_message_id IS NOT NULL THEN RETURN NEW; END IF;
    IF member IS NOT NULL THEN
        IF NEW.result_operation_id IS NULL OR NEW.result_send_until IS NULL THEN
            RAISE EXCEPTION 'Canonical Inbox acceptance requires its configured RESULT pool binding' USING ERRCODE='P0057';
        END IF;
        INSERT INTO public.nd_async_result_pool_charge(receipt_id,pool_id) VALUES (NEW.receipt_id,member);
    END IF;
    RETURN NEW;
END $$;

-- AFTER INSERT: a known key or an invocation alias neither consumes nor waits for a pool permit.
CREATE TRIGGER nd_async_inbox_pool_accept AFTER INSERT ON nd_async_inbox
    FOR EACH ROW EXECUTE FUNCTION nd_async_inbox_pool_accept();

CREATE FUNCTION nd_keep_async_inbox_pool_binding() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.receipt_id,NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id,NEW.canonical_message_id)
        IS DISTINCT FROM
       (OLD.receipt_id,OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id,OLD.canonical_message_id)
       AND EXISTS (SELECT 1 FROM public.nd_async_result_pool_member m
            WHERE (m.namespace,m.tenant,m.source_id,m.target_id) IN
                ((OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id),(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id))) THEN
        RAISE EXCEPTION 'Inbox RESULT pool binding is immutable' USING ERRCODE='P0057';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_keep_async_inbox_pool_binding
    BEFORE UPDATE OF receipt_id,namespace,tenant,source_id,target_id,canonical_message_id ON nd_async_inbox
    FOR EACH ROW EXECUTE FUNCTION nd_keep_async_inbox_pool_binding();

CREATE FUNCTION nd_guard_async_result_pool_materialization() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='UPDATE' THEN
        IF (NEW.receipt_id,NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id,NEW.wire,NEW.send_until,NEW.state)
            IS NOT DISTINCT FROM
           (OLD.receipt_id,OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id,OLD.wire,OLD.send_until,OLD.state) THEN
            RETURN NEW;
        END IF;
        IF EXISTS (SELECT 1 FROM public.nd_async_result_pool_member m
                WHERE (m.namespace,m.tenant,m.source_id,m.target_id)=(OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id))
           OR EXISTS (SELECT 1 FROM public.nd_async_result_pool_member m
                WHERE (m.namespace,m.tenant,m.source_id,m.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)) THEN
            IF (NEW.receipt_id,NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id,NEW.wire,NEW.send_until)
                  IS DISTINCT FROM (OLD.receipt_id,OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id,OLD.wire,OLD.send_until)
               OR (OLD.state='CONFIRMED' AND NEW.state<>'CONFIRMED') THEN
                RAISE EXCEPTION 'Pooled RESULT envelope and confirmation are immutable' USING ERRCODE='P0057';
            END IF;
        END IF;
        RETURN NEW;
    END IF;

    IF EXISTS (SELECT 1 FROM public.nd_async_result_pool_member m
            WHERE (m.namespace,m.tenant,m.source_id,m.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id))
       OR EXISTS (SELECT 1 FROM public.nd_async_inbox i JOIN public.nd_async_result_pool_member m
            USING (namespace,tenant,source_id,target_id) WHERE i.receipt_id=NEW.receipt_id) THEN
        IF NEW.state<>'PENDING' OR NOT EXISTS (
            SELECT 1 FROM public.nd_async_inbox i JOIN public.nd_async_result_pool_charge c USING (receipt_id)
            JOIN public.nd_async_result_pool_member m USING (namespace,tenant,source_id,target_id,pool_id)
            WHERE i.receipt_id=NEW.receipt_id AND (i.namespace,i.tenant,i.source_id,i.target_id)=
                  (NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)
              AND i.result_send_until=NEW.send_until AND i.result_operation_id::text=NEW.wire::jsonb->>'operationId'
        ) THEN RAISE EXCEPTION 'RESULT materialization must use its original pool charge and binding' USING ERRCODE='P0057'; END IF;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_async_result_pool_materialization
    BEFORE INSERT OR UPDATE OF receipt_id,namespace,tenant,source_id,target_id,wire,send_until,state ON nd_async_result_outbox
    FOR EACH ROW EXECUTE FUNCTION nd_guard_async_result_pool_materialization();

CREATE FUNCTION nd_release_confirmed_async_result_pool_charge() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- Confirmation only frees a charge; no scope or pool admission or cross-scope wait.
    DELETE FROM public.nd_async_result_pool_charge WHERE receipt_id=NEW.receipt_id;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_release_confirmed_async_result_pool_charge AFTER UPDATE OF state ON nd_async_result_outbox
    FOR EACH ROW WHEN (OLD.state<>'CONFIRMED' AND NEW.state='CONFIRMED')
    EXECUTE FUNCTION nd_release_confirmed_async_result_pool_charge();

CREATE FUNCTION nd_guard_async_result_pool_scope_move() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM public.nd_async_result_pool_member m
        WHERE (m.namespace,m.tenant,m.source_id,m.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)) THEN
        RAISE EXCEPTION 'Pooled RESULT scope does not support Inbox cutover' USING ERRCODE='P0057';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER nd_guard_async_result_pool_scope_move BEFORE INSERT ON nd_inbox_cutover
    FOR EACH ROW EXECUTE FUNCTION nd_guard_async_result_pool_scope_move();

CREATE FUNCTION nd_guard_async_result_pool_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN
        IF EXISTS (SELECT 1 FROM public.nd_async_result_pool_charge WHERE receipt_id=OLD.receipt_id) OR
           EXISTS (SELECT 1 FROM public.nd_async_inbox i JOIN public.nd_async_result_pool_member m
                  USING (namespace,tenant,source_id,target_id) WHERE i.receipt_id=OLD.receipt_id) THEN
            RAISE EXCEPTION 'Pooled RESULT history cannot be deleted' USING ERRCODE='P0057';
        END IF;
        RETURN OLD;
    END IF;
    IF EXISTS (SELECT 1 FROM public.nd_async_result_pool_member) THEN
        RAISE EXCEPTION 'Pooled Inbox and RESULT history cannot be truncated' USING ERRCODE='P0057';
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER nd_keep_async_result_pool_history BEFORE DELETE ON nd_async_result_outbox
    FOR EACH ROW EXECUTE FUNCTION nd_guard_async_result_pool_history();
CREATE TRIGGER nd_keep_async_result_pool_inbox_bulk BEFORE TRUNCATE ON nd_async_inbox
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_async_result_pool_history();
CREATE TRIGGER nd_keep_async_result_pool_outbox_bulk BEFORE TRUNCATE ON nd_async_result_outbox
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_async_result_pool_history();

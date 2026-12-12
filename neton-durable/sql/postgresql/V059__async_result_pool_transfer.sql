-- A RESULT pool is one cutover resource. The roster is closed even before the
-- source snapshot is known; application roles must not write migration tables.
CREATE TABLE nd_result_pool_move (
    resource_id text PRIMARY KEY,
    pool_id text NOT NULL UNIQUE,
    offer_id uuid NOT NULL UNIQUE,
    outstanding_limit integer NOT NULL CHECK (outstanding_limit BETWEEN 1 AND 65536),
    standby boolean NOT NULL,
    offer jsonb NOT NULL,
    snapshot jsonb
);
CREATE TABLE nd_result_pool_move_scope (
    namespace text NOT NULL, tenant text NOT NULL, source_id text NOT NULL, target_id text NOT NULL,
    resource_id text NOT NULL REFERENCES nd_result_pool_move(resource_id),
    PRIMARY KEY (namespace,tenant,source_id,target_id)
);
CREATE INDEX nd_result_pool_move_scope_resource ON nd_result_pool_move_scope(resource_id);

-- The marker is written and removed inside one controlled batch or activation
-- transaction. No other transaction can see it, and a leak aborts commit.
CREATE TABLE nd_result_pool_move_work (
    resource_id text PRIMARY KEY REFERENCES nd_result_pool_move(resource_id),
    tx xid8 NOT NULL DEFAULT pg_current_xact_id(),
    mode text NOT NULL CHECK (mode IN ('COPY','ACTIVATE'))
);
CREATE FUNCTION nd_result_pool_no_committed_work() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM public.nd_result_pool_move_work WHERE resource_id=NEW.resource_id) THEN
        RAISE EXCEPTION 'RESULT pool migration work escaped its transaction' USING ERRCODE='P0057';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER nd_result_pool_no_committed_work AFTER INSERT ON nd_result_pool_move_work
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION nd_result_pool_no_committed_work();
CREATE FUNCTION nd_result_pool_move_working(resource text, required_mode text) RETURNS boolean LANGUAGE sql VOLATILE AS $$
    SELECT EXISTS (SELECT FROM public.nd_result_pool_move_work
        WHERE resource_id=resource AND mode=required_mode AND tx=pg_current_xact_id_if_assigned())
$$;
CREATE FUNCTION nd_keep_result_pool_move_fact() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='UPDATE' AND TG_TABLE_NAME='nd_result_pool_move' THEN
        IF OLD.snapshot IS NULL AND NEW.snapshot IS NOT NULL
           AND (to_jsonb(OLD)-'snapshot')=(to_jsonb(NEW)-'snapshot')
           AND to_regclass('public.nd_inbox_restore_quarantine') IS NULL THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'RESULT pool move facts are immutable' USING ERRCODE='P0057';
END $$;
CREATE TRIGGER nd_keep_result_pool_move BEFORE UPDATE OR DELETE ON nd_result_pool_move
    FOR EACH ROW EXECUTE FUNCTION nd_keep_result_pool_move_fact();
CREATE TRIGGER nd_keep_result_pool_move_scope BEFORE UPDATE OR DELETE ON nd_result_pool_move_scope
    FOR EACH ROW EXECUTE FUNCTION nd_keep_result_pool_move_fact();
CREATE TRIGGER nd_keep_result_pool_move_bulk BEFORE TRUNCATE ON nd_result_pool_move
    FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_result_pool_move_fact();
CREATE TRIGGER nd_keep_result_pool_move_scope_bulk BEFORE TRUNCATE ON nd_result_pool_move_scope
    FOR EACH STATEMENT EXECUTE FUNCTION nd_keep_result_pool_move_fact();
CREATE FUNCTION nd_result_pool_move_insert() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL THEN
        RAISE EXCEPTION 'Restored RESULT pool move is quarantined' USING ERRCODE='P0057';
    END IF;
    IF TG_TABLE_NAME='nd_result_pool_move_scope' THEN
        IF NOT EXISTS (
            SELECT FROM public.nd_result_pool_move m,
              jsonb_to_recordset(m.offer->'move'->'scopes') AS s(namespace text,tenant text,source text,target text)
            WHERE m.resource_id=NEW.resource_id AND m.snapshot IS NULL
              AND (s.namespace,s.tenant,s.source,s.target)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)
        ) THEN
            RAISE EXCEPTION 'RESULT pool scope is outside the pinned roster' USING ERRCODE='P0057';
        END IF;
    ELSIF TG_TABLE_NAME='nd_result_pool_move_work' THEN
        IF NEW.tx IS DISTINCT FROM pg_current_xact_id() OR NOT EXISTS (
            SELECT FROM public.nd_result_pool_move m JOIN public.nd_migration_control c USING (resource_id)
            WHERE m.resource_id=NEW.resource_id AND m.standby AND m.snapshot IS NOT NULL AND c.phase='FROZEN'
        ) THEN
            RAISE EXCEPTION 'RESULT pool work requires a bound standby' USING ERRCODE='P0057';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_result_pool_move_insert BEFORE INSERT ON nd_result_pool_move
    FOR EACH ROW EXECUTE FUNCTION nd_result_pool_move_insert();
CREATE TRIGGER nd_result_pool_move_scope_insert BEFORE INSERT ON nd_result_pool_move_scope
    FOR EACH ROW EXECUTE FUNCTION nd_result_pool_move_insert();
CREATE TRIGGER nd_result_pool_move_work_insert BEFORE INSERT ON nd_result_pool_move_work
    FOR EACH ROW EXECUTE FUNCTION nd_result_pool_move_insert();

ALTER TABLE nd_inbox_cutover ADD COLUMN result_pool_managed boolean NOT NULL DEFAULT false;
ALTER TABLE nd_inbox_cutover DROP CONSTRAINT nd_inbox_cutover_resource_id_key;
CREATE UNIQUE INDEX nd_inbox_cutover_single_resource ON nd_inbox_cutover(resource_id) WHERE NOT result_pool_managed;
CREATE INDEX nd_inbox_cutover_pool_resource ON nd_inbox_cutover(resource_id) WHERE result_pool_managed;

CREATE OR REPLACE FUNCTION nd_guard_async_result_pool_scope_move() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE moving record;
BEGIN
    SELECT m.* INTO moving FROM public.nd_result_pool_move_scope s
        JOIN public.nd_result_pool_move m USING (resource_id)
        WHERE (s.namespace,s.tenant,s.source_id,s.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id);
    IF NEW.result_pool_managed THEN
        IF moving.resource_id IS DISTINCT FROM NEW.resource_id OR moving.standby IS DISTINCT FROM NEW.standby
           OR moving.snapshot IS NULL OR NEW.profile<>'ASYNC' OR NEW.opened THEN
            RAISE EXCEPTION 'RESULT pool fence requires the exact bound move' USING ERRCODE='P0057';
        END IF;
    ELSIF moving.resource_id IS NOT NULL OR EXISTS (SELECT FROM public.nd_result_pool_move
        WHERE resource_id=NEW.resource_id) OR EXISTS (SELECT FROM public.nd_async_result_pool_member m
        WHERE (m.namespace,m.tenant,m.source_id,m.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)) THEN
        RAISE EXCEPTION 'RESULT pool requires a whole-pool cutover' USING ERRCODE='P0057';
    END IF;
    RETURN NEW;
END $$;

CREATE FUNCTION nd_keep_result_pool_fence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.result_pool_managed AND NOT public.nd_result_pool_move_working(OLD.resource_id,'ACTIVATE') THEN
        RAISE EXCEPTION 'RESULT pool scopes can only open together' USING ERRCODE='P0057';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_keep_result_pool_fence BEFORE UPDATE ON nd_inbox_cutover
    FOR EACH ROW EXECUTE FUNCTION nd_keep_result_pool_fence();
CREATE FUNCTION nd_require_result_pool_activation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM public.nd_migration_control c JOIN public.nd_migration_activation a
                  USING (resource_id,migration_id) WHERE c.resource_id=NEW.resource_id AND c.phase='ACTIVATED') THEN
        RAISE EXCEPTION 'RESULT pool scope may not open without committed activation' USING ERRCODE='P0057';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER nd_require_result_pool_activation AFTER UPDATE ON nd_inbox_cutover
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.result_pool_managed AND NEW.opened)
    EXECUTE FUNCTION nd_require_result_pool_activation();

-- Protect against older writers even while there is only an offer, and
-- against stale source workers after their pool has frozen.
CREATE FUNCTION nd_guard_result_pool_moving_inbox() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE moving record;
BEGIN
    IF TG_OP<>'INSERT' THEN
        SELECT s.resource_id,f.opened INTO moving FROM public.nd_result_pool_move_scope s
            LEFT JOIN public.nd_inbox_cutover f USING (namespace,tenant,source_id,target_id,resource_id)
            WHERE (s.namespace,s.tenant,s.source_id,s.target_id)=(OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id);
        IF FOUND AND (moving.opened IS DISTINCT FROM true OR (TG_OP='UPDATE' AND
            (OLD.namespace,OLD.tenant,OLD.source_id,OLD.target_id) IS DISTINCT FROM
            (NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id))) THEN
            RAISE EXCEPTION 'RESULT pool scope is fenced' USING ERRCODE='P0057';
        END IF;
    END IF;
    IF TG_OP<>'DELETE' THEN
        SELECT s.resource_id,m.standby,f.opened INTO moving FROM public.nd_result_pool_move_scope s
            JOIN public.nd_result_pool_move m USING (resource_id)
            LEFT JOIN public.nd_inbox_cutover f USING (namespace,tenant,source_id,target_id,resource_id)
            WHERE (s.namespace,s.tenant,s.source_id,s.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id);
        IF FOUND AND moving.opened IS DISTINCT FROM true AND NOT (TG_OP='INSERT' AND moving.standby
            AND TG_TABLE_NAME IN ('nd_async_inbox','nd_async_result_outbox')
            AND public.nd_result_pool_move_working(moving.resource_id,'COPY')) THEN
            RAISE EXCEPTION 'RESULT pool scope is fenced' USING ERRCODE='P0057';
        END IF;
        RETURN NEW;
    END IF;
    RETURN OLD;
END $$;
CREATE TRIGGER nd_guard_result_pool_move_async BEFORE INSERT OR UPDATE OR DELETE ON nd_async_inbox
    FOR EACH ROW EXECUTE FUNCTION nd_guard_result_pool_moving_inbox();
CREATE TRIGGER nd_guard_result_pool_move_committed BEFORE INSERT OR UPDATE OR DELETE ON nd_dc03_inbox
    FOR EACH ROW EXECUTE FUNCTION nd_guard_result_pool_moving_inbox();
CREATE TRIGGER nd_guard_result_pool_move_result BEFORE INSERT OR UPDATE OR DELETE ON nd_async_result_outbox
    FOR EACH ROW EXECUTE FUNCTION nd_guard_result_pool_moving_inbox();
CREATE FUNCTION nd_guard_result_pool_move_bulk() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM public.nd_result_pool_move) THEN
        RAISE EXCEPTION 'RESULT pool migration history cannot be truncated' USING ERRCODE='P0057';
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER nd_guard_result_pool_move_async_bulk BEFORE TRUNCATE ON nd_async_inbox
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_result_pool_move_bulk();
CREATE TRIGGER nd_guard_result_pool_move_result_bulk BEFORE TRUNCATE ON nd_async_result_outbox
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_result_pool_move_bulk();
CREATE TRIGGER nd_guard_result_pool_move_committed_bulk BEFORE TRUNCATE ON nd_dc03_inbox
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_result_pool_move_bulk();
CREATE TRIGGER nd_guard_result_pool_move_fence_bulk BEFORE TRUNCATE ON nd_inbox_cutover
    FOR EACH STATEMENT EXECUTE FUNCTION nd_guard_result_pool_move_bulk();

CREATE OR REPLACE FUNCTION nd_async_result_pool_configuration() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE moving record;
BEGIN
    IF TG_OP<>'INSERT' OR to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL THEN
        RAISE EXCEPTION 'RESULT pool configuration is immutable or restored' USING ERRCODE='P0057';
    END IF;
    SELECT * INTO moving FROM public.nd_result_pool_move WHERE pool_id=NEW.pool_id;
    IF FOUND THEN
        IF NOT moving.standby OR NOT public.nd_result_pool_move_working(moving.resource_id,'ACTIVATE') THEN
            RAISE EXCEPTION 'RESULT pool configuration is pinned by a move' USING ERRCODE='P0057';
        END IF;
        IF TG_TABLE_NAME='nd_async_result_pool_member' THEN
            IF NOT EXISTS (SELECT FROM public.nd_result_pool_move_scope s WHERE s.resource_id=moving.resource_id AND
                (s.namespace,s.tenant,s.source_id,s.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)) THEN
                RAISE EXCEPTION 'RESULT pool scope is not in the target roster' USING ERRCODE='P0057';
            END IF;
        ELSIF NEW.outstanding_limit<>moving.outstanding_limit THEN
            RAISE EXCEPTION 'RESULT pool target limit differs from the offer' USING ERRCODE='P0057';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_TABLE_NAME='nd_async_result_pool_member' THEN
        LOCK TABLE public.nd_inbox_cutover,public.nd_async_inbox,public.nd_async_result_outbox
            IN SHARE ROW EXCLUSIVE MODE NOWAIT;
        -- Recheck after the same relation locks used to install an offer/freeze.
        IF current_setting('transaction_isolation')<>'read committed'
           OR EXISTS (SELECT FROM public.nd_result_pool_move WHERE pool_id=NEW.pool_id)
           OR EXISTS (SELECT FROM public.nd_result_pool_move_scope s
                WHERE (s.namespace,s.tenant,s.source_id,s.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id))
           OR EXISTS (SELECT FROM public.nd_inbox_cutover f
                WHERE (f.namespace,f.tenant,f.source_id,f.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id))
           OR EXISTS (SELECT FROM public.nd_async_inbox i
                LEFT JOIN public.nd_async_result_outbox q ON q.receipt_id=i.receipt_id
                WHERE (i.namespace,i.tenant,i.source_id,i.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)
                  AND i.canonical_message_id IS NULL AND ((i.result IS NULL AND i.rejection IS NULL) OR
                      (i.result_operation_id IS NOT NULL AND q.state IS DISTINCT FROM 'CONFIRMED')))
           OR EXISTS (SELECT FROM public.nd_async_result_outbox q
                WHERE (q.namespace,q.tenant,q.source_id,q.target_id)=(NEW.namespace,NEW.tenant,NEW.source_id,NEW.target_id)
                  AND q.state<>'CONFIRMED') THEN
            RAISE EXCEPTION 'RESULT pool scope must be drained and have no cutover' USING ERRCODE='P0057';
        END IF;
    ELSE
        LOCK TABLE public.nd_inbox_cutover IN SHARE ROW EXCLUSIVE MODE NOWAIT;
        IF EXISTS (SELECT FROM public.nd_result_pool_move WHERE pool_id=NEW.pool_id) THEN
            RAISE EXCEPTION 'RESULT pool ID is reserved by a move' USING ERRCODE='P0057';
        END IF;
    END IF;
    RETURN NEW;
END $$;

-- Match a live bound RECEIVED row or any materialized but not yet confirmed
-- RESULT. Confirmed history and invocation aliases are not charged.
CREATE VIEW nd_result_pool_move_required_charge AS
SELECT s.resource_id,i.receipt_id
FROM nd_result_pool_move_scope s JOIN nd_async_inbox i USING (namespace,tenant,source_id,target_id)
LEFT JOIN nd_async_result_outbox q USING (receipt_id)
WHERE i.canonical_message_id IS NULL AND i.result_operation_id IS NOT NULL
  AND ((i.result IS NULL AND i.rejection IS NULL) OR q.state<>'CONFIRMED');

CREATE OR REPLACE FUNCTION nd_async_result_pool_charge_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    owner public.nd_async_inbox%ROWTYPE;
    bound integer;
BEGIN
    IF to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL OR TG_OP IN ('UPDATE','TRUNCATE') THEN
        RAISE EXCEPTION 'RESULT pool charge cannot be rewritten or restored' USING ERRCODE='P0057';
    END IF;
    IF TG_OP='DELETE' THEN
        IF NOT EXISTS (SELECT FROM public.nd_async_result_outbox q
                WHERE q.receipt_id=OLD.receipt_id AND q.state='CONFIRMED') THEN
            RAISE EXCEPTION 'An outstanding RESULT charge cannot be released' USING ERRCODE='P0057';
        END IF;
        RETURN OLD;
    END IF;
    IF EXISTS (SELECT FROM public.nd_result_pool_move m
        JOIN public.nd_result_pool_move_required_charge c USING (resource_id)
        WHERE m.pool_id=NEW.pool_id AND m.standby AND c.receipt_id=NEW.receipt_id
          AND (m.snapshot->'chargeIds') ? NEW.receipt_id::text
          AND public.nd_result_pool_move_working(m.resource_id,'ACTIVATE')) THEN
        RETURN NEW;
    END IF;

    SELECT * INTO owner FROM public.nd_async_inbox WHERE receipt_id=NEW.receipt_id;
    IF NOT FOUND OR owner.canonical_message_id IS NOT NULL
       OR owner.result_operation_id IS NULL OR owner.result IS NOT NULL OR owner.rejection IS NOT NULL
       OR current_setting('transaction_isolation')<>'read committed'
       OR NOT EXISTS (SELECT FROM public.nd_async_result_pool_member m WHERE m.pool_id=NEW.pool_id AND
            (m.namespace,m.tenant,m.source_id,m.target_id)=(owner.namespace,owner.tenant,owner.source_id,owner.target_id))
       OR EXISTS (SELECT FROM public.nd_async_result_outbox WHERE receipt_id=NEW.receipt_id) THEN
        RAISE EXCEPTION 'RESULT pool charge requires its bound canonical accept' USING ERRCODE='P0057';
    END IF;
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

CREATE FUNCTION nd_guard_result_pool_move_phase() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE moving record;
BEGIN
    IF NEW.phase=OLD.phase THEN RETURN NEW; END IF;
    SELECT * INTO moving FROM public.nd_result_pool_move WHERE resource_id=NEW.resource_id;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF moving.snapshot IS NULL OR
       NOT EXISTS (SELECT FROM public.nd_result_pool_move_scope WHERE resource_id=NEW.resource_id) OR
       (SELECT count(*) FROM public.nd_result_pool_move_scope WHERE resource_id=NEW.resource_id)
           <>jsonb_array_length(moving.offer->'move'->'scopes') OR
       EXISTS (SELECT FROM public.nd_result_pool_move_scope s LEFT JOIN public.nd_inbox_cutover f
                  USING (namespace,tenant,source_id,target_id,resource_id)
               WHERE s.resource_id=NEW.resource_id AND f.opened IS DISTINCT FROM moving.standby) THEN
        RAISE EXCEPTION 'RESULT pool has incomplete fences' USING ERRCODE='P0057';
    END IF;
    IF moving.standby AND (NOT public.nd_result_pool_move_working(NEW.resource_id,'ACTIVATE') OR
        NOT EXISTS (SELECT FROM public.nd_async_result_pool p WHERE p.pool_id=moving.pool_id
                     AND p.outstanding_limit=moving.outstanding_limit) OR
        (SELECT count(*) FROM public.nd_async_result_pool_member WHERE pool_id=moving.pool_id)
            <>jsonb_array_length(moving.offer->'move'->'scopes') OR
        (SELECT coalesce(jsonb_agg(receipt_id::text ORDER BY receipt_id), '[]'::jsonb)
           FROM public.nd_async_result_pool_charge WHERE pool_id=moving.pool_id) IS DISTINCT FROM moving.snapshot->'chargeIds') THEN
        RAISE EXCEPTION 'RESULT pool activation is incomplete' USING ERRCODE='P0057';
    END IF;
    IF moving.standby THEN
        DELETE FROM public.nd_result_pool_move_work WHERE resource_id=NEW.resource_id;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER nd_guard_result_pool_move_phase BEFORE UPDATE OF phase ON nd_migration_control
    FOR EACH ROW EXECUTE FUNCTION nd_guard_result_pool_move_phase();

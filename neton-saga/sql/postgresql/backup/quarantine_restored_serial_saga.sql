-- Restore-only. Run after the preparation and archive, in the same psql
-- --single-transaction invocation, on an isolated target.
-- The application role must not own the restored tables or the quarantine.
\set ON_ERROR_STOP on
LOCK TABLE public.ns_serial_saga_cutover IN ACCESS EXCLUSIVE MODE NOWAIT;
DO $$
BEGIN
    IF current_setting('neton.restored_saga_prepared_tx', true) IS DISTINCT FROM pg_current_xact_id()::text THEN
        RAISE EXCEPTION 'Serial Saga restore must be prepared before applying the archive in this transaction';
    END IF;
END;
$$;

SET CONSTRAINTS ALL IMMEDIATE;
CREATE TABLE IF NOT EXISTS public.ns_serial_saga_restore_quarantine (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    restore_epoch bigint NOT NULL CHECK (restore_epoch > 0)
);
REVOKE ALL ON TABLE public.ns_serial_saga_restore_quarantine FROM PUBLIC;

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_saga_epoch')::bigint;
BEGIN
    IF current_database() IS DISTINCT FROM current_setting('neton.restored_saga_database') THEN
        RAISE EXCEPTION 'Restored Serial Saga database does not match reservation';
    END IF;
    IF reserved <= greatest(
        coalesce((SELECT max(writer_epoch) FROM public.ns_serial_saga_cutover), 0),
        coalesce((SELECT max(restore_epoch) FROM public.ns_serial_saga_restore_quarantine), 0)
    ) THEN
        RAISE EXCEPTION 'Restore epoch must exceed archived Serial Saga epochs';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION public.ns_reject_restored_serial_saga_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored Serial Saga is quarantined; reconcile against independent evidence'
        USING ERRCODE = '55000';
END;
$$;

DO $$
DECLARE
    relation text;
    binding record;
    missing boolean;
    -- Command history is shared: this recovery database must never serve live workloads.
    sealed_tables text[] := ARRAY['ns_saga_start','ns_serial_saga','ns_serial_saga_intent',
        'ns_serial_saga_cutover','ns_serial_saga_command_scope','ns_serial_saga_recovery_evidence',
        'nd_management_command','nd_management_audit'];
BEGIN
    -- V024 requires a one-to-one match, including applied receipts whose checkpoint is gone.
    IF EXISTS (
        SELECT FROM pg_catalog.pg_attribute WHERE attrelid='public.ns_serial_saga'::regclass
          AND attname='cancel_binding' AND NOT attisdropped
    ) THEN
        BEGIN
            IF EXISTS (
                WITH stopped AS (
                    SELECT saga_id,stop_reason,revision,cancel_binding FROM public.ns_serial_saga
                    WHERE stop_reason='CANCELLED' OR cancel_binding IS NOT NULL
                ), applied AS (
                    SELECT c.*,m.namespace,m.tenant,m.caller_scope
                    FROM public.nd_management_command c
                    JOIN public.ns_serial_saga_command_scope m ON m.command_scope=c.scope
                    WHERE m.command_kind='CANCEL' AND c.outcome='APPLIED'
                )
                SELECT FROM stopped s FULL JOIN applied c ON s.cancel_binding->>'receiptId'=c.receipt_id::text
                LEFT JOIN public.ns_saga_start b ON b.saga_id=s.saga_id
                    AND (b.namespace,b.tenant,b.caller_scope)=(c.namespace,c.tenant,c.caller_scope)
                LEFT JOIN public.nd_management_audit a ON a.receipt_id=c.receipt_id AND a.outcome=c.outcome
                WHERE b.saga_id IS NULL OR a.receipt_id IS NULL
                   OR EXISTS (SELECT FROM public.ns_serial_saga_recovery_evidence e WHERE e.receipt_id=c.receipt_id)
                   OR s.stop_reason IS DISTINCT FROM 'CANCELLED' OR s.revision<=0
                   -- Keep the proof identical to SERIAL_CANCEL_BINDING.
                   OR s.cancel_binding IS DISTINCT FROM jsonb_build_object(
                       'receiptId',c.receipt_id,'proof',encode(sha256(convert_to(
                           jsonb_build_array('serial-cancel-v1',s.saga_id,c.scope,c.actor,c.command_id,
                                             c.digest,c.receipt_id)::text,'UTF8')),'hex'))
            ) THEN
                RAISE EXCEPTION 'Serial Saga restore cancellation evidence missing or inconsistent';
            END IF;
        EXCEPTION WHEN undefined_table OR undefined_column THEN
            RAISE EXCEPTION 'Serial Saga restore cancellation evidence schema incomplete: %', SQLERRM;
        END;
    END IF;
    -- Include conflict receipts without a checkpoint binding, but not unrelated Durable domains.
    IF EXISTS (
        SELECT FROM public.ns_serial_saga_command_scope m
        JOIN public.nd_management_command c ON c.scope=m.command_scope
        LEFT JOIN public.nd_management_audit a USING (receipt_id)
        WHERE (c.outcome IN ('APPLIED','CONFLICT') AND c.outcome=a.outcome
           AND a.decided_at >= TIMESTAMPTZ '0001-01-01 00:00:00+00'
           AND a.decided_at < TIMESTAMPTZ '10000-01-01 00:00:00+00'
           AND c.digest ~ '^[0-9a-f]{64}$'
           AND length(c.actor) BETWEEN 1 AND 128 AND length(c.command_id) BETWEEN 1 AND 128) IS NOT TRUE
    ) THEN
        RAISE EXCEPTION 'Serial Saga restore management audit missing or inconsistent';
    END IF;
    -- V013 backups predate retention and capacity. Never silently accept part of V015.
    IF to_regclass('public.ns_serial_saga_retention') IS NOT NULL THEN
        sealed_tables := array_append(sealed_tables, 'ns_serial_saga_retention');
    END IF;
    IF to_regclass('public.ns_serial_saga_scope_capacity') IS NOT NULL THEN
        sealed_tables := array_append(sealed_tables, 'ns_serial_saga_scope_capacity');
        IF EXISTS (
            SELECT FROM public.ns_serial_saga_cutover c
            LEFT JOIN public.ns_serial_saga_scope_capacity p USING(namespace,tenant,caller_scope)
            WHERE p.namespace IS NULL OR p.pool IS DISTINCT FROM (c.plan::jsonb->>'capacityPool')
        ) THEN
            RAISE EXCEPTION 'Serial Saga restore pool differs from cutover plan';
        END IF;
        -- First claim consumes the pending slot. Retirement transfers it to the
        -- successor even though the historical source intent remains readable.
        IF EXISTS (
            WITH wanted AS (
                SELECT p.pool AS scope, i.invocation_id,
                    CASE WHEN i.direction='COMPENSATION' THEN 'COMPENSATION'
                         WHEN i.ordinal=0 THEN 'NORMAL' ELSE 'RESULT' END AS lane
                FROM public.ns_saga_start b
                JOIN public.ns_serial_saga_scope_capacity p USING(namespace,tenant,caller_scope)
                LEFT JOIN public.ns_serial_saga_cutover c USING(namespace,tenant,caller_scope)
                JOIN public.ns_serial_saga s USING(saga_id)
                JOIN public.ns_serial_saga_intent i ON i.invocation_id=s.current_invocation AND i.saga_id=s.saga_id
                WHERE p.pool IS NOT NULL AND c.phase IS DISTINCT FROM 'RETIRED'
                  AND s.state IN ('WAITING','COMPENSATING') AND i.attempt=0
                  AND i.result_json IS NULL AND NOT i.abandoned
            )
            SELECT FROM wanted w FULL JOIN public.ns_serial_saga_pending_capacity a USING(scope,invocation_id,lane)
            WHERE w.invocation_id IS NULL OR a.invocation_id IS NULL
        ) THEN
            RAISE EXCEPTION 'Serial Saga restore pending reservations do not match runnable intents';
        END IF;
    END IF;
    IF to_regclass('public.ns_serial_saga_scope_capacity') IS NOT NULL OR
       to_regclass('public.ns_serial_saga_capacity_profile') IS NOT NULL OR
       to_regclass('public.ns_serial_saga_pending_capacity') IS NOT NULL OR
       to_regclass('public.ns_serial_saga_worker_capacity') IS NOT NULL THEN
        IF to_regclass('public.ns_serial_saga_retention') IS NULL THEN
            RAISE EXCEPTION 'Serial Saga capacity archive requires retention history';
        END IF;
        sealed_tables := sealed_tables || ARRAY['ns_serial_saga_capacity_profile',
            'ns_serial_saga_pending_capacity','ns_serial_saga_worker_capacity'];
    END IF;
    -- Legacy plans omit businessTables. Validate the JSON types before extracting names.
    IF EXISTS (
        SELECT FROM (SELECT plan::jsonb AS doc FROM public.ns_serial_saga_cutover) c
        WHERE CASE
            WHEN jsonb_typeof(doc) <> 'object' THEN true
            WHEN NOT (doc ? 'businessTables') THEN false
            WHEN jsonb_typeof(doc->'businessTables') <> 'array' THEN true
            WHEN jsonb_array_length(doc->'businessTables') > 8 THEN true
            ELSE EXISTS (
                SELECT FROM (
                    SELECT jsonb_typeof(item) AS kind, item #>> '{}' AS name,
                           lag(item #>> '{}') OVER (ORDER BY pos) AS previous
                    FROM jsonb_array_elements(doc->'businessTables') WITH ORDINALITY AS e(item,pos)
                ) names
                WHERE kind <> 'string' OR name COLLATE "C" !~ '^[a-z][a-z0-9_]{0,62}$'
                   OR name ~ '^(ns|nd|pg)_' OR name COLLATE "C" <= previous
            )
        END
    ) THEN
        RAISE EXCEPTION 'Serial Saga restore malformed businessTables';
    END IF;
    -- Discover application tables from actual validated foreign keys, never
    -- interpolate an identifier supplied by the archived plan into DDL.
    FOR relation IN
        SELECT DISTINCT t.relname::text FROM pg_catalog.pg_class t
        JOIN pg_catalog.pg_attribute a ON a.attrelid=t.oid AND a.attname='saga_id'
        JOIN pg_catalog.pg_constraint p ON p.conrelid=t.oid AND p.contype='p' AND p.conkey=ARRAY[a.attnum]
        JOIN pg_catalog.pg_constraint f ON f.conrelid=t.oid AND f.contype='f' AND f.conkey=p.conkey
        JOIN pg_catalog.pg_attribute b ON b.attrelid=f.confrelid AND f.confkey=ARRAY[b.attnum]
        WHERE t.relnamespace='public'::regnamespace AND b.attrelid='public.ns_saga_start'::regclass
          AND t.relpersistence='p' AND b.attname='saga_id' AND f.convalidated
          AND coalesce((to_jsonb(f)->>'conenforced')::boolean,true)
          AND t.relname !~ '^(ns|nd|pg)_' AND t.relname COLLATE "C" ~ '^[a-z][a-z0-9_]{0,62}$'
    LOOP
        sealed_tables := array_append(sealed_tables, relation);
    END LOOP;
    FOR binding IN
        SELECT c.namespace,c.tenant,c.caller_scope,e.name FROM public.ns_serial_saga_cutover c
        CROSS JOIN LATERAL jsonb_array_elements_text(c.plan::jsonb->'businessTables') e(name)
    LOOP
        IF binding.name IS NULL OR binding.name ~ '^(ns|nd|pg)_' OR NOT binding.name=ANY(sealed_tables) THEN
            RAISE EXCEPTION 'Serial Saga restore business table missing or incompatible';
        END IF;
        EXECUTE format('SELECT EXISTS (SELECT FROM public.ns_saga_start s
            WHERE s.namespace=$1 AND s.tenant=$2 AND s.caller_scope=$3
              AND NOT EXISTS (SELECT FROM public.%I e WHERE e.saga_id=s.saga_id))', binding.name)
            INTO missing USING binding.namespace,binding.tenant,binding.caller_scope;
        IF missing THEN
            RAISE EXCEPTION 'Serial Saga restore business row missing';
        END IF;
    END LOOP;
    -- Older coordinators must fail their claim write even if they do not check
    -- the quarantine marker. The archive history remains readable for operators.
    FOREACH relation IN ARRAY sealed_tables LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS ns_restored_saga_seal ON public.%I', relation);
        EXECUTE format('CREATE TRIGGER ns_restored_saga_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.ns_reject_restored_serial_saga_write()', relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER ns_restored_saga_seal', relation);
    END LOOP;
END;
$$;

-- Check both archived epochs before replacing the serial marker. Partial
-- compensation schemas must fail rather than silently skip the second seal.
SELECT EXISTS (
    SELECT FROM pg_catalog.pg_class WHERE relnamespace='public'::regnamespace
    AND (relname ~ '^ns_compensation(_|$)' OR relname IN
        ('ns_saga_snapshot','ns_saga_compensation_member','ns_recovery_queue_profile'))
) AS has_compensation \gset
\if :has_compensation
SELECT set_config('neton.restored_serial_sealing_tx', pg_current_xact_id()::text, true);
\ir quarantine_restored_compensation.sql
\endif

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_saga_epoch')::bigint;
BEGIN
    DROP TRIGGER IF EXISTS ns_restored_saga_seal ON public.ns_serial_saga_restore_quarantine;
    INSERT INTO public.ns_serial_saga_restore_quarantine(restore_epoch) VALUES (reserved)
    ON CONFLICT (singleton) DO UPDATE SET restore_epoch=EXCLUDED.restore_epoch;
    IF (SELECT restore_epoch FROM public.ns_serial_saga_restore_quarantine WHERE singleton)
            IS DISTINCT FROM reserved THEN
        RAISE EXCEPTION 'Serial Saga restore epoch was not recorded';
    END IF;
    CREATE TRIGGER ns_restored_saga_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
        ON public.ns_serial_saga_restore_quarantine FOR EACH STATEMENT
        EXECUTE FUNCTION public.ns_reject_restored_serial_saga_write();
    ALTER TABLE public.ns_serial_saga_restore_quarantine ENABLE ALWAYS TRIGGER ns_restored_saga_seal;
END;
$$;

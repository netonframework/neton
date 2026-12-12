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
    DROP TRIGGER IF EXISTS ns_restored_saga_seal ON public.ns_serial_saga_restore_quarantine;
    INSERT INTO public.ns_serial_saga_restore_quarantine(restore_epoch) VALUES (reserved)
    ON CONFLICT (singleton) DO UPDATE SET restore_epoch=EXCLUDED.restore_epoch;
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
    -- Command history is shared: this recovery database must never serve live workloads.
    sealed_tables text[] := ARRAY['ns_saga_start','ns_serial_saga','ns_serial_saga_intent',
        'ns_serial_saga_cutover','ns_serial_saga_command_scope','ns_serial_saga_recovery_evidence',
        'nd_management_command','nd_management_audit','ns_serial_saga_restore_quarantine'];
BEGIN
    -- V013 backups predate retention and capacity. Never silently accept part of V015.
    IF to_regclass('public.ns_serial_saga_retention') IS NOT NULL THEN
        sealed_tables := array_append(sealed_tables, 'ns_serial_saga_retention');
    END IF;
    IF to_regclass('public.ns_serial_saga_scope_capacity') IS NOT NULL THEN
        sealed_tables := array_append(sealed_tables, 'ns_serial_saga_scope_capacity');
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

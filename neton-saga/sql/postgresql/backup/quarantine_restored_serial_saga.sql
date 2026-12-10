-- Restore-only. Run after the archive in the same psql --single-transaction
-- invocation, on an isolated target with no application connections.
-- The application role must not own the restored tables or the quarantine.
\set ON_ERROR_STOP on
LOCK TABLE public.ns_serial_saga_cutover IN ACCESS EXCLUSIVE MODE NOWAIT;
\if :{?restored_database}
SELECT set_config('neton.restored_saga_database', :'restored_database', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_database psql variable'; END; $$;
\endif
\if :{?restored_epoch}
SELECT set_config('neton.restored_saga_epoch', :'restored_epoch', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_epoch psql variable'; END; $$;
\endif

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
BEGIN
    -- Older coordinators must fail their claim write even if they do not check
    -- the quarantine marker. The archive history remains readable for operators.
    FOREACH relation IN ARRAY ARRAY['ns_saga_start','ns_serial_saga','ns_serial_saga_intent',
        'ns_serial_saga_cutover','ns_serial_saga_command_scope'] LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS ns_restored_saga_seal ON public.%I', relation);
        EXECUTE format('CREATE TRIGGER ns_restored_saga_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.ns_reject_restored_serial_saga_write()', relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER ns_restored_saga_seal', relation);
    END LOOP;
END;
$$;

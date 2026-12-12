-- Restore-only. The application role must not own the restored relations.
\set ON_ERROR_STOP on
DO $$
BEGIN
    IF current_setting('neton.restored_timer_prepared_tx', true) IS DISTINCT FROM pg_current_xact_id()::text
       OR current_database() IS DISTINCT FROM current_setting('neton.restored_timer_database', true) THEN
        RAISE EXCEPTION 'Timer restore must be prepared in this transaction';
    END IF;
END;
$$;
LOCK TABLE public.nd_timer_cutover, public.nd_timer_owner, public.nd_timer IN ACCESS EXCLUSIVE MODE NOWAIT;
CREATE TABLE IF NOT EXISTS public.nd_timer_restore_quarantine (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton)
);
DROP TRIGGER IF EXISTS nd_restored_timer_seal ON public.nd_timer_restore_quarantine;
INSERT INTO public.nd_timer_restore_quarantine DEFAULT VALUES ON CONFLICT DO NOTHING;
REVOKE ALL ON TABLE public.nd_timer_restore_quarantine FROM PUBLIC;

CREATE OR REPLACE FUNCTION public.nd_reject_restored_timer_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored timers are quarantined; reconcile against independent evidence' USING ERRCODE = '55000';
END;
$$;
DO $$
DECLARE relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['nd_timer_restore_quarantine','nd_timer_cutover','nd_timer_owner','nd_timer'] LOOP
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_timer_seal ON public.%I', relation);
        EXECUTE format('CREATE TRIGGER nd_restored_timer_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_timer_write()', relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_timer_seal', relation);
    END LOOP;
END;
$$;

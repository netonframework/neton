-- Keep the database offline. Run only after preparation and archive import, with ON_ERROR_STOP.
\set ON_ERROR_STOP on
LOCK TABLE public.nd_inbox_cutover IN ACCESS EXCLUSIVE MODE NOWAIT;

DO $$
BEGIN
    IF current_setting('neton.restored_inbox_prepared_tx',true) IS DISTINCT FROM pg_current_xact_id()::text
        OR current_database() IS DISTINCT FROM current_setting('neton.restored_inbox_database',true) THEN
        RAISE EXCEPTION 'Inbox restore must be prepared before applying the archive in this transaction';
    END IF;
    IF to_regclass('public.nd_dc03_inbox') IS NULL AND to_regclass('public.nd_async_inbox') IS NULL THEN
        RAISE EXCEPTION 'Missing restored Inbox relations';
    END IF;
END;
$$;

CREATE TABLE IF NOT EXISTS public.nd_inbox_restore_quarantine (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    generation bigint NOT NULL CHECK (generation > 0)
);

CREATE OR REPLACE FUNCTION public.nd_reject_restored_inbox_write() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Restored Inbox is quarantined' USING ERRCODE = '55000';
END;
$$;

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_inbox_generation')::bigint;
    existing bigint;
    relation text;
BEGIN
    LOCK TABLE public.nd_inbox_restore_quarantine IN ACCESS EXCLUSIVE MODE NOWAIT;
    SELECT generation INTO existing FROM public.nd_inbox_restore_quarantine WHERE singleton;
    IF reserved <= coalesce(existing,0) THEN
        RAISE EXCEPTION 'Restore generation must exceed the archived Inbox seal';
    END IF;
    DROP TRIGGER IF EXISTS nd_restored_inbox_seal ON public.nd_inbox_restore_quarantine;
    INSERT INTO public.nd_inbox_restore_quarantine(generation) VALUES (reserved)
        ON CONFLICT (singleton) DO UPDATE SET generation=EXCLUDED.generation;
    -- Block all receipt and RESULT writes even for an older writer that does not check the marker.
    FOREACH relation IN ARRAY ARRAY['nd_inbox_restore_quarantine','nd_inbox_cutover',
        'nd_dc03_inbox','nd_async_inbox','nd_async_result_outbox',
        'nd_async_result_pool','nd_async_result_pool_member','nd_async_result_pool_charge',
        'nd_result_pool_move','nd_result_pool_move_scope','nd_result_pool_move_work','nd_result_pool_successor','nd_migration_control',
        'nd_migration_cutover','nd_migration_batch','nd_migration_retirement','nd_migration_activation'] LOOP
        IF to_regclass(format('public.%I',relation)) IS NULL THEN CONTINUE; END IF;
        EXECUTE format('LOCK TABLE public.%I IN ACCESS EXCLUSIVE MODE NOWAIT',relation);
        EXECUTE format('DROP TRIGGER IF EXISTS nd_restored_inbox_seal ON public.%I',relation);
        EXECUTE format('CREATE TRIGGER nd_restored_inbox_seal BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE
            ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.nd_reject_restored_inbox_write()',relation);
        EXECUTE format('ALTER TABLE public.%I ENABLE ALWAYS TRIGGER nd_restored_inbox_seal',relation);
    END LOOP;
END;
$$;

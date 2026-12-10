-- Run before the archive, in the same psql --single-transaction invocation.
\set ON_ERROR_STOP on
\if :{?restored_database}
SELECT set_config('neton.restored_inbox_database', :'restored_database', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_database psql variable'; END; $$;
\endif
\if :{?restored_generation}
SELECT set_config('neton.restored_inbox_generation', :'restored_generation', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_generation psql variable'; END; $$;
\endif

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_inbox_generation')::bigint;
BEGIN
    IF current_database() IS DISTINCT FROM current_setting('neton.restored_inbox_database') THEN
        RAISE EXCEPTION 'Restored Inbox database does not match reservation';
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('neton:inbox:backup-restore',0)) THEN
        RAISE EXCEPTION 'Inbox target is already being restored' USING ERRCODE = '55P03';
    END IF;
    IF reserved <= 0 THEN
        RAISE EXCEPTION 'Inbox restore generation must be positive';
    END IF;
    IF to_regclass('public.nd_inbox_restore_quarantine') IS NOT NULL THEN
        LOCK TABLE public.nd_inbox_restore_quarantine IN ACCESS EXCLUSIVE MODE NOWAIT;
        IF NOT EXISTS (SELECT FROM public.nd_inbox_restore_quarantine WHERE singleton AND generation < reserved) THEN
            RAISE EXCEPTION 'Restore generation must exceed the existing Inbox seal';
        END IF;
    END IF;
    PERFORM set_config('neton.restored_inbox_prepared_tx',pg_current_xact_id()::text,true);
END;
$$;

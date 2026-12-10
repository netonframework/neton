-- Run before applying the archive in the same psql --single-transaction invocation.
-- The restore target must be offline throughout.
\set ON_ERROR_STOP on
\if :{?restored_database}
SELECT set_config('neton.restored_outbox_database', :'restored_database', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_database psql variable'; END; $$;
\endif
\if :{?restored_generation}
SELECT set_config('neton.restored_writer_generation', :'restored_generation', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_generation psql variable'; END; $$;
\endif
\if :{?restored_resource}
SELECT set_config('neton.restored_writer_resource', :'restored_resource', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_resource psql variable'; END; $$;
\endif

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_writer_generation')::bigint;
    target_generation bigint;
    target_resource text;
BEGIN
    IF current_database() IS DISTINCT FROM current_setting('neton.restored_outbox_database') THEN
        RAISE EXCEPTION 'Restored Outbox database does not match reservation';
    END IF;
    IF reserved <= 0 THEN
        RAISE EXCEPTION 'Restored Outbox generation must be positive';
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('neton:outbox:backup-restore',0)) THEN
        RAISE EXCEPTION 'Outbox target is already being restored' USING ERRCODE = '55P03';
    END IF;
    IF to_regclass('public.nd_outbox_writer') IS NOT NULL THEN
        LOCK TABLE public.nd_outbox_writer IN ACCESS EXCLUSIVE MODE NOWAIT;
        SELECT resource_id,generation INTO target_resource,target_generation
        FROM public.nd_outbox_writer WHERE singleton;
        IF FOUND THEN
            IF target_resource IS DISTINCT FROM current_setting('neton.restored_writer_resource') THEN
                RAISE EXCEPTION 'Existing Outbox target resource does not match reservation';
            END IF;
            IF reserved <= target_generation THEN
                RAISE EXCEPTION 'Restored generation must exceed the existing Outbox target generation';
            END IF;
        END IF;
    END IF;
    PERFORM set_config('neton.restored_outbox_prepared_tx', pg_current_xact_id()::text, true);
END;
$$;

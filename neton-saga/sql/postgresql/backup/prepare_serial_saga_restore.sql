-- First step of the same psql --single-transaction invocation as the archive
-- and quarantine scripts. The target must be isolated from application traffic.
\set ON_ERROR_STOP on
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

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_saga_epoch')::bigint;
    prior_writer bigint := 0;
    prior_restore bigint := 0;
    prior_compensation bigint := 0;
BEGIN
    IF current_database() IS DISTINCT FROM current_setting('neton.restored_saga_database') THEN
        RAISE EXCEPTION 'Restored Serial Saga database does not match reservation';
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('neton:serial-saga:backup-restore',0)) THEN
        RAISE EXCEPTION 'Restored Serial Saga target is already being restored';
    END IF;
    IF to_regclass('public.ns_serial_saga_cutover') IS NOT NULL THEN
        SELECT coalesce(max(writer_epoch),0) INTO prior_writer FROM public.ns_serial_saga_cutover;
    END IF;
    IF to_regclass('public.ns_serial_saga_restore_quarantine') IS NOT NULL THEN
        SELECT coalesce(max(restore_epoch),0) INTO prior_restore FROM public.ns_serial_saga_restore_quarantine;
    END IF;
    IF to_regclass('public.ns_compensation_restore_quarantine') IS NOT NULL THEN
        SELECT max(restore_epoch) INTO prior_compensation FROM public.ns_compensation_restore_quarantine;
    END IF;
    IF reserved <= greatest(prior_writer, prior_restore, prior_compensation) THEN
        RAISE EXCEPTION 'Restore epoch must exceed existing Serial Saga target epochs';
    END IF;
    PERFORM set_config('neton.restored_saga_prepared_tx', pg_current_xact_id()::text, true);
    -- A mixed archive shares the target, reservation and transaction fence.
    PERFORM set_config('neton.restored_compensation_database', current_database(), true);
    PERFORM set_config('neton.restored_compensation_epoch', reserved::text, true);
    PERFORM set_config('neton.restored_compensation_prepared_tx', pg_current_xact_id()::text, true);
END;
$$;

-- Run preparation, the archive and quarantine in one psql --single-transaction
-- on an isolated target. Check existing epochs before the archive replaces them.
\set ON_ERROR_STOP on
\if :{?restored_database}
SELECT set_config('neton.restored_compensation_database', :'restored_database', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_database psql variable'; END; $$;
\endif
\if :{?restored_epoch}
SELECT set_config('neton.restored_compensation_epoch', :'restored_epoch', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_epoch psql variable'; END; $$;
\endif

DO $$
DECLARE
    reserved bigint := current_setting('neton.restored_compensation_epoch')::bigint;
    prior_restore bigint;
    serial_restore bigint;
    serial_writer bigint;
BEGIN
    IF current_database() IS DISTINCT FROM current_setting('neton.restored_compensation_database') THEN
        RAISE EXCEPTION 'Restored compensation database does not match reservation';
    END IF;
    -- Shared start keys and management receipts require the same fence as Serial Saga.
    IF NOT pg_try_advisory_xact_lock(hashtextextended('neton:serial-saga:backup-restore',0)) THEN
        RAISE EXCEPTION 'Restored compensation target is already being restored';
    END IF;
    IF to_regclass('public.ns_compensation_restore_quarantine') IS NOT NULL THEN
        SELECT max(restore_epoch) INTO prior_restore FROM public.ns_compensation_restore_quarantine;
    END IF;
    IF to_regclass('public.ns_serial_saga_restore_quarantine') IS NOT NULL THEN
        SELECT max(restore_epoch) INTO serial_restore FROM public.ns_serial_saga_restore_quarantine;
    END IF;
    IF to_regclass('public.ns_serial_saga_cutover') IS NOT NULL THEN
        SELECT max(writer_epoch) INTO serial_writer FROM public.ns_serial_saga_cutover;
    END IF;
    IF reserved <= greatest(0, prior_restore, serial_restore, serial_writer) THEN
        RAISE EXCEPTION 'Restore epoch must exceed existing compensation target epochs';
    END IF;
    PERFORM set_config('neton.restored_compensation_prepared_tx', pg_current_xact_id()::text, true);
END;
$$;

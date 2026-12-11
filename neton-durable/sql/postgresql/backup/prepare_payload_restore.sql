-- Run before the archive, in the same psql --single-transaction invocation.
\set ON_ERROR_STOP on
\if :{?restored_database}
SELECT set_config('neton.restored_payload_database', :'restored_database', true);
\else
DO $$ BEGIN RAISE EXCEPTION 'Missing restored_database psql variable'; END; $$;
\endif
DO $$
BEGIN
    IF current_database() IS DISTINCT FROM current_setting('neton.restored_payload_database') THEN
        RAISE EXCEPTION 'Payload restore database does not match reservation';
    END IF;
    IF NOT pg_try_advisory_xact_lock(hashtextextended('neton:payload:backup-restore',0)) THEN
        RAISE EXCEPTION 'Payload target is already being restored';
    END IF;
    PERFORM set_config('neton.restored_payload_prepared_tx', pg_current_xact_id()::text, true);
END;
$$;

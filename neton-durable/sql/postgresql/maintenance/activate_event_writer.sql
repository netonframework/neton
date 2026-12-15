-- Isolated target only. The caller supplies the source seal and reservation from outside this DB.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='5s';
SET LOCAL search_path=pg_catalog,public;
SELECT set_config('neton.expected_event_seal', :'source_seal', true) IS NOT NULL;
SELECT set_config('neton.event_database', :'target_database', true) IS NOT NULL;
SELECT set_config('neton.event_resource', :'resource', true) IS NOT NULL;
SELECT set_config('neton.next_generation', :'next_generation', true) IS NOT NULL;
DO $$
BEGIN
    IF current_database()<>current_setting('neton.event_database') THEN
        RAISE EXCEPTION 'wrong event store';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid='public.nd_outbox_writer'::regclass
        AND tgname='nd_event_writer_transition' AND tgenabled IN ('A','O')
        AND tgfoid='public.nd_event_writer_transition()'::regprocedure)
       OR current_setting('neton.expected_event_seal') IS DISTINCT FROM public.nd_event_seal() THEN
        RAISE EXCEPTION 'missing guard or invalid source seal';
    END IF;
    UPDATE public.nd_outbox_writer SET writable=true,generation=generation+1
        WHERE singleton AND NOT writable AND resource_id=current_setting('neton.event_resource')
        AND generation+1=current_setting('neton.next_generation')::bigint;
    IF NOT FOUND THEN RAISE EXCEPTION 'wrong resource or generation'; END IF;
END $$;
COMMIT;
